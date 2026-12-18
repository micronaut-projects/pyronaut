package io.micronaut.pyronaut.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompilerDaemonTest {

    @Test
    void launchesStandaloneJvmProcessorWithOriginalRuntimeArguments() {
        assertEquals(
            List.of(
                "/jdk/bin/java",
                "-Xmx512m",
                "-cp",
                "processor.jar",
                PyronautProcessorMain.class.getName()
            ),
            CompilerDaemon.daemonCommand(
                "/jdk/bin/java",
                new String[]{
                    "-Xmx512m",
                    "-cp",
                    "processor.jar",
                    PyronautProcessorMain.class.getName(),
                    "--project-dir",
                    "/project"
                },
                false,
                null
            )
        );
    }

    @Test
    void aRecordOfAPortNoDaemonCouldListenOnIsStale(@TempDir Path directory) throws Exception {
        for (String port : List.of("0", "-1", "65536", "70000")) {
            Files.writeString(directory.resolve("daemon.properties"), "port=" + port + "\ntoken=secret\npid=1\nlaunchId=launch\n");
            assertNull(CompilerDaemon.readEndpoint(directory), port);
        }
        Files.writeString(directory.resolve("daemon.properties"), "port=65535\ntoken=secret\npid=1\nlaunchId=launch\n");
        assertEquals(65_535, CompilerDaemon.readEndpoint(directory).port());
    }

    @Test
    void launchesNativeDevelopmentToolThroughProcessCommand() {
        assertEquals(
            List.of("/opt/pyronaut-dev", "process"),
            CompilerDaemon.daemonCommand(
                "/opt/pyronaut-dev",
                new String[]{"process", "--project-dir", "/project"},
                true,
                "process"
            )
        );
    }

    @Test
    void launchesJvmDevelopmentToolThroughProcessCommand() {
        assertEquals(
            List.of(
                "/jdk/bin/java",
                "-cp",
                "pyronaut-dev.jar",
                "io.micronaut.pyronaut.dev.PyronautDevMain",
                "process"
            ),
            CompilerDaemon.daemonCommand(
                "/jdk/bin/java",
                new String[]{
                    "-cp",
                    "pyronaut-dev.jar",
                    "io.micronaut.pyronaut.dev.PyronautDevMain",
                    "process",
                    "--project-dir",
                    "/project"
                },
                false,
                "process"
            )
        );
    }
    @Test
    void aDaemonStopsOnlyWhenAskedWithItsOwnToken(@TempDir Path directory) throws Exception {
        CompletableFuture<Integer> server = CompletableFuture.supplyAsync(() -> CompilerDaemon.runServer(directory));
        CompilerDaemon.Endpoint endpoint = null;
        for (int i = 0; i < 200 && endpoint == null; i++) {
            endpoint = CompilerDaemon.readEndpoint(directory);
            if (endpoint == null) {
                Thread.sleep(25);
            }
        }
        assertNotNull(endpoint, "the daemon wrote its endpoint");
        // a file that names the port with another token, as a forged or stale one would, stops nothing
        CompilerDaemon.Endpoint forged = new CompilerDaemon.Endpoint(endpoint.port(), "not-the-token", ProcessHandle.current().pid(), "other");
        assertFalse(CompilerDaemon.requestShutdown(forged));
        Thread.sleep(200);
        assertFalse(server.isDone());

        assertTrue(CompilerDaemon.requestShutdown(endpoint));
        assertEquals(0, server.get(10, TimeUnit.SECONDS));
    }
}
