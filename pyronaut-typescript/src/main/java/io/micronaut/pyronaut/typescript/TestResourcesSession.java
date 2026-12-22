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
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
    // what the server of test resources answers in, and nothing else: a request that accepts JSON alone is refused
    private static final String BINARY_TYPE = "application/x-test-resources+binary";
    // the first bytes of what the server writes in that type
    private static final byte[] BINARY_HEADER = {'T', 'R', 'B', '1'};
    private static final int PROBE_TIMEOUT_MILLIS = 1000;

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
                var _ = channel.lock()) {
            Path log = directory.resolve("server.log");
            Path port = directory.resolve("server.port");
            Path argsFile = directory.resolve(ARGS_FILE);
            String token = UUID.randomUUID().toString();
            Optional<ServerSettings> running = attachable(directory, configured, token);
            if (running.isPresent()) {
                return new TestResourcesSession(directory, running.get(), false, null);
            }
            Forked factory = new Forked(java, log, port, argsFile, configured);
            ServerSettings server;
            try {
                server = ServerUtils.startOrConnectToExistingServer(
                    configured.explicitPort(),
                    port,
                    directory,
                    token,
                    null,
                    classpath.stream().map(Path::toFile).toList(),
                    configured.clientTimeout(),
                    configured.serverIdleTimeoutMinutes(),
                    factory);
            } catch (IOException | RuntimeException e) {
                // a server that is still starting would otherwise be left behind, with nobody to stop it
                factory.end();
                // what this start wrote is deleted, and what it did not, as the settings and argument file of a server
                // that runs on another port when the port of this start is taken, is left to that server
                if (factory.launching() || hasToken(directory, token)) {
                    deleteArtifacts(directory);
                }
                throw new IllegalStateException("The server of test resources did not start: " + e.getMessage() + " Its output is in " + log, e);
            }
            // the session owns the server it launched, and no other: the library may connect to one that answers its
            // port and token, the settings of which were not there before, without launching anything
            boolean launched = factory.process() != null;
            return new TestResourcesSession(directory, server, launched, factory.process());
        }
    }

    // The server that runs for the settings, which a session attaches to. The build tools look for it as well, but
    // they ask it for JSON, which the server of test resources 4.3 refuses: they would take a server that runs for
    // stale and launch another, or fail on the port of the project. It is asked here in its own type, as its client
    // asks it; the build tools are left what no server here answers.
    private static Optional<ServerSettings> attachable(Path directory, ProjectModel.TestResources configured, String token) throws IOException {
        Optional<ServerSettings> written;
        try {
            written = ServerUtils.readServerSettings(directory);
        } catch (RuntimeException _) {
            // settings that cannot be read are the build tools' to report
            return Optional.empty();
        }
        Integer explicitPort = configured.explicitPort();
        if (written.isPresent() && (explicitPort == null || written.get().getPort() == explicitPort)
            && answers(written.get().getPort(), written.get().getAccessToken().orElse(null))) {
            return written;
        }
        // a server on the port of the project that asks for no token, as the build tools take one
        if (explicitPort != null && answers(explicitPort, token)) {
            ServerSettings settings = new ServerSettings(explicitPort, token, configured.clientTimeout(), configured.serverIdleTimeoutMinutes());
            ServerUtils.writeServerSettings(directory, settings);
            return Optional.of(settings);
        }
        return Optional.empty();
    }

    // the media type of test resources, read whole and in any case, before its parameters
    private static boolean isBinaryType(String contentType) {
        int parameters = contentType.indexOf(';');
        return (parameters < 0 ? contentType : contentType.substring(0, parameters)).trim().equalsIgnoreCase(BINARY_TYPE);
    }

    /**
     * @param port  the port a server may listen on
     * @param token the token it is asked with, if any
     * @return whether a server of test resources answers there to the token, in its own type
     */
    static boolean answers(int port, String token) {
        if (port <= 0 || !ServerUtils.isServerStarted(port)) {
            return false;
        }
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create("http://localhost:" + port + "/requirements/entries").toURL().openConnection();
            connection.setConnectTimeout(PROBE_TIMEOUT_MILLIS);
            connection.setReadTimeout(PROBE_TIMEOUT_MILLIS);
            // the answer is the one of the port asked: a redirect is no answer, and is not followed with the token
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", BINARY_TYPE);
            if (token != null) {
                connection.setRequestProperty("Access-Token", token);
            }
            String type = connection.getContentType();
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK || type == null || !isBinaryType(type)) {
                return false;
            }
            try (InputStream body = connection.getInputStream()) {
                return Arrays.equals(body.readNBytes(BINARY_HEADER.length), BINARY_HEADER);
            }
        } catch (IOException | RuntimeException _) {
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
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
                var _ = channel.lock()) {
            stopUnderLock();
        } catch (IOException _) {
            // without the lock nothing tells whose the settings are: only the process this session launched is ended
            terminateProcess(process);
        }
    }

    // Under the lock a server is started with: the settings may be those of a server another command started after
    // this one's ended, which is that command's to stop
    private void stopUnderLock() {
        Optional<ServerSettings> written;
        try {
            written = ServerUtils.readServerSettings(directory);
        } catch (RuntimeException _) {
            // settings that cannot be read tell nothing of whose they are: they stay, and only the process this
            // session launched is ended
            terminateProcess(process);
            return;
        }
        if (written.isPresent() && !isThisServer(written.get())) {
            terminateProcess(process);
            return;
        }
        boolean stopped = stopServer(directory);
        terminateProcess(process);
        // a server that did not stop, and is not a process this session ended, runs on: its settings are what a stop
        // is tried again with
        if (stopped || process != null && !process.isAlive()) {
            deleteArtifacts(directory);
        }
    }

    // whether the server stopped, or was gone already
    private static boolean stopServer(Path directory) {
        try {
            ServerUtils.stopServer(directory);
            return true;
        } catch (IOException e) {
            return isGone(e);
        } catch (RuntimeException _) {
            return false;
        }
    }

    // A server that is not there refuses the connection, and one that ends as it answers closes it
    private static boolean isGone(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            String message = current.getMessage() == null ? "" : current.getMessage().toLowerCase(Locale.ROOT);
            if (current instanceof java.net.ConnectException || message.contains("connection refused") || message.contains("connection reset")
                || message.contains("unexpected end of file")) {
                return true;
            }
        }
        return false;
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
        properties.putAll(configured.serverSystemProperties());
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
            // the launcher ends a quoted token at a line break: one in a value is written as the escape the launcher
            // reads back as it, as are a tab and a form feed
            switch (c) {
                case '\n' -> quoted.append("\\n");
                case '\r' -> quoted.append("\\r");
                case '\t' -> quoted.append("\\t");
                case '\f' -> quoted.append("\\f");
                case '\\', '"' -> quoted.append('\\').append(c);
                default -> quoted.append(c);
            }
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
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    // whether the settings in the directory are those of a server started with the token
    private static boolean hasToken(Path directory, String token) {
        try {
            return ServerUtils.readServerSettings(directory).flatMap(ServerSettings::getAccessToken).filter(token::equals).isPresent();
        } catch (RuntimeException _) {
            return false;
        }
    }

    private static void deleteArtifacts(Path directory) {
        try {
            Files.deleteIfExists(directory.resolve("server.port"));
            Files.deleteIfExists(directory.resolve(ServerUtils.PROPERTIES_FILE_NAME));
            Files.deleteIfExists(directory.resolve(ARGS_FILE));
        } catch (IOException _) {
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
        private boolean launching;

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

        // whether the library asked for a server, which writes the argument file whether or not it launches
        boolean launching() {
            return launching;
        }

        @Override
        public void startServer(ServerUtils.ProcessParameters parameters) throws IOException {
            launching = true;
            writeArgfile(argsFile, buildArgfileLines(parameters, configured));
            List<String> command = new ArrayList<>();
            command.add(java.toString());
            command.add("@" + argsFile.toAbsolutePath().normalize());
            command.add(parameters.getMainClass());
            command.addAll(parameters.getArguments());
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.environment().putAll(configured.serverEnvironment());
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
                } catch (InterruptedException _) {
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
