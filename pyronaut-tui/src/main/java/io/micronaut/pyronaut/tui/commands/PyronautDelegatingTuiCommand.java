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

import io.micronaut.pyronaut.config.model.ProjectModelReader;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.python.cli.ui.Mode;
import io.micronaut.python.cli.ui.PyronautTui;
import io.micronaut.python.cli.ui.StreamsCapture;
import io.micronaut.python.cli.ui.UiController;
import io.micronaut.python.cli.ui.UiModel;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the Tamboui TUI delegating lifecycle commands to standalone toolchain launchers.
 */
@Command(name = "delegating-tui", description = "Runs the Tamboui TUI delegated to v2 standalone commands", mixinStandardHelpOptions = true)
public final class PyronautDelegatingTuiCommand implements Callable<Integer> {

    private static final int PRECONDITION_FAILED = 8;
    private static final String EVENTS_REPORT = "events.ndjson";
    private static final String TUI_LOG = "pyronaut-tui.log";
    private static final String PROJECT_DIR_OPTION = "--project-dir";
    private static final String DELEGATE_PREFIX = "[tui-delegate] ";
    private static final Pattern SERVER_URI = Pattern.compile("Server Running:\\s*(\\S+)");
    private static final String TEST_RESOURCES_IMAGE_PULL_MARKER = "Pulling docker image:";
    private static final String TEST_RESOURCES_CONTAINER_CREATE_MARKER = "Creating container for image:";
    private static final String TEST_RESOURCES_CONTAINER_STARTED_MARKER = " started in PT";

    @Option(names = "--project-dir", required = true, description = "Project directory")
    Path projectDir;

    @Option(names = "--mode", defaultValue = "run", description = "Initial mode: run|test")
    String mode;

    @Option(names = "--report-dir", description = "Path to pyronaut-test report directory")
    Path reportDir;

    @Option(names = "--java-home", description = "Java home selected by the Pyronaut CLI orchestrator")
    String javaHome;

    @Option(names = "--toolchain-type", description = "Toolchain selected by the Pyronaut CLI orchestrator")
    String toolchainType;

    @Option(names = "--validate-executable", description = "Path to pyronaut-validate-config executable")
    Path validateExecutable;

    @Option(names = "--install-executable", description = "Path to pyronaut-install executable")
    Path installExecutable;

    @Option(names = "--process-executable", description = "Path to pyronaut-processor executable")
    Path processExecutable;

    @Option(names = "--run-executable", description = "Path to pyronaut-run executable")
    Path runExecutable;

    @Option(names = "--test-executable", description = "Path to pyronaut-test executable")
    Path testExecutable;

    @Option(names = "--native-dev-executable", description = "Path to pyronaut-dev native executable")
    Path nativeDevExecutable;

    @Option(names = "--direct-dev-executable", description = "Path to the direct-source pyronaut-dev executable")
    Path directDevExecutable;

    @Option(names = "--direct-arg", description = "Argument forwarded to direct-source pyronaut-dev", arity = "1")
    List<String> directArgs = List.of();

    @Option(names = "--native-command", split = ",", description = "Lifecycle command to route through pyronaut-dev")
    Set<String> nativeCommands = Set.of();

    @Option(names = "--trace-delegation", description = "Log delegated command lines")
    boolean traceDelegation;

    private final ExecutorService controlExecutor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private final AtomicReference<ManagedProcess> activeProcess = new AtomicReference<>();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicLong executionGeneration = new AtomicLong();
    private final AtomicReference<TuiWatchLoop> watchLoop = new AtomicReference<>();
    private final AtomicReference<TuiTestResourcesMonitor.Poller> testResourcesPoller = new AtomicReference<>();
    private final AtomicReference<TestResourcesLogTail> testResourcesLogTail = new AtomicReference<>();
    private final AtomicReference<TestResourcesConnection> activeTestResourcesConnection = new AtomicReference<>();
    private final AtomicBoolean testResourcesRunningNotified = new AtomicBoolean(false);
    private final TuiTestResourcesMonitor testResourcesMonitor = new TuiTestResourcesMonitor();
    private final ProjectModelReader modelReader;

