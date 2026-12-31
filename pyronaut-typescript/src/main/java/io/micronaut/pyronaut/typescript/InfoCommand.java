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
import io.micronaut.pyronaut.toolchain.JavaToolchain;
import io.micronaut.pyronaut.toolchain.Jdk;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code micronaut --version} and {@code micronaut info}: which command this is, and what it finds on the machine and
 * in the project. It is what a report of a fault starts with, so it resolves nothing, downloads nothing and writes
 * nothing: a project that was never synced is described as far as its files say.
 *
 * <p>The version of the command is the one of the npm package it was installed from, which is the version a
 * {@code package.json} names it by. A command that is run from its build has no such package and says the version of
 * the build.</p>
 */
final class InfoCommand {

    private static final String USAGE = """
        Usage: micronaut info [--project-dir <dir>]
               micronaut --version

          info       Says which command this is, what it finds on the machine (the JDK, Node.js and
                     npm) and what the project is built with: its Micronaut, its compiler, its
                     features, and the version micronaut.lock has for each Java dependency it names.
                     It resolves and downloads nothing.
          --version  Says the version of the command, on one line. Also -V and version.
        """;
    private static final String LOCK_FILE = "micronaut.lock";
    private static final String PROJECT_DIR = "--project-dir";
    private static final String COMMAND_JAR = "micronaut-pyronaut-typescript";
    // an artifact of the lock file: group:artifact:type:version, or with a classifier before the version
    private static final Pattern LOCKED = Pattern.compile("(?m)^coordinates = \"([^:\"]+:[^:\"]+):jar:(?:[^:\"]+:)?([^:\"]+)\"$");
    private static final int LABEL = 22;

    private InfoCommand() {
    }

    /**
     * @param arguments the command line, with the word that chose this command first
     * @return the exit status
     * @throws IOException if a file of the project cannot be read
     * @throws InterruptedException if the command is stopped while it asks a tool for its version
     */
    static int run(List<String> arguments) throws IOException, InterruptedException {
        Installed installed = installed();
        if (!arguments.get(0).equals("info")) {
            System.out.println(versionLine(installed));
            return 0;
        }
        Path directory = Path.of("");
        for (int i = 1; i < arguments.size(); i++) {
            String argument = arguments.get(i);
            if (argument.equals("-h") || argument.equals("--help")) {
                System.out.print(USAGE);
                return 0;
            }
            if (!argument.equals(PROJECT_DIR)) {
                return usageError("unknown argument " + argument);
            }
            if (i + 1 >= arguments.size()) {
                return usageError("missing value for " + PROJECT_DIR);
            }
            directory = Path.of(arguments.get(++i));
        }
        described(installed, directory).forEach(System.out::println);
        return 0;
    }

    private static int usageError(String message) {
        System.err.println("micronaut info: " + message);
        System.err.print(USAGE);
        return 2;
    }

    // What info says: the command, the machine and the project, the tools and the project asked at the same time
    private static List<String> described(Installed installed, Path directory) throws IOException, InterruptedException {
        List<String> lines = new ArrayList<>(command(installed));
        lines.add("");
        try (ExecutorService probes = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Optional<Jdk>> jdk = probes.submit(() -> JavaToolchain.ofThisMachine(line -> { }).find(JavaToolchain.JAVA_VERSION));
            Future<String> node = probes.submit(() -> tool("node", "--version"));
            Future<String> npmVersion = probes.submit(() -> tool(npm(), "--version"));
            Future<List<String>> project = probes.submit(() -> project(directory));
            lines.addAll(machine(jdk.get(), node.get(), npmVersion.get()));
            lines.add("");
            lines.addAll(project.get());
        } catch (ExecutionException e) {
            throw unwrapped(e);
        }
        return lines;
    }

    // What a probe failed with: an IOException or a RuntimeException as it was thrown, and anything else as an
    // IOException
    static IOException unwrapped(ExecutionException e) {
        Throwable cause = e.getCause();
        if (cause instanceof IOException ioe) {
            return ioe;
        }
        if (cause instanceof RuntimeException re) {
            throw re;
        }
        return new IOException("Failed to collect environment info", cause);
    }

    /**
     * @param installed the command as it is installed
     * @return what {@code --version} says: one line, the name and the version
     */
    static String versionLine(Installed installed) {
        return "micronaut " + installed.version();
    }

