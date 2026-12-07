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
import io.micronaut.testresources.buildtools.ServerFactory;
import io.micronaut.testresources.buildtools.ServerSettings;
import io.micronaut.testresources.buildtools.ServerUtils;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * The server of Micronaut Test Resources for a session of development mode or a run of the tests. The application
 * asks it for what its configuration leaves out, as the address of a database, and the server starts what answers:
 * a container, most often. The command starts the server before the application, tells the application where it
 * listens, and stops it when the command ends, with what it started. A server that was running before, as one that
 * development mode started while the tests run in another terminal, is used and left running.
 *
 * <p>The server is started and stopped by the library the build plugins of Micronaut use for it, so its settings
 * are the file they write, {@code test-resources.properties} in the directory of the session.</p>
 */
final class TestResourcesSession {

    private static final String URI_PROPERTY = "micronaut.test.resources.server.uri";
    private static final String TOKEN_PROPERTY = "micronaut.test.resources.server.access.token";
    private static final String TIMEOUT_PROPERTY = "micronaut.test.resources.server.client.read.timeout";
    private static final String START_LOCK_FILE = "start.lock";
    private static final String ARGS_FILE = "server.args";
    private static final String ENABLE_NATIVE_ACCESS = "--enable-native-access=ALL-UNNAMED";
    private static final int STOP_WAIT_SECONDS = 2;

    private final Path directory;
    private final ServerSettings server;
    private final boolean started;
    private final Process process;

    TestResourcesSession(Path directory, ServerSettings server, boolean started, Process process) {
        this.directory = directory;
        this.server = server;
        this.started = started;
        this.process = process;
    }

