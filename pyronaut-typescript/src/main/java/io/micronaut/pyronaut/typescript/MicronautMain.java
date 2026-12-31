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

import io.micronaut.pyronaut.resolve.ProjectDependencies;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * CLI entrypoint and command dispatcher for TypeScript Micronaut applications ({@code micronaut sync | build | run | dev | test | clean}).
 * Delegates option parsing, dependency resolution, compilation, packaging, and dev/test runners to focused collaborators.
 */
public final class MicronautMain {

    private static final String ERROR_PREFIX = "micronaut: ";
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
          info      Says which command this is and what it finds on the machine and in the
                    project: micronaut info --help. --version says the version alone
          upgrade   Names the Micronaut of this command in the project: micronaut upgrade --help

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
            "build": { "options": ["micronaut.typescript.loop.state.messages=false"] },
            "container": {
              "baseImage": "container-registry.oracle.com/graalvm/jdk:25",
              "image": "registry.example.com/shop:1.0.0"
            }
          }

        micronaut build --format docker-jvm then writes dist/Dockerfile, which runs the jar with those
        options on that image, and builds the image of that name with docker or podman.
        Each of the build options, as key=value, is given to the processors that read the sources,
        as the application is compiled and as its tests are.
        """;

    private MicronautMain() {
    }

    /**
     * @param args the command, its options, and after {@code --} the arguments of the application
     */
    public static void main(String[] args) {
        if (System.getProperty("slf4j.internal.verbosity") == null) {
            System.setProperty("slf4j.internal.verbosity", "ERROR");
        }
        ProcessHandle.current().parent().ifPresent(parent -> parent.onExit().thenRun(() -> System.exit(143)));
        System.exit(run(args));
    }

    static int run(String[] args) {
        List<String> subcommandArgs;
        try {
            subcommandArgs = CliOptions.normalizeSubcommand(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.print(USAGE);
            return 2;
        }
        if (subcommandArgs != null) {
            return withoutProject(subcommandArgs);
        }
        CliOptions options;
        try {
            options = CliOptions.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.print(USAGE);
            return 2;
        }
        if (options.command().equals("help")) {
            System.out.print(USAGE);
            return 0;
        }
        try (TestResourcesManager testResources = new TestResourcesManager()) {
            Project project = Project.load(options.projectDirectory());
            if (options.command().equals("clean")) {
                // what the command wrote is removed before the libraries are read: a library installed without its jar
                // is to keep no project from being cleaned
                BuildCommand.clean(project);
                return 0;
            }
            JvmCommand jvm = JvmCommand.of(project, options);
            Libraries libraries = Libraries.of(project);
            return switch (options.command()) {
                case "sync" -> syncAndPackages(project, libraries, options, jvm);
                case "build" -> BuildCommand.build(project, libraries, options, jvm);
                case "run" -> BuildCommand.runApplication(project, libraries, options, jvm);
                case "dev" -> again(DevAndTestRunner.dev(project, libraries, options, jvm, testResources, false), options, jvm, testResources, true);
                case "test" -> again(DevAndTestRunner.test(project, libraries, options, jvm, testResources, false), options, jvm, testResources, false);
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
            System.err.println(ERROR_PREFIX + (e.getMessage() == null ? e : e.getMessage()));
            if (System.getenv("MICRONAUT_TRACE") != null) {
                e.printStackTrace(System.err);
            }
            return 4;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        }
    }

    // Development mode or the tests again, as long as they end so: the project file changed, and the project is read
    // again, resolved again, and run in a process with the new class path. A library that changed is compiled
    // already, and the process is all that is new, with the JDK the project file asks for now.
    private static int again(int ended, CliOptions options, JvmCommand started, TestResourcesManager testResources, boolean dev)
        throws IOException, InterruptedException {
        int status = ended;
        JvmCommand jvm = started;
        while (status == DevAndTestRunner.RESTART || status == DevAndTestRunner.RELAUNCH) {
            Project reloaded = Project.load(options.projectDirectory());
            jvm = jvm.forProject(reloaded);
            Libraries libraries = Libraries.of(reloaded);
            boolean restarted = status == DevAndTestRunner.RESTART;
            status = dev ? DevAndTestRunner.dev(reloaded, libraries, options, jvm, testResources, restarted)
                : DevAndTestRunner.test(reloaded, libraries, options, jvm, testResources, restarted);
        }
        return status;
    }

    // There is no project yet, or nothing of it to resolve: the options of these commands are their own
    private static int withoutProject(List<String> subcommandArgs) {
        List<String> rest = subcommandArgs.subList(1, subcommandArgs.size());
        try {
            return switch (subcommandArgs.get(0)) {
                case "create" -> CreateCommand.run(rest);
                case "add" -> AddCommand.run(rest);
                case "info", "version", "--version", "-V" -> InfoCommand.run(subcommandArgs);
                case "upgrade" -> UpgradeCommand.run(rest);
                default -> GenerateCommand.run(rest);
            };
        } catch (IOException e) {
            System.err.println(ERROR_PREFIX + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        }
    }

    private static int syncAndPackages(Project project, Libraries libraries, CliOptions options, JvmCommand jvm)
        throws IOException, InterruptedException {
        int status = DependencySync.sync(project, libraries, options, jvm, true, false);
        if (status == 0 && Files.isRegularFile(project.classpathFile("build"))) {
            status = NpmModuleBuilder.build(project, libraries, jvm, "main", project.npmDependencies(), project.npmDependencies());
        }
        return status;
    }

    static Optional<String> lockChanged(ProjectDependencies.Resolved dependencies, boolean locked) {
        return DependencySync.lockChanged(dependencies, locked);
    }

    static String warned(String line) {
        return NpmModuleBuilder.warned(line);
    }

    static String said(String line, Set<String> heard, boolean traced) {
        return NpmModuleBuilder.said(line, heard, traced);
    }

    static void write(Path file, String text) throws IOException {
        JvmCommand.write(file, text);
    }

    static String installed() {
        return JvmCommand.installed();
    }

    static String artifacts(List<Path> lists) throws IOException {
        return DependencySync.artifacts(lists);
    }

    static List<Path> withBuildScope(List<Path> classpath, List<Path> build) {
        return DependencySync.withBuildScope(classpath, build);
    }

    static String testConfiguration(Path tests, Path sources, Path generated) {
        return EditorConfiguration.testConfiguration(tests, sources, generated);
    }

    static List<String> testPatterns(Project project, List<String> selected) {
        return DevAndTestRunner.testPatterns(project, selected);
    }

    static boolean testResourcesDisabled(Function<String, String> environment) {
        String value = environment.apply("PYRONAUT_TEST_RESOURCES_DISABLED");
        return value != null && List.of("1", "true", "yes", "on").contains(value.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Legacy alias preserved for unit tests exercising CLI option parsing.
     *
     * @param command              the command
     * @param projectDirectory     the directory of the project
     * @param localRepository      the local Maven repository, or {@code null}
     * @param offline              whether to resolve offline
     * @param update               whether to update the lock
     * @param locked               whether to enforce the lock
     * @param watch                whether to watch files
     * @param timings              whether to print timings
     * @param format               packaging format override
     * @param inspect              debugger port, or {@code null}
     * @param inspectSuspend       whether to suspend for debugger
     * @param selected             selected tests
     * @param testName             test name regex
     * @param coverage             whether to measure coverage
     * @param all                  whether to run all tests on watch change
     * @param applicationArguments arguments after {@code --}
     */
    record Options(
        String command,
        Path projectDirectory,
        Path localRepository,
        boolean offline,
        boolean update,
        boolean locked,
        boolean watch,
        boolean timings,
        String format,
        Integer inspect,
        boolean inspectSuspend,
        List<String> selected,
        String testName,
        boolean coverage,
        boolean all,
        List<String> applicationArguments
    ) {
        static Options parse(String[] args) {
            CliOptions o = CliOptions.parse(args);
            return new Options(o.command(), o.projectDirectory(), o.localRepository(), o.offline(), o.update(), o.locked(),
                o.watch(), o.timings(), o.format(), o.inspect(), o.inspectSuspend(), o.selected(), o.testName(),
                o.coverage(), o.all(), o.applicationArguments());
        }
    }
}
