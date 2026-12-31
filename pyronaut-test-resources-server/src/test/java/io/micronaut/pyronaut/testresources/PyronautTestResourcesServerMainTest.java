package io.micronaut.pyronaut.testresources;

import io.micronaut.pyronaut.config.model.python.PythonProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PyronautTestResourcesServerMainTest {
    private static final String TEST_RESOURCES_TYPE = "application/x-test-resources+binary";

    @TempDir
    Path tempDir;

    @Test
    void startDelegatesAndUsesProjectSettingsDirectoryByDefault() throws Exception {
        Path project = prepareProject("""
            [tool.pyronaut.testResources]
            startupOptimization = "none"
            """);

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute("start", "--project-dir", project.toString());

        assertEquals(0, exit);
        assertEquals(project.resolve(".micronaut/test-resources").toAbsolutePath().normalize(), manager.lastStartRequest.settingsDir());
        assertEquals(project.resolve(".micronaut/test-resources/logs").toAbsolutePath().normalize(), manager.lastStartRequest.logsDir());
        assertEquals(
            project.resolve("__pyronaut__/resolved-test-resources-server-dependencies").toAbsolutePath().normalize(),
            manager.lastStartRequest.classpathManifest()
        );
    }

    @Test
    void aProjectWithoutPyprojectGetsTheDefaultClientTimeout() throws Exception {
        // External builds and direct-source projects have no pyproject.toml. A cold image pull takes minutes, so
        // they get the same 600-second client timeout as a project that leaves it unset.
        Path project = Files.createDirectories(tempDir.resolve("direct-source"));
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute("start", "--project-dir", project.toString());

        assertEquals(0, exit);
        assertEquals(600, manager.lastStartRequest.clientTimeout());
        assertEquals(DirectSourceTestResourcesSession.DEFAULT_CLIENT_TIMEOUT_SECONDS, manager.lastStartRequest.clientTimeout());
    }

    @Test
    void statusReportsStoppedWhenNoServerSettings() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        manager.status = new PyronautTestResourcesServerMain.ServerStatus(false, -1, "");

        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);
        int exit = new CommandLine(command).execute("status", "--project-dir", project.toString());

        assertEquals(0, exit);
    }

    @Test
    void invalidActionReturnsUsageErrorAndListsValidActions() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        int exit;
        try {
            exit = new CommandLine(command).execute("restart", "--project-dir", project.toString());
        } finally {
            System.setErr(originalErr);
        }

        assertEquals(CommandLine.ExitCode.USAGE, exit);
        assertTrue(stderr.toString(StandardCharsets.UTF_8).contains("start|stop|status"));
        assertNull(manager.lastStartRequest);
        assertEquals(0, manager.stopInvocations);
    }

    @Test
    void startDoesNotEnableCdsWhenTestResourcesAreUnconfigured() throws Exception {
        Path project = prepareProject("");

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute("start", "--project-dir", project.toString());

        assertEquals(0, exit);
        assertNull(manager.lastStartRequest.cdsDir());
    }

    @Test
    void startDoesNotEnableCdsByDefaultWhenTestResourcesAreConfigured() throws Exception {
        Path project = prepareProject("""
            [tool.pyronaut.testResources]
            enabled = true
            """);

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute("start", "--project-dir", project.toString());

        assertEquals(0, exit);
        assertNull(manager.lastStartRequest.cdsDir());
    }

    @Test
    void leydenModeFallsBackToCdsDirectory() throws Exception {
        Path project = prepareProject("""
            [tool.pyronaut.testResources]
            startupOptimization = "leyden"
            leydenJvmArgs = ["--enable-preview"]
            """);

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);
        int exit = new CommandLine(command).execute("start", "--project-dir", project.toString());

        assertEquals(0, exit);
        assertTrue(manager.lastStartRequest.cdsDir().toString().contains("__pyronaut__/test-resources-cds"));
    }

    @Test
    void startUsesConfiguredLogsDirectoryWhenPresent() throws Exception {
        Path project = prepareProject("""
            [tool.pyronaut.testResources]
            startupOptimization = "none"
            logsDir = "var/custom-test-resources-logs"
            """);

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute("start", "--project-dir", project.toString());

        assertEquals(0, exit);
        assertEquals(project.resolve("var/custom-test-resources-logs").toAbsolutePath().normalize(), manager.lastStartRequest.logsDir());
    }

    @Test
    void classpathEntriesCombineWrapperAndResolvedManifest() throws Exception {
        Path manifest = tempDir.resolve("resolved-test-resources-server-dependencies");
        Path projectLoggingApi = tempDir.resolve("project-libs/logging-api.jar").toAbsolutePath().normalize();
        Path inferredProvider = tempDir.resolve("project-libs/test-resources-provider.jar").toAbsolutePath().normalize();
        Path inferredDriver = tempDir.resolve("project-libs/database-driver.jar").toAbsolutePath().normalize();
        Files.createDirectories(projectLoggingApi.getParent());
        Files.createDirectories(tempDir.resolve("sdk"));
        for (Path entry : List.of(projectLoggingApi, inferredProvider, inferredDriver)) {
            Files.writeString(entry, "");
        }
        Files.writeString(
            manifest,
            String.join(
                System.lineSeparator(),
                projectLoggingApi.toString(),
                inferredProvider.toString(),
                inferredDriver.toString()
            ) + System.lineSeparator(),
            java.nio.charset.StandardCharsets.UTF_8
        );

        Path serverLoggingApi = tempDir.resolve("sdk/logging-api.jar").toAbsolutePath().normalize();
        Path serverLoggingBackend = tempDir.resolve("sdk/logging-backend.jar").toAbsolutePath().normalize();
        Path serverCore = tempDir.resolve("sdk/micronaut-core.jar").toAbsolutePath().normalize();
        for (Path entry : List.of(serverLoggingApi, serverLoggingBackend, serverCore)) {
            Files.writeString(entry, "");
        }

        List<File> entries = PyronautTestResourcesServerMain.DefaultServerManager.classpathEntries(
            manifest,
            List.of(serverLoggingApi.toString(), serverLoggingBackend.toString(), serverCore.toString(), inferredProvider.toString())
        );

        assertEquals(serverLoggingApi.toRealPath().toFile(), entries.get(0));
        assertEquals(serverLoggingBackend.toRealPath().toFile(), entries.get(1));
        assertEquals(serverCore.toRealPath().toFile(), entries.get(2));
        assertEquals(inferredProvider.toRealPath().toFile(), entries.get(3));
        assertEquals(projectLoggingApi.toRealPath().toFile(), entries.get(4));
        assertEquals(inferredDriver.toRealPath().toFile(), entries.get(5));
        assertEquals(6, entries.size());
    }

    @Test
    void classpathEntriesRejectStaleManifestEntries() throws Exception {
        Path wrapper = Files.writeString(tempDir.resolve("micronaut-pyronaut-test-resources-server.jar"), "");
        Path missing = tempDir.resolve("missing-server-runtime.jar");
        Path manifest = tempDir.resolve("resolved-test-resources-server-dependencies");
        Files.writeString(manifest, missing.toString());

        IllegalStateException failure = assertThrows(
            IllegalStateException.class,
            () -> PyronautTestResourcesServerMain.DefaultServerManager.classpathEntries(
                manifest,
                List.of(wrapper.toString())
            )
        );

        assertTrue(failure.getMessage().contains(missing.toString()));
        assertTrue(failure.getMessage().contains("pyronaut install"));
    }

    @Test
    void ownerTokenOptionIsAcceptedForOrchestratorCompatibility() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute(
            "start",
            "--project-dir",
            project.toString(),
            "--owner-token",
            "owner-123"
        );

        assertEquals(0, exit);
        assertTrue(manager.lastStartRequest != null);
    }

    @Test
    void ownerPidMakesTheServerWatchItsOwner() throws Exception {
        Path project = prepareProject("""
            [tool.pyronaut.test-resources.server-system-properties]
            "custom.flag" = "on"
            """);
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute(
            "start", "--project-dir", project.toString(), "--owner-token", "owner-123", "--owner-pid", "4242"
        );

        assertEquals(0, exit);
        assertEquals("4242", manager.lastStartRequest.systemProperties().get(OwnerProcessWatchdog.OWNER_PID_PROPERTY));
        assertEquals("on", manager.lastStartRequest.systemProperties().get("custom.flag"));

        RecordingServerManager shared = new RecordingServerManager();
        new CommandLine(new PyronautTestResourcesServerMain(PythonProject.reader(), shared))
            .execute("start", "--project-dir", project.toString());
        assertFalse(shared.lastStartRequest.systemProperties().containsKey(OwnerProcessWatchdog.OWNER_PID_PROPERTY));
    }

    @Test
    void killSwitchSkipsServerStartup() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(
            PythonProject.reader(),
            manager,
            name -> "PYRONAUT_TEST_RESOURCES_DISABLED".equals(name) ? "true" : null
        );

        int exit = new CommandLine(command).execute("start", "--project-dir", project.toString());

        assertEquals(0, exit);
        assertTrue(manager.lastStartRequest == null);
    }

    @Test
    void stopSkipsWhenOwnerTokenDoesNotMatchPersistedSession() throws Exception {
        Path project = prepareProject("");
        Path sessionFile = project.resolve("__pyronaut__").resolve("test-resources-session.json");
        Files.createDirectories(sessionFile.getParent());
        Files.writeString(
            sessionFile,
            """
                {
                  "ownerToken": "owner-expected",
                  "ownerPid": 1,
                  "ownerCommand": "pyronaut run",
                  "startedAt": 1
                }
                """,
            java.nio.charset.StandardCharsets.UTF_8
        );

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);
        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString(), "--owner-token", "wrong-token");

        assertEquals(0, exit);
        assertEquals(0, manager.stopInvocations);
        assertTrue(Files.exists(sessionFile));
    }

    @Test
    void stopSkipsWhenOwnerTokenProvidedButNoSessionExists() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString(), "--owner-token", "owner-expected");

        assertEquals(0, exit);
        assertEquals(0, manager.stopInvocations);
    }

    @Test
    void stopWithoutOwnerTokenAllowsManualStopWithoutSessionFile() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString());

        assertEquals(0, exit);
        assertEquals(1, manager.stopInvocations);
    }

    @Test
    void stopsOwnedDirectSourceServerWithoutPyproject() throws Exception {
        Path project = tempDir.resolve("direct-source");
        Path sessionFile = project.resolve("__pyronaut__").resolve("test-resources-session.json");
        Files.createDirectories(sessionFile.getParent());
        Files.writeString(sessionFile, "{\"ownerToken\": \"owner-expected\", \"ownerCommand\": \"direct-source\"}\n");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);

        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString(), "--owner-token", "owner-expected");

        assertEquals(0, exit);
        assertEquals(1, manager.stopInvocations);
        assertFalse(Files.exists(sessionFile));
    }

    @Test
    void stopDeletesSessionWhenOwnerTokenMatches() throws Exception {
        Path project = prepareProject("");
        Path sessionFile = project.resolve("__pyronaut__").resolve("test-resources-session.json");
        Files.createDirectories(sessionFile.getParent());
        Files.writeString(
            sessionFile,
            """
                {
                  "ownerToken": "owner-expected",
                  "ownerPid": 1,
                  "ownerCommand": "pyronaut run",
                  "startedAt": 1
                }
                """,
            java.nio.charset.StandardCharsets.UTF_8
        );

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);
        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString(), "--owner-token", "owner-expected");

        assertEquals(0, exit);
        assertEquals(1, manager.stopInvocations);
        assertTrue(!Files.exists(sessionFile));
    }

    @Test
    void stopDeletesServerSettingsFilesWhenOwnerTokenMatches() throws Exception {
        Path project = prepareProject("");
        Path sessionFile = project.resolve("__pyronaut__").resolve("test-resources-session.json");
        Path settingsDir = project.resolve(".micronaut").resolve("test-resources");
        Path portFile = settingsDir.resolve("server.port");
        Path propertiesFile = settingsDir.resolve("test-resources.properties");
        Files.createDirectories(sessionFile.getParent());
        Files.createDirectories(settingsDir);
        Files.writeString(
            sessionFile,
            """
                {
                  "ownerToken": "owner-expected",
                  "ownerPid": 1,
                  "ownerCommand": "pyronaut run",
                  "startedAt": 1
                }
                """,
            java.nio.charset.StandardCharsets.UTF_8
        );
        Files.writeString(portFile, "18080\n", java.nio.charset.StandardCharsets.UTF_8);
        Files.writeString(propertiesFile, "server.uri=http\\://localhost\\:18080\n", java.nio.charset.StandardCharsets.UTF_8);

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);
        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString(), "--owner-token", "owner-expected");

        assertEquals(0, exit);
        assertEquals(1, manager.stopInvocations);
        assertFalse(Files.exists(portFile));
        assertFalse(Files.exists(propertiesFile));
    }

    @Test
    void stopTreatsConnectionRefusedAsAlreadyStoppedAndCleansState() throws Exception {
        Path project = prepareProject("");
        Path sessionFile = project.resolve("__pyronaut__").resolve("test-resources-session.json");
        Path settingsDir = project.resolve(".micronaut").resolve("test-resources");
        Path portFile = settingsDir.resolve("server.port");
        Path propertiesFile = settingsDir.resolve("test-resources.properties");
        Files.createDirectories(sessionFile.getParent());
        Files.createDirectories(settingsDir);
        Files.writeString(
            sessionFile,
            """
                {
                  "ownerToken": "owner-expected",
                  "ownerPid": 1,
                  "ownerCommand": "pyronaut run",
                  "startedAt": 1
                }
                """,
            java.nio.charset.StandardCharsets.UTF_8
        );
        Files.writeString(portFile, "18080\n", java.nio.charset.StandardCharsets.UTF_8);
        Files.writeString(propertiesFile, "server.uri=http\\://localhost\\:18080\n", java.nio.charset.StandardCharsets.UTF_8);

        RecordingServerManager manager = new RecordingServerManager();
        manager.stopError = new ConnectException("Connection refused");
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(PythonProject.reader(), manager);
        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString(), "--owner-token", "owner-expected");

        assertEquals(0, exit);
        assertEquals(1, manager.stopInvocations);
        assertFalse(Files.exists(sessionFile));
        assertFalse(Files.exists(portFile));
        assertFalse(Files.exists(propertiesFile));
    }

    @Test
    void stopTreatsAConnectionClosedByTheStoppingServerAsStopped() throws Exception {
        Path project = prepareProject("");
        Path settingsDir = project.resolve(".micronaut/test-resources");
        Files.createDirectories(settingsDir);
        Path propertiesFile = settingsDir.resolve("test-resources.properties");
        Files.writeString(propertiesFile, "server.uri=http\\://localhost\\:18080\n", StandardCharsets.UTF_8);

        for (IOException closed : List.of(
            new java.net.SocketException("Unexpected end of file from server"),
            new IOException("stop request failed", new java.net.SocketException("Connection reset")))) {
            RecordingServerManager manager = new RecordingServerManager();
            manager.stopError = closed;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PrintStream previous = System.out;
            int exit;
            try {
                System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
                exit = new CommandLine(new PyronautTestResourcesServerMain(PythonProject.reader(), manager))
                    .execute("stop", "--project-dir", project.toString());
            } finally {
                System.setOut(previous);
            }

            assertEquals(0, exit, closed.toString());
            assertEquals(1, manager.stopInvocations);
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("stopped"), out.toString(StandardCharsets.UTF_8));
            assertFalse(out.toString(StandardCharsets.UTF_8).contains("already-stopped"));
        }
    }

    @Test
    void sharedServerStillUsesAccessTokenAndKeepsTheSharedDirectoryOnStop() throws Exception {
        Path project = prepareProject("""
            [tool.pyronaut.testResources]
            sharedServer = true
            sharedServerNamespace = "shared-test-ns"
            explicitPort = 18099
            """);
        // the settings of the namespace, in a directory of this test and not under the home of whoever runs it
        Path sharedDir = Files.createDirectories(tempDir.resolve("home/.micronaut/test-resources-shared-test-ns"));
        java.util.function.Function<String, Path> sharedSettings = namespace -> sharedDir;

        RecordingServerManager manager = new RecordingServerManager();
        int startExit = new CommandLine(new PyronautTestResourcesServerMain(PythonProject.reader(), manager, System::getenv, sharedSettings))
            .execute("start", "--project-dir", project.toString());
        assertEquals(0, startExit);
        assertEquals(sharedDir, manager.lastStartRequest.settingsDir());
        assertTrue(manager.lastStartRequest.accessToken() != null && !manager.lastStartRequest.accessToken().isBlank());

        // the real stop: the build tools ask the server to stop and delete its settings; the shared directory stays
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        List<String> stopped = new java.util.concurrent.CopyOnWriteArrayList<>();
        server.createContext("/stop", exchange -> {
            stopped.add(exchange.getRequestHeaders().getFirst("Access-Token"));
            exchange.sendResponseHeaders(200, 1);
            exchange.getResponseBody().write(0);
            exchange.close();
        });
        server.start();
        try {
            io.micronaut.testresources.buildtools.ServerUtils.writeServerSettings(sharedDir,
                new io.micronaut.testresources.buildtools.ServerSettings(server.getAddress().getPort(), "shared-token", null, null));
            Path otherProjectFile = Files.writeString(sharedDir.resolve("notes.txt"), "of another project");

            int stopExit = new CommandLine(new PyronautTestResourcesServerMain(PythonProject.reader(),
                new PyronautTestResourcesServerMain.DefaultServerManager(), System::getenv, sharedSettings))
                .execute("stop", "--project-dir", project.toString());

            assertEquals(0, stopExit);
            assertEquals(List.of("shared-token"), stopped);
            assertFalse(Files.exists(sharedDir.resolve("test-resources.properties")), "the settings of a stopped server are gone");
            assertTrue(Files.isDirectory(sharedDir));
            assertTrue(Files.exists(otherProjectFile));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void statusVerifiesTestResourcesIdentityAgainstAccessToken() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/requirements/entries", exchange -> {
                String token = exchange.getRequestHeaders().getFirst("Access-Token");
                String accept = exchange.getRequestHeaders().getFirst("Accept");
                byte[] body = new byte[0];
                int code;
                if (accept != null && !accept.contains("*/*") && !accept.contains(TEST_RESOURCES_TYPE)) {
                    // as the controller of 4.3.1 does: it produces its own type alone and refuses a request for another
                    code = 406;
                } else if ("expected-token".equals(token)) {
                    code = 200;
                    exchange.getResponseHeaders().add("Content-Type", TEST_RESOURCES_TYPE);
                    body = new byte[] {'T', 'R', 'B', '1', 0, 1, 2};
                } else {
                    code = 401;
                }
                exchange.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            int port = server.getAddress().getPort();
            assertTrue(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(port, "expected-token"));
            assertFalse(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(port, "wrong-token"));
            assertFalse(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(port, null));

            // the status of a server is that of the one its settings name, which answers with their token
            Path settingsDir = tempDir.resolve("identity-settings");
            PyronautTestResourcesServerMain.DefaultServerManager manager = new PyronautTestResourcesServerMain.DefaultServerManager();
            io.micronaut.testresources.buildtools.ServerUtils.writeServerSettings(settingsDir,
                new io.micronaut.testresources.buildtools.ServerSettings(port, "expected-token", null, null));
            PyronautTestResourcesServerMain.ServerStatus status = manager.status(settingsDir);
            assertTrue(status.running());
            assertEquals("http://localhost:" + port, status.uri());
            io.micronaut.testresources.buildtools.ServerUtils.writeServerSettings(settingsDir,
                new io.micronaut.testresources.buildtools.ServerSettings(port, "wrong-token", null, null));
            assertFalse(manager.status(settingsDir).running());
            assertEquals("", manager.status(settingsDir).uri());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aStartAttachesToTheServerThatRunsForTheSettingsThoughItRefusesJson() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            // as the controller of 4.3.1 does: it answers in its own type to its token, and refuses a request for JSON,
            // which is what the build tools ask a server that runs for
            server.createContext("/requirements/entries", exchange -> {
                String accept = exchange.getRequestHeaders().getFirst("Accept");
                byte[] body = new byte[0];
                int code;
                if (!"theirs".equals(exchange.getRequestHeaders().getFirst("Access-Token"))) {
                    code = 401;
                } else if (accept != null && !accept.contains("*/*") && !accept.contains(TEST_RESOURCES_TYPE)) {
                    code = 406;
                } else {
                    code = 200;
                    exchange.getResponseHeaders().add("Content-Type", TEST_RESOURCES_TYPE);
                    body = new byte[] {'T', 'R', 'B', '1', 1, 5, 0, 0, 0, 0};
                }
                exchange.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            int port = server.getAddress().getPort();
            Path settingsDir = tempDir.resolve("running-settings");
            io.micronaut.testresources.buildtools.ServerUtils.writeServerSettings(settingsDir,
                new io.micronaut.testresources.buildtools.ServerSettings(port, "theirs", 25, null));
            String written = Files.readString(settingsDir.resolve("test-resources.properties"));
            PyronautTestResourcesServerMain.DefaultServerManager manager = new PyronautTestResourcesServerMain.DefaultServerManager(request -> {
                throw new AssertionError("a second server was launched");
            });

            for (Integer explicitPort : java.util.Arrays.asList(null, port)) {
                PyronautTestResourcesServerMain.ServerStatus started = manager.start(new PyronautTestResourcesServerMain.ServerStartRequest(
                    settingsDir, settingsDir.resolve("logs"), settingsDir.resolve("server.port"), tempDir.resolve("no-manifest"),
                    explicitPort, "mine", null, 60, 60, java.util.Map.of(), java.util.Map.of(), false, null));

                assertEquals(port, started.port());
                assertEquals(written, Files.readString(settingsDir.resolve("test-resources.properties")));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aStartAttachesToNoServiceOnThePortThatAnswersOtherwiseThanInTheBinaryType() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicReference<String> type = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<byte[]> answer = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            server.createContext("/requirements/entries", exchange -> {
                byte[] body = answer.get();
                exchange.getResponseHeaders().add("Content-Type", type.get());
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            int port = server.getAddress().getPort();
            Path settingsDir = tempDir.resolve("occupied-settings");
            PyronautTestResourcesServerMain.DefaultServerManager manager = new PyronautTestResourcesServerMain.DefaultServerManager(request -> {
                throw new IllegalStateException("launched");
            });
            // a truncated JSON array, which the build tools are left to check, and the type of test resources with
            // something else than what it writes
            List<java.util.Map.Entry<String, byte[]>> answers = List.of(
                java.util.Map.entry("application/json", "[".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                java.util.Map.entry(TEST_RESOURCES_TYPE, new byte[] {'T', 'R'}),
                java.util.Map.entry(TEST_RESOURCES_TYPE, "<html></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            for (java.util.Map.Entry<String, byte[]> other : answers) {
                type.set(other.getKey());
                answer.set(other.getValue());
                PyronautTestResourcesServerMain.ServerStartRequest request = new PyronautTestResourcesServerMain.ServerStartRequest(
                    settingsDir, settingsDir.resolve("logs"), settingsDir.resolve("server.port"), tempDir.resolve("no-manifest"),
                    port, "mine", null, 60, 60, java.util.Map.of(), java.util.Map.of(), false, null);

                IllegalStateException launched = assertThrows(IllegalStateException.class, () -> manager.start(request), other.getKey());
                assertEquals("launched", launched.getMessage());
                assertFalse(Files.exists(settingsDir.resolve("test-resources.properties")), other.getKey());
                assertFalse(PyronautTestResourcesServerMain.DefaultServerManager.answersInBinary(port, "mine"), other.getKey());
            }

            type.set(TEST_RESOURCES_TYPE);
            answer.set(new byte[] {'T', 'R', 'B', '1', 1, 5, 0, 0, 0, 0});
            assertTrue(PyronautTestResourcesServerMain.DefaultServerManager.answersInBinary(port, "mine"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anAnswerWithoutAnEndIsNoServerOfTestResources() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.ExecutorService answering = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        java.util.concurrent.atomic.AtomicLong pause = new java.util.concurrent.atomic.AtomicLong();
        server.setExecutor(answering);
        server.createContext("/requirements/entries", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", TEST_RESOURCES_TYPE);
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[pause.get() == 0 ? 65_536 : 1];
            System.arraycopy(new byte[] {'T', 'R', 'B', '1'}, 0, chunk, 0, Math.min(4, chunk.length));
            // until whoever asked closes the connection, which fails the write
            while (true) {
                exchange.getResponseBody().write(chunk);
                exchange.getResponseBody().flush();
                java.util.concurrent.locks.LockSupport.parkNanos(pause.get());
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            // as much as it can, and then a byte now and again
            for (long nanos : new long[] {0, 100_000_000}) {
                pause.set(nanos);
                assertFalse(org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(30),
                    () -> PyronautTestResourcesServerMain.DefaultServerManager.answersInBinary(port, "token")));
            }
        } finally {
            server.stop(0);
            answering.shutdownNow();
        }
    }

    @Test
    void anAnswerCutShortOrInAnotherShapeIsNoServerOfTestResources() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicReference<String[]> answer = new java.util.concurrent.atomic.AtomicReference<>();
        server.createContext("/requirements/entries", exchange -> {
            byte[] body = answer.get()[1].getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            exchange.getResponseHeaders().add("Content-Type", answer.get()[0]);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            for (String[] refused : new String[][] {
                {"application/json", "[\"datasources.default.url\""},
                {"application/json", "[\"datasources.default.url\","},
                {"application/json", "[\"datasources.default.url"},
                {"application/json", "[\"a\", 1]"},
                {"application/json", "[\"a\"] trailing"},
                {"application/json", "[\"a\\q\"]"},
                {"application/json", "[\"\\u12\"]"},
                {"application/json", "[\"\\u12G4\"]"},
                // an escape with fullwidth digits, sent in UTF-8
                {"application/json", new String("[\"\\u\uFF10\uFF10\uFF14\uFF11\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.charset.StandardCharsets.ISO_8859_1)},
                {"application/json", "[\"a\\"},
                {"application/json", "[\"\u00ff\"]"},
                {"text/html", "[\"a\"]"},
                {"application/json-patch+json", "[\"a\"]"},
                {"application/x-test-resources+binaryx", "TRB1\u0000"},
                {"application/x-test-resources+binary", "TRB"},
                {"application/x-test-resources+binary", "\u0000\u0001\u0002"},
            }) {
                answer.set(refused);
                assertFalse(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(port, "token"),
                    refused[0] + " " + refused[1]);
            }
            for (String[] accepted : new String[][] {
                {"application/json", " [ ] "},
                {"application/json; charset=utf-8", "[\"a\", \"b \\\" ]\"]\n"},
                {"application/json", "[\"\\u00e9\\n\\/\\\\\"]"},
                {"application/x-test-resources+binary", "TRB1\u0000"},
                {"Application/JSON", "[\"a\"]"},
                {" Application/X-Test-Resources+Binary ; v=1", "TRB1\u0000"},
            }) {
                answer.set(accepted);
                assertTrue(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(port, "token"),
                    accepted[0] + " " + accepted[1]);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aServerThatAnswersAsNoTestResourcesServerDoesIsNotOne() throws Exception {
        assertFalse(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(0, "token"));
        int closed;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        assertFalse(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(closed, "token"));

        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            // a JSON array is what a server of an older version answers with, to a request that accepts JSON alone
            server.createContext("/requirements/entries", exchange -> {
                String accept = exchange.getRequestHeaders().getFirst("Accept");
                if (accept == null || !accept.contains("application/json")) {
                    exchange.sendResponseHeaders(406, -1);
                    exchange.close();
                    return;
                }
                byte[] body = " [\"datasources.default.url\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.createContext("/", exchange -> {
                byte[] body = "<html></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            int port = server.getAddress().getPort();
            assertTrue(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(port, " "));
            server.removeContext("/requirements/entries");
            assertFalse(PyronautTestResourcesServerMain.DefaultServerManager.matchesServerIdentity(port, "token"));
        } finally {
            server.stop(0);
        }
    }

    private Path prepareProject(String additionalPyprojectContent) throws Exception {
        Path project = tempDir.resolve("app");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "demo"

            [tool.pyronaut]
            """ + additionalPyprojectContent);
        return project;
    }

    private static final class RecordingServerManager implements PyronautTestResourcesServerMain.ServerManager {
        private PyronautTestResourcesServerMain.ServerStartRequest lastStartRequest;
        private PyronautTestResourcesServerMain.ServerStatus status = new PyronautTestResourcesServerMain.ServerStatus(true, 18080, "http://localhost:18080");
        private int stopInvocations;
        private IOException stopError;

        @Override
        public PyronautTestResourcesServerMain.ServerStatus start(PyronautTestResourcesServerMain.ServerStartRequest request) {
            this.lastStartRequest = request;
            return status;
        }

        @Override
        public PyronautTestResourcesServerMain.ServerStatus status(Path settingsDir) {
            return status;
        }

        @Override
        public boolean stop(Path settingsDir) throws IOException {
            stopInvocations++;
            if (stopError != null) {
                throw stopError;
            }
            return true;
        }

        @Override
        public boolean hasStopped(Path settingsDir) {
            return !status(settingsDir).running();
        }
    }
}
