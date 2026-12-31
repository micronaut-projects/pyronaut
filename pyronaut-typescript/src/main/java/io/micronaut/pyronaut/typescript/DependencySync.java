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
package io.micronaut.pyronaut.typescript;

import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.nativemetadata.ReachabilityMetadata;
import io.micronaut.pyronaut.resolve.GuestLanguage;
import io.micronaut.pyronaut.resolve.InstallScope;
import io.micronaut.pyronaut.resolve.ProjectDependencies;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Dependency resolution, lock status reporting, classpath assembly, GraalVM tool resolution, and reachability metadata
 * selection.
 */
final class DependencySync {

    static final String LOCK_FILE = "micronaut.lock";
    private static final String ARTIFACT = "artifact";
    private static final String RUNTIME = "runtime";
    private static final String SNAPSHOT_SUFFIX = "-SNAPSHOT";
    private static final String SNAPSHOTS_PROPERTY = "pyronaut.sonatype.snapshots.enabled";
    private static final String INSPECTOR = "org.graalvm.tools:chromeinspector-tool";
    private static final Pattern SAFE_VERSION = Pattern.compile("[A-Za-z0-9._-]+");

    private DependencySync() {
    }

    static int sync(Project project, Libraries libraries, CliOptions options, JvmCommand jvm, boolean declarations, boolean forAnother)
        throws IOException, InterruptedException {
        long started = System.nanoTime();
        boolean resolved = new Resolution(project, libraries, options).resolve();
        jvm.timed(resolved ? "dependencies (as resolved before)" : "dependencies resolved", started);
        if (!forAnother) {
            int libsStatus = TypeScriptCompiler.compileLibraries(libraries, options, jvm);
            if (libsStatus != 0) {
                return libsStatus;
            }
        }
        return declarations ? compileDeclarations(project, libraries, jvm) : 0;
    }

    // Compiles the sources and the tests for the declarations an editor reads: sources or tests that do not compile
    // are said, and leave what the editor reads written
    private static int compileDeclarations(Project project, Libraries libraries, JvmCommand jvm) throws IOException, InterruptedException {
        List<Path> runtimeClasspath = classpath(project, libraries, RUNTIME);
        AtomicBoolean sourceErrors = new AtomicBoolean();
        int compiled = TypeScriptCompiler.compile(project, libraries, jvm, "main", project.sources(), runtimeClasspath, true, sourceErrors);
        boolean ofTests = compiled == 0;
        if (ofTests && Files.isDirectory(project.tests())) {
            if (NodeModules.resolvePackage(project.directory(), "vitest") == null) {
                System.err.println(JvmCommand.LOG_PREFIX + "The tests are not compiled, and an editor is not told of them: vitest is not installed. Add it to the devDependencies of "
                    + Project.FILE_NAME + ".");
            } else {
                compiled = compileTests(project, libraries, jvm, sourceErrors);
            }
        }
        EditorConfiguration.write(project, runtimeClasspath);
        // what does not compile is the sources' only where the compiler said so of them: a compiler that failed of
        // itself, or could not start, wrote no declarations, and those of an earlier run would stand for them
        if (compiled == 0 || !sourceErrors.get() || !Files.isRegularFile(project.work(ofTests ? "test" : "main").resolve("tsconfig.editor.json"))) {
            return compiled;
        }
        if (ofTests) {
            System.err.println(JvmCommand.LOG_PREFIX + "The tests do not compile. The declarations an editor reads of them are written; `micronaut test` fails until they compile.");
        } else {
            System.err.println(JvmCommand.LOG_PREFIX + "The sources do not compile. The dependencies are resolved and the declarations of the Java API are written; `micronaut build` fails until the sources compile.");
        }
        return 0;
    }

    private static int compileTests(Project project, Libraries libraries, JvmCommand jvm, AtomicBoolean sourceErrors) throws IOException, InterruptedException {
        List<Path> against = new ArrayList<>();
        against.add(project.classes("main"));
        against.addAll(classpath(project, libraries, "test"));
        return TypeScriptCompiler.compile(project, libraries, jvm, "test", project.tests(), against, false, sourceErrors);
    }

    static void validateRepositories(Project project, Path localRepository) {
        List<String> repositories = project.model().settings().repositories();
        if (repositories == null) {
            return;
        }
        Path normalizedLocal = realOrNormalized(localRepository);
        for (String repository : repositories) {
            Path directory = resolveRepositoryPath(project.directory(), repository);
            if (directory != null && realOrNormalized(directory).equals(normalizedLocal)) {
                throw new IllegalStateException("The repository " + repository
                    + " is the local Maven repository the artifacts are resolved into: name another with --local-repository or MICRONAUT_LOCAL_REPOSITORY, or leave the repository out");
            }
        }
    }

