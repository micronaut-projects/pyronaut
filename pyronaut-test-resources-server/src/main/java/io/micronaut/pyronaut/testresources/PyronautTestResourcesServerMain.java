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

import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.ProjectModelReader;
import io.micronaut.pyronaut.config.model.ExternalProjectLayout;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.config.terminal.Terminal;
import io.micronaut.testresources.buildtools.ServerFactory;
import io.micronaut.testresources.buildtools.ServerSettings;
import io.micronaut.testresources.buildtools.ServerUtils;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@CommandLine.Command(name = "pyronaut-test-resources-server", mixinStandardHelpOptions = true, description = "Manage standalone Micronaut test resources server")
public final class PyronautTestResourcesServerMain implements Callable<Integer> {
    private static final int SUCCESS = 0;
    private static final int PRECONDITION_FAILED = 8;
    private static final int INTERNAL_ERROR = 10;
    private static final String SERVER_CLASSPATH_MANIFEST = "__pyronaut__/resolved-test-resources-server-dependencies";
    private static final String OWNED_SESSION_FILE = "__pyronaut__/test-resources-session.json";
    // where a server of test resources listens, on this machine
    private static final String LOCALHOST = "http://localhost:";
    // the type the server of test resources answers in, and the header of what it writes in it
    private static final String BINARY_TYPE = "application/x-test-resources+binary";
    private static final String JSON_TYPE = "application/json";
    private static final byte[] BINARY_HEADER = {'T', 'R', 'B', '1'};
    // what is read of the answer to a request for the entries, and how long it is waited for
    private static final int MAX_ENTRIES_BYTES = 4 * 1024 * 1024;
    private static final java.time.Duration ENTRIES_TIMEOUT = java.time.Duration.ofSeconds(5);
    private static final String LOGS_DIRECTORY = "logs";
    private static final String SERVER_LOG_FILE = "test-resources.log";
    private static final String LOGS_DIR_SYSTEM_PROPERTY = "pyronaut.test-resources.logs-dir";
    private static final String LOGBACK_CONFIGURATION_SYSTEM_PROPERTY = "logback.configurationFile";
    private static final String LOGBACK_CONFIGURATION_RESOURCE = "pyronaut-test-resources-logback.xml";
    private static final Pattern OWNER_TOKEN_PATTERN = Pattern.compile("\\\"ownerToken\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");

    @CommandLine.Option(names = "--project-dir", defaultValue = ".", description = "Project directory")
    Path projectDir = Path.of(".");

    @CommandLine.Parameters(index = "0", arity = "0..1", defaultValue = "start", description = "Action: start|stop|status")
    String action = "start";

    @CommandLine.Option(names = "--owner-token", hidden = true, description = "Internal orchestration ownership token")
    String ownerToken;

    @CommandLine.Option(names = "--owner-pid", hidden = true, description = "Internal: the server exits when this process does")
    Long ownerPid;

    private final ProjectModelReader modelReader;
    private final ServerManager serverManager;
    private final Function<String, String> envReader;
    private final Function<String, Path> sharedSettings;

    public PyronautTestResourcesServerMain() {
        this(PythonProject.reader(), new DefaultServerManager(), System::getenv);
    }

    PyronautTestResourcesServerMain(ProjectModelReader modelReader, ServerManager serverManager) {
        this(modelReader, serverManager, System::getenv);
    }

    PyronautTestResourcesServerMain(ProjectModelReader modelReader,
                                    ServerManager serverManager,
                                    Function<String, String> envReader) {
        this(modelReader, serverManager, envReader, ServerUtils::getDefaultSharedSettingsPath);
    }

    PyronautTestResourcesServerMain(ProjectModelReader modelReader,
                                    ServerManager serverManager,
                                    Function<String, String> envReader,
                                    Function<String, Path> sharedSettings) {
        this.modelReader = modelReader;
        this.serverManager = serverManager;
        this.envReader = envReader;
        this.sharedSettings = sharedSettings;
    }

    public static void main(String[] args) {
        Terminal.notifyLaunched();
        initializeLogging(args);
        int exit = new CommandLine(new PyronautTestResourcesServerMain()).execute(args);
        if (exit != 0) {
            System.exit(exit);
        }
    }