    private UiController controller;
    private PyronautTui tui;
    private volatile Mode activeMode;
    private Path currentProject;
    private Path currentReportDir;
    private Path currentLogFile;

    public PyronautDelegatingTuiCommand() {
        this(PythonProject.reader());
    }

    PyronautDelegatingTuiCommand(ProjectModelReader modelReader) {
        this.modelReader = modelReader;
    }

    @Override
    public Integer call() throws Exception {
        if (System.console() == null) {
            System.err.println("pyronaut --tui requires a real interactive terminal. Run it directly from your shell.");
            return PRECONDITION_FAILED;
        }

        Path resolvedProject = projectDir.toAbsolutePath().normalize();
        Path resolvedReportDir = reportDir == null
            ? resolvedProject.resolve("__pyronaut__/reports/tests")
            : reportDir.toAbsolutePath().normalize();
        Mode initialMode = parseMode(mode);
        currentLogFile = resolvedProject.resolve("__pyronaut__/logs").resolve(TUI_LOG);
        Files.createDirectories(currentLogFile.getParent());

        StreamsCapture.installGlobal();
        tui = new PyronautTui();
        controller = tui.getController();
        tui.setMode(initialMode);
        activeMode = initialMode;
        startTestResourcesPolling(resolvedProject);

        tui.setOnQuit(() -> controlExecutor.submit(() -> {
            stopWatcher();
            shutdownActiveProcess();
        }));
        tui.setOnRunRequested(() -> controlExecutor.submit(() -> switchToRun(resolvedProject)));
        tui.setOnTestRequested(() -> controlExecutor.submit(() -> switchToTest(resolvedProject, resolvedReportDir)));

        if (initialMode == Mode.RUN) {
            controlExecutor.submit(() -> runMode(resolvedProject, false));
        } else {
            controlExecutor.submit(() -> testMode(resolvedProject, resolvedReportDir, false));
        }

        try {
            try {
                tui.run();
                return 0;
            } catch (RuntimeException e) {
                System.err.println("Failed to initialize Tamboui terminal UI. "
                    + "Please run from a real interactive terminal and verify TERM is set.");
                System.err.println(e.getMessage());
                return PRECONDITION_FAILED;
            }
        } finally {
            shuttingDown.set(true);
            stopWatcher();
            stopTestResourcesPolling();
            controlExecutor.shutdownNow();
            shutdownActiveProcess();
            testResourcesMonitor.close();
            StreamsCapture.getInstance().restore();
        }
    }

    Optional<TuiTestResourcesMonitor.Connection> applyTestResourcesEnvironment(Path project, ProcessBuilder builder) {
        Optional<TuiTestResourcesMonitor.Connection> connection = resolveTestResourcesConnection(project);
        if (connection.isEmpty()) {
            return Optional.empty();
        }
        connection.get().applyToEnvironment(builder.environment());
        return connection;
    }

    boolean hasReachableTestResourcesServer(Path settingsFile) {
        return testResourcesMonitor.hasReachableServer(settingsFile, this::appendLog);
    }