    static Path resolveRepositoryPath(Path projectDirectory, String repository) {
        if (repository == null || repository.isBlank()) {
            return null;
        }
        if (repository.startsWith("file:")) {
            URI uri = URI.create(repository);
            if (uri.isOpaque()) {
                return projectDirectory.resolve(uri.getSchemeSpecificPart()).normalize();
            }
            return Path.of(uri);
        }
        return repository.contains("://") ? null : projectDirectory.resolve(repository).normalize();
    }

    static Path localRepository(CliOptions options) {
        if (options.localRepository() != null) {
            return options.localRepository().toAbsolutePath().normalize();
        }
        String named = System.getenv("MICRONAUT_LOCAL_REPOSITORY");
        if (named == null || named.isBlank()) {
            named = System.getProperty("maven.repo.local");
        }
        return (named == null || named.isBlank() ? Path.of(System.getProperty("user.home"), ".m2", "repository") : Path.of(named))
            .toAbsolutePath().normalize();
    }

    /**
     * --locked checks against the lock, --update records it anew, and otherwise it is kept up to date. A run that
     * PYRONAUT_TEST_RESOURCES_DISABLED leaves test resources out of resolves less than the project does: the lock is
     * checked and not written, so that it keeps what the project resolves for the runs that have them.
     *
     * @param options              what the command was asked
     * @param testResourcesLeftOut whether the project has test resources that this run leaves out
     * @return how the lock takes part in the resolution
     */
    static ProjectDependencies.Lock lockMode(CliOptions options, boolean testResourcesLeftOut) {
        if (options.locked()) {
            return ProjectDependencies.Lock.LOCKED;
        }
        if (testResourcesLeftOut) {
            if (options.update()) {
                throw new IllegalStateException("PYRONAUT_TEST_RESOURCES_DISABLED leaves test resources out of what is resolved, and " + LOCK_FILE
                    + " would be recorded without them: run `micronaut sync --update` without it");
            }
            return ProjectDependencies.Lock.CHECK;
        }
        return options.update() ? ProjectDependencies.Lock.RENEW : ProjectDependencies.Lock.UPDATE;
    }

    static Optional<String> lockChanged(ProjectDependencies.Resolved dependencies, boolean locked) {
        if (dependencies.lockUnchanged()) {
            return Optional.empty();
        }
        if (!locked) {
            return Optional.of(LOCK_FILE + " written: " + counted(dependencies.added().size(), ARTIFACT));
        }
        List<String> changes = new ArrayList<>();
        if (!dependencies.added().isEmpty()) {
            changes.add(counted(dependencies.added().size(), ARTIFACT) + " added");
        }
        if (!dependencies.removed().isEmpty()) {
            changes.add(counted(dependencies.removed().size(), ARTIFACT) + " removed");
        }
        if (!dependencies.republished().isEmpty()) {
            changes.add(counted(dependencies.republished().size(), "snapshot") + " published again");
        }
        return Optional.of(LOCK_FILE + " updated: " + String.join(", ", changes));
    }

    static String artifacts(List<Path> lists) throws IOException {
        StringBuilder artifacts = new StringBuilder();
        Set<String> told = new LinkedHashSet<>();
        for (Path list : lists) {
            for (String line : Files.readAllLines(list)) {
                if (line.isBlank() || !told.add(line)) {
                    continue;
                }
                artifacts.append(line).append(' ');
                try {
                    Path artifact = Path.of(line);
                    artifacts.append(Files.size(artifact)).append(' ').append(Files.getLastModifiedTime(artifact).toMillis());
                } catch (IOException | RuntimeException _) {
                    artifacts.append("missing");
                }
                artifacts.append('\n');
            }
        }
        return artifacts.toString();
    }

    // An artifact of the build scope that is there in another version is left out: one with a classifier of its own,
    // such as example-1.0-processor.jar beside example-1.0.jar, is another artifact
    static List<Path> withBuildScope(List<Path> classpath, List<Path> build) {
        List<Path> launched = new ArrayList<>(classpath);
        Set<String> artifacts = new LinkedHashSet<>();
        classpath.forEach(entry -> artifacts.add(artifact(entry)));
        for (Path entry : build) {
            if (artifacts.add(artifact(entry))) {
                launched.add(entry);
            }
        }
        return launched;
    }