    @Override
    public Integer call() {
        Action normalizedAction;
        try {
            normalizedAction = normalizeAction(action);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return CommandLine.ExitCode.USAGE;
        }
        Path root = projectDir.toAbsolutePath().normalize();
        try {
            // External builds and direct-source projects (no pyproject.toml) use
            // the project-local defaults that DirectSourceTestResourcesSession uses.
            ProjectModel.TestResources config = ExternalProjectLayout.isExternal(root) || !Files.isRegularFile(root.resolve("pyproject.toml"))
                ? defaultTestResourcesConfig() : modelReader.readProjectDirectory(root).settings().testResources();
            Path settingsDir = resolveSettingsDir(root, config);
            Path logsDir = resolveLogsDir(root, settingsDir, config);
            Path portFile = settingsDir.resolve("server.port");
            Path sessionFile = outputDirectory(root).resolve("test-resources-session.json").toAbsolutePath().normalize();

            return switch (normalizedAction) {
                case START -> start(root, settingsDir, logsDir, portFile, config);
                case STATUS -> status(settingsDir);
                case STOP -> stop(settingsDir, sessionFile, isSharedServer(config));
            };
        } catch (ProjectModelException | IllegalStateException e) {
            System.err.println(e.getMessage());
            return PRECONDITION_FAILED;
        } catch (Exception e) {
            System.err.println("test-resources-server failed: " + e.getMessage());
            return INTERNAL_ERROR;
        }
    }

    private static ProjectModel.TestResources defaultTestResourcesConfig() {
        return new ProjectModel.TestResources(true, true, null, null, true, List.of(),
            DirectSourceTestResourcesSession.DEFAULT_CLIENT_TIMEOUT_SECONDS,
            false, null, null, null, java.util.Map.of(), java.util.Map.of(), false, null, "none", List.of());
    }

    private java.util.Map<String, String> serverSystemProperties(ProjectModel.TestResources config) {
        if (ownerPid == null) {
            return config.serverSystemProperties();
        }
        java.util.Map<String, String> properties = new java.util.LinkedHashMap<>();
        if (config.serverSystemProperties() != null) {
            properties.putAll(config.serverSystemProperties());
        }
        properties.put(OwnerProcessWatchdog.OWNER_PID_PROPERTY, Long.toString(ownerPid));
        return properties;
    }

    private Integer start(Path root, Path settingsDir, Path logsDir, Path portFile, ProjectModel.TestResources config) throws IOException {
        if (isTestResourcesDisabledViaEnvironment()) {
            System.out.println("Test resources server startup skipped (PYRONAUT_TEST_RESOURCES_DISABLED=true).");
            return SUCCESS;
        }
        if (config.enabled() != null && !config.enabled()) {
            System.out.println("Test resources server is disabled by configuration.");
            return SUCCESS;
        }
        OptimizationResolution optimization = resolveOptimization(root, config);
        optimization.warning().ifPresent(warning -> System.err.println(warning));

        ServerStartRequest request = new ServerStartRequest(
            settingsDir,
            logsDir,
            portFile,
            outputDirectory(root).resolve("resolved-test-resources-server-dependencies").toAbsolutePath().normalize(),
            config.explicitPort(),
            // a server has a token of its own, a shared one too: what answers its port is then known to be it
            UUID.randomUUID().toString(),
            optimization.cdsDirectory().orElse(null),
            config.clientTimeout() != null ? config.clientTimeout() : DirectSourceTestResourcesSession.DEFAULT_CLIENT_TIMEOUT_SECONDS,
            config.serverIdleTimeoutMinutes(),
            serverSystemProperties(config),
            config.serverEnvironment(),
            config.debugServer() != null && config.debugServer(),
            config.javaExecutable()
        );
        Path serverLogFile = logsDir.resolve(SERVER_LOG_FILE);
        int startupLogLineCount = currentLineCount(serverLogFile);
        ServerStatus started = serverManager.start(request);
        emitStartupProgress(serverLogFile, startupLogLineCount);
        if (!isOrchestratedRequest()) {
            System.out.println("running uri=" + started.uri() + " port=" + started.port());
        }
        return SUCCESS;
    }

    private Integer status(Path settingsDir) {
        ServerStatus status = serverManager.status(settingsDir);
        if (status.running()) {
            System.out.println("running uri=" + status.uri() + " port=" + status.port());
        } else {
            System.out.println("stopped");
        }
        return SUCCESS;
    }