    void appendLog(String line) {
        if (currentLogFile == null) {
            return;
        }
        String sanitized = TuiTestResourcesMonitor.stripAnsi(line);
        try {
            Files.writeString(
                currentLogFile,
                sanitized + System.lineSeparator(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND
            );
        } catch (IOException _) {
            // the log file is a copy of what the panel shows: the panel goes on without it
        }
    }

    private void switchToRun(Path project) {
        activeMode = Mode.RUN;
        controller.resetExecutionState();
        controller.setRunning();
        tui.setMode(Mode.RUN);
        runMode(project, true);
    }

    private void switchToTest(Path project, Path reports) {
        activeMode = Mode.TEST;
        controller.resetExecutionState();
        controller.startTesting();
        tui.setMode(Mode.TEST);
        testMode(project, reports, true);
    }

    private void runMode(Path project, boolean modeSwitch) {
        activeMode = Mode.RUN;
        currentProject = project;
        currentReportDir = reportDir == null ? project.resolve("__pyronaut__/reports/tests") : reportDir.toAbsolutePath().normalize();
        startWatcher(project, Mode.RUN);
        runModeCycle(project, modeSwitch ? "Switching to run mode" : "Preparing run workflow", false);
    }

    private void testMode(Path project, Path reports, boolean modeSwitch) {
        activeMode = Mode.TEST;
        currentProject = project;
        currentReportDir = reports;
        startWatcher(project, Mode.TEST);
        testModeCycle(project, reports, modeSwitch ? "Switching to test mode" : "Executing test workflow", false);
    }

    private void runModeCycle(Path project, String reason, boolean restart) {
        if (directSourceMode()) {
            runDirectSourceMode(project, reason, restart);
            return;
        }
        shutdownActiveProcess();
        if (restart) {
            controller.notify("Change detected, restarting run workflow", UiModel.Severity.INFO);
        }
        controller.notify(reason + " (validate -> process -> dev)", UiModel.Severity.INFO);
        controller.startCompiling();

        int validationCode = runForeground(
            project,
            TuiCommandBuilder.buildForegroundCommand(
                project,
                "validate-config",
                validateExecutable,
                List.of(PROJECT_DIR_OPTION, project.toString(), "--scenario", "dev"),
                nativeDevExecutable,
                nativeCommands
            ),
            false
        );
        if (validationCode != 0) {
            controller.stopCompiling();
            controller.notify("Configuration validation failed with exit code " + validationCode, UiModel.Severity.ERROR);
            return;
        }
        int processCode = runForeground(
            project,
            TuiCommandBuilder.buildForegroundCommand(
                project,
                "process",
                processExecutable,
                List.of(PROJECT_DIR_OPTION, project.toString(), "--pass", "main"),
                nativeDevExecutable,
                nativeCommands
            ),
            false
        );
        if (processCode != 0) {
            controller.stopCompiling();
            controller.notify("Process failed with exit code " + processCode, UiModel.Severity.ERROR);
            return;
        }
        controller.stopCompiling();

        try {
            TuiCommandBuilder.ManagedCommand runCommand = buildManagedCommand(project, ManagedCommandTarget.RUN);
            if (traceDelegation) {
                controller.addActivityOutput(DELEGATE_PREFIX + String.join(" ", runCommand.command()));
            }
            long generation = executionGeneration.incrementAndGet();
            Process process = startProcess(project, runCommand.command());
            activeProcess.set(new ManagedProcess(generation, process, runCommand.managementServerUri()));
            controller.setRunning();
            controller.notify(restart ? "Run command restarted" : "Run command started", UiModel.Severity.SUCCESS);
            attachOutputReaders(process, true);
            Thread.ofVirtual().start(() -> onBackgroundProcessExit(generation, process, "Run command"));
        } catch (IOException | IllegalStateException e) {
            controller.notify("Failed starting run command: " + e.getMessage(), UiModel.Severity.ERROR);
        }
    }

    private void testModeCycle(Path project, Path reports, String reason, boolean restart) {
        if (directSourceMode()) {
            testDirectSourceMode(project, reports, reason, restart);
            return;
        }
        shutdownActiveProcess();
        controller.startTesting();
        if (restart) {
            controller.notify("Change detected, rerunning tests", UiModel.Severity.INFO);
        }
        controller.notify(reason + " (validate -> process -> test)", UiModel.Severity.INFO);
        controller.startCompiling();

        int validationCode = runForeground(
            project,
            TuiCommandBuilder.buildForegroundCommand(
                project,
                "validate-config",
                validateExecutable,
                List.of(PROJECT_DIR_OPTION, project.toString(), "--scenario", "test"),
                nativeDevExecutable,
                nativeCommands
            ),
            false
        );
        if (validationCode != 0) {
            controller.stopCompiling();
            controller.notify("Configuration validation failed with exit code " + validationCode, UiModel.Severity.ERROR);
            controller.stopTesting();
            return;
        }
        int processCode = runForeground(
            project,
            TuiCommandBuilder.buildForegroundCommand(
                project,
                "process",
                processExecutable,
                List.of(PROJECT_DIR_OPTION, project.toString(), "--pass", "test"),
                nativeDevExecutable,
                nativeCommands
            ),
            false
        );
        if (processCode != 0) {
            controller.stopCompiling();
            controller.notify("Process failed with exit code " + processCode, UiModel.Severity.ERROR);
            controller.stopTesting();
            return;
        }
        controller.stopCompiling();

        int testCode;
        try {
            testCode = runForegroundWithIncrementalEvents(
                project,
                buildManagedCommand(project, ManagedCommandTarget.TEST).command(),
                reports.resolve(EVENTS_REPORT)
            );
        } catch (IOException | IllegalStateException e) {
            controller.notify("Failed starting test command: " + e.getMessage(), UiModel.Severity.ERROR);
            controller.stopTesting();
            return;
        }
        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, controller);
        TuiJunitReportParser.renderSummary(summary, reports, controller);
        if (testCode == 0 && summary.failed() == 0) {
            controller.notify("Tests completed successfully", UiModel.Severity.SUCCESS);
        } else if (summary.failed() > 0) {
            controller.notify("Tests completed with failures", UiModel.Severity.ERROR);
        } else {
            controller.notify("Test command exited with code " + testCode, UiModel.Severity.WARNING);
        }
        controller.stopTesting();
    }

