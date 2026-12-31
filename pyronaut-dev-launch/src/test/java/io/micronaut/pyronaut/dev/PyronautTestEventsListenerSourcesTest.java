package io.micronaut.pyronaut.dev;

import io.micronaut.dev.test.TestFailure;
import io.micronaut.dev.test.TestId;
import io.micronaut.dev.test.TestOutcome;
import io.micronaut.dev.test.TestOutput;
import io.micronaut.dev.test.TestRunStarted;
import io.micronaut.dev.test.TestRunSummary;
import io.micronaut.dev.test.TestSelection;
import io.micronaut.dev.test.TestStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The sources of the test classes a launcher writes for a guest language that JUnit runs as classes, and what the
 * events say of a failure and of text that is no JSON as it is.
 */
class PyronautTestEventsListenerSourcesTest {

    @TempDir
    Path directory;

    private static final TestId BOOKS = new TestId(
        "[engine:junit-jupiter]/[class:books_test]/[method:lists()]", "books_test", "lists()", "lists the books");

    @Test
    void aTestClassIsNamedByTheFileTheSourcesSayItWasWrittenFor() throws IOException {
        Path sources = directory.resolve("test-sources.properties");
        Files.writeString(sources, "books_test=test/books.test.ts\n");
        PyronautTestEventsListener listener = new PyronautTestEventsListener(null, directory, "", () -> "run", sources);

        assertEquals("test/books.test.ts::lists()", listener.testId(BOOKS));

        // the launcher writes the file anew after an edit, and the next run reads it again
        Files.writeString(sources, "books_test=test/library/books.test.ts\n");
        Files.setLastModifiedTime(sources, FileTime.from(Instant.now().plusSeconds(10)));
        start(listener);
        assertEquals("test/library/books.test.ts::lists()", listener.testId(BOOKS));

        // and where it removed it, a class is named by itself
        Files.delete(sources);
        start(listener);
        assertEquals("books_test::lists()", listener.testId(BOOKS));
        start(listener);
        assertEquals("books_test::lists()", listener.testId(BOOKS));
    }

    @Test
    void sourcesThatCannotBeReadAreNone() throws IOException {
        Path notAFile = Files.createDirectories(directory.resolve("sources"));
        PyronautTestEventsListener listener = new PyronautTestEventsListener(null, directory, "", () -> "run", notAFile);

        assertEquals("books_test::lists()", listener.testId(BOOKS));
    }

    @Test
    void theEventsEscapeWhatJsonCannotHoldAsItIsAndDescribeAFailureWithoutATrace() throws IOException {
        Path file = directory.resolve("reports/events.ndjson");
        PyronautTestEventsListener listener = new PyronautTestEventsListener(file, directory, "", () -> "run");

        start(listener);
        listener.output(BOOKS, TestOutput.STDERR, "a\\b\b\f\r\t\u0001");
        listener.testFinished(BOOKS, new TestOutcome(TestStatus.ERRORED, Duration.ZERO, new TestFailure("IllegalStateException", "broken", ""), null));
        listener.testFinished(BOOKS, new TestOutcome(TestStatus.FAILED, Duration.ZERO, new TestFailure("AssertionError", null, ""), null));
        listener.runFinished(new TestRunSummary("run", 1, 0, 1, 0, Duration.ZERO, false, true));

        List<String> lines = Files.readAllLines(file);
        assertTrue(lines.get(1).endsWith("\"payload\":{\"stream\":\"stderr\",\"text\":\"a\\\\b\\b\\f\\r\\t\\u0001\"}}"), lines.get(1));
        assertTrue(lines.get(2).endsWith("\"payload\":{\"failure\":\"IllegalStateException: broken\"}}"), lines.get(2));
        assertTrue(lines.get(3).endsWith("\"payload\":{\"failure\":\"AssertionError\"}}"), lines.get(3));

        // an event outside a run is appended to what the last run wrote
        listener.testStarted(BOOKS);
        assertEquals(lines.size() + 1, Files.readAllLines(file).size());
    }

    @Test
    void aReportThatCannotBeWrittenLeavesTheTestsToRun() throws IOException {
        Path blocked = Files.writeString(directory.resolve("blocked"), "a file where a directory would be");
        PyronautTestEventsListener listener = new PyronautTestEventsListener(blocked.resolve("events.ndjson"), directory, "", () -> "run");

        assertDoesNotThrow(() -> {
            start(listener);
            listener.testStarted(BOOKS);
            listener.runFinished(new TestRunSummary("run", 0, 0, 0, 0, Duration.ZERO, false, true));
        });
        assertFalse(Files.isDirectory(blocked));
    }

    @Test
    void theListenerTheServiceLoaderCreatesReadsTheSystemProperties() throws IOException {
        Path file = directory.resolve("events.ndjson");
        Path sources = Files.writeString(directory.resolve("test-sources.properties"), "books_test=test/books.test.ts\n");
        String[] keys = {PyronautTestEventsListener.EVENTS_PROPERTY, PyronautTestEventsListener.PROJECT_DIR_PROPERTY,
            PyronautTestEventsListener.TESTS_ROOT_PROPERTY, PyronautTestEventsListener.SOURCES_PROPERTY};
        String[] values = {file.toString(), directory.toString(), "tests", sources.toString()};
        String[] previous = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            previous[i] = System.getProperty(keys[i]);
            System.setProperty(keys[i], values[i]);
        }
        try {
            PyronautTestEventsListener listener = new PyronautTestEventsListener();
            start(listener);
            listener.testStarted(BOOKS);
            assertTrue(Files.readAllLines(file).get(1).contains("\"testId\":\"test/books.test.ts::lists()\""));
        } finally {
            for (int i = 0; i < keys.length; i++) {
                if (previous[i] == null) {
                    System.clearProperty(keys[i]);
                } else {
                    System.setProperty(keys[i], previous[i]);
                }
            }
        }
    }

    private static void start(PyronautTestEventsListener listener) {
        listener.runStarted(new TestRunStarted("run", "pyronaut", TestSelection.all(), Instant.now()));
    }
}