    private Integer stop(Path settingsDir, Path sessionFile, boolean shared) throws IOException {
        if (!matchesOwningSession(sessionFile)) {
            if (!isOrchestratedRequest()) {
                System.out.println("stop-skipped-ownership-mismatch");
            }
            return SUCCESS;
        }
        boolean stopped;
        try {
            stopped = serverManager.stop(settingsDir);
        } catch (IOException e) {
            if (isStoppedWhileAnsweringFailure(e)) {
                stopped = true;
            } else if (isAlreadyStoppedFailure(e)) {
                stopped = false;
            } else {
                throw e;
            }
        }
        Files.deleteIfExists(sessionFile);
        // The build tools delete the settings of the server they stopped. The directory of a shared server is one
        // every project of its namespace finds it by, and is left; that of a project's own server goes with it.
        if (!shared) {
            deleteServerSettings(settingsDir);
        }
        if (!isOrchestratedRequest()) {
            System.out.println(stopped ? "stopped" : "already-stopped");
        }
        return SUCCESS;
    }

    private boolean matchesOwningSession(Path sessionFile) {
        String configuredToken = ownerToken == null ? "" : ownerToken.trim();
        if (configuredToken.isEmpty()) {
            return true;
        }
        if (!Files.exists(sessionFile)) {
            return false;
        }
        String persistedToken = readOwnerToken(sessionFile).orElse("");
        return !persistedToken.isBlank() && configuredToken.equals(persistedToken);
    }

    private static void deleteServerSettings(Path settingsDir) {
        try {
            Files.deleteIfExists(settingsDir.resolve("server.port"));
            Files.deleteIfExists(settingsDir.resolve("test-resources.properties"));
            if (Files.exists(settingsDir) && Files.isDirectory(settingsDir)) {
                try (var entries = Files.list(settingsDir)) {
                    if (!entries.findAny().isPresent()) {
                        Files.deleteIfExists(settingsDir);
                    }
                }
            }
        } catch (IOException _) {
            // settings that cannot be removed are left: a later start reads them and checks the server they name
        }
    }

