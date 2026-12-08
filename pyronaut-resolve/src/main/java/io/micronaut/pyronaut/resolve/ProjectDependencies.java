/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.pyronaut.resolve;

import io.micronaut.pyronaut.config.model.ProjectModel;
import org.eclipse.aether.RepositorySystem;

import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Resolves the Maven dependencies of a project of any guest language: the entry point of the resolver for a front
 * end that is not Pyronaut's installer. The versions come from the BOMs the model names, the artifacts go to a
 * local Maven repository, and a lock file lists them, which is kept up to date with what is resolved. What differs between
 * languages is the modules of the {@link GuestLanguage} and the name of the lock file.
 */
public final class ProjectDependencies {

    private final GuestLanguage language;
    private Set<InstallScope> documented = Set.of();

    /**
     * @param language the language of the project
     */
    public ProjectDependencies(GuestLanguage language) {
        this.language = language;
    }

    /**
     * Has the jars of sources of some scopes resolved beside their artifacts, for a tool that tells an editor of
     * the documentation of the Java API. An artifact that publishes no sources has none, and a lock file does not
     * list them: nothing runs what they hold.
     *
     * @param scopes the scopes
     * @return this
     */
    public ProjectDependencies withSources(Set<InstallScope> scopes) {
        this.documented = Set.copyOf(scopes);
        return this;
    }

    /**
     * What a resolution depends on that no project file says: the settings of Maven the user of the machine has,
     * with what they trust, and the platform, by which the scopes differ. A front end that keeps what was resolved
     * keeps it for as long as this is what it was.
     *
     * @return what tells those from others
     */
    public static String environment() {
        return MavenRepositoryConfiguration.load().fingerprint() + "\n" + System.getProperty("os.name", "") + "\n" + System.getProperty("os.arch", "")
            + "\n" + System.getProperty("pyronaut.sonatype.snapshots.enabled", "") + "\n" + String.valueOf(System.getenv("PYRONAUT_SONATYPE_SNAPSHOTS"))
            + "\n" + String.valueOf(System.getenv("PYRONAUT_TEST_RESOURCES_DISABLED"));
    }

    /**
     * @return whether the settings of the user have every artifact verified against what they trust: nothing that
     *     was resolved before is then taken for resolved, since the verification is part of a resolution
     */
    public static boolean verifies() {
        return MavenArtifactVerification.requiresResolution();
    }

