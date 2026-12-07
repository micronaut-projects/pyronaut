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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Command-line option parsing for {@link MicronautMain}, plus normalization of global options like {@code --project-dir}
 * appearing before subcommands and quote-aware environment option splitting.
 *
 * @param command              the command
 * @param projectDirectory     the directory of the project
 * @param localRepository      the local Maven repository, or {@code null} for the default
 * @param offline              whether to resolve from the local repository alone
 * @param update               whether to resolve again and write the lock anew
 * @param locked               whether every artifact must already be in the lock
 * @param watch                whether tests run again after each edit
 * @param timings              whether to print step durations
 * @param format               packaging format override, or {@code null} for project configuration
 * @param inspect              debugger port, or {@code null} for none
 * @param inspectSuspend       whether JavaScript execution waits for the debugger
 * @param selected             test file, directory, or pattern filters
 * @param testName             regex selecting tests by name, or {@code null}
 * @param coverage             whether to collect LCOV line coverage
 * @param all                  whether every test runs on change under {@code --watch}
 * @param applicationArguments arguments forwarded after {@code --}
 */
record CliOptions(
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

    static final List<String> FORMATS = List.of(ProjectModel.PackagingFormat.FAT_JAR.value(), BuildCommand.LIBRARY_FORMAT, BuildCommand.DOCKER_JVM_FORMAT,
        BuildCommand.NATIVE_FORMAT);
    private static final Set<String> SUBCOMMANDS = Set.of("create", "generate", "g", "add", "info", "version", "--version", "-V", "upgrade");
    private static final int MAX_PORT = 65_535;

    static CliOptions parse(String[] args) {
        String command = null;
        Path projectDirectory = Path.of("");
        Path localRepository = null;
        boolean offline = false;
        boolean update = false;
        boolean locked = false;
        boolean watch = false;
        boolean timings = false;
        boolean help = false;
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
                case "-h", "--help" -> help = true;
                default -> {
                    if (isInspect(argument)) {
                        inspect = parseInspectPort(argument);
                        inspectSuspend = argument.startsWith("--inspect-brk");
                    } else if (!argument.startsWith("-") && "test".equals(command)) {
                        selected.add(argument);
                    } else if (argument.startsWith("-") || command != null) {
                        throw new IllegalArgumentException("Unknown argument: " + argument);
                    } else {
                        command = argument;
                    }
                }
            }
        }
        if (help) {
            return new CliOptions("help", projectDirectory, localRepository, offline, update, locked, watch, timings, format,
                inspect, inspectSuspend, List.copyOf(selected), testName, coverage, all, List.copyOf(applicationArguments));
        }
        check(command, update && locked, format, testName);
        checkTests(command, coverage, all, watch);
        return new CliOptions(command, projectDirectory, localRepository, offline, update, locked, watch, timings, format,
            inspect, inspectSuspend, List.copyOf(selected), testName, coverage, all, List.copyOf(applicationArguments));
    }

    private static boolean isInspect(String argument) {
        return argument.equals("--inspect") || argument.equals("--inspect-brk") || argument.startsWith("--inspect=") || argument.startsWith("--inspect-brk=");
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

    /**
     * Rewrites {@code --project-dir <dir> <subcommand> ...} into {@code [<subcommand>, ..., --project-dir, <dir>]}
     * when {@code <subcommand>} is handled by a standalone command class, or returns {@code null} if the invocation
     * targets a main lifecycle command ({@code sync}, {@code build}, {@code run}, {@code dev}, {@code test}, {@code clean}).
     *
     * @param args raw CLI arguments
     * @return normalized subcommand arguments starting with the subcommand name, or {@code null}
     */
    static List<String> normalizeSubcommand(String[] args) {
        if (args.length == 0) {
            return null;
        }
        String projectDir = null;
        int cmdIndex = -1;
        List<String> prefixExtras = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--project-dir")) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("--project-dir needs a value");
                }
                projectDir = args[++i];
            } else if (arg.startsWith("--project-dir=")) {
                projectDir = arg.substring("--project-dir=".length());
            } else if (SUBCOMMANDS.contains(arg)) {
                cmdIndex = i;
                break;
            } else if (arg.startsWith("-")) {
                prefixExtras.add(arg);
            } else {
                return null;
            }
        }
        if (cmdIndex < 0) {
            return null;
        }
        if (!prefixExtras.isEmpty()) {
            return null;
        }
        String subcommand = args[cmdIndex];
        List<String> normalized = new ArrayList<>();
        normalized.add(subcommand);
        for (int i = cmdIndex + 1; i < args.length; i++) {
            normalized.add(args[i]);
        }
        if (projectDir != null) {
            // create takes it as the directory the project is created in, apart from the name of the project
            if (!subcommand.equals("version") && !subcommand.equals("--version") && !subcommand.equals("-V")) {
                normalized.add("--project-dir");
                normalized.add(projectDir);
            }
        }
        return normalized;
    }

    private static boolean isEscaped(char next) {
        return Character.isWhitespace(next) || next == '"' || next == '\'' || next == '\\';
    }

    /**
     * Splits an environment variable such as {@code MICRONAUT_JVM_OPTIONS} respecting single/double quotes and
     * backslash escapes instead of splitting blindly on whitespace.
     *
     * @param text raw option string (may be {@code null} or blank)
     * @return parsed option tokens
     */
    static List<String> splitShellArgs(String text) {
        List<String> args = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return args;
        }
        StringBuilder current = new StringBuilder();
        boolean inToken = false;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else if (quote == '"' && c == '\\' && i + 1 < text.length()) {
                    char next = text.charAt(i + 1);
                    if (next == '"' || next == '\\') {
                        current.append(next);
                        i++;
                    } else {
                        current.append(c);
                    }
                } else {
                    current.append(c);
                }
                inToken = true;
            } else if (c == '"' || c == '\'') {
                quote = c;
                inToken = true;
            } else if (c == '\\' && i + 1 < text.length() && isEscaped(text.charAt(i + 1))) {
                // a backslash escapes a space, a quote or itself; before anything else it is a backslash, as in
                // C:\work\app on Windows
                current.append(text.charAt(++i));
                inToken = true;
            } else if (Character.isWhitespace(c)) {
                if (inToken) {
                    args.add(current.toString());
                    current.setLength(0);
                    inToken = false;
                }
            } else {
                current.append(c);
                inToken = true;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("Unterminated quote in JVM options: " + text);
        }
        if (inToken) {
            args.add(current.toString());
        }
        return args;
    }

    private static int parseInspectPort(String argument) {
        int named = argument.indexOf('=');
        if (named < 0) {
            return Packaging.INSPECT_PORT;
        }
        int port;
        try {
            port = Integer.parseInt(argument.substring(named + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(argument.substring(0, named) + " takes a port: " + argument);
        }
        if (port < 1 || port > MAX_PORT) {
            throw new IllegalArgumentException(argument.substring(0, named) + " port must be between 1 and " + MAX_PORT + ": " + port);
        }
        return port;
    }

    private static String value(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException(option + " needs a value");
        }
        return args[index];
    }
}
