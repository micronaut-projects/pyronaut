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
package io.micronaut.pyronaut.testresources;

import io.micronaut.core.annotation.Internal;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.config.testresources.TestResourcesLogMirror;
import io.micronaut.testresources.buildtools.ServerSettings;
import io.micronaut.testresources.buildtools.ServerUtils;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * An attached or owned Test Resources server session for a direct-source launch.
 */
@Internal
public final class DirectSourceTestResourcesSession implements AutoCloseable {
    /**
     * How long the test resources client waits for the server, in seconds. The first request for a container
     * waits while its image is pulled, several gigabytes for some databases, so a timeout of a minute failed every
     * test of a first run (#513). The server's own container start-up timeouts still report a container that never
     * starts.
     */
    static final int DEFAULT_CLIENT_TIMEOUT_SECONDS = 600;
    private static final int DEFAULT_IDLE_TIMEOUT_MINUTES = 60;
    private static final String SETTINGS_DIRECTORY = ".micronaut/test-resources";
    private static final String LOCK_FILE = "start.lock";
    private static final String ACCESS_TOKEN_PROPERTY = "micronaut.test.resources.server.access.token";
    private static final String STOP_FAILURE = "Unable to stop direct-source Test Resources server: ";
    // how long a server whose connection closed as it was asked to stop is given to end, and how often it is asked
    private static final long STOP_EXIT_WAIT_MILLIS = 5_000;
    private static final long STOP_EXIT_POLL_MILLIS = 100;
    private static final String LOGS_DIRECTORY = "logs";
    private static final String RESTARTABLE_PROPERTY = "pyronaut.dev.direct.restartable";
    /**
     * Launcher system property naming the process id of the Pyronaut command that runs the launcher. It is not
     * the server's own property, so that the application's context never stops on it.
     */
    private static final String LAUNCHER_OWNER_PID_PROPERTY = "pyronaut.dev.owner-pid";
    private static final String SERVER_CLASSPATH_MANIFEST =
        "__pyronaut__/resolved-test-resources-server-dependencies";
    private static final String OWNED_SESSION_FILE = "__pyronaut__/test-resources-session.json";

    private final PyronautTestResourcesServerMain.ServerManager serverManager;
    private final Path settingsDirectory;
    private final boolean owned;
    private final Map<String, String> clientProperties;
    private final Consumer<String> statusSink;
    private final TestResourcesLogMirror logMirror;
    private final Thread shutdownHook;
    private boolean closed;

    private DirectSourceTestResourcesSession(PyronautTestResourcesServerMain.ServerManager serverManager,
                                             Path settingsDirectory,
                                             boolean owned,
                                             Map<String, String> clientProperties,
                                             Consumer<String> statusSink,
                                             TestResourcesLogMirror logMirror) {
        this.serverManager = serverManager;
        this.settingsDirectory = settingsDirectory;
        this.owned = owned;
        this.clientProperties = Map.copyOf(clientProperties);
        this.statusSink = statusSink;
        this.logMirror = logMirror;
        this.shutdownHook = owned
            ? new Thread(this::close, "pyronaut-direct-test-resources-shutdown")
            : null;
        if (shutdownHook != null) {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        }
    }

    /**
     * Attaches to a healthy project-local server or starts an ephemeral owned server.
     *
     * @param projectRoot direct-source project root
     * @return the active session
     * @throws IOException when the server cannot be started or inspected
     */
    public static DirectSourceTestResourcesSession open(Path projectRoot) throws IOException {
        return open(
            projectRoot,
            new PyronautTestResourcesServerMain.DefaultServerManager(),
            // Resolved per line, not captured: a launcher's live progress
            // region replaces System.err after the session is opened, and a
            // line written to the old stream tears the region.
            line -> System.err.println(line)
        );
    }

    static DirectSourceTestResourcesSession open(Path projectRoot,
                                                 PyronautTestResourcesServerMain.ServerManager serverManager) throws IOException {
        return open(projectRoot, serverManager, line -> System.err.println(line));
    }