    private static Optional<String> readOwnerToken(Path sessionFile) {
        try {
            String content = Files.readString(sessionFile);
            Matcher matcher = OWNER_TOKEN_PATTERN.matcher(content);
            if (matcher.find()) {
                return Optional.ofNullable(matcher.group(1));
            }
        } catch (IOException _) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /**
     * The server takes the stop request and closes its connections as it shuts down, which can end the
     * request before its response: the server stopped.
     */
    private static boolean isStoppedWhileAnsweringFailure(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                String lowerCase = message.toLowerCase(Locale.ROOT);
                if (lowerCase.contains("unexpected end of file from server") || lowerCase.contains("connection reset")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isAlreadyStoppedFailure(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof ConnectException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("connection refused")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private Path resolveSettingsDir(Path root, ProjectModel.TestResources config) {
        boolean shared = config.sharedServer() != null && config.sharedServer();
        if (shared) {
            return sharedSettings.apply(config.sharedServerNamespace());
        }
        return root.resolve(".micronaut/test-resources").normalize();
    }

    private static Path resolveLogsDir(Path root, Path settingsDir, ProjectModel.TestResources config) {
        String configured = config.logsDir();
        if (configured != null && !configured.isBlank()) {
            Path configuredPath = Path.of(configured.trim());
            return (configuredPath.isAbsolute() ? configuredPath : root.resolve(configuredPath)).toAbsolutePath().normalize();
        }
        return settingsDir.resolve(LOGS_DIRECTORY).normalize();
    }

    private static void initializeLogging(String[] args) {
        if (System.getProperty(LOGS_DIR_SYSTEM_PROPERTY) == null) {
            Path projectDir = extractProjectDir(args);
            Path defaultLogsDir = projectDir.resolve(".micronaut/test-resources").resolve(LOGS_DIRECTORY).toAbsolutePath().normalize();
            try {
                Files.createDirectories(defaultLogsDir);
                System.setProperty(LOGS_DIR_SYSTEM_PROPERTY, defaultLogsDir.toString());
            } catch (IOException _) {
                return;
            }
        }
        if (System.getProperty(LOGBACK_CONFIGURATION_SYSTEM_PROPERTY) == null) {
            URL config = resolveLogbackConfiguration();
            if (config != null) {
                System.setProperty(LOGBACK_CONFIGURATION_SYSTEM_PROPERTY, config.toString());
            }
        }
    }

    private static int currentLineCount(Path path) {
        try {
            if (!Files.exists(path)) {
                return 0;
            }
            return Files.readAllLines(path).size();
        } catch (IOException _) {
            return 0;
        }
    }

    private static void emitStartupProgress(Path serverLogFile, int previousLineCount) {
        if (!Files.exists(serverLogFile)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(serverLogFile);
            for (int i = Math.max(0, previousLineCount); i < lines.size(); i++) {
                String line = lines.get(i).trim();
                if (!line.isEmpty() && shouldMirrorStartupLogLine(line)) {
                    System.err.println(line);
                }
            }
        } catch (IOException _) {
            // The server has started either way: its log lines are only copied to the user, and the log keeps them
        }
    }

    private static boolean shouldMirrorStartupLogLine(String line) {
        return line.contains("Pulling docker image: ")
            || line.contains("Creating container for image: ")
            || (line.contains("Container ") && line.contains(" started in "));
    }

    private static Path extractProjectDir(String[] args) {
        if (args == null) {
            return Path.of(".").toAbsolutePath().normalize();
        }
        for (int i = 0; i < args.length; i++) {
            String token = args[i];
            if ("--project-dir".equals(token) && i + 1 < args.length) {
                return Path.of(args[i + 1]).toAbsolutePath().normalize();
            }
            if (token != null && token.startsWith("--project-dir=")) {
                return Path.of(token.substring("--project-dir=".length())).toAbsolutePath().normalize();
            }
        }
        return Path.of(".").toAbsolutePath().normalize();
    }

    static String resolveLogbackConfigurationLocation() {
        URL resource = resolveLogbackConfiguration();
        return resource == null ? null : resource.toString();
    }

    private static URL resolveLogbackConfiguration() {
        return PyronautTestResourcesServerMain.class.getClassLoader().getResource(LOGBACK_CONFIGURATION_RESOURCE);
    }

    private static boolean isSharedServer(ProjectModel.TestResources config) {
        return config != null && Boolean.TRUE.equals(config.sharedServer());
    }

    private boolean isTestResourcesDisabledViaEnvironment() {
        String value = envReader.apply("PYRONAUT_TEST_RESOURCES_DISABLED");
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("1")
            || normalized.equals("true")
            || normalized.equals("yes")
            || normalized.equals("on");
    }

    private boolean isOrchestratedRequest() {
        return ownerToken != null && !ownerToken.isBlank();
    }

    private static OptimizationResolution resolveOptimization(Path root, ProjectModel.TestResources config) {
        String mode = config.startupOptimization() == null ? "none" : config.startupOptimization().trim().toLowerCase(java.util.Locale.ROOT);
        Path cdsDir = (ExternalProjectLayout.isExternal(root)
            ? ExternalProjectLayout.outputDirectory(root)
            : root.resolve("__pyronaut__")).resolve("test-resources-cds").normalize();
        List<String> leydenArgs = config.leydenJvmArgs() == null ? List.of() : config.leydenJvmArgs();
        return switch (mode) {
            case "none" -> new OptimizationResolution(Optional.empty(), Optional.empty());
            case "cds" -> new OptimizationResolution(Optional.of(cdsDir), Optional.empty());
            case "leyden" -> new OptimizationResolution(Optional.of(cdsDir), Optional.of("startupOptimization=leyden unsupported here; falling back to CDS/plain startup"));
            case "auto" -> {
                if (!leydenArgs.isEmpty()) {
                    yield new OptimizationResolution(Optional.of(cdsDir), Optional.of("startupOptimization=auto attempted Leyden args but will fall back to CDS/plain when unsupported"));
                }
                yield new OptimizationResolution(Optional.of(cdsDir), Optional.empty());
            }
            default -> throw new IllegalStateException("Invalid startupOptimization: " + mode);
        };
    }

    private static Path outputDirectory(Path root) {
        return ExternalProjectLayout.isExternal(root) ? ExternalProjectLayout.outputDirectory(root) : root.resolve("__pyronaut__");
    }

    private static Action normalizeAction(String raw) {
        if (raw == null || raw.isBlank()) {
            return Action.START;
        }
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "start" -> Action.START;
            case "stop" -> Action.STOP;
            case "status" -> Action.STATUS;
            default -> throw new IllegalArgumentException("Invalid action: " + raw + ". Valid actions: start|stop|status");
        };
    }

    enum Action {
        START,
        STOP,
        STATUS
    }

    interface ServerManager {
        ServerStatus start(ServerStartRequest request) throws IOException;

        ServerStatus status(Path settingsDir);

        boolean stop(Path settingsDir) throws IOException;

        // whether the server of the settings is gone for certain: nothing listens on its port, or there are no
        // settings. A server that does not answer as it should, or in time, may still run, and is not gone.
        boolean hasStopped(Path settingsDir);
    }

    record ServerStartRequest(Path settingsDir,
                              Path logsDir,
                              Path portFile,
                              Path classpathManifest,
                              Integer explicitPort,
                              String accessToken,
                              Path cdsDir,
                              Integer clientTimeout,
                              Integer idleTimeoutMinutes,
                              java.util.Map<String, String> systemProperties,
                              java.util.Map<String, String> environment,
                              boolean debugServer,
                              String javaExecutable) {
    }

    record ServerStatus(boolean running, int port, String uri) {
    }

    record OptimizationResolution(Optional<Path> cdsDirectory, Optional<String> warning) {
    }

    static final class DefaultServerManager implements ServerManager {
        private final Function<ServerStartRequest, ServerFactory> serverFactoryFactory;

        DefaultServerManager() {
            this(TestResourcesServerFactory::new);
        }

        DefaultServerManager(Function<ServerStartRequest, ServerFactory> serverFactoryFactory) {
            this.serverFactoryFactory = serverFactoryFactory;
        }

        @Override
        public ServerStatus start(ServerStartRequest request) throws IOException {
            Files.createDirectories(request.settingsDir());
            Optional<ServerSettings> running = attachable(request);
            if (running.isPresent()) {
                return new ServerStatus(true, running.get().getPort(), LOCALHOST + running.get().getPort());
            }
            ServerFactory serverFactory = serverFactoryFactory.apply(request);
            ServerSettings settings = ServerUtils.startOrConnectToExistingServer(
                request.explicitPort(),
                request.portFile(),
                request.settingsDir(),
                request.accessToken(),
                request.cdsDir(),
                classpathEntries(request.classpathManifest(), TestResourcesServerFactory.selfModuleClasspathEntries()),
                request.clientTimeout(),
                request.idleTimeoutMinutes(),
                serverFactory
            );
            return new ServerStatus(true, settings.getPort(), LOCALHOST + settings.getPort());
        }

        // The server that runs for the settings. The build tools look for it as well, but they ask it for JSON, which
        // the server of test resources 4.3 refuses: they would take a server that runs for stale and launch another,
        // or fail on the port of the project. It is asked here in its own type; the build tools are left what no
        // server here answers.
        private static Optional<ServerSettings> attachable(ServerStartRequest request) throws IOException {
            Optional<ServerSettings> written;
            try {
                written = ServerUtils.readServerSettings(request.settingsDir());
            } catch (RuntimeException _) {
                // settings that cannot be read are the build tools' to report
                return Optional.empty();
            }
            Integer explicitPort = request.explicitPort();
            if (written.isPresent() && (explicitPort == null || written.get().getPort() == explicitPort)
                && answersInBinary(written.get().getPort(), written.get().getAccessToken().orElse(null))) {
                return written;
            }
            // a server on the port of the project that asks for no token, as the build tools take one
            if (explicitPort != null && ServerUtils.isServerStarted(explicitPort) && answersInBinary(explicitPort, request.accessToken())) {
                ServerSettings settings = new ServerSettings(explicitPort, request.accessToken(), request.clientTimeout(), request.idleTimeoutMinutes());
                ServerUtils.writeServerSettings(request.settingsDir(), settings);
                return Optional.of(settings);
            }
            return Optional.empty();
        }

        @Override
        public ServerStatus status(Path settingsDir) {
            Optional<ServerSettings> settings = ServerUtils.readServerSettings(settingsDir);
            if (settings.isEmpty()) {
                return new ServerStatus(false, -1, "");
            }
            int port = settings.get().getPort();
            boolean running = ServerUtils.isServerStarted(port)
                && matchesServerIdentity(port, settings.get().getAccessToken().orElse(null));
            return new ServerStatus(running, port, running ? LOCALHOST + port : "");
        }

        /**
         * @param port        the port a server may listen on
         * @param accessToken the token it is asked with, if any
         * @return whether a server of test resources answers there to the token: in its own type, its body that type's
         *     header, or as a server of an older version does, with a JSON array of strings and nothing else
         */
        static boolean matchesServerIdentity(int port, String accessToken) {
            return probe(port, accessToken)
                .map(response -> isBinary(response) || isJsonStringArray(response))
                .orElse(false);
        }

        /**
         * @param port        the port a server may listen on
         * @param accessToken the token it is asked with, if any
         * @return whether a server of test resources answers there to the token in its own type, its body that type's
         *     header: what a start attaches to without the build tools, which check what answers in JSON themselves
         */
        static boolean answersInBinary(int port, String accessToken) {
            return probe(port, accessToken).map(DefaultServerManager::isBinary).orElse(false);
        }

        // an answer in the type of test resources, its body that type's header
        private static boolean isBinary(java.net.http.HttpResponse<byte[]> response) {
            byte[] body = response.body();
            return isType(response, BINARY_TYPE)
                && body.length >= BINARY_HEADER.length
                && java.util.Arrays.equals(body, 0, BINARY_HEADER.length, BINARY_HEADER, 0, BINARY_HEADER.length);
        }

        // an answer in JSON whose body is an array of strings, whole and as JSON writes it: one that is cut short, is
        // no UTF-8, holds anything but strings, or a string with an escape JSON has not, is no list of entries
        private static boolean isJsonStringArray(java.net.http.HttpResponse<byte[]> response) {
            if (!isType(response, JSON_TYPE)) {
                return false;
            }
            String body;
            try {
                body = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(response.body()))
                    .toString();
            } catch (java.nio.charset.CharacterCodingException _) {
                return false;
            }
            int at = skipSpace(body, 0);
            if (at >= body.length() || body.charAt(at) != '[') {
                return false;
            }
            at = skipSpace(body, at + 1);
            if (at < body.length() && body.charAt(at) == ']') {
                return skipSpace(body, at + 1) == body.length();
            }
            while (true) {
                at = stringEnd(body, at);
                if (at < 0) {
                    return false;
                }
                at = skipSpace(body, at);
                if (at >= body.length()) {
                    return false;
                }
                char next = body.charAt(at);
                if (next == ']') {
                    return skipSpace(body, at + 1) == body.length();
                }
                if (next != ',') {
                    return false;
                }
                at = skipSpace(body, at + 1);
            }
        }

        private static int skipSpace(String text, int at) {
            int end = at;
            while (end < text.length() && " \t\r\n".indexOf(text.charAt(end)) >= 0) {
                end++;
            }
            return end;
        }

        // past the JSON string that starts at the position, or -1 where none starts there, it is not closed, or it
        // holds a control character or an escape JSON has not: a backslash before one of "\/bfnrt, or a u and four
        // hexadecimal digits
        private static int stringEnd(String text, int at) {
            if (at >= text.length() || text.charAt(at) != '"') {
                return -1;
            }
            int end = at + 1;
            while (end < text.length()) {
                char c = text.charAt(end);
                if (c == '"') {
                    return end + 1;
                }
                if (c < 0x20) {
                    return -1;
                }
                if (c != '\\') {
                    end++;
                } else if (end + 1 < text.length() && "\"\\/bfnrt".indexOf(text.charAt(end + 1)) >= 0) {
                    end += 2;
                } else if (end + 5 < text.length() && text.charAt(end + 1) == 'u' && isHex(text, end + 2, end + 6)) {
                    end += 6;
                } else {
                    return -1;
                }
            }
            return -1;
        }

        // the digits JSON writes an escape with, in ASCII alone: Character.digit takes others, such as fullwidth ones
        private static boolean isHex(String text, int from, int to) {
            for (int i = from; i < to; i++) {
                char c = text.charAt(i);
                if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F')) {
                    return false;
                }
            }
            return true;
        }

        // whether the answer is in the media type, which is read whole and in any case, before its parameters
        private static boolean isType(java.net.http.HttpResponse<byte[]> response, String type) {
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            int parameters = contentType.indexOf(';');
            return (parameters < 0 ? contentType : contentType.substring(0, parameters)).trim().equalsIgnoreCase(type);
        }

        // what the server on the port answers a request for its entries with, where it answers with a success
        private static Optional<java.net.http.HttpResponse<byte[]>> probe(int port, String accessToken) {
            if (port <= 0) {
                return Optional.empty();
            }
            // the names of the properties a server resolves: a short list, which a server of test resources writes at once
            java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<byte[]>> asked = null;
            try {
                java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(1))
                    .build();
                java.net.http.HttpRequest.Builder request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(LOCALHOST + port + "/requirements/entries"))
                    .timeout(java.time.Duration.ofSeconds(1))
                    // the type the controller of test resources produces, which refuses a request that does not accept
                    // it, and JSON, which a server of an older version answers with and refuses one without
                    .header("Accept", BINARY_TYPE + ", " + JSON_TYPE + ";q=0.5")
                    .GET();
                if (accessToken != null && !accessToken.isBlank()) {
                    request.header("Access-Token", accessToken);
                }
                asked = client.sendAsync(request.build(), java.net.http.HttpResponse.BodyHandlers.limiting(
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray(), MAX_ENTRIES_BYTES));
                java.net.http.HttpResponse<byte[]> response = asked.get(ENTRIES_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    return Optional.empty();
                }
                return Optional.of(response);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException | RuntimeException _) {
                return Optional.empty();
            } finally {
                if (asked != null) {
                    // ends a request that still runs, and does nothing to one that was answered
                    asked.cancel(true);
                }
            }
        }