    /**
     * Resolves scopes of a project.
     *
     * @param request what to resolve, and where
     * @return the class path of each scope, in the order the resolver gives, and what changed in the lock file
     * @throws IOException if the lock file cannot be read or written
     */
    public Resolved resolve(Request request) throws IOException {
        Path root = request.projectDirectory().toAbsolutePath().normalize();
        DependencyLock.Tool tool = new DependencyLock.Tool(request.tool(), request.updateCommand(), request.renewCommand());
        Path lockFile = root.resolve(request.lockFile());
        DependencyLock lock = request.lock() == Lock.CHECK ? DependencyLock.checking(lockFile, tool)
            : DependencyLock.keep(lockFile, tool, request.lock() == Lock.LOCKED, request.lock() == Lock.RENEW);
        MavenRepositoryConfiguration sharedConfiguration = MavenRepositoryConfiguration.load();
        RepositorySystem sharedSystem = AetherSessionFactory.newRepositorySystem();
        try (ChecksumWarningFilter ignored = ChecksumWarningFilter.install()) {
            Map<InstallScope, Future<List<Path>>> resolving = new EnumMap<>(InstallScope.class);
            Map<InstallScope, Future<List<Path>>> elsewhere = new EnumMap<>(InstallScope.class);
            Map<InstallScope, List<Path>> resolved = new EnumMap<>(InstallScope.class);
            Map<InstallScope, List<Path>> sources = new ConcurrentHashMap<>();
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (InstallScope scope : request.scopes()) {
                    boolean withSources = documented.contains(scope);
                    MavenClasspathResolver baseResolver = MavenClasspathResolver.sharing(sharedSystem)
                        .language(language)
                        .withLock(lock)
                        .withConfiguration(sharedConfiguration);
                    MavenClasspathResolver resolver = withSources ? baseResolver : baseResolver.withoutEditorArtifacts();
                    resolving.put(scope, executor.submit(() -> {
                        MavenClasspathResolver.ResolvedScopeDetails details = resolver.resolveScopeDetails(request.model(), scope, request.localRepository(),
                            request.offline(), false, null, root);
                        if (withSources) {
                            sources.put(scope, details.editorArtifacts().stream().map(MavenClasspathResolver.ResolvedEditorArtifact::sourceJar)
                                .filter(Objects::nonNull).distinct().sorted().toList());
                        }
                        return details.classpath();
                    }));
                    // what another platform resolves is resolved for the lock alone, which a check does not write
                    if (request.lock() != Lock.LOCKED && request.lock() != Lock.CHECK && !MavenClasspathResolver.samePlatforms(scope)) {
                        MavenClasspathResolver every = MavenClasspathResolver.sharing(sharedSystem)
                            .language(language)
                            .withoutEditorArtifacts()
                            .everyPlatform()
                            .withLock(lock)
                            .withConfiguration(sharedConfiguration);
                        elsewhere.put(scope, executor.submit(() -> every.resolveScopeDetails(request.model(), scope, request.localRepository(),
                            request.offline(), false, null, root).classpath()));
                    }
                }
                for (Map.Entry<InstallScope, Future<List<Path>>> scope : resolving.entrySet()) {
                    resolved.put(scope.getKey(), await(scope.getValue()));
                }
                for (Map.Entry<InstallScope, Future<List<Path>>> scope : elsewhere.entrySet()) {
                    try {
                        await(scope.getValue());
                    } catch (RuntimeException e) {
                        throw new IllegalStateException(request.lockFile() + " lists what the project resolves on every platform, and what the scope "
                            + scope.getKey().cliValue() + " has on another platform than this one could not be resolved: " + e.getMessage(), e);
                    }
                }
            }
            if (request.lock() == Lock.CHECK) {
                lock.check();
                return new Resolved(resolved, List.of(), List.of(), List.of(), Map.copyOf(sources));
            }
            DependencyLock.Change change = lock.change();
            lock.write();
            return new Resolved(resolved, change.added(), change.removed(), change.republished(), Map.copyOf(sources));
        } finally {
            sharedSystem.shutdown();
        }
    }

    private static List<Path> await(Future<List<Path>> resolving) {
        try {
            return resolving.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dependency resolution was interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    /**
     * How the lock file takes part.
     */
    public enum Lock {
        /**
         * The lock file is kept up to date. What it lists is checked: an artifact that is another file than the one
         * listed fails the resolution, unless it is a snapshot, which is published again under its version. What is
         * resolved and not listed is added, and what is listed and no longer resolved is taken out. The file is
         * written where there is none, and left as it is where nothing changed.
         */
        UPDATE,
        /** Every artifact has to be listed, and be the file that is listed. The lock file is not written. */
        LOCKED,
        /** The lock file is written anew from what was resolved, and what it listed is not checked. */
        RENEW,
        /**
         * What the lock file lists is checked, a snapshot as a release, and the file is not written: a resolution of
         * a part of what the project resolves, as one of a run that leaves test resources out, leaves the lock of the
         * whole as it is, and so cannot take a snapshot that was published again under its version.
         */
        CHECK
    }

    /**
     * What to resolve.
     *
     * @param model            the configuration of the project
     * @param projectDirectory the directory of the project, which relative repositories are resolved against
     * @param localRepository  the local Maven repository
     * @param offline          whether to use what the local repository has and nothing else
     * @param scopes           the scopes: all the scopes of the project that the lock file is of, since what none
     *                         of them resolves is taken out of it
     * @param lockFile         the name of the lock file in the project directory
     * @param lock             how the lock file takes part
     * @param tool             the name of the tool that keeps the lock file, as the file tells of it
     * @param updateCommand    the command a user brings the lock file up to date with
     * @param renewCommand     the command a user writes the lock file anew with
     */
    public record Request(ProjectModel model, Path projectDirectory, Path localRepository, boolean offline, List<InstallScope> scopes, String lockFile, Lock lock,
                          String tool, String updateCommand, String renewCommand) {
    }

    /**
     * What was resolved.
     *
     * @param classpaths  the class path of each scope, in the order the resolver gives
     * @param added       the coordinates of the artifacts that were added to the lock file
     * @param removed     the coordinates of the artifacts that were taken out of the lock file
     * @param republished the coordinates of the snapshots that are other files than the lock file listed
     * @param sources     the jars of sources of the scopes they were asked for, see {@link #withSources}
     */
    public record Resolved(Map<InstallScope, List<Path>> classpaths, List<String> added, List<String> removed, List<String> republished,
                           Map<InstallScope, List<Path>> sources) {

        /**
         * What was resolved where no sources were asked for.
         *
         * @param classpaths  the class path of each scope
         * @param added       the coordinates added to the lock file
         * @param removed     the coordinates taken out of the lock file
         * @param republished the coordinates of the snapshots that are other files
         */
        public Resolved(Map<InstallScope, List<Path>> classpaths, List<String> added, List<String> removed, List<String> republished) {
            this(classpaths, added, removed, republished, Map.of());
        }

        /**
         * @return whether the lock file is as it was
         */
        public boolean lockUnchanged() {
            return added.isEmpty() && removed.isEmpty() && republished.isEmpty();
        }
    }
}
