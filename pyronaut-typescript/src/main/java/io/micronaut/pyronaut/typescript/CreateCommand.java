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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Creates a project. When {@value #LAUNCH} names a Micronaut Launch CLI that supports TypeScript, it delegates to
 * Launch and aligns the generated {@code package.json} versions with this command. When {@value #LAUNCH} is unset,
 * it generates an offline starter application targeting Micronaut {@value CommandVersions#CORE}.
 */
final class CreateCommand {

    static final String LAUNCH = "MICRONAUT_LAUNCH";
    // the feature of Launch that writes one source file, and no tests
    static final String MINIMAL = "typescript-minimal";

    static final int LAUNCH_TIMEOUT_MINUTES = 5;
    static final List<String> TYPESCRIPT = List.of("--lang", "typescript", "--build", "npm", "--test", "vitest");
    // how long the processes of Launch are waited for once they are ended
    private static final long CLEANUP_SECONDS = 10;
    // how long a script of Launch is given to reap what it started, once that is ended, and to end of itself
    private static final long REAP_MILLIS = 2_000;
    private static final String ERROR_PREFIX = "micronaut: ";
    // no offsets: the text has no such object
    private static final int[] NO_SPAN = new int[0];
    private static final List<String> OFFLINE_FEATURES = List.of(MINIMAL);
    private static final String USAGE = """
        Usage: micronaut create <name> [--minimal] [--features <feature>,<feature>...]
               micronaut create --list-features

          Creates the project <name> in a directory of that name, with a package.json, a first route
          and a test of it. A feature adds what it needs: the artifacts, and the configuration.

          --features, -f <features>   The features, separated by commas
          --minimal                   One source file with a route, and no tests: for trying it
          --list-features             Lists the features there are
          --project-dir <dir>         The directory the project is created in
        """;
    // what the Windows shell reads as an argument and nothing more: no quote, no variable, no escape, no operator
    private static final Pattern BATCH_SAFE_ARGUMENT = Pattern.compile("[A-Za-z0-9._,:=/+-]+");
    private static final Pattern BATCH_SAFE_PATH = Pattern.compile("[^\"%!^&|<>()\r\n]+");
    // what a feature of Launch is named with
    private static final Pattern FEATURE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]*");
    // the repositories a starter on a snapshot of Micronaut Core resolves it from: the local one, where a checkout
    // of Core publishes it, and that of the snapshots of Maven Central
    private static final String SNAPSHOT_REPOSITORIES = "[\"mavenCentral\", \"mavenLocal\", \"https://central.sonatype.com/repository/maven-snapshots/\"]";
    private static final Pattern CLI_VERSION = Pattern.compile("(\"@micronaut(?:-projects)?/cli\"\\s*:\\s*\")([^\"]*)(\")");
    private static final String CLI_KEY = "\"@micronaut-projects/cli\"";
    private static final String LEGACY_CLI_KEY = "\"@micronaut/cli\"";
    // what refers in overrides to the version the project depends on under each name
    private static final String CLI_REFERENCE = "\"$@micronaut-projects/cli\"";
    private static final String LEGACY_CLI_REFERENCE = "$@micronaut/cli";
    private static final Pattern CORE_VERSION = Pattern.compile("(\"core\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern PLATFORM_VERSION = Pattern.compile("(\"platform\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern TYPESCRIPT_VERSION = Pattern.compile("(\"typescript\"\\s*:\\s*\")([^\"]*)(\")");
    // a package of the compiler's own executable, as @typescript/typescript-linux-x64, whose lib/tsc a project runs
    private static final Pattern PLATFORM_COMPILER_VERSION = Pattern.compile("(\"@typescript/typescript-[a-z0-9]+-[a-z0-9]+\"\\s*:\\s*\")([^\"]*)(\")");
    private static final List<String> DEPENDENCY_KEYS = List.of("dependencies", "devDependencies", "optionalDependencies");
    private static final Pattern PACKAGE_VERSION = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern SEMVER = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?(?:\\+([0-9A-Za-z.-]+))?");
    private static final Pattern MILESTONE_OR_RC = Pattern.compile("(M|RC)(\\d*)");

    private CreateCommand() {
    }

    /**
     * @param args what follows {@code create} on the command line
     * @return the exit status
     */
    static int run(List<String> args) throws IOException, InterruptedException {
        return run(args, Path.of(""), System.getenv(LAUNCH));
    }

    /**
     * @param args             what follows {@code create} on the command line
     * @param workingDirectory the directory the project is created in
     * @param launch           the Micronaut Launch CLI that creates it, or null or blank for the offline starter
     * @return the exit status
     */
    static int run(List<String> args, Path workingDirectory, String launch) throws IOException, InterruptedException {
        Request request;
        try {
            request = Request.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.print(USAGE);
            return 2;
        }
        if (request.help()) {
            System.out.print(USAGE);
            return 0;
        }
        if (launch != null && !launch.isBlank()) {
            try {
                return runWithLaunch(launch, request, workingDirectory);
            } catch (IllegalArgumentException e) {
                System.err.println(ERROR_PREFIX + e.getMessage());
                return 2;
            }
        }
        return runOffline(request, workingDirectory);
    }

    private static int runOffline(Request request, Path workingDirectory) throws IOException {
        if (request.listFeatures()) {
            System.out.println("Available offline features (set " + LAUNCH + " for full Micronaut Launch features):");
            for (String feature : OFFLINE_FEATURES) {
                System.out.println("  " + feature + " - Minimal TypeScript application with one route and no tests");
            }
            return 0;
        }
        Path directory = request.directoryIn(workingDirectory);
        if (Files.exists(directory)) {
            System.err.println(ERROR_PREFIX + directory + " is there already");
            return 2;
        }
        List<String> unsupported = request.features().stream()
            .filter(feature -> !OFFLINE_FEATURES.contains(feature))
            .toList();
        if (!unsupported.isEmpty()) {
            System.err.println(ERROR_PREFIX + "offline starter supports only " + OFFLINE_FEATURES
                + "; set " + LAUNCH + " to create a project with features: " + String.join(", ", unsupported));
            return 8;
        }
        try {
            createOfflineStarter(directory, request);
        } catch (FileAlreadyExistsException e) {
            // another creation of the same name claimed it first: what it writes is its own
            System.err.println(ERROR_PREFIX + directory + " is there already");
            return 2;
        }
        AgentsFile.write(directory, request.features().contains(MINIMAL));
        printNextSteps(workingDirectory, directory, request.features().contains(MINIMAL));
        return 0;
    }

    private static int runWithLaunch(String named, Request request, Path workingDirectory) throws IOException, InterruptedException {
        // Launch runs in a directory of its own: a path relative to where the command was run is resolved first
        String launch = launchPath(named, workingDirectory);
        if (request.listFeatures()) {
            List<String> arguments = new ArrayList<>(List.of("--list-features"));
            arguments.addAll(TYPESCRIPT);
            return runSubprocess(launchCommand(launch, arguments, isWindows()), request.parentIn(workingDirectory));
        }
        List<String> arguments = new ArrayList<>(List.of(request.name()));
        arguments.addAll(TYPESCRIPT);
        if (!request.features().isEmpty()) {
            arguments.add("--features");
            arguments.add(String.join(",", request.features()));
        }
        List<String> command = launchCommand(launch, arguments, isWindows());
        Path directory = request.directoryIn(workingDirectory);
        // the directory is claimed before anything is written, so that a creation of the same name at the same time
        // fails and neither removes what the other wrote; Launch writes the project apart, and it is moved in
        try {
            Files.createDirectories(directory.getParent());
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException e) {
            System.err.println(ERROR_PREFIX + directory + " is there already");
            return 2;
        }
        Path apart = null;
        boolean created = false;
        try {
            apart = Files.createTempDirectory(directory.getParent(), "." + request.name() + "-launch-");
            int status = runSubprocess(command, apart);
            if (status != 0) {
                return status;
            }
            Path generated = apart.resolve(request.name());
            if (!Files.isRegularFile(generated.resolve(Project.FILE_NAME))) {
                System.err.println(ERROR_PREFIX + "Micronaut Launch wrote no " + Project.FILE_NAME + " in " + directory);
                return 1;
            }
            moveContents(generated, directory);
            Path description = directory.resolve(Project.FILE_NAME);
            String written = Files.readString(description, StandardCharsets.UTF_8);
            String aligned = align(written, ownVersion().orElse(null), CommandVersions.CORE, CommandVersions.PLATFORM, CommandVersions.TYPESCRIPT);
            if (!aligned.equals(written)) {
                Files.writeString(description, aligned, StandardCharsets.UTF_8);
            }
            created = true;
        } finally {
            if (apart != null) {
                deleteRecursivelyQuietly(apart);
            }
            if (!created) {
                // the directory this creation claimed, and nothing else
                deleteRecursivelyQuietly(directory);
            }
        }
        // what a coding agent has to know of such a project, unless Launch wrote the file itself
        AgentsFile.write(directory, request.features().contains(MINIMAL));
        printNextSteps(workingDirectory, directory, request.features().contains(MINIMAL));
        return 0;
    }

    // Moves what a directory holds into another, which is empty
    private static void moveContents(Path from, Path to) throws IOException {
        List<Path> entries;
        try (Stream<Path> listed = Files.list(from)) {
            entries = listed.toList();
        }
        for (Path entry : entries) {
            Files.move(entry, to.resolve(entry.getFileName().toString()));
        }
    }

    /**
     * @param launch           the Micronaut Launch CLI, as {@value #LAUNCH} names it
     * @param workingDirectory the directory the command was run in
     * @return a path that names a directory, relative to the one the command was run in, as an absolute path; a bare
     *     name as it is, for the shell's search of the PATH. A {@code ..} is left for the file system to follow, as it
     *     does after a link.
     */
    static String launchPath(String launch, Path workingDirectory) {
        String stripped = launch.strip();
        if (stripped.indexOf('/') < 0 && stripped.indexOf('\\') < 0) {
            return stripped;
        }
        Path path = Path.of(stripped);
        return path.isAbsolute() ? stripped : workingDirectory.toAbsolutePath().resolve(path).toString();
    }

    /**
     * The command line of Launch's create-app. A script on Windows is run by its shell, which reads its command line
     * as a line of its own language: what is passed to it is refused where it has a character that language gives a
     * meaning to, so that a name or a feature can run nothing.
     *
     * @param launch    the Micronaut Launch CLI
     * @param arguments what create-app is given
     * @param windows   whether the command runs on Windows
     * @return the command line
     */
    static List<String> launchCommand(String launch, List<String> arguments, boolean windows) {
        List<String> command = new ArrayList<>();
        String lowerCase = launch.toLowerCase(Locale.ROOT);
        boolean script = windows && (lowerCase.endsWith(".bat") || lowerCase.endsWith(".cmd"));
        if (script) {
            if (!BATCH_SAFE_PATH.matcher(launch).matches()) {
                throw new IllegalArgumentException(LAUNCH + " names a script whose path the Windows shell would read as more than a path: " + launch);
            }
            for (String argument : arguments) {
                if (!BATCH_SAFE_ARGUMENT.matcher(argument).matches()) {
                    throw new IllegalArgumentException("The Windows shell that runs " + LAUNCH + " would read this as more than an argument: " + argument);
                }
            }
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add(launch);
        command.add("create-app");
        command.addAll(arguments);
        return command;
    }

    private static int runSubprocess(List<String> command, Path parent) throws IOException, InterruptedException {
        // Launch writes the project in the directory it runs in
        Files.createDirectories(parent);
        Process process = new ProcessBuilder(command)
            .directory(parent.toAbsolutePath().toFile())
            .inheritIO()
            .start();
        if (!awaitExit(process, LAUNCH_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            System.err.println(ERROR_PREFIX + "Micronaut Launch timed out after " + LAUNCH_TIMEOUT_MINUTES + " minutes");
            return 1;
        }
        return process.exitValue();
    }

    /**
     * Waits for a process, and ends it where it does not end in time or the wait is interrupted: what it writes in a
     * directory is cleaned up only once it is gone.
     *
     * @param process the process
     * @param timeout how long it may run
     * @param unit    the unit of the timeout
     * @return whether it ended of itself in time
     * @throws InterruptedException where the wait was interrupted, once the process has ended
     */
    static boolean awaitExit(Process process, long timeout, TimeUnit unit) throws InterruptedException {
        try {
            if (process.waitFor(timeout, unit)) {
                return true;
            }
        } catch (InterruptedException e) {
            endUninterruptibly(process);
            throw e;
        }
        endUninterruptibly(process);
        return false;
    }

    // Ends a process and those it started, as a script starts the one that does the work. Those it started are ended
    // first, and the process is given a while to reap them and end of itself, as a script that waits for them does;
    // then it is ended, and this one reaps it. One left without a parent that reaps it may stay a zombie, as where
    // nothing reaps orphans in a container, so each wait is bounded. An interruption meanwhile is kept for the caller.
    private static void endUninterruptibly(Process process) {
        boolean interrupted = false;
        List<ProcessHandle> started = process.descendants().toList();
        started.forEach(ProcessHandle::destroyForcibly);
        if (!started.isEmpty()) {
            // a process that started nothing has nothing to reap, and is ended at once
            long reaped = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REAP_MILLIS);
            for (ProcessHandle handle : started) {
                interrupted |= awaitUntil(handle.onExit(), reaped);
            }
            interrupted |= awaitUntil(process.onExit(), reaped);
        }
        process.destroyForcibly();
        interrupted |= awaitUntil(process.onExit(), System.nanoTime() + TimeUnit.SECONDS.toNanos(CLEANUP_SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLEANUP_SECONDS);
        for (ProcessHandle handle : started) {
            interrupted |= awaitUntil(handle.onExit(), deadline);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // Waits for an exit until a time of System.nanoTime(), and returns whether the wait was interrupted meanwhile
    private static boolean awaitUntil(CompletableFuture<?> exit, long deadline) {
        boolean interrupted = false;
        while (true) {
            try {
                exit.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                return interrupted;
            } catch (InterruptedException e) {
                interrupted = true;
            } catch (TimeoutException | ExecutionException e) {
                return interrupted;
            }
        }
    }

    static void createOfflineStarter(Path directory, Request request) throws IOException {
        boolean minimal = request.features().contains(MINIMAL);
        // claimed first: a creation of the same name at the same time fails here, and removes nothing of this one
        Files.createDirectories(directory.getParent());
        Files.createDirectory(directory);
        try {
            Files.createDirectories(directory.resolve("resources"));
            Files.createDirectories(directory.resolve("src"));
            Files.writeString(directory.resolve(".gitignore"), """
                node_modules/
                .micronaut/
                dist/
                .env
                .DS_Store
                .idea/
                """, StandardCharsets.UTF_8);
            Files.writeString(directory.resolve(Project.FILE_NAME), packageJson(request.name(), minimal), StandardCharsets.UTF_8);
            // the features the project was created with, as Launch lists them: `micronaut add tests` reads them
            Files.writeString(directory.resolve(AddCommand.FEATURES_FILE), "sourceLanguage: typescript\nfeatures: [" + (minimal ? MINIMAL : "") + "]\n",
                StandardCharsets.UTF_8);
            writeConfiguration(directory, request.name());
            if (minimal) {
                writeMinimalSources(directory);
            } else {
                writeSourcesAndTests(directory);
            }
        } catch (IOException | RuntimeException e) {
            // nothing is left of a project that was not created whole
            deleteRecursivelyQuietly(directory);
            throw e;
        }
    }

    // The package.json of a project of the offline starter, for this command and the Micronaut it was built with
    private static String packageJson(String name, boolean minimal) {
        // the package of the command this is, at its version: the one npm publishes
        String cliVersion = ownVersion().orElse(CommandVersions.COMMAND);
        String scripts = minimal
            ? """
                "dev": "micronaut dev",
                "build": "micronaut build",
                "start": "micronaut run",
                "prepare": "micronaut sync"
            """
            : """
                "dev": "micronaut dev",
                "build": "micronaut build",
                "start": "micronaut run",
                "test": "micronaut test",
                "prepare": "micronaut sync"
            """;
        String devDependencies = minimal
            ? """
                "@micronaut-projects/cli": "%s",
                "typescript": "%s"
            """.formatted(escapeJson(cliVersion), CommandVersions.TYPESCRIPT)
            : """
                "@micronaut-projects/cli": "%s",
                "typescript": "%s",
                "vitest": "5.1.0"
            """.formatted(escapeJson(cliVersion), CommandVersions.TYPESCRIPT);
        String testDependenciesBlock = minimal
            ? ""
            : """
            ,
                  "test": [
                    "io.micronaut:micronaut-http-client"
                  ]""";

        return """
            {
              "name": "%s",
              "version": "0.1.0",
              "private": true,
              "type": "module",
              "scripts": {
            %s  },
              "devDependencies": {
            %s  },
              "micronaut": {
                "core": "%s",
                "platform": "%s",%s
                "dependencies": {
                  "runtime": [
                    "ch.qos.logback:logback-classic",
                    "io.micronaut.serde:micronaut-serde-jackson",
                    "io.micronaut:micronaut-http-server-netty"
                  ],
                  "build": [
                    "io.micronaut.serde:micronaut-serde-processor",
                    "io.micronaut:micronaut-http-validation"
                  ]%s
                }
              }
            }
            """.formatted(
            escapeJson(toNpmPackageName(name)),
            indentBlock(scripts, "    "),
            indentBlock(devDependencies, "    "),
            escapeJson(CommandVersions.CORE),
            escapeJson(CommandVersions.PLATFORM),
            isSnapshot(CommandVersions.CORE) ? "\n    \"repositories\": " + SNAPSHOT_REPOSITORIES + "," : "",
            testDependenciesBlock
        );
    }

    // What an editor and the application are configured with
    private static void writeConfiguration(Path directory, String name) throws IOException {
        Files.writeString(directory.resolve("tsconfig.json"), """
            {
              "extends": "./.micronaut/work/main/tsconfig.editor.json"
            }
            """, StandardCharsets.UTF_8);

        Files.writeString(directory.resolve("resources/application.json"), """
            {
              "$schema": "../.micronaut/schemas/micronaut-application.schema.json",
              "micronaut": {
                "application": {
                  "name": "%s"
                }
              }
            }
            """.formatted(escapeJson(toApplicationName(name))), StandardCharsets.UTF_8);

        Files.writeString(directory.resolve("resources/logback.xml"), """
            <configuration>

                <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
                    <encoder>
                        <pattern>%cyan(%d{HH:mm:ss.SSS}) %gray([%thread]) %highlight(%-5level) %magenta(%logger{36}) - %msg%n</pattern>
                    </encoder>
                </appender>

                <root level="info">
                    <appender-ref ref="STDOUT" />
                </root>
            </configuration>
            """, StandardCharsets.UTF_8);
    }

    // One source file with a route, and no tests
    private static void writeMinimalSources(Path directory) throws IOException {
        Files.writeString(directory.resolve("src/main.ts"), """
            import { Controller, Get } from "java:io.micronaut.http.annotation";
            import { Micronaut } from "java:io.micronaut.runtime";

            @Controller("/hello")
            export class HelloController {
                @Get("/{name}")
                hello(name: string): string {
                    return `Hello, ${name}`;
                }
            }

            export default function main(args: string[]): void {
                Micronaut.build(...args).banner(false).start();
            }
            """, StandardCharsets.UTF_8);
    }

    // The main function, a route with a bean it is given, and a test of the bean
    private static void writeSourcesAndTests(Path directory) throws IOException {
        Files.createDirectories(directory.resolve("src/hello"));
        Files.createDirectories(directory.resolve("test/hello"));
        Files.writeString(directory.resolve("src/main.ts"), """
            import { Micronaut } from "java:io.micronaut.runtime";

            export default function main(args: string[]): void {
                Micronaut.build(...args).banner(false).start();
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("src/hello/hello.ts"), """
            import { Controller, Get } from "java:io.micronaut.http.annotation";
            import { Singleton } from "java:jakarta.inject";

            @Singleton
            export class Greeter {
                greet(name: string): string {
                    return `Hello, ${name}`;
                }
            }

            @Controller("/hello")
            export class HelloController {
                constructor(private readonly greeter: Greeter) {
                }

                @Get("/{name}")
                hello(name: string): string {
                    return this.greeter.greet(name);
                }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("test/tsconfig.json"), """
            {
              "extends": "../.micronaut/work/test/tsconfig.editor.json",
              "compilerOptions": {
                "rootDirs": [".", "../src"]
              },
              "include": [".", "../src", "../.micronaut/work/test/.micronaut/types"]
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("test/hello/hello.test.ts"), """
            import { describe, expect, it } from "vitest";
            import { inject } from "micronaut/test";
            import { Greeter } from "./hello";

            describe("the greeter", () => {
                it("greets by name", () => {
                    expect(inject(Greeter).greet("Ada")).toBe("Hello, Ada");
                });
            });
            """, StandardCharsets.UTF_8);
    }

    private static void printNextSteps(Path workingDirectory, Path directory, boolean minimal) {
        System.out.println();
        System.out.println("Next:");
        System.out.println("  cd " + displayPath(workingDirectory, directory));
        System.out.println("  npm install");
        System.out.println("  npm run dev");
        if (!minimal) {
            System.out.println("  npm test");
        }
    }

    private static String displayPath(Path workingDirectory, Path directory) {
        try {
            return workingDirectory.toAbsolutePath().normalize().relativize(directory).toString();
        } catch (IllegalArgumentException e) {
            return directory.toString();
        }
    }

    /**
     * Names this command, and the Micronaut Core it was built with, in a {@code package.json} that Launch wrote.
     * Launch writes the versions of its own release, and what compiles and runs the application is this command:
     * a project is created for the command that created it.
     *
     * @param description the {@code package.json}
     * @param command     the version of the npm package of this command, or null where it is not run from one
     * @param core        the version of Micronaut Core this command was built with
     * @return the {@code package.json} with those versions, where they are newer than the ones it has
     */
    static String align(String description, String command, String core) {
        return align(description, command, core, null);
    }

    /**
     * Aligns {@code @micronaut-projects/cli}, named so where Launch wrote the older {@code @micronaut/cli}, {@code micronaut.core}, and optionally {@code micronaut.platform} versions.
     *
     * @param description the {@code package.json}
     * @param command     the CLI npm version, or null
     * @param core        the Micronaut Core version, or null
     * @param platform    the Micronaut Platform version, or null
     * @return the updated {@code package.json}
     */
    static String align(String description, String command, String core, String platform) {
        return align(description, command, core, platform, null);
    }

    /**
     * Aligns as {@link #align(String, String, String, String)} does, and pins the TypeScript compiler of the project
     * to the release the Micronaut Core of this command works with. Core accepts that release alone, so the one a
     * release of Launch wrote is replaced whether it is older or newer, the packages of the compiler's executable
     * that the manifest names as well. Core is decided first: a manifest whose Core is newer than this command's keeps
     * that Core, and with it the compiler it names, which is the one that Core works with.
     *
     * @param description the {@code package.json}
     * @param command     the CLI npm version, or null
     * @param core        the Micronaut Core version, or null
     * @param platform    the Micronaut Platform version, or null
     * @param typescript  the release of the TypeScript compiler that Core works with, or null
     * @return the updated {@code package.json}
     */
    static String align(String description, String command, String core, String platform, String typescript) {
        String aligned = command == null ? description : withCommand(description, command);
        String compiler = keepsItsCore(aligned, core) ? null : typescript;
        for (String key : DEPENDENCY_KEYS) {
            aligned = withCompiler(aligned, key, compiler);
        }
        int[] micronaut = objectOfKey(aligned, "micronaut");
        if (micronaut.length == 0) {
            return aligned;
        }
        String block = aligned.substring(micronaut[0], micronaut[1]);
        String updated = withSnapshotRepositories(withNewerVersion(withNewerVersion(block, CORE_VERSION, core), PLATFORM_VERSION, platform));
        return updated.equals(block) ? aligned : aligned.substring(0, micronaut[0]) + updated + aligned.substring(micronaut[1]);
    }

    /**
     * @param version a version of Micronaut Core
     * @return whether it is a snapshot, which Maven Central does not have
     */
    static boolean isSnapshot(String version) {
        return version != null && version.endsWith("-SNAPSHOT");
    }

    // The "micronaut" object of a package.json with the repositories of a snapshot of Micronaut Core, where it names
    // a snapshot and no repositories: those it names are the project's
    private static String withSnapshotRepositories(String block) {
        Matcher core = CORE_VERSION.matcher(block);
        if (!core.find() || !isSnapshot(core.group(2)) || objectHasKey(block, "repositories")) {
            return block;
        }
        int open = block.indexOf('{');
        Matcher indentation = Pattern.compile("\\{(\\r?\\n)([ \\t]*)").matcher(block);
        String lineBreak = indentation.lookingAt() ? indentation.group(1) : "\n";
        String indent = indentation.lookingAt() ? indentation.group(2) : "  ";
        return block.substring(0, open + 1) + lineBreak + indent + "\"repositories\": " + SNAPSHOT_REPOSITORIES + "," + block.substring(open + 1);
    }

    // Whether an object of JSON has a key of its own, by its name
    private static boolean objectHasKey(String object, String key) {
        try {
            return Json.parse(object) instanceof Map<?, ?> map && map.containsKey(key);
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    // The text with the version of the command replaced on @micronaut-projects/cli, the package npm publishes it
    // under, where the project depends on it: in its dependencies or its devDependencies, and not where overrides or
    // another field names it, as "$@micronaut-projects/cli" in overrides refers to the version the project depends on.
    // A text that names only the package npm published the command under before has that one renamed, in each of
    // the two it is in, so that npm finds the version and fetches no package of the older name; one that names both
    // keeps the older package as it is, whichever comes first.
    private static String withCommand(String text, String version) {
        MatchResult chosen = null;
        List<MatchResult> older = new ArrayList<>();
        for (String field : List.of("devDependencies", "dependencies")) {
            int[] span = objectOfKey(text, field);
            if (span.length == 0) {
                continue;
            }
            Matcher found = CLI_VERSION.matcher(text).region(span[0], span[1]);
            while (found.find()) {
                if (preferred(chosen, found)) {
                    chosen = found.toMatchResult();
                }
                if (found.group(1).startsWith(LEGACY_CLI_KEY)) {
                    older.add(found.toMatchResult());
                }
            }
        }
        if (chosen == null) {
            return text;
        }
        if (!chosen.group(1).startsWith(LEGACY_CLI_KEY)) {
            return withRenamedReferences(text.substring(0, chosen.start(2)) + version + text.substring(chosen.end(2)), version, false);
        }
        // from the last, so that the offsets of those before it stand
        older.sort(Comparator.comparingInt((MatchResult entry) -> entry.start(1)).reversed());
        String aligned = text;
        for (MatchResult entry : older) {
            String renamed = CLI_KEY + entry.group(1).substring(LEGACY_CLI_KEY.length());
            aligned = aligned.substring(0, entry.start(1)) + renamed + version + aligned.substring(entry.end(2));
        }
        return withRenamedReferences(aligned, version, true);
    }

    // Whether a dependency on the command found is the one to align rather than the one chosen so far: where none is
    // chosen yet, or where it is under the name the command has now and the one chosen is not
    private static boolean preferred(MatchResult chosen, Matcher found) {
        return chosen == null || !chosen.group(1).startsWith(CLI_KEY) && found.group(1).startsWith(CLI_KEY);
    }

    // The text with what refers in overrides to the version of the command under its older name, at any depth,
    // referring to it under the name it was renamed to: npm resolves "$@micronaut/cli" to the version the project
    // depends on under that name, and with none it cannot apply the override. And an override of the command itself,
    // a key of the overrides object under the older name, is renamed with the dependency, so that what it says of the
    // command and of what the command depends on still applies; one the overrides have under both names stays as it
    // is. A key below another package's stays: it is of what that package depends on. What such a renamed override
    // gives the command itself, as its value or as the "." of its object, with a version range or without, is the
    // version the project depended on, which npm requires an override of a direct dependency to be: a version written
    // out is replaced by the reference to the dependency, which then follows its new version, as it is in an override
    // the project has of the command under the name it depends on it by. An override whose key selects versions the
    // version given is not in is of what other packages depend on, and what it gives stays. Without renaming, where
    // the project depended on the command by the name it has now, nothing is renamed and only that is aligned.
    private static String withRenamedReferences(String text, String version, boolean renaming) {
        int[] span = objectOfKey(text, "overrides");
        if (span.length == 0) {
            return text;
        }
        OverridesRewrite rewrite = new OverridesRewrite(version, renaming,
            !overridesTheCommand(text.substring(span[0], span[1]), decoded(CLI_KEY)));
        StringBuilder out = new StringBuilder(text.substring(0, span[0]));
        int at = span[0];
        while (at < span[1]) {
            char c = text.charAt(at);
            int end = c == '"' ? stringEnd(text, at) : -1;
            if (end < 0 || end >= span[1]) {
                rewrite.punctuation(c);
                out.append(c);
                at++;
            } else {
                int next = skipWhitespace(text, end + 1);
                boolean value = next >= text.length() || text.charAt(next) != ':';
                out.append(rewrite.token(text.substring(at, end + 1), value));
                at = end + 1;
            }
        }
        return out.append(text.substring(span[1])).toString();
    }

    // Whether a key of overrides is one of the package named, with or without the versions it selects
    private static boolean overrideKeyOf(String key, String name) {
        return key != null && (key.equals(name) || key.startsWith(name + "@"));
    }

    // Whether what follows the name of a package in a key of overrides selects the version given: nothing, or "@"
    // and a range it is in: "@*" selects a prerelease too, and another range, "@x" among them, one only where it
    // names a prerelease of its version, as npm reads it. A range npm does not read, or a version that is none, is taken to select it, as
    // npm then requires the override to agree with the dependency.
    private static boolean selects(String selector, String version) {
        if (selector.isEmpty()) {
            return true;
        }
        String range = selector.substring(1).strip();
        if (range.isEmpty() || range.equals("*")) {
            // any version, a prerelease too, as npm reads a key that ends with "@": it reads "x" as another range
            return true;
        }
        return NpmRange.parse(range).flatMap(versions -> versions.includes(version)).orElse(true);
    }

    // Whether an overrides object has a key of its own for the package named, with or without a version; an object
    // that cannot be read is taken to have one, so that nothing of it is renamed
    private static boolean overridesTheCommand(String overrides, String name) {
        try {
            return !(Json.parse(overrides) instanceof Map<?, ?> keys)
                || keys.keySet().stream().anyMatch(key -> key instanceof String selector && (selector.equals(name) || selector.startsWith(name + "@")));
        } catch (IllegalArgumentException _) {
            return true;
        }
    }

    // What a string of JSON, quotes included, holds once its escapes are read; null where it is no string
    private static String decoded(String token) {
        try {
            return Json.parse(token) instanceof String string ? string : null;
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    // Whether a package.json names a Micronaut Core newer than the one given, which it keeps
    private static boolean keepsItsCore(String description, String core) {
        int[] micronaut = core == null ? NO_SPAN : objectOfKey(description, "micronaut");
        if (micronaut.length == 0) {
            return false;
        }
        Matcher written = CORE_VERSION.matcher(description.substring(micronaut[0], micronaut[1]));
        return written.find() && older(core, written.group(2));
    }

    // The package.json with the TypeScript compiler that an object of its dependencies names pinned to the release
    // given, where it names one, and each package of the compiler's executable it names too, which is what runs
    private static String withCompiler(String description, String key, String typescript) {
        int[] dependencies = typescript == null ? NO_SPAN : objectOfKey(description, key);
        if (dependencies.length == 0) {
            return description;
        }
        String block = description.substring(dependencies[0], dependencies[1]);
        String pinned = PLATFORM_COMPILER_VERSION.matcher(withVersion(block, TYPESCRIPT_VERSION, typescript))
            .replaceAll(found -> Matcher.quoteReplacement(found.group(1) + typescript + found.group(3)));
        return pinned.equals(block) ? description : description.substring(0, dependencies[0]) + pinned + description.substring(dependencies[1]);
    }

    // The text with the version the pattern finds first replaced, where the pattern finds one
    private static String withVersion(String text, Pattern pattern, String version) {
        Matcher found = pattern.matcher(text);
        return found.find() ? text.substring(0, found.start(2)) + version + text.substring(found.end(2)) : text;
    }

    // The text with the version the pattern finds first replaced, where it is older than the given one
    private static String withNewerVersion(String text, Pattern pattern, String version) {
        if (version == null) {
            return text;
        }
        Matcher found = pattern.matcher(text);
        return found.find() && older(found.group(2), version) ? text.substring(0, found.start(2)) + version + text.substring(found.end(2)) : text;
    }

    // The offsets of the object that is the value of a key of the top-level object of a JSON text, from its '{' to
    // past its '}': none where the text is no object, or has no such key with an object for its value. What is in a
    // string, a key or a value, is no key and no brace.
    static int[] objectOfKey(String json, String key) {
        int at = skipWhitespace(json, 0);
        if (at >= json.length() || json.charAt(at) != '{') {
            return NO_SPAN;
        }
        at++;
        int depth = 1;
        while (at < json.length() && depth > 0) {
            char c = json.charAt(at);
            if (c != '"') {
                depth += depthChange(c);
                at++;
                continue;
            }
            int end = stringEnd(json, at);
            if (end < 0) {
                return NO_SPAN;
            }
            int[] value = keyValueAtTopLevel(json, at, end, key, depth);
            if (value.length > 0) {
                return value;
            }
            at = end + 1;
        }
        return NO_SPAN;
    }

    // The offsets of the object that is the value of a key, where the string between two quotes is the key asked for
    // and is one of the top-level object
    private static int[] keyValueAtTopLevel(String json, int open, int close, String key, int depth) {
        return depth == 1 ? valueOfKey(json, open, close, key) : NO_SPAN;
    }

    // The offsets of the object that is the value of the string between two quotes, where the string is the key
    // asked for and its value is an object
    private static int[] valueOfKey(String json, int open, int close, String key) {
        if (!key.equals(json.substring(open + 1, close))) {
            return NO_SPAN;
        }
        int colon = skipWhitespace(json, close + 1);
        if (colon >= json.length() || json.charAt(colon) != ':') {
            return NO_SPAN;
        }
        int value = skipWhitespace(json, colon + 1);
        if (value >= json.length() || json.charAt(value) != '{') {
            return NO_SPAN;
        }
        int end = matchingBrace(json, value);
        return end < 0 ? NO_SPAN : new int[] {value, end + 1};
    }

    private static int depthChange(char c) {
        if (c == '{') {
            return 1;
        }
        return c == '}' ? -1 : 0;
    }

    private static int skipWhitespace(String json, int from) {
        int at = from;
        while (at < json.length() && Character.isWhitespace(json.charAt(at))) {
            at++;
        }
        return at;
    }

    // The offset of the quote that closes the string a quote opens, or -1 where none does
    private static int stringEnd(String json, int openQuote) {
        int at = openQuote + 1;
        while (at < json.length()) {
            char c = json.charAt(at);
            if (c == '"') {
                return at;
            }
            // an escaped character is skipped with its backslash
            at += c == '\\' ? 2 : 1;
        }
        return -1;
    }

    // The offset of the brace that closes the object a brace opens, or -1 where none does
    private static int matchingBrace(String json, int openBrace) {
        int depth = 0;
        int at = openBrace;
        while (at < json.length()) {
            char c = json.charAt(at);
            if (c == '"') {
                int end = stringEnd(json, at);
                if (end < 0) {
                    return -1;
                }
                at = end;
            } else {
                depth += depthChange(c);
                if (depth == 0) {
                    return at;
                }
            }
            at++;
        }
        return -1;
    }

    /**
     * Whether {@code version} precedes {@code than} according to semantic versioning rules.
     * Non-version strings or version ranges are never treated as older.
     *
     * @param version the existing version
     * @param than    the candidate version
     * @return whether {@code version} is strictly older than {@code than}
     */
    static boolean older(String version, String than) {
        SemVer left = SemVer.tryParse(version);
        SemVer right = SemVer.tryParse(than);
        return left != null && right != null && left.compareTo(right) < 0;
    }

    static String toNpmPackageName(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    static String toApplicationName(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-");
    }

    private static String indentBlock(String text, String indent) {
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (!line.isEmpty()) {
                out.append(indent).append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static void deleteRecursivelyQuietly(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(CreateCommand::deleteQuietly);
        } catch (IOException e) {
            // what cannot be listed is left: the error the creation ended with is the one that is reported
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            // a file that cannot be deleted is left: the error the creation ended with is the one that is reported
        }
    }

    // The version of the npm package this command was installed with. What npm installs is the native executable of
    // the package of its platform, in that package's bin directory, which is the process itself: the npm package of
    // the command starts no JVM. A command run on a JVM, as in its own build, is installed by no package and has
    // no version of one.
    private static Optional<String> ownVersion() {
        return ProcessHandle.current().info().command().flatMap(executable -> packageVersion(Path.of(executable)));
    }

    /**
     * @param executable an executable
     * @return the version of the npm package whose bin directory the executable is in, where it is in one
     */
    static Optional<String> packageVersion(Path executable) {
        Path bin = executable.toAbsolutePath().normalize().getParent();
        Path description = bin == null || bin.getParent() == null ? null : bin.getParent().resolve("package.json");
        if (description == null || !Files.isRegularFile(description)) {
            return Optional.empty();
        }
        try {
            Matcher version = PACKAGE_VERSION.matcher(Files.readString(description, StandardCharsets.UTF_8));
            return version.find() ? Optional.of(version.group(1)) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * Semantic version comparator enforcing {@code SNAPSHOT < M < RC < release} and rejecting version ranges.
     *
     * @param major      major version number
     * @param minor      minor version number
     * @param patch      patch version number
     * @param prerelease prerelease suffix, or null for a release version
     */
    record SemVer(int major, int minor, int patch, String prerelease) implements Comparable<SemVer> {

        static SemVer parse(String raw) {
            SemVer parsed = tryParse(raw);
            if (parsed == null) {
                throw new IllegalArgumentException("Invalid semantic version: '" + raw + "'");
            }
            return parsed;
        }

        static SemVer tryParse(String raw) {
            if (raw == null) {
                return null;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || containsRangeSyntax(trimmed)) {
                return null;
            }
            Matcher matcher = SEMVER.matcher(trimmed);
            if (!matcher.matches()) {
                return null;
            }
            try {
                int major = Integer.parseInt(matcher.group(1));
                int minor = Integer.parseInt(matcher.group(2));
                int patch = Integer.parseInt(matcher.group(3));
                return new SemVer(major, minor, patch, matcher.group(4));
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private static boolean containsRangeSyntax(String value) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '*' || c == '^' || c == '~' || c == '<' || c == '>' || c == '='
                    || c == '[' || c == ']' || c == '(' || c == ')' || c == ',' || Character.isWhitespace(c)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public int compareTo(SemVer other) {
            int cmp = Integer.compare(major, other.major);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(minor, other.minor);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(patch, other.patch);
            if (cmp != 0) {
                return cmp;
            }
            if (prerelease == null && other.prerelease == null) {
                return 0;
            }
            if (prerelease == null) {
                return 1;
            }
            if (other.prerelease == null) {
                return -1;
            }
            String[] leftParts = prerelease.split("\\.");
            String[] rightParts = other.prerelease.split("\\.");
            int limit = Math.min(leftParts.length, rightParts.length);
            for (int i = 0; i < limit; i++) {
                cmp = comparePrereleaseIdentifier(leftParts[i], rightParts[i]);
                if (cmp != 0) {
                    return cmp;
                }
            }
            return Integer.compare(leftParts.length, rightParts.length);
        }

        private static int comparePrereleaseIdentifier(String left, String right) {
            if (left.equals(right)) {
                return 0;
            }
            int leftRank = milestoneRank(left);
            int rightRank = milestoneRank(right);
            if (leftRank != rightRank) {
                return Integer.compare(leftRank, rightRank);
            }
            if (leftRank == 1 || leftRank == 2) {
                return compareDigits(milestoneNumber(left), milestoneNumber(right));
            }
            boolean leftNumeric = isDigits(left);
            boolean rightNumeric = isDigits(right);
            if (leftNumeric && rightNumeric) {
                return compareDigits(left, right);
            }
            if (leftNumeric != rightNumeric) {
                return leftNumeric ? -1 : 1;
            }
            return left.compareTo(right);
        }

        private static int milestoneRank(String id) {
            if ("SNAPSHOT".equalsIgnoreCase(id)) {
                return 0;
            }
            Matcher matcher = MILESTONE_OR_RC.matcher(id.toUpperCase(Locale.ROOT));
            if (matcher.matches()) {
                return "M".equals(matcher.group(1)) ? 1 : 2;
            }
            return 3;
        }

        // the number of a milestone or a release candidate, as its digits: none is 0
        private static String milestoneNumber(String id) {
            Matcher matcher = MILESTONE_OR_RC.matcher(id.toUpperCase(Locale.ROOT));
            return matcher.matches() && !matcher.group(2).isEmpty() ? matcher.group(2) : "0";
        }

        // Two numbers by their digits, which may be more than any int or long holds: a prerelease's numeric
        // identifier has no bound. Without their leading zeros, the longer is the larger, and of one length the
        // later in the order of the digits.
        private static int compareDigits(String left, String right) {
            String l = withoutLeadingZeros(left);
            String r = withoutLeadingZeros(right);
            return l.length() != r.length() ? Integer.compare(l.length(), r.length()) : l.compareTo(r);
        }

        private static String withoutLeadingZeros(String digits) {
            int first = 0;
            while (first < digits.length() - 1 && digits.charAt(first) == '0') {
                first++;
            }
            return digits.substring(first);
        }

        private static boolean isDigits(String value) {
            if (value.isEmpty()) {
                return false;
            }
            for (int i = 0; i < value.length(); i++) {
                if (!Character.isDigit(value.charAt(i))) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * What was asked for.
     *
     * @param name         the name of the project, which is the name of its directory
     * @param parent       the directory the project is created in: --project-dir, or the working directory
     * @param features     the features
     * @param listFeatures whether the features are to be listed, and no project created
     * @param help         whether the usage is asked for
     */
    record Request(String name, Path parent, List<String> features, boolean listFeatures, boolean help) {

        /**
         * @return the directory of the project
         */
        Path directory() {
            return directoryIn(Path.of(""));
        }

        /**
         * @param workingDirectory the directory the command runs in
         * @return the directory the project is created in, which --project-dir names from the working directory
         */
        Path parentIn(Path workingDirectory) {
            return workingDirectory.resolve(parent);
        }

        /**
         * @param workingDirectory the directory the command runs in
         * @return the directory of the project
         */
        Path directoryIn(Path workingDirectory) {
            return parentIn(workingDirectory).resolve(name).toAbsolutePath().normalize();
        }

        static Request parse(List<String> args) {
            Arguments arguments = new Arguments();
            int at = 0;
            while (at < args.size()) {
                at = arguments.read(args, at);
            }
            return arguments.request();
        }
    }

    /**
     * The arguments read so far.
     */
    private static final class Arguments {
        private final List<String> features = new ArrayList<>();
        private Path parent = Path.of("");
        private String name;
        private boolean list;
        private boolean help;
        private boolean minimal;

        // Reads the argument at an index, and returns the index of the one after it and what it takes
        int read(List<String> args, int at) {
            String argument = args.get(at);
            switch (argument) {
                case "--features", "-f" -> {
                    if (at + 1 >= args.size()) {
                        throw new IllegalArgumentException(argument + " takes the features, separated by commas");
                    }
                    addFeatures(args.get(at + 1));
                    return at + 2;
                }
                case "--project-dir" -> {
                    if (at + 1 >= args.size()) {
                        throw new IllegalArgumentException(argument + " takes the directory the project is created in");
                    }
                    parent = Path.of(args.get(at + 1));
                    return at + 2;
                }
                case "--minimal" -> minimal = true;
                case "--list-features" -> list = true;
                case "-h", "--help" -> help = true;
                default -> name(argument);
            }
            return at + 1;
        }

        private void addFeatures(String value) {
            for (String feature : value.split(",")) {
                if (!feature.isBlank()) {
                    String named = feature.strip();
                    if (!FEATURE.matcher(named).matches()) {
                        throw new IllegalArgumentException("A feature is named with letters, digits, dots, colons, dashes and underscores: " + named);
                    }
                    features.add(named);
                }
            }
        }

        private void name(String argument) {
            if (argument.startsWith("-") || name != null) {
                throw new IllegalArgumentException("Unknown argument: " + argument);
            }
            // the name becomes a directory and the name of an npm package
            if (!argument.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || argument.contains("..")) {
                throw new IllegalArgumentException("A project is named with letters, digits, dots, dashes and underscores: " + argument);
            }
            name = argument;
        }

        Request request() {
            if (minimal && !features.contains(MINIMAL)) {
                features.add(MINIMAL);
            }
            if (name == null && !list && !help) {
                throw new IllegalArgumentException("No name for the project");
            }
            return new Request(name, parent, List.copyOf(features), list, help);
        }
    }

    // Where a walk through the overrides object of withRenamedReferences is, and what it writes for each string of it
    private static final class OverridesRewrite {
        private final String version;
        private final boolean renaming;
        private final boolean renameKeys;
        private final String legacyName = decoded(LEGACY_CLI_KEY);
        private final String name = decoded(CLI_KEY);
        private int depth;
        // where the value that follows is what a renamed override gives the command itself
        private boolean ofTheCommand;
        // the depth of the object of a renamed override of the command, or 0 outside of one
        private int commandObject;

        OverridesRewrite(String version, boolean renaming, boolean renameKeys) {
            this.version = version;
            this.renaming = renaming;
            this.renameKeys = renameKeys;
        }

        // A character outside of a string: what follows a key of the command is its value no longer once anything
        // else comes, and an object that follows it is the command's own
        void punctuation(char c) {
            depth += depthChange(c);
            if (ofTheCommand && c == '{') {
                commandObject = depth;
                ofTheCommand = false;
            } else if (ofTheCommand && !Character.isWhitespace(c) && c != ':') {
                ofTheCommand = false;
            }
            if (depth < commandObject) {
                commandObject = 0;
            }
        }

        // What to write for a string, quotes included, a value or a key
        String token(String token, boolean value) {
            String decoded = decoded(token);
            if (!value && renaming && renameKeys && depth == 1 && overrideKeyOf(decoded, legacyName)) {
                ofTheCommand = selects(decoded.substring(legacyName.length()), version);
                return Json.write(name + decoded.substring(legacyName.length())).strip();
            }
            boolean reference = value && (renaming && LEGACY_CLI_REFERENCE.equals(decoded)
                || ofTheCommand && decoded != null && !decoded.startsWith("$"));
            ofTheCommand = !value && (depth == 1 && overrideKeyOf(decoded, name) && selects(decoded.substring(name.length()), version)
                || commandObject > 0 && depth == commandObject && ".".equals(decoded));
            return reference ? CLI_REFERENCE : token;
        }
    }
}