        @Override
        public boolean hasStopped(Path settingsDir) {
            Optional<ServerSettings> settings;
            try {
                settings = ServerUtils.readServerSettings(settingsDir);
            } catch (RuntimeException _) {
                // settings that cannot be read name no port to look at: what they hold is kept
                return false;
            }
            return settings.isEmpty() || !listens(settings.get().getPort());
        }

        // whether anything takes a connection on the port of this machine: a port that refuses one on every address
        // of localhost is free, and one that cannot be told about counts as taken
        private static boolean listens(int port) {
            if (port <= 0) {
                return false;
            }
            java.net.InetAddress[] addresses;
            try {
                addresses = java.net.InetAddress.getAllByName("localhost");
            } catch (java.net.UnknownHostException _) {
                addresses = new java.net.InetAddress[] {java.net.InetAddress.getLoopbackAddress()};
            }
            for (java.net.InetAddress address : addresses) {
                try (java.net.Socket socket = new java.net.Socket()) {
                    socket.connect(new java.net.InetSocketAddress(address, port), 1_000);
                    return true;
                } catch (ConnectException _) {
                    // nothing listens on this address
                } catch (IOException _) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean stop(Path settingsDir) throws IOException {
            Optional<ServerSettings> settings = ServerUtils.readServerSettings(settingsDir);
            if (settings.isEmpty()) {
                return false;
            }
            ServerUtils.stopServer(settingsDir);
            return true;
        }

        static List<File> classpathEntries(Path manifestPath,
                                           Iterable<String> selfClasspathEntries) throws IOException {
            if (manifestPath == null || !Files.exists(manifestPath)) {
                throw new IllegalStateException(
                    "Missing test resources server classpath manifest: "
                        + (manifestPath == null ? "<null>" : manifestPath.toAbsolutePath())
                        + ". Run pyronaut install again."
                );
            }
            LinkedHashSet<File> entries = new LinkedHashSet<>();
            for (String value : selfClasspathEntries) {
                if (value == null || value.isBlank()) {
                    continue;
                }
                entries.add(requireClasspathEntry(value));
            }
            for (String line : Files.readAllLines(manifestPath, java.nio.charset.StandardCharsets.UTF_8)) {
                String value = line == null ? "" : line.trim();
                if (value.isEmpty()) {
                    continue;
                }
                entries.add(requireClasspathEntry(value));
            }
            return List.copyOf(entries);
        }

        private static File requireClasspathEntry(String value) throws IOException {
            Path entry = Path.of(value).toAbsolutePath().normalize();
            if (!Files.exists(entry)) {
                throw new IllegalStateException(
                    "Missing test resources server classpath entry: " + entry + ". Run pyronaut install again."
                );
            }
            return entry.toRealPath().toFile();
        }
    }
}
