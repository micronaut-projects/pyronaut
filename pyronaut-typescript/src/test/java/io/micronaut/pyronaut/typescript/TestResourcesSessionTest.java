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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A session stops the server it launched, and leaves running one it attached to.
 */
class TestResourcesSessionTest {

    @Test
    void aServerTheSessionAttachedToIsLeftRunning(@TempDir Path dir) throws Exception {
        // a server on the project's port, which answers as one of test resources does: the library attaches to it
        // without launching anything, and the session neither owns nor stops it
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> asked = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().getPath());
            byte[] body = "[\"datasources.default.url\"]".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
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
            Map.of("custom.prop", "value"), Map.of(), null, null, null, List.of()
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
        if (Files.getFileStore(dir).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
            assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(argsFile));
        }
    }
}