    /**
     * Starts the server, or finds the one that runs for the project.
     *
     * @param directory  where the settings of the server and its log are kept
     * @param configured what the project says of test resources
     * @param classpath  the class path of the server, as it was resolved for the project
     * @param java       the {@code java} executable the server runs with
     * @return the session
     * @throws IOException if the server does not start
     */
    static TestResourcesSession start(Path directory, ProjectModel.TestResources configured, List<Path> classpath, Path java) throws IOException {
        if (classpath.isEmpty()) {
            throw new IllegalStateException("The server of test resources has no class path: run `micronaut sync`");
        }
        Files.createDirectories(directory);
        try (FileChannel channel = FileChannel.open(directory.resolve(START_LOCK_FILE),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock ignored = channel.lock()) {
            Path log = directory.resolve("server.log");
            Path port = directory.resolve("server.port");
            Path argsFile = directory.resolve(ARGS_FILE);
            Forked factory = new Forked(java, log, port, argsFile, configured);
            ServerSettings server;
            try {
                server = ServerUtils.startOrConnectToExistingServer(
                    configured.explicitPort(),
                    port,
                    directory,
                    UUID.randomUUID().toString(),
                    null,
                    classpath.stream().map(Path::toFile).toList(),
                    configured.clientTimeout(),
                    configured.serverIdleTimeoutMinutes(),
                    factory);
            } catch (IOException | RuntimeException e) {
                // a server that is still starting would otherwise be left behind, with nobody to stop it
                factory.end();
                deleteArtifacts(directory);
                throw new IllegalStateException("The server of test resources did not start: " + e.getMessage() + " Its output is in " + log, e);
            }
            // the session owns the server it launched, and no other: the library may connect to one that answers its
            // port and token, the settings of which were not there before, without launching anything
            boolean launched = factory.process() != null;
            return new TestResourcesSession(directory, server, launched, factory.process());
        }
    }

    /**
     * @param directory where the settings of a server are kept
     * @return the server that runs for the project, if one does
     */
    static Optional<ServerSettings> running(Path directory) {
        return ServerUtils.readServerSettings(directory).filter(known -> ServerUtils.isServerStarted(known.getPort()));
    }

    /**
     * @return whether this session started the server, and stops it
     */
    boolean started() {
        return started;
    }

    /**
     * @return where the server listens
     */
    String uri() {
        return "http://localhost:" + server.getPort();
    }

    /**
     * @return the options of the JVM that tell the client of test resources in the application of the server
     */
    List<String> properties() {
        return properties(server);
    }

    static List<String> properties(ServerSettings server) {
        List<String> properties = new ArrayList<>();
        properties.add("-D" + URI_PROPERTY + "=http://localhost:" + server.getPort());
        server.getAccessToken().ifPresent(token -> properties.add("-D" + TOKEN_PROPERTY + "=" + token));
        server.getClientTimeout().ifPresent(timeout -> properties.add("-D" + TIMEOUT_PROPERTY + "=" + timeout));
        return properties;
    }

    /**
     * Stops the server, and with it what it started, if this session started it.
     */
    void stop() {
        if (!started) {
            return;
        }
        try (FileChannel channel = FileChannel.open(directory.resolve(START_LOCK_FILE),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock ignored = channel.lock()) {
            // under the lock a server is started with: the settings may be those of a server another command started
            // after this one's ended, which is that command's to stop
            Optional<ServerSettings> written;
            try {
                written = ServerUtils.readServerSettings(directory);
            } catch (RuntimeException e) {
                // settings that cannot be read tell nothing of whose they are: they stay, and only the process this
                // session launched is ended
                terminateProcess(process);
                return;
            }
            if (written.isPresent() && !isThisServer(written.get())) {
                terminateProcess(process);
                return;
            }
            try {
                ServerUtils.stopServer(directory);
            } catch (IOException | RuntimeException e) {
                // a server that is gone already has stopped
            }
            terminateProcess(process);
            deleteArtifacts(directory);
        } catch (IOException e) {
            // without the lock nothing tells whose the settings are: only the process this session launched is ended
            terminateProcess(process);
        }
    }

    private boolean isThisServer(ServerSettings written) {
        return written.getPort() == server.getPort() && written.getAccessToken().equals(server.getAccessToken());
    }

    static List<String> buildArgfileLines(ServerUtils.ProcessParameters parameters,
                                        ProjectModel.TestResources configured) {
        List<String> lines = new ArrayList<>();
        boolean hasNativeAccess = false;
        for (String jvmArgument : parameters.getJvmArguments()) {
            if (jvmArgument != null && jvmArgument.startsWith("--enable-native-access")) {
                hasNativeAccess = true;
            }
            lines.add(jvmArgument);
        }
        if (!hasNativeAccess) {
            lines.add(ENABLE_NATIVE_ACCESS);
        }
        Map<String, String> properties = new LinkedHashMap<>(parameters.getSystemProperties());
        if (configured.serverSystemProperties() != null) {
            properties.putAll(configured.serverSystemProperties());
        }
        properties.forEach((name, value) -> lines.add(value == null ? "-D" + name : "-D" + name + "=" + value));
        String joinedClasspath = String.join(
            java.io.File.pathSeparator,
            parameters.getClasspath().stream().map(file -> file.toPath().toAbsolutePath().normalize().toString()).toList()
        );
        lines.add("-cp");
        lines.add(joinedClasspath);
        return lines;
    }

    static void writeArgfile(Path argsFile, List<String> tokens) throws IOException {
        StringBuilder content = new StringBuilder();
        for (String token : tokens) {
            content.append(quoteArgfileToken(token)).append(System.lineSeparator());
        }
        // a file of this command's alone, made anew: what was there, a link included, is not written through
        Files.deleteIfExists(argsFile);
        if (Files.getFileStore(argsFile.getParent()).supportsFileAttributeView(PosixFileAttributeView.class)) {
            Files.createFile(argsFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(argsFile);
        }
        Files.writeString(argsFile, content.toString(), StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
            LinkOption.NOFOLLOW_LINKS);
    }

    static String redactSensitiveArgs(List<String> tokens) {
        List<String> redacted = new ArrayList<>(tokens.size());
        for (String token : tokens) {
            if (token != null && token.startsWith("-D" + TOKEN_PROPERTY + "=")) {
                redacted.add("-D" + TOKEN_PROPERTY + "=<redacted>");
            } else {
                redacted.add(token);
            }
        }
        return String.join(" ", redacted);
    }

    private static String quoteArgfileToken(String token) {
        if (token == null || token.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuotes = false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == '\\' || c == '#') {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return token;
        }
        StringBuilder quoted = new StringBuilder(token.length() + 4);
        quoted.append('"');
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c == '\\' || c == '"') {
                quoted.append('\\');
            }
            quoted.append(c);
        }
        quoted.append('"');
        return quoted.toString();
    }

    private static void terminateProcess(Process process) {
        if (process == null || !process.isAlive()) {
            return;
        }
        try {
            if (process.waitFor(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                return;
            }
            process.destroy();
            if (process.waitFor(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                return;
            }
            process.destroyForcibly();
            process.waitFor(STOP_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static void deleteArtifacts(Path directory) {
        try {
            Files.deleteIfExists(directory.resolve("server.port"));
            Files.deleteIfExists(directory.resolve(ServerUtils.PROPERTIES_FILE_NAME));
            Files.deleteIfExists(directory.resolve(ARGS_FILE));
        } catch (IOException e) {
            // what is left is found stale by the next session, which asks the port
        }
    }

    // Starts the server as a process of its own, which outlives nothing but this command: its output is kept in a
    // file, since what it says while it pulls an image or starts a container is what explains a start that fails
    private static final class Forked implements ServerFactory {
        // how long the server is given to say where it listens, on a machine that is busy with something else
        private static final Duration PATIENCE = Duration.ofSeconds(8);

        private final Path java;
        private final Path log;
        private final Path port;
        private final Path argsFile;
        private final ProjectModel.TestResources configured;
        private Process process;

        Forked(Path java, Path log, Path port, Path argsFile, ProjectModel.TestResources configured) {
            this.java = java;
            this.log = log;
            this.port = port;
            this.argsFile = argsFile;
            this.configured = configured;
        }

        Process process() {
            return process;
        }

        @Override
        public void startServer(ServerUtils.ProcessParameters parameters) throws IOException {
            writeArgfile(argsFile, buildArgfileLines(parameters, configured));
            List<String> command = new ArrayList<>();
            command.add(java.toString());
            command.add("@" + argsFile.toAbsolutePath().normalize());
            command.add(parameters.getMainClass());
            command.addAll(parameters.getArguments());
            ProcessBuilder builder = new ProcessBuilder(command);
            if (configured.serverEnvironment() != null) {
                builder.environment().putAll(configured.serverEnvironment());
            }
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            process = builder.start();
        }

        void end() {
            if (process != null && process.isAlive()) {
                process.destroy();
                try {
                    if (!process.waitFor(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                }
            }
        }

        @Override
        public void waitFor(Duration duration) throws InterruptedException {
            if (process != null && !process.isAlive()) {
                throw new IllegalStateException("The server of test resources ended as it started, with status " + process.exitValue() + ": see " + log);
            }
            // a server on a port of the project's choosing writes no port file: the library asks the port itself, as
            // often as it says
            if (process == null || Files.exists(port) || configured.explicitPort() != null) {
                Thread.sleep(duration.toMillis());
                return;
            }
            // The library asks a few times, half a second apart, whether the server has written its port, and gives
            // up. A server that starts beside a build takes longer: each wait is for the port, as long as it takes
            // within reason, and for no longer than the server lives.
            long startNanos = System.nanoTime();
            long timeoutNanos = Math.max(duration.toNanos(), PATIENCE.toNanos());
            while (!Files.exists(port) && process.isAlive() && System.nanoTime() - startNanos < timeoutNanos) {
                Thread.sleep(50);
            }
        }
    }
}