    private int runForeground(Path project, List<String> command, boolean parseServerUri) {
        if (traceDelegation) {
            controller.addActivityOutput(DELEGATE_PREFIX + String.join(" ", command));
        }
        try {
            long generation = executionGeneration.incrementAndGet();
            Process process = startProcess(project, command);
            activeProcess.set(new ManagedProcess(generation, process, null));
            Thread reader = Thread.ofVirtual().unstarted(() -> consumeOutput(process, parseServerUri));
            reader.start();
            int code = waitFor(process);
            reader.join(1000);
            clearActiveProcessIfMatch(generation, process);
            return code;
        } catch (IOException e) {
            controller.notify("Failed running command: " + e.getMessage(), UiModel.Severity.ERROR);
            return -1;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    private boolean directSourceMode() {
        return directDevExecutable != null;
    }

    private void runDirectSourceMode(Path project, String reason, boolean restart) {
        shutdownActiveProcess();
        controller.startCompiling();
        controller.notify(reason + " (direct source -> dev)", UiModel.Severity.INFO);
        try {
            List<String> command = buildDirectSourceCommand(Mode.RUN, null);
            controller.stopCompiling();
            if (traceDelegation) {
                controller.addActivityOutput(DELEGATE_PREFIX + String.join(" ", command));
            }
            long generation = executionGeneration.incrementAndGet();
            Process process = startProcess(project, command);
            activeProcess.set(new ManagedProcess(generation, process, null));
            controller.setRunning();
            controller.notify(restart ? "Direct run command restarted" : "Direct run command started", UiModel.Severity.SUCCESS);
            attachOutputReaders(process, true);
            Thread.ofVirtual().start(() -> onBackgroundProcessExit(generation, process, "Direct run command"));
        } catch (IOException | IllegalStateException e) {
            controller.stopCompiling();
            controller.notify("Failed starting direct run command: " + e.getMessage(), UiModel.Severity.ERROR);
        }
    }

    private void testDirectSourceMode(Path project, Path reports, String reason, boolean restart) {
        shutdownActiveProcess();
        controller.startTesting();
        controller.startCompiling();
        if (restart) {
            controller.notify("Change detected, rerunning direct tests", UiModel.Severity.INFO);
        }
        controller.notify(reason + " (direct source -> test)", UiModel.Severity.INFO);
        int testCode;
        try {
            testCode = runForegroundWithIncrementalEvents(
                project,
                buildDirectSourceCommand(Mode.TEST, reports),
                reports.resolve(EVENTS_REPORT)
            );
        } catch (IllegalStateException e) {
            controller.stopCompiling();
            controller.stopTesting();
            controller.notify("Failed starting direct test command: " + e.getMessage(), UiModel.Severity.ERROR);
            return;
        }
        controller.stopCompiling();
        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, controller);
        TuiJunitReportParser.renderSummary(summary, reports, controller);
        if (testCode == 0 && summary.failed() == 0) {
            controller.notify("Direct tests completed successfully", UiModel.Severity.SUCCESS);
        } else if (summary.failed() > 0) {
            controller.notify("Direct tests completed with failures", UiModel.Severity.ERROR);
        } else {
            controller.notify("Direct test command exited with code " + testCode, UiModel.Severity.WARNING);
        }
        controller.stopTesting();
    }

    private List<String> buildDirectSourceCommand(Mode targetMode, Path reports) {
        return TuiCommandBuilder.buildDirectSourceCommand(
            targetMode, reports, directDevExecutable, javaHome, toolchainType,
            targetMode == Mode.RUN
                ? TuiCommandBuilder.controlPanelSettings(projectDir, modelReader, this::appendLog)
                : TuiCommandBuilder.ControlPanelSettings.disabled(),
            directArgs
        );
    }

    private int runForegroundWithIncrementalEvents(Path project, List<String> command, Path eventsFile) {
        if (traceDelegation) {
            controller.addActivityOutput(DELEGATE_PREFIX + String.join(" ", command));
        }
        try (TuiIncrementalEventStream stream = new TuiIncrementalEventStream(eventsFile, shuttingDown, controller)) {
            clearStaleTestReports(eventsFile);
            long generation = executionGeneration.incrementAndGet();
            Process process = startProcess(project, command);
            activeProcess.set(new ManagedProcess(generation, process, null));
            Thread reader = Thread.ofVirtual().unstarted(() -> consumeOutput(process, false));
            reader.start();
            stream.start();
            int code = waitFor(process);
            stream.close();
            reader.join(1000);
            clearActiveProcessIfMatch(generation, process);
            return code;
        } catch (IOException e) {
            controller.notify("Failed running command: " + e.getMessage(), UiModel.Severity.ERROR);
            return -1;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    private void clearStaleTestReports(Path eventsFile) {
        for (Path report : List.of(eventsFile, eventsFile.resolveSibling("junit.xml"))) {
            try {
                Files.deleteIfExists(report);
            } catch (IOException e) {
                controller.notify("Could not remove stale test report " + report + ": " + e.getMessage(), UiModel.Severity.WARNING);
            }
        }
    }

    private Process startProcess(Path project, List<String> command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(project.toFile());
        builder.redirectErrorStream(true);
        if (javaHome != null && !javaHome.isBlank()) {
            builder.environment().put("JAVA_HOME", javaHome);
            Path javaBin = Path.of(javaHome).resolve("bin");
            String path = builder.environment().get("PATH");
            if (path == null || path.isBlank()) {
                builder.environment().put("PATH", javaBin.toString());
            } else if (!path.startsWith(javaBin + File.pathSeparator)) {
                builder.environment().put("PATH", javaBin + File.pathSeparator + path);
            }
        }
        Optional<TuiTestResourcesMonitor.Connection> connection = applyTestResourcesEnvironment(project, builder);
        connection.ifPresent(value -> activeTestResourcesConnection.set(TestResourcesConnection.fromMonitor(value)));
        return builder.start();
    }

    private TuiCommandBuilder.ManagedCommand buildManagedCommand(Path project, ManagedCommandTarget target) throws IOException {
        Optional<TuiTestResourcesMonitor.Connection> connection = resolveTestResourcesConnection(project);
        return switch (target) {
            case RUN -> TuiCommandBuilder.buildManagedRunCommand(
                project, runExecutable, nativeDevExecutable, nativeCommands, javaHome, modelReader, this::appendLog, connection
            );
            case TEST -> new TuiCommandBuilder.ManagedCommand(
                TuiCommandBuilder.buildManagedTestCommand(project, testExecutable, nativeDevExecutable, nativeCommands, javaHome, connection),
                null
            );
        };
    }

    private Optional<TuiTestResourcesMonitor.Connection> resolveTestResourcesConnection(Path project) {
        TestResourcesConnection direct = activeTestResourcesConnection.get();
        if (direct != null && direct.toMonitor().isUsable()) {
            testResourcesMonitor.setActiveConnection(direct.toMonitor());
        }
        return testResourcesMonitor.resolveConnection(project, this::appendLog);
    }

    private void attachOutputReaders(Process process, boolean parseServerUri) {
        Thread.ofVirtual().start(() -> consumeOutput(process, parseServerUri));
    }

    private void consumeOutput(Process process, boolean parseServerUri) {
        try (BufferedReader reader = new BufferedReader(process.inputReader())) {
            String line;
            while (true) {
                line = reader.readLine();
                if (line == null) {
                    break;
                }
                routeOutputLine(process, line);
                appendLog(line);
                if (parseServerUri) {
                    Matcher matcher = SERVER_URI.matcher(line);
                    if (matcher.find()) {
                        String serverUri = matcher.group(1);
                        controller.setUrl(serverUri);
                        refreshApplicationEndpointsAsync(serverUri, resolveEndpointsServerUri(process, serverUri));
                    }
                }
            }
        } catch (IOException e) {
            controller.notify("Failed reading command output: " + e.getMessage(), UiModel.Severity.WARNING);
        }
    }

    private String resolveEndpointsServerUri(Process process, String applicationServerUri) {
        ManagedProcess managed = activeProcess.get();
        if (managed != null && managed.process == process && managed.managementServerUri != null && !managed.managementServerUri.isBlank()) {
            return managed.managementServerUri;
        }
        return applicationServerUri;
    }

    private void refreshApplicationEndpointsAsync(String applicationServerUri, String endpointsServerUri) {
        Thread.ofVirtual().start(() -> {
            try {
                refreshApplicationEndpoints(applicationServerUri, endpointsServerUri);
            } catch (Exception e) {
                appendLog("[endpoints] discovery failed: " + e.getMessage());
            }
        });
    }

    private boolean refreshApplicationEndpoints(String serverUri) throws IOException, InterruptedException {
        return refreshApplicationEndpoints(serverUri, serverUri);
    }

    private boolean refreshApplicationEndpoints(String applicationServerUri, String endpointsServerUri) throws IOException, InterruptedException {
        TuiCommandBuilder.ControlPanelSettings settings =
            TuiCommandBuilder.controlPanelSettings(currentProject, modelReader, this::appendLog);
        String healthLink = settings.enabled() ? appendUrlPath(applicationServerUri, settings.path()) : endpointsServerUri + "/health";
        return testResourcesMonitor.refreshApplicationEndpoints(applicationServerUri, endpointsServerUri, healthLink, controller, this::appendLog);
    }

    private static String appendUrlPath(String serverUri, String path) {
        if (serverUri == null || serverUri.isBlank()) {
            return path;
        }
        String normalizedPath = path == null || path.isBlank() ? "/control-panel" : path;
        String base = serverUri.endsWith("/") ? serverUri.substring(0, serverUri.length() - 1) : serverUri;
        return base + normalizedPath;
    }

    private void routeOutputLine(Process process, String line) {
        if (isTestResourcesServiceLine(line)) {
            controller.addTestResourcesOutput(line);
            if (line.toLowerCase(Locale.ROOT).contains("server running:")) {
                notifyTestResourcesRunning();
            }
            return;
        }
        controller.addActivityOutput(line);
    }

    private static boolean isTestResourcesServiceLine(String line) {
        return line.startsWith("[test-resources-service]")
            || line.startsWith("[test-resources]")
            || line.contains(TEST_RESOURCES_IMAGE_PULL_MARKER)
            || line.contains(TEST_RESOURCES_CONTAINER_CREATE_MARKER)
            || line.contains(TEST_RESOURCES_CONTAINER_STARTED_MARKER);
    }

    private void notifyTestResourcesRunning() {
        if (testResourcesRunningNotified.compareAndSet(false, true)) {
            controller.notify("Test resources service started", UiModel.Severity.INFO);
        }
    }

    private void clearActiveProcessIfMatch(long generation, Process process) {
        ManagedProcess current = activeProcess.get();
        if (current != null && current.generation == generation && current.process == process) {
            activeProcess.compareAndSet(current, null);
        }
    }

    private void shutdownActiveProcess() {
        ManagedProcess managed = activeProcess.getAndSet(null);
        if (managed == null) {
            return;
        }
        destroyProcessTree(managed.process);
    }

    private static void destroyProcessTree(Process process) {
        destroyProcessTree(process, TuiCommandBuilder.isWindows());
    }

    // On Windows the launcher may have exited while what it started still runs, and a process that is asked to stop
    // leaves its children running: those still alive once it has gone are stopped too
    static void destroyProcessTree(Process process, boolean windows) {
        if (!windows && !process.isAlive()) {
            return;
        }
        List<ProcessHandle> descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                descendants.forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(3, TimeUnit.SECONDS);
            } else if (windows) {
                descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            descendants.forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    private int waitFor(Process process) {
        try {
            return process.waitFor();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            destroyProcessTree(process);
            return -1;
        }
    }

    private void onBackgroundProcessExit(long generation, Process process, String label) {
        int code = waitFor(process);
        ManagedProcess current = activeProcess.get();
        if (current != null && current.generation == generation && current.process == process) {
            activeProcess.compareAndSet(current, null);
            if (!shuttingDown.get()) {
                if (code == 0) {
                    controller.notify(label + " exited", UiModel.Severity.INFO);
                } else {
                    controller.notify(label + " exited with code " + code, UiModel.Severity.ERROR);
                }
            }
        }
    }

    private void startWatcher(Path project, Mode targetMode) {
        TuiWatchLoop existing = watchLoop.get();
        if (existing != null && existing.matches(project, targetMode)) {
            return;
        }
        stopWatcher();
        try {
            TuiWatchLoop loop = new TuiWatchLoop(
                project,
                targetMode,
                directSourceMode(),
                shuttingDown,
                controller,
                (changedMode, changedFiles) -> controlExecutor.submit(() -> onWatchChanges(changedMode, changedFiles))
            );
            watchLoop.set(loop);
            loop.start();
        } catch (IOException e) {
            controller.notify("Unable to start file watcher: " + e.getMessage(), UiModel.Severity.WARNING);
        }
    }

    private void stopWatcher() {
        TuiWatchLoop existing = watchLoop.getAndSet(null);
        if (existing != null) {
            existing.stop();
        }
    }

    private void startTestResourcesPolling(Path project) {
        TuiTestResourcesMonitor.Poller existing = testResourcesPoller.get();
        if (existing != null && existing.matches(project)) {
            return;
        }
        stopTestResourcesPolling();
        testResourcesLogTail.set(new TestResourcesLogTail(project));
        testResourcesRunningNotified.set(false);
        controller.setTestResourcesLoading();
        refreshTestResourcesLogs(project);
        refreshTestResourcesSnapshot(project);
        TuiTestResourcesMonitor.Poller poller = new TuiTestResourcesMonitor.Poller(project, shuttingDown, () -> {
            refreshTestResourcesLogs(project);
            refreshTestResourcesSnapshot(project);
        });
        testResourcesPoller.set(poller);
        poller.start();
    }

    private void stopTestResourcesPolling() {
        TuiTestResourcesMonitor.Poller existing = testResourcesPoller.getAndSet(null);
        if (existing != null) {
            existing.stop();
        }
        testResourcesLogTail.set(null);
    }

    private void refreshTestResourcesLogs(Path project) {
        TestResourcesLogTail tail = testResourcesLogTail.get();
        if (tail == null || !tail.project().equals(project)) {
            return;
        }
        tail.refresh();
    }

    private boolean refreshTestResourcesSnapshot(Path project) {
        TestResourcesConnection direct = activeTestResourcesConnection.get();
        if (direct != null && direct.toMonitor().isUsable()) {
            testResourcesMonitor.setActiveConnection(direct.toMonitor());
        }
        return testResourcesMonitor.refreshSnapshot(project, controller, this::appendLog);
    }

    private boolean showBasicTestResourcesSnapshot(TestResourcesConnection session) {
        TuiTestResourcesMonitor.showBasicSnapshot(session.toMonitor(), controller);
        return true;
    }

    private static List<String> summarizeArrayPayload(String body, String key) {
        return TuiJsonCodec.summarizeArrayPayload(body, key);
    }

    private void onWatchChanges(Mode targetMode, List<Path> changedFiles) {
        if (shuttingDown.get() || activeMode != targetMode || changedFiles.isEmpty() || currentProject == null) {
            return;
        }
        List<UiModel.FileUpdate> updates = changedFiles.stream()
            .sorted()
            .map(path -> new UiModel.FileUpdate(path.toString(), UiModel.UpdateType.CHANGED))
            .toList();
        controller.updateFiles(updates);
        controller.startCompiling();
        controller.notify("Detected file changes: " + changedFiles.size(), UiModel.Severity.INFO);
        if (targetMode == Mode.RUN) {
            runModeCycle(currentProject, "Refreshing run workflow", true);
        } else {
            Path reports = currentReportDir == null
                ? currentProject.resolve("__pyronaut__/reports/tests")
                : currentReportDir;
            testModeCycle(currentProject, reports, "Refreshing test workflow", true);
        }
    }

    private static Mode parseMode(String raw) {
        String normalized = raw == null ? "run" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "run" -> Mode.RUN;
            case "test" -> Mode.TEST;
            default -> throw new IllegalArgumentException("Invalid --mode. Use run|test");
        };
    }

    private final class TestResourcesLogTail {
        private final TuiTestResourcesMonitor.LogTail delegate;

        private TestResourcesLogTail(Path project) {
            this.delegate = new TuiTestResourcesMonitor.LogTail(project);
        }

        private Path project() {
            return delegate.project();
        }

        private void refresh() {
            delegate.refresh(controller, PyronautDelegatingTuiCommand.this::appendLog);
        }
    }

    private static final class ManagedProcess {
        private final long generation;
        private final Process process;
        private final String managementServerUri;

        private ManagedProcess(long generation, Process process, String managementServerUri) {
            this.generation = generation;
            this.process = process;
            this.managementServerUri = managementServerUri;
        }
    }

    private record TestResourcesConnection(String serverUri, String token, String readTimeout) {
        private static TestResourcesConnection fromEnvironment(Map<String, String> environment) {
            return fromMonitor(TuiTestResourcesMonitor.Connection.fromEnvironment(environment));
        }

        private static TestResourcesConnection fromMonitor(TuiTestResourcesMonitor.Connection connection) {
            return new TestResourcesConnection(connection.serverUri(), connection.token(), connection.readTimeout());
        }

        private TuiTestResourcesMonitor.Connection toMonitor() {
            return new TuiTestResourcesMonitor.Connection(serverUri, token, readTimeout);
        }
    }

    private enum ManagedCommandTarget {
        RUN,
        TEST
    }
}
