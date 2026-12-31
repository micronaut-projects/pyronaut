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

import io.micronaut.pyronaut.config.model.ProjectJsonSchemaGenerator;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.dev.launch.DevLaunchManifest;
import io.micronaut.pyronaut.dev.launch.RelaunchMarker;
import io.micronaut.pyronaut.resolve.GuestLanguage;
import io.micronaut.pyronaut.resolve.InstallScope;
import io.micronaut.pyronaut.resolve.ProjectDependencies;
import io.micronaut.pyronaut.jarbuild.FatJarPackager;
import io.micronaut.pyronaut.jarbuild.FatJarRequest;
import io.micronaut.pyronaut.toolchain.JavaToolchain;
import io.micronaut.pyronaut.toolchain.Jdk;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The command of a TypeScript project: {@code micronaut sync | build | run | dev | test | clean}.
 *
 * <p>It reads the {@code package.json} of the project, resolves the Java dependencies its {@code "micronaut"} field
 * names with the resolver of Pyronaut, and then starts what does the work in a JVM of its own, from the class paths
 * it resolved: the compile tool of {@code micronaut-inject-typescript} for a build, and the launcher of
 * {@code micronaut-dev} for development mode and for the tests, which watches, compiles and reloads by itself. The
 * npm packages are whatever package manager installed them: the command reads {@code node_modules} and installs
 * nothing there.</p>
 */
public final class MicronautMain {

    // what is kept of what a tool says, which is told as it is said in any case
    static final int MAX_HEARD_LINES = 10_000;
    // not a status of a process: the project file changed under a running launcher
    static final int RESTART = -2;
    private static final String LOCK_FILE = "micronaut.lock";
    // the files the command wrote outside what it keeps for the project, a path relative to the project on each line
    private static final String OUTPUTS_FILE = "outputs.txt";
    private static final String COMPILE_TOOL = "io.micronaut.typescript.tool.TypeScriptCompile";
    // the start of an error of the sources, as the compile tool reports one: a path can start with a drive of Windows
    private static final Pattern SOURCE_DIAGNOSTIC = Pattern.compile("^(?:error: |(?:[A-Za-z]:)?[^\\s:][^:]*(?:\\(\\d+,\\d+\\)|:\\d+): )");
    private static final String NPM_TOOL = "io.micronaut.typescript.tool.NpmPackages";
    private static final String GUEST_LAUNCHER = "io.micronaut.pyronaut.dev.launch.GuestDevMain";
    private static final String LAUNCH_JAR = "micronaut-pyronaut-dev-launch";
    private static final String JAR_TOOL = "io.micronaut.pyronaut.jarbuild.PyronautJarBuildMain";
    private static final String BUILD = "build";
    private static final String RUNTIME = "runtime";
    private static final String ERROR_PREFIX = "micronaut: ";
    private static final String TRACE_ENV = "MICRONAUT_TRACE";
    private static final String LOG_PREFIX = "[micronaut] ";
    private static final String RESTARTING = " changed: resolving the dependencies and starting again";
    private static final String CHILD_THREAD = "micronaut-child";
    private static final String NATIVE_IMAGE_CODE = "org.graalvm.nativeimage.imagecode";
    private static final String VITEST = "vitest";
    private static final String ARTIFACT = "artifact";
    private static final String USAGE = """
        Usage: micronaut <command> [options] [-- arguments of the application]

          sync    Resolves the Java dependencies, brings micronaut.lock up to date with them, and writes
                  the declarations of the Java API with the tsconfig.json an editor reads
          build   Compiles the sources and writes dist/<name>-<version>.jar
          run     Compiles the sources and runs the application
          dev     Runs the application in development mode: an edit is compiled and served
          test    Runs the tests; --watch runs them again after each edit
          clean   Removes what the command wrote

          --project-dir <dir>        The project, the working directory by default
          --local-repository <dir>   The local Maven repository: MICRONAUT_LOCAL_REPOSITORY, or else
                                     ~/.m2/repository
          --offline                  Resolves from the local Maven repository alone
          --update                   Resolves again and writes micronaut.lock anew, whatever it lists
          --locked                   Fails if an artifact is not in micronaut.lock, and leaves the file
                                     as it is
          --timings                  Says how long each step took
        """;

    private final Project project;
    private final Options options;
    // when the project file was written as it was read: development mode starts again for an edit after it
    private final long projectWritten;
    private Jdk jdk;
    // whether the last compilation that failed reported errors of the sources and nothing else
    private boolean compiledWithSourceErrors;

    private MicronautMain(Project project, Options options, long projectWritten) {
        this.project = project;
        this.options = options;
        this.projectWritten = projectWritten;
    }

    /**
     * @param options the options of the command
     * @return the command of the project as its file is now. The time the file was written is taken before it is
     *     read, so that an edit while it is read and its dependencies resolved is one development mode starts again
     *     for.
     * @throws IOException if the project cannot be read
     */
    static MicronautMain load(Options options) throws IOException {
        Path file = options.projectDirectory().resolve(Project.FILE_NAME);
        long written = Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : -1;
        return new MicronautMain(Project.load(options.projectDirectory()), options, written);
    }

    /**
     * @return when the project file was written as it was read
     */
    long projectWritten() {
        return projectWritten;
    }

    /**
     * @param args the command, its options, and after {@code --} the arguments of the application
     */
    public static void main(String[] args) {
        // Whoever started the command has gone: a script of package.json whose npm was stopped, a terminal that was
        // closed. Such a stop reaches npm and not what npm started, so the command ends itself, and with it the
        // application it runs.
        ProcessHandle.current().parent().ifPresent(parent -> parent.onExit().thenRun(() -> System.exit(143)));
        System.exit(run(args));
    }

