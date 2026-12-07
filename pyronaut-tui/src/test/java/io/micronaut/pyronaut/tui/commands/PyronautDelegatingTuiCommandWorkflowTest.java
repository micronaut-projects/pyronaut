package io.micronaut.pyronaut.tui.commands;

import com.sun.net.httpserver.HttpServer;
import io.micronaut.python.cli.ui.Mode;
import io.micronaut.python.cli.ui.UiController;
import io.micronaut.python.cli.ui.UiModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workflows of the TUI, run with scripts in place of the Pyronaut tools.
 */
@DisabledOnOs(OS.WINDOWS)
class PyronautDelegatingTuiCommandWorkflowTest {

    private static final String PASSED_REPORT = """
        <testsuite name="tests" tests="1"><testcase classname="tests.test_books" name="test_list"/></testsuite>""";
    private static final String FAILED_REPORT = """
        <testsuite name="tests" tests="1" failures="1"><testcase classname="tests.test_books" name="test_list"><failure message="no"/></testcase></testsuite>""";

    @TempDir
    Path tempDir;

    private Path project;
    private Path reports;
    private UiController controller;
    private PyronautDelegatingTuiCommand command;

    @BeforeEach
    void setUp() throws Exception {
        project = Files.createDirectories(tempDir.resolve("project"));
        reports = project.resolve("__pyronaut__/reports/tests");
        controller = new UiController();
        command = new PyronautDelegatingTuiCommand();
        set("controller", controller);
        set("currentLogFile", project.resolve("tui.log"));
        set("traceDelegation", true);
        set("validateExecutable", script("validate", "echo validated"));
        set("processExecutable", script("process", "echo processed"));
    }

    @AfterEach
    void tearDown() throws Exception {
        call("shutdownActiveProcess");
        call("stopWatcher");
        call("stopTestResourcesPolling");
    }

    @Test
    void theTestWorkflowValidatesProcessesRunsTheTestsAndSummarizesTheirReport() throws Exception {
        set("testExecutable", script("test", "echo '[test-resources] Server Running: http://localhost:1'", "echo running the tests",
            writeReport(PASSED_REPORT)));

        call("testModeCycle", project, reports, "Executing test workflow", true);

        assertNotified("Change detected, rerunning tests");
        assertNotified("Executing test workflow (validate -> process -> test)");
        assertNotified("Test resources service started");
        assertNotified("Tests completed successfully");
        assertTrue(controller.getActivityLogLines().contains("validated"), controller.getActivityLogLines()::toString);
        assertTrue(controller.getActivityLogLines().contains("running the tests"));
        assertTrue(controller.getActivityLogLines().stream().anyMatch(line -> line.startsWith("[tui-delegate] ")));
        assertTrue(controller.getTestResourcesLogLines().contains("[test-resources] Server Running: http://localhost:1"));
        assertFalse(controller.isTesting());
        assertFalse(controller.isCompiling());
        // what the panel showed is in the log of the TUI as well
        assertTrue(Files.readString(project.resolve("tui.log")).contains("running the tests"));
    }

    @Test
    void failingTestsAndAFailingTestCommandAreToldApart() throws Exception {
        set("testExecutable", script("test", writeReport(FAILED_REPORT), "exit 1"));
        call("testModeCycle", project, reports, "Executing test workflow", false);
        assertNotified("Tests completed with failures");

        set("testExecutable", script("test", "exit 2"));
        call("testModeCycle", project, reports, "Executing test workflow", false);
        assertNotified("Test command exited with code 2");
    }

    @Test
    void aFailingValidationOrProcessingStopsEitherWorkflow() throws Exception {
        set("validateExecutable", script("validate", "exit 3"));
        call("testModeCycle", project, reports, "Executing test workflow", false);
        assertNotified("Configuration validation failed with exit code 3");
        call("runModeCycle", project, "Preparing run workflow", false);
        assertEquals(2, notifications("Configuration validation failed with exit code 3"));

        set("validateExecutable", script("validate", "exit 0"));
        set("processExecutable", script("process", "exit 4"));
        call("testModeCycle", project, reports, "Executing test workflow", false);
        assertNotified("Process failed with exit code 4");
        call("runModeCycle", project, "Preparing run workflow", true);
        assertNotified("Change detected, restarting run workflow");
        assertEquals(2, notifications("Process failed with exit code 4"));
        assertFalse(controller.isTesting());
    }

