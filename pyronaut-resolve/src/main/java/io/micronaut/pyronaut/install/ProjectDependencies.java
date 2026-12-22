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
package io.micronaut.pyronaut.install;

import io.micronaut.pyronaut.config.model.PyprojectModel;

import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Resolves the Maven dependencies of a project of any guest language: the entry point of the resolver for a front
 * end that is not Pyronaut's installer. The versions come from the BOMs the model names, the artifacts go to a
 * local Maven repository, and a lock file records or checks them, as for a Python project. What differs between
 * languages is the modules of the {@link GuestLanguage} and the name of the lock file.
 */
public final class ProjectDependencies {

    private final GuestLanguage language;

    /**
     * @param language the language of the project
     */
    public ProjectDependencies(GuestLanguage language) {
        this.language = language;
    }

    /**
     * @return the fingerprint of the Maven settings of the user a resolution reads, such as its repositories and
     *     version overrides, which changes where they do
     */
    public static String mavenSettingsFingerprint() {
        return MavenRepositoryConfiguration.load().fingerprint();
    }

    /**
     * Resolves scopes of a project.
     *
     * @param request what to resolve, and where
     * @return the class path of each scope, in the order the resolver gives
     * @throws IOException if the lock file cannot be read or written
     */
    public Map<InstallScope, List<Path>> resolve(Request request) throws IOException {
        Path root = request.projectDirectory().toAbsolutePath().normalize();
        // a lock recorded is of this resolution alone, written once every scope resolved: an artifact no longer
        // resolved leaves it
        DependencyLock lock = request.lock() == Lock.RECORD
            ? DependencyLock.recordAnew(root.resolve(request.lockFile()))
            : DependencyLock.open(root.resolve(request.lockFile()), false, request.lock() == Lock.LOCKED, null);
        // the lock is this request's alone, handed to each of its resolvers: another resolution of the process,
        // for another project, records in and checks against its own
        try (var _ = ChecksumWarningFilter.install()) {
            Map<InstallScope, Future<List<Path>>> resolving = new EnumMap<>(InstallScope.class);
            Map<InstallScope, List<Path>> resolved = new EnumMap<>(InstallScope.class);
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (InstallScope scope : request.scopes()) {
                    // a resolver for each scope, as the installer has: none of its state is shared
                    MavenClasspathResolver resolver = new MavenClasspathResolver().language(language).lock(lock);
                    resolving.put(scope, executor.submit(() -> resolver.resolveScopeDetails(request.model(), scope, request.localRepository(),
                        request.offline(), false, null, root).classpath()));
                }
                for (Map.Entry<InstallScope, Future<List<Path>>> scope : resolving.entrySet()) {
                    try {
                        resolved.put(scope.getKey(), scope.getValue().get());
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
            }
            lock.write();
            return resolved;
        }
    }

    /**
     * How the lock file takes part.
     */
    public enum Lock {
        /** What the lock file lists is checked, where there is one. */
        VERIFY,
        /** Every artifact has to be listed. */
        LOCKED,
        /** The lock file is written anew from what was resolved, once every scope resolved. */
        RECORD
    }

    /**
     * What to resolve.
     *
     * @param model            the configuration of the project
     * @param projectDirectory the directory of the project, which relative repositories are resolved against
     * @param localRepository  the local Maven repository
     * @param offline          whether to use what the local repository has and nothing else
     * @param scopes           the scopes
     * @param lockFile         the name of the lock file in the project directory
     * @param lock             how the lock file takes part
     */
    public record Request(PyprojectModel model, Path projectDirectory, Path localRepository, boolean offline, List<InstallScope> scopes, String lockFile, Lock lock) {
    }
}
