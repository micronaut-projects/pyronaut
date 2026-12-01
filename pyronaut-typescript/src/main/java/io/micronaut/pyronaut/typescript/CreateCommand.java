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
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Creates a project. The project is Micronaut Launch's to write, as a project in any other language is: Launch
 * knows the features of Micronaut, the artifacts each of them needs and the configuration it starts with. The
 * command asks it for an application in TypeScript and then names itself, and the Micronaut Core it was built
 * with, in the {@code package.json} that came back.
 *
 * <p>Launch is its command-line tool, {@code mn}, which the environment variable {@value #LAUNCH} names: no
 * release of it creates an application in TypeScript yet, so there is none to fetch.</p>
 */
final class CreateCommand {

    static final String LAUNCH = "MICRONAUT_LAUNCH";
    // the feature of Launch that writes one source file, and no tests
    static final String MINIMAL = "typescript-minimal";

    private static final String USAGE = """
        Usage: micronaut create <name> [--minimal] [--features <feature>,<feature>...]
               micronaut create --list-features

          Creates the project <name> in a directory of that name, with a package.json, a first route
          and a test of it. A feature adds what it needs: the artifacts, and the configuration.

          --features, -f <features>   The features, separated by commas
          --minimal                   One source file with a route, and no tests: for trying it
          --list-features             Lists the features there are
        """;
    private static final List<String> TYPESCRIPT = List.of("--lang", "typescript", "--build", "npm", "--test", "vitest");
    private static final Pattern CLI_VERSION = Pattern.compile("(\"@micronaut-projects/cli\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern CORE_VERSION = Pattern.compile("(\"core\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern PACKAGE_VERSION = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]*)\"");

    private CreateCommand() {
    }

    /**
     * @param args what follows {@code create} on the command line
     * @return the exit status
     */
    static int run(List<String> args) throws IOException, InterruptedException {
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
        String launch = System.getenv(LAUNCH);
        if (launch == null || launch.isBlank()) {
            System.err.println("micronaut: a project is created by Micronaut Launch, and no release of Launch creates one in TypeScript yet. "
                + "Name the mn command of a build that does with " + LAUNCH + ".");
            return 8;
        }
        List<String> command = new ArrayList<>();
        command.add(launch);
        command.add("create-app");
        if (request.listFeatures()) {
            command.add("--list-features");
            command.addAll(TYPESCRIPT);
            return new ProcessBuilder(command).inheritIO().start().waitFor();
        }
        Path directory = Path.of(request.name()).toAbsolutePath().normalize();
        if (Files.exists(directory)) {
            System.err.println("micronaut: " + directory + " is there already");
            return 2;
        }
        command.add(request.name());
        command.addAll(TYPESCRIPT);
        if (!request.features().isEmpty()) {
            command.add("--features");
            command.add(String.join(",", request.features()));
        }
        int status = new ProcessBuilder(command).inheritIO().start().waitFor();
        if (status != 0) {
            return status;
        }
        Path description = directory.resolve(Project.FILE_NAME);
        if (!Files.isRegularFile(description)) {
            System.err.println("micronaut: Micronaut Launch wrote no " + Project.FILE_NAME + " in " + directory);
            return 1;
        }
        String written = Files.readString(description, StandardCharsets.UTF_8);
        String aligned = align(written, ownVersion().orElse(null), CommandVersions.CORE);
        if (!aligned.equals(written)) {
            Files.writeString(description, aligned, StandardCharsets.UTF_8);
        }
        // what a coding agent has to know of such a project, unless Launch wrote the file itself
        AgentsFile.write(directory);
        System.out.println();
        System.out.println("Next:");
        System.out.println("  cd " + Path.of("").toAbsolutePath().relativize(directory));
        System.out.println("  npm install");
        System.out.println("  npm run dev");
        return 0;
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
        String aligned = description;
        if (command != null) {
            Matcher named = CLI_VERSION.matcher(aligned);
            if (named.find()) {
                aligned = aligned.substring(0, named.start(2)) + command + aligned.substring(named.end(2));
            }
        }
        Matcher built = CORE_VERSION.matcher(aligned);
        if (built.find() && older(built.group(2), core)) {
            aligned = aligned.substring(0, built.start(2)) + core + aligned.substring(built.end(2));
        }
        return aligned;
    }

    // Whether a version comes before another: by its numbers, and a snapshot of a version before its release
    static boolean older(String version, String than) {
        int[] one = numbers(version);
        int[] other = numbers(than);
        for (int i = 0; i < 3; i++) {
            if (one[i] != other[i]) {
                return one[i] < other[i];
            }
        }
        return version.contains("-") && !than.contains("-");
    }

    private static int[] numbers(String version) {
        int[] numbers = new int[3];
        String[] parts = version.split("[.-]");
        for (int i = 0; i < 3 && i < parts.length; i++) {
            try {
                numbers[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                break;
            }
        }
        return numbers;
    }

    // The version of the npm package this command was installed with: the executable is in its bin directory
    private static Optional<String> ownVersion() {
        Optional<String> executable = ProcessHandle.current().info().command();
        if (executable.isEmpty()) {
            return Optional.empty();
        }
        Path bin = Path.of(executable.get()).toAbsolutePath().normalize().getParent();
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
     * What was asked for.
     *
     * @param name         the name of the project, which is the name of its directory
     * @param features     the features
     * @param listFeatures whether the features are to be listed, and no project created
     * @param help         whether the usage is asked for
     */
    record Request(String name, List<String> features, boolean listFeatures, boolean help) {

        static Request parse(List<String> args) {
            String name = null;
            List<String> features = new ArrayList<>();
            boolean list = false;
            boolean help = false;
            boolean minimal = false;
            for (int i = 0; i < args.size(); i++) {
                String argument = args.get(i);
                switch (argument) {
                    case "--features", "-f" -> {
                        if (i + 1 >= args.size()) {
                            throw new IllegalArgumentException(argument + " takes the features, separated by commas");
                        }
                        for (String feature : args.get(++i).split(",")) {
                            if (!feature.isBlank()) {
                                features.add(feature.strip());
                            }
                        }
                    }
                    case "--minimal" -> minimal = true;
                    case "--list-features" -> list = true;
                    case "-h", "--help" -> help = true;
                    default -> {
                        if (argument.startsWith("-") || name != null) {
                            throw new IllegalArgumentException("Unknown argument: " + argument);
                        }
                        name = argument;
                    }
                }
            }
            if (minimal && !features.contains(MINIMAL)) {
                features.add(MINIMAL);
            }
            if (name == null && !list && !help) {
                throw new IllegalArgumentException("No name for the project");
            }
            if (name != null && !name.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
                throw new IllegalArgumentException("A project is named with letters, digits, dots, dashes and underscores: " + name);
            }
            return new Request(name, List.copyOf(features), list, help);
        }
    }
}
