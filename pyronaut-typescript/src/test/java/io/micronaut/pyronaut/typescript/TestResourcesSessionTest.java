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

import com.sun.net.httpserver.HttpServer;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.testresources.buildtools.ServerSettings;
import io.micronaut.testresources.buildtools.ServerUtils;
import io.micronaut.testresources.server.TestResourcesService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A session stops the server it launched, and leaves running one it attached to.
 */
class TestResourcesSessionTest {

    private static final String BINARY_TYPE = "application/x-test-resources+binary";
    // an empty list as the server of test resources writes it
    private static final byte[] NO_ENTRIES = {'T', 'R', 'B', '1', 1, 5, 0, 0, 0, 0};

    @Test
    void aServerTheSessionAttachedToIsLeftRunning(@TempDir Path dir) throws Exception {
        // a server on the project's port, which answers as one of test resources does, in its binary type and not in
        // JSON: the session attaches to it without launching anything, and neither owns nor stops it
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> asked = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().getPath());
            String accepted = exchange.getRequestHeaders().getFirst("Accept");
            if (accepted != null && !accepted.contains(BINARY_TYPE) && !accepted.contains("*/*")) {
                exchange.sendResponseHeaders(406, -1);
            } else {
                exchange.getResponseHeaders().add("Content-Type", BINARY_TYPE);
                exchange.sendResponseHeaders(200, NO_ENTRIES.length);
                exchange.getResponseBody().write(NO_ENTRIES);
            }
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            ProjectModel.TestResources configured = new ProjectModel.TestResources(
                true, true, null, port, false, List.of(), null, null, null, null, null, Map.of(), Map.of(), null, null, null, List.of());
            Path jar = Files.writeString(dir.resolve("server.jar"), "");
            TestResourcesSession session = TestResourcesSession.start(dir.resolve("settings"), configured, List.of(jar), dir.resolve("no-java"));

