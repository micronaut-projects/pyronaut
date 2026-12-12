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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What the command writes beside the jar of an application: the file a container image is built from, the command
 * line of {@code native-image}, the logging configuration of a project that has none, and the configuration a
 * debugger of VS Code attaches with.
 */
final class Packaging {

    /** The flags the JVM is started with for an application: what GraalJS and Netty ask of a JDK 25. */
    static final List<String> JVM_FLAGS = List.of("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow");

    /** The port a debugger attaches at, where none is named: the one Node.js has. */
    static final int INSPECT_PORT = 9229;

    private Packaging() {
    }

    /**
     * @param baseImage  the image the image is built on: one with a GraalVM JDK, whose compiler compiles the
     *                   JavaScript as it runs
     * @param jar        the name of the jar of the application, which is beside the file
     * @param jvmOptions the options of the JVM the project names
     * @return the text of a Dockerfile that runs the jar
     */
    static String dockerfile(String baseImage, String jar, List<String> jvmOptions) {
        String safeBase = requireNoControlCharacters(baseImage, "baseImage");
        String safeJar = requireNoControlCharacters(jar, "jar");
        if (safeJar.contains("/") || safeJar.contains("\\") || safeJar.contains("..")) {
            throw new IllegalArgumentException("Invalid Dockerfile jar filename: " + safeJar);
        }
        List<String> command = new ArrayList<>(List.of("java"));
        command.addAll(JVM_FLAGS);
        for (String option : jvmOptions) {
            command.add(requireNoControlCharacters(option, "jvmOption"));
        }
        command.addAll(List.of("-jar", "/app/application.jar"));
        StringBuilder entry = new StringBuilder();
        for (String argument : command) {
            entry.append(entry.isEmpty() ? "" : ", ").append('"').append(argument.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return "# Written by micronaut build. The application is the jar beside this file: what it runs with is in it.\n"
            + "FROM " + safeBase + "\n"
            + "WORKDIR /app\n"
            + "COPY --chown=65532:65532 " + safeJar + " /app/application.jar\n"
            // the port the server listens on where the configuration names none
            + "EXPOSE 8080\n"
            + "USER 65532\n"
            + "ENTRYPOINT [" + entry + "]\n";
    }

    private static String requireNoControlCharacters(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Dockerfile " + field + " must not be blank");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Dockerfile " + field + " contains invalid control character");
            }
        }
        return value;
    }

    /**
     * @return the program that builds a container image: what {@code MICRONAUT_CONTAINER_TOOL} names, or else docker
     *     or podman, whichever the path has first; null if it has neither
     */
    static String containerTool() {
        return containerTool(System.getenv("MICRONAUT_CONTAINER_TOOL"), System.getenv("PATH"),
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
    }

    /**
     * @param named   the program the environment names, or null
     * @param path    the directories programs are looked for in, or null
     * @param windows whether a program is found by its extension rather than by whether it can be executed
     * @return the program that builds a container image, or null if there is none
     */
    static String containerTool(String named, String path, boolean windows) {
        if (named != null && !named.isBlank()) {
            return named.strip();
        }
        if (path == null) {
            return null;
        }
        List<String> suffixes = windows ? List.of(".exe", ".cmd", ".bat") : List.of("");
        for (String tool : List.of("docker", "podman")) {
            for (String rawDirectory : path.split(File.pathSeparator)) {
                String found = program(stripQuotes(rawDirectory.trim()), tool, suffixes, windows);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    // The program of a name in a directory, with the first of the suffixes it has, or null
    private static String program(String directory, String tool, List<String> suffixes, boolean windows) {
        if (directory.isBlank()) {
            return null;
        }
        for (String suffix : suffixes) {
            Path candidate = Path.of(directory, tool + suffix);
            if (Files.isRegularFile(candidate) && (windows || Files.isExecutable(candidate))) {
                return candidate.toString();
            }
        }
        return null;
    }

    private static String stripQuotes(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /**
     * @param name    the name of a package
     * @param version its version
     * @return the name a container image of it has where the project names none: the name without its scope, and
     *     the version as its tag
     */
    static String imageName(String name, String version) {
        String plain = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9._-]+", "-")
            .replaceAll("\\.{2,}", "-")
            .replaceAll("_{3,}", "-")
            .replaceAll("-{2,}", "-");
        plain = withoutSeparatorsAtTheEnds(plain);
        if (plain.isEmpty()) {
            plain = "app";
        } else if (plain.length() > 128) {
            plain = withoutSeparatorsAtTheEnds(plain.substring(0, 128));
        }
        String tag = version.replaceAll("[^A-Za-z0-9._-]+", "-")
            .replaceAll("^[._-]+", "");
        if (tag.isEmpty()) {
            tag = "latest";
        } else if (tag.length() > 128) {
            tag = tag.substring(0, 128);
        }
        return plain + ":" + tag;
    }

    // A name without the dots, underscores and hyphens it starts or ends with, read once: a pattern anchored at the
    // end tries again at each separator of a long run that is not at the end
    private static String withoutSeparatorsAtTheEnds(String name) {
        int start = 0;
        int end = name.length();
        while (start < end && isSeparator(name.charAt(start))) {
            start++;
        }
        while (end > start && isSeparator(name.charAt(end - 1))) {
            end--;
        }
        return name.substring(start, end);
    }

    private static boolean isSeparator(char c) {
        return c == '.' || c == '_' || c == '-';
    }

    /**
     * @param nativeImage the {@code native-image} of the GraalVM the application is built with
     * @param classpath   the class path of the application
     * @param mainClass   its main class
     * @param executable  the executable to write
     * @param options     the options of {@code native-image} that follow from the libraries of the application, and
     *                    those the developer names
     * @return the command line that builds the executable
     */
    static List<String> nativeImage(Path nativeImage, List<Path> classpath, String mainClass, Path executable, List<String> options) {
        List<String> command = new ArrayList<>();
        command.add(nativeImage.toString());
        command.addAll(nativeImageArguments(classpath, mainClass, executable, options));
        return command;
    }

    static List<String> nativeImage(Path nativeImage,
                                    List<Path> classpath,
                                    String mainClass,
                                    Path executable,
                                    List<String> options,
                                    Path argsFile) throws IOException {
        List<String> arguments = nativeImageArguments(classpath, mainClass, executable, options);
        StringBuilder content = new StringBuilder();
        for (String argument : arguments) {
            content.append(quoteArgfileEntry(argument)).append(System.lineSeparator());
        }
        if (argsFile.getParent() != null) {
            Files.createDirectories(argsFile.getParent());
        }
        Files.writeString(argsFile, content.toString(), StandardCharsets.UTF_8);
        return List.of(nativeImage.toString(), "@" + argsFile.toAbsolutePath().normalize());
    }

    private static List<String> nativeImageArguments(List<Path> classpath, String mainClass, Path executable, List<String> options) {
        List<String> arguments = new ArrayList<>();
        arguments.addAll(JVM_FLAGS.subList(0, 1));
        arguments.addAll(options);
        arguments.add("-cp");
        arguments.add(String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList()));
        arguments.add("-o");
        arguments.add(executable.toString());
        arguments.add(mainClass);
        return arguments;
    }

    private static String quoteArgfileEntry(String argument) {
        if (argument.isEmpty()) {
            return "\"\"";
        }
        boolean quote = false;
        for (int i = 0; i < argument.length(); i++) {
            char c = argument.charAt(i);
            if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == '\\' || c == '#') {
                quote = true;
                break;
            }
        }
        if (!quote) {
            return argument;
        }
        return "\"" + argument.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * @return a configuration of Logback for an application whose project has none: without one Logback logs
     *     everything, the framework's own lines at their finest level among it. The pattern writes the fields of
     *     a line after its message.
     */
    static String logback() {
        return """
            <configuration>
                <!-- Written by the micronaut command, for a project that has no logging configuration of its own:
                     a logback.xml among the resources of the project takes its place. -->
                <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
                    <encoder>
                        <pattern>%d{HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%replace( %kvp){'^ $', ''}%n</pattern>
                    </encoder>
                </appender>
                <root level="info">
                    <appender-ref ref="STDOUT"/>
                </root>
            </configuration>
            """;
    }

    /**
     * @param port the port the inspector of the application listens on
     * @return the {@code .vscode/launch.json} with which the debugger of VS Code attaches to the application
     */
    static String launchConfiguration(int port) {
        return """
            {
              "version": "0.2.0",
              "configurations": [
                {
                  "name": "Attach to Micronaut",
                  "type": "node",
                  "request": "attach",
                  "address": "127.0.0.1",
                  "port": %d,
                  "restart": true,
                  "skipFiles": ["<node_internals>/**"]
                }
              ]
            }
            """.formatted(port);
    }
}
