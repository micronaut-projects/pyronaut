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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Creates a project. When {@value #LAUNCH} names a Micronaut Launch CLI that supports TypeScript, it delegates to
 * Launch and aligns the generated {@code package.json} versions with this command. When {@value #LAUNCH} is unset,
 * it generates an offline starter application targeting Micronaut {@value CommandVersions#CORE}.
 */
final class CreateCommand {

    static final String LAUNCH = "MICRONAUT_LAUNCH";
    // the feature of Launch that writes one source file, and no tests
    static final String MINIMAL = "typescript-minimal";

    private static final int LAUNCH_TIMEOUT_MINUTES = 5;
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
    private static final List<String> TYPESCRIPT = List.of("--lang", "typescript", "--build", "npm", "--test", "vitest");
    private static final Pattern CLI_VERSION = Pattern.compile("(\"@micronaut(?:-projects)?/cli\"\\s*:\\s*\")([^\"]*)(\")");
    private static final String CLI_KEY = "\"@micronaut-projects/cli\"";
    private static final String LEGACY_CLI_KEY = "\"@micronaut/cli\"";
    private static final Pattern CORE_VERSION = Pattern.compile("(\"core\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern PLATFORM_VERSION = Pattern.compile("(\"platform\"\\s*:\\s*\")([^\"]*)(\")");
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
            return runWithLaunch(launch, request, workingDirectory);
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
        createOfflineStarter(directory, request);
        AgentsFile.write(directory, request.features().contains(MINIMAL));
        printNextSteps(workingDirectory, directory, request.features().contains(MINIMAL));
        return 0;
    }

    private static int runWithLaunch(String launch, Request request, Path workingDirectory) throws IOException, InterruptedException {
        List<String> command = launchCommand(launch);
        if (request.listFeatures()) {
            command.add("--list-features");
            command.addAll(TYPESCRIPT);
            return runSubprocess(command, request.parentIn(workingDirectory));
        }
        Path directory = request.directoryIn(workingDirectory);
        if (Files.exists(directory)) {
            System.err.println(ERROR_PREFIX + directory + " is there already");
            return 2;
        }
        command.add(request.name());
        command.addAll(TYPESCRIPT);
        if (!request.features().isEmpty()) {
            command.add("--features");
            command.add(String.join(",", request.features()));
        }
        int status = runSubprocess(command, request.parentIn(workingDirectory));
        if (status != 0) {
            return status;
        }
        Path description = directory.resolve(Project.FILE_NAME);
        if (!Files.isRegularFile(description)) {
            System.err.println(ERROR_PREFIX + "Micronaut Launch wrote no " + Project.FILE_NAME + " in " + directory);
            return 1;
        }
        String written = Files.readString(description, StandardCharsets.UTF_8);
        String aligned = align(written, ownVersion().orElse(null), CommandVersions.CORE, CommandVersions.PLATFORM);
        if (!aligned.equals(written)) {
            Files.writeString(description, aligned, StandardCharsets.UTF_8);
        }
        // what a coding agent has to know of such a project, unless Launch wrote the file itself
        AgentsFile.write(directory, request.features().contains(MINIMAL));
        printNextSteps(workingDirectory, directory, request.features().contains(MINIMAL));
        return 0;
    }

    // The command line of Launch's create-app: a script on Windows is run by its shell
    private static List<String> launchCommand(String launch) {
        List<String> command = new ArrayList<>();
        String lowerCase = launch.toLowerCase(Locale.ROOT);
        if (isWindows() && (lowerCase.endsWith(".bat") || lowerCase.endsWith(".cmd"))) {
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add(launch);
        command.add("create-app");
        return command;
    }

    private static int runSubprocess(List<String> command, Path parent) throws IOException, InterruptedException {
        // Launch writes the project in the directory it runs in
        Files.createDirectories(parent);
        Process process = new ProcessBuilder(command)
            .directory(parent.toAbsolutePath().toFile())
            .inheritIO()
            .start();
        if (!process.waitFor(LAUNCH_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            System.err.println(ERROR_PREFIX + "Micronaut Launch timed out after " + LAUNCH_TIMEOUT_MINUTES + " minutes");
            return 1;
        }
        return process.exitValue();
    }

    static void createOfflineStarter(Path directory, Request request) throws IOException {
        boolean minimal = request.features().contains(MINIMAL);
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
                "typescript": "7.1.0-beta"
            """.formatted(escapeJson(cliVersion))
            : """
                "@micronaut-projects/cli": "%s",
                "typescript": "7.1.0-beta",
                "vitest": "5.1.0"
            """.formatted(escapeJson(cliVersion));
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
                "platform": "%s",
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
        String aligned = command == null ? description : withCommand(description, command);
        int[] micronaut = objectOfKey(aligned, "micronaut");
        if (micronaut.length == 0) {
            return aligned;
        }
        String block = aligned.substring(micronaut[0], micronaut[1]);
        String updated = withNewerVersion(withNewerVersion(block, CORE_VERSION, core), PLATFORM_VERSION, platform);
        return updated.equals(block) ? aligned : aligned.substring(0, micronaut[0]) + updated + aligned.substring(micronaut[1]);
    }

    // The text with the version of the command replaced on @micronaut-projects/cli, the package npm publishes it
    // under, where the project depends on it: in its dependencies or its devDependencies, and not where overrides or
    // another field names it, as "$@micronaut-projects/cli" in overrides refers to the version the project depends on.
    // A text that names only the package npm published the command under before has that one renamed, so that npm
    // finds the version; one that names both keeps the older package as it is, whichever comes first.
    private static String withCommand(String text, String version) {
        java.util.regex.MatchResult chosen = null;
        for (String field : List.of("devDependencies", "dependencies")) {
            int[] span = objectOfKey(text, field);
            if (span.length == 0) {
                continue;
            }
            Matcher found = CLI_VERSION.matcher(text).region(span[0], span[1]);
            while (found.find()) {
                if (chosen == null || !chosen.group(1).startsWith(CLI_KEY) && found.group(1).startsWith(CLI_KEY)) {
                    chosen = found.toMatchResult();
                }
            }
        }
        if (chosen == null) {
            return text;
        }
        String entry = chosen.group(1);
        if (entry.startsWith(LEGACY_CLI_KEY)) {
            entry = CLI_KEY + entry.substring(LEGACY_CLI_KEY.length());
        }
        return text.substring(0, chosen.start(1)) + entry + version + text.substring(chosen.end(2));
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
            if (c == '"') {
                int end = stringEnd(json, at);
                if (end < 0) {
                    return NO_SPAN;
                }
                int[] value = depth == 1 ? valueOfKey(json, at, end, key) : NO_SPAN;
                if (value.length > 0) {
                    return value;
                }
                at = end + 1;
            } else {
                depth += depthChange(c);
                at++;
            }
        }
        return NO_SPAN;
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

    private static boolean isWindows() {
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

    // The version of the npm package this command was installed with: the executable is in its bin directory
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
                return Integer.compare(milestoneNumber(left), milestoneNumber(right));
            }
            boolean leftNumeric = isDigits(left);
            boolean rightNumeric = isDigits(right);
            if (leftNumeric && rightNumeric) {
                return Integer.compare(Integer.parseInt(left), Integer.parseInt(right));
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

        private static int milestoneNumber(String id) {
            Matcher matcher = MILESTONE_OR_RC.matcher(id.toUpperCase(Locale.ROOT));
            if (matcher.matches() && !matcher.group(2).isEmpty()) {
                return Integer.parseInt(matcher.group(2));
            }
            return 0;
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
                    features.add(feature.strip());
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
}