    static DirectSourceTestResourcesSession open(Path projectRoot,
                                                 PyronautTestResourcesServerMain.ServerManager serverManager,
                                                 Consumer<String> statusSink) throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path settingsDirectory = root.resolve(SETTINGS_DIRECTORY).normalize();
        Files.createDirectories(settingsDirectory);
        try (FileChannel channel = FileChannel.open(settingsDirectory.resolve(LOCK_FILE),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var _ = channel.lock()) {
            PyronautTestResourcesServerMain.ServerStatus existing = serverManager.status(settingsDirectory);
            if (existing.running()) {
                statusSink.accept("[test-resources] attach external server");
                ServerSettings settings = readSettings(settingsDirectory);
                return new DirectSourceTestResourcesSession(
                    serverManager,
                    settingsDirectory,
                    false,
                    clientProperties(existing.uri(), settings),
                    statusSink,
                    null
                );
            }

            String requestedToken = UUID.randomUUID().toString();
            Path logsDirectory = settingsDirectory.resolve(LOGS_DIRECTORY);
            // Watch before the server starts so a failure it logs on the way up is
            // reported rather than skipped.
            TestResourcesLogMirror logMirror =
                TestResourcesLogMirror.watch(logsDirectory, entry -> statusSink.accept(entry.message()));
            PyronautTestResourcesServerMain.ServerStartRequest request =
                new PyronautTestResourcesServerMain.ServerStartRequest(
                    settingsDirectory,
                    logsDirectory,
                    settingsDirectory.resolve("server.port"),
                    root.resolve(SERVER_CLASSPATH_MANIFEST),
                    null,
                    requestedToken,
                    null,
                    clientTimeout(root),
                    DEFAULT_IDLE_TIMEOUT_MINUTES,
                    ownerSystemProperties(Boolean.getBoolean(RESTARTABLE_PROPERTY)),
                    Map.of(),
                    false,
                    null
                );
            statusSink.accept("[test-resources] start owned server");
            try {
                PyronautTestResourcesServerMain.ServerStatus started = serverManager.start(request);
                ServerSettings settings = readSettings(settingsDirectory);
                boolean owned = settings.getAccessToken().filter(requestedToken::equals).isPresent();
                if (owned && Boolean.getBoolean(RESTARTABLE_PROPERTY)) {
                    // The server outlives this JVM across restarts; the parent CLI
                    // stops it on exit with `stop --owner-token` using this session.
                    writeOwnedSession(root, requestedToken);
                }
                statusSink.accept("[test-resources] server running on port " + started.port()
                    + " (" + started.uri() + "); logs: " + logsDirectory);
                logMirror.start();
                DirectSourceTestResourcesSession session = new DirectSourceTestResourcesSession(
                    serverManager,
                    settingsDirectory,
                    owned,
                    clientProperties(started.uri(), settings),
                    statusSink,
                    logMirror
                );
                return session;
            } catch (IOException | RuntimeException e) {
                logMirror.close();
                cleanupFailedStart(serverManager, settingsDirectory, requestedToken);
                throw e;
            }
        }
    }

    /**
     * The server system properties that name the process whose exit stops an owned server.
     *
     * <p>A restartable launcher outlives restarts only through the Pyronaut command that runs it, so that
     * command, passed as {@value #LAUNCHER_OWNER_PID_PROPERTY}, owns the server: it survives a restart of the
     * launcher and stops once the command is gone, even when the command is killed. A launcher that does not
     * restart owns the server itself. A restartable launcher started without the command has no owner.</p>
     */
    static Map<String, String> ownerSystemProperties(boolean restartable) {
        String launcherOwner = System.getProperty(LAUNCHER_OWNER_PID_PROPERTY);
        if (launcherOwner != null && launcherOwner.matches("\\d+")) {
            return Map.of(OwnerProcessWatchdog.OWNER_PID_PROPERTY, launcherOwner);
        }
        if (!restartable) {
            return Map.of(OwnerProcessWatchdog.OWNER_PID_PROPERTY, Long.toString(ProcessHandle.current().pid()));
        }
        return Map.of();
    }

