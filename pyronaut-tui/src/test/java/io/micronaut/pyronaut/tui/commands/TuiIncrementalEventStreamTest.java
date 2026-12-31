package io.micronaut.pyronaut.tui.commands;

import io.micronaut.python.cli.ui.UiController;
import io.micronaut.python.cli.ui.UiModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TuiIncrementalEventStreamTest {

    @TempDir
    Path reports;

    @Test
    void buildsTheTreeOfARunFromItsEvents() throws Exception {
        Path events = reports.resolve("events.ndjson");
        Files.writeString(events, String.join("\r\n",
            "{\"eventType\":\"session_started\",\"runId\":\"r1\",\"seq\":1}",
            "",
            "{\"eventType\":\"test_started\",\"runId\":\"r1\",\"seq\":2,\"testId\":\"tests/test_books.py::test_list\"}",
            "{\"eventType\":\"test_output\",\"runId\":\"r1\",\"seq\":3,\"testId\":\"tests/test_books.py::test_list\",\"payload\":{\"stream\":\"stdout\",\"text\":\" listing \"}}",
            "{\"eventType\":\"test_output\",\"runId\":\"r1\",\"seq\":4,\"testId\":\"tests/test_books.py::test_list\",\"payload\":{\"text\":\"no stream\"}}",
            "{\"eventType\":\"test_output\",\"runId\":\"r1\",\"seq\":5,\"testId\":\"tests/test_books.py::test_list\",\"payload\":{\"text\":\" \"}}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":6,\"testId\":\"tests/test_books.py::test_list\",\"status\":\"SUCCESSFUL\"}",
            "{\"eventType\":\"test_started\",\"runId\":\"r1\",\"seq\":7,\"testId\":\"tests/test_books.py::test_create\"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":8,\"testId\":\"tests/test_books.py::test_create\",\"status\":\"failed\",\"payload\":{\"failure\":\"assert 1 == 2\"}}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":9,\"testId\":\"Standalone\",\"status\":\"SKIPPED\"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":10,\"testId\":\"Aborted\",\"status\":\"ABORTED\"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":11,\"testId\":\"Pending\",\"status\":\"PENDING\"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":12,\"testId\":\"StillRunning\",\"status\":\"RUNNING\"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":13,\"testId\":\"NoStatus\"}",
            "{\"eventType\":\"test_started\",\"runId\":\"r1\",\"seq\":14,\"testId\":\" \"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":15}",
            "{\"eventType\":\"test_output\",\"runId\":\"r1\",\"seq\":16}",
            "{\"eventType\":\"something_else\",\"runId\":\"r1\",\"seq\":17}",
            "{\"runId\":\"r1\",\"seq\":18}",
            "not json",
            "{\"eventType\":\"session_finished\",\"runId\":\"r1\",\"seq\":19}",
            ""));
        UiController controller = new UiController();

        try (TuiIncrementalEventStream stream = new TuiIncrementalEventStream(events, new AtomicBoolean(), controller)) {
            stream.start();
            awaitSummary(controller, new UiController.TestSummary(2, 1, 2, 1, 1));
        }

        UiModel.TestSuite tree = assertInstanceOf(UiModel.TestSuite.class, controller.getTestTree());
        UiModel.TestClass books = tree.classes().get(0);
        assertEquals("tests/test_books.py", books.name());
        assertEquals(List.of("test_list", "test_create"), books.methods().stream().map(UiModel.TestMethod::name).toList());
        assertEquals(List.of("[stdout] listing", "[output] no stream"), books.methods().get(0).logs());
        assertEquals(Optional.of("assert 1 == 2"), books.methods().get(1).failureMessage());
        assertEquals(
            List.of("tests/test_books.py", "Standalone", "Aborted", "Pending", "StillRunning", "NoStatus"),
            tree.classes().stream().map(UiModel.TestClass::name).toList());
        assertTrue(controller.getNotificationHistory().stream()
            .anyMatch(notification -> notification.message().equals("Tests running (live updates)")));
    }

    @Test
    void ignoresTheEventsOfAnotherRunAndThoseSeenBefore() throws Exception {
        Path events = reports.resolve("events.ndjson");
        Files.writeString(events, String.join("\n",
            "{\"eventType\":\"session_started\",\"runId\":\"r1\",\"seq\":1}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":2,\"testId\":\"A::one\",\"status\":\"PASSED\"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":2,\"testId\":\"A::two\",\"status\":\"PASSED\"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"other\",\"seq\":3,\"testId\":\"A::three\",\"status\":\"PASSED\"}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":4,\"testId\":\"A::four\",\"status\":\"FAILED\"}",
            ""));
        UiController controller = new UiController();

        try (TuiIncrementalEventStream stream = new TuiIncrementalEventStream(events, new AtomicBoolean(), controller)) {
            stream.start();
            awaitSummary(controller, new UiController.TestSummary(1, 1, 0, 0, 0));
        }
    }

    @Test
    void startsOverForANewRunAndForAFileWrittenAnew() throws Exception {
        Path events = reports.resolve("events.ndjson");
        UiController controller = new UiController();

        try (TuiIncrementalEventStream stream = new TuiIncrementalEventStream(events, new AtomicBoolean(), controller)) {
            stream.start();
            Files.writeString(events, String.join("\n",
                "{\"eventType\":\"session_started\",\"runId\":\"r1\",\"seq\":1}",
                "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":2,\"testId\":\"A::one\",\"status\":\"PASSED\"}",
                "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":3,\"testId\":\"A::two\",\"status\":\"PASSED\"}",
                ""));
            awaitSummary(controller, new UiController.TestSummary(2, 0, 0, 0, 0));

            // a new session of pyronaut test supersedes the one tracked
            Files.writeString(events, String.join("\n",
                "{\"eventType\":\"session_started\",\"runId\":\"r2\",\"seq\":1}",
                "{\"eventType\":\"test_finished\",\"runId\":\"r2\",\"seq\":2,\"testId\":\"B::one\",\"status\":\"FAILED\"}",
                ""), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            awaitSummary(controller, new UiController.TestSummary(0, 1, 0, 0, 0));

            // a file shorter than what was read is a file written anew
            Files.writeString(events, String.join("\n",
                "{\"eventType\":\"session_started\",\"runId\":\"r3\",\"seq\":1}",
                "{\"eventType\":\"test_finished\",\"runId\":\"r3\",\"seq\":2,\"testId\":\"C\",\"status\":\"SKIPPED\"}",
                ""));
            awaitSummary(controller, new UiController.TestSummary(0, 0, 1, 0, 0));
        }
    }

    @Test
    void stopsWhenTheCommandShutsDown() throws Exception {
        Path events = reports.resolve("events.ndjson");
        AtomicBoolean shuttingDown = new AtomicBoolean(true);
        UiController controller = new UiController();
        Files.writeString(events, String.join("\n",
            "{\"eventType\":\"session_started\",\"runId\":\"r1\",\"seq\":1}",
            "{\"eventType\":\"test_finished\",\"runId\":\"r1\",\"seq\":2,\"testId\":\"A::one\",\"status\":\"PASSED\"}",
            ""));

        try (TuiIncrementalEventStream stream = new TuiIncrementalEventStream(events, shuttingDown, controller)) {
            stream.start();
            // the loop ends at once, and reads what the file holds a last time as it does
            awaitSummary(controller, new UiController.TestSummary(1, 0, 0, 0, 0));
        }
    }

    private static void awaitSummary(UiController controller, UiController.TestSummary expected) throws InterruptedException {
        await(() -> controller.getLastTestSummary().filter(expected::equals).isPresent());
        assertEquals(Optional.of(expected), controller.getLastTestSummary());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }
}
