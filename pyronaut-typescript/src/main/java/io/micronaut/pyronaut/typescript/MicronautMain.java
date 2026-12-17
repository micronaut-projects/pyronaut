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
import io.micronaut.pyronaut.install.GuestLanguage;
import io.micronaut.pyronaut.install.InstallScope;
import io.micronaut.pyronaut.install.ProjectDependencies;
import io.micronaut.pyronaut.jarbuild.FatJarPackager;
import io.micronaut.pyronaut.jarbuild.FatJarRequest;
import io.micronaut.pyronaut.toolchain.JavaToolchain;
import io.micronaut.pyronaut.toolchain.Jdk;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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

    // not a status of a process: the project file changed under a running launcher
    static final int RESTART = -2;
    private static final String LOCK_FILE = "micronaut.lock";
    // the files the command wrote outside what it keeps for the project, a path relative to the project on each line
    private static final String OUTPUTS_FILE = "outputs.txt";
    private static final String COMPILE_TOOL = "io.micronaut.typescript.tool.TypeScriptCompile";
    private static final String NPM_TOOL = "io.micronaut.typescript.tool.NpmPackages";
    private static final String GUEST_LAUNCHER = "io.micronaut.pyronaut.dev.launch.GuestDevMain";
    private static final String LAUNCH_JAR = "micronaut-pyronaut-dev-launch";
    private static final String JAR_TOOL = "io.micronaut.pyronaut.jarbuild.PyronautJarBuildMain";
    private static final String BUILD = "build";
    private static final String RUNTIME = "runtime";
    private static final String ERROR_PREFIX = "micronaut: ";
    private static final String TRACE_ENV = "MICRONAUT_TRACE";
    private static final String LOG_PREFIX = "[micronaut] ";
    private static final String USAGE = """
        Usage: micronaut <command> [options] [-- arguments of the application]

          sync    Resolves the Java dependencies, writes micronaut.lock where there is none, and the
                  declarations of the Java API with the tsconfig.json an editor reads
          build   Compiles the sources and writes dist/<name>-<version>.jar
          run     Compiles the sources and runs the application
          dev     Runs the application in development mode: an edit is compiled and served
          test    Runs the tests; --watch runs them again after each edit
          clean   Removes what the command wrote

          --project-dir <dir>        The project, the working directory by default
          --local-repository <dir>   The local Maven repository: MICRONAUT_LOCAL_REPOSITORY, or else
                                     ~/.m2/repository
          --offline                  Resolves from the local Maven repository alone
          --update                   Resolves again and writes micronaut.lock anew
          --locked                   Fails if an artifact is not in micronaut.lock
          --timings                  Says how long each step took
        """;

    private final Project project;
    private final Options options;
    // when the project file was written as it was read: development mode starts again for an edit after it
    private final long projectWritten;
    private Jdk jdk;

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
                    int ended = main.dev();
                    while (ended == RESTART) {
                        // the project file changed: read again, resolved again, and a process with the new class path
                        ended = load(options).dev();
                    }
                    yield ended;
                }
                case "test" -> {
                    int ended = main.test();
                    while (ended == RESTART) {
                        ended = load(options).test();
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
    // repository. The class path of each scope is kept as a file with a path on each line.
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
        // the settings are read once, as the resolution reads them: a change made while it downloads is a change the
        // next run resolves again for
        String settings = ProjectDependencies.mavenSettingsFingerprint();
        String inputs = syncInputs(project, options, lock, localRepository, settings);
        // --locked checks every artifact against the lock each time, and so takes nothing resolved before: an
        // artifact of the local repository may have changed since. A class path whose artifacts are not all there
        // any more, as after the local repository was pruned, is resolved again, which downloads them.
        boolean resolved = !options.update() && !options.locked() && Files.isRegularFile(stamp) && Files.readString(stamp).equals(inputs)
            && scopes.stream().allMatch(scope -> isPresent(project.classpathFile(scope.cliValue())));
        if (!resolved) {
            Map<InstallScope, List<Path>> classpaths = new ProjectDependencies(GuestLanguage.TYPESCRIPT).resolve(
                new ProjectDependencies.Request(project.model(), project.directory(), localRepository, options.offline(), scopes, LOCK_FILE, lockMode(lock)));
            Files.createDirectories(stamp.getParent());
            for (Map.Entry<InstallScope, List<Path>> scope : classpaths.entrySet()) {
                Files.write(project.classpathFile(scope.getKey().cliValue()), scope.getValue().stream().map(Path::toString).toList());
            }
            // the lock may have been written just now: the stamp is of what the next run will read
            Files.writeString(stamp, syncInputs(project, options, lock, localRepository, settings));
        }
        timed(resolved ? "dependencies (as resolved before)" : "dependencies resolved", started);
        if (declarations) {
            // the declarations of the Java API are written by a compilation, which also says what does not compile
            int compiled = compile("main", project.sources(), classpath(RUNTIME));
            writeEditorConfiguration();
            return compiled;
        }
        return 0;
    }

    // A repository that is the local repository would be copied onto itself
    private void checkRepositories(Path localRepository) {
        List<String> repositories = project.model().settings().repositories();
        for (String repository : repositories == null ? List.<String>of() : repositories) {
            if (repository.startsWith("file:") && Path.of(java.net.URI.create(repository)).toAbsolutePath().normalize().equals(localRepository.toAbsolutePath().normalize())) {
                throw new IllegalStateException("The repository " + repository + " is the local Maven repository the artifacts are resolved into: name another with --local-repository or MICRONAUT_LOCAL_REPOSITORY, or leave the repository out");
            }
        }
    }

    /**
     * @param project         the project
     * @param options         what the command was asked
     * @param lock            the lock of the project, which may not be there
     * @param localRepository the local Maven repository
     * @return the digest of what a resolution depends on: the project as it was read, which is what was resolved
     *     even where its file has changed since, the lock, the local repository, the Maven settings of the user and
     *     the options
     * @throws IOException if the lock cannot be read
     */
    static String syncInputs(Project project, Options options, Path lock, Path localRepository) throws IOException {
        return syncInputs(project, options, lock, localRepository, ProjectDependencies.mavenSettingsFingerprint());
    }

    // with the fingerprint of the Maven settings the resolution read
    private static String syncInputs(Project project, Options options, Path lock, Path localRepository, String settings) throws IOException {
        return digest(project.described() + "\n"
            + (Files.isRegularFile(lock) ? Files.readString(lock) : "") + "\n" + localRepository + "\n" + options.offline() + options.locked() + "\n" + GuestLanguage.TYPESCRIPT
            + "\n" + settings);
    }

    // --locked checks against the lock, --update and a project without one record it, and otherwise it is verified
    private ProjectDependencies.Lock lockMode(Path lock) {
        if (options.locked()) {
            return ProjectDependencies.Lock.LOCKED;
        }
        if (options.update() || !Files.isRegularFile(lock)) {
            return ProjectDependencies.Lock.RECORD;
        }
        return ProjectDependencies.Lock.VERIFY;
    }

    /**
     * @param classpathFile a file of a class path, a path on each line
     * @return whether it is there, and so is every entry it lists
     */
    static boolean isPresent(Path classpathFile) {
        if (!Files.isRegularFile(classpathFile)) {
            return false;
        }
        try {
            return Files.readAllLines(classpathFile).stream().filter(line -> !line.isBlank()).allMatch(line -> Files.exists(Path.of(line)));
        } catch (IOException | RuntimeException _) {
            return false;
        }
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
        if (!Files.exists(file) && Files.isRegularFile(generated)) {
            Files.writeString(file, "{\n  \"extends\": \"./" + project.directory().relativize(generated).toString().replace(File.separatorChar, '/') + "\"\n}\n");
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
            status = npmModules("main", project.npmDependencies());
        }
        if (status != 0) {
            return status;
        }
        long started = System.nanoTime();
        Path jar = project.directory().resolve("dist").resolve(project.name().replaceAll("[^A-Za-z0-9._-]", "-") + "-" + project.version() + ".jar");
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
            command.addAll(List.of(JAR_TOOL, "--output", jar.toString(), "--classes-dir", project.classes("main").toString(),
                "--classpath-file", project.classpathFile(RUNTIME).toString(), "--name", project.name(), "--version", project.version(), "--main-class", Project.MAIN_CLASS));
            for (Path directory : resources) {
                command.addAll(List.of("--resource-dir", directory.toString()));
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
        if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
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
        if (System.getProperty("org.graalvm.nativeimage.imagecode") == null) {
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
            status = npmModules("main", project.npmDependencies());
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
    private int dev() throws IOException, InterruptedException {
        int status = sync(false);
        if (status == 0) {
            status = npmModules("main", project.npmDependencies());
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
        return develop(directory, launcher(classpath, List.of(), manifest));
    }

    // The tests run in the same launcher, in its test mode: once, or after every edit with --watch
    private int test() throws IOException, InterruptedException {
        int status = sync(false);
        if (status != 0) {
            return status;
        }
        Set<String> packages = new LinkedHashSet<>(project.npmDependencies());
        if (Files.isDirectory(project.nodeModules().resolve("vitest"))) {
            packages.add("vitest");
        }
        status = npmModules("test", List.copyOf(packages));
        if (status != 0) {
            return status;
        }
        Path directory = project.state().resolve("test");
        Path reports = project.state().resolve("reports").resolve("tests");
        DevLaunchManifest described = manifest(directory, "test");
        described.testMode()
            // the options of the test sources are their own: the compiler and the npm packages are the application's
            .testSources("typescript", project.tests(), project.classes("dev-test"), described.argumentFile("options.argfile", compilerOptions()))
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
        Files.write(sources, testSources());
        List<String> properties = List.of(
            "-Dpyronaut.dev.test.events=" + reports.resolve("events.ndjson"),
            "-Dpyronaut.dev.test.project-dir=" + project.directory(),
            "-Dpyronaut.dev.test.sources=" + sources);
        return develop(directory, launcher(classpath, properties, manifest));
    }

    // What the launcher is told of the project in either mode
    private DevLaunchManifest manifest(Path directory, String scope) throws IOException {
        DevLaunchManifest manifest = DevLaunchManifest.in(directory, project.directory()).set("main-class", Project.MAIN_CLASS);
        List<Path> resources = resourceRoots(project, scope);
        List<Path> reloadable = new ArrayList<>();
        reloadable.add(project.classes("dev"));
        reloadable.addAll(resources);
        return manifest.reloadable(reloadable)
            .classpath("compile-classpath", "compile.argfile", classpath(scope))
            .sources("typescript", project.sources(), project.classes("dev"), manifest.argumentFile("options.argfile", compilerOptions()))
            // nothing compiled before the launcher starts: it brings what the last session left up to date itself
            .set("compile.typescript.at-start", "true")
            .roots("resources.config", resources);
    }

    /**
     * @param project the project
     * @param scope   {@code test} for the tests, or what the application runs with
     * @return the directories of resources the launch has, in the order they are found in: of the tests, the test
     *     resources and those the project adds for them come before those of the application and those it adds
     */
    static List<Path> resourceRoots(Project project, String scope) {
        List<Path> roots = new ArrayList<>();
        if ("test".equals(scope)) {
            roots.addAll(project.testResourceRoots());
        }
        project.resourceRoots().stream().filter(root -> !roots.contains(root)).forEach(roots::add);
        return roots;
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
    private List<String> testSources() throws IOException {
        List<String> lines = new ArrayList<>();
        if (!Files.isDirectory(project.tests())) {
            return lines;
        }
        try (Stream<Path> files = Files.walk(project.tests())) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".test.ts") || name.endsWith(".spec.ts")) {
                    lines.add(testClassName(file) + "=" + project.directory().relativize(file).toString().replace(File.separatorChar, '/'));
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
        int status = execute(command);
        timed("sources compiled", started);
        return status;
    }

    // Writes the modules of npm packages where the run time loads them from
    private int npmModules(String kind, List<String> packages) throws IOException, InterruptedException {
        Path output = project.npmModules(kind);
        if (packages.isEmpty() || !Files.isDirectory(project.nodeModules())) {
            deleteRecursively(output);
            return 0;
        }
        long started = System.nanoTime();
        // as the compile tool tells one installation from another: the description of each package
        StringBuilder installed = new StringBuilder(String.join(",", packages)).append('\n');
        for (String name : packages) {
            Path description = project.nodeModules().resolve(name).resolve("package.json");
            if (Files.isRegularFile(description)) {
                installed.append(name).append(' ').append(Files.size(description)).append(' ').append(Files.getLastModifiedTime(description).toMillis()).append('\n');
            }
        }
        Path stamp = project.state().resolve("npm").resolve(kind + ".sha256");
        String inputs = digest(installed.toString());
        if (Files.isDirectory(output) && Files.isRegularFile(stamp) && Files.readString(stamp).equals(inputs)) {
            return 0;
        }
        deleteRecursively(output);
        List<String> command = java(classpath(BUILD));
        command.add(NPM_TOOL);
        command.add(project.nodeModules().toString());
        command.add(output.toString());
        command.addAll(packages);
        // The tool warns of every file of a package that asks for a module of Node.js the run time lacks. Of a
        // package the project depends on that is worth saying; of Vitest, which the command adds for the tests and
        // whose files for Node.js are never loaded, it is forty lines about nothing the project can change.
        Process process = process(command).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
        try (BufferedReader said = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = said.readLine()) != null) {
                if (!line.startsWith("warning: ") || project.npmDependencies().stream().anyMatch(line.substring("warning: ".length())::startsWith)) {
                    System.err.println(line);
                }
            }
        }
        int status = process.waitFor();
        if (status == 0) {
            Files.writeString(stamp, inputs);
        }
        timed("npm packages read", started);
        return status;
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
            ProjectModel.Toolchain named = project.model().settings().toolchain();
            jdk = JavaToolchain.ofThisMachine(line -> System.err.println(LOG_PREFIX + line))
                .require(requiredJavaVersion(named), named == null ? null : named.downloadUrl(), options.offline());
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
        Path arguments = Files.createTempFile(Files.createDirectories(project.state().resolve("tmp")), "java", ".args");
        arguments.toFile().deleteOnExit();
        String joined = String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList());
        Files.writeString(arguments, "-cp\n\"" + joined.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n");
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
    int develop(Path directory, List<String> command) throws IOException, InterruptedException {
        Path projectFile = project.directory().resolve(Project.FILE_NAME);
        // the file as it was read: one written since, while the dependencies were resolved, is no file the
        // process starts with
        long written = projectWritten;
        while (true) {
            // seen before a process starts, which may end before the file is looked at while it runs
            if (changedSince(projectFile, written)) {
                System.err.println(LOG_PREFIX + Project.FILE_NAME + " changed: resolving the dependencies and starting again");
                return RESTART;
            }
            if (System.getenv(TRACE_ENV) != null) {
                System.err.println(LOG_PREFIX + String.join(" ", command));
            }
            Process process = process(command).inheritIO().start();
            Thread ending = new Thread(process::destroy, "micronaut-child");
            Runtime.getRuntime().addShutdownHook(ending);
            boolean changed;
            try {
                changed = endedToRestart(process, projectFile, written);
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(ending);
                } catch (IllegalStateException _) {
                    // the JVM is shutting down, and the hook runs
                }
            }
            if (changed) {
                return RESTART;
            }
            if (!RelaunchMarker.taken(directory, process.exitValue())) {
                return process.exitValue();
            }
        }
    }

    // Waits for the process to end, and ends it where the project file is written again while it runs: whether it
    // was ended so, or the file was written by the time it ended
    private static boolean endedToRestart(Process process, Path projectFile, long written)
            throws IOException, InterruptedException {
        boolean changed = false;
        while (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            if (changedSince(projectFile, written)) {
                changed = true;
                System.err.println(LOG_PREFIX + Project.FILE_NAME + " changed: resolving the dependencies and starting again");
                process.destroy();
                process.waitFor();
            }
        }
        // a file written as the process ended, after the last look while it ran
        if (!changed && changedSince(projectFile, written)) {
            changed = true;
            System.err.println(LOG_PREFIX + Project.FILE_NAME + " changed: resolving the dependencies and starting again");
        }
        return changed;
    }

    // Whether the project file was written at another time than the one given
    private static boolean changedSince(Path projectFile, long written) throws IOException {
        return Files.isRegularFile(projectFile) && Files.getLastModifiedTime(projectFile).toMillis() != written;
    }

    private int execute(List<String> command) throws IOException, InterruptedException {
        if (System.getenv(TRACE_ENV) != null) {
            System.err.println(LOG_PREFIX + String.join(" ", command));
        }
        Process process = process(command).inheritIO().start();
        // the child ends with the command: a signal that ends one ends the other
        Thread ending = new Thread(process::destroy, "micronaut-child");
        Runtime.getRuntime().addShutdownHook(ending);
        try {
            return process.waitFor();
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(ending);
            } catch (IllegalStateException _) {
                // the JVM is shutting down, and the hook runs
            }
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
                throw new IllegalArgumentException("--update writes micronaut.lock anew and --locked fails on what it does not list: give one of them");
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
