package io.micronaut.pyronaut.test;

import io.micronaut.test.pytest.PythonAssertionError;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestIdentifier;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestProgressReporterTest {

    private static String visible(String output) {
        return output.replaceAll("\\u001B\\[[0-9;?]*[A-Za-z]", "")
            .replaceAll("\\u001B]8;;[^\\u001B]*\\u001B\\\\", "")
            .replace("\r", "");
    }

    private static TestIdentifier pytest(String nodeId) {
        return TestIdentifier.from(new AbstractTestDescriptor(UniqueId.forEngine("pyronaut-pytest").append("test", nodeId), nodeId) {
            @Override
            public Type getType() {
                return Type.TEST;
            }
        });
    }

    private static TestIdentifier javaTest(String className, String method) {
        return TestIdentifier.from(new AbstractTestDescriptor(UniqueId.forEngine("junit-jupiter").append("method", method), method + "()",
            MethodSource.from(className, method)) {
            @Override
            public Type getType() {
                return Type.TEST;
            }
        });
    }

    private static TestIdentifier container(String name) {
        return TestIdentifier.from(new AbstractTestDescriptor(UniqueId.forEngine("pyronaut-pytest").append("file", name), name) {
            @Override
            public Type getType() {
                return TestDescriptor.Type.CONTAINER;
            }
        });
    }

    @Test
    void plainModePrintsDeterministicLines() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        TestIdentifier index = pytest("tests/test_app.py::test_index");
        TestIdentifier broken = pytest("tests/test_app.py::test_broken");
        try (TestProgressReporter reporter = new TestProgressReporter(new PrintStream(buffer), false, false, false)) {
            reporter.executionStarted(index);
            reporter.executionFinished(index, TestExecutionResult.successful());
            reporter.executionStarted(broken);
            reporter.executionFinished(broken, TestExecutionResult.failed(new AssertionError("assert 1 == 2\n +  where 2 = len([])")));
            reporter.executionSkipped(pytest("tests/test_app.py::test_later"), "not yet");
            reporter.summary(Path.of("reports"));
        }

        String output = buffer.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("> tests/test_app.py::test_index"), output);
        assertTrue(output.matches("(?s).*PASSED tests/test_app.py::test_index \\(\\d+\\.\\ds\\).*"), output);
        assertTrue(output.contains("FAILED tests/test_app.py::test_broken"), output);
        assertTrue(output.contains("      AssertionError: assert 1 == 2"), output);
        assertTrue(output.contains("      +  where 2 = len([])"), output);
        assertTrue(output.contains("SKIPPED tests/test_app.py::test_later (skipped: not yet)"), output);
        assertTrue(output.matches("(?s).*1 of 2 tests failed, 1 skipped in \\d+\\.\\ds.*"), output);
        assertTrue(output.contains("Test reports directory: reports"), output);
        assertTrue(output.contains("Test report: " + Path.of("reports/index.html").toUri()), output);
        assertFalse(output.contains(""), output);
    }

    @Test
    void interactiveModeCollapsesTestsIntoStatusLinesWithReportLink() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        TestIdentifier index = pytest("tests/test_app.py::test_index");
        TestIdentifier converter = javaTest("com.example.ConverterTest", "convertsValues");
        try (TestProgressReporter reporter = new TestProgressReporter(new PrintStream(buffer), true, false, false)) {
            reporter.error("force a frame");
            assertTrue(visible(buffer.toString(StandardCharsets.UTF_8)).contains("Starting test runtime"));
            reporter.planStarted(2);
            reporter.executionStarted(index);
            reporter.executionStarted(converter);
            reporter.error("force a frame");
            String mid = visible(buffer.toString(StandardCharsets.UTF_8));
            assertTrue(mid.contains("Running tests - 0/2 done"), mid);
            assertTrue(mid.contains("L tests/test_app.py::test_index"), mid);
            assertTrue(mid.contains("L ConverterTest.convertsValues()"), mid);

            reporter.executionFinished(index, TestExecutionResult.successful());
            reporter.executionFinished(converter, TestExecutionResult.failed(new IllegalStateException("boom")));
            reporter.executionFinished(container("tests/test_setup.py"), TestExecutionResult.failed(new RuntimeException("import failed")));
            reporter.summary(Path.of("/tmp/reports"));
        }

        String output = visible(buffer.toString(StandardCharsets.UTF_8));
        assertTrue(output.contains("  + tests/test_app.py::test_index ("), output);
        assertTrue(output.contains("  x ConverterTest.convertsValues() ("), output);
        assertTrue(output.contains("      IllegalStateException: boom"), output);
        assertTrue(output.contains("  x tests/test_setup.py (error)"), output);
        assertTrue(output.contains("      RuntimeException: import failed"), output);
        assertTrue(output.matches("(?s).*\\[\\d+\\.\\ds] x 1 of 2 tests failed, 1 error \\(\\d+\\.\\ds\\).*"), output);
        assertTrue(output.contains("  Report: file:///tmp/reports/index.html"), output);
        assertTrue(buffer.toString(StandardCharsets.UTF_8).contains("]8;;file:///tmp/reports/index.html"));
    }

    @Test
    void interactiveSuccessSummaryUsesCheckGlyphs() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        TestIdentifier index = pytest("tests/test_app.py::test_index");
        try (TestProgressReporter reporter = new TestProgressReporter(new PrintStream(buffer, true, StandardCharsets.UTF_8), true, true, true)) {
            reporter.executionStarted(index);
            reporter.executionFinished(index, TestExecutionResult.successful());
            reporter.summary(null);
        }

        String output = buffer.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("[32m✓[0m tests/test_app.py::test_index"), output);
        assertTrue(visible(output).matches("(?s).*✓ 1 test passed \\(\\d+\\.\\ds\\).*"), output);
    }

    @Test
    void failureLinesKeepPythonMessagesAndTrimJavaStacks() {
        RuntimeException failure = new RuntimeException("first\nsecond");
        List<String> lines = TestProgressReporter.failureLines(failure);
        assertEquals("RuntimeException: first", lines.get(0));
        assertEquals("second", lines.get(1));
        assertTrue(lines.stream().filter(line -> line.startsWith("  at ")).count() <= 6, lines.toString());
        assertTrue(lines.size() <= 31);
    }

    @Test
    void failureLinesOfPythonFailuresPointAtThePythonCode() {
        PythonAssertionError failure = PythonAssertionError.fromPython("assert (6 + 1) == (3 * 2)\n +  where 6 = sum([1, 2, 3])", List.of(
            new PythonAssertionError.PythonFrame("test_app", "test_sum", "tests/test_app.py", 9),
            new PythonAssertionError.PythonFrame("app.util", "total", "src/app/util.py", 3)
        ));

        List<String> lines = TestProgressReporter.failureLines(failure);

        assertEquals(List.of(
            "assert (6 + 1) == (3 * 2)",
            " +  where 6 = sum([1, 2, 3])",
            "  at src/app/util.py:3 in total",
            "  at tests/test_app.py:9 in test_sum"
        ), lines);
    }

    @Test
    void failureLinesOfADeepPythonTracebackShowTheInnermostFrames() {
        List<PythonAssertionError.PythonFrame> frames = new java.util.ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            frames.add(new PythonAssertionError.PythonFrame("app", "f" + i, "src/app.py", i));
        }

        List<String> lines = TestProgressReporter.failureLines(PythonAssertionError.fromPython("RecursionError: too deep", frames));

        assertEquals(List.of(
            "RecursionError: too deep",
            "  at src/app.py:10 in f10",
            "  at src/app.py:9 in f9",
            "  at src/app.py:8 in f8",
            "  at src/app.py:7 in f7",
            "  at src/app.py:6 in f6",
            "  at src/app.py:5 in f5",
            "  ..."
        ), lines);
    }

    @Test
    void failureLinesOfALongPythonMessageKeepTheFailingLocation() {
        String message = "assert response.status == 200\n" + "server traceback line\n".repeat(40);
        PythonAssertionError failure = PythonAssertionError.fromPython(message, List.of(
            new PythonAssertionError.PythonFrame("test_app", "test_index", "tests/test_app.py", 12)
        ));

        List<String> lines = TestProgressReporter.failureLines(failure);

        assertEquals(31, lines.size(), lines.toString());
        assertEquals("assert response.status == 200", lines.getFirst());
        assertEquals("  ... (12 more lines in the report)", lines.get(29));
        assertEquals("  at tests/test_app.py:12 in test_index", lines.getLast());
    }
}
