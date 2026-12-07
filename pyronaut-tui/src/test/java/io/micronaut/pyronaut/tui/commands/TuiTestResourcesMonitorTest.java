package io.micronaut.pyronaut.tui.commands;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micronaut.python.cli.ui.UiController;
import io.micronaut.python.cli.ui.UiController.TestResourcesStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TuiTestResourcesMonitorTest {

    @TempDir
    Path project;

    private final Map<String, Response> responses = new ConcurrentHashMap<>();
    private final Map<String, String> tokens = new ConcurrentHashMap<>();
    private final List<String> logged = new ArrayList<>();
    private HttpServer server;
    private String serverUri;
    private TuiTestResourcesMonitor monitor;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        serverUri = "http://127.0.0.1:" + server.getAddress().getPort();
        monitor = new TuiTestResourcesMonitor();
    }

    @AfterEach
    void stopServer() {
        monitor.close();
        server.stop(0);
    }

    @Test
    void theInsightsEndpointsAreShownWithTheHealthOfTheServer() throws IOException {
        writeSettings(serverUri, "secret");
        respond("/api/test-resources/health", 200, "{\"status\":\"UP\",\"uri\":\"http://localhost:9999\",\"port\":9999}");
        respond("/api/test-resources/containers", 200, "{\"containers\":[{\"name\":\"mysql\",\"status\":\"running\",\"image\":\"mysql:8\"}]}");
        respond("/api/test-resources/properties", 200,
            "{\"properties\":[{\"key\":\"datasources.default.url\",\"value\":\"jdbc:mysql://localhost/db\",\"resolver\":\"mysql\"}]}");
        respond("/api/test-resources/errors", 200, "{\"errors\":[]}");
        UiController controller = new UiController();

        assertTrue(monitor.refreshSnapshot(project, controller, logged::add));

        UiController.TestResourcesSnapshot snapshot = controller.getTestResourcesSnapshot();
        assertEquals(TestResourcesStatus.RUNNING, snapshot.status());
        assertEquals("UP @ http://localhost:9999 (port 9999)", snapshot.healthMessage());
        assertEquals(List.of("mysql [running] image=mysql:8 scope=default"), snapshot.containers());
        assertEquals(List.of("datasources.default.url=jdbc:mysql://localhost/db (mysql/default)"), snapshot.properties());
        assertTrue(snapshot.errors().isEmpty());
        // every request carries the access token of the session
        assertEquals("secret", tokens.get("/api/test-resources/health"));
    }

    @Test
    void theControlPanelFillsInWhatTheInsightsEndpointsLeaveEmpty() throws IOException {
        writeSettings(serverUri, "secret");
        respond("/api/test-resources/health", 200, "{}");
        respond("/api/test-resources/containers", 200, "{\"containers\":[]}");
        respond("/api/test-resources/properties", 200, "{\"properties\":[]}");
        respond("/api/test-resources/errors", 200, "{\"errors\":[]}");
        respond("/control-panel/docker", 200, """
            {"dockerStatus": "RUNNING", "runningContainers": 1,
             "managedContainers": [{"name": "db", "id": "abc", "imageName": "postgres:17"}]}""");
        respond("/control-panel", 200, """
            {"resolvedProperties": [{"property": "redis.uri", "resolvedValue": "redis://localhost:6379"}],
             "errors": [{"property": "kafka.servers", "resolver": "kafka", "message": "no docker"}]}""");
        UiController controller = new UiController();

        assertTrue(monitor.refreshSnapshot(project, controller, logged::add));

        UiController.TestResourcesSnapshot snapshot = controller.getTestResourcesSnapshot();
        assertEquals(TestResourcesStatus.RUNNING, snapshot.status());
        assertEquals("UNKNOWN", snapshot.healthMessage());
        assertEquals(List.of("db [running] image=postgres:17 scope=default id=abc"), snapshot.containers());
        assertEquals(List.of("redis.uri=redis://localhost:6379"), snapshot.properties());
        assertEquals(List.of("kafka.servers [kafka] no docker"), snapshot.errors());
    }

    @Test
    void aFailingHealthEndpointFallsBackToTheControlPanel() throws IOException {
        writeSettings(serverUri, "secret");
        respond("/api/test-resources/health", 500, "{}");
        respond("/control-panel/docker", 200, """
            {"dockerStatus": "RUNNING", "runningContainers": 2,
             "managedContainers": [{"name": "db", "id": "abc", "imageName": "postgres:17"}],
             "startingContainers": [{"imageName": "redis:7"}],
             "pullingContainers": [{"name": "kafka"}]}""");
        respond("/control-panel", 200, "{\"resolvedProperties\": [], \"errors\": []}");
        UiController controller = new UiController();

        assertTrue(monitor.refreshSnapshot(project, controller, logged::add));

        UiController.TestResourcesSnapshot snapshot = controller.getTestResourcesSnapshot();
        assertEquals(TestResourcesStatus.RUNNING, snapshot.status());
        assertEquals("RUNNING (running containers: 2), in progress: 2", snapshot.healthMessage());
        assertEquals(List.of("db [running] image=postgres:17 scope=default id=abc", "redis:7 [starting]", "kafka [pulling]"),
            snapshot.containers());
    }

    @Test
    void aFailingHealthEndpointWithoutAControlPanelShowsTheConnectionAndWhy() throws IOException {
        writeSettings(serverUri, "secret");
        respond("/api/test-resources/health", 500, "{}");
        UiController controller = new UiController();

        assertTrue(monitor.refreshSnapshot(project, controller, logged::add));

        UiController.TestResourcesSnapshot snapshot = controller.getTestResourcesSnapshot();
        assertEquals(TestResourcesStatus.RUNNING, snapshot.status());
        assertEquals("CONNECTED @ " + serverUri, snapshot.healthMessage());
        assertEquals(List.of("health endpoint failed with status 500"), snapshot.errors());
    }

    @Test
    void aControlPanelThatRefusesTheTokenIsReportedAsAnAuthenticationFailure() throws IOException {
        writeSettings(serverUri, "secret");
        respond("/api/test-resources/health", 200, "{\"status\":\"UP\"}");
        respond("/api/test-resources/containers", 500, "{}");
        respond("/api/test-resources/properties", 200, "{}");
        respond("/api/test-resources/errors", 200, "{}");
        respond("/control-panel/docker", 403, "{}");
        respond("/control-panel", 200, "{}");
        UiController controller = new UiController();

        assertTrue(monitor.refreshSnapshot(project, controller, logged::add));

        // the control panel said the token is wrong, and what is known of the connection is still shown
        UiController.TestResourcesSnapshot snapshot = controller.getTestResourcesSnapshot();
        assertEquals(TestResourcesStatus.RUNNING, snapshot.status());
        assertEquals(List.of("insights endpoints failed (containers=500, properties=200, errors=200)"), snapshot.errors());
    }

    @Test
    void insightsThatRefuseTheTokenShowTheConnectionAlone() throws IOException {
        writeSettings(serverUri, "secret");
        respond("/api/test-resources/health", 401, "{}");
        UiController controller = new UiController();

        assertTrue(monitor.refreshSnapshot(project, controller, logged::add));

        UiController.TestResourcesSnapshot snapshot = controller.getTestResourcesSnapshot();
        assertEquals("CONNECTED @ " + serverUri, snapshot.healthMessage());
        assertTrue(snapshot.errors().isEmpty());
        assertTrue(logged.stream().anyMatch(line -> line.contains("insights auth failed with status 401")), logged::toString);
    }

    @Test
    void aServerThatDropsTheRequestIsShownAsConnectedWithTheFailure() throws IOException {
        writeSettings(serverUri, "secret");
        respond("/api/test-resources/health", -1, "");
        UiController controller = new UiController();

        assertTrue(monitor.refreshSnapshot(project, controller, logged::add));

        UiController.TestResourcesSnapshot snapshot = controller.getTestResourcesSnapshot();
        assertEquals("CONNECTED @ " + serverUri, snapshot.healthMessage());
        assertEquals(1, snapshot.errors().size());
        assertTrue(snapshot.errors().getFirst().startsWith("insights refresh failed: "), snapshot.errors()::toString);
    }

    @Test
    void withoutASessionThePanelWaitsForOne() throws IOException {
        UiController controller = new UiController();

        assertFalse(monitor.refreshSnapshot(project, controller, logged::add));
        assertEquals(TestResourcesStatus.UNAVAILABLE, controller.getTestResourcesSnapshot().status());
        assertEquals("waiting for active test resources session", controller.getTestResourcesSnapshot().message());

        // settings without a token are no session either
        writeSettings(serverUri, "");
        assertFalse(monitor.refreshSnapshot(project, controller, logged::add));
        assertEquals(TestResourcesStatus.UNAVAILABLE, controller.getTestResourcesSnapshot().status());
    }

    @Test
    void settingsOfAServerThatIsGoneAreIgnored() throws IOException {
        String closed = "http://127.0.0.1:" + closedPort();
        writeSettings(closed, "secret");
        Path settings = project.resolve(".micronaut/test-resources/test-resources.properties");

        assertFalse(monitor.hasReachableServer(settings, logged::add));
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("[test-resources] stale or unreachable settings ignored")),
            logged::toString);
        assertTrue(monitor.resolveConnection(project, logged::add).isEmpty());

        writeSettings(serverUri, "secret");
        assertTrue(monitor.hasReachableServer(settings, logged::add));
        assertFalse(monitor.hasReachableServer(project.resolve("missing.properties"), logged::add));
    }

    @Test
    void theActiveConnectionIsKeptWhileItIsReachableAndReplacedByTheSettingsWhenItIsNot() throws IOException {
        TuiTestResourcesMonitor.Connection reachable = new TuiTestResourcesMonitor.Connection(serverUri, "one", null);
        monitor.setActiveConnection(reachable);
        assertSame(reachable, monitor.resolveConnection(project, logged::add).orElseThrow());

        TuiTestResourcesMonitor.Connection gone = new TuiTestResourcesMonitor.Connection("http://127.0.0.1:" + closedPort(), "two", null);
        monitor.setActiveConnection(gone);
        // nothing better is known: the active one stays
        assertSame(gone, monitor.resolveConnection(project, logged::add).orElseThrow());

        writeSettings(serverUri, "three");
        assertEquals("three", monitor.resolveConnection(project, logged::add).orElseThrow().token());
        assertEquals("three", monitor.activeConnection().token());
    }

    @Test
    void theRoutesAndTheHealthOfTheApplicationAreShown() throws Exception {
        respond("/routes", 200, "[{\"method\": \"GET\", \"uri\": \"/books\"}]");
        respond("/health", 200, "{\"status\": \"UP\"}");
        UiController controller = new UiController();

        assertTrue(monitor.refreshApplicationEndpoints("http://localhost:8080", serverUri, null, controller, logged::add));

        assertEquals(1, controller.getEndpoints().size());
        assertTrue(controller.getEndpoints().getFirst().contains("/books"), controller.getEndpoints()::toString);
        assertEquals(serverUri + "/health", controller.getManagementHealthUrl());
        assertEquals("UP", controller.getManagementHealthStatus());

        monitor.refreshApplicationEndpoints("http://localhost:8080", serverUri, "http://localhost:8080/health", controller, logged::add);
        assertEquals("http://localhost:8080/health", controller.getManagementHealthUrl());
    }

    @Test
    void failingRoutesOrHealthEndpointsAreLogged() throws Exception {
        respond("/routes", 404, "{}");
        UiController controller = new UiController();

        assertFalse(monitor.refreshApplicationEndpoints("http://localhost:8080", serverUri, null, controller, logged::add));
        assertTrue(logged.contains("[endpoints] routes endpoint returned status 404"), logged::toString);

        respond("/routes", 200, "[]");
        respond("/health", 503, "{}");
        assertFalse(monitor.refreshApplicationEndpoints("http://localhost:8080", serverUri, null, controller, logged::add));
        assertTrue(logged.contains("[endpoints] health endpoint returned status 503"), logged::toString);
        assertNull(controller.getManagementHealthStatus());
    }

    @Test
    void theLogsOfTheServerAreTailedLineByLine() throws IOException {
        Path logs = Files.createDirectories(project.resolve(".micronaut/test-resources/logs"));
        TuiTestResourcesMonitor.LogTail tail = new TuiTestResourcesMonitor.LogTail(project);
        UiController controller = new UiController();
        assertEquals(project, tail.project());

        // no directory yet
        tail.refresh(controller, logged::add);
        assertTrue(controller.getTestResourcesLogLines().isEmpty());

        Path server = logs.resolve("server.log");
        Files.writeString(server, "\u001B[32mstarted\u001B[0m\r\nhalf");
        tail.refresh(controller, logged::add);
        assertEquals(List.of("started"), controller.getTestResourcesLogLines());

        // the rest of the line, and nothing read twice
        Files.writeString(server, " a line\n\n", java.nio.file.StandardOpenOption.APPEND);
        tail.refresh(controller, logged::add);
        tail.refresh(controller, logged::add);
        assertEquals(List.of("started", "half a line"), controller.getTestResourcesLogLines());

        // a file that was written anew is read from its start, and with two files each line says its file
        Files.writeString(server, "again\n");
        Files.writeString(logs.resolve("other.log"), "other\n");
        Files.writeString(logs.resolve("ignored.txt"), "not a log\n");
        tail.refresh(controller, logged::add);
        assertEquals(List.of("started", "half a line", "[other.log] other", "[server.log] again"), controller.getTestResourcesLogLines());
        assertTrue(logged.isEmpty(), logged::toString);
    }

    @Test
    void stripAnsiLeavesTheTextAlone() {
        assertEquals("", TuiTestResourcesMonitor.stripAnsi(null));
        assertEquals("", TuiTestResourcesMonitor.stripAnsi(""));
        assertEquals("plain red", TuiTestResourcesMonitor.stripAnsi("plain \u001B[1;31mred\u001B[0m"));
    }

    @Test
    void thePollerTicksUntilItIsStoppedAndCarriesOnAfterAFailingTick() throws InterruptedException {
        CountDownLatch ticks = new CountDownLatch(2);
        AtomicInteger calls = new AtomicInteger();
        TuiTestResourcesMonitor.Poller poller = new TuiTestResourcesMonitor.Poller(project, new AtomicBoolean(), () -> {
            ticks.countDown();
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("first tick fails");
            }
        });
        assertTrue(poller.matches(project));
        assertFalse(poller.matches(project.resolve("other")));

        poller.start();
        assertTrue(ticks.await(30, TimeUnit.SECONDS));
        poller.stop();
        int stoppedAt = calls.get();
        Thread.sleep(200);
        assertTrue(calls.get() <= stoppedAt + 1);
    }

    @Test
    void aConnectionIsReadFromTheEnvironmentAndPassedOnToProcesses() {
        TuiTestResourcesMonitor.Connection fromOptions = TuiTestResourcesMonitor.Connection.fromEnvironment(Map.of(
            "JAVA_TOOL_OPTIONS", "-Xmx1g -Dmicronaut.test.resources.server.uri=http://localhost:1234 "
                + "-Dmicronaut.test.resources.server.access.token=a\\ b -Dother=1"));
        assertEquals("http://localhost:1234", fromOptions.serverUri());
        assertEquals("a b", fromOptions.token());
        assertNull(fromOptions.readTimeout());
        assertTrue(fromOptions.isUsable());

        TuiTestResourcesMonitor.Connection fromVariables = TuiTestResourcesMonitor.Connection.fromEnvironment(Map.of(
            "MICRONAUT_TEST_RESOURCES_SERVER_URI", "http://localhost:5678",
            "MICRONAUT_TEST_RESOURCES_SERVER_ACCESS_TOKEN", "token",
            "MICRONAUT_TEST_RESOURCES_SERVER_CLIENT_READ_TIMEOUT", "60"));
        Map<String, String> environment = new HashMap<>();
        fromVariables.applyToEnvironment(environment);
        assertEquals(Map.of(
            "MICRONAUT_TEST_RESOURCES_SERVER_URI", "http://localhost:5678",
            "MICRONAUT_TEST_RESOURCES_SERVER_ACCESS_TOKEN", "token",
            "MICRONAUT_TEST_RESOURCES_SERVER_CLIENT_READ_TIMEOUT", "60"), environment);
        List<String> command = new ArrayList<>();
        fromVariables.appendJvmArgs(command);
        assertEquals(List.of(
            "-Dmicronaut.test.resources.server.uri=http://localhost:5678",
            "-Dmicronaut.test.resources.server.access.token=token",
            "-Dmicronaut.test.resources.server.client.read.timeout=60"), command);

        TuiTestResourcesMonitor.Connection none = TuiTestResourcesMonitor.Connection.fromEnvironment(Map.of());
        assertFalse(none.isUsable());
        assertFalse(new TuiTestResourcesMonitor.Connection("http://localhost:1", " ", null).isUsable());
        List<String> nothing = new ArrayList<>();
        none.appendJvmArgs(nothing);
        assertTrue(nothing.isEmpty());

        Properties properties = new Properties();
        properties.setProperty("server.uri", "http://localhost:9");
        properties.setProperty("server.access.token", "t");
        properties.setProperty("server.client.read.timeout", "5");
        assertEquals(new TuiTestResourcesMonitor.Connection("http://localhost:9", "t", "5"),
            TuiTestResourcesMonitor.Connection.fromProperties(properties));
    }

    private void respond(String path, int status, String body) {
        responses.put(path, new Response(status, body));
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String token = exchange.getRequestHeaders().getFirst("Access-Token");
        if (token != null) {
            tokens.put(path, token);
        }
        Response response = responses.getOrDefault(path, new Response(404, "{}"));
        if (response.status() < 0) {
            // no response at all: the client sees the connection closed
            exchange.close();
            return;
        }
        byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(response.status(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void writeSettings(String uri, String token) throws IOException {
        Path settings = project.resolve(".micronaut/test-resources/test-resources.properties");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "server.uri=" + uri.replace(":", "\\:") + "\nserver.access.token=" + token + "\n");
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private record Response(int status, String body) {
    }
}