    private static int clientTimeout(Path projectRoot) {
        Path pyproject = projectRoot.resolve("pyproject.toml");
        if (!Files.isRegularFile(pyproject)) {
            return DEFAULT_CLIENT_TIMEOUT_SECONDS;
        }
        try {
            ProjectModel model = PythonProject.reader().readFile(pyproject);
            Integer configured = model.settings() == null || model.settings().testResources() == null
                ? null
                : model.settings().testResources().clientTimeout();
            return configured == null ? DEFAULT_CLIENT_TIMEOUT_SECONDS : configured;
        } catch (ProjectModelException _) {
            return DEFAULT_CLIENT_TIMEOUT_SECONDS;
        }
    }

    /**
     * Returns the temporary Test Resources client properties for this session.
     *
     * @return system properties required by the Test Resources client
     */
    public Map<String, String> clientProperties() {
        return clientProperties;
    }

    /**
     * Returns whether this session started and owns the server process.
     *
     * @return whether this session owns the server process
     */
    public boolean owned() {
        return owned;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (shutdownHook != null && Thread.currentThread() != shutdownHook) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException _) {
                // JVM shutdown is already in progress.
            }
        }
        if (logMirror != null) {
            logMirror.close();
        }
        if (!owned) {
            return;
        }
        if (Boolean.getBoolean(RESTARTABLE_PROPERTY)) {
            statusSink.accept("[test-resources] keeping owned server for direct-source restart");
            return;
        }
        statusSink.accept("[test-resources] stop owned server");
        if (Files.isDirectory(settingsDirectory)) {
            stopOwnedServer();
        }
    }

    // Under the lock a launcher starts a server with: what is stopped and deleted is this session's server alone, not
    // one another command started after it ended
    private void stopOwnedServer() {
        try (FileChannel channel = FileChannel.open(settingsDirectory.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var _ = channel.lock()) {
            Optional<ServerSettings> settings = ServerUtils.readServerSettings(settingsDirectory);
            if (settings.isPresent() && !isThisSessionsServer(settings.get())) {
                return;
            }
            // a server that did not stop runs on: its settings stay, with the port and token a later stop needs
            if (stopServer()) {
                deleteServerSettings(settingsDirectory);
            }
        } catch (IOException e) {
            System.err.println(STOP_FAILURE + e.getMessage());
        }
    }

    private boolean isThisSessionsServer(ServerSettings settings) {
        String token = clientProperties.get(ACCESS_TOKEN_PROPERTY);
        return token != null && settings.getAccessToken().filter(token::equals).isPresent();
    }

    // whether the server stopped, or was gone already
    private boolean stopServer() {
        try {
            serverManager.stop(settingsDirectory);
            return true;
        } catch (IOException e) {
            if (isRefused(e)) {
                return true;
            }
            // a connection that closed before the answer was read is the end of a server that stops as it answers,
            // or of the connection alone: the server is asked whether it runs before what a later stop needs is gone
            if (isDropped(e)) {
                if (hasEnded()) {
                    return true;
                }
                System.err.println(STOP_FAILURE + e.getMessage() + ", and the server still runs");
                return false;
            }
            System.err.println(STOP_FAILURE + e.getMessage());
            return false;
        }
    }

    // whether the server of the settings is gone for certain, within the time a server is given to end: one that does
    // not answer as it should, or in time, may run on, and keeps the port and token a later stop needs
    private boolean hasEnded() {
        return hasEnded(serverManager, settingsDirectory);
    }

    private static boolean hasEnded(PyronautTestResourcesServerMain.ServerManager serverManager, Path settingsDirectory) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(STOP_EXIT_WAIT_MILLIS);
        while (!serverManager.hasStopped(settingsDirectory)) {
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            try {
                Thread.sleep(STOP_EXIT_POLL_MILLIS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private static ServerSettings readSettings(Path settingsDirectory) throws IOException {
        Optional<ServerSettings> settings = ServerUtils.readServerSettings(settingsDirectory);
        if (settings.isEmpty()) {
            throw new IOException("Test Resources server did not write settings in " + settingsDirectory);
        }
        return settings.get();
    }

    private static Map<String, String> clientProperties(String uri, ServerSettings settings) {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("micronaut.test.resources.enabled", "true");
        properties.put("micronaut.test.resources.server.uri", uri);
        settings.getAccessToken().ifPresent(token ->
            properties.put(ACCESS_TOKEN_PROPERTY, token)
        );
        properties.put(
            "micronaut.test.resources.server.client.read.timeout",
            Integer.toString(settings.getClientTimeout().orElse(DEFAULT_CLIENT_TIMEOUT_SECONDS))
        );
        return Map.copyOf(properties);
    }

    private static void cleanupFailedStart(PyronautTestResourcesServerMain.ServerManager serverManager,
                                           Path settingsDirectory,
                                           String requestedToken) {
        boolean mayRun = false;
        try {
            Optional<ServerSettings> settings = ServerUtils.readServerSettings(settingsDirectory);
            if (settings.flatMap(ServerSettings::getAccessToken).filter(requestedToken::equals).isPresent()) {
                serverManager.stop(settingsDirectory);
            }
        } catch (IOException | RuntimeException e) {
            // a server that refuses the connection is gone; one whose stop failed otherwise may run on, and keeps the
            // port and token a later stop needs, unless it is seen to end
            mayRun = !isRefused(e) && !hasEnded(serverManager, settingsDirectory);
        } finally {
            Optional<ServerSettings> settings = ServerUtils.readServerSettings(settingsDirectory);
            if (!mayRun && (settings.isEmpty()
                || settings.flatMap(ServerSettings::getAccessToken).filter(requestedToken::equals).isPresent())) {
                deleteServerSettings(settingsDirectory);
            }
        }
    }

    private static void writeOwnedSession(Path root, String ownerToken) throws IOException {
        Path sessionFile = root.resolve(OWNED_SESSION_FILE);
        Files.createDirectories(sessionFile.getParent());
        Files.writeString(sessionFile, "{\"ownerToken\": \"" + ownerToken + "\", \"ownerCommand\": \"direct-source\"}\n");
    }

    private static void deleteServerSettings(Path settingsDirectory) {
        try {
            Files.deleteIfExists(settingsDirectory.resolve("server.port"));
            Files.deleteIfExists(settingsDirectory.resolve("test-resources.properties"));
            if (Files.isDirectory(settingsDirectory)) {
                try (var entries = Files.list(settingsDirectory)) {
                    if (entries.findAny().isEmpty()) {
                        Files.deleteIfExists(settingsDirectory);
                    }
                }
            }
        } catch (IOException _) {
            // The server has stopped: settings left behind name a server that no longer runs, and are only tidied away
        }
    }

    // whether nothing listens where the server did: it is gone
    private static boolean isRefused(Throwable throwable) {
        return causes(throwable, current -> current instanceof ConnectException || messageContains(current, "connection refused"));
    }

    // whether the connection closed before the answer to the stop was read
    private static boolean isDropped(Throwable throwable) {
        return causes(throwable, current -> messageContains(current, "connection reset") || messageContains(current, "unexpected end of file"));
    }

    private static boolean causes(Throwable throwable, java.util.function.Predicate<Throwable> test) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (test.test(current)) {
                return true;
            }
        }
        return false;
    }

    private static boolean messageContains(Throwable throwable, String text) {
        String message = throwable.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains(text);
    }
}