    static List<Path> classpath(Project project, Libraries libraries, String scope) throws IOException {
        Path file = project.classpathFile(scope);
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("The dependencies of the project are not resolved: run `micronaut sync`");
        }
        List<Path> resolved = Files.readAllLines(file).stream().filter(line -> !line.isBlank()).map(Path::of).toList();
        if (libraries.isEmpty() || !Set.of(RUNTIME, "development-runtime", "test").contains(scope)) {
            return resolved;
        }
        List<Path> entries = new ArrayList<>(libraries.classpath());
        entries.addAll(resolved);
        return entries;
    }

    static List<Path> inspector(Project project, CliOptions options, List<Path> classpath) throws IOException {
        if (options.inspect() == null) {
            return List.of();
        }
        return graalTool(project, options, classpath, "inspect", INSPECTOR, "micronaut dev --inspect", "an inspector");
    }

    static List<Path> graalTool(Project project, CliOptions options, List<Path> classpath, String name, String module, String command, String described) throws IOException {
        String version = null;
        for (Path entry : classpath) {
            Path directory = entry.getParent();
            if (directory != null && directory.getParent() != null && directory.getParent().getFileName() != null
                && directory.getParent().getFileName().toString().equals("polyglot")
                && entry.getFileName() != null && entry.getFileName().toString().startsWith("polyglot-")) {
                version = directory.getFileName().toString();
            }
        }
        if (version == null) {
            throw new IllegalStateException("The application has no GraalVM on its class path that " + described + " could be added for");
        }
        List<Path> entries = resolvedBeside(project, options, name + "-" + version, name, module + ":" + version, command);
        Set<String> has = new LinkedHashSet<>();
        classpath.forEach(entry -> has.add(artifact(entry)));
        return entries.stream().filter(entry -> has.add(artifact(entry))).toList();
    }

    static ReachabilityMetadata.Selection reachabilityMetadata(Project project, CliOptions options, List<Path> runtime) throws IOException {
        ProjectModel.Build build = project.model().settings().build();
        ProjectModel.Metadata named = build == null ? null : build.metadata();
        if (named != null && Boolean.FALSE.equals(named.enabled())) {
            return ReachabilityMetadata.Selection.NONE;
        }
        String version = metadataVersion(named);
        Path extracted = project.state().resolve("native").resolve("reachability-metadata-" + version);
        if (!Files.isDirectory(extracted)) {
            Path archive = resolvedBeside(project, options, "native-metadata-" + version, "native-metadata", ReachabilityMetadata.coordinates(version),
                "micronaut build --format native").stream()
                .filter(entry -> entry.getFileName() != null && entry.getFileName().toString().endsWith("-repository.zip")).findFirst()
                .orElseThrow(() -> new IllegalStateException("The reachability metadata " + version + " was resolved without its archive"));
            try (InputStream content = Files.newInputStream(archive)) {
                ReachabilityMetadata.extract(content, extracted);
            }
        }
        Set<String> without = named == null || named.excludedModules() == null ? Set.of() : Set.copyOf(named.excludedModules());
        List<String> artifacts = new ArrayList<>();
        for (Path entry : runtime) {
            String coordinates = coordinates(options, entry);
            if (coordinates != null && !without.contains(coordinates.substring(0, coordinates.lastIndexOf(':')))) {
                artifacts.add(coordinates);
            }
        }
        return ReachabilityMetadata.select(extracted, artifacts);
    }

    static String metadataVersion(ProjectModel.Metadata named) {
        if (named == null || named.version() == null || named.version().isBlank()) {
            return CommandVersions.REACHABILITY_METADATA;
        }
        String version = named.version().strip();
        if (!SAFE_VERSION.matcher(version).matches() || version.contains("..")) {
            throw new IllegalArgumentException("Invalid build.metadata.version: " + version);
        }
        return version;
    }

    static String coordinates(CliOptions options, Path entry) {
        Path repository = realOrNormalized(localRepository(options));
        Path file = realOrNormalized(entry);
        if (!file.startsWith(repository) || !Files.isRegularFile(file)) {
            return null;
        }
        Path relative = repository.relativize(file);
        int names = relative.getNameCount();
        if (names < 4) {
            return null;
        }
        String version = relative.getName(names - 2).toString();
        String artifact = relative.getName(names - 3).toString();
        StringBuilder group = new StringBuilder();
        for (int i = 0; i < names - 3; i++) {
            if (i > 0) {
                group.append('.');
            }
            group.append(relative.getName(i));
        }
        return group + ":" + artifact + ":" + version;
    }

    private static List<Path> resolvedBeside(Project project, CliOptions options, String name, String lockName, String coordinates, String command) throws IOException {
        Path resolved = project.classpathFile(name);
        List<Path> entries = Files.isRegularFile(resolved) ? Files.readAllLines(resolved).stream().filter(line -> !line.isBlank()).map(Path::of).toList() : List.of();
        if (entries.isEmpty() || !entries.stream().allMatch(Files::isRegularFile)) {
            ProjectModel.Settings settings = project.model().settings();
            ProjectModel.Dependencies own = settings.dependencies();
            ProjectModel.Dependencies tool = new ProjectModel.Dependencies(List.of(coordinates), List.of(), List.of(), List.of(), own.boms(), own.exclusions(),
                own.artifactExclusions());
            ProjectModel model = new ProjectModel(project.model().project(), project.model().buildSystem(), new ProjectModel.Settings(settings.coreVersion(), settings.platformVersion(),
                settings.repositories(), settings.packaging(), tool, settings.run(), settings.controlPanel(), settings.build(), settings.test(), settings.sources(), settings.toolchain(),
                settings.validation(), settings.testResources(), settings.controlPanelConfigured(), settings.language()));
            Path lock = project.state().resolve("resolved").resolve(lockName + ".lock");
            entries = new ProjectDependencies(GuestLanguage.TYPESCRIPT).resolve(new ProjectDependencies.Request(model, project.directory(), localRepository(options), options.offline(),
                List.of(InstallScope.RUNTIME), project.directory().relativize(lock).toString(), ProjectDependencies.Lock.RENEW, "Micronaut", command,
                command)).classpaths().getOrDefault(InstallScope.RUNTIME, List.of());
            JvmCommand.write(resolved, lines(entries));
        }
        return entries;
    }

    /**
     * @param project         the project
     * @param libraries       the libraries of the project
     * @param options         what the command was asked
     * @param lock            the lock of the project, which may not be there
     * @param localRepository the local Maven repository
     * @param lists           the files that list what each scope resolved to
     * @return the digest of what a resolution was made from and of the artifacts it listed, which the next run
     *     compares to take what was resolved as it is
     * @throws IOException if the lock or a list cannot be read
     */
    static String resolutionStamp(Project project, Libraries libraries, CliOptions options, Path lock, Path localRepository, List<Path> lists) throws IOException {
        return resolutionStamp(project, libraries, options, lock, localRepository, lists, ProjectDependencies.environment());
    }

    // with the settings the resolution read
    private static String resolutionStamp(Project project, Libraries libraries, CliOptions options, Path lock, Path localRepository, List<Path> lists,
        String environment) throws IOException {
        return JvmCommand.digest(inputs(project, libraries, options, lock, localRepository, environment) + "\n" + artifacts(lists));
    }

    private static String inputs(Project project, Libraries libraries, CliOptions options, Path lock, Path localRepository, String environment)
        throws IOException {
        return project.described() + "\n" + libraries.described() + "\n"
            + (Files.isRegularFile(lock) ? Files.readString(lock) : "") + "\n" + localRepository + "\n" + options.offline() + options.locked() + "\n" + GuestLanguage.TYPESCRIPT
            + "\n" + environment + "\n" + JvmCommand.installed();
    }

    // A list of paths, a line each
    private static String lines(List<Path> paths) {
        return String.join("\n", paths.stream().map(Path::toString).toList()) + "\n";
    }

    // The directory of an artifact in a Maven repository, above that of its version, with the classifier of the file,
    // or the entry itself
    private static String artifact(Path entry) {
        Path version = entry.getParent();
        String name = entry.getFileName().toString();
        if (version == null || version.getParent() == null || !name.endsWith(".jar")) {
            return entry.toString();
        }
        Path artifact = version.getParent();
        String rest = name.substring(0, name.length() - ".jar".length());
        String artifactId = artifact.getFileName().toString();
        if (rest.startsWith(artifactId + "-")) {
            rest = rest.substring(artifactId.length() + 1);
        }
        String versionName = version.getFileName().toString();
        if (rest.startsWith(versionName)) {
            rest = rest.substring(versionName.length());
        } else if (versionName.endsWith(SNAPSHOT_SUFFIX)) {
            // a snapshot the repository keeps under its time stamp, as 1.0-20261209.101500-3
            java.util.regex.Matcher stamped = Pattern.compile(
                Pattern.quote(versionName.substring(0, versionName.length() - SNAPSHOT_SUFFIX.length())) + "-\\d{8}\\.\\d{6}-\\d+").matcher(rest);
            if (stamped.lookingAt()) {
                rest = rest.substring(stamped.end());
            }
        }
        return artifact + java.io.File.pathSeparator + rest;
    }

    private static Path realOrNormalized(Path path) {
        try {
            return Files.exists(path) ? path.toRealPath() : path.toAbsolutePath().normalize();
        } catch (IOException _) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static String counted(int count, String what) {
        return count + " " + what + (count == 1 ? "" : "s");
    }

    /**
     * What a sync resolves the dependencies of the project for, and the files it writes what they resolved to in:
     * a class path for each scope, and the sources of those an editor shows the documentation of.
     */
    private static final class Resolution {
        private final Project project;
        private final Libraries libraries;
        private final CliOptions options;
        private final Path lock;
        private final Path localRepository;
        private final List<InstallScope> scopes = new ArrayList<>(List.of(InstallScope.BUILD, InstallScope.RUNTIME, InstallScope.DEVELOPMENT_RUNTIME,
            InstallScope.TEST));
        private final Set<InstallScope> documented = EnumSet.of(InstallScope.RUNTIME, InstallScope.TEST);
        private final Path stamp;
        private final List<Path> lists;
        // the settings the resolution reads, read once: a change made while it downloads is a change the next run
        // resolves again for
        private String environment;

        private Resolution(Project project, Libraries libraries, CliOptions options) {
            this.project = project;
            this.libraries = libraries;
            this.options = options;
            this.lock = project.directory().resolve(LOCK_FILE);
            this.localRepository = localRepository(options);
            if (project.testResources()) {
                scopes.add(InstallScope.TEST_RESOURCES_SERVER);
            }
            this.stamp = project.state().resolve("resolved").resolve("sync.sha256");
            // in the order of the scopes, which the stamp is written in: an unchanged project keeps its stamp from
            // run to run
            this.lists = new ArrayList<>(scopes.stream().map(scope -> project.classpathFile(scope.cliValue())).toList());
            documented.forEach(scope -> lists.add(project.sourcesFile(scope.cliValue())));
        }

        /**
         * Resolves the dependencies where what they are resolved from changed since they were. The snapshot
         * repository is searched only where the environment asks for it.
         *
         * @return whether they were resolved before
         */
        private boolean resolve() throws IOException {
            validateRepositories(project, localRepository);
            boolean setSnapshotsProperty = System.getProperty(SNAPSHOTS_PROPERTY) == null && System.getenv("PYRONAUT_SONATYPE_SNAPSHOTS") == null;
            if (setSnapshotsProperty) {
                System.setProperty(SNAPSHOTS_PROPERTY, "false");
            }
            try {
                environment = ProjectDependencies.environment();
                if (resolvedBefore()) {
                    return true;
                }
                resolveAndWrite();
                return false;
            } finally {
                if (setSnapshotsProperty) {
                    System.clearProperty(SNAPSHOTS_PROPERTY);
                }
            }
        }

        // Whether the lists are those of what the project resolves from now: a run that asks to resolve again,
        // or to verify, resolves
        private boolean resolvedBefore() throws IOException {
            return !options.update() && !options.locked() && !ProjectDependencies.verifies()
                && Files.isRegularFile(stamp) && lists.stream().allMatch(Files::isRegularFile)
                && Files.readString(stamp).equals(stamp());
        }

        private void resolveAndWrite() throws IOException {
            ProjectDependencies.Lock mode = lockMode(options, project.testResources() && MicronautMain.testResourcesDisabled(System::getenv));
            boolean locked = Files.isRegularFile(lock);
            ProjectDependencies.Resolved dependencies = new ProjectDependencies(GuestLanguage.TYPESCRIPT).withSources(documented).resolve(
                new ProjectDependencies.Request(libraries.merged(project.model()), project.directory(), localRepository, options.offline(), scopes, LOCK_FILE, mode,
                    "Micronaut", "micronaut sync", "micronaut sync --update"));
            lockChanged(dependencies, locked && !options.update()).ifPresent(change -> System.err.println(JvmCommand.LOG_PREFIX + change));
            Files.createDirectories(stamp.getParent());
            for (var scope : dependencies.classpaths().entrySet()) {
                JvmCommand.write(project.classpathFile(scope.getKey().cliValue()), lines(scope.getValue()));
            }
            for (InstallScope scope : documented) {
                JvmCommand.write(project.sourcesFile(scope.cliValue()), lines(dependencies.sources().getOrDefault(scope, List.of())));
            }
            JvmCommand.write(stamp, stamp());
        }

        private String stamp() throws IOException {
            return resolutionStamp(project, libraries, options, lock, localRepository, lists, environment);
        }
    }
}