    static int run(String[] args) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.print(USAGE);
            return 2;
        }
        if (options.command().equals("help")) {
            System.out.print(USAGE);
            return 0;
        }
        try {
            MicronautMain main = load(options);
            return switch (options.command()) {
                case "sync" -> main.sync(true);
                case BUILD -> main.build();
                case "run" -> main.runApplication();
                case "dev" -> {
                    int ended = main.dev(false);
                    while (ended == RESTART) {
                        // the project file changed: read again, resolved again, and a process with the new class path
                        ended = load(options).dev(true);
                    }
                    yield ended;
                }
                case "test" -> {
                    int ended = main.test(false);
                    while (ended == RESTART) {
                        ended = load(options).test(true);
                    }
                    yield ended;
                }
                case "clean" -> main.clean();
                default -> {
                    System.err.println("Unknown command: " + options.command());
                    System.err.print(USAGE);
                    yield 2;
                }
            };
        } catch (IllegalArgumentException | IllegalStateException e) {
            System.err.println(ERROR_PREFIX + e.getMessage());
            return 8;
        } catch (IOException e) {
            System.err.println(ERROR_PREFIX + e);
            return 10;
        } catch (RuntimeException e) {
            // what the resolver and the model say of a project is said in their message: a dependency that no
            // repository has, a key the configuration does not know
            System.err.println(ERROR_PREFIX + (e.getMessage() == null ? e : e.getMessage()));
            if (System.getenv(TRACE_ENV) != null) {
                e.printStackTrace(System.err);
            }
            return 4;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return 130;
        }
    }

    // Resolves the scopes of the project, unless the last resolution was of the same package.json, lock and
    // repository and the artifacts it listed are still the files they were. The class path of each scope is kept as a file with a path on each line.
    private int sync(boolean declarations) throws IOException, InterruptedException {
        long started = System.nanoTime();
        // --update records the lock anew, and it replaces the one there only once every scope resolved: a
        // resolution that fails, offline or against a repository that is wrong, leaves the last lock that worked
        Path lock = project.directory().resolve(LOCK_FILE);
        Path localRepository = localRepository();
        // The resolver adds the snapshot repository of Sonatype, and Maven's local repository as a repository, for a
        // snapshot of Micronaut Core. A project of this command resolves from the repositories it names and no
        // other, unless it asks: what it locks is then what it named.
        if (System.getProperty("pyronaut.sonatype.snapshots.enabled") == null && System.getenv("PYRONAUT_SONATYPE_SNAPSHOTS") == null) {
            System.setProperty("pyronaut.sonatype.snapshots.enabled", "false");
        }
        checkRepositories(localRepository);
        List<InstallScope> scopes = List.of(InstallScope.BUILD, InstallScope.RUNTIME, InstallScope.DEVELOPMENT_RUNTIME, InstallScope.TEST);
        Path stamp = project.state().resolve("resolved").resolve("sync.sha256");
        List<Path> lists = scopes.stream().map(scope -> project.classpathFile(scope.cliValue())).toList();
        // the settings are read once, as the resolution reads them: a change made while it downloads is a change the
        // next run resolves again for
        String environment = ProjectDependencies.environment();
        // With --locked nothing is taken as resolved before: every artifact is checked against the lock each time,
        // which is what the option promises. Otherwise what was resolved stands while the class paths list the
        // files they listed: an artifact that was deleted from the local repository, or replaced there, is
        // resolved again, and checked against the lock where there is one. Nor is anything taken as resolved
        // where the settings of the user have every artifact verified: that is done by a resolution.
        boolean resolved = !options.update() && !options.locked() && !ProjectDependencies.verifies() && Files.isRegularFile(stamp) && lists.stream().allMatch(Files::isRegularFile)
            && Files.readString(stamp).equals(syncStamp(project, options, lock, localRepository, lists, environment));
        if (!resolved) {
            // The lock is of what the project resolves: an edit of the dependencies adds to it and takes out of
            // it, so that the next run checks what this one resolved. With --locked nothing is written, and an
            // artifact that is not listed fails the run.
            boolean locked = Files.isRegularFile(lock);
            ProjectDependencies.Resolved dependencies = new ProjectDependencies(GuestLanguage.TYPESCRIPT).resolve(
                new ProjectDependencies.Request(project.model(), project.directory(), localRepository, options.offline(), scopes, LOCK_FILE, lockMode(),
                    "Micronaut", "micronaut sync", "micronaut sync --update"));
            lockChanged(dependencies, locked && !options.update()).ifPresent(change -> System.err.println(LOG_PREFIX + change));
            Files.createDirectories(stamp.getParent());
            for (Map.Entry<InstallScope, List<Path>> scope : dependencies.classpaths().entrySet()) {
                write(project.classpathFile(scope.getKey().cliValue()), String.join("\n", scope.getValue().stream().map(Path::toString).toList()) + "\n");
            }
            // the lock may have been written just now: the stamp is of what the next run will read
            write(stamp, syncStamp(project, options, lock, localRepository, lists, environment));
        }
        timed(resolved ? "dependencies (as resolved before)" : "dependencies resolved", started);
        if (declarations) {
            // The declarations of the Java API are written by a compilation, which also says what does not compile.
            // That the sources do not compile is said and does not fail this step: it is the one npm runs when a
            // project is installed, and a project is installed to be worked on, with the errors it has.
            int compiled = compile("main", project.sources(), classpath(RUNTIME));
            writeEditorConfiguration();
            // what does not compile is the sources' only where the compiler said so of them: a compiler that failed
            // of itself, or could not start, wrote no declarations, and those of an earlier run would stand for them
            if (compiled != 0 && compiledWithSourceErrors && Files.isRegularFile(project.work("main").resolve("tsconfig.editor.json"))) {
                System.err.println(LOG_PREFIX + "The sources do not compile. The dependencies are resolved and the declarations of the Java API are written; `micronaut build` fails until the sources compile.");
                return 0;
            }
            return compiled;
        }
        return 0;
    }

    // A repository that is the local repository would be copied onto itself
    private void checkRepositories(Path localRepository) {
        List<String> repositories = project.model().settings().repositories();
        for (String repository : repositories == null ? List.<String>of() : repositories) {
            Path directory = repositoryDirectory(repository);
            if (directory != null && directory.toAbsolutePath().normalize().equals(localRepository.toAbsolutePath().normalize())) {
                throw new IllegalStateException("The repository " + repository + " is the local Maven repository the artifacts are resolved into: name another with --local-repository or MICRONAUT_LOCAL_REPOSITORY, or leave the repository out");
            }
        }
    }

    // The directory a repository is, named by a file: address or by its path, which is the project's where it is
    // relative; null for a repository that is no directory
    private Path repositoryDirectory(String repository) {
        if (repository.startsWith("file:")) {
            return Path.of(java.net.URI.create(repository));
        }
        return repository.contains("://") ? null : project.directory().resolve(repository);
    }

    /**
     * What a resolution was made from: what the project file says of the project, and not its scripts or how it is
     * laid out; the lock, the repository and how it was asked for; what no project file says, the settings of Maven
     * the user has, the platform, and this command, another version of which may give a scope other modules; and
     * the artifacts the class paths list.
     *
     * @param project         the project
     * @param options         what the command was asked
     * @param lock            the lock of the project, which may not be there
     * @param localRepository the local Maven repository
     * @param lists           the files that list the class path of a scope each
     * @return the digest of what a resolution depends on
     * @throws IOException if the lock or a list cannot be read
     */
    static String syncStamp(Project project, Options options, Path lock, Path localRepository, List<Path> lists) throws IOException {
        return syncStamp(project, options, lock, localRepository, lists, ProjectDependencies.environment());
    }

    // with the settings the resolution read
    private static String syncStamp(Project project, Options options, Path lock, Path localRepository, List<Path> lists, String environment)
        throws IOException {
        return digest(project.described() + "\n"
            + (Files.isRegularFile(lock) ? Files.readString(lock) : "") + "\n" + localRepository + "\n" + options.offline() + options.locked() + "\n" + GuestLanguage.TYPESCRIPT
            + "\n" + environment + "\n" + installed() + "\n" + artifacts(lists));
    }

    // --locked checks against the lock, --update records it anew, and otherwise it is kept up to date
    private ProjectDependencies.Lock lockMode() {
        if (options.locked()) {
            return ProjectDependencies.Lock.LOCKED;
        }
        return options.update() ? ProjectDependencies.Lock.RENEW : ProjectDependencies.Lock.UPDATE;
    }

    /**
     * @param dependencies what was resolved
     * @param locked       whether there was a lock file that the resolution checked
     * @return what to tell of the lock file, if the resolution wrote it
     */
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

    private static String counted(int count, String what) {
        return count + " " + what + (count == 1 ? "" : "s");
    }

    /**
     * @return what tells this command from another build of it: the executable, or the jars it runs from, by their
     *     sizes and times
     */
    static String installed() {
        List<Path> files = new ArrayList<>();
        if (System.getProperty(NATIVE_IMAGE_CODE) != null) {
            ProcessHandle.current().info().command().map(Path::of).ifPresent(files::add);
        } else {
            for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
                if (!entry.isBlank()) {
                    files.add(Path.of(entry));
                }
            }
        }
        StringBuilder installed = new StringBuilder();
        for (Path file : files) {
            installed.append(file.getFileName()).append(' ');
            try {
                installed.append(Files.size(file)).append(' ').append(Files.getLastModifiedTime(file).toMillis());
            } catch (IOException _) {
                installed.append("missing");
            }
            installed.append('\n');
        }
        return installed.toString();
    }

    /**
     * Writes a file whole or not at all: a command that runs beside this one reads what was there or what is
     * written, and a write that fails leaves what was there.
     *
     * @param file the file
     * @param text what it holds
     * @throws IOException if it cannot be written
     */
    static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, text);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * @param lists the files that list the class path of a scope each, a path on each line
     * @return what tells the artifacts they list from others at the same paths: the size and the time of each, and
     *     that it is missing where it is
     * @throws IOException if a list cannot be read
     */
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

    // The local Maven repository: the option, or else what a script of package.json can be given without one, the
    // environment variable, or else Maven's own property and place
    private Path localRepository() {
        if (options.localRepository() != null) {
            return options.localRepository().toAbsolutePath().normalize();
        }
        String named = System.getenv("MICRONAUT_LOCAL_REPOSITORY");
        if (named == null || named.isBlank()) {
            named = System.getProperty("maven.repo.local");
        }
        return (named == null || named.isBlank() ? Path.of(System.getProperty("user.home"), ".m2", "repository") : Path.of(named)).toAbsolutePath().normalize();
    }

    // What an editor reads: a tsconfig.json that extends the one the compile tool writes beside its declarations.
    // A project that has its own is left alone.
    private void writeEditorConfiguration() throws IOException {
        Path file = project.directory().resolve("tsconfig.json");
        Path generated = project.work("main").resolve("tsconfig.editor.json");
        String extended = "./" + project.directory().relativize(generated).toString().replace(File.separatorChar, '/');
        if (!Files.exists(file) && Files.isRegularFile(generated)) {
            Files.writeString(file, "{\n  \"extends\": \"" + extended + "\"\n}\n");
        } else if (Files.isRegularFile(file) && Files.isRegularFile(generated) && !Files.readString(file).contains(generated.getFileName().toString())) {
            // the project's own file is left as it is, and is said to lack what an editor finds the Java API by
            System.err.println(LOG_PREFIX + "tsconfig.json does not extend " + extended + ": an editor finds the declarations of the Java API once it has \"extends\": \"" + extended + "\"");
        }
        // and the schema of the "micronaut" field, for an editor that is pointed at it
        Path schema = project.state().resolve("schemas").resolve("package.schema.json");
        String described = new ProjectJsonSchemaGenerator().generate(TypeScriptProject.PACKAGE_JSON);
        if (!Files.isRegularFile(schema) || !Files.readString(schema).equals(described)) {
            Files.createDirectories(schema.getParent());
            Files.writeString(schema, described);
        }
    }

    private int build() throws IOException, InterruptedException {
        int status = sync(false);
        if (status == 0) {
            status = compile("main", project.sources(), classpath(RUNTIME));
        }
        if (status == 0) {
            status = npmModules("main", project.npmDependencies(), project.npmDependencies());
        }
        if (status != 0) {
            return status;
        }
        long started = System.nanoTime();
        Path jar = project.directory().resolve("dist").resolve(project.jarName());
        List<Path> resources = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("main"))) {
            resources.add(project.npmModules("main"));
        }
        resources.addAll(project.resourceRoots());
        Path packager = packagerLibraries();
        if (packager != null) {
            // The packager copies its launcher from the jar it is loaded from, which a native executable is not: it
            // runs in a JVM, from the jars beside the executable. A build needs the JDK in any case.
            List<Path> jars;
            try (Stream<Path> files = Files.list(packager)) {
                jars = files.filter(file -> file.toString().endsWith(".jar")).sorted().toList();
            }
            List<String> command = java(jars);
            // Each value with its option, as one argument: the packager reads an argument that starts with @ as
            // the name of a file of arguments, and the name of an npm package may start so.
            command.addAll(List.of(JAR_TOOL, "--output=" + jar, "--classes-dir=" + project.classes("main"),
                "--classpath-file=" + project.classpathFile(RUNTIME), "--name=" + project.name(), "--version=" + project.version(), "--main-class=" + Project.MAIN_CLASS));
            for (Path directory : resources) {
                command.add("--resource-dir=" + directory);
            }
            status = execute(command);
            if (status != 0) {
                return status;
            }
        } else {
            new FatJarPackager().packageApplication(FatJarRequest.builder(jar, project.classes("main"), Project.MAIN_CLASS)
                .resourceDirectories(resources)
                .classpath(classpath(RUNTIME))
                .applicationName(project.name())
                .applicationVersion(project.version())
                .build());
        }
        // noted once the jar is written: a build that failed before leaves a file of that name alone at clean
        recordOutput(project, jar);
        timed("jar written", started);
        System.out.println(project.directory().relativize(jar));
        return 0;
    }

    // The jar of what the launchers of every language share, the launcher that is started and the listener that
    // reports the test runs to an editor, among the jars this command is installed with: beside a native executable, or on the class path of the JVM that runs it
    private static Path launchLibrary() throws IOException {
        Path libraries = null;
        if (System.getProperty(NATIVE_IMAGE_CODE) != null) {
            libraries = packagerLibraries();
        } else {
            for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
                if (Path.of(entry).getFileName() != null && Path.of(entry).getFileName().toString().startsWith(LAUNCH_JAR)) {
                    return Path.of(entry).toAbsolutePath();
                }
            }
        }
        if (libraries == null) {
            return null;
        }
        try (Stream<Path> files = Files.list(libraries)) {
            return files.filter(file -> file.getFileName().toString().startsWith(LAUNCH_JAR)).findFirst().orElse(null);
        }
    }

    // Where the jars of the packager are, where this command is a native executable: lib beside its bin
    private static Path packagerLibraries() {
        if (System.getProperty(NATIVE_IMAGE_CODE) == null) {
            return null;
        }
        Path executable = ProcessHandle.current().info().command().map(Path::of).orElse(null);
        Path home = executable == null || executable.getParent() == null ? null : executable.getParent().getParent();
        Path libraries = home == null ? null : home.resolve("lib");
        if (libraries == null || !Files.isDirectory(libraries)) {
            throw new IllegalStateException("The jars that package an application are not installed beside the command: " + libraries);
        }
        return libraries;
    }

    private int runApplication() throws IOException, InterruptedException {
        int status = sync(false);
        if (status == 0) {
            status = compile("main", project.sources(), classpath(RUNTIME));
        }
        if (status == 0) {
            status = npmModules("main", project.npmDependencies(), project.npmDependencies());
        }
        if (status != 0) {
            return status;
        }
        List<Path> classpath = new ArrayList<>(applicationRoots("main"));
        classpath.addAll(classpath(RUNTIME));
        List<String> command = java(classpath);
        command.add(Project.MAIN_CLASS);
        command.addAll(options.applicationArguments());
        return execute(command);
    }

    // Development mode: the launcher is told of the project by a manifest, and from there on watches the sources,
    // compiles what changed and patches or restarts the application by itself. The manifest is written, and the
    // launcher started, as Pyronaut does for a Python project: by what the two share.
    private int dev(boolean restarted) throws IOException, InterruptedException {
        // started again for a project file that changed: what an editor reads of the dependencies is written anew
        int status = sync(restarted);
        if (status == 0) {
            status = npmModules("main", project.npmDependencies(), project.npmDependencies());
        }
        if (status != 0) {
            return status;
        }
        Path directory = project.state().resolve("dev");
        Path manifest = manifest(directory, RUNTIME).write("dev.properties", "Written by micronaut dev for the micronaut-dev runtime");
        List<Path> classpath = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("main"))) {
            classpath.add(project.npmModules("main"));
        }
        classpath.addAll(classpath("development-runtime"));
        // RESTART where the project file changed: whoever called resolves again and starts a new process
        return develop(directory, launcher(classpath, List.of(), manifest), null);
    }

    // The tests run in the same launcher, in its test mode: once, or after every edit with --watch
    private int test(boolean restarted) throws IOException, InterruptedException {
        int status = sync(restarted);
        if (status != 0) {
            return status;
        }
        // what the application needs, and the development dependencies a test imports
        List<String> needed = project.testPackages();
        Set<String> packages = new LinkedHashSet<>(needed);
        if (Files.isDirectory(project.nodeModules().resolve(VITEST))) {
            packages.add(VITEST);
        }
        status = npmModules("test", List.copyOf(packages), needed.stream().filter(name -> !name.equals(VITEST)).toList());
        if (status != 0) {
            return status;
        }
        Path directory = project.state().resolve("test");
        Path reports = project.state().resolve("reports").resolve("tests");
        // The application is compiled against what it runs with, as development mode and a build compile it and
        // into the output development mode has: a source of it that imports what only the tests have does not
        // compile here either. The tests are compiled against what they have beside.
        DevLaunchManifest described = manifest(directory, RUNTIME);
        described.testMode()
            .classpath("test.compile-classpath", "test-compile.argfile", classpath("test"))
            // the options of the test sources are their own: the compiler and the npm packages are the application's
            .testSources("typescript", project.tests(), project.classes("dev-test"), described.argumentFile("test-options.argfile", compilerOptions()))
            .roots("test.resources.config", project.testResourceRoots())
            .set("test.compile.typescript.at-start", "true")
            .set("test.runner", "junit-platform")
            .set("test.selection", "all")
            .set("test.reports", reports.toString())
            .set("test.html-report", project.state().resolve("reports").resolve("tests-html").toString());
        if (!options.watch()) {
            described.set("test.once", "true");
        }
        Path manifest = described.write("test.properties", "Written by micronaut test for the test mode of the micronaut-dev runtime");
        List<Path> classpath = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("test"))) {
            classpath.add(project.npmModules("test"));
        }
        classpath.addAll(classpath("test"));
        // What an editor follows the runs by, events.ndjson: written by the listener that Pyronaut's test mode
        // registers with the development runtime. A test file is a class to JUnit: the listener is told which file.
        Path sources = directory.resolve("test-sources.properties");
        writeTestSources(sources);
        List<String> properties = List.of(
            "-Dpyronaut.dev.test.events=" + reports.resolve("events.ndjson"),
            "-Dpyronaut.dev.test.project-dir=" + project.directory(),
            "-Dpyronaut.dev.test.sources=" + sources);
        // a test file that is added while the tests are watched is one the listener is told the source of as well
        // and a test that imports an installed package no test imported before has its modules read: the launcher
        // starts again, as for a changed project file
        Step watching = null;
        if (options.watch()) {
            Set<String> started = Set.copyOf(needed);
            // the first poll reads the imports again: a test edited while the modules were read is one it sees
            long[] seen = {Long.MIN_VALUE};
            watching = () -> {
                writeTestSources(sources);
                long state = sourcesState();
                if (state == seen[0]) {
                    return false;
                }
                seen[0] = state;
                return !Set.copyOf(project.testPackages()).equals(started);
            };
        }
        return develop(directory, launcher(classpath, properties, manifest), watching);
    }

    // What the launcher is told of the project in either mode
    private DevLaunchManifest manifest(Path directory, String scope) throws IOException {
        DevLaunchManifest manifest = DevLaunchManifest.in(directory, project.directory()).set("main-class", Project.MAIN_CLASS);
        List<Path> reloadable = new ArrayList<>();
        reloadable.add(project.classes("dev"));
        List<Path> resources = project.resourceRoots();
        reloadable.addAll(resources);
        return manifest.reloadable(reloadable)
            .classpath("compile-classpath", "compile.argfile", classpath(scope))
            .sources("typescript", project.sources(), project.classes("dev"), manifest.argumentFile("options.argfile", compilerOptions()))
            // nothing compiled before the launcher starts: it brings what the last session left up to date itself
            .set("compile.typescript.at-start", "true")
            .roots("resources.config", List.of(project.resources()))
            // the directories the project adds to its resources hold no configuration
            .roots("resources.other", resources.stream().filter(root -> !root.equals(project.resources().normalize())).toList());
    }

    // The arguments of the compile tool that development mode passes on: the compiler and the npm packages
    private List<String> compilerOptions() {
        List<String> arguments = new ArrayList<>(List.of("--tsc", project.tsc().toString()));
        if (Files.isDirectory(project.nodeModules())) {
            arguments.addAll(List.of("--node-modules", project.nodeModules().toString()));
        }
        return arguments;
    }

    // The source file of the class the build writes for each test file, as lines of a properties file: the class is
    // named after the file, in the package its directory is
    private void writeTestSources(Path file) throws IOException {
        String text = String.join("\n", testSources()) + "\n";
        if (!Files.isRegularFile(file) || !Files.readString(file, StandardCharsets.ISO_8859_1).equals(text)) {
            Files.createDirectories(file.getParent());
            Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
            try {
                Files.writeString(temporary, text, StandardCharsets.ISO_8859_1);
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    /**
     * @param text a key or a value of a properties file
     * @param key  whether it is a key
     * @return it as such a file has it, which is read in ISO 8859-1: what is not ASCII by its number, and what
     *     would end a key or start a comment behind a backslash
     */
    static String property(String text, boolean key) {
        StringBuilder written = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' || key && (c == ' ' || c == ':' || c == '=' || c == '#' || c == '!') || !key && i == 0 && c == ' ') {
                written.append('\\').append(c);
            } else if (c < 0x20 || c > 0x7e) {
                written.append(String.format("\\u%04x", (int) c));
            } else {
                written.append(c);
            }
        }
        return written.toString();
    }

    private List<String> testSources() throws IOException {
        List<String> lines = new ArrayList<>();
        if (!Files.isDirectory(project.tests())) {
            return lines;
        }
        try (Stream<Path> files = Files.walk(project.tests())) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".test.ts") || name.endsWith(".spec.ts")) {
                    lines.add(property(testClassName(file), true) + "=" + property(project.directory().relativize(file).toString().replace(File.separatorChar, '/'), false));
                }
            }
        }
        return lines;
    }

    // The class the build writes for a test file: named after the file, in the package its directory is
    private String testClassName(Path file) {
        String name = file.getFileName().toString();
        Path directory = project.tests().relativize(file).getParent();
        StringBuilder type = new StringBuilder(directory == null ? "" : directory.toString().replace(File.separatorChar, '.') + ".");
        String base = name.substring(0, name.length() - ".ts".length());
        for (int i = 0; i < base.length(); i++) {
            type.append(identifierPart(base.charAt(i), i == 0));
        }
        return type.toString();
    }

    private static char identifierPart(char c, boolean first) {
        boolean valid = first ? Character.isJavaIdentifierStart(c) : Character.isJavaIdentifierPart(c);
        return valid ? c : '_';
    }

    // The command line of the launcher: the one of the development runtime that marks a relaunch, which comes
    // with this command and is put first on the class path
    private List<String> launcher(List<Path> classpath, List<String> properties, Path manifest) throws IOException {
        Path library = launchLibrary();
        if (library == null) {
            throw new IllegalStateException("The launcher of development mode is not installed with the command: no " + LAUNCH_JAR + " jar beside it");
        }
        List<Path> launched = new ArrayList<>();
        launched.add(library);
        launched.addAll(classpath);
        List<String> command = java(launched);
        command.addAll(properties);
        command.add(GUEST_LAUNCHER);
        command.add("--manifest");
        command.add(manifest.toString());
        command.addAll(options.applicationArguments());
        return command;
    }

    private int clean() throws IOException {
        clean(project);
        return 0;
    }

    /**
     * Removes what the command wrote: what it keeps for the project, and of {@code dist} the files a build wrote
     * there. Another script of the project may write to {@code dist} as well, and what it wrote is left.
     *
     * @param project the project
     * @throws IOException if a file cannot be removed
     */
    static void clean(Project project) throws IOException {
        Path dist = project.directory().resolve("dist").toAbsolutePath().normalize();
        Path outputs = project.state().resolve(OUTPUTS_FILE);
        if (Files.isRegularFile(outputs) && Files.isDirectory(dist, LinkOption.NOFOLLOW_LINKS)) {
            Path realDist = dist.toRealPath();
            boolean inProject = realDist.startsWith(project.directory().toRealPath());
            for (String line : Files.readAllLines(outputs, StandardCharsets.UTF_8)) {
                Path file = dist.getParent().resolve(line).normalize();
                if (inProject && !line.isBlank() && isRecordedOutput(file, dist, realDist)) {
                    Files.delete(file);
                }
            }
        }
        deleteRecursively(project.state());
        if (Files.isDirectory(dist, LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> left = Files.list(dist)) {
                if (left.findAny().isEmpty()) {
                    Files.delete(dist);
                }
            }
        }
    }

    // A file of dist itself, as the line names it and once the links of its directories are followed: dist is a
    // directory of the project and not a link
    private static boolean isRecordedOutput(Path file, Path dist, Path realDist) throws IOException {
        if (!file.startsWith(dist) || file.equals(dist) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Path parent = file.getParent();
        return parent != null && parent.toRealPath().startsWith(realDist);
    }

    /**
     * Notes a file the command writes outside what it keeps for the project, which {@code clean} removes.
     *
     * @param project the project
     * @param file    the file
     * @throws IOException if the note cannot be written
     */
    static void recordOutput(Project project, Path file) throws IOException {
        String line = project.directory().toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize()).toString().replace(File.separatorChar, '/');
        Path outputs = project.state().resolve(OUTPUTS_FILE);
        List<String> recorded = Files.isRegularFile(outputs) ? Files.readAllLines(outputs, StandardCharsets.UTF_8) : List.of();
        if (!recorded.contains(line)) {
            Files.createDirectories(outputs.getParent());
            Files.writeString(outputs, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    // Runs the compile tool on a source directory, in a JVM that has the build scope as its class path
    private int compile(String kind, Path sources, List<Path> against) throws IOException, InterruptedException {
        long started = System.nanoTime();
        if (!Files.isDirectory(sources)) {
            throw new IllegalStateException("The project has no sources: " + sources + " is no directory");
        }
        List<String> command = java(classpath(BUILD));
        command.add(COMPILE_TOOL);
        command.addAll(List.of("--incremental", "true", "--tsc", project.tsc().toString(), "--sources", sources.toString(),
            "--classpath", String.join(File.pathSeparator, against.stream().map(Path::toString).toList()),
            "--output", project.classes(kind).toString(), "--work", project.work(kind).toString()));
        if (Files.isDirectory(project.nodeModules())) {
            command.addAll(List.of("--node-modules", project.nodeModules().toString()));
        }
        List<String> said = new ArrayList<>();
        int status = executeHearing(command, said);
        compiledWithSourceErrors = status != 0 && sourceErrorsOnly(said);
        timed("sources compiled", started);
        return status;
    }

    /**
     * @param said what the compile tool wrote to its error stream, a line each
     * @return whether a compilation that failed reported errors of the sources and nothing else: an error of the
     *     TypeScript compiler starts with the file and the place, {@code src/app/books.ts(3,5): }, and one of the Java
     *     compiler or a processor with {@code error: } or the source and its line, {@code app/books.ts:3: }, where the
     *     file can be an absolute path; an exception that ended the tool is no error of the sources
     */
    static boolean sourceErrorsOnly(List<String> said) {
        boolean diagnosed = false;
        for (String line : said) {
            if (toolFailure(line)) {
                return false;
            }
            diagnosed |= SOURCE_DIAGNOSTIC.matcher(line).find();
        }
        return diagnosed;
    }

    // Whether a line the compile tool wrote says the tool itself failed: it ended with an exception, or did not start
    private static boolean toolFailure(String line) {
        return line.startsWith("Exception in thread ") || line.startsWith("Error: Could not") || line.contains("java.lang.OutOfMemoryError");
    }

    /**
     * Keeps a line the compile tool wrote, as many as are kept: past them, one that says the tool failed is kept
     * still, as what tells the failure apart.
     *
     * @param said what was kept
     * @param line the line
     */
    static void hear(List<String> said, String line) {
        if (said.size() < MAX_HEARD_LINES || said.size() == MAX_HEARD_LINES && toolFailure(line)) {
            said.add(line);
        }
    }

    // Runs a command as execute does, its error stream copied to the command's and kept, a line each
    private int executeHearing(List<String> command, List<String> said) throws IOException, InterruptedException {
        trace(command);
        Process process = process(command).redirectInput(ProcessBuilder.Redirect.INHERIT).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
        Thread ending = endingWithCommand(process);
        try (BufferedReader err = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = err.readLine()) != null) {
                System.err.println(line);
                hear(said, line);
            }
            return process.waitFor();
        } finally {
            forget(ending);
        }
    }

    // Writes the modules of npm packages where the run time loads them from
    private int npmModules(String kind, List<String> packages, List<String> told) throws IOException, InterruptedException {
        Path output = project.npmModules(kind);
        long started = System.nanoTime();
        Path stamp = project.state().resolve("npm").resolve(kind + ".sha256");
        // Another command of the project, development mode beside a build, writes the same modules: one at a time,
        // and what one removes as well
        Files.createDirectories(stamp.getParent());
        try (FileChannel channel = FileChannel.open(stamp.resolveSibling(kind + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var _ = channel.lock()) {
            recoverInterruptedSwap(output);
            if (packages.isEmpty() || !Files.isDirectory(project.nodeModules())) {
                deleteRecursively(output);
                return 0;
            }
            return npmModules(packages, told, output, stamp, started);
        }
    }

    /**
     * Puts a layout written whole in the place of the one there, which is moved aside first. Where the layout cannot
     * be put in place, the one moved aside is put back: development mode beside this command loads its modules from
     * there.
     *
     * @param staged   the layout written whole
     * @param output   where it goes
     * @param replaced where the one there is moved aside to
     * @throws IOException if the layout cannot be put in place
     */
    static void swapInto(Path staged, Path output, Path replaced) throws IOException {
        boolean moved = false;
        if (Files.exists(output)) {
            Files.move(output, replaced);
            moved = true;
        }
        try {
            Files.move(staged, output);
        } catch (IOException | RuntimeException e) {
            if (moved) {
                try {
                    Files.move(replaced, output);
                } catch (IOException | RuntimeException restore) {
                    e.addSuppressed(restore);
                }
            }
            throw e;
        }
    }

    /**
     * Tidies what a command that ended before it was done left beside the modules, which no command is at work on
     * while the lock is held: a layout it had not written whole, and the one it had moved aside to put the new one
     * in its place. Where it ended between the two renames, the one it moved aside is the only whole layout, and is
     * put back.
     *
     * @param output the directory of the modules
     * @throws IOException if what was left cannot be moved or removed
     */
    static void recoverInterruptedSwap(Path output) throws IOException {
        Path parent = output.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return;
        }
        String name = output.getFileName().toString();
        List<Path> replaced = new ArrayList<>();
        try (Stream<Path> siblings = Files.list(parent)) {
            for (Path sibling : siblings.toList()) {
                String file = sibling.getFileName().toString();
                if (file.startsWith(name + ".new-")) {
                    deleteRecursively(sibling);
                } else if (file.startsWith(name + ".old-")) {
                    replaced.add(sibling);
                }
            }
        }
        if (!Files.exists(output) && !replaced.isEmpty()) {
            Path latest = replaced.getFirst();
            for (Path candidate : replaced) {
                if (Files.getLastModifiedTime(candidate).compareTo(Files.getLastModifiedTime(latest)) > 0) {
                    latest = candidate;
                }
            }
            Files.move(latest, output);
            replaced.remove(latest);
        }
        for (Path left : replaced) {
            deleteRecursively(left);
        }
    }

    private int npmModules(List<String> packages, List<String> told, Path output, Path stamp, long started)
        throws IOException, InterruptedException {
        String inputs = digest(installedPackages(packages));
        // a package that is a link is one that is worked on beside the project: nothing here tells what changed in it
        boolean linked = packages.stream().anyMatch(name -> Files.isSymbolicLink(project.nodeModules().resolve(name)));
        if (!linked && Files.isDirectory(output) && Files.isRegularFile(stamp) && Files.readString(stamp).equals(inputs)) {
            return 0;
        }
        // Written beside what is there, and put in its place when it is whole. A run that fails leaves what was
        // there, and development mode that runs meanwhile has the directory on its class path for all but the
        // time of two renames.
        Path staged = output.resolveSibling(output.getFileName() + ".new-" + ProcessHandle.current().pid());
        Path replaced = output.resolveSibling(output.getFileName() + ".old-" + ProcessHandle.current().pid());
        List<String> command = java(classpath(BUILD));
        command.add(NPM_TOOL);
        command.add(project.nodeModules().toString());
        command.add(staged.toString());
        command.addAll(packages);
        // The tool warns of every file of a package that asks for a module of Node.js the run time lacks. Of a
        // package the project names, and of what is installed for one, that is worth saying; of Vitest, which the
        // command adds for the tests and whose files for Node.js are never loaded, it is forty lines about nothing
        // the project can change.
        Set<String> heard = project.installedFor(told);
        Process process = process(command).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
        Thread ending = endingWithCommand(process);
        int status;
        try (BufferedReader said = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = said.readLine()) != null) {
                if (!line.startsWith("warning: ") || heard.contains(warned(line))) {
                    System.err.println(line);
                }
            }
            status = process.waitFor();
        } finally {
            forget(ending);
        }
        if (status == 0) {
            swapInto(staged, output, replaced);
            deleteRecursively(replaced);
            write(stamp, inputs);
        } else {
            deleteRecursively(staged);
        }
        timed("npm packages read", started);
        return status;
    }

    /**
     * @param line a warning of the tool that reads the npm packages
     * @return the package it is of: the tool names it first
     */
    static String warned(String line) {
        String text = line.substring("warning: ".length());
        int end = text.indexOf(": ");
        return end < 0 ? text : text.substring(0, end);
    }

    // What tells the packages that are installed from others. The description of each named package, as the compile
    // tool tells one installation from another; what the package manager wrote when it last installed anything,
    // since a package the named ones depend on is installed without their descriptions changing; and the class
    // path of the tool that reads them, which another version of the command changes.
    private String installedPackages(List<String> packages) throws IOException {
        StringBuilder installed = new StringBuilder(String.join(",", packages)).append('\n');
        List<Path> files = new ArrayList<>();
        for (String name : packages) {
            files.add(project.nodeModules().resolve(name).resolve("package.json"));
        }
        for (String written : List.of(".package-lock.json", ".yarn-integrity", ".modules.yaml")) {
            files.add(project.nodeModules().resolve(written));
        }
        for (Path file : files) {
            if (Files.isRegularFile(file)) {
                installed.append(project.nodeModules().relativize(file)).append(' ').append(Files.size(file)).append(' ').append(Files.getLastModifiedTime(file).toMillis()).append('\n');
            }
        }
        return installed.append(jarsState(project.classpathFile(BUILD))).toString();
    }

    /**
     * @param classpathFile a class path, a jar a line
     * @return the jars by what they are as well as where: a snapshot jar is written again where it was, and its size
     *     and time tell one from the other
     */
    static String jarsState(Path classpathFile) throws IOException {
        StringBuilder state = new StringBuilder();
        for (String entry : Files.readAllLines(classpathFile)) {
            if (entry.isBlank()) {
                continue;
            }
            Path jar = Path.of(entry.trim());
            state.append(entry.trim());
            if (Files.isRegularFile(jar)) {
                state.append(' ').append(Files.size(jar)).append(' ').append(Files.getLastModifiedTime(jar).toMillis());
            }
            state.append('\n');
        }
        return state.toString();
    }

    // The directories of the application on its class path: its classes, its npm packages, its resources
    private List<Path> applicationRoots(String kind) {
        List<Path> roots = new ArrayList<>();
        roots.add(project.classes(kind));
        if (Files.isDirectory(project.npmModules(kind))) {
            roots.add(project.npmModules(kind));
        }
        roots.addAll(project.resourceRoots());
        return roots;
    }

    private List<Path> classpath(String scope) throws IOException {
        Path file = project.classpathFile(scope);
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("The dependencies of the project are not resolved: run `micronaut sync`");
        }
        return Files.readAllLines(file).stream().filter(line -> !line.isBlank()).map(Path::of).toList();
    }

    // The JDK the tools and the application run with: the GraalVM of JAVA_HOME, or one that was downloaded before,
    // by this command or by Pyronaut, or one that is downloaded now. The command itself needs none to get here.
    private Jdk jdk() throws IOException {
        if (jdk == null) {
            // Where a JDK is downloaded from is for the user of the machine to say, in the environment, and not for
            // a project: what is downloaded is run, and is kept for every project of the machine.
            jdk = JavaToolchain.ofThisMachine(line -> System.err.println(LOG_PREFIX + line))
                .require(requiredJavaVersion(project.model().settings().toolchain()), System.getenv("MICRONAUT_JDK_DOWNLOAD_URL"), System.getenv("MICRONAUT_JDK_DOWNLOAD_SHA256"), options.offline());
        }
        return jdk;
    }

    /**
     * @param toolchain what the project says of its JDK, if anything
     * @return the Java version the project runs with at least: the one it names, and never one older than
     *     Micronaut needs
     */
    static int requiredJavaVersion(ProjectModel.Toolchain toolchain) {
        Integer named = toolchain == null ? null : toolchain.javaVersion();
        return named == null ? JavaToolchain.JAVA_VERSION : Math.max(JavaToolchain.JAVA_VERSION, named);
    }

    // A process of the project, which is told of the JDK as a tool it starts in turn would look for it
    private ProcessBuilder process(List<String> command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).directory(project.directory().toFile());
        builder.environment().put("JAVA_HOME", jdk().home().toString());
        return builder;
    }

    // The start of a command line of the JVM with a class path, which is written to an argument file
    private List<String> java(List<Path> classpath) throws IOException {
        String joined = String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList());
        String text = "-cp\n\"" + joined.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n";
        // named by what it holds: the class paths of a project are few, and a file of each is all that is kept
        Path arguments = project.state().resolve("tmp").resolve("java-" + digest(text).substring(0, 16) + ".args");
        if (!Files.isRegularFile(arguments)) {
            write(arguments, text);
        }
        List<String> command = new ArrayList<>();
        command.add(jdk().java().toString());
        command.add("--enable-native-access=ALL-UNNAMED");
        command.add("--sun-misc-unsafe-memory-access=allow");
        command.add("@" + arguments);
        return command;
    }

    // Runs the launcher of development mode, and starts it again where it ends because its budget of generations
    // is spent, as the launcher of Pyronaut is started again by its command. A project file that changes while it
    // runs ends it with RESTART: the dependencies it was started with are not the project's any more.
    int develop(Path directory, List<String> command, Step whileRunning) throws IOException, InterruptedException {
        Path projectFile = project.directory().resolve(Project.FILE_NAME);
        // the file as it was read: one written since, while the dependencies were resolved, is no file the
        // process starts with
        long written = projectWritten;
        while (true) {
            // seen before a process starts, which may end before the file is looked at while it runs
            if (Files.isRegularFile(projectFile) && Files.getLastModifiedTime(projectFile).toMillis() != written && restartFor()) {
                System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
                return RESTART;
            }
            trace(command);
            Process process = process(command).inheritIO().start();
            Thread ending = endingWithCommand(process);
            boolean changed;
            try {
                changed = stoppingOnFailure(process, () -> endedToRestart(process, projectFile, written, whileRunning));
            } finally {
                forget(ending);
            }
            if (changed) {
                return RESTART;
            }
            if (!RelaunchMarker.taken(directory, process.exitValue())) {
                return process.exitValue();
            }
        }
    }

    // Waits for the launcher to end, and ends it where it is to start again: the tests import other npm packages, or
    // the project file says other dependencies or settings, as it may by the time the launcher ends
    boolean endedToRestart(Process process, Path projectFile, long written, Step whileRunning)
        throws IOException, InterruptedException {
        long seen = written;
        while (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            if (whileRunning != null && whileRunning.run()) {
                System.err.println(LOG_PREFIX + "the tests import other npm packages: reading them and starting again");
                stop(process);
                return true;
            }
            long now = Files.isRegularFile(projectFile) ? Files.getLastModifiedTime(projectFile).toMillis() : seen;
            if (now != seen) {
                seen = now;
                if (restartFor()) {
                    System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
                    stop(process);
                    return true;
                }
            }
        }
        // a file written as the launcher ended, after the last look while it ran
        long last = Files.isRegularFile(projectFile) ? Files.getLastModifiedTime(projectFile).toMillis() : seen;
        if (last != seen && restartFor()) {
            System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
            return true;
        }
        return false;
    }

    private static void stop(Process process) throws InterruptedException {
        process.destroy();
        process.waitFor();
    }

    // Whether the project file, which was written, is one to start again for: one that says other dependencies or
    // settings than the command runs with. One that only has other scripts is not, and one that cannot be read is
    // said and waited for: it is a file somebody is in the middle of editing.
    private boolean restartFor() {
        try {
            return !Project.load(project.directory()).described().equals(project.described());
        } catch (IOException | RuntimeException e) {
            System.err.println(LOG_PREFIX + Project.FILE_NAME + " changed and cannot be read, so the application runs on as it was: " + e.getMessage());
            return false;
        }
    }

    private int execute(List<String> command) throws IOException, InterruptedException {
        trace(command);
        Process process = process(command).inheritIO().start();
        Thread ending = endingWithCommand(process);
        try {
            return process.waitFor();
        } finally {
            forget(ending);
        }
    }

    // A command line that is run is shown where MICRONAUT_TRACE is set
    private static void trace(List<String> command) {
        if (System.getenv(TRACE_ENV) != null) {
            System.err.println(LOG_PREFIX + String.join(" ", command));
        }
    }

    /**
     * Does what the command does while a child runs, and stops the child where that fails: its hook is taken away
     * after, and the child would otherwise run on with no command to end it.
     *
     * @param child the child
     * @param work  what is done while it runs
     * @param <T>   what that gives
     * @return what it gives
     * @throws IOException          as it does
     * @throws InterruptedException as it does
     */
    static <T> T stoppingOnFailure(Process child, ChildWork<T> work) throws IOException, InterruptedException {
        try {
            return work.run();
        } catch (IOException | InterruptedException | RuntimeException | Error e) {
            stopWithDescendants(child);
            throw e;
        }
    }

    // Stops a child and what it started: asked first, then killed
    private static void stopWithDescendants(Process child) {
        List<ProcessHandle> descendants = child.descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        child.destroy();
        try {
            if (!child.waitFor(5, TimeUnit.SECONDS)) {
                child.destroyForcibly();
                child.waitFor(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException _) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
        }
        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }

    // The child ends with the command: a signal that ends one ends the other
    private static Thread endingWithCommand(Process process) {
        Thread ending = new Thread(process::destroy, CHILD_THREAD);
        Runtime.getRuntime().addShutdownHook(ending);
        return ending;
    }

    private static void forget(Thread ending) {
        try {
            Runtime.getRuntime().removeShutdownHook(ending);
        } catch (IllegalStateException _) {
            // the JVM is shutting down, and the hook runs
        }
    }

    private void timed(String step, long started) {
        if (options.timings()) {
            System.err.printf(Locale.ROOT, "[micronaut] %s in %.2f s%n", step, (System.nanoTime() - started) / 1e9);
        }
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteRecursively(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    private long sourcesState() throws IOException {
        return sourcesState(new LinkedHashSet<>(List.of(project.sources(), project.tests())));
    }

    /**
     * @param roots directories of sources
     * @return what changes when a source file is added, removed or written: each file by its path and the time it
     *     was written, so that an edit of one file is a change whatever time another has
     */
    static long sourcesState(Set<Path> roots) throws IOException {
        List<String> files = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walked = Files.walk(root)) {
                for (Path file : walked.filter(Files::isRegularFile).toList()) {
                    files.add(file + " " + Files.getLastModifiedTime(file).toMillis());
                }
            }
        }
        Collections.sort(files);
        return ByteBuffer.wrap(HexFormat.of().parseHex(digest(String.join("\n", files)).substring(0, 16))).getLong();
    }

    /**
     * What a command does while a child runs.
     *
     * @param <T> what it gives
     */
    @FunctionalInterface
    interface ChildWork<T> {
        T run() throws IOException, InterruptedException;
    }

    // What is done every half second while the launcher runs
    @FunctionalInterface
    private interface Step {
        /**
         * @return whether the launcher is to start again
         */
        boolean run() throws IOException;
    }

    /**
     * What the command was asked.
     *
     * @param command              the command
     * @param projectDirectory     the directory of the project
     * @param localRepository      the local Maven repository, or null for the usual one
     * @param offline              whether to resolve from the local repository alone
     * @param update               whether to resolve again and write the lock anew
     * @param locked               whether every artifact has to be in the lock
     * @param watch                whether the tests run again after each edit
     * @param timings              whether to say how long each step took
     * @param applicationArguments the arguments of the application
     */
    record Options(String command, Path projectDirectory, Path localRepository, boolean offline, boolean update, boolean locked, boolean watch, boolean timings,
                   List<String> applicationArguments) {

        static Options parse(String[] args) {
            String command = null;
            Path projectDirectory = Path.of("");
            Path localRepository = null;
            boolean offline = false;
            boolean update = false;
            boolean locked = false;
            boolean watch = false;
            boolean timings = false;
            List<String> applicationArguments = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                String argument = args[i];
                switch (argument) {
                    case "--" -> {
                        applicationArguments.addAll(List.of(args).subList(i + 1, args.length));
                        i = args.length;
                    }
                    case "--project-dir" -> projectDirectory = Path.of(value(args, ++i, argument));
                    case "--local-repository" -> localRepository = Path.of(value(args, ++i, argument));
                    case "--offline" -> offline = true;
                    case "--update" -> update = true;
                    case "--locked" -> locked = true;
                    case "--watch", "-w" -> watch = true;
                    case "--timings" -> timings = true;
                    case "-h", "--help" -> command = "help";
                    default -> {
                        if (argument.startsWith("-") || command != null) {
                            throw new IllegalArgumentException("Unknown argument: " + argument);
                        }
                        command = argument;
                    }
                }
            }
            if (command == null) {
                throw new IllegalArgumentException("No command");
            }
            if (update && locked) {
                throw new IllegalArgumentException("--update writes micronaut.lock anew and --locked leaves it as it is: name one of them");
            }
            return new Options(command, projectDirectory, localRepository, offline, update, locked, watch, timings, List.copyOf(applicationArguments));
        }

        private static String value(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException(option + " needs a value");
            }
            return args[index];
        }
    }
}
