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
package io.micronaut.pyronaut.tui.commands;

import io.micronaut.python.cli.ui.UiController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Monitors Test Resources server health, container/property insights, and log files for the TUI.
 */
final class TuiTestResourcesMonitor implements AutoCloseable {

    private static final String TEST_RESOURCES_PROPERTIES = ".micronaut/test-resources/test-resources.properties";
    private static final String TEST_RESOURCES_LOGS_DIR = ".micronaut/test-resources/logs";
    private static final String UNKNOWN = "UNKNOWN";
    private static final Pattern ANSI_ESCAPE_PATTERN = Pattern.compile("\\u001B\\[[;?0-9]*[ -/]*[@-~]");
    private static final long POLL_MILLIS = 2000;
    private static final long MAX_BACKOFF_MILLIS = 8000;

    private final HttpClient insightsClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final AtomicReference<Connection> activeConnection = new AtomicReference<>();

    Optional<Connection> resolveConnection(Path project, Consumer<String> logger) {
        Connection active = activeConnection.get();
        if (active != null && active.isUsable()) {
            if (isSocketReachable(active, logger)) {
                return Optional.of(active);
            }
            Optional<Connection> fromProperties = loadConnection(project.resolve(TEST_RESOURCES_PROPERTIES), logger);
            if (fromProperties.isPresent() && isSocketReachable(fromProperties.get(), logger)) {
                activeConnection.set(fromProperties.get());
                return fromProperties;
            }
            return Optional.of(active);
        }
        Optional<Connection> fromProperties = loadConnection(project.resolve(TEST_RESOURCES_PROPERTIES), logger);
        if (fromProperties.isPresent() && isSocketReachable(fromProperties.get(), logger)) {
            return fromProperties;
        }
        return Optional.empty();
    }

    void setActiveConnection(Connection connection) {
        activeConnection.set(connection);
    }

    Connection activeConnection() {
        return activeConnection.get();
    }

    boolean hasReachableServer(Path settingsFile, Consumer<String> logger) {
        try {
            return loadConnection(settingsFile, logger)
                .filter(connection -> isSocketReachable(connection, logger))
                .isPresent();
        } catch (Exception e) {
            logger.accept("[test-resources] stale or unreachable settings ignored: " + e.getMessage());
            return false;
        }
    }