            assertFalse(session.started());
            assertEquals("http://localhost:" + port, session.uri());
            session.stop();
            assertFalse(asked.contains("/stop"), asked.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aProbeFollowsNoRedirectAndReadsTheMediaTypeWhole() throws Exception {
        // a server of test resources, which answers in its type, written in another case and with a parameter
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> tokens = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicReference<String> type = new java.util.concurrent.atomic.AtomicReference<>();
        target.createContext("/", exchange -> {
            tokens.add(String.valueOf(exchange.getRequestHeaders().getFirst("Access-Token")));
            exchange.getResponseHeaders().add("Content-Type", type.get());
            exchange.sendResponseHeaders(200, NO_ENTRIES.length);
            exchange.getResponseBody().write(NO_ENTRIES);
            exchange.close();
        });
        // and a listener on another port that sends what it is asked there
        HttpServer redirecting = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirecting.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://localhost:" + target.getAddress().getPort() + "/requirements/entries");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        target.start();
        redirecting.start();
        try {
            type.set("Application/X-Test-Resources+Binary; v=1");
            assertTrue(TestResourcesSession.answers(target.getAddress().getPort(), "token"));
            tokens.clear();
            assertFalse(TestResourcesSession.answers(redirecting.getAddress().getPort(), "token"));
            assertEquals(List.of(), tokens);
            type.set(BINARY_TYPE + "x");
            assertFalse(TestResourcesSession.answers(target.getAddress().getPort(), "token"));
        } finally {
            redirecting.stop(0);
            target.stop(0);
        }
    }

    @Test
    void aSecondSessionAttachesToTheServerTheFirstLaunchedAndLeavesItsSettings(@TempDir Path dir) throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        // on a port of the server's choosing and on the port of the project: the server answers in its binary type and
        // refuses JSON, which the build tools ask for, and a second command finds it all the same
        for (Integer explicitPort : java.util.Arrays.asList(null, port)) {
            Path settings = dir.resolve("settings-" + explicitPort);
            ProjectModel.TestResources configured = configured(explicitPort, Map.of(), Map.of());
            TestResourcesSession first = TestResourcesSession.start(settings, configured, List.of(serverClasses()), java());
            try {
                assertTrue(first.started());
                String written = Files.readString(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME));

                TestResourcesSession second = TestResourcesSession.start(settings, configured, List.of(serverClasses()), java());

                assertFalse(second.started());
                assertEquals(first.uri(), second.uri());
                assertEquals(first.properties(), second.properties());
                assertEquals(written, Files.readString(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
                // the server was launched once
                assertEquals(1, Files.readAllLines(settings.resolve("server.log")).stream().filter(line -> line.startsWith("fake test resources server")).count());
                second.stop();
                assertEquals(written, Files.readString(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
                assertTrue(TestResourcesSession.running(settings).isPresent());
            } finally {
                first.stop();
            }
            assertFalse(Files.exists(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
        }
    }

    @Test
    void aServerThatDidNotStopKeepsTheSettingsAStopIsTriedAgainWith(@TempDir Path dir) throws Exception {
        // a server that fails to stop the first time it is asked, and runs on: its settings are what stops it later
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicInteger stops = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/stop", exchange -> {
            exchange.sendResponseHeaders(stops.incrementAndGet() == 1 ? 500 : 200, -1);
            exchange.close();
        });
        server.start();
        try {
            Path settings = Files.createDirectories(dir.resolve("settings"));
            ServerSettings mine = new ServerSettings(server.getAddress().getPort(), "mine", null, null);
            ServerUtils.writeServerSettings(settings, mine);
            TestResourcesSession session = new TestResourcesSession(settings, mine, true, null);

            session.stop();

            assertEquals(1, stops.get());
            assertTrue(Files.exists(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));

            session.stop();

            assertEquals(2, stops.get());
            assertFalse(Files.exists(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theServerASessionLaunchedIsEndedWhereTheSettingsCannotBeReadAndTheSettingsStay(@TempDir Path dir) throws Exception {
        // settings the library cannot read: nothing tells whose server they name, so they are left as they are
        Path settings = Files.createDirectories(dir.resolve("settings"));
        Path written = Files.writeString(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME), "server.uri=http://local host:bad\n");
        Path sleeper = Files.writeString(dir.resolve("Sleeper.java"), """
            class Sleeper {
                public static void main(String[] args) throws Exception {
                    Thread.sleep(120_000);
                }
            }
            """);
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), sleeper.toString())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
        try {
            TestResourcesSession session = new TestResourcesSession(settings, new ServerSettings(1, "token", null, null), true, process);

            session.stop();

            assertFalse(process.isAlive());
            assertTrue(Files.exists(written));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void pyronautTestResourcesDisabledTurnsThemOffAsPyronautReadsIt() {
        for (String on : new String[] {"1", "true", "YES", " on "}) {
            assertTrue(MicronautMain.testResourcesDisabled(Map.of("PYRONAUT_TEST_RESOURCES_DISABLED", on)::get), on);
        }
        assertFalse(MicronautMain.testResourcesDisabled(Map.of("PYRONAUT_TEST_RESOURCES_DISABLED", "false")::get));
        assertFalse(MicronautMain.testResourcesDisabled(Map.<String, String>of()::get));
    }

    @Test
    void argfileIncludesNativeAccessRedactsTokenAndQuotesSpaces(@TempDir Path dir) throws Exception {
        Path jar = Files.createDirectories(dir.resolve("path with spaces")).resolve("app.jar");
        ServerUtils.ProcessParameters parameters = new ServerUtils.ProcessParameters() {
            @Override
            public String getMainClass() {
                return "io.micronaut.testresources.server.TestResourcesService";
            }

            @Override
            public Map<String, String> getSystemProperties() {
                return Map.of("micronaut.test.resources.server.access.token", "secret-token");
            }

            @Override
            public List<File> getClasspath() {
                return List.of(jar.toFile());
            }

            @Override
            public List<String> getArguments() {
                return List.of("--port=0");
            }

            @Override
            public List<String> getJvmArguments() {
                return List.of("-Xmx128m");
            }

            @Override
            public boolean isCDSDumpInvocation() {
                return false;
            }
        };
        ProjectModel.TestResources configured = new ProjectModel.TestResources(
            true, true, null, null, false, List.of(), null, null, null, null, null,
            Map.of("custom.prop", "value", "custom.lines", "line\nbreak\r\tend"), Map.of(), null, null, null, List.of()
        );
        List<String> lines = TestResourcesSession.buildArgfileLines(parameters, configured);
        assertTrue(lines.contains("--enable-native-access=ALL-UNNAMED"));
        assertTrue(lines.contains("-Dcustom.prop=value"));
        String redacted = TestResourcesSession.redactSensitiveArgs(lines);
        assertFalse(redacted.contains("secret-token"));
        assertTrue(redacted.contains("<redacted>"));

        Path argsFile = dir.resolve("server.args");
        TestResourcesSession.writeArgfile(argsFile, lines);
        // the launcher reads the path with spaces as one entry of the class path, on every system
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + argsFile, "-XshowSettings:properties", "-version");
        Process launcher = new ProcessBuilder(command).redirectErrorStream(true).start();
        String shown = new String(launcher.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, launcher.waitFor(), shown);
        assertTrue(shown.contains("java.class.path = " + jar.toAbsolutePath().normalize()), shown);
        // a value with a line break in it is one value, not the end of the argument and a main class after it
        assertTrue(shown.contains("custom.lines = line"), shown);
        if (Files.getFileStore(dir).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
            assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(argsFile));
        }
    }

    @Test
    void aSessionLaunchesTheServerTellsTheApplicationWhereItListensAndStopsIt(@TempDir Path dir) throws Exception {
        Path settings = dir.resolve("settings");
        ProjectModel.TestResources configured = configured(null, Map.of("fake.greeting", "hello"), Map.of("FAKE_SERVER_ENV", "of the project"));

        TestResourcesSession session = TestResourcesSession.start(settings, configured, List.of(serverClasses()), java());
        try {
            assertTrue(session.started());
            int port = TestResourcesSession.running(settings).orElseThrow().getPort();
            assertEquals("http://localhost:" + port, session.uri());
            List<String> properties = session.properties();
            assertEquals("-Dmicronaut.test.resources.server.uri=http://localhost:" + port, properties.get(0));
            assertTrue(properties.stream().anyMatch(property -> property.startsWith("-Dmicronaut.test.resources.server.access.token=")), properties::toString);
            assertTrue(properties.contains("-Dmicronaut.test.resources.server.client.read.timeout=90"), properties::toString);
            // the server runs with the settings of the project, and its output is kept
            assertTrue(Files.readString(settings.resolve("server.args")).contains("-Dfake.greeting=hello"));
            assertTrue(Files.readString(settings.resolve("server.log")).contains("environment of the project"));
        } finally {
            session.stop();
        }

        assertTrue(TestResourcesSession.running(settings).isEmpty());
        assertFalse(Files.exists(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
        assertFalse(Files.exists(settings.resolve("server.port")));
        assertFalse(Files.exists(settings.resolve("server.args")));
    }

    @Test
    void aServerOnThePortOfTheProjectIsWaitedForThere(@TempDir Path dir) throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        Path settings = dir.resolve("settings");

        TestResourcesSession session = TestResourcesSession.start(settings, configured(port, Map.of(), Map.of()), List.of(serverClasses()), java());
        try {
            assertTrue(session.started());
            assertEquals("http://localhost:" + port, session.uri());
            assertTrue(ServerUtils.isServerStarted(port));
        } finally {
            session.stop();
        }
        assertFalse(Files.exists(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
    }

    @Test
    void aServerThatEndsAsItStartsFailsTheSessionAndLeavesNoSettings(@TempDir Path dir) throws Exception {
        // a class path without the server: the JVM ends as it starts
        Path empty = Files.createDirectories(dir.resolve("empty"));
        Path settings = dir.resolve("settings");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> TestResourcesSession.start(settings, configured(null, Map.of(), Map.of()), List.of(empty), java()));

        assertTrue(failure.getMessage().contains("The server of test resources did not start"), failure.getMessage());
        assertTrue(failure.getMessage().contains("ended as it started"), failure.getMessage());
        assertFalse(Files.exists(settings.resolve("server.args")));
    }

    @Test
    void aStartOnAPortTakenByAnotherServiceLeavesTheServerThatRunsItsSettings(@TempDir Path dir) throws Exception {
        Path settings = dir.resolve("settings");
        TestResourcesSession first = TestResourcesSession.start(settings, configured(null, Map.of(), Map.of()), List.of(serverClasses()), java());
        com.sun.net.httpserver.HttpServer other = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            other.start();
            String written = Files.readString(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME));
            String arguments = Files.readString(settings.resolve("server.args"));

            // the build tools refuse the port before anything is launched
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> TestResourcesSession.start(settings,
                configured(other.getAddress().getPort(), Map.of(), Map.of()), List.of(serverClasses()), java()));

            assertTrue(failure.getMessage().contains("already in use"), failure.getMessage());
            assertEquals(written, Files.readString(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
            assertEquals(arguments, Files.readString(settings.resolve("server.args")));
            assertTrue(TestResourcesSession.running(settings).isPresent());
        } finally {
            other.stop(0);
            first.stop();
        }
        assertFalse(Files.exists(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
    }

    @Test
    void aServerWhosePortCannotBeReadIsEndedAsTheSessionFails(@TempDir Path dir) throws Exception {
        Path settings = dir.resolve("settings");
        ProjectModel.TestResources configured = configured(null, Map.of("fake.port-file-content", "no port"), Map.of());

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> TestResourcesSession.start(settings, configured, List.of(serverClasses()), java()));

        assertTrue(failure.getMessage().contains("Its output is in " + settings.resolve("server.log")), failure.getMessage());
        assertFalse(Files.exists(settings.resolve("server.port")));
        assertFalse(Files.exists(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
    }

    @Test
    void aSessionWithoutTheClassPathOfTheServerAsksForASync(@TempDir Path dir) {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> TestResourcesSession.start(dir, configured(null, Map.of(), Map.of()), List.of(), java()));

        assertTrue(failure.getMessage().contains("micronaut sync"), failure.getMessage());
    }

    @Test
    void theSettingsOfAServerAnotherCommandStartedAreLeftToIt(@TempDir Path dir) throws Exception {
        Path settings = Files.createDirectories(dir.resolve("settings"));
        ServerUtils.writeServerSettings(settings, new ServerSettings(2, "theirs", null, null));
        TestResourcesSession session = new TestResourcesSession(settings, new ServerSettings(1, "mine", null, null), true, null);

        session.stop();

        assertEquals(2, ServerUtils.readServerSettings(settings).orElseThrow().getPort());
    }

    @Test
    void aSessionThatAttachedStopsNothing(@TempDir Path dir) throws Exception {
        Path settings = Files.createDirectories(dir.resolve("settings"));
        ServerUtils.writeServerSettings(settings, new ServerSettings(1, "mine", null, null));
        TestResourcesSession session = new TestResourcesSession(settings, new ServerSettings(1, "mine", null, null), false, null);

        session.stop();

        assertTrue(Files.exists(settings.resolve(ServerUtils.PROPERTIES_FILE_NAME)));
        assertEquals(List.of("-Dmicronaut.test.resources.server.uri=http://localhost:1", "-Dmicronaut.test.resources.server.access.token=mine"),
            session.properties());
    }

    @Test
    void theArgfileQuotesWhatTheLauncherWouldSplitAndKeepsTheNativeAccessItIsGiven(@TempDir Path dir) throws Exception {
        ServerUtils.ProcessParameters parameters = new ServerUtils.ProcessParameters() {
            @Override
            public String getMainClass() {
                return "io.micronaut.testresources.server.TestResourcesService";
            }

            @Override
            public Map<String, String> getSystemProperties() {
                Map<String, String> properties = new java.util.LinkedHashMap<>();
                properties.put("com.sun.management.jmxremote", null);
                return properties;
            }

            @Override
            public List<File> getClasspath() {
                return List.of();
            }

            @Override
            public List<String> getArguments() {
                return List.of();
            }

            @Override
            public List<String> getJvmArguments() {
                return List.of("--enable-native-access=ALL-UNNAMED", "");
            }
        };

        List<String> lines = TestResourcesSession.buildArgfileLines(parameters, configured(null, Map.of("quoted", "a \"b\" \\c"), Map.of()));

        assertEquals(1, lines.stream().filter(line -> line.startsWith("--enable-native-access")).count(), lines::toString);
        assertTrue(lines.contains("-Dcom.sun.management.jmxremote"), lines::toString);
        Path argsFile = dir.resolve("server.args");
        Files.writeString(argsFile, "left by another run");
        TestResourcesSession.writeArgfile(argsFile, lines);
        List<String> written = Files.readAllLines(argsFile);
        assertTrue(written.contains("\"\""), written::toString);
        assertTrue(written.contains("\"-Dquoted=a \\\"b\\\" \\\\c\""), written::toString);
    }

    private static ProjectModel.TestResources configured(Integer port, Map<String, String> properties, Map<String, String> environment) {
        return new ProjectModel.TestResources(
            true, true, null, port, false, List.of(), 90, null, null, null, 5, properties, environment, null, null, null, List.of());
    }

    // the classes of these tests, among which the server that stands in for that of test resources
    private static Path serverClasses() throws URISyntaxException {
        return Path.of(TestResourcesService.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Path java() {
        return Path.of(System.getProperty("java.home"), "bin", "java");
    }
}
