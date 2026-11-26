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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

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

    private final Path directory;
    private final ServerSettings server;
    private final boolean started;

    private TestResourcesSession(Path directory, ServerSettings server, boolean started) {
        this.directory = directory;
        this.server = server;
        this.started = started;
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
        boolean running = running(directory).isPresent();
        Forked factory = new Forked(java, directory.resolve("server.log"), configured);
        ServerSettings server = ServerUtils.startOrConnectToExistingServer(
            configured.explicitPort(),
            directory.resolve("server.port"),
            directory,
            UUID.randomUUID().toString(),
            null,
            classpath.stream().map(Path::toFile).toList(),
            configured.clientTimeout(),
            configured.serverIdleTimeoutMinutes(),
            factory);
        return new TestResourcesSession(directory, server, !running);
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
        try {
            ServerUtils.stopServer(directory);
        } catch (IOException | RuntimeException e) {
            // a server that is gone already has stopped
        }
        try {
            Files.deleteIfExists(directory.resolve("server.port"));
            Files.deleteIfExists(directory.resolve(ServerUtils.PROPERTIES_FILE_NAME));
        } catch (IOException e) {
            // what is left is found stale by the next session, which asks the port
        }
    }

    // Starts the server as a process of its own, which outlives nothing but this command: its output is kept in a
    // file, since what it says while it pulls an image or starts a container is what explains a start that fails
    private static final class Forked implements ServerFactory {
        private final Path java;
        private final Path log;
        private final ProjectModel.TestResources configured;
        private Process process;

        Forked(Path java, Path log, ProjectModel.TestResources configured) {
            this.java = java;
            this.log = log;
            this.configured = configured;
        }

        @Override
        public void startServer(ServerUtils.ProcessParameters parameters) throws IOException {
            List<String> command = new ArrayList<>();
            command.add(java.toString());
            command.addAll(parameters.getJvmArguments());
            Map<String, String> properties = new LinkedHashMap<>(parameters.getSystemProperties());
            if (configured.serverSystemProperties() != null) {
                properties.putAll(configured.serverSystemProperties());
            }
            properties.forEach((name, value) -> command.add(value == null ? "-D" + name : "-D" + name + "=" + value));
            command.add("-cp");
            command.add(String.join(File.pathSeparator, parameters.getClasspath().stream().map(File::getAbsolutePath).toList()));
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

        @Override
        public void waitFor(Duration duration) throws InterruptedException {
            if (process != null && !process.isAlive()) {
                throw new IllegalStateException("The server of test resources ended as it started, with status " + process.exitValue() + ": see " + log);
            }
            Thread.sleep(duration.toMillis());
        }
    }
}