    @Test
    void aTestCommandThatCannotBeBuiltIsReported() throws Exception {
        Path nativeDev = script("pyronaut-dev", "exit 0");
        set("nativeDevExecutable", nativeDev);
        set("nativeCommands", Set.of("test"));

        call("testModeCycle", project, reports, "Executing test workflow", false);

        assertTrue(lastNotification().message().startsWith("Failed starting test command: Missing test scope cache"),
            lastNotification()::message);
    }

    @Test
    void theRunWorkflowStartsTheApplicationAndShowsItsEndpointsUntilItIsStopped() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/routes", exchange -> respond(exchange, "[{\"method\": \"GET\", \"uri\": \"/books\"}]"));
        server.createContext("/health", exchange -> respond(exchange, "{\"status\": \"UP\"}"));
        server.start();
        try {
            String uri = "http://127.0.0.1:" + server.getAddress().getPort();
            prepareNativeRun();
            set("nativeDevExecutable", script("pyronaut-dev", "echo 'Server Running: " + uri + "'", "exec sleep 60"));
            set("nativeCommands", Set.of("run"));

            call("runModeCycle", project, "Preparing run workflow", false);

            assertNotified("Run command started");
            await(() -> uri.equals(controller.getUrl()) && "UP".equals(controller.getManagementHealthStatus()));
            assertTrue(controller.getEndpoints().getFirst().contains("/books"), controller.getEndpoints()::toString);
            assertEquals(uri + "/health", controller.getManagementHealthUrl());

            call("shutdownActiveProcess");
            // the application was stopped by the TUI: it says nothing of its end
            Thread.sleep(300);
            assertFalse(notified("Run command exited"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void anApplicationThatEndsByItselfIsReported() throws Exception {
        prepareNativeRun();
        set("nativeDevExecutable", script("pyronaut-dev", "exit 5"));
        set("nativeCommands", Set.of("run"));

        call("runModeCycle", project, "Preparing run workflow", true);

        assertNotified("Run command restarted");
        await(() -> notified("Run command exited with code 5"));

        set("nativeDevExecutable", script("pyronaut-dev", "exit 0"));
        call("runModeCycle", project, "Preparing run workflow", false);
        await(() -> notified("Run command exited"));
    }

    @Test
    void aRunCommandThatCannotBeBuiltIsReported() throws Exception {
        set("runExecutable", tempDir.resolve("missing/bin/pyronaut-run"));

        call("runModeCycle", project, "Preparing run workflow", false);

        assertTrue(lastNotification().message().startsWith("Failed starting run command: "), lastNotification()::message);
    }

    @Test
    void theDirectSourceWorkflowsRunTheDevelopmentExecutableItself() throws Exception {
        set("directDevExecutable", script("pyronaut-dev-direct", "case \"$*\" in *direct.command=test*)",
            writeReport(PASSED_REPORT), "exit 0;;", "esac", "exec sleep 60"));

        call("runDirectSourceMode", project, "Preparing run workflow", true);
        assertNotified("Direct run command restarted");
        assertTrue(controller.isRunning());

        call("testDirectSourceMode", project, reports, "Executing test workflow", true);
        assertNotified("Change detected, rerunning direct tests");
        assertNotified("Direct tests completed successfully");

        set("directDevExecutable", script("pyronaut-dev-direct", writeReport(FAILED_REPORT), "exit 1"));
        call("testDirectSourceMode", project, reports, "Executing test workflow", false);
        assertNotified("Direct tests completed with failures");

        set("directDevExecutable", script("pyronaut-dev-direct", "exit 7"));
        call("testDirectSourceMode", project, reports, "Executing test workflow", false);
        assertNotified("Direct test command exited with code 7");

        call("runDirectSourceMode", project, "Preparing run workflow", false);
        assertNotified("Direct run command started");
        await(() -> notified("Direct run command exited with code 7"));
    }

    @Test
    void aDirectSourceExecutableThatCannotStartIsReported() throws Exception {
        set("directDevExecutable", tempDir.resolve("missing/pyronaut-dev"));

        call("runDirectSourceMode", project, "Preparing run workflow", false);
        assertTrue(lastNotification().message().startsWith("Failed starting direct run command: "), lastNotification()::message);

        call("testDirectSourceMode", project, reports, "Executing test workflow", false);
        assertTrue(controller.getNotificationHistory().stream().anyMatch(notification -> notification.message().startsWith("Failed running command: ")),
            () -> controller.getNotificationHistory().toString());
        assertNotified("Direct test command exited with code -1");
    }

    @Test
    void changedFilesRestartTheWorkflowOfTheModeTheyWereSeenIn() throws Exception {
        set("validateExecutable", script("validate", "exit 3"));
        List<Path> changed = List.of(project.resolve("src/b.py"), project.resolve("src/a.py"));

        // nothing runs before a mode was started
        call("onWatchChanges", Mode.RUN, changed);
        assertTrue(controller.getNotificationHistory().isEmpty());

        set("activeMode", Mode.RUN);
        set("currentProject", project);
        call("onWatchChanges", Mode.TEST, changed);
        assertTrue(controller.getNotificationHistory().isEmpty());
        call("onWatchChanges", Mode.RUN, List.of());
        assertTrue(controller.getNotificationHistory().isEmpty());

        call("onWatchChanges", Mode.RUN, changed);
        assertNotified("Detected file changes: 2");
        assertNotified("Change detected, restarting run workflow");
        assertEquals(List.of(project.resolve("src/a.py").toString(), project.resolve("src/b.py").toString()),
            controller.getUpdatedFiles().stream().map(UiModel.FileUpdate::path).toList());

        set("activeMode", Mode.TEST);
        call("onWatchChanges", Mode.TEST, changed);
        assertNotified("Change detected, rerunning tests");
    }

    @Test
    void theWatcherAndThePollerAreStartedOncePerProject() throws Exception {
        Files.createDirectories(project.resolve("src"));

        call("startWatcher", project, Mode.RUN);
        Object watcher = get("watchLoop");
        call("startWatcher", project, Mode.RUN);
        assertTrue(watcher == get("watchLoop"));
        call("stopWatcher");

        call("startTestResourcesPolling", project);
        assertEquals(UiController.TestResourcesStatus.UNAVAILABLE, controller.getTestResourcesSnapshot().status());
        Object poller = get("testResourcesPoller");
        call("startTestResourcesPolling", project);
        assertTrue(poller == get("testResourcesPoller"));
        call("stopTestResourcesPolling");
    }

    @Test
    void theModeIsRunUnlessTestIsAsked() throws Exception {
        assertEquals(Mode.RUN, callStatic("parseMode", (Object) null));
        assertEquals(Mode.TEST, callStatic("parseMode", " TEST "));
        InvocationTargetException invalid = assertThrows(InvocationTargetException.class, () -> callStatic("parseMode", "debug"));
        assertInstanceOf(IllegalArgumentException.class, invalid.getCause());
    }

    private void prepareNativeRun() throws IOException {
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Path jar = tempDir.resolve("deps/runtime-1.0.jar");
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "");
        Files.writeString(project.resolve("__pyronaut__/resolved-runtime-dependencies"), jar + "\n");
    }

    private String writeReport(String report) throws IOException {
        Path file = tempDir.resolve("report-" + report.hashCode() + ".xml");
        Files.writeString(file, report);
        return "mkdir -p '" + reports + "' && cp '" + file + "' '" + reports.resolve("junit.xml") + "'";
    }

    private Path script(String name, String... lines) throws IOException {
        Path file = tempDir.resolve("bin-" + System.nanoTime()).resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "#!/bin/sh\n" + String.join("\n", lines) + "\n");
        assertTrue(file.toFile().setExecutable(true));
        return file;
    }

    private void assertNotified(String message) {
        assertTrue(notified(message), () -> "no notification '" + message + "' in " + controller.getNotificationHistory());
    }

    private boolean notified(String message) {
        return notifications(message) > 0;
    }

    private long notifications(String message) {
        return controller.getNotificationHistory().stream().filter(notification -> notification.message().equals(message)).count();
    }

    private UiModel.Notification lastNotification() {
        return controller.getLastNotification();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out");
            Thread.sleep(25);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void set(String name, Object value) throws Exception {
        var field = PyronautDelegatingTuiCommand.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(command, value);
    }

    private Object get(String name) throws Exception {
        var field = PyronautDelegatingTuiCommand.class.getDeclaredField(name);
        field.setAccessible(true);
        return ((java.util.concurrent.atomic.AtomicReference<?>) field.get(command)).get();
    }

    private Object call(String name, Object... args) throws Exception {
        Method method = find(name, args.length);
        method.setAccessible(true);
        return method.invoke(command, args);
    }

    private static Object callStatic(String name, Object... args) throws Exception {
        Method method = find(name, args.length);
        method.setAccessible(true);
        return method.invoke(null, args);
    }

    private static Method find(String name, int parameters) throws NoSuchMethodException {
        for (Method method : PyronautDelegatingTuiCommand.class.getDeclaredMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == parameters) {
                return method;
            }
        }
        throw new NoSuchMethodException(name);
    }
}