    /**
     * @return this command as it is installed: beside a native executable, or beside the jars a JVM runs it from
     */
    static Installed installed() {
        boolean executable = System.getProperty("org.graalvm.nativeimage.imagecode") != null;
        Path home = null;
        if (executable) {
            // bin/micronaut of the package for this platform
            Path file = ProcessHandle.current().info().command().map(Path::of).orElse(null);
            home = file == null || file.getParent() == null ? null : file.getParent().getParent();
        } else {
            for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
                Path jar = Path.of(entry).toAbsolutePath();
                if (jar.getFileName() != null && matchesCommandJar(jar.getFileName().toString()) && jar.getParent() != null) {
                    // lib/<the jar> of the same package
                    home = jar.getParent().getParent();
                    break;
                }
            }
        }
        return installed(home, executable);
    }

    private static boolean matchesCommandJar(String fileName) {
        return fileName.endsWith(".jar") && (fileName.equals(COMMAND_JAR + ".jar") || fileName.startsWith(COMMAND_JAR + "-"));
    }

    /**
     * @param home       the directory the command is installed in, or null where it is not known
     * @param executable whether the command is a native executable
     * @return the command as it is installed there: with the version of the npm package the directory is, where it
     *     is one
     */
    static Installed installed(Path home, boolean executable) {
        String version = CommandVersions.COMMAND;
        Path found = null;
        if (home != null) {
            String packaged = packageVersion(home);
            if (packaged != null) {
                version = packaged;
                found = home;
            }
        }
        return new Installed(version, found, executable);
    }

    // The lines about the command itself
    static List<String> command(Installed installed) {
        List<String> lines = new ArrayList<>();
        lines.add(versionLine(installed));
        lines.add(line("build", CommandVersions.COMMAND + (installed.executable() ? ", a native executable" : ", run by Java " + System.getProperty("java.version"))));
        lines.add(line("Micronaut Core", CommandVersions.CORE + ", for a project that names none"));
        lines.add(line("Micronaut Platform", CommandVersions.PLATFORM + ", for a project that names none"));
        if (installed.home() != null) {
            lines.add(line("installed in", installed.home().toString()));
        }
        return lines;
    }

    // The lines about the machine: its system, the JDK the application is built and run with, and Node.js with npm,
    // which install the project and run the tests of its pages
    static List<String> machine(Optional<Jdk> jdk, String node, String npm) {
        List<String> lines = new ArrayList<>();
        lines.add("Machine");
        lines.add(line("system", System.getProperty("os.name") + " " + System.getProperty("os.version") + ", " + System.getProperty("os.arch")));
        lines.add(line("JDK", jdk.map(found -> (found.graalVmVersion() == null ? "Java " + found.javaVersion() : "GraalVM " + found.graalVmVersion() + ", Java " + found.javaVersion())
            + ", in " + found.home()).orElse("none of Java " + JavaToolchain.JAVA_VERSION + " found: JAVA_HOME names none, and the command downloads one when it first needs it")));
        lines.add(line("Node.js", node == null ? "not found on the PATH: the application needs none, npm and the tests of pages do" : node));
        lines.add(line("npm", npm == null ? "not found on the PATH" : npm));
        return lines;
    }

    /**
     * @param directory a directory
     * @return the lines about the project in it, or the one line that says there is none
     * @throws IOException if a file of the project cannot be read
     */
    static List<String> project(Path directory) throws IOException {
        List<String> lines = new ArrayList<>();
        Project project;
        try {
            project = Project.load(directory);
        } catch (IllegalArgumentException e) {
            lines.add("No project: " + e.getMessage());
            return lines;
        }
        ProjectModel.Settings settings = project.model().settings();
        lines.add("Project " + project.name() + " " + project.version());
        lines.add(line("directory", project.directory().toString()));
        lines.add(line("Micronaut Core", settings.coreVersion() == null ? CommandVersions.CORE + ", the command's" : settings.coreVersion()));
        lines.add(line("Micronaut Platform", settings.platformVersion() == null ? CommandVersions.PLATFORM + ", the command's" : settings.platformVersion()));
        lines.add(line("packaged as", project.format()));
        lines.add(line("sources", project.directory().relativize(project.sources()) + ", tests in " + project.directory().relativize(project.tests())));
        lines.add(line("TypeScript compiler", compiler(project)));
        Path vitestDir = NodeModules.resolvePackage(project.directory(), "vitest");
        String vitest = vitestDir == null ? null : packageVersion(vitestDir);
        lines.add(line("Vitest", vitest == null ? "not installed" : vitest));
        Path features = project.directory().resolve(AddCommand.FEATURES_FILE);
        if (Files.isRegularFile(features)) {
            List<String> featureList = AddCommand.features(Files.readString(features));
            if (featureList != null && !featureList.isEmpty()) {
                lines.add(line("features", String.join(", ", featureList)));
            }
        }
        lines.add(line("test resources", project.testResources() ? "on" : "off"));
        if (project.web() != null) {
            lines.add(line("front end", project.directory().relativize(project.web()).toString()));
        }
        Path lock = project.directory().resolve(LOCK_FILE);
        Map<String, String> locked = Files.isRegularFile(lock) ? locked(Files.readString(lock)) : null;
        ProjectModel.Dependencies dependencies = settings.dependencies();
        Map<String, List<String>> scopes = new LinkedHashMap<>();
        scopes.put("runtime", dependencies.runtime());
        scopes.put("development", dependencies.developmentRuntime());
        scopes.put("build", dependencies.build());
        scopes.put("test", dependencies.test());
        lines.add("Java dependencies" + (locked == null ? ", not resolved yet: " + LOCK_FILE + " is written by `micronaut sync`" : ", with the versions of " + LOCK_FILE));
        scopes.forEach((scope, named) -> named.forEach(dependency -> lines.add(line(scope, resolved(dependency, locked)))));
        return lines;
    }

    /**
     * @param lock the text of a lock file
     * @return the version it has for each artifact that is a jar, by group and artifact
     */
    static Map<String, String> locked(String lock) {
        Map<String, String> versions = new LinkedHashMap<>();
        Matcher artifact = LOCKED.matcher(lock);
        while (artifact.find()) {
            versions.putIfAbsent(artifact.group(1), artifact.group(2));
        }
        return versions;
    }

    // A dependency as the project names it, with the version the lock file has for it
    private static String resolved(String dependency, Map<String, String> locked) {
        String[] parts = dependency.split(":");
        if (parts.length < 2 || locked == null) {
            return dependency;
        }
        String name = parts[0] + ":" + parts[1];
        String version = locked.get(name);
        return name + " " + (version == null ? "(not in " + LOCK_FILE + ": run `micronaut sync`)" : version);
    }

    // The compiler the project is compiled with: the version of its package, or the file the environment names
    private static String compiler(Project project) {
        Path tsc;
        try {
            tsc = project.tsc(true);
        } catch (IllegalStateException _) {
            return "not installed: run `npm install`";
        }
        Path directory = tsc.getParent() == null ? null : tsc.getParent().getParent();
        String version = directory == null ? null : packageVersion(directory);
        return version == null ? tsc.toString() : version;
    }

    // The version a directory has as an npm package, or null where it is none
    private static String packageVersion(Path directory) {
        Path file = directory.resolve(Project.FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            Path realDirectory = directory.toRealPath();
            Path realFile = file.toRealPath();
            if (!realFile.startsWith(realDirectory)) {
                return null;
            }
            if (!(Json.parse(Files.readString(realFile)) instanceof Map<?, ?> read)) {
                return null;
            }
            if (read.get("name") instanceof String packageName && (packageName.contains("..") || packageName.contains("\\"))) {
                return null;
            }
            return read.get("version") instanceof String version && !version.isBlank() ? version : null;
        } catch (IOException | IllegalArgumentException _) {
            return null;
        }
    }

    private static String npm() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "npm.cmd" : "npm";
    }

    // What a tool says of its version: the first line it prints, or null where it is not there or does not answer
    private static String tool(String... command) throws InterruptedException {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException _) {
            return null;
        }
        // read beside the wait, so that a tool that prints no line and does not end is given up on all the same
        CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                // what follows the first line is read so that the tool does not wait to write it
                reader.transferTo(Writer.nullWriter());
                return line;
            } catch (IOException _) {
                return null;
            }
        });
        try {
            process.getOutputStream().close();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            String line = first.get(5, TimeUnit.SECONDS);
            return process.exitValue() == 0 && line != null && !line.isBlank() ? line.strip() : null;
        } catch (IOException | ExecutionException | TimeoutException _) {
            process.destroyForcibly();
            return null;
        }
    }

    private static String line(String label, String value) {
        return "  " + label + " ".repeat(Math.max(1, LABEL - label.length())) + value;
    }

    /**
     * The command as it is installed.
     *
     * @param version    the version of the npm package it was installed from, or else the version of its build
     * @param home       the directory of that package, or null where the command is not installed as one
     * @param executable whether it is a native executable
     */
    record Installed(String version, Path home, boolean executable) {
    }
}