    boolean refreshSnapshot(Path project, UiController controller, Consumer<String> logger) {
        try {
            Optional<Connection> connection = resolveConnection(project, logger);
            if (connection.isEmpty()) {
                controller.setTestResourcesUnavailable("waiting for active test resources session");
                return false;
            }
            return refreshFromInsights(connection.get(), controller, logger);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                // what asked for the refresh is told it was interrupted, and the panel still shows what is known
                Thread.currentThread().interrupt();
            }
            Optional<Connection> connection = resolveConnection(project, logger);
            if (connection.isPresent()) {
                return showBasicSnapshot(connection.get(), "insights refresh failed: " + e.getMessage(), controller);
            }
            controller.setTestResourcesError("insights refresh failed: " + e.getMessage());
            return false;
        }
    }

    // Shows what the insights endpoints of the server say, or what its control panel says where they fail
    private boolean refreshFromInsights(Connection session,
                                        UiController controller,
                                        Consumer<String> logger) throws IOException, InterruptedException {
        String serverUri = session.serverUri();
        String token = session.token();

        HttpResponse<String> health = fetchInsights(serverUri, "/api/test-resources/health", token);
        if (health.statusCode() == 401 || health.statusCode() == 403) {
            logger.accept("[test-resources] insights auth failed with status " + health.statusCode()
                + "; using basic connection summary");
            return showBasicSnapshot(session, null, controller);
        }
        if (health.statusCode() != 200) {
            return showFallback(session, "health endpoint failed with status " + health.statusCode(), controller);
        }

        HttpResponse<String> containers = fetchInsights(serverUri, "/api/test-resources/containers", token);
        HttpResponse<String> propertiesResponse = fetchInsights(serverUri, "/api/test-resources/properties", token);
        HttpResponse<String> errors = fetchInsights(serverUri, "/api/test-resources/errors", token);
        if (containers.statusCode() != 200 || propertiesResponse.statusCode() != 200 || errors.statusCode() != 200) {
            String reason = "insights endpoints failed (containers=" + containers.statusCode()
                + ", properties=" + propertiesResponse.statusCode()
                + ", errors=" + errors.statusCode() + ")";
            return showFallback(session, reason, controller);
        }

        String healthMessage = healthMessage(health.body());
        ControlPanelProbe controlPanel = fetchControlPanelProbe(serverUri, token);
        List<String> containerRows = TuiJsonCodec.summarizeArrayPayload(containers.body(), "containers");
        List<String> propertyRows = TuiJsonCodec.summarizeArrayPayload(propertiesResponse.body(), "properties");
        List<String> errorRows = TuiJsonCodec.summarizeArrayPayload(errors.body(), "errors");
        ControlPanelSnapshot snapshot = controlPanel.snapshot();
        if (snapshot != null) {
            // the control panel fills in what the insights endpoints leave empty
            containerRows = containerRows.isEmpty() ? snapshot.containers() : containerRows;
            propertyRows = propertyRows.isEmpty() ? snapshot.properties() : propertyRows;
            errorRows = errorRows.isEmpty() ? snapshot.errors() : errorRows;
        }

        controller.setTestResourcesRunning(healthMessage, containerRows, propertyRows, errorRows);
        return true;
    }

    // What the control panel says where the insights endpoints fail, or what is known of the connection
    private boolean showFallback(Connection session, String reason, UiController controller) throws IOException, InterruptedException {
        return refreshControlPanelSnapshot(session.serverUri(), session.token(), reason, controller)
            || showBasicSnapshot(session, reason, controller);
    }

    private static String healthMessage(String healthBody) {
        String healthStatus = TuiJsonCodec.jsonString(healthBody, "status");
        String healthUri = TuiJsonCodec.jsonString(healthBody, "uri");
        long healthPort = TuiJsonCodec.jsonLong(healthBody, "port");
        return (healthStatus == null ? UNKNOWN : healthStatus)
            + (healthUri == null ? "" : " @ " + healthUri)
            + (healthPort >= 0 ? " (port " + healthPort + ")" : "");
    }

    boolean refreshControlPanelSnapshot(String serverUri,
                                        String token,
                                        String fallbackReason,
                                        UiController controller) throws IOException, InterruptedException {
        ControlPanelProbe probe = fetchControlPanelProbe(serverUri, token);
        if (probe.authFailed()) {
            controller.setTestResourcesAuthFailed("insights auth failed (control-panel)");
            return false;
        }
        ControlPanelSnapshot snapshot = probe.snapshot();
        if (snapshot == null) {
            controller.setTestResourcesError(fallbackReason + "; control-panel status " + probe.statusSummary());
            return false;
        }
        controller.setTestResourcesRunning(snapshot.healthMessage(), snapshot.containers(), snapshot.properties(), snapshot.errors());
        return true;
    }

    boolean refreshApplicationEndpoints(String applicationServerUri,
                                        String endpointsServerUri,
                                        String managementHealthLinkUri,
                                        UiController controller,
                                        Consumer<String> logger) throws IOException, InterruptedException {
        controller.clearEndpoints();
        controller.clearManagementHealth();
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpointsServerUri + "/routes"))
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build();
        HttpResponse<String> routes = insightsClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (routes.statusCode() != 200) {
            logger.accept("[endpoints] routes endpoint returned status " + routes.statusCode());
            return false;
        }
        List<String> endpoints = TuiJsonCodec.summarizeRoutePayload(routes.body());
        controller.setEndpoints(endpoints);
        refreshManagementHealth(applicationServerUri, endpointsServerUri, managementHealthLinkUri, controller, logger);
        return !endpoints.isEmpty();
    }

    static String stripAnsi(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        return ANSI_ESCAPE_PATTERN.matcher(line).replaceAll("");
    }

    static void showBasicSnapshot(Connection session, UiController controller) {
        showBasicSnapshot(session, null, controller);
    }

    static boolean showBasicSnapshot(Connection session, String note, UiController controller) {
        List<String> errors = note == null || note.isBlank() ? List.of() : List.of(note);
        controller.setTestResourcesRunning("CONNECTED @ " + session.serverUri(), List.of(), List.of(), errors);
        return true;
    }

    @Override
    public void close() {
        insightsClient.close();
    }

    private void refreshManagementHealth(String applicationServerUri,
                                         String endpointsServerUri,
                                         String healthLinkUri,
                                         UiController controller,
                                         Consumer<String> logger) throws IOException, InterruptedException {
        String healthUri = endpointsServerUri + "/health";
        HttpRequest request = HttpRequest.newBuilder(URI.create(healthUri))
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build();
        HttpResponse<String> response = insightsClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            logger.accept("[endpoints] health endpoint returned status " + response.statusCode());
            return;
        }
        String status = TuiJsonCodec.firstNonBlank(TuiJsonCodec.jsonString(response.body(), "status"), UNKNOWN);
        controller.setManagementHealth(healthLinkUri == null ? healthUri : healthLinkUri, status);
    }

    private ControlPanelProbe fetchControlPanelProbe(String serverUri, String token) throws IOException, InterruptedException {
        HttpResponse<String> docker = fetchInsights(serverUri, "/control-panel/docker", token);
        HttpResponse<String> panels = fetchInsights(serverUri, "/control-panel", token);
        if (docker.statusCode() == 401 || docker.statusCode() == 403 || panels.statusCode() == 401 || panels.statusCode() == 403) {
            return new ControlPanelProbe(null, true, "auth failed");
        }
        if (docker.statusCode() != 200 || panels.statusCode() != 200) {
            return new ControlPanelProbe(null, false, "docker=" + docker.statusCode() + ", panel=" + panels.statusCode());
        }

        String dockerStatus = TuiJsonCodec.firstNonBlank(TuiJsonCodec.jsonString(docker.body(), "dockerStatus"), UNKNOWN);
        long running = TuiJsonCodec.jsonLong(docker.body(), "runningContainers");
        List<String> starting = TuiJsonCodec.summarizeArrayPayload(docker.body(), "startingContainers");
        List<String> pulling = TuiJsonCodec.summarizeArrayPayload(docker.body(), "pullingContainers");
        long inProgress = (long) starting.size() + pulling.size();
        String healthMessage = dockerStatus
            + (running >= 0 ? " (running containers: " + running + ")" : "")
            + (inProgress > 0 ? ", in progress: " + inProgress : "");

        List<String> containers = new ArrayList<>();
        containers.addAll(TuiJsonCodec.summarizeArrayPayload(docker.body(), "managedContainers"));
        containers.addAll(starting);
        containers.addAll(pulling);

        ControlPanelSnapshot snapshot = new ControlPanelSnapshot(
            healthMessage,
            List.copyOf(containers),
            TuiJsonCodec.summarizeArrayPayload(panels.body(), "resolvedProperties"),
            TuiJsonCodec.summarizeArrayPayload(panels.body(), "errors")
        );
        return new ControlPanelProbe(snapshot, false, "ok");
    }

    private HttpResponse<String> fetchInsights(String serverUri, String path, String token) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(serverUri + path))
            .header("Access-Token", token)
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build();
        return insightsClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static Optional<Connection> loadConnection(Path settingsFile, Consumer<String> logger) {
        try {
            if (!Files.exists(settingsFile)) {
                return Optional.empty();
            }
            Properties properties = new Properties();
            try (var in = Files.newInputStream(settingsFile)) {
                properties.load(in);
            }
            Connection connection = Connection.fromProperties(properties);
            return connection.isUsable() ? Optional.of(connection) : Optional.empty();
        } catch (IOException e) {
            logger.accept("[test-resources] failed reading settings: " + e.getMessage());
            return Optional.empty();
        }
    }

    private static boolean isSocketReachable(Connection connection, Consumer<String> logger) {
        try {
            URI uri = URI.create(connection.serverUri());
            String host = uri.getHost();
            int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
            if (host == null || host.isBlank()) {
                return false;
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 1000);
                return true;
            }
        } catch (Exception e) {
            logger.accept("[test-resources] stale or unreachable settings ignored: " + e.getMessage());
            return false;
        }
    }

    static final class LogTail {
        private final Path project;
        private final Map<Path, Long> byteOffsets = new HashMap<>();
        private final Map<Path, ByteArrayOutputStream> partialLines = new HashMap<>();

        LogTail(Path project) {
            this.project = project;
        }

        Path project() {
            return project;
        }

        void refresh(UiController controller, Consumer<String> logger) {
            Path logsDir = project.resolve(TEST_RESOURCES_LOGS_DIR);
            if (!Files.isDirectory(logsDir)) {
                byteOffsets.clear();
                partialLines.clear();
                return;
            }
            List<Path> logFiles;
            try (Stream<Path> stream = Files.list(logsDir)) {
                logFiles = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".log"))
                    .sorted()
                    .toList();
            } catch (IOException e) {
                logger.accept("[test-resources] failed reading log directory: " + e.getMessage());
                return;
            }
            byteOffsets.keySet().removeIf(path -> !logFiles.contains(path));
            partialLines.keySet().removeIf(path -> !logFiles.contains(path));
            boolean prefixWithFile = logFiles.size() > 1;
            for (Path logFile : logFiles) {
                tailFile(logFile, prefixWithFile, controller, logger);
            }
        }

        private void tailFile(Path logFile,
                              boolean prefixWithFile,
                              UiController controller,
                              Consumer<String> logger) {
            try (FileChannel channel = FileChannel.open(logFile, StandardOpenOption.READ)) {
                long size = channel.size();
                long offset = byteOffsets.getOrDefault(logFile, 0L);
                ByteArrayOutputStream lineBytes = partialLines.computeIfAbsent(logFile, ignored -> new ByteArrayOutputStream(256));
                if (size < offset) {
                    offset = 0L;
                    lineBytes.reset();
                }
                if (size == offset) {
                    return;
                }
                channel.position(offset);
                ByteBuffer buffer = ByteBuffer.allocate(8192);
                while (channel.position() < size) {
                    buffer.clear();
                    int read = channel.read(buffer);
                    if (read <= 0) {
                        break;
                    }
                    offset += read;
                    byte[] chunk = buffer.array();
                    for (int i = 0; i < read; i++) {
                        byte value = chunk[i];
                        if (value == '\n') {
                            emitLine(logFile, lineBytes.toString(StandardCharsets.UTF_8), prefixWithFile, controller);
                            lineBytes.reset();
                        } else if (value != '\r') {
                            lineBytes.write(value);
                        }
                    }
                }
                byteOffsets.put(logFile, offset);
            } catch (IOException e) {
                logger.accept("[test-resources] failed reading log file " + logFile.getFileName() + ": " + e.getMessage());
            }
        }

        private static void emitLine(Path logFile,
                                     String line,
                                     boolean prefixWithFile,
                                     UiController controller) {
            if (line == null || line.isEmpty()) {
                return;
            }
            String sanitized = stripAnsi(line);
            controller.addTestResourcesOutput(prefixWithFile ? "[" + logFile.getFileName() + "] " + sanitized : sanitized);
        }
    }

    static final class Poller {
        private final Path project;
        private final AtomicBoolean shuttingDown;
        private final Runnable tick;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private Thread thread;

        Poller(Path project, AtomicBoolean shuttingDown, Runnable tick) {
            this.project = project;
            this.shuttingDown = shuttingDown;
            this.tick = tick;
        }

        boolean matches(Path otherProject) {
            return project.equals(otherProject);
        }

        void start() {
            thread = Thread.ofVirtual().name("pyronaut-tui-test-resources").unstarted(this::run);
            thread.start();
        }

        void stop() {
            running.set(false);
            if (thread != null) {
                thread.interrupt();
            }
        }

        private void run() {
            int failures = 0;
            while (running.get() && !shuttingDown.get()) {
                try {
                    tick.run();
                    failures = 0;
                } catch (Exception ignored) {
                    failures = Math.min(failures + 1, 4);
                }
                long multiplier = failures == 0 ? 1L : (1L << Math.min(2, failures));
                long sleepMillis = Math.min(MAX_BACKOFF_MILLIS, POLL_MILLIS * multiplier);
                try {
                    Thread.sleep(sleepMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    record Connection(String serverUri, String token, String readTimeout) {
        private static final String SERVER_URI_KEY = "micronaut.test.resources.server.uri";
        private static final String TOKEN_KEY = "micronaut.test.resources.server.access.token";
        private static final String READ_TIMEOUT_KEY = "micronaut.test.resources.server.client.read.timeout";

        boolean isUsable() {
            return serverUri != null && !serverUri.isBlank() && token != null && !token.isBlank();
        }

        void applyToEnvironment(Map<String, String> env) {
            setEnvironmentValue(env, "MICRONAUT_TEST_RESOURCES_SERVER_URI", serverUri);
            setEnvironmentValue(env, "MICRONAUT_TEST_RESOURCES_SERVER_ACCESS_TOKEN", token);
            setEnvironmentValue(env, "MICRONAUT_TEST_RESOURCES_SERVER_CLIENT_READ_TIMEOUT", readTimeout);
        }

        void appendJvmArgs(List<String> command) {
            appendJvmArg(command, SERVER_URI_KEY, serverUri);
            appendJvmArg(command, TOKEN_KEY, token);
            appendJvmArg(command, READ_TIMEOUT_KEY, readTimeout);
        }

        static Connection fromProperties(Properties properties) {
            return new Connection(
                properties.getProperty("server.uri"),
                properties.getProperty("server.access.token"),
                properties.getProperty("server.client.read.timeout")
            );
        }

        static Connection fromEnvironment(Map<String, String> environment) {
            String javaToolOptions = environment.getOrDefault("JAVA_TOOL_OPTIONS", "");
            return new Connection(
                TuiJsonCodec.firstNonBlank(environment.get("MICRONAUT_TEST_RESOURCES_SERVER_URI"), readSystemProperty(javaToolOptions, SERVER_URI_KEY)),
                TuiJsonCodec.firstNonBlank(environment.get("MICRONAUT_TEST_RESOURCES_SERVER_ACCESS_TOKEN"), readSystemProperty(javaToolOptions, TOKEN_KEY)),
                TuiJsonCodec.firstNonBlank(environment.get("MICRONAUT_TEST_RESOURCES_SERVER_CLIENT_READ_TIMEOUT"), readSystemProperty(javaToolOptions, READ_TIMEOUT_KEY))
            );
        }

        private static void setEnvironmentValue(Map<String, String> env, String key, String value) {
            if (value != null && !value.isBlank()) {
                env.put(key, value);
            }
        }

        private static void appendJvmArg(List<String> command, String key, String value) {
            if (value != null && !value.isBlank()) {
                command.add("-D" + key + "=" + value);
            }
        }

        private static String readSystemProperty(String options, String key) {
            if (options == null || options.isBlank()) {
                return null;
            }
            String marker = "-D" + key + "=";
            int start = options.indexOf(marker);
            if (start < 0) {
                return null;
            }
            int index = start + marker.length();
            StringBuilder value = new StringBuilder();
            boolean escaping = false;
            while (index < options.length()) {
                char ch = options.charAt(index++);
                if (escaping) {
                    value.append(ch);
                    escaping = false;
                    continue;
                }
                if (ch == '\\') {
                    escaping = true;
                    continue;
                }
                if (Character.isWhitespace(ch)) {
                    break;
                }
                value.append(ch);
            }
            return value.toString();
        }
    }

    private record ControlPanelProbe(ControlPanelSnapshot snapshot, boolean authFailed, String statusSummary) {
    }

    private record ControlPanelSnapshot(String healthMessage,
                                        List<String> containers,
                                        List<String> properties,
                                        List<String> errors) {
    }
}
