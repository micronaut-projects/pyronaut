package io.micronaut.pyronaut.testresources;

import io.micronaut.testresources.buildtools.ServerSettings;
import io.micronaut.testresources.buildtools.ServerUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DirectSourceTestResourcesSessionTest {
    @Test
    void startsAndStopsAnOwnedServer(@TempDir Path projectRoot) throws Exception {
        RecordingServerManager manager = new RecordingServerManager();
        List<String> output = new CopyOnWriteArrayList<>();

        DirectSourceTestResourcesSession session =
            DirectSourceTestResourcesSession.open(projectRoot, manager, output::add);

        assertTrue(session.owned());
        assertTrue(output.contains("[test-resources] start owned server"), output.toString());
        assertTrue(output.stream().anyMatch(line ->
            line.equals("[test-resources] server running on port 9123 (http://localhost:9123); logs: "
                + projectRoot.resolve(".micronaut/test-resources/logs"))
        ), output.toString());
        assertEquals("http://localhost:9123", session.clientProperties().get(
            "micronaut.test.resources.server.uri"
        ));
        assertEquals(manager.startedToken, session.clientProperties().get(
            "micronaut.test.resources.server.access.token"
        ));
        session.close();
        assertTrue(output.contains("[test-resources] stop owned server"), output.toString());
        assertEquals(1, manager.stopCalls);
        assertFalse(Files.exists(projectRoot.resolve(".micronaut/test-resources/test-resources.properties")));
    }

    @Test
    void usesConfiguredClientTimeoutForOwnedServer(@TempDir Path projectRoot) throws Exception {
        Files.writeString(projectRoot.resolve("pyproject.toml"), """
            [tool.pyronaut.test-resources]
            enabled = true
            client-timeout = 720
            """);
        RecordingServerManager manager = new RecordingServerManager();

        try (DirectSourceTestResourcesSession ignored =
                 DirectSourceTestResourcesSession.open(projectRoot, manager, line -> { })) {
            assertEquals("720", ignored.clientProperties().get(
                "micronaut.test.resources.server.client.read.timeout"
            ));
        }
    }

    @Test
    void mirrorsContainerProgressAndErrorsFromOwnedServer(@TempDir Path projectRoot) throws Exception {
        RecordingServerManager manager = new RecordingServerManager();
        List<String> output = new CopyOnWriteArrayList<>();
        Path serverLog = projectRoot.resolve(".micronaut/test-resources/logs/test-resources.log");
        Files.createDirectories(serverLog.getParent());
        Files.writeString(
            serverLog,
            "16:09:00.000 [old] INFO example - Creating container for image: stale/image\n"
        );

        try (DirectSourceTestResourcesSession ignored =
                 DirectSourceTestResourcesSession.open(projectRoot, manager, output::add)) {
            Files.writeString(serverLog, """
                16:10:04.527 [pool-2-thread-1] INFO  tc.testcontainers/ryuk:0.14.0 - Creating container for image: testcontainers/ryuk:0.14.0
                16:10:04.600 [pool-2-thread-1] INFO  tc.testcontainers/ryuk:0.14.0 - Connected to Docker
                16:10:04.889 [pool-2-thread-1] INFO  tc.testcontainers/ryuk:0.14.0 - Container testcontainers/ryuk:0.14.0 started in PT0.362391S
                16:10:05.000 [pool-2-thread-1] ERROR example - container failed
                """, StandardOpenOption.APPEND);
            awaitOutput(output, "Creating container for image:");
            awaitOutput(output, "started in PT0.362391S");
            awaitOutput(output, "container failed");
        }

        assertFalse(output.stream().anyMatch(line -> line.contains("stale/image")), output.toString());
        assertFalse(output.stream().anyMatch(line -> line.contains("Connected to Docker")), output.toString());
    }

    @Test
    void keepsOwnedServerForDirectSourceRestart(@TempDir Path projectRoot) throws Exception {
        RecordingServerManager manager = new RecordingServerManager();
        String previous = System.getProperty("pyronaut.dev.direct.restartable");
        System.setProperty("pyronaut.dev.direct.restartable", "true");
        try {
            DirectSourceTestResourcesSession session =
                DirectSourceTestResourcesSession.open(projectRoot, manager, line -> { });
            session.close();
            assertEquals(0, manager.stopCalls);
            assertTrue(Files.exists(projectRoot.resolve(".micronaut/test-resources/test-resources.properties")));
            // The parent CLI stops the retained server with this owner token.
            String token = ServerUtils.readServerSettings(projectRoot.resolve(".micronaut/test-resources"))
                .flatMap(ServerSettings::getAccessToken)
                .orElseThrow();
            String sessionJson = Files.readString(projectRoot.resolve("__pyronaut__/test-resources-session.json"));
            assertTrue(sessionJson.contains("\"ownerToken\": \"" + token + "\""), sessionJson);
        } finally {
            if (previous == null) {
                System.clearProperty("pyronaut.dev.direct.restartable");
            } else {
                System.setProperty("pyronaut.dev.direct.restartable", previous);
            }
        }
    }

    @Test
    void theCommandRunningARestartableLauncherOwnsTheServerAcrossLauncherRestarts(@TempDir Path projectRoot) throws Exception {
        RecordingServerManager manager = new RecordingServerManager();
        String previousRestartable = System.getProperty("pyronaut.dev.direct.restartable");
        String previousOwner = System.getProperty("pyronaut.dev.owner-pid");
        System.setProperty("pyronaut.dev.direct.restartable", "true");
        System.setProperty("pyronaut.dev.owner-pid", "4242");
        try {
            DirectSourceTestResourcesSession first = DirectSourceTestResourcesSession.open(projectRoot, manager, line -> { });
            // the server stops once process 4242, the pyronaut command, is gone; OwnerProcessWatchdogTest covers that
            assertEquals("4242", manager.lastStartRequest.systemProperties().get(OwnerProcessWatchdog.OWNER_PID_PROPERTY));
            first.close();

            // the launcher restarts: the next launcher attaches to the same server, which kept running
            DirectSourceTestResourcesSession second = DirectSourceTestResourcesSession.open(projectRoot, manager, line -> { });
            assertFalse(second.owned());
            second.close();
            assertEquals(1, manager.startCalls);
            assertEquals(0, manager.stopCalls);
        } finally {
            restore("pyronaut.dev.direct.restartable", previousRestartable);
            restore("pyronaut.dev.owner-pid", previousOwner);
        }
    }

    @Test
    void aLauncherThatDoesNotRestartOwnsTheServerItself() {
        String previousOwner = System.getProperty("pyronaut.dev.owner-pid");
        System.clearProperty("pyronaut.dev.owner-pid");
        try {
            assertEquals(
                java.util.Map.of(OwnerProcessWatchdog.OWNER_PID_PROPERTY, Long.toString(ProcessHandle.current().pid())),
                DirectSourceTestResourcesSession.ownerSystemProperties(false)
            );
            // restartable without the command: the server outlives the launcher, as before
            assertEquals(java.util.Map.of(), DirectSourceTestResourcesSession.ownerSystemProperties(true));
        } finally {
            restore("pyronaut.dev.owner-pid", previousOwner);
        }
    }

    private static void restore(String property, String previous) {
        if (previous == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, previous);
        }
    }

    @Test
    void attachesWithoutStoppingAnExternalServer(@TempDir Path projectRoot) throws Exception {
        RecordingServerManager manager = new RecordingServerManager();
        manager.running = true;
        List<String> output = new CopyOnWriteArrayList<>();
        Path settingsDirectory = projectRoot.resolve(".micronaut/test-resources");
        ServerUtils.writeServerSettings(
            settingsDirectory,
            new ServerSettings(8123, "external-token", 25, null)
        );

        DirectSourceTestResourcesSession session =
            DirectSourceTestResourcesSession.open(projectRoot, manager, output::add);

        assertFalse(session.owned());
        assertTrue(output.contains("[test-resources] attach external server"), output.toString());
        assertEquals("external-token", session.clientProperties().get(
            "micronaut.test.resources.server.access.token"
        ));
        assertEquals("25", session.clientProperties().get(
            "micronaut.test.resources.server.client.read.timeout"
        ));
        session.close();
        assertEquals(0, manager.stopCalls);
        assertTrue(Files.exists(settingsDirectory.resolve("test-resources.properties")));
    }

    private static void awaitOutput(List<String> output, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (output.stream().anyMatch(line -> line.contains(expected))) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(output.stream().anyMatch(line -> line.contains(expected)), output.toString());
    }

    @Test
    void startupFailureStopsOnlyTheServerWithTheRequestedToken(@TempDir Path projectRoot) {
        RecordingServerManager manager = new RecordingServerManager();
        manager.failStart = true;

        assertThrows(IOException.class, () ->
            DirectSourceTestResourcesSession.open(projectRoot, manager)
        );

        assertEquals(1, manager.stopCalls);
        assertFalse(Files.exists(projectRoot.resolve(".micronaut/test-resources/test-resources.properties")));
    }

    @Test
    void aStartupFailureWhoseStopFailsKeepsTheSettingsOfAServerThatMayRun(@TempDir Path projectRoot) {
        // the server answers the stop with an error and runs on: its port and token are what a later stop needs
        RecordingServerManager manager = new RecordingServerManager();
        manager.failStart = true;
        manager.stopFailure = new IOException("Internal Server Error");

        assertThrows(IOException.class, () -> DirectSourceTestResourcesSession.open(projectRoot, manager));

        assertEquals(1, manager.stopCalls);
        assertTrue(Files.exists(projectRoot.resolve(".micronaut/test-resources/test-resources.properties")));
    }

    @Test
    void aStartupFailureWhoseServerRefusesTheStopRemovesItsSettings(@TempDir Path projectRoot) {
        // nothing listens where the server did: it is gone, and so are its settings
        RecordingServerManager manager = new RecordingServerManager();
        manager.failStart = true;
        manager.stopFailure = new java.net.ConnectException("Connection refused");

        assertThrows(IOException.class, () -> DirectSourceTestResourcesSession.open(projectRoot, manager));

        assertEquals(1, manager.stopCalls);
        assertFalse(Files.exists(projectRoot.resolve(".micronaut/test-resources/test-resources.properties")));
    }

    @Test
    void startupFailureDoesNotStopAConcurrentExternalServer(@TempDir Path projectRoot) {
        RecordingServerManager manager = new RecordingServerManager();
        manager.failStart = true;
        manager.externalTokenOnStart = true;

        assertThrows(IOException.class, () ->
            DirectSourceTestResourcesSession.open(projectRoot, manager)
        );

        assertEquals(0, manager.stopCalls);
        assertTrue(Files.exists(projectRoot.resolve(".micronaut/test-resources/test-resources.properties")));
    }

    @Test
    void malformedPyprojectFallsBackToDefaultTimeoutAndSetsIdleTimeout(@TempDir Path projectRoot) throws Exception {
        Files.writeString(projectRoot.resolve("pyproject.toml"), "[invalid toml");
        RecordingServerManager manager = new RecordingServerManager();

        try (DirectSourceTestResourcesSession session =
                 DirectSourceTestResourcesSession.open(projectRoot, manager, line -> { })) {
            assertEquals(String.valueOf(DirectSourceTestResourcesSession.DEFAULT_CLIENT_TIMEOUT_SECONDS),
                session.clientProperties().get("micronaut.test.resources.server.client.read.timeout"));
            assertEquals(Integer.valueOf(60), manager.lastIdleTimeoutMinutes);
        }
    }

    @Test
    void closeLeavesTheServerOfAnotherCommandRunning(@TempDir Path projectRoot) throws Exception {
        RecordingServerManager manager = new RecordingServerManager();
        Path settingsDirectory = projectRoot.resolve(".micronaut/test-resources");
        DirectSourceTestResourcesSession session = DirectSourceTestResourcesSession.open(projectRoot, manager, line -> { });
        // the server of this session ended, and another command started one of its own in the same directory
        ServerUtils.writeServerSettings(settingsDirectory, new ServerSettings(9124, "token-of-another-command", null, null));

        session.close();

        assertEquals(0, manager.stopCalls);
        assertEquals(9124, ServerUtils.readServerSettings(settingsDirectory).orElseThrow().getPort());
    }

    @Test
    void closeSaysWhyTheServerDidNotStopUnlessItWasGoneAlready(@TempDir Path projectRoot) throws Exception {
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        java.io.PrintStream originalErr = System.err;
        System.setErr(new java.io.PrintStream(err, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            RecordingServerManager manager = new RecordingServerManager();
            manager.stopFailure = new java.net.ConnectException("Connection refused");
            DirectSourceTestResourcesSession.open(projectRoot.resolve("gone"), manager, line -> { }).close();
            assertEquals("", err.toString(java.nio.charset.StandardCharsets.UTF_8));
            assertFalse(Files.exists(projectRoot.resolve("gone/.micronaut/test-resources/test-resources.properties")));

            // a server that answers the stop with an error runs on, and keeps the port and token a later stop needs
            manager = new RecordingServerManager();
            manager.stopFailure = new IOException("the server answered 500");
            RecordingServerManager failingManager = manager;
            Path failing = projectRoot.resolve("failing");
            Path settings = failing.resolve(".micronaut/test-resources/test-resources.properties");
            DirectSourceTestResourcesSession.open(failing, manager, line -> { }).close();
            assertTrue(err.toString(java.nio.charset.StandardCharsets.UTF_8)
                .contains("Unable to stop direct-source Test Resources server: the server answered 500"), err::toString);
            assertTrue(manager.running);
            assertEquals(manager.startedToken, ServerUtils.readServerSettings(settings.getParent()).flatMap(ServerSettings::getAccessToken).orElseThrow());

            // as does one whose connection closed before it answered the stop, and which runs on
            manager = new RecordingServerManager();
            manager.stopFailure = new IOException("Connection reset");
            Path dropped = projectRoot.resolve("dropped");
            Path droppedSettings = dropped.resolve(".micronaut/test-resources/test-resources.properties");
            DirectSourceTestResourcesSession.open(dropped, manager, line -> { }).close();
            assertTrue(err.toString(java.nio.charset.StandardCharsets.UTF_8)
                .contains("Unable to stop direct-source Test Resources server: Connection reset, and the server still runs"), err::toString);
            assertTrue(manager.running);
            assertTrue(Files.exists(droppedSettings));

            // where it ended as it closed the connection, it is gone, with its settings
            manager = new RecordingServerManager();
            manager.stopFailure = new IOException("Connection reset");
            manager.endsAsTheConnectionCloses = true;
            Path ended = projectRoot.resolve("ended");
            DirectSourceTestResourcesSession.open(ended, manager, line -> { }).close();
            assertFalse(manager.running);
            assertFalse(Files.exists(ended.resolve(".micronaut/test-resources/test-resources.properties")));

            // and the stop is tried again with them
            manager = failingManager;
            manager.stopFailure = null;
            int exit = new picocli.CommandLine(new PyronautTestResourcesServerMain(io.micronaut.pyronaut.config.model.python.PythonProject.reader(), manager))
                .execute("stop", "--project-dir", failing.toString());
            assertEquals(0, exit);
            assertEquals(2, manager.stopCalls);
            assertFalse(manager.running);
            assertFalse(Files.exists(settings));
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    void openAttachesToNoListenerWhoseAnswerIsCutShort(@TempDir Path projectRoot) throws Exception {
        com.sun.net.httpserver.HttpServer listener = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicReference<String> answer = new java.util.concurrent.atomic.AtomicReference<>();
        listener.createContext("/requirements/entries", exchange -> {
            byte[] body = answer.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        listener.start();
        try {
            // stale settings name a port where something else answers with what starts as a list of entries: cut
            // short, or with an escape JSON has not, one of them with fullwidth digits
            for (String body : List.of("[\"datasources.default.url\"", "[\"datasources.\\u12\"]", "[\"datasources\\.default\"]",
                "[\"datasources.\\u\uFF10\uFF10\uFF14\uFF11\"]")) {
                answer.set(body);
                Path project = Files.createDirectories(projectRoot.resolve("project-" + body.length()));
                ServerUtils.writeServerSettings(project.resolve(".micronaut/test-resources"),
                    new ServerSettings(listener.getAddress().getPort(), "stale-token", null, null));
                List<String> output = new CopyOnWriteArrayList<>();
                // it is not attached to: a server of its own is started, which fails here for want of its classpath
                assertThrows(Exception.class, () -> DirectSourceTestResourcesSession.open(
                    project, new PyronautTestResourcesServerMain.DefaultServerManager(), output::add), body);
                assertFalse(output.contains("[test-resources] attach external server"), body + " " + output);
                assertTrue(output.contains("[test-resources] start owned server"), body + " " + output);
            }
        } finally {
            listener.stop(0);
        }
    }

    @Test
    void aServerWhoseStopWasDroppedAndThatAnswersNoStatusKeepsItsSettings(@TempDir Path projectRoot) throws Exception {
        com.sun.net.httpserver.HttpServer listener = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        // the stop is dropped before it is answered, and the server, still up, answers it is unavailable
        listener.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/requirements/entries")) {
                exchange.sendResponseHeaders(503, -1);
            }
            exchange.close();
        });
        listener.start();
        int port = listener.getAddress().getPort();
        PyronautTestResourcesServerMain.DefaultServerManager probing = new PyronautTestResourcesServerMain.DefaultServerManager();
        PyronautTestResourcesServerMain.ServerManager manager = new PyronautTestResourcesServerMain.ServerManager() {
            @Override
            public PyronautTestResourcesServerMain.ServerStatus start(PyronautTestResourcesServerMain.ServerStartRequest request)
                throws IOException {
                ServerUtils.writeServerSettings(request.settingsDir(), new ServerSettings(port, request.accessToken(), null, null));
                return new PyronautTestResourcesServerMain.ServerStatus(true, port, "http://localhost:" + port);
            }

            @Override
            public PyronautTestResourcesServerMain.ServerStatus status(Path settingsDir) {
                return probing.status(settingsDir);
            }

            @Override
            public boolean stop(Path settingsDir) throws IOException {
                return probing.stop(settingsDir);
            }

            @Override
            public boolean hasStopped(Path settingsDir) {
                return probing.hasStopped(settingsDir);
            }
        };
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        java.io.PrintStream originalErr = System.err;
        System.setErr(new java.io.PrintStream(err, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            DirectSourceTestResourcesSession session = DirectSourceTestResourcesSession.open(projectRoot, manager, line -> { });
            assertTrue(session.owned());
            assertFalse(probing.status(projectRoot.resolve(".micronaut/test-resources")).running());
            session.close();
            assertTrue(err.toString(java.nio.charset.StandardCharsets.UTF_8).contains("and the server still runs"), err::toString);
            assertEquals(port, ServerUtils.readServerSettings(projectRoot.resolve(".micronaut/test-resources")).orElseThrow().getPort());
        } finally {
            System.setErr(originalErr);
            listener.stop(0);
        }
        // once nothing listens on the port, the server is gone
        assertTrue(probing.hasStopped(projectRoot.resolve(".micronaut/test-resources")));
    }

    private static final class RecordingServerManager implements PyronautTestResourcesServerMain.ServerManager {
        private boolean running;
        private int stopCalls;
        private int startCalls;
        private PyronautTestResourcesServerMain.ServerStartRequest lastStartRequest;
        private String startedToken;
        private Integer lastIdleTimeoutMinutes;
        private boolean failStart;
        private boolean externalTokenOnStart;
        private IOException stopFailure;
        // whether the server ends as the connection of a stop that fails closes
        private boolean endsAsTheConnectionCloses;

        @Override
        public PyronautTestResourcesServerMain.ServerStatus start(
            PyronautTestResourcesServerMain.ServerStartRequest request
        ) throws IOException {
            running = true;
            startCalls++;
            lastStartRequest = request;
            startedToken = request.accessToken();
            lastIdleTimeoutMinutes = request.idleTimeoutMinutes();
            String persistedToken = externalTokenOnStart ? "external-token" : startedToken;
            ServerUtils.writeServerSettings(
                request.settingsDir(),
                new ServerSettings(9123, persistedToken, request.clientTimeout(), null)
            );
            Files.writeString(request.portFile(), "9123");
            if (failStart) {
                throw new IOException("startup failed");
            }
            return new PyronautTestResourcesServerMain.ServerStatus(true, 9123, "http://localhost:9123");
        }

        @Override
        public PyronautTestResourcesServerMain.ServerStatus status(Path settingsDir) {
            return running
                ? new PyronautTestResourcesServerMain.ServerStatus(true, 8123, "http://localhost:8123")
                : new PyronautTestResourcesServerMain.ServerStatus(false, -1, "");
        }

        @Override
        public boolean hasStopped(Path settingsDir) {
            return !running;
        }

        @Override
        public boolean stop(Path settingsDir) throws IOException {
            stopCalls++;
            // a server that refuses the connection is gone, and one that answers with an error runs on
            if (stopFailure != null && !(stopFailure instanceof java.net.ConnectException) && !endsAsTheConnectionCloses) {
                throw stopFailure;
            }
            running = false;
            if (stopFailure != null) {
                throw stopFailure;
            }
            // the build tools delete the settings of a server they stopped
            Files.deleteIfExists(settingsDir.resolve(ServerUtils.PROPERTIES_FILE_NAME));
            return true;
        }
    }
}
