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
import io.micronaut.pyronaut.resolve.MicronautApplicationJsonSchemaBundler;
import io.micronaut.pyronaut.resolve.ProjectDependencies;
import io.micronaut.pyronaut.jarbuild.FatJarPackager;
import io.micronaut.pyronaut.jarbuild.FatJarRequest;
import io.micronaut.pyronaut.nativemetadata.NativeLogback;
import io.micronaut.pyronaut.nativemetadata.NativeResources;
import io.micronaut.pyronaut.nativemetadata.ReachabilityMetadata;
import io.micronaut.pyronaut.toolchain.JavaToolchain;
import io.micronaut.pyronaut.toolchain.Jdk;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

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
    private static final String NODE_MODULES = "node_modules";
    private static final String SNAPSHOT_SUFFIX = "-SNAPSHOT";
    private static final String LOCK_FILE = "micronaut.lock";
    // the files the command wrote outside what it keeps for the project, a path relative to the project on each line
    private static final String OUTPUTS_FILE = "outputs.txt";
    private static final String COMPILE_TOOL = "io.micronaut.typescript.tool.TypeScriptCompile";
    // the start of an error of the sources, as the compile tool reports one: a path, which can have any character, a
    // colon and a space among them, and then the place in the file. A note or a warning can name a place too.
    private static final Pattern SOURCE_DIAGNOSTIC = Pattern.compile("^(?:error: |(?!(?:Note|warning): )\\S.*?(?:\\(\\d+,\\d+\\)|:\\d+): )");
    private static final String NPM_TOOL = "io.micronaut.typescript.tool.NpmPackages";
    private static final String GUEST_LAUNCHER = "io.micronaut.pyronaut.dev.launch.GuestDevMain";
    // nor this: a library the project depends on was compiled again under a running launcher
    private static final int RELAUNCH = -3;
    private static final int TEST_LIVERELOAD_PORT = 35730;
    // how large a configuration of Logback that is read for a native executable can be, and how many it includes
    private static final int MAX_LOGBACK_CONFIGURATION_BYTES = 1024 * 1024;
    private static final int MAX_LOGBACK_CONFIGURATIONS = 1024;
    private static final String LAUNCH_JAR = "micronaut-pyronaut-dev-launch";
    private static final String JAR_TOOL = "io.micronaut.pyronaut.jarbuild.PyronautJarBuildMain";
    private static final String LIBRARY_FORMAT = TypeScriptProject.LIBRARY.value();
    private static final String DOCKER_JVM_FORMAT = ProjectModel.PackagingFormat.DOCKER_JVM.value();
    private static final String NATIVE_FORMAT = TypeScriptProject.NATIVE.value();
    private static final List<String> FORMATS = List.of(ProjectModel.PackagingFormat.FAT_JAR.value(), LIBRARY_FORMAT, DOCKER_JVM_FORMAT, NATIVE_FORMAT);
    private static final String DOCKERFILE = "Dockerfile";
    // the jar of the inspector: org.graalvm.polyglot:inspect, which the guide names, is a POM that stands for it
    private static final String INSPECTOR = "org.graalvm.tools:chromeinspector-tool";
    // what counts the lines an engine runs
    private static final String COVERAGE_TOOL = "org.graalvm.tools:coverage-tool";
    private static final String COVERAGE = "coverage";
    // the names a test file of the project ends with
    private static final String TEST_SUFFIX = ".test.ts";
    private static final String SPEC_SUFFIX = ".spec.ts";
    private static final String BUILD = "build";
    private static final String RUNTIME = "runtime";
    private static final String ERROR_PREFIX = "micronaut: ";
    private static final String TRACE_ENV = "MICRONAUT_TRACE";
    private static final String LOG_PREFIX = "[micronaut] ";
    private static final String RESTARTING = " changed: resolving the dependencies and starting again";
    private static final String CHILD_THREAD = "micronaut-child";
    private static final String NATIVE_IMAGE_CODE = "org.graalvm.nativeimage.imagecode";
    private static final String VITEST = "vitest";
    private static final String TSCONFIG = "tsconfig.json";
    // the configuration the compile tool writes for an editor beside the declarations of a compilation
    private static final String EDITOR_CONFIGURATION = "tsconfig.editor.json";
    private static final String ARTIFACT = "artifact";
    private static final String USAGE = """
        Usage: micronaut <command> [options] [-- arguments of the application]

          create    Creates a project: micronaut create --help
          generate  Writes a controller, a bean, a client, a test or a whole resource:
                    micronaut generate --help
          add       Adds a feature of Micronaut Launch to the project: micronaut add --help
          sync      Resolves the Java dependencies, brings micronaut.lock up to date with them, and
                    writes the declarations of the Java API with the tsconfig.json an editor reads
          build     Compiles the sources and writes dist/<name>-<version>.jar, or with --format
                    docker-jvm a container image of it, or with --format native an executable
          run       Compiles the sources and runs the application
          dev       Runs the application in development mode: an edit is compiled and served
          test      Runs the test files of the test directory; --watch, or -t, runs after each edit
                    the tests whose sources reach what changed, or with --all every test, and
                    serves a page of their results. A test file, a directory of them or a pattern
                    of their names after the command runs those files alone, and --name <pattern>
                    the tests whose name matches, as vitest -t does. --coverage says which lines
                    of the sources the tests ran, and writes coverage/lcov.info
          clean     Removes what the command wrote

          --project-dir <dir>        The project, the working directory by default
          --local-repository <dir>   The local Maven repository: MICRONAUT_LOCAL_REPOSITORY, or else
                                     ~/.m2/repository
          --offline                  Resolves from the local Maven repository alone
          --update                   Resolves again and writes micronaut.lock anew, whatever it lists
          --locked                   Fails if an artifact is not in micronaut.lock, and leaves the file
                                     as it is
          --timings                  Says how long each step took
          --format <format>          For build: fat-jar, library, docker-jvm or native, in place of the
                                     format the project names
          --inspect[=<port>]         For run, dev and test: a debugger attaches to the JavaScript, at
                                     port 9229 unless another is named; --inspect-brk has the
                                     JavaScript wait for it

        What the application runs with, and the image it is put in, are named in the "micronaut" field
        of package.json:

          "micronaut": {
            "jvm": { "options": ["-Xmx384m"] },
            "container": {
              "baseImage": "container-registry.oracle.com/graalvm/jdk:25",
              "image": "registry.example.com/shop:1.0.0"
            }
          }

        micronaut build --format docker-jvm then writes dist/Dockerfile, which runs the jar with those
        options on that image, and builds the image of that name with docker or podman.
        """;

    // The server of test resources of this command, which outlives a start of development mode
    private static TestResourcesSession testResources;
    private static List<Path> testResourcesClasspath = List.of();
    private static ProjectModel.TestResources testResourcesConfigured;
    private static boolean testResourcesHook;

    private final Project project;
    private final Options options;
    // whether the project is compiled for another that depends on it, which has compiled what this one depends on
    private final boolean forAnother;
    // when the project file was written as it was read: development mode starts again for an edit after it
    private final long projectWritten;
    private Jdk jdk;
    private Libraries libraries;
    // why the libraries could not be read again, as it was said, or null where they were
    private String unreadLibraries;
    // whether the last compilation that failed reported errors of the sources and nothing else
    private boolean compiledWithSourceErrors;

    private MicronautMain(Project project, Options options, long projectWritten) {
        this(project, options, projectWritten, false);
    }

    private MicronautMain(Project project, Options options, long projectWritten, boolean forAnother) {
        this.project = project;
        this.options = options;
        this.projectWritten = projectWritten;
        this.forAnother = forAnother;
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

    // The libraries of Micronaut among the npm packages of the project, read once for a run of the command, and again
    // where one of them changes under a running launcher
    Libraries libraries() throws IOException {
        if (libraries == null) {
            libraries = Libraries.of(project);
        }
        return libraries;
    }

    // Compiles the libraries that are projects beside this one, each after what it depends on: the project is
    // compiled and run against their classes. A library that was installed from a registry has its jar.
    private int compileLibraries() throws IOException, InterruptedException {
        for (Libraries.Library library : libraries().all()) {
            if (!library.worked()) {
                continue;
            }
            long started = System.nanoTime();
            MicronautMain compiled = new MicronautMain(library.project(), options, -1, true);
            int status = compiled.sync(false);
            if (status == 0) {
                status = compiled.compile("main", library.project().sources(), compiled.classpath(RUNTIME), true);
            }
            if (status != 0) {
                System.err.println(LOG_PREFIX + "The library " + library.name() + " does not compile: " + library.project().directory());
                return status;
            }
            timed("library " + library.name() + " compiled", started);
        }
        return 0;
    }

    /**
     * @param args the command, its options, and after {@code --} the arguments of the application
     */
    public static void main(String[] args) {
        // The resolver logs through SLF4J, and the command gives it no logger: what fails is said by the command
        // itself. Without a logger SLF4J says on every run that it found none, which this turns off.
        if (System.getProperty("slf4j.internal.verbosity") == null) {
            System.setProperty("slf4j.internal.verbosity", "ERROR");
        }
        // Whoever started the command has gone: a script of package.json whose npm was stopped, a terminal that was
        // closed. Such a stop reaches npm and not what npm started, so the command ends itself, and with it the
        // application it runs.
        ProcessHandle.current().parent().ifPresent(parent -> parent.onExit().thenRun(() -> System.exit(143)));
        System.exit(run(args));
    }

    static int run(String[] args) {
        if (args.length > 0 && List.of("create", "generate", "g", "add").contains(args[0])) {
            return withoutProject(args[0], List.of(args).subList(1, args.length));
        }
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
                case "dev" -> again(main.dev(false), options, true);
                case "test" -> again(main.test(false), options, false);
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

    // Development mode or the tests again, as long as they end so: the project file changed, and the project is read
    // again, resolved again, and run in a process with the new class path. A library that changed is compiled
    // already, and the process is all that is new.
    private static int again(int ended, Options options, boolean dev) throws IOException, InterruptedException {
        int status = ended;
        while (status == RESTART || status == RELAUNCH) {
            MicronautMain main = load(options);
            status = dev ? main.dev(status == RESTART) : main.test(status == RESTART);
        }
        return status;
    }

    // There is no project yet, or nothing of it to resolve: the options of these commands are their own
    private static int withoutProject(String command, List<String> args) {
        try {
            return switch (command) {
                case "create" -> CreateCommand.run(args);
                case "add" -> AddCommand.run(args);
                default -> GenerateCommand.run(args);
            };
        } catch (IOException e) {
            System.err.println(ERROR_PREFIX + e.getMessage());
            return 1;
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
        List<InstallScope> scopes = new ArrayList<>(List.of(InstallScope.BUILD, InstallScope.RUNTIME, InstallScope.DEVELOPMENT_RUNTIME, InstallScope.TEST));
        if (project.testResources()) {
            // what the server of test resources runs with, worked out from what the application depends on: the
            // module for a database where the application has its driver
            scopes.add(InstallScope.TEST_RESOURCES_SERVER);
        }
        Path stamp = project.state().resolve("resolved").resolve("sync.sha256");
        List<Path> lists = new ArrayList<>(scopes.stream().map(scope -> project.classpathFile(scope.cliValue())).toList());
        // the sources of what the application and its tests are compiled against, for the documentation an editor shows
        // in the order of the scopes, which the stamp is written in: an unchanged project keeps its stamp from run to run
        Set<InstallScope> documented = EnumSet.of(InstallScope.RUNTIME, InstallScope.TEST);
        documented.forEach(scope -> lists.add(project.sourcesFile(scope.cliValue())));
        // the settings are read once, as the resolution reads them: a change made while it downloads is a change the
        // next run resolves again for
        String environment = ProjectDependencies.environment();
        // With --locked nothing is taken as resolved before: every artifact is checked against the lock each time,
        // which is what the option promises. Otherwise what was resolved stands while the class paths list the
        // files they listed: an artifact that was deleted from the local repository, or replaced there, is
        // resolved again, and checked against the lock where there is one. Nor is anything taken as resolved
        // where the settings of the user have every artifact verified: that is done by a resolution.
        boolean resolved = !options.update() && !options.locked() && !ProjectDependencies.verifies() && Files.isRegularFile(stamp) && lists.stream().allMatch(Files::isRegularFile)
            && Files.readString(stamp).equals(syncStamp(project, libraries(), options, lock, localRepository, lists, environment));
        if (!resolved) {
            // The lock is of what the project resolves: an edit of the dependencies adds to it and takes out of
            // it, so that the next run checks what this one resolved. With --locked nothing is written, and an
            // artifact that is not listed fails the run. Nor is anything written for a run that leaves test
            // resources out, which resolves less than the project does.
            boolean locked = Files.isRegularFile(lock);
            // with what the libraries of the project run with, so that one resolution finds a version of each artifact
            ProjectDependencies.Resolved dependencies = new ProjectDependencies(GuestLanguage.TYPESCRIPT).withSources(documented).resolve(
                new ProjectDependencies.Request(libraries().merged(project.model()), project.directory(), localRepository, options.offline(), scopes, LOCK_FILE, lockMode(),
                    "Micronaut", "micronaut sync", "micronaut sync --update"));
            lockChanged(dependencies, locked && !options.update()).ifPresent(change -> System.err.println(LOG_PREFIX + change));
            Files.createDirectories(stamp.getParent());
            for (Map.Entry<InstallScope, List<Path>> scope : dependencies.classpaths().entrySet()) {
                write(project.classpathFile(scope.getKey().cliValue()), String.join("\n", scope.getValue().stream().map(Path::toString).toList()) + "\n");
            }
            for (InstallScope scope : documented) {
                List<Path> sources = dependencies.sources().getOrDefault(scope, List.of());
                write(project.sourcesFile(scope.cliValue()), String.join("\n", sources.stream().map(Path::toString).toList()) + "\n");
            }
            // the lock may have been written just now: the stamp is of what the next run will read
            write(stamp, syncStamp(project, libraries(), options, lock, localRepository, lists, environment));
        }
        timed(resolved ? "dependencies (as resolved before)" : "dependencies resolved", started);
        if (!forAnother) {
            int libraries = compileLibraries();
            if (libraries != 0) {
                return libraries;
            }
        }
        return declarations ? writeDeclarations() : 0;
    }

    // The declarations of the Java API are written by a compilation, which also says what does not compile. That the
    // sources do not compile is said and does not fail this step: it is the one npm runs when a project is installed,
    // and a project is installed to be worked on, with the errors it has.
    private int writeDeclarations() throws IOException, InterruptedException {
        int compiled = compile("main", project.sources(), classpath(RUNTIME), true);
        boolean ofTests = compiled == 0;
        if (ofTests) {
            compiled = compileTestsForEditor();
        }
        writeEditorConfiguration();
        // what does not compile is the sources' only where the compiler said so of them: a compiler that failed of
        // itself, or could not start, wrote no declarations, and those of an earlier run would stand for them
        if (compiled == 0 || !compiledWithSourceErrors || !Files.isRegularFile(project.work(ofTests ? "test" : "main").resolve(EDITOR_CONFIGURATION))) {
            return compiled;
        }
        if (ofTests) {
            System.err.println(LOG_PREFIX + "The tests do not compile. The declarations an editor reads of them are written; `micronaut test` fails until they compile.");
        } else {
            System.err.println(LOG_PREFIX + "The sources do not compile. The dependencies are resolved and the declarations of the Java API are written; `micronaut build` fails until the sources compile.");
        }
        return 0;
    }

    // The tests are compiled as well, for what an editor reads of them: the declarations of what the tests have
    // beside the application, as the module a test asks the application for a bean by. The status is the compile
    // tool's, and zero where there is nothing to compile them with, which is said.
    private int compileTestsForEditor() throws IOException, InterruptedException {
        if (!Files.isDirectory(project.tests())) {
            return 0;
        }
        if (!Files.isDirectory(project.nodeModules().resolve(VITEST))) {
            // The tests are written against Vitest, whose declarations they are checked with. Without the package
            // every test file would fail to compile, with errors that say nothing of the cause.
            System.err.println(LOG_PREFIX + "The tests are not compiled, and an editor is not told of them: vitest is not installed. Add it to the devDependencies of " + Project.FILE_NAME + ".");
            return 0;
        }
        List<Path> against = new ArrayList<>();
        against.add(project.classes("main"));
        against.addAll(classpath("test"));
        return compile("test", project.tests(), against, false);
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
     * @param libraries       the libraries of the project
     * @param options         what the command was asked
     * @param lock            the lock of the project, which may not be there
     * @param localRepository the local Maven repository
     * @param lists           the files that list the class path of a scope each
     * @return the digest of what a resolution depends on
     * @throws IOException if the lock or a list cannot be read
     */
    static String syncStamp(Project project, Libraries libraries, Options options, Path lock, Path localRepository, List<Path> lists) throws IOException {
        return syncStamp(project, libraries, options, lock, localRepository, lists, ProjectDependencies.environment());
    }

    // with the settings the resolution read
    private static String syncStamp(Project project, Libraries libraries, Options options, Path lock, Path localRepository, List<Path> lists,
        String environment) throws IOException {
        return digest(project.described() + "\n" + libraries.described() + "\n"
            + (Files.isRegularFile(lock) ? Files.readString(lock) : "") + "\n" + localRepository + "\n" + options.offline() + options.locked() + "\n" + GuestLanguage.TYPESCRIPT
            + "\n" + environment + "\n" + installed() + "\n" + artifacts(lists));
    }

    private ProjectDependencies.Lock lockMode() {
        return lockMode(options, project.testResources() && testResourcesDisabled(System::getenv));
    }

    /**
     * --locked checks against the lock, --update records it anew, and otherwise it is kept up to date. A run that
     * PYRONAUT_TEST_RESOURCES_DISABLED leaves test resources out of resolves less than the project does: the lock is
     * checked and not written, so that it keeps what the project resolves for the runs that have them.
     *
     * @param options                 what the command was asked
     * @param testResourcesLeftOut    whether the project has test resources that this run leaves out
     * @return how the lock takes part in the resolution
     */
    static ProjectDependencies.Lock lockMode(Options options, boolean testResourcesLeftOut) {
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
     * Writes a file whole where it does not hold the text already, and leaves it with the time it has otherwise.
     *
     * @param file the file
     * @param text what it holds
     * @throws IOException if it cannot be read or written
     */
    static void writeIfChanged(Path file, String text) throws IOException {
        if (!Files.isRegularFile(file) || !Files.readString(file).equals(text)) {
            write(file, text);
        }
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
        Path file = project.directory().resolve(TSCONFIG);
        Path generated = project.work("main").resolve(EDITOR_CONFIGURATION);
        String extended = "./" + project.directory().relativize(generated).toString().replace(File.separatorChar, '/');
        if (!Files.exists(file) && Files.isRegularFile(generated)) {
            Files.writeString(file, "{\n  \"extends\": " + jsonString(extended) + "\n}\n");
        } else if (Files.isRegularFile(file) && Files.isRegularFile(generated) && !Files.readString(file).contains(generated.getFileName().toString())) {
            // the project's own file is left as it is, and is said to lack what an editor finds the Java API by
            System.err.println(LOG_PREFIX + "tsconfig.json does not extend " + extended + ": an editor finds the declarations of the Java API once it has \"extends\": \"" + extended + "\"");
        }
        // The tests have declarations of their own, of what they have beside the application: an editor takes the
        // tsconfig.json nearest to a file, so their directory has one. It names the sources of the application
        // themselves, where the compilation of the tests has their declarations as they were when it ran.
        Path tests = project.tests().resolve(TSCONFIG);
        Path testing = project.work("test").resolve(EDITOR_CONFIGURATION);
        if (Files.isDirectory(project.tests()) && Files.isRegularFile(testing)) {
            String configuration = testConfiguration(project.tests(), project.sources(), testing);
            writeTestConfiguration(tests, configuration, writtenLast(project, tests));
        }
        // and the schema of the "micronaut" field, for an editor that is pointed at it
        Path schema = project.state().resolve("schemas").resolve("package.schema.json");
        String described = new ProjectJsonSchemaGenerator().generate(TypeScriptProject.PACKAGE_JSON);
        if (!Files.isRegularFile(schema) || !Files.readString(schema).equals(described)) {
            Files.createDirectories(schema.getParent());
            Files.writeString(schema, described);
        }
        // and the schema of the application's configuration, which a configuration in JSON names: one that names
        // none is given the entry, as Pyronaut gives a configuration in TOML its line
        Path configuration = ConfigurationSchema.write(schema.getParent(), classpath(RUNTIME));
        List<Path> roots = new ArrayList<>(project.resourceRoots());
        roots.addAll(project.testResourceRoots());
        for (Path root : roots) {
            if (configuration != null) {
                for (Path named : ConfigurationSchema.name(root, configuration)) {
                    System.err.println(LOG_PREFIX + shown(project.directory(), named) + " names the schema of its configuration now, for an editor");
                }
            } else {
                // no jar describes the configuration any more, and the schema that was written is gone
                Path removed = schema.getParent().resolve(MicronautApplicationJsonSchemaBundler.SCHEMA_FILE_NAME);
                for (Path unnamed : ConfigurationSchema.unname(root, removed)) {
                    System.err.println(LOG_PREFIX + shown(project.directory(), unnamed) + " names no schema of its configuration now: no dependency describes it");
                }
            }
        }
    }

    /**
     * @param directory the directory of the project
     * @param file      a file
     * @return the file as it is said: relative to the project, or as it is where it cannot be, as on another drive
     */
    static String shown(Path directory, Path file) {
        try {
            return directory.relativize(file).toString();
        } catch (IllegalArgumentException e) {
            return file.toAbsolutePath().toString();
        }
    }

    /**
     * @param tests     the directory of the tests
     * @param sources   the directory of the sources of the application
     * @param generated the configuration the compile tool wrote for the tests
     * @return the tsconfig.json of the directory of the tests
     */
    static String testConfiguration(Path tests, Path sources, Path generated) {
        String application = relative(tests, sources);
        String extended = relative(tests, generated);
        String declarations = relative(tests, generated.resolveSibling(".micronaut").resolve("types"));
        return "{\n  \"extends\": " + jsonString(extended) + ",\n  \"compilerOptions\": {\n    \"rootDirs\": [\".\", " + jsonString(application)
            + "]\n  },\n  \"include\": [\".\", " + jsonString(application) + ", " + jsonString(declarations) + "]\n}\n";
    }

    /**
     * Writes the tsconfig.json of the tests where there is none, and again where it is still what was written last, as
     * where the sources of the application are elsewhere now. One that says anything else is the project's own.
     *
     * @param file          the tsconfig.json
     * @param configuration what it is to say
     * @param written       what was written last, which is kept beside the state of the project
     * @throws IOException if one of them cannot be read or written
     */
    static void writeTestConfiguration(Path file, String configuration, Path written) throws IOException {
        if (Files.exists(file)) {
            String there = Files.isRegularFile(file) ? configurationIn(file) : null;
            if (!configuration.equals(there)) {
                if (there == null || !Files.isRegularFile(written) || !there.equals(configurationIn(written))) {
                    return;
                }
                Files.writeString(file, configuration);
            }
        } else {
            Files.writeString(file, configuration);
        }
        if (!Files.isRegularFile(written) || !configuration.equals(configurationIn(written))) {
            write(written, configuration);
        }
    }

    /**
     * @param project the project
     * @param file    a file this command writes
     * @return where what was written there last is kept: another file has another place, as the configuration of tests
     *     that are in another directory now, which may have one of their own
     */
    static Path writtenLast(Project project, Path file) {
        return project.state().resolve("editor").resolve(digest(relative(project.directory(), file)).substring(0, 16) + ".json");
    }

    // What a configuration says, whichever way its lines end, as git may write them, and in whatever encoding it is
    private static String configurationIn(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    // A path as a string of JSON: a directory may be named with a quote, a backslash or a control character
    static String jsonString(String text) {
        StringBuilder json = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                default -> {
                    if (c < 0x20) {
                        json.append(String.format("\\u%04x", (int) c));
                    } else {
                        json.append(c);
                    }
                }
            }
        }
        return json.append('"').toString();
    }

    // A path as a configuration in a directory names it: relative to it, or whole where it cannot be, as on another drive
    private static String relative(Path from, Path to) {
        Path target = to.toAbsolutePath().normalize();
        Path relative;
        try {
            relative = from.toAbsolutePath().normalize().relativize(target);
        } catch (IllegalArgumentException _) {
            return target.toString().replace(File.separatorChar, '/');
        }
        String path = relative.toString().replace(File.separatorChar, '/');
        return path.startsWith(".") ? path : "./" + path;
    }

    // What a build and a run start from: the project in step with its file, its sources compiled, the modules of
    // its npm packages written and its front end bundled
    private int compiledWithFrontEnd() throws IOException, InterruptedException {
        int status = sync(false);
        if (status == 0) {
            status = compile("main", project.sources(), classpath(RUNTIME), true);
        }
        if (status == 0) {
            status = npmModules("main", project.npmDependencies(), project.npmDependencies());
        }
        return status == 0 ? frontEnd(true, false, false) : status;
    }

    private int build() throws IOException, InterruptedException {
        int status = compiledWithFrontEnd();
        if (status != 0) {
            return status;
        }
        long started = System.nanoTime();
        String format = options.format() == null ? project.format() : options.format();
        checkFormat(format);
        if (format.equals(NATIVE_FORMAT)) {
            return nativeExecutable();
        }
        Path jar = project.directory().resolve("dist").resolve(project.jarName());
        List<Path> resources = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("main"))) {
            resources.add(project.npmModules("main"));
        }
        resources.addAll(resourceRoots(false));
        // A jar is written when what goes into it changed: the classes, the resources, the class path, and the
        // command that writes it. A build that changed nothing leaves the file as it is, with the time it has.
        List<Path> packagedRoots = new ArrayList<>(resources);
        packagedRoots.add(project.classes("main"));
        Path stamp = project.state().resolve("dist").resolve(project.jarName() + ".sha256");
        String inputs = digest(format + "\n" + jar + "\n" + project.name() + "\n" + project.version() + "\n" + listing(packagedRoots) + "\n"
            + classpathState(classpath(RUNTIME)) + "\n" + installed());
        if (Files.isRegularFile(jar) && Files.isRegularFile(stamp) && Files.readString(stamp).equals(inputs)) {
            timed("jar (as written before)", started);
            System.out.println(project.directory().relativize(jar));
            return format.equals(DOCKER_JVM_FORMAT) ? containerImage(jar) : 0;
        }
        if (project.library()) {
            // A library is a jar of its own classes, its npm packages and its resources: what depends on it resolves
            // the Java artifacts it names, and has nothing of them twice.
            List<Path> roots = new ArrayList<>();
            roots.add(project.classes("main"));
            roots.addAll(resources);
            LibraryJar.write(jar, roots, project.name(), project.version());
        } else {
            status = packageApplication(jar, resources);
            if (status != 0) {
                return status;
            }
        }
        write(stamp, inputs);
        // noted once the jar is written: a build that failed before leaves a file of that name alone at clean
        recordOutput(project, jar);
        timed("jar written", started);
        System.out.println(project.directory().relativize(jar));
        return format.equals(DOCKER_JVM_FORMAT) ? containerImage(jar) : 0;
    }

    // A library is built as one, and only a library
    private void checkFormat(String format) {
        if (format.equals(LIBRARY_FORMAT) != project.library()) {
            throw new IllegalArgumentException(project.library() ? "The project is a library, which is built as one: a jar of its own classes"
                : "A library says so in its " + Project.FILE_NAME + ", for what depends on it: \"packaging\": { \"format\": \"library\" } in the \"" + Project.FIELD + "\" field");
        }
    }

    // The jar of an application: its classes, its resources and what it runs with
    private int packageApplication(Path jar, List<Path> resources) throws IOException, InterruptedException {
        // the class path the application is packaged with: its libraries, and what was resolved
        Path packaged = project.classpathFile(RUNTIME);
        if (!libraries().isEmpty()) {
            packaged = project.classpathFile("runtime-packaged");
            write(packaged, String.join("\n", classpath(RUNTIME).stream().map(Path::toString).toList()) + "\n");
        }
        Path packager = packagerLibraries();
        if (packager == null) {
            new FatJarPackager().packageApplication(FatJarRequest.builder(jar, project.classes("main"), Project.MAIN_CLASS)
                .resourceDirectories(resources)
                .classpath(classpath(RUNTIME))
                .applicationName(project.name())
                .applicationVersion(project.version())
                .build());
            return 0;
        }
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
            "--classpath-file=" + packaged, "--name=" + project.name(), "--version=" + project.version(), "--main-class=" + Project.MAIN_CLASS));
        for (Path directory : resources) {
            command.add("--resource-dir=" + directory);
        }
        return execute(command);
    }

    // The files of directories, each with its size and when it was written: what tells that one of them changed
    /**
     * @param classpath the entries of a class path
     * @return what is in them as well as where they are: a linked library's directory, or a jar written again where it
     *     was, changes what is packaged without changing the class path
     * @throws IOException if an entry cannot be read
     */
    static String classpathState(List<Path> classpath) throws IOException {
        StringBuilder state = new StringBuilder();
        for (Path entry : classpath) {
            state.append(entry).append('\n');
            if (Files.isDirectory(entry)) {
                state.append(listing(List.of(entry)));
            } else if (Files.isRegularFile(entry)) {
                state.append(Files.size(entry)).append(' ').append(Files.getLastModifiedTime(entry).toMillis()).append('\n');
            }
        }
        return state.toString();
    }

    private static String listing(List<Path> roots) throws IOException {
        StringBuilder text = new StringBuilder();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                    text.append(file).append(' ').append(Files.size(file)).append(' ').append(Files.getLastModifiedTime(file).toMillis()).append('\n');
                }
            }
        }
        return text.toString();
    }

    /**
     * @param project the project
     * @param jar     the jar of the application
     * @return the Dockerfile beside the jar that runs it, noted as what the build writes, which clean removes
     * @throws IOException if it cannot be written
     */
    static Path dockerfile(Project project, Path jar) throws IOException {
        TypeScriptProject.Settings settings = project.typescript();
        Path dockerfile = jar.resolveSibling(DOCKERFILE);
        writeIfChanged(dockerfile, Packaging.dockerfile(settings.baseImage(), jar.getFileName().toString(), settings.jvmOptions()));
        recordOutput(project, dockerfile);
        return dockerfile;
    }

    // A container image of the jar: a Dockerfile beside it, and the image that docker or podman builds from the two
    private int containerImage(Path jar) throws IOException, InterruptedException {
        long started = System.nanoTime();
        TypeScriptProject.Settings settings = project.typescript();
        Path dockerfile = dockerfile(project, jar);
        System.out.println(project.directory().relativize(dockerfile));
        String tool = Packaging.containerTool();
        if (tool == null) {
            throw new IllegalStateException("Neither docker nor podman is on the path, so no image was built. " + project.directory().relativize(dockerfile)
                + " is written: build the image from it, or name the program that does with MICRONAUT_CONTAINER_TOOL");
        }
        String image = settings.image() == null || settings.image().isBlank() ? Packaging.imageName(project.name(), project.version()) : settings.image();
        // only the jar is sent to what builds the image: the directory may have the jars of other builds
        Path context = project.state().resolve("dist").resolve("image");
        deleteRecursively(context);
        Files.createDirectories(context);
        Files.copy(jar, context.resolve(jar.getFileName()));
        Files.copy(dockerfile, context.resolve(DOCKERFILE));
        int status = execute(List.of(tool, BUILD, "--tag", image, "--file", context.resolve(DOCKERFILE).toString(), context.toString()));
        deleteRecursively(context);
        if (status == 0) {
            timed("image built", started);
            System.out.println(image);
        }
        return status;
    }

    // An executable of the application, built by native-image of the GraalVM the command runs the application with
    private int nativeExecutable() throws IOException, InterruptedException {
        long started = System.nanoTime();
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path nativeImage = jdk().home().resolve("bin").resolve(windows ? "native-image.cmd" : "native-image");
        if (!Files.isRegularFile(nativeImage)) {
            throw new IllegalStateException("The JDK the application is built with has no native-image: " + jdk().home() + ". An executable is built with a GraalVM, which JAVA_HOME names");
        }
        String name = project.jarName();
        Path executable = project.directory().resolve("dist").resolve(name.substring(0, name.length() - ".jar".length()) + (windows ? ".exe" : ""));
        Files.createDirectories(executable.getParent());
        List<Path> runtime = classpath(RUNTIME);
        List<Path> classpath = new ArrayList<>(applicationRoots("main", false));
        classpath.addAll(runtime);
        // what the build plugins of GraalVM add for the libraries of an application: without it Netty is
        // initialized as the image is built, and the build fails on the loggers it then holds
        ReachabilityMetadata.Selection metadata = reachabilityMetadata(runtime);
        List<String> more = new ArrayList<>(metadata.exclusions(classpath, entry -> {
            String coordinates = coordinates(entry);
            return coordinates == null ? null : coordinates.substring(0, coordinates.lastIndexOf(':'));
        }));
        more.addAll(metadata.configuration(List.of(imageResources(classpath, libraryJars()))));
        timed("reachability metadata of " + metadata.modules().size() + " libraries selected", started);
        more.addAll(namedImageOptions(project, System.getenv("MICRONAUT_NATIVE_IMAGE_OPTIONS")));
        Path argsFile = project.state().resolve("native-image.args");
        int status;
        try {
            status = execute(Packaging.nativeImage(nativeImage, classpath, Project.MAIN_CLASS, executable, more, argsFile));
        } finally {
            Files.deleteIfExists(argsFile);
        }
        if (status == 0) {
            // noted once it is built: a build that failed before leaves a file of that name alone at clean
            recordOutput(project, executable);
            timed("executable built", started);
            System.out.println(project.directory().relativize(executable));
        }
        return status;
    }

    /**
     * @param project     the project
     * @param environment the options the environment names, or null
     * @return the options of {@code native-image} the developer names: those of the project, each an argument as it is
     *     written there, and then those of the environment, which are for one build and have the last word
     */
    static List<String> namedImageOptions(Project project, String environment) {
        List<String> named = new ArrayList<>(project.model().settings().build().nativeImageArgs());
        if (environment != null && !environment.isBlank()) {
            named.addAll(List.of(environment.strip().split("\\s+")));
        }
        return named;
    }

    // The resources of the project, which an image has only where it is told of them, as the build plugins of
    // GraalVM tell it: the files of every directory of the class path, but for the classes, for what Micronaut
    // includes in every image of itself and for what configures the image. The configuration that names them is
    // written among what the command keeps for the project, and its directory is returned. With it is written which
    // classes a configuration of Logback among those resources names, which Logback makes by reflection.
    private Path imageResources(List<Path> classpath, List<Path> libraryJars) throws IOException {
        Path directory = project.state().resolve("native").resolve("resources");
        Map<String, Path> named = resourceFiles(classpath);
        Logged logged = logged(classpath, project.directory());
        // what a configuration includes of a jar is a resource the image needs as well: Logback reads it as it starts
        Set<String> resources = new TreeSet<>(imageResourceNames(named, libraryJars));
        resources.addAll(logged.resources());
        write(directory.resolve(NativeResources.FILE_NAME), NativeResources.configuration(resources));
        if (logged.classes().isEmpty()) {
            Files.deleteIfExists(directory.resolve(NativeLogback.FILE_NAME));
        } else {
            write(directory.resolve(NativeLogback.FILE_NAME), NativeLogback.configuration(logged.classes()));
        }
        return directory;
    }

    /**
     * @param classpath   the class path of the image
     * @param libraryJars the jars of the libraries installed from npm, which are among the libraries of the project
     *                    as the directories of those that are linked are
     * @return the names of the resources of the project and of its libraries
     * @throws IOException if an entry cannot be read
     */
    static Set<String> imageResourceNames(List<Path> classpath, List<Path> libraryJars) throws IOException {
        return imageResourceNames(resourceFiles(classpath), libraryJars);
    }

    // As above, with the resources of the directories of the class path already read
    private static Set<String> imageResourceNames(Map<String, Path> named, List<Path> libraryJars) throws IOException {
        Set<String> resources = new TreeSet<>(named.keySet());
        for (Path jar : libraryJars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                zip.stream().filter(entry -> !entry.isDirectory()).map(ZipEntry::getName)
                    .filter(name -> isImageResource(name) && !name.equals(JarFile.MANIFEST_NAME)).forEach(resources::add);
            }
        }
        return resources;
    }

    // The resources of the directories of the class path by name, the first of a name winning as it does at run time
    private static Map<String, Path> resourceFiles(List<Path> classpath) throws IOException {
        Map<String, Path> named = new LinkedHashMap<>();
        for (Path entry : classpath) {
            if (!Files.isDirectory(entry)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(entry)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String name = entry.relativize(file).toString().replace(File.separatorChar, '/');
                    if (isImageResource(name)) {
                        named.putIfAbsent(name, file);
                    }
                }
            }
        }
        return named;
    }

    /**
     * @param classpath the class path of the image
     * @param directory the directory of the project
     * @return what the configurations of Logback need of the image
     * @throws IOException if the configuration Logback starts with, or one it includes, cannot be read, or is larger
     *     than a configuration can be
     */
    static Logged logged(List<Path> classpath, Path directory) throws IOException {
        // what Logback reads as it starts, of a directory or a jar, and what that includes: another resource named as
        // a configuration is is no configuration unless one includes it. Logback starts with the first of the entry
        // configurations the class path has; another is read beside it for what it needs only where it can be, and
        // one that cannot be read does not stop the build of an application that never reads it.
        Set<String> logged = new TreeSet<>();
        Set<String> resources = new TreeSet<>();
        boolean started = false;
        for (String name : NativeLogback.entryConfigurations()) {
            NativeLogback.Include entry = new NativeLogback.Include(false, name);
            if (!started) {
                started = readLogback(entry, classpath, directory, logged, resources);
                continue;
            }
            Set<String> otherLogged = new TreeSet<>();
            Set<String> otherResources = new TreeSet<>();
            try {
                readLogback(entry, classpath, directory, otherLogged, otherResources);
            } catch (IOException | IllegalStateException _) {
                continue;
            }
            logged.addAll(otherLogged);
            resources.addAll(otherResources);
        }
        return new Logged(logged, resources);
    }

    // A configuration of Logback and what it includes, at any depth: whether the configuration itself is there to read.
    // What is included more than once is read as often, since the properties defined until then may name others of it.
    private static boolean readLogback(NativeLogback.Include entry, List<Path> classpath, Path directory, Set<String> logged, Set<String> resources) throws IOException {
        int[] read = {0};
        Optional<Set<String>> classes = NativeLogback.<IOException>read(entry, include -> {
            if (++read[0] > MAX_LOGBACK_CONFIGURATIONS) {
                throw new IOException("The configurations of Logback include more than " + MAX_LOGBACK_CONFIGURATIONS + " others");
            }
            Optional<byte[]> configuration = include.file() ? includedFile(directory, include.path()) : resource(classpath, directory, include.path());
            if (configuration.isPresent() && !include.file()) {
                resources.add(include.path());
            }
            return configuration.orElse(null);
        });
        classes.ifPresent(logged::addAll);
        return classes.isPresent();
    }

    // A file a configuration of Logback includes, where it is one of the project's: by where it really is, so that
    // no link of the project leads out of it
    private static Optional<byte[]> includedFile(Path directory, String path) throws IOException {
        Path root = directory.toRealPath();
        Optional<Path> file = fileBelow(root, path);
        if (file.isEmpty()) {
            return Optional.empty();
        }
        Path real = file.get().toRealPath();
        if (!real.startsWith(root)) {
            return Optional.empty();
        }
        try (InputStream in = Files.newInputStream(real)) {
            return Optional.of(configuration(in, path));
        }
    }

    /**
     * @param root a directory
     * @param name a name a configuration of Logback has for a file or a resource, as it is written there
     * @return the file of that name in the directory or below it, or empty where there is none, as where no file of
     *     the system can have such a name, as one with a colon on Windows
     */
    static Optional<Path> fileBelow(Path root, String name) {
        Path file;
        try {
            file = root.resolve(name).normalize();
        } catch (InvalidPathException _) {
            return Optional.empty();
        }
        return file.startsWith(root) && Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
    }

    // A configuration of Logback, which is a small file: one larger than a configuration can be is refused rather
    // than read whole
    private static byte[] configuration(InputStream in, String name) throws IOException {
        byte[] read = in.readNBytes(MAX_LOGBACK_CONFIGURATION_BYTES + 1);
        if (read.length > MAX_LOGBACK_CONFIGURATION_BYTES) {
            throw new IOException("The configuration of Logback " + name + " is larger than " + MAX_LOGBACK_CONFIGURATION_BYTES + " bytes");
        }
        return read;
    }

    // A resource of the class path, the first of its name winning as it does at run time: of a directory, or of a jar
    private static Optional<byte[]> resource(List<Path> classpath, Path project, String name) throws IOException {
        for (Path entry : classpath) {
            Optional<byte[]> found = Optional.empty();
            if (Files.isDirectory(entry)) {
                found = directoryResource(entry, project, name);
            } else if (Files.isRegularFile(entry) && entry.getFileName().toString().endsWith(".jar")) {
                found = jarResource(entry, name);
            }
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    // The resource of a directory of the class path, as its class loader finds it: the file of the name in the
    // directory itself, with what ./ and ../ say of it, so that ./logging/appenders.xml is logging/appenders.xml; not
    // a file of a directory below it that is another entry of the class path, nor one out of it. A link leads to a file of the
    // directory or of the project, as one to a file that is included does.
    private static Optional<byte[]> directoryResource(Path directory, Path project, String name) throws IOException {
        Optional<Path> file = fileBelow(directory.toAbsolutePath().normalize(), name);
        if (file.isEmpty()) {
            return Optional.empty();
        }
        Path real = file.get().toRealPath();
        if (!real.startsWith(directory.toRealPath()) && !real.startsWith(project.toRealPath())) {
            return Optional.empty();
        }
        try (InputStream in = Files.newInputStream(real)) {
            return Optional.of(configuration(in, name));
        }
    }

    // The resource of a jar of the class path, where it has an entry of its name
    private static Optional<byte[]> jarResource(Path jar, String name) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry found = zip.getEntry(name);
            if (found == null || found.isDirectory()) {
                return Optional.empty();
            }
            String described = name + " in " + jar.getFileName();
            if (found.getSize() > MAX_LOGBACK_CONFIGURATION_BYTES) {
                throw new IOException("The configuration of Logback " + described + " is larger than " + MAX_LOGBACK_CONFIGURATION_BYTES + " bytes");
            }
            try (InputStream in = zip.getInputStream(found)) {
                return Optional.of(configuration(in, described));
            }
        }
    }

    private static boolean isImageResource(String name) {
        return !name.endsWith(".class") && !name.startsWith("META-INF/native-image/") && !name.startsWith("META-INF/micronaut/");
    }

    // The jars of the libraries that were installed from npm, as they were published
    private List<Path> libraryJars() throws IOException {
        List<Path> jars = new ArrayList<>();
        for (Libraries.Library library : libraries().all()) {
            if (library.jar() != null && Files.isRegularFile(library.jar())) {
                jars.add(library.jar());
            }
        }
        return jars;
    }

    // The metadata the GraalVM reachability metadata repository has for the libraries the application runs with,
    // unless the project turns it off. The repository is an artifact, resolved by itself as the inspector is, in
    // the version the project names or else the one the command was built with, and extracted once among what the
    // command keeps for the project.
    private ReachabilityMetadata.Selection reachabilityMetadata(List<Path> runtime) throws IOException {
        ProjectModel.Build build = project.model().settings().build();
        ProjectModel.Metadata named = build == null ? null : build.metadata();
        if (named != null && Boolean.FALSE.equals(named.enabled())) {
            return ReachabilityMetadata.Selection.NONE;
        }
        String version = metadataVersion(named == null ? null : named.version());
        Path extracted = project.state().resolve("native").resolve("reachability-metadata-" + version);
        if (!Files.isDirectory(extracted)) {
            Path archive = resolvedBeside("native-metadata-" + version, "native-metadata", ReachabilityMetadata.coordinates(version), "micronaut build --format native").stream()
                .filter(entry -> entry.getFileName().toString().endsWith("-repository.zip")).findFirst()
                .orElseThrow(() -> new IllegalStateException("The reachability metadata " + version + " was resolved without its archive"));
            try (InputStream content = Files.newInputStream(archive)) {
                ReachabilityMetadata.extract(content, extracted);
            }
        }
        Set<String> without = named == null || named.excludedModules() == null ? Set.of() : Set.copyOf(named.excludedModules());
        List<String> artifacts = new ArrayList<>();
        for (Path entry : runtime) {
            String coordinates = coordinates(entry);
            if (coordinates != null && !without.contains(coordinates.substring(0, coordinates.lastIndexOf(':')))) {
                artifacts.add(coordinates);
            }
        }
        return ReachabilityMetadata.select(extracted, artifacts);
    }

    /**
     * @param named the version of the reachability metadata the project names, or null
     * @return that version, or the one the command was built with: a version is a name of files the command keeps,
     *     so it is a version and no path
     */
    static String metadataVersion(String named) {
        if (named == null || named.isBlank()) {
            return CommandVersions.REACHABILITY_METADATA;
        }
        String version = named.strip();
        if (!version.matches("[0-9A-Za-z][0-9A-Za-z._+-]*") || version.contains("..")) {
            throw new IllegalArgumentException("The version of the reachability metadata is no version: " + version);
        }
        return version;
    }

    // The artifact that an entry of a class path is, as group:artifact:version, by where it is in the local Maven
    // repository, or null for an entry that is none: the classes of the project or of a library beside it
    private String coordinates(Path entry) {
        Path repository = localRepository();
        Path file = entry.toAbsolutePath().normalize();
        if (!file.startsWith(repository) || !Files.isRegularFile(file)) {
            return null;
        }
        Path relative = repository.relativize(file);
        int names = relative.getNameCount();
        if (names < 4) {
            return null;
        }
        List<String> group = new ArrayList<>();
        relative.subpath(0, names - 3).forEach(name -> group.add(name.toString()));
        return String.join(".", group) + ":" + relative.getName(names - 3) + ":" + relative.getName(names - 2);
    }

    // The directories of resources of the application: the bundles of its front end, then its own, and after them,
    // where the project has no logging configuration and runs with Logback, one of the command's with a
    // configuration that logs at INFO
    private List<Path> resourceRoots(boolean development) throws IOException {
        List<Path> roots = new ArrayList<>();
        Path bundles = project.webOutput(development);
        if (project.web() != null && Files.isDirectory(bundles)) {
            // the bundles of the front end, which the command wrote: those of a build, or those of the tests. They
            // come first, as the first resource of a name is the one the application loads: a file of the project's
            // resources by the name of a bundle does not stand in for the bundle the command just wrote.
            roots.add(bundles);
        }
        roots.addAll(project.resourceRoots());
        boolean configured = roots.stream().anyMatch(root -> Files.isRegularFile(root.resolve("logback.xml")) || Files.isRegularFile(root.resolve("logback-test.xml")));
        if (!configured && Files.isRegularFile(project.classpathFile(RUNTIME)) && classpath(RUNTIME).stream().anyMatch(entry -> entry.getFileName().toString().startsWith("logback-classic"))) {
            roots.add(defaultLogging(project));
        }
        return roots;
    }

    /**
     * @param project the project
     * @return the directory of the command's configuration of Logback, written where it is not there as it is: a
     *     build that writes it again changes the time the jar is told to be written again by
     * @throws IOException if it cannot be written
     */
    static Path defaultLogging(Project project) throws IOException {
        Path defaults = project.state().resolve("defaults");
        writeIfChanged(defaults.resolve("logback.xml"), Packaging.logback());
        return defaults;
    }

    // The options of the compile tool: those of the project, and where a debugger is asked for, that each module
    // carries its source map, by which the debugger shows the TypeScript and stops in it
    // The front end of the project, where it has one: its pages are checked against the client the build of the
    // server wrote, by the compiler of the project, and bundled for the server and for the browser. A command
    // that leaves the compiling to the launcher compiles first where a source is newer than the client, so that a
    // page is checked against the routes as they are. In development mode what does not compile is said and the
    // command goes on: the page is being edited.
    private int frontEnd(boolean compiled, boolean development, boolean lenient) throws IOException, InterruptedException {
        Path web = project.web();
        if (web == null) {
            return 0;
        }
        if (!Files.isDirectory(web)) {
            throw new IllegalArgumentException("The front end of the project, " + project.directory().relativize(web) + ", is not there");
        }
        long started = System.nanoTime();
        // each step goes on from one that failed in development mode, and the first that failed ends the others
        int status = compiled ? 0 : clientCompiled();
        if (status == 0 || lenient) {
            status = frontEndChecked(web);
        }
        if (status == 0 || lenient) {
            status = bundled(web, development, lenient);
        }
        if (status != 0 && !lenient) {
            return status;
        }
        timed("front end", started);
        return 0;
    }

    // The sources compiled where the client of the front end, which the build writes from them, is older than one of
    // them or than one of the libraries the project works on
    private int clientCompiled() throws IOException, InterruptedException {
        if (writesClient() && FrontEnd.clientStale(project, libraries())) {
            return compile("main", project.sources(), classpath(RUNTIME), true);
        }
        return 0;
    }

    // Whether the build writes the client the pages import, from the routes: where it has the module that does
    private boolean writesClient() throws IOException {
        return classpath(BUILD).stream().anyMatch(entry -> entry.getFileName().toString().startsWith("micronaut-http-browser-client"));
    }

    // The pages checked by the compiler of the project, where the front end has a configuration of it
    private int frontEndChecked(Path web) throws IOException, InterruptedException {
        if (!Files.isRegularFile(web.resolve(TSCONFIG))) {
            return 0;
        }
        int status = execute(FrontEnd.check(project.tsc(), web, false));
        if (status != 0) {
            System.err.println(LOG_PREFIX + "The front end does not compile");
        }
        return status;
    }

    // The bundle of the server and that of the browser, each of the entry of its name. A bundle whose entry was
    // taken away is no part of the application any more, and neither is what a bundle wrote beside it before and
    // does not now, as the stylesheet of CSS its entry no longer imports. Each is written apart first, into a
    // directory of this run's own that another command bundling at the same time does not touch: what was written
    // before stays where a bundle fails.
    private int bundled(Path web, boolean development, boolean lenient) throws IOException, InterruptedException {
        int failed = 0;
        for (boolean server : List.of(true, false)) {
            String name = server ? "server" : "client";
            Path entry = FrontEnd.entry(web, name);
            // development mode and the tests write bundles of their own, which a build never packages
            Path bundles = project.webOutput(development);
            Path output = bundles.resolve(server ? FrontEnd.SERVER_BUNDLE : FrontEnd.BROWSER_BUNDLE);
            Path record = project.state().resolve(development ? "web-dev-outputs" : "web-outputs").resolve(name + ".txt");
            int status = 0;
            if (entry == null) {
                FrontEnd.replaceOutputs(bundles, output, null, record);
            } else {
                Path staged = Files.createTempDirectory(Files.createDirectories(project.state().resolve("web-staging")), name + "-");
                try {
                    status = execute(FrontEnd.bundle(project.esbuild(), entry, staged.resolve(output.getFileName()), server, development, false));
                    if (status == 0) {
                        FrontEnd.replaceOutputs(bundles, output, staged, record);
                    }
                } finally {
                    deleteRecursively(staged);
                }
            }
            if (status != 0 && !lenient) {
                return status;
            }
            failed = failed == 0 ? status : failed;
        }
        return failed;
    }

    // esbuild for each bundle of the front end, which writes it again when a file of it changes, until the command
    // ends, into the bundles of development mode, which a build never packages; and the compiler of the project, which checks the pages again as they change, where the front end has a
    // configuration of it: esbuild bundles a page whatever its types say
    private List<Process> watchFrontEnd() throws IOException {
        List<Process> bundlers = new ArrayList<>();
        Path web = project.web();
        if (web == null || !Files.isDirectory(web)) {
            return bundlers;
        }
        if (Files.isRegularFile(web.resolve(TSCONFIG))) {
            Process checker = process(FrontEnd.check(project.tsc(), web, true)).inheritIO().redirectInput(ProcessBuilder.Redirect.PIPE).start();
            checker.getOutputStream().close();
            Runtime.getRuntime().addShutdownHook(new Thread(checker::destroy, "micronaut-front-end-check"));
            bundlers.add(checker);
        }
        for (boolean server : List.of(true, false)) {
            Path entry = FrontEnd.entry(web, server ? "server" : "client");
            if (entry != null) {
                Path output = project.webOutput(true).resolve(server ? FrontEnd.SERVER_BUNDLE : FrontEnd.BROWSER_BUNDLE);
                Process bundler = process(FrontEnd.bundle(project.esbuild(), entry, output, server, true, true)).inheritIO().start();
                Runtime.getRuntime().addShutdownHook(new Thread(bundler::destroy, "micronaut-bundler"));
                bundlers.add(bundler);
            }
        }
        return bundlers;
    }

    private List<String> compilerOptions(boolean application, List<String> processorOptions) {
        List<String> arguments = new ArrayList<>(project.compilerOptions(application, processorOptions));
        if (options.inspect() != null) {
            arguments.addAll(List.of("--source-maps", "true"));
        }
        return arguments;
    }

    // What the JVM of the application is started with beside its class path: the options the project names, those
    // of MICRONAUT_JVM_OPTIONS, and where a debugger is asked for, the port its inspector listens on
    private List<String> applicationOptions() throws IOException {
        List<String> started = new ArrayList<>(project.typescript().jvmOptions());
        String named = System.getenv("MICRONAUT_JVM_OPTIONS");
        if (named != null && !named.isBlank()) {
            started.addAll(List.of(named.strip().split("\\s+")));
        }
        if (options.inspect() != null) {
            started.add("-Dmicronaut.typescript.inspect=" + options.inspect());
            if (options.inspectSuspend()) {
                started.add("-Dmicronaut.typescript.inspect-suspend=true");
            }
            Path launch = project.directory().resolve(".vscode").resolve("launch.json");
            if (!Files.exists(launch)) {
                write(launch, Packaging.launchConfiguration(options.inspect()));
                System.err.println(LOG_PREFIX + project.directory().relativize(launch) + " written: VS Code attaches with Run and Debug, Attach to Micronaut");
            }
        }
        return started;
    }

    // The inspector of GraalVM, where a debugger is asked for: what a class path lacks of it, in the version of the
    // GraalVM artifacts the class path has. It is resolved by itself, and is no part of what the project locks.
    private List<Path> inspector(List<Path> classpath) throws IOException {
        if (options.inspect() == null) {
            return List.of();
        }
        return graalTool(classpath, "inspect", INSPECTOR, "micronaut dev --inspect", "an inspector");
    }

    // A tool of GraalVM that an engine finds on the class path: what a class path lacks of it, in the version of the
    // GraalVM artifacts the class path has. It is resolved by itself, and is no part of what the project locks.
    private List<Path> graalTool(List<Path> classpath, String name, String module, String command, String described) throws IOException {
        String version = null;
        for (Path entry : classpath) {
            Path directory = entry.getParent();
            if (directory != null && directory.getParent() != null && directory.getParent().getFileName().toString().equals("polyglot")
                && entry.getFileName().toString().startsWith("polyglot-")) {
                version = directory.getFileName().toString();
            }
        }
        if (version == null) {
            throw new IllegalStateException("The application has no GraalVM on its class path that " + described + " could be added for");
        }
        List<Path> entries = resolvedBeside(name + "-" + version, name, module + ":" + version, command);
        Set<String> has = new LinkedHashSet<>();
        classpath.forEach(entry -> has.add(artifact(entry)));
        return entries.stream().filter(entry -> has.add(artifact(entry))).toList();
    }

    // What the command resolves beside the project: an artifact that is no dependency of the application and no
    // part of what the project locks. It is resolved with the repositories and the platform of the project, once,
    // and has a lock of its own among what the command keeps for the project.
    private List<Path> resolvedBeside(String name, String lockName, String coordinates, String command) throws IOException {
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
            entries = new ProjectDependencies(GuestLanguage.TYPESCRIPT).resolve(new ProjectDependencies.Request(model, project.directory(), localRepository(), options.offline(),
                List.of(InstallScope.RUNTIME), project.directory().relativize(lock).toString(), ProjectDependencies.Lock.RENEW, "Micronaut", command,
                command)).classpaths().getOrDefault(InstallScope.RUNTIME, List.of());
            write(resolved, String.join("\n", entries.stream().map(Path::toString).toList()) + "\n");
        }
        return entries;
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
        int status = compiledWithFrontEnd();
        if (status != 0) {
            return status;
        }
        List<Path> classpath = new ArrayList<>(applicationRoots("main", false));
        classpath.addAll(classpath(RUNTIME));
        classpath.addAll(inspector(classpath));
        List<String> command = java(classpath);
        command.addAll(applicationOptions());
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
        // the pages as they are now, before the application starts; what does not compile is said, and edited
        frontEnd(false, true, true);
        Path directory = project.state().resolve("dev");
        Configured configured = configured();
        Path manifest = manifest(directory, RUNTIME, configured).write("dev.properties", "Written by micronaut dev for the micronaut-dev runtime");
        List<Path> classpath = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("main"))) {
            classpath.add(project.npmModules("main"));
        }
        classpath.addAll(withBuildScope(classpath("development-runtime"), classpath(BUILD)));
        // the bundles are written again when a page changes, or the client it imports, which the launcher writes
        List<Process> bundlers = watchFrontEnd();
        try {
            // RESTART where the project file changed: whoever called resolves again and starts a new process
            return develop(directory, launcher(classpath, testResources(), manifest), null, configured);
        } finally {
            bundlers.forEach(Process::destroy);
        }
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
        status = frontEnd(false, true, false);
        if (status != 0) {
            return status;
        }
        // Of what was asked for, a file or a directory of the front end is a test of a page, which runs on Node.js,
        // and the rest is the application's. Without a selection both run. Once, the tests of the pages run first;
        // under --watch they run beside those of the application, and both until the command ends.
        List<String> selected = new ArrayList<>(options.selected());
        List<String> pages = pagesOf(selected);
        boolean pagesOnly = !pages.isEmpty() && selected.isEmpty();
        boolean pagesRun = options.selected().isEmpty() || !pages.isEmpty();
        PageTestRun pageRun = pagesRun ? pageTests(pages, options.watch(), pagesOnly) : PageTestRun.done(0);
        int pageTests = 0;
        BooleanStep startAgain = () -> pagesStartAgain(pageRun, project.web(), pages);
        if (pagesOnly && options.watch()) {
            return watchedPages(pageRun, startAgain);
        }
        if (pagesOnly || !options.watch() || pageRun.failedToStart()) {
            pageTests = pageRun.waitFor();
            if (pagesOnly || options.watch()) {
                return pageTests;
            }
        }
        try {
            return applicationTests(selected, needed, pageTests, pageRun, pagesRun ? startAgain : () -> false);
        } finally {
            pageRun.stop();
        }
    }

    // The tests of the application, in the launcher's test mode; the status of those of the pages where they failed
    // and these did not. Under --watch the tests of the pages run beside them, and where Vitest ends with a failure
    // of its own, as a configuration it cannot load, the launcher is ended and the command fails with it.
    private int applicationTests(List<String> selected, List<String> needed, int pageTests, PageTestRun pageRun, BooleanStep pagesStartAgain)
        throws IOException, InterruptedException {
        Path directory = project.state().resolve("test");
        Path reports = project.state().resolve("reports").resolve("tests");
        Configured configured = configured();
        Path manifest = testManifest(directory, reports, configured, selected);
        List<Path> classpath = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("test"))) {
            classpath.add(project.npmModules("test"));
        }
        classpath.addAll(withBuildScope(classpath("test"), classpath(BUILD)));
        if (options.coverage()) {
            classpath.addAll(graalTool(classpath, COVERAGE, COVERAGE_TOOL, "micronaut test --coverage", "the coverage tool"));
        }
        // What an editor follows the runs by, events.ndjson: written by the listener that Pyronaut's test mode
        // registers with the development runtime. A test file is a class to JUnit: the listener is told which file.
        Path sources = directory.resolve("test-sources.properties");
        writeTestSources(sources);
        List<String> properties = new ArrayList<>(List.of(
            "-Dpyronaut.dev.test.events=" + reports.resolve("events.ndjson"),
            "-Dpyronaut.dev.test.project-dir=" + project.directory(),
            "-Dpyronaut.dev.test.sources=" + sources));
        if (options.testName() != null) {
            // The tests of a file exist once the file runs, so a test is selected by its name by what runs the file:
            // a regular expression that is looked for in the names of its suites and its own, as vitest -t takes
            properties.add("-Dmicronaut.typescript.vitest.name=" + options.testName());
        }
        properties.addAll(testResources());
        Step watching = options.watch() ? whilePagesTested(pageRun, pagesStartAgain, testsWatcher(sources, needed)) : null;
        int ended = runTests(directory, classpath, properties, manifest, watching, configured);
        return withPageTests(ended, pageTests, pageRun);
    }

    /**
     * The status of the command once the tests of the application ended. Where they passed, the tests of the pages
     * decide: those that ran before them, or under --watch those that ran beside them, where Vitest failed since the
     * launcher was last waited for, as in the same poll the launcher ended in.
     *
     * @param ended     the status of the tests of the application
     * @param pageTests the status of the tests of the pages that ran before them
     * @param pageRun   the tests of the pages that run beside them
     * @return the status of the command
     */
    static int withPageTests(int ended, int pageTests, PageTestRun pageRun) {
        if (ended != 0) {
            return ended;
        }
        Integer pages = pagesFailed(pageRun);
        return pages != null ? pages : pageTests;
    }

    // The status the command ends with where the tests of the pages ended by themselves with a failure, which under
    // --watch they do only where Vitest fails; null while they run, or where they passed
    private static Integer pagesFailed(PageTestRun pageRun) {
        Integer pages = pageRun.endedByItself();
        if (pages == null || pages == 0) {
            return null;
        }
        System.err.println(LOG_PREFIX + "The tests of the pages ended with status " + pages + ": ending the tests");
        // a status of Vitest is none of those the launcher is started again for
        return pages == RESTART || pages == RELAUNCH ? 1 : pages;
    }

    // Takes the files and the directories of the front end out of what was asked for, and returns them
    private List<String> pagesOf(List<String> selected) {
        List<String> pages = new ArrayList<>();
        Path web = project.web();
        if (web != null) {
            Path normalizedWeb = web.toAbsolutePath().normalize();
            selected.removeIf(asked -> {
                Path path = project.directory().toAbsolutePath().normalize().resolve(asked).normalize();
                if (path.startsWith(normalizedWeb)) {
                    pages.add(path.toString());
                    return true;
                }
                return false;
            });
        }
        return pages;
    }

    // What the launcher is told of the tests. The application is compiled against what it runs with, as development
    // mode and a build compile it and into the output development mode has: a source of it that imports what only
    // the tests have does not compile here either. The tests are compiled against what they have beside.
    private Path testManifest(Path directory, Path reports, Configured configured, List<String> selected) throws IOException {
        DevLaunchManifest described = manifest(directory, RUNTIME, configured);
        described.testMode()
            .classpath("test.compile-classpath", "test-compile.argfile", withBuildScope(classpath("test"), classpath(BUILD)))
            // the options of the test sources are their own: the compiler and the npm packages are the application's
            .testSources("typescript", project.tests(), project.classes("dev-test"), described.argumentFile("test-options.argfile", compilerOptions(false, List.of())))
            .roots("test.resources.config", project.testResourceRoots())
            .set("test.compile.typescript.at-start", "true")
            .set("test.runner", "junit-platform")
            // under --watch an edit runs the tests whose sources reach what changed, and --all has it run every test
            .set("test.selection", options.watch() && !options.all() ? "affected" : "all")
            .set("test.reports", reports.toString())
            .set("test.html-report", project.state().resolve("reports").resolve("tests-html").toString())
            // the page of the results is served by a LiveReload server of the tests' own, so that development mode
            // keeps its port where both run
            .set("livereload.port", String.valueOf(TEST_LIVERELOAD_PORT));
        if (!options.watch()) {
            described.set("test.once", "true");
        }
        List<String> patterns = testPatterns(project, selected);
        if (!patterns.isEmpty()) {
            described.set("test.filter", described.argumentFile("test-filter.argfile", patterns));
        }
        return described.write("test.properties", "Written by micronaut test for the test mode of the micronaut-dev runtime");
    }

    // A test file that is added while the tests are watched is one the listener is told the source of as well, and a
    // test that imports an installed package no test imported before has its modules read: the launcher starts
    // again, as for a changed project file
    private Step testsWatcher(Path sources, List<String> needed) {
        Set<String> started = Set.copyOf(needed);
        // the first poll reads the imports again: a test edited while the modules were read is one it sees
        long[] seen = {Long.MIN_VALUE};
        return () -> {
            writeTestSources(sources);
            long state = sourcesState();
            if (state == seen[0]) {
                return null;
            }
            seen[0] = state;
            if (Set.copyOf(project.testPackages()).equals(started)) {
                return null;
            }
            System.err.println(LOG_PREFIX + "the tests import other npm packages: reading them and starting again");
            return RESTART;
        };
    }

    // What is watched beside the tests of the application: the tests of the pages, which watch until the command
    // ends, and whose end with a failure ends the run with their status. Where one is added that calls the
    // application, and the application was not started for them, or the first one, the tests start again with it.
    static Step whilePagesTested(PageTestRun pageRun, BooleanStep startAgain, Step tests) {
        return () -> {
            Integer pages = pagesFailed(pageRun);
            if (pages != null) {
                return pages;
            }
            if (startAgain.run()) {
                return startAgainForPages();
            }
            return tests.run();
        };
    }

    /**
     * Waits for the tests of the pages where they are watched and nothing runs beside them, and ends them.
     *
     * @param pageRun          the tests
     * @param startAgain       whether one was added that they are to start again for
     * @return their status, or RESTART where they are to start again with the application
     * @throws IOException          if the tests there are cannot be read
     * @throws InterruptedException if the thread is interrupted while it waits
     */
    static int watchedPages(PageTestRun pageRun, BooleanStep startAgain) throws IOException, InterruptedException {
        try {
            while (pageRun.runs()) {
                if (startAgain.run()) {
                    return startAgainForPages();
                }
                Thread.sleep(500);
            }
            return pageRun.waitFor();
        } finally {
            pageRun.stop();
        }
    }

    private static int startAgainForPages() {
        System.err.println(LOG_PREFIX + "A test of the pages was added: starting the tests again with it");
        return RESTART;
    }

    /**
     * @param pageRun the tests of the pages that run, or none where there were none
     * @param web     the directory of the front end, or null
     * @param files   the files and directories that were asked for, or none for every test
     * @return whether the tests of the pages are to start again: there is one now where none ran, or one that calls
     *     the application, which was not started for them
     * @throws IOException if the directory cannot be read
     */
    static boolean pagesStartAgain(PageTestRun pageRun, Path web, List<String> files) throws IOException {
        if (pageRun.hasApplication() || web == null || !Files.isDirectory(web)) {
            return false;
        }
        List<Path> tests = FrontEnd.tests(web);
        return pageRun.started() ? FrontEnd.needsApplication(web, tests, files) : !FrontEnd.selected(web, tests, files).isEmpty();
    }

    // Runs the launcher in its test mode, and with --coverage adds up what the tests ran once they ended
    private int runTests(Path directory, List<Path> classpath, List<String> properties, Path manifest, Step watching, Configured configured)
        throws IOException, InterruptedException {
        if (!options.coverage()) {
            return develop(directory, launcher(classpath, properties, manifest), watching, configured);
        }
        // each application of the run, one for each test file, writes the lines it ran into this directory: one of
        // this run's own, which another run of the tests at the same time neither removes nor adds to. It is made
        // last, so that whatever fails after it is within what removes it.
        Path counted = Files.createTempDirectory(Files.createDirectories(project.state().resolve(COVERAGE)), "run-");
        try {
            properties.add("-Dmicronaut.typescript.coverage=" + counted);
            int ended = develop(directory, launcher(classpath, properties, manifest), watching, configured);
            if (ended != RESTART && ended != RELAUNCH) {
                System.out.print(coverage(counted, project.sources(), project.directory()));
            }
            return ended;
        } finally {
            deleteRecursively(counted);
        }
    }

    // The tests of the pages of the front end, where it has any, on Node.js with the Vitest of the project: once, or
    // under --watch until the command ends. A selection that has none of them fails, as a test that was taken away
    // and is still asked for.
    private PageTestRun pageTests(List<String> files, boolean watch, boolean ownsInput) throws IOException, InterruptedException {
        Path web = project.web();
        if (web == null || !Files.isDirectory(web)) {
            return PageTestRun.done(0);
        }
        List<Path> selected = FrontEnd.selected(web, FrontEnd.tests(web), files);
        if (selected.isEmpty()) {
            if (files.isEmpty()) {
                return PageTestRun.done(0);
            }
            List<String> asked = files.stream().map(file -> relativeToProject(Path.of(file))).toList();
            System.err.println(LOG_PREFIX + "No test of the pages is among " + String.join(", ", asked));
            return PageTestRun.done(1);
        }
        long started = System.nanoTime();
        Process application = null;
        Map<String, String> environment = new LinkedHashMap<>();
        if (FrontEnd.needsApplication(web, selected, List.of())) {
            application = pageApplication(environment);
            if (application == null) {
                return PageTestRun.done(1);
            }
            timed("application for the tests of the pages", started);
        }
        try {
            List<String> command = FrontEnd.runTests(project.nodeModules(), web, options.testName(), files, watch);
            trace(command);
            ProcessBuilder tests = process(command).inheritIO();
            if (!ownsInput) {
                // the launcher reads what is typed: Vitest, beside it, is told of no terminal and has no shortcuts
                tests.redirectInput(ProcessBuilder.Redirect.PIPE);
            }
            tests.environment().putAll(environment);
            Process process;
            try {
                process = tests.start();
            } catch (IOException e) {
                throw new IllegalStateException("The tests of the pages run on Node.js, and `node` could not be started: " + e.getMessage(), e);
            }
            if (!ownsInput) {
                process.getOutputStream().close();
            }
            PageTestRun run = PageTestRun.running(process, application, () -> timed("tests of the pages", started));
            application = null;
            return run;
        } finally {
            if (application != null) {
                application.destroy();
                application.waitFor();
            }
        }
    }

    // A path that was asked for, as it is said: relative to the project where it is in it
    private String relativeToProject(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        Path directory = project.directory().toAbsolutePath().normalize();
        return (normalized.startsWith(directory) ? directory.relativize(normalized) : normalized).toString();
    }

    // The application as a test of a page calls it: compiled as a build compiles it, and started in its test
    // environment on a port it chooses, with its test resources; its URL, which it reports once it listens, is put
    // in the environment of the tests. What it logs is kept in a file, and shown where it does not start. Null where
    // it does not compile or does not start.
    private Process pageApplication(Map<String, String> environment) throws IOException, InterruptedException {
        int status = compile("main", project.sources(), classpath(RUNTIME), true);
        if (status == 0) {
            status = npmModules("main", project.npmDependencies(), project.npmDependencies());
        }
        if (status != 0) {
            return null;
        }
        // what the application runs with, and what its tests have beside: their resources, before those of the
        // application as for the tests that run in it, and the client of the test resources
        List<Path> classpath = new ArrayList<>(project.testResourceRoots());
        // with the bundles the tests wrote of the pages
        classpath.addAll(applicationRoots("main", true));
        classpath.addAll(classpath("test"));
        classpath.addAll(inspector(classpath));
        List<String> command = java(classpath);
        // what the application runs with elsewhere: the options the project names, MICRONAUT_JVM_OPTIONS and the
        // inspector that was asked for
        command.addAll(applicationOptions());
        command.addAll(testResources());
        command.add("-Dmicronaut.environments=test");
        Path launch = pageApplicationDirectory(project.state().resolve("test"));
        Path log = launch.resolve("application.log");
        Path address = launch.resolve("application.address");
        command.addAll(ApplicationStart.reportingAddress(address));
        command.add(Project.MAIN_CLASS);
        trace(command);
        ProcessBuilder builder = process(command).redirectErrorStream(true).redirectOutput(log.toFile());
        DotEnv.read(project.directory()).forEach(builder.environment()::putIfAbsent);
        System.err.println(LOG_PREFIX + "Starting the application for the tests of the pages, which logs to "
            + project.directory().relativize(log));
        Process application = builder.start();
        Runtime.getRuntime().addShutdownHook(new Thread(application::destroy, "micronaut-page-application"));
        ApplicationStart.Outcome started = ApplicationStart.await(application, address, log, Duration.ofSeconds(120));
        if (started.hasStarted()) {
            environment.put(FrontEnd.APPLICATION_URL, started.url());
            return application;
        }
        application.destroy();
        application.waitFor();
        System.err.println(LOG_PREFIX + "The application did not start for the tests of the pages: " + started.failure()
            + ". What it logged, in " + project.directory().relativize(log) + ", ends:");
        ApplicationStart.tail(log, 30).forEach(System.err::println);
        return null;
    }

    /**
     * A directory of this command's own for the address the application for the tests of the pages writes, and what
     * it logs, which another run of the tests at the same time neither reads nor writes. It stays after the command,
     * for what was logged, until a later run finds the command that made it ended.
     *
     * @param tests the directory of the state of the tests
     * @return the directory, made empty
     * @throws IOException if it cannot be made, or one of an ended command cannot be removed
     */
    static Path pageApplicationDirectory(Path tests) throws IOException {
        Files.createDirectories(tests);
        String prefix = "pages-application-";
        try (Stream<Path> found = Files.list(tests)) {
            for (Path other : found.filter(path -> path.getFileName().toString().startsWith(prefix)).toList()) {
                String pid = other.getFileName().toString().substring(prefix.length());
                boolean running = pid.chars().allMatch(Character::isDigit) && !pid.isEmpty()
                    && ProcessHandle.of(Long.parseLong(pid)).map(ProcessHandle::isAlive).orElse(false);
                if (!running) {
                    // another command that starts at the same time may remove it too
                    deleteRacing(other);
                }
            }
        }
        Path own = tests.resolve(prefix + ProcessHandle.current().pid());
        deleteRacing(own);
        return Files.createDirectories(own);
    }

    // Removes a directory that another command may be removing at the same time: what it removed first is gone
    // already, and is no failure
    private static void deleteRacing(Path directory) throws IOException {
        List<Path> files;
        try (Stream<Path> walked = Files.walk(directory)) {
            files = walked.sorted(Comparator.reverseOrder()).toList();
        } catch (NoSuchFileException _) {
            return;
        } catch (UncheckedIOException e) {
            if (e.getCause() instanceof NoSuchFileException) {
                // a directory below it was removed as it was walked: what is left is walked again
                deleteRacing(directory);
                return;
            }
            throw e.getCause();
        }
        for (Path file : files) {
            Files.deleteIfExists(file);
        }
    }

    /**
     * Adds up what the applications of a run wrote of the lines they ran, for the sources of the application: a
     * report in the format editors and services read, {@code coverage/lcov.info}, and a table for whoever ran the
     * tests.
     *
     * @param counted          the directory the applications wrote what they ran into
     * @param sources          the directory of the sources of the application
     * @param projectDirectory the directory of the project
     * @return what is said to whoever ran the tests
     * @throws IOException if a report cannot be read or written
     */
    static String coverage(Path counted, Path sources, Path projectDirectory) throws IOException {
        Path normalizedSources = sources.toAbsolutePath().normalize();
        Path normalizedProject = projectDirectory.toAbsolutePath().normalize();
        Coverage coverage = Coverage.read(counted).of(normalizedSources, normalizedProject);
        Path report = projectDirectory.resolve(COVERAGE).resolve("lcov.info");
        if (coverage.isEmpty()) {
            // the report of an earlier run is not this run's
            Files.deleteIfExists(report);
            return LOG_PREFIX + "No line of a source of the application was run by a test: no coverage is written" + System.lineSeparator();
        }
        String lcov = coverage.lcov();
        write(report, lcov);
        List<String> unloaded = new ArrayList<>();
        try (Stream<Path> files = Files.walk(normalizedSources)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String path = normalizedProject.relativize(file).toString().replace(File.separatorChar, '/');
                if (path.endsWith(".ts") && !path.endsWith(".d.ts") && !isTestFile(path) && !coverage.loaded(path)) {
                    unloaded.add(path);
                }
            }
        }
        return System.lineSeparator() + "Lines of the TypeScript sources that the tests ran" + System.lineSeparator()
            + coverage.table(unloaded) + "Written to " + projectDirectory.relativize(report) + System.lineSeparator();
    }

    // Whether a file is one of the tests by its name
    private static boolean isTestFile(String name) {
        return name.endsWith(TEST_SUFFIX) || name.endsWith(SPEC_SUFFIX);
    }

    // What the launcher is told of the project in either mode, with the options of the processors as they were read
    // once: those the output is kept for and the compiler is told of are the ones the launcher is watched against
    private DevLaunchManifest manifest(Path directory, String scope, Configured configured) throws IOException {
        DevLaunchManifest manifest = DevLaunchManifest.in(directory, project.directory()).set("main-class", Project.MAIN_CLASS);
        // the compiler of the launcher keeps its state beside the output, and tells by it what changed of the sources
        Path classes = project.classes("dev");
        forgetOutputOfOtherOptions(project, "dev", List.of(classes, classes.resolveSibling("dev-typescript"), classes.resolveSibling("dev-typescript-work")),
            configured.processorOptions());
        List<Path> reloadable = new ArrayList<>();
        reloadable.add(project.classes("dev"));
        List<Path> resources = new ArrayList<>();
        if (project.web() != null) {
            // the bundles of the front end in development mode, which the command wrote and writes again as the pages
            // change: made where the first bundle failed, so that the application has the bundle once the page is
            // fixed. Before the project's own resources, as at run time: the first resource of a name is the one loaded
            resources.add(Files.createDirectories(project.webOutput(true)));
        }
        resources.addAll(project.resourceRoots());
        reloadable.addAll(resources);
        return manifest.reloadable(reloadable)
            .classpath("compile-classpath", "compile.argfile", withBuildScope(classpath(scope), classpath(BUILD)))
            .sources("typescript", project.sources(), project.classes("dev"), manifest.argumentFile("options.argfile", compilerOptions(true, configured.processorOptions())))
            // nothing compiled before the launcher starts: it brings what the last session left up to date itself
            .set("compile.typescript.at-start", "true")
            .roots("resources.config", List.of(project.resources()))
            // the directories the project adds to its resources hold no configuration
            .roots("resources.other", resources.stream().filter(root -> !root.equals(project.resources().normalize())).toList());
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
        for (Path file : SourceFiles.list(project.tests())) {
            String name = file.getFileName().toString();
            if (isTestFile(name)) {
                lines.add(property(testClass(project.tests(), file), true) + "=" + property(project.directory().relativize(file).toString().replace(File.separatorChar, '/'), false));
            }
        }
        return lines;
    }

    /**
     * @param tests the directory of the tests
     * @param file  a test file in it
     * @return the name of the class the build writes for the file: that of the file, in the package its directory is
     */
    static String testClass(Path tests, Path file) {
        Path directory = tests.relativize(file).getParent();
        StringBuilder type = new StringBuilder(directory == null ? "" : directory.toString().replace(File.separatorChar, '.') + ".");
        String name = file.getFileName().toString();
        String base = name.substring(0, name.length() - ".ts".length());
        for (int i = 0; i < base.length(); i++) {
            type.append(identifierPart(base.charAt(i), i == 0));
        }
        return type.toString();
    }

    /**
     * What selects the tests that were asked for, as the launcher matches a test: by its class, or by its class and
     * its name with a dot between them, with {@code *} for any text.
     *
     * @param project  the project
     * @param selected what was named after the test command: a test file, a directory of the tests, or a pattern
     * @return a pattern for each: the class of a file, every class of a directory, and a pattern as it is, or with
     *     any text around it where it has neither a dot nor a star
     */
    static List<String> testPatterns(Project project, List<String> selected) {
        List<String> patterns = new ArrayList<>();
        for (String named : selected) {
            patterns.add(testPattern(project, named));
        }
        return patterns;
    }

    private static String testPattern(Project project, String named) {
        // a pattern is no file: on Windows, a name with a star or a question mark is no path at all
        if (named.contains("*") || named.contains("?")) {
            return named;
        }
        Path found = testFile(project, named);
        if (found != null && Files.isDirectory(found)) {
            String directory = project.tests().relativize(found).toString().replace(File.separatorChar, '.');
            return directory.isEmpty() ? "*" : directory + ".*";
        }
        if (found != null && isTestFile(named)) {
            return testClass(project.tests(), found);
        }
        return named.contains(".") ? named : "*" + named + "*";
    }

    // The file or the directory among the tests a name names, from the working directory, the project or the tests
    private static Path testFile(Project project, String named) {
        Path given;
        try {
            given = Path.of(named);
        } catch (InvalidPathException _) {
            // what names no path of this system is a pattern
            return null;
        }
        for (Path base : List.of(Path.of("").toAbsolutePath(), project.directory(), project.tests())) {
            Path candidate = base.resolve(given).normalize();
            if (candidate.startsWith(project.tests()) && Files.exists(candidate)) {
                return candidate;
            }
        }
        return null;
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
        launched.addAll(inspector(classpath));
        List<String> command = java(launched);
        command.addAll(applicationOptions());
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

    // Runs the compile tool on a source directory, in a JVM that has the build scope as its class path: on the
    // sources of the application, or on those of its tests
    private int compile(String kind, Path sources, List<Path> against, boolean application) throws IOException, InterruptedException {
        long started = System.nanoTime();
        if (!Files.isDirectory(sources)) {
            throw new IllegalStateException("The project has no sources: " + sources + " is no directory");
        }
        // read once: the output is kept for the options the compiler is told of
        List<String> processorOptions = application ? ProcessorOptions.of(project.resourceRoots()) : List.of();
        if (application) {
            forgetOutputOfOtherOptions(project, kind, List.of(project.classes(kind), project.work(kind)), processorOptions);
        }
        List<String> command = java(classpath(BUILD));
        // a tool of the build has no logger either, and SLF4J is not to say so on every run
        command.add("-Dslf4j.internal.verbosity=ERROR");
        command.add(COMPILE_TOOL);
        command.addAll(List.of("--incremental", "true", "--sources", sources.toString(),
            // What the project names for its build is compiled against as well. An annotation that the build alone
            // reads, as those of OpenAPI, is imported by the sources and is in no jar the application runs with: it
            // needs its declarations, and the Java types of the classes that carry it need its class.
            "--classpath", String.join(File.pathSeparator, withBuildScope(against, classpath(BUILD)).stream().map(Path::toString).toList()),
            "--output", project.classes(kind).toString(), "--work", project.work(kind).toString()));
        // of the sources of the application, a test file among them is none of it
        command.addAll(compilerOptions(application, processorOptions));
        // the declarations of the Java API have the documentation of the sources that were resolved with it
        Path documentation = project.sourcesFile(application ? RUNTIME : "test");
        List<String> documented = Files.isRegularFile(documentation) ? Files.readAllLines(documentation).stream().filter(line -> !line.isBlank()).toList() : List.of();
        if (!documented.isEmpty()) {
            command.add("--documentation");
            command.add(String.join(File.pathSeparator, documented));
        }
        List<String> said = new ArrayList<>();
        int status = executeHearing(command, said);
        compiledWithSourceErrors = status != 0 && sourceErrorsOnly(said);
        if (status == 0 && application && "main".equals(kind) && project.web() != null && writesClient()) {
            FrontEnd.recordClientInputs(project, libraries());
        }
        timed("sources compiled", started);
        return status;
    }

    // Output that was compiled with other options of the processors than the configuration gives now is compiled
    // anew: an incremental compile keeps what Micronaut OpenAPI wrote of the security of an operation unchanged
    // where the source of the operation is
    static void forgetOutputOfOtherOptions(Project project, String kind, List<Path> outputs) throws IOException {
        forgetOutputOfOtherOptions(project, kind, outputs, ProcessorOptions.of(project.resourceRoots()));
    }

    static void forgetOutputOfOtherOptions(Project project, String kind, List<Path> outputs, List<String> processorOptions) throws IOException {
        String options = String.join("\n", processorOptions) + "\n";
        Path stamp = project.state().resolve("classes").resolve(kind + ".processor-options");
        if (Files.isRegularFile(stamp) && Files.readString(stamp, StandardCharsets.UTF_8).equals(options)) {
            return;
        }
        for (Path output : outputs) {
            deleteRecursively(output);
        }
        write(stamp, options);
    }

    private Configured configured() throws IOException {
        String written = configurationWritten();
        return new Configured(written, ProcessorOptions.of(project.resourceRoots()));
    }

    // When the configuration files of the project were last written, to tell when to read them again
    private String configurationWritten() throws IOException {
        StringBuilder written = new StringBuilder();
        for (Path root : project.resourceRoots()) {
            Path file = root.resolve("application.json");
            written.append(Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : -1).append(' ');
        }
        return written.toString();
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
    private int npmModules(String kind, List<String> named, List<String> told) throws IOException, InterruptedException {
        long started = System.nanoTime();
        Path output = project.npmModules(kind);
        Path stamp = project.state().resolve("npm").resolve(kind + ".sha256");
        // Another command of the project, development mode beside a build, writes the same modules: one at a time,
        // and what one removes as well
        Files.createDirectories(stamp.getParent());
        try (FileChannel channel = FileChannel.open(stamp.resolveSibling(kind + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var _ = channel.lock()) {
            recoverInterruptedSwap(output);
            // a library of Micronaut is no package whose JavaScript is read here: its modules are among its classes
            Libraries libraries = libraries();
            Set<String> libraryNames = libraries.names();
            Set<String> wanted = new LinkedHashSet<>(named.stream().filter(name -> !libraryNames.contains(name)).toList());
            // and what the libraries depend on, which the application runs with as it runs with them, wherever npm
            // installed it: beside the application's packages, or in a library's own node_modules
            NpmRoots found = npmRoots(project.nodeModules(), declaredNpmDependencies(libraries));
            List<Path> roots = found.roots();
            Path root = npmRoot(kind, found);
            libraries.npmDependencies().stream()
                .filter(name -> NodeModules.isPackageName(name) && Files.isDirectory(root.resolve(name)))
                .forEach(wanted::add);
            List<String> packages = List.copyOf(wanted);
            if (packages.isEmpty() || !Files.isDirectory(root)) {
                deleteRecursively(output);
                return 0;
            }
            // what npm wrote where it installed: a joined node_modules has links to packages and none of that
            List<Path> installations = new ArrayList<>(NodeModules.installations(project.directory()));
            roots.stream().skip(1).filter(installation -> !installations.contains(installation)).forEach(installations::add);
            return npmModules(root, installations, packages, told, output, stamp, started);
        }
    }

    // The directory of each library, with the npm packages it depends on and the range of versions it names for each
    private static Map<Path, Map<String, String>> declaredNpmDependencies(Libraries libraries) {
        Map<Path, Map<String, String>> declared = new LinkedHashMap<>();
        for (Libraries.Library library : libraries.all()) {
            Path directory = library.project().directory();
            declared.put(directory, npmRanges(directory.resolve(Project.FILE_NAME), library.project().npmDependencies()));
        }
        return declared;
    }

    /**
     * @param file     the package.json of a project
     * @param packages the npm packages the project depends on
     * @return the range of versions the file names for each package, null for one it names none for
     */
    static Map<String, String> npmRanges(Path file, List<String> packages) {
        Map<?, ?> dependencies = Map.of();
        try {
            if (Json.parse(Files.readString(file)) instanceof Map<?, ?> described && described.get("dependencies") instanceof Map<?, ?> named) {
                dependencies = named;
            }
        } catch (IOException | IllegalArgumentException _) {
            // no range is known: each package is then to be the version npm installed for the project
        }
        Map<String, String> ranges = new LinkedHashMap<>();
        for (String name : packages) {
            ranges.put(name, dependencies.get(name) instanceof String range ? range : null);
        }
        return ranges;
    }

    /**
     * @param kind  what the modules are for
     * @param found the node_modules to read packages from, the project's first, and the copies of the packages of
     *              libraries chosen among them
     * @return the node_modules the modules are read from: the project's, joined, where a library has a package that
     *     npm installed for it alone and not beside the project's, with the library's own, as Node.js would find
     *     the package from the library
     */
    private Path npmRoot(String kind, NpmRoots found) throws IOException {
        if (found.roots().size() == 1) {
            return found.roots().get(0);
        }
        Path joined = project.state().resolve("npm").resolve(kind + "-node_modules");
        NodeModules.join(joined, found.roots(), found.selected());
        return joined;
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

    private int npmModules(Path root, List<Path> installations, List<String> packages, List<String> told, Path output, Path stamp, long started)
        throws IOException, InterruptedException {
        String inputs = digest(installedPackages(root, packages, installations) + jarsState(project.classpathFile(BUILD)));
        // a package that is a link is one that is worked on beside the project: nothing here tells what changed in it
        boolean linked = packages.stream().anyMatch(name -> worked(root.resolve(name)));
        if (!linked && Files.isDirectory(output) && Files.isRegularFile(stamp) && Files.readString(stamp).equals(inputs)) {
            return 0;
        }
        // Written beside what is there, and put in its place when it is whole. A run that fails leaves what was
        // there, and development mode that runs meanwhile has the directory on its class path for all but the
        // time of two renames.
        Path staged = output.resolveSibling(output.getFileName() + ".new-" + ProcessHandle.current().pid());
        Path replaced = output.resolveSibling(output.getFileName() + ".old-" + ProcessHandle.current().pid());
        List<String> command = java(classpath(BUILD));
        // a tool of the build has no logger either, and SLF4J is not to say so on every run
        command.add("-Dslf4j.internal.verbosity=ERROR");
        command.add(NPM_TOOL);
        command.add(root.toString());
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
    /**
     * @param own       the node_modules of the project
     * @param libraries the directory of each library, with the npm packages it depends on and the range of versions
     *                  it names for each, null where it names none
     * @return the node_modules to read packages from: the project's, and, for a package of a library which none before
     *     it has, the node_modules Node.js finds it in from the library: its own, or that of a directory above it
     * @throws IllegalStateException where the copy of a package a library is given is not one it accepts: the
     *     application runs with one copy of each package, that of the first of the node_modules that has it
     */
    static NpmRoots npmRoots(Path own, Map<Path, Map<String, String>> libraries) {
        List<Path> roots = new ArrayList<>(List.of(own));
        Map<String, Path> selected = new LinkedHashMap<>();
        libraries.forEach((directory, packages) -> packages.forEach((name, range) ->
            selectPackage(own, directory, name, range, roots, selected)));
        return new NpmRoots(List.copyOf(roots), java.util.Collections.unmodifiableMap(selected));
    }

    // One package a library depends on: the copy the application runs with is its own, or the one a library before
    // this one that depends on the package was given. What else a node_modules a library's package was found in
    // holds is none: it is not what Node.js finds from this library.
    private static void selectPackage(Path own, Path library, String name, String range, List<Path> roots,
                                      Map<String, Path> selected) {
        if (!NodeModules.isPackageName(name)) {
            // npm installs no package under it, and the name is not to lead out of a node_modules
            return;
        }
        Path given = Files.isDirectory(own.resolve(name)) ? own.resolve(name) : selected.get(name);
        Installed installed = installedFor(library, name);
        if (given != null) {
            checkCompatible(name, range, library, given, installed == null ? null : installed.copy());
        } else if (installed != null) {
            selected.put(name, installed.copy());
            if (!roots.contains(installed.nodeModules())) {
                roots.add(installed.nodeModules());
            }
        }
    }

    // The copy of a package that Node.js finds from a library: in the node_modules of its directory or of the
    // nearest directory above it that has one, as where a workspace the library is in has npm put it at its root
    private static Installed installedFor(Path library, String name) {
        for (Path directory = library.toAbsolutePath(); directory != null; directory = directory.getParent()) {
            if (directory.getFileName() != null && directory.getFileName().toString().equals(NODE_MODULES)) {
                continue;
            }
            Path nodeModules = directory.resolve(NODE_MODULES);
            Path installed = nodeModules.resolve(name);
            if (Files.isDirectory(installed)) {
                return new Installed(nodeModules, installed);
            }
        }
        return null;
    }

    // A package a library depends on of which an earlier node_modules has a copy, the application's or that of a
    // library before it: the copy is the one the library gets at run time, and it is given it only where the copy
    // is in the range the library names, or, where that cannot be told, is the version npm installed for the library
    private static void checkCompatible(String name, String range, Path library, Path selected, Path own) {
        if (sameCopy(selected, own)) {
            return;
        }
        checkSamePackage(name, range, library, selected, own);
        String version = packageVersion(selected);
        Optional<Boolean> accepted = NpmRange.parse(range).flatMap(parsed -> parsed.includes(version));
        if (accepted.isPresent()) {
            if (Boolean.FALSE.equals(accepted.get())) {
                throw new IllegalStateException("The npm package " + name + " is " + version + " in " + selected + ", and the library in " + library
                    + " depends on it in " + range + (own != null ? ", for which npm installed " + packageVersion(own) + " in " + own : "")
                    + ". The application runs with one copy of each package, and that one is not in the range of the library: install a version"
                    + " of " + name + " that the application and its libraries all accept");
            }
        } else {
            String theirs = own != null ? packageVersion(own) : null;
            if (own != null && (version == null || !version.equals(theirs))) {
                throw new IllegalStateException("The npm package " + name + " is installed twice: " + version + " in " + selected + ", and " + theirs
                    + " in " + own + " for the library in " + library + ", which depends on it as " + described(range)
                    + ". The application runs with one copy of each package, and where the range of the library does not tell whether it accepts"
                    + " the version it is given, that is the version npm installed for it: install the same version of " + name + " for both");
            }
        }
        checkSameContents(name, range, library, selected, own);
    }

    // A package installed from a file, a link, a repository or an address: two archives, or two of any source, can
    // give the same name and version and hold other code, so the copy a library is given is to hold the files of the
    // one npm installed for it
    private static void checkSameContents(String name, String range, Path library, Path selected, Path own) {
        if (fromSource(range) && own != null && !sameContents(selected, own)) {
            throw new IllegalStateException("The npm package " + name + " is installed twice: from " + selected + ", and from " + own
                + " for the library in " + library + ", which depends on it as " + range + ". The two copies hold other files, or find other code for"
                + " what they depend on, though they may give the same name and version. The application runs with one copy of each package: install " + name
                + " from the same source for the application and its libraries");
        }
    }

    // Whether the copy a library is given is the one npm installed for it
    private static boolean sameCopy(Path selected, Path own) {
        try {
            return own != null && Files.isSameFile(selected, own);
        } catch (IOException _) {
            // read as two copies
            return false;
        }
    }

    // A package named for another, as npm:other@1.0.0 installs other under the name, is that other package: the copy
    // a library is given is to be the package it names, and the one npm installed for it
    private static void checkSamePackage(String name, String range, Path library, Path selected, Path own) {
        String given = packageName(selected);
        String theirName = own != null ? packageName(own) : null;
        // a package installed from a file, a link, a repository or an address has the name its own description gives
        // it, not the one it is installed under: it is held to the copy npm installed for the library alone
        String expected = fromSource(range) ? theirName : aliased(range).orElse(name);
        if (given != null && expected != null && (!given.equals(expected) || theirName != null && !given.equals(theirName))) {
            throw new IllegalStateException("The npm package " + name + " is " + given + " in " + selected + ", and the library in " + library
                + " depends on it as " + described(range) + (theirName != null ? ", for which npm installed " + theirName + " in " + own : "")
                + ". The application runs with one copy of each package, and that one is another package than the library's: install " + name
                + " as the same package for the application and its libraries");
        }
    }

    // Whether a dependency is installed from a file, a link, a repository or an address rather than from the registry:
    // npm reads a name of an archive alone, as codec-core-1.0.0.tgz, as a file too
    private static boolean fromSource(String range) {
        if (range == null || range.startsWith("npm:")) {
            return false;
        }
        String lower = range.strip().toLowerCase(Locale.ROOT);
        return range.contains(":") || range.contains("/") || lower.endsWith(".tgz") || lower.endsWith(".tar.gz") || lower.endsWith(".tar");
    }

    // Whether two copies of a package hold the same files, byte for byte, all that is in a node_modules of theirs
    // among them: two archives can give the same name and version and hold other code, anywhere in them. A link in a
    // copy, such as the one npm makes for a linked dependency, is held to what it leads to: two links that lead to
    // other code are other copies, though all the files of the copies themselves are the same. So are two copies
    // whose dependencies Node finds in other places that hold other code: a copy requires what it depends on from the
    // node_modules above where it is, where npm hoists it, and a linked one from those above where it leads, such as
    // its own workspace's, not from where it is linked
    private static boolean sameContents(Path selected, Path own) {
        try {
            Path realSelected = selected.toRealPath();
            Path realOwn = own.toRealPath();
            Set<List<Path>> compared = new HashSet<>();
            return sameTree(realSelected, realOwn, compared) && sameDependencies(realSelected, realOwn, compared, new HashSet<>());
        } catch (IOException _) {
            // read as copies that differ, a link that leads nowhere among them
            return false;
        }
    }

    private static boolean sameTree(Path selectedRoot, Path ownRoot, Set<List<Path>> compared) throws IOException {
        if (selectedRoot.equals(ownRoot) || !compared.add(List.of(selectedRoot, ownRoot))) {
            // one directory, or two that a link led back to, which the comparison under way holds to already
            return true;
        }
        List<Path> entries = packageEntries(selectedRoot);
        if (!entries.equals(packageEntries(ownRoot))) {
            return false;
        }
        for (Path entry : entries) {
            Path selected = selectedRoot.resolve(entry);
            Path own = ownRoot.resolve(entry);
            boolean link = Files.isSymbolicLink(selected);
            if (link != Files.isSymbolicLink(own)) {
                return false;
            }
            if (link ? !sameLinked(selected.toRealPath(), own.toRealPath(), compared) : Files.mismatch(selected, own) != -1) {
                return false;
            }
        }
        return true;
    }

    // Whether two links lead to the same code: to one file or directory, or to two that hold the same and find the
    // same code for what they depend on
    private static boolean sameLinked(Path selected, Path own, Set<List<Path>> compared) throws IOException {
        if (Files.isDirectory(selected) && Files.isDirectory(own)) {
            return sameTree(selected, own, compared) && sameDependencies(selected, own, compared, new HashSet<>());
        }
        return Files.isRegularFile(selected) && Files.isRegularFile(own) && (selected.equals(own) || Files.mismatch(selected, own) == -1);
    }

    // Whether two directories that hold the same files find the same code for each package their description depends
    // on, where Node looks for it: in the node_modules of the directory and of each directory above it. One that only
    // one of them finds, or two that hold other code or depend on other code in turn, make them other copies
    private static boolean sameDependencies(Path selected, Path own, Set<List<Path>> compared,
                                            Set<List<Path>> resolved) throws IOException {
        if (selected.equals(own) || !resolved.add(List.of(selected, own))) {
            return true;
        }
        for (String dependency : declaredDependencies(selected)) {
            Path selectedDependency = requiredFrom(selected, dependency);
            Path ownDependency = requiredFrom(own, dependency);
            if (selectedDependency == null || ownDependency == null) {
                if (selectedDependency != ownDependency) {
                    return false;
                }
                continue;
            }
            if (!sameTree(selectedDependency, ownDependency, compared)
                || !sameDependencies(selectedDependency, ownDependency, compared, resolved)) {
                return false;
            }
        }
        return true;
    }

    // The packages a directory's description depends on, peers and optional ones among them
    private static Set<String> declaredDependencies(Path directory) {
        Set<String> names = new TreeSet<>();
        try {
            if (Json.parse(Files.readString(directory.resolve(Project.FILE_NAME))) instanceof Map<?, ?> described) {
                for (String field : List.of("dependencies", "optionalDependencies", "peerDependencies")) {
                    if (described.get(field) instanceof Map<?, ?> declared) {
                        declared.keySet().forEach(name -> names.add(String.valueOf(name)));
                    }
                }
            }
        } catch (IOException | IllegalArgumentException _) {
            // a directory with no description, or one that is no JSON, depends on nothing it names
        }
        return names;
    }

    // The real directory of the package Node finds for a bare require of a name from a directory, or null
    private static Path requiredFrom(Path directory, String name) throws IOException {
        Path relative = Path.of(name).normalize();
        if (relative.isAbsolute() || relative.startsWith("..")) {
            return null;
        }
        for (Path above = directory; above != null; above = above.getParent()) {
            if (above.getFileName() != null && above.getFileName().toString().equals(NODE_MODULES)) {
                continue;
            }
            Path candidate = above.resolve(NODE_MODULES).resolve(relative);
            if (Files.isDirectory(candidate)) {
                return candidate.toRealPath();
            }
        }
        return null;
    }

    // The files and links of a copy of a package, by their path in it, those of the packages in a node_modules of its
    // own among them: what npm put there from the archive cannot be told from what it installed beside it. A link is
    // not followed here: sameTree holds it to what it leads to
    private static List<Path> packageEntries(Path root) throws IOException {
        try (Stream<Path> walked = Files.walk(root)) {
            return walked.filter(path -> Files.isSymbolicLink(path) || Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                .map(root::relativize).sorted().toList();
        }
    }

    private static String described(String range) {
        return range == null ? "nothing npm reads as a range" : range;
    }

    private static String packageVersion(Path directory) {
        return manifestValue(directory, "version");
    }

    private static String packageName(Path directory) {
        return manifestValue(directory, "name");
    }

    private static String manifestValue(Path directory, String key) {
        try {
            return Json.parse(Files.readString(directory.resolve(Project.FILE_NAME))) instanceof Map<?, ?> described
                && described.get(key) instanceof String value ? value : null;
        } catch (IOException | IllegalArgumentException _) {
            return null;
        }
    }

    // The package an alias of npm installs, as npm:codec@1.0.0 and npm:@scope/codec@^1 do
    private static Optional<String> aliased(String range) {
        if (range == null || !range.startsWith("npm:")) {
            return Optional.empty();
        }
        String target = range.substring("npm:".length()).trim();
        int version = target.indexOf('@', 1);
        return Optional.of(version < 0 ? target : target.substring(0, version)).filter(found -> !found.isEmpty());
    }

    // A package that is a link to a directory in no node_modules: one that npm linked, as it is worked on
    private static boolean worked(Path installed) {
        if (!Files.isSymbolicLink(installed)) {
            return false;
        }
        try {
            return Stream.iterate(installed.toRealPath(), path -> path != null, Path::getParent)
                .noneMatch(path -> path.getFileName() != null && path.getFileName().toString().equals(NODE_MODULES));
        } catch (IOException _) {
            return true;
        }
    }

    /**
     * @param root          the node_modules the packages are read from, which may be one the command joined
     * @param packages      the packages named
     * @param installations the node_modules npm installed in, which root is or links to
     * @return what tells one installation of the packages from another
     * @throws IOException if a file cannot be read
     */
    static String installedPackages(Path root, List<String> packages, List<Path> installations) throws IOException {
        StringBuilder installed = new StringBuilder(String.join(",", packages)).append('\n');
        List<Path> files = new ArrayList<>();
        for (String name : packages) {
            files.add(root.resolve(name).resolve("package.json"));
        }
        // what npm, Yarn and pnpm write each time they install, a package the named ones depend on included
        for (Path installation : installations) {
            for (String written : List.of(".package-lock.json", ".yarn-integrity", ".modules.yaml")) {
                files.add(installation.resolve(written));
            }
        }
        for (Path file : files) {
            if (Files.isRegularFile(file)) {
                installed.append(file).append(' ').append(Files.size(file)).append(' ').append(Files.getLastModifiedTime(file).toMillis()).append('\n');
            }
        }
        return installed.toString();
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

    // The directories of the application on its class path: its classes, its npm packages, its resources, with the
    // bundles of the front end of a build, or of development mode and the tests
    private List<Path> applicationRoots(String kind, boolean development) throws IOException {
        List<Path> roots = new ArrayList<>();
        roots.add(project.classes(kind));
        if (Files.isDirectory(project.npmModules(kind))) {
            roots.add(project.npmModules(kind));
        }
        roots.addAll(resourceRoots(development));
        return roots;
    }

    // What the launcher is told of the server of test resources, where the project has them. The server is started
    // before the application, once for the command: development mode that starts again for a project file that
    // changed keeps it, unless what the server runs with changed too. It is stopped as the command ends.
    private List<String> testResources() throws IOException {
        // PYRONAUT_TEST_RESOURCES_DISABLED turns them off for a run, as it does for Pyronaut, whose resolver then
        // resolves no server
        if (!project.testResources() || testResourcesDisabled(System::getenv)) {
            stopTestResources();
            return List.of();
        }
        List<Path> classpath = classpath(InstallScope.TEST_RESOURCES_SERVER.cliValue());
        ProjectModel.TestResources configured = project.model().settings().testResources();
        synchronized (MicronautMain.class) {
            // a server of other settings, as another port or other properties, is started anew for a project file
            // that was edited
            if (testResources != null && (!classpath.equals(testResourcesClasspath) || !configured.equals(testResourcesConfigured))) {
                stopTestResources();
            }
            if (testResources == null) {
                long started = System.nanoTime();
                if (!testResourcesHook) {
                    testResourcesHook = true;
                    Runtime.getRuntime().addShutdownHook(new Thread(MicronautMain::stopTestResources, "micronaut-test-resources"));
                }
                testResources = TestResourcesSession.start(project.state().resolve("test-resources"), configured, classpath, jdk().java());
                testResourcesClasspath = classpath;
                testResourcesConfigured = configured;
                System.err.printf(Locale.ROOT, "[micronaut] test resources at %s%s, in %.2f s%n", testResources.uri(),
                    testResources.started() ? "" : " of a session that runs already", (System.nanoTime() - started) / 1e9);
            }
            return testResources.properties();
        }
    }

    /**
     * @param environment the environment of the command
     * @return whether PYRONAUT_TEST_RESOURCES_DISABLED turns test resources off, as Pyronaut reads it
     */
    static boolean testResourcesDisabled(Function<String, String> environment) {
        String value = environment.apply("PYRONAUT_TEST_RESOURCES_DISABLED");
        return value != null && List.of("1", "true", "yes", "on").contains(value.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Stops the server of test resources this command started, as the command ends.
     */
    static synchronized void stopTestResources() {
        if (testResources != null) {
            testResources.stop();
            testResources = null;
        }
    }

    // The class path of the launcher of development mode, which compiles there: the visitors and the annotation
    // processors of a compilation are those of the class path the compile tool runs with, so what the project names
    // for its build is on it too, as it is where a build runs the tool. What the application runs with comes first,
    // and an artifact of the build scope that is there in another version is left out: one with a classifier of its
    // own, such as example-1.0-processor.jar beside example-1.0.jar, is another artifact.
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
            java.util.regex.Matcher stamped = java.util.regex.Pattern.compile(
                java.util.regex.Pattern.quote(versionName.substring(0, versionName.length() - SNAPSHOT_SUFFIX.length()))
                    + "-\\d{8}\\.\\d{6}-\\d+").matcher(rest);
            if (stamped.lookingAt()) {
                rest = rest.substring(stamped.end());
            }
        }
        return artifact + File.pathSeparator + rest;
    }

    // The class path of a scope: what was resolved for it, and before that, where the application or its tests
    // run with the scope, the libraries of the project
    private List<Path> classpath(String scope) throws IOException {
        Path file = project.classpathFile(scope);
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("The dependencies of the project are not resolved: run `micronaut sync`");
        }
        List<Path> resolved = Files.readAllLines(file).stream().filter(line -> !line.isBlank()).map(Path::of).toList();
        if (libraries().isEmpty() || !Set.of(RUNTIME, "development-runtime", "test").contains(scope)) {
            return resolved;
        }
        List<Path> entries = new ArrayList<>(libraries().classpath());
        entries.addAll(resolved);
        return entries;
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
    int develop(Path directory, List<String> command, Step whileRunning, Configured snapshot) throws IOException, InterruptedException {
        Path projectFile = project.directory().resolve(Project.FILE_NAME);
        // what the sources are compiled with of the configuration, options of the processors in no reload: those the
        // manifest was written with, for every start of the launcher, which compiles with them
        Watched watched = new Watched(snapshot.written(), snapshot.processorOptions());
        // the file as it was read: one written since, while the dependencies were resolved, is no file the
        // process starts with; the watch of the launcher moves it on for what it saw
        watched.projectWritten = projectWritten;
        while (true) {
            // seen before a process starts, which may end before the file is looked at while it runs
            if (Files.isRegularFile(projectFile) && Files.getLastModifiedTime(projectFile).toMillis() != watched.projectWritten && restartFor()) {
                System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
                return RESTART;
            }
            // the sources of the libraries that are projects beside this one: the launcher watches the project's own
            watched.libraryFiles = libraries().written();
            // an edit since the options were read switches others on before the launcher starts
            if (!configurationWritten().equals(watched.configured) && optionsSwitched(watched.processorOptions)) {
                System.err.println(LOG_PREFIX + "The configuration switches other security settings, which the sources are compiled with: compiling them again");
                return RELAUNCH;
            }
            trace(command);
            ProcessBuilder application = process(command);
            // what the project's .env file says of the environment, where the environment does not say it itself
            DotEnv.read(project.directory()).forEach(application.environment()::putIfAbsent);
            Process process = application.inheritIO().start();
            Thread ending = endingWithCommand(process);
            Ended ended;
            try {
                ended = stoppingOnFailure(process, () -> endedFor(process, projectFile, watched, whileRunning));
            } finally {
                forget(ending);
            }
            if (ended == Ended.RESTART) {
                return RESTART;
            }
            if (ended == Ended.STOPPED) {
                return watched.stoppedWith;
            }
            if (ended == Ended.LIBRARY || ended == Ended.RECOMPILE) {
                // the manifest is written anew, and the output of other options is compiled again
                return RELAUNCH;
            }
            if (!RelaunchMarker.taken(directory, process.exitValue())) {
                return process.exitValue();
            }
        }
    }

    // Whether a launcher, for the project file as it was read, is to start again once it ended
    boolean restartsAfter(Process process) throws IOException, InterruptedException {
        Watched watched = new Watched("", List.of());
        watched.projectWritten = projectWritten;
        return endedFor(process, project.directory().resolve(Project.FILE_NAME), watched, null) == Ended.RESTART;
    }

    // Waits for the launcher to end, and ends it where it is to start again: the tests import other npm packages,
    // the project file says other dependencies or settings, as it may by the time the launcher ends, a library of the
    // project changed and compiled, or the configuration switches other options of the processors on
    private Ended endedFor(Process process, Path projectFile, Watched watched, Step whileRunning)
        throws IOException, InterruptedException {
        while (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            Integer step = whileRunning == null ? null : whileRunning.run();
            if (step != null) {
                stop(process);
                if (step == RESTART) {
                    return Ended.RESTART;
                }
                watched.stoppedWith = step;
                return Ended.STOPPED;
            }
            String libraryNow = libraries().written();
            boolean libraryEdited = !libraryNow.equals(watched.libraryFiles);
            watched.libraryFiles = libraryNow;
            if (libraryEdited) {
                // a library may have other sources now, which are what is watched if it does not compile
                watched.libraryFiles = readLibrariesAgain();
                if (watched.libraryFiles != null && libraryCompiled()) {
                    stop(process);
                    return Ended.LIBRARY;
                }
            }
            String configuredNow = configurationWritten();
            boolean configurationEdited = !configuredNow.equals(watched.configured);
            watched.configured = configuredNow;
            if (configurationEdited && optionsSwitched(watched.processorOptions)) {
                System.err.println(LOG_PREFIX + "The configuration switches other security settings, which the sources are compiled with: compiling them again and starting again");
                stop(process);
                return Ended.RECOMPILE;
            }
            long now = lastModified(projectFile, watched.projectWritten);
            boolean edited = now != watched.projectWritten;
            watched.projectWritten = now;
            if (edited && restartFor()) {
                System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
                stop(process);
                return Ended.RESTART;
            }
        }
        // a file written as the launcher ended, after the last look while it ran
        long last = lastModified(projectFile, watched.projectWritten);
        boolean edited = last != watched.projectWritten;
        watched.projectWritten = last;
        if (edited && restartFor()) {
            System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
            return Ended.RESTART;
        }
        return Ended.EXITED;
    }

    // Whether the options of the processors the configuration switches on are others than those the sources were
    // compiled with: a file that is no JSON yet is one somebody is in the middle of editing
    private boolean optionsSwitched(List<String> processorOptions) throws IOException {
        Optional<List<String>> optionsNow = ProcessorOptions.whereReadable(project.resourceRoots());
        return optionsNow.isPresent() && !optionsNow.get().equals(processorOptions);
    }

    // Reads the libraries of the project again where one changed, since what changed may be what it says of itself: a
    // library is compiled against what it depends on now. What their files are as they are read is what is watched
    // then. One that cannot be read is said, once, and gives null: it is read again at the next look, whether what is
    // watched changes or not, as npm may link a library that moved in a directory that is not watched yet.
    String readLibrariesAgain() {
        try {
            Libraries now = libraries().again(project);
            String files = now.written();
            if (!now.again(project).described().equals(now.described())) {
                // written since it was read, which the files do not tell any more
                return null;
            }
            libraries = now;
            unreadLibraries = null;
            return files;
        } catch (IOException | RuntimeException e) {
            String why = String.valueOf(e.getMessage());
            if (!why.equals(unreadLibraries)) {
                System.err.println(LOG_PREFIX + "A library of the project changed and cannot be read, so the application runs on as it was: " + why);
                unreadLibraries = why;
            }
            return null;
        }
    }

    // Compiles a library of the project that changed: whether the launcher is to start again with it. A library
    // whose dependencies cannot be resolved is waited for as one that does not compile is.
    private boolean libraryCompiled() throws InterruptedException {
        System.err.println(LOG_PREFIX + "A library of the project changed: compiling it");
        try {
            if (compileLibraries() != 0) {
                return false;
            }
        } catch (IOException | RuntimeException e) {
            System.err.println(LOG_PREFIX + "The library cannot be compiled, so the application runs on as it was: " + e.getMessage());
            return false;
        }
        System.err.println(LOG_PREFIX + "Starting again with the library as it is now");
        return true;
    }

    // When the file was last written, or the time it was last seen written where it is not there
    private static long lastModified(Path file, long seen) throws IOException {
        return Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : seen;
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
            System.err.println(LOG_PREFIX + TestResourcesSession.redactSensitiveArgs(command));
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
            files.addAll(SourceFiles.state(root));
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

    // What is asked every half second while tests are watched
    @FunctionalInterface
    interface BooleanStep {
        boolean run() throws IOException;
    }

    // What is done every half second while the launcher runs
    @FunctionalInterface
    interface Step {
        /**
         * @return null while the launcher runs on, RESTART where it is to start again, or the status the run ends
         *     with where it is to end
         */
        Integer run() throws IOException;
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
     * @param format               how a build packages the project, or null for the format the project names
     * @param inspect              the port a debugger attaches at, or null for no debugger
     * @param inspectSuspend       whether the JavaScript waits for the debugger
     * @param selected             the test files, the directories of them and the patterns that select the tests to run
     * @param testName             a regular expression that selects tests by their names, or null
     * @param coverage             whether a run of the tests says which lines of the sources it ran
     * @param all                  whether every test runs after an edit while the tests are watched
     * @param applicationArguments the arguments of the application
     */
    record Options(String command, Path projectDirectory, Path localRepository, boolean offline, boolean update, boolean locked, boolean watch, boolean timings,
                   String format, Integer inspect, boolean inspectSuspend, List<String> selected, String testName, boolean coverage, boolean all,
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
            String format = null;
            Integer inspect = null;
            boolean inspectSuspend = false;
            List<String> selected = new ArrayList<>();
            String testName = null;
            boolean coverage = false;
            boolean all = false;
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
                    case "--watch", "-w", "-t" -> watch = true;
                    case "--timings" -> timings = true;
                    case "--format" -> format = value(args, ++i, argument);
                    case "--name" -> testName = value(args, ++i, argument);
                    case "--coverage" -> coverage = true;
                    case "--all" -> all = true;
                    case "-h", "--help" -> command = "help";
                    default -> {
                        if (isInspect(argument)) {
                            inspect = inspectPort(argument);
                            inspectSuspend = argument.startsWith("--inspect-brk");
                        } else if (!argument.startsWith("-") && "test".equals(command)) {
                            // which tests to run: a file, a directory or a pattern
                            selected.add(argument);
                        } else if (argument.startsWith("-") || command != null) {
                            throw new IllegalArgumentException("Unknown argument: " + argument);
                        } else {
                            command = argument;
                        }
                    }
                }
            }
            check(command, update && locked, format, testName);
            checkTests(command, coverage, all, watch);
            return new Options(command, projectDirectory, localRepository, offline, update, locked, watch, timings, format, inspect, inspectSuspend,
                List.copyOf(selected), testName, coverage, all, List.copyOf(applicationArguments));
        }

        private static boolean isInspect(String argument) {
            return argument.equals("--inspect") || argument.equals("--inspect-brk") || argument.startsWith("--inspect=") || argument.startsWith("--inspect-brk=");
        }

        // The port of --inspect or --inspect-brk, that of Node.js where it names none
        private static int inspectPort(String argument) {
            int named = argument.indexOf('=');
            if (named < 0) {
                return Packaging.INSPECT_PORT;
            }
            int port;
            try {
                port = Integer.parseInt(argument.substring(named + 1));
            } catch (NumberFormatException _) {
                throw new IllegalArgumentException(argument.substring(0, named) + " takes a port: " + argument);
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException(argument.substring(0, named) + " port must be between 1 and 65535: " + port);
            }
            return port;
        }

        // Throws IllegalArgumentException where the options do not go together
        private static void check(String command, boolean updateAndLocked, String format, String testName) {
            if (command == null) {
                throw new IllegalArgumentException("No command");
            }
            if (updateAndLocked) {
                throw new IllegalArgumentException("--update writes micronaut.lock anew and --locked leaves it as it is: name one of them");
            }
            if (format != null && !FORMATS.contains(format)) {
                throw new IllegalArgumentException("--format is one of " + String.join(", ", FORMATS) + ", and not " + format);
            }
            if (testName != null && !"test".equals(command)) {
                throw new IllegalArgumentException("--name selects tests, for the test command");
            }
        }

        // Throws IllegalArgumentException where the options of the tests are given to another command, or do not go together
        private static void checkTests(String command, boolean coverage, boolean all, boolean watch) {
            if ((coverage || all) && !"test".equals(command)) {
                throw new IllegalArgumentException((coverage ? "--coverage" : "--all") + " is an option of the test command");
            }
            if (coverage && watch) {
                throw new IllegalArgumentException("--coverage is for one run of the tests: leave out --watch");
            }
            if (all && !watch) {
                throw new IllegalArgumentException("--all says what --watch runs after an edit: without --watch every test runs");
            }
        }

        private static String value(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException(option + " needs a value");
            }
            return args[index];
        }
    }

    /**
     * What the configurations of Logback among the resources need of an image, and what they include, by whatever
     * name, as Logback finds it: a resource on the whole class path, its jars as well, and a file relative to the
     * directory the application runs in, which is the project's.
     *
     * @param classes   the names of the classes they name, which Logback makes by reflection
     * @param resources the names of the resources of the class path they include, at any depth: an image has a
     *                  resource of a jar only where it is told of it
     */
    record Logged(Set<String> classes, Set<String> resources) {
    }

    /**
     * What the configuration said the sources are compiled with when it was read for a launcher.
     *
     * @param written          when its files were written, which is taken before they are read: an edit after it is
     *                         one the launcher is watched for
     * @param processorOptions the options of the processors it switches on
     */
    record Configured(String written, List<String> processorOptions) {
    }

    // How the launcher of development mode ended: by itself, to start again with what the project file says, to
    // start again with a library that was compiled, to compile the sources again with other options, or ended for
    // what ran beside it, with the status of that
    private enum Ended {
        EXITED,
        RESTART,
        LIBRARY,
        RECOMPILE,
        STOPPED
    }

    // What development mode watches while the launcher runs: when the project file was written, the sources of the
    // libraries, and the configuration with the options of the processors the sources were compiled with
    private static final class Watched {
        private final List<String> processorOptions;
        private long projectWritten;
        private String libraryFiles;
        private String configured;
        // the status the run ends with where what ran beside the launcher ended it
        private int stoppedWith;

        private Watched(String configured, List<String> processorOptions) {
            this.configured = configured;
            this.processorOptions = processorOptions;
        }
    }

    /**
     * @param roots    the node_modules to read packages from: the project's, then each that a package of a library
     *                 was found in, which what the packages depend on is read from
     * @param selected the copy of each package a library depends on that the project's node_modules has none of, by
     *                 its name: the one Node.js finds from the first library that depends on it
     */
    record NpmRoots(List<Path> roots, Map<String, Path> selected) {
    }

    // A copy of a package, and the node_modules it was found in, which is the directory above it only where the
    // package has no scope
    private record Installed(Path nodeModules, Path copy) {
    }

    /**
     * The tests of the pages as they run on Node.js, with the application they call where they call it; or the
     * status of tests that did not start, or that there were none of.
     */
    static final class PageTestRun {
        private final int status;
        private final Process tests;
        private final Process application;
        private final Thread ending;
        private final Runnable ended;
        private boolean stopped;

        private PageTestRun(int status, Process tests, Process application, Thread ending, Runnable ended) {
            this.status = status;
            this.tests = tests;
            this.application = application;
            this.ending = ending;
            this.ended = ended;
        }

        static PageTestRun done(int status) {
            return new PageTestRun(status, null, null, null, () -> { });
        }

        static PageTestRun running(Process tests, Process application, Runnable ended) {
            return new PageTestRun(0, tests, application, endingWithCommand(tests), ended);
        }

        // whether nothing runs, and the status says why
        boolean failedToStart() {
            return tests == null && status != 0;
        }

        boolean runs() {
            return tests != null && !stopped && tests.isAlive();
        }

        // whether there was a test to run
        boolean started() {
            return tests != null;
        }

        // whether the application was started for them
        boolean hasApplication() {
            return application != null;
        }

        // the status of the tests where they ended by themselves, which under --watch they do only where Vitest
        // fails; null while they run, and where they were stopped or never ran
        Integer endedByItself() {
            return tests == null || stopped || tests.isAlive() ? null : tests.exitValue();
        }

        // the status of the tests once they ended, or that of the tests that did not start
        int waitFor() throws InterruptedException {
            if (tests == null) {
                return status;
            }
            try {
                return tests.waitFor();
            } finally {
                stop();
            }
        }

        // ends the tests where they still run, and the application they call
        void stop() throws InterruptedException {
            if (tests == null || stopped) {
                return;
            }
            stopped = true;
            forget(ending);
            tests.destroy();
            tests.waitFor();
            if (application != null) {
                application.destroy();
                application.waitFor();
            }
            ended.run();
        }
    }
}
