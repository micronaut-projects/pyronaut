package io.micronaut.pyronaut.testresources;

import io.micronaut.pyronaut.config.model.PyprojectModelReader;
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

    @TempDir
    Path tempDir;

    @Test
    void startDelegatesAndUsesProjectSettingsDirectoryByDefault() throws Exception {
        Path project = prepareProject("""
            [tool.pyronaut.testResources]
            startupOptimization = "none"
            """);

        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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

        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);
        int exit = new CommandLine(command).execute("status", "--project-dir", project.toString());

        assertEquals(0, exit);
    }

    @Test
    void invalidActionReturnsUsageErrorAndListsValidActions() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);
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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

        int exit = new CommandLine(command).execute(
            "start", "--project-dir", project.toString(), "--owner-token", "owner-123", "--owner-pid", "4242"
        );

        assertEquals(0, exit);
        assertEquals("4242", manager.lastStartRequest.systemProperties().get(OwnerProcessWatchdog.OWNER_PID_PROPERTY));
        assertEquals("on", manager.lastStartRequest.systemProperties().get("custom.flag"));

        RecordingServerManager shared = new RecordingServerManager();
        new CommandLine(new PyronautTestResourcesServerMain(new PyprojectModelReader(), shared))
            .execute("start", "--project-dir", project.toString());
        assertFalse(shared.lastStartRequest.systemProperties().containsKey(OwnerProcessWatchdog.OWNER_PID_PROPERTY));
    }

    @Test
    void killSwitchSkipsServerStartup() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(
            new PyprojectModelReader(),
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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);
        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString(), "--owner-token", "wrong-token");

        assertEquals(0, exit);
        assertEquals(0, manager.stopInvocations);
        assertTrue(Files.exists(sessionFile));
    }

    @Test
    void stopSkipsWhenOwnerTokenProvidedButNoSessionExists() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

        int exit = new CommandLine(command).execute("stop", "--project-dir", project.toString(), "--owner-token", "owner-expected");

        assertEquals(0, exit);
        assertEquals(0, manager.stopInvocations);
    }

    @Test
    void stopWithoutOwnerTokenAllowsManualStopWithoutSessionFile() throws Exception {
        Path project = prepareProject("");
        RecordingServerManager manager = new RecordingServerManager();
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);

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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);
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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);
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
        PyronautTestResourcesServerMain command = new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager);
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
                exit = new CommandLine(new PyronautTestResourcesServerMain(new PyprojectModelReader(), manager))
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
    }
}
