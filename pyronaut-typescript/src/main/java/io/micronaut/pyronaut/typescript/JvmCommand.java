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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared JDK resolution, JVM command/argfile construction, {@code .env} filtering, atomic file writing, and recursive cleanup.
 */
final class JvmCommand {

    // what each line the command says starts with
    static final String LOG_PREFIX = "[micronaut] ";
    private static final Set<String> BLOCKED_DOT_ENV_VARS = Set.of(
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "LD_PRELOAD",
        "LD_LIBRARY_PATH"
    );

    private final boolean offline;
    private final boolean timings;
    private final int javaVersion;
    private final boolean sourceMaps;
    private Jdk jdk;

    JvmCommand(boolean offline, boolean timings) {
        this(offline, timings, JavaToolchain.JAVA_VERSION, null, false);
    }

    JvmCommand(boolean offline, boolean timings, int javaVersion) {
        this(offline, timings, javaVersion, null, false);
    }

    JvmCommand(boolean offline, boolean timings, Jdk jdk) {
        this(offline, timings, JavaToolchain.JAVA_VERSION, jdk, false);
    }

    private JvmCommand(boolean offline, boolean timings, int javaVersion, Jdk jdk, boolean sourceMaps) {
        this.offline = offline;
        this.timings = timings;
        this.javaVersion = javaVersion;
        this.jdk = jdk;
        this.sourceMaps = sourceMaps;
    }

    /**
     * @param project the project the command runs for
     * @param options the options of the command
     * @return the tools and the application of the project run with the JDK its toolchain asks for, and compiled with
     *     source maps where a debugger is asked for
     */
    static JvmCommand of(Project project, CliOptions options) {
        return new JvmCommand(options.offline(), options.timings(), requiredJavaVersion(project.model().settings().toolchain()), null,
            options.inspect() != null);
    }

    /**
     * @param project a project read again, or a library the project works on
     * @return this, where the project asks for the Java version this runs with, and otherwise one that runs with the
     *     JDK the project asks for: a project file edited to raise the version, or a library that needs a newer Java
     */
    JvmCommand forProject(Project project) {
        int required = requiredJavaVersion(project.model().settings().toolchain());
        return required == javaVersion ? this : new JvmCommand(offline, timings, required, null, sourceMaps);
    }

    int javaVersion() {
        return javaVersion;
    }

    /**
     * @return whether the TypeScript compiler writes source maps, for a debugger that is asked for
     */
    boolean sourceMaps() {
        return sourceMaps;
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

    synchronized Jdk jdk() throws IOException {
        if (jdk == null) {
            jdk = JavaToolchain.ofThisMachine(line -> System.err.println(LOG_PREFIX + line))
                .require(javaVersion, System.getenv("MICRONAUT_JDK_DOWNLOAD_URL"), System.getenv("MICRONAUT_JDK_DOWNLOAD_SHA256"), offline);
        }
        return jdk;
    }

    ProcessBuilder process(Project project, List<String> command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).directory(project.directory().toFile());
        builder.environment().put("JAVA_HOME", jdk().home().toString());
        return builder;
    }

    int execute(Project project, List<String> command) throws IOException, InterruptedException {
        if (System.getenv("MICRONAUT_TRACE") != null) {
            System.err.println(LOG_PREFIX + TestResourcesSession.redactSensitiveArgs(command));
        }
        ManagedProcess child = ManagedProcess.start(process(project, command).inheritIO(), "micronaut-child");
        return child.waitFor();
    }

    List<String> java(Project project, List<Path> classpath) throws IOException {
        String joined = String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList());
        String text = "-cp\n" + quoteArg(joined) + "\n";
        Path arguments = project.state().resolve("tmp").resolve("java-" + digest(text).substring(0, 16) + ".args");
        if (!Files.isRegularFile(arguments)) {
            write(arguments, text);
        }
        return javaCommandPrefix(arguments);
    }

    /**
     * Builds a short {@code java} command line using a single JDK {@code @argfile} containing {@code -cp} and all
     * remaining JVM / main-class / tool arguments so Windows 32 KB command-line limits are never hit.
     *
     * @param classpath   classpath entries
     * @param arguments   JVM flags, main class, and tool arguments
     * @param argsFile    destination argfile path
     * @return short command line using {@code @argsFile}
     * @throws IOException if the argfile cannot be written
     */
    List<String> javaWithArgsFile(List<Path> classpath, List<String> arguments, Path argsFile) throws IOException {
        StringBuilder content = new StringBuilder();
        String joined = String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList());
        content.append("-cp\n").append(quoteArg(joined)).append('\n');
        for (String arg : arguments) {
            content.append(quoteArg(arg)).append('\n');
        }
        String text = content.toString();
        if (!Files.isRegularFile(argsFile) || !Files.readString(argsFile, StandardCharsets.UTF_8).equals(text)) {
            write(argsFile, text);
        }
        return javaCommandPrefix(argsFile);
    }

    private List<String> javaCommandPrefix(Path argsFile) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(jdk().java().toString());
        command.add("--enable-native-access=ALL-UNNAMED");
        command.add("--sun-misc-unsafe-memory-access=allow");
        command.add("@" + argsFile);
        return command;
    }

    void timed(String step, long started) {
        if (timings) {
            System.err.printf(Locale.ROOT, "[micronaut] %s in %.2f s%n", step, (System.nanoTime() - started) / 1e9);
        }
    }

    static List<String> applicationOptions(Project project, CliOptions options) throws IOException {
        List<String> started = new ArrayList<>(project.typescript().jvmOptions());
        started.addAll(CliOptions.splitShellArgs(System.getenv("MICRONAUT_JVM_OPTIONS")));
        if (options.inspect() != null) {
            started.add("-Dmicronaut.typescript.inspect=" + options.inspect());
            if (options.inspectSuspend()) {
                started.add("-Dmicronaut.typescript.inspect-suspend=true");
            }
            Path launch = project.directory().resolve(".vscode").resolve("launch.json");
            if (!Files.exists(launch)) {
                write(launch, Packaging.launchConfiguration(options.inspect()));
                System.err.println(LOG_PREFIX + project.directory().relativize(launch)
                    + " written: VS Code attaches with Run and Debug, Attach to Micronaut");
            }
        }
        return started;
    }

    /**
     * Loads {@code .env} from {@code projectDirectory} into {@code environment} (if absent), ignoring dangerous JVM and
     * native-loader injection variables.
     *
     * @param environment      target child process environment map
     * @param projectDirectory project root containing optional {@code .env}
     * @throws IOException if {@code .env} cannot be read
     */
    static void applyDotEnv(Map<String, String> environment, Path projectDirectory) throws IOException {
        DotEnv.read(projectDirectory).forEach((key, value) -> {
            if (isBlockedDotEnvKey(key)) {
                System.err.println(LOG_PREFIX + "Ignoring unsafe .env variable " + key);
            } else {
                environment.putIfAbsent(key, value);
            }
        });
    }

    static boolean isBlockedDotEnvKey(String key) {
        if (key == null) {
            return true;
        }
        String upper = key.toUpperCase(Locale.ROOT);
        return BLOCKED_DOT_ENV_VARS.contains(upper) || upper.startsWith("DYLD_");
    }

    static String quoteArg(String arg) {
        return "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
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

    static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static void deleteRecursively(Path directory) throws IOException {
        if (!Files.exists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static String installed() {
        List<Path> files = new ArrayList<>();
        if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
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
}
