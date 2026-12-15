package io.micronaut.test.pytest;

import io.micronaut.test.pytest.execution.JUnitReportWriter;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestExecutionResult;
import org.opentest4j.TestAbortedException;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PythonAssertionErrorTest {

    @Test
    void filtersLauncherAndCliStackFramesFromPythonAssertionFailures() {
        StackTraceElement[] filtered = PythonAssertionError.filterStackTrace(new StackTraceElement[] {
            new StackTraceElement("tests.test_demo", "test_failure", "test_demo.py", 3),
            new StackTraceElement(
                null,
                "org.graalvm.nativeimage.builder",
                null,
                "com.oracle.svm.core.reflect.SubstrateMethodAccessor",
                "invoke",
                "SubstrateMethodAccessor.java",
                117
            ),
            new StackTraceElement("com.oracle.svm.truffle.api.SubstrateOptimizedCallTarget", "invokeCallBoundary", "SubstrateOptimizedCallTarget.java", 124),
            new StackTraceElement("io.micronaut.test.pytest.execution.PytestTestExecutor", "execute", "PytestTestExecutor.java", 123),
            new StackTraceElement("io.micronaut.test.pytest.PytestTestEngine", "execute", "PytestTestEngine.java", 159),
            new StackTraceElement("org.junit.platform.launcher.core.EngineExecutionOrchestrator", "executeEngine", "EngineExecutionOrchestrator.java", 246),
            new StackTraceElement("io.micronaut.pyronaut.test.PyronautTestMain", "call", "PyronautTestMain.java", 212),
            new StackTraceElement("picocli.CommandLine", "execute", "CommandLine.java", 2174)
        });

        assertEquals(1, filtered.length);
        assertEquals("tests.test_demo", filtered[0].getClassName());
        assertFalse(Arrays.toString(filtered).contains("PytestTestExecutor"));
        assertFalse(Arrays.toString(filtered).contains("PytestTestEngine"));
        assertFalse(Arrays.toString(filtered).contains("EngineExecutionOrchestrator"));
        assertFalse(Arrays.toString(filtered).contains("PyronautTestMain"));
        assertFalse(Arrays.toString(filtered).contains("picocli"));
        assertFalse(Arrays.toString(filtered).contains("SubstrateMethodAccessor"));
        assertFalse(Arrays.toString(filtered).contains("SubstrateOptimizedCallTarget"));
    }

    @Test
    void pythonFramesBecomeTheStackTraceInnermostFirst() {
        PythonAssertionError failure = PythonAssertionError.fromPython("assert 1 == 2", List.of(
            new PythonAssertionError.PythonFrame("tests.test_demo", "test_failure", "tests/test_demo.py", 12),
            new PythonAssertionError.PythonFrame(null, "helper", "/app/src/demo/helpers.py", 4)
        ));

        StackTraceElement[] stackTrace = failure.getStackTrace();
        assertEquals(2, stackTrace.length);
        assertEquals("helpers.helper(helpers.py:4)", stackTrace[0].toString());
        assertEquals("tests.test_demo.test_failure(test_demo.py:12)", stackTrace[1].toString());
        assertEquals("assert 1 == 2", failure.toString());
        assertEquals("tests/test_demo.py:12 in test_failure", failure.pythonFrames().get(0).location());
    }

    @Test
    void windowsPathsNameTheirFile() {
        StackTraceElement element = new PythonAssertionError.PythonFrame("test_demo", "test_failure", "C:\\app\\tests\\test_demo.py", 3)
            .toStackTraceElement();

        assertEquals("test_demo.py", element.getFileName());
        assertEquals(3, element.getLineNumber());
    }

    @Test
    void failuresWithoutPythonFramesKeepTheJavaRendering() {
        PythonAssertionError failure = new PythonAssertionError("Collection failed");

        assertTrue(failure.pythonFrames().isEmpty());
        assertEquals("io.micronaut.test.pytest.PythonAssertionError: Collection failed", failure.toString());
    }

    @Test
    void theMessageAndCauseConstructorAcceptsANullCause() {
        PythonAssertionError failure = new PythonAssertionError("Collection failed", null);

        assertEquals("Collection failed", failure.getMessage());
        assertTrue(failure.pythonFrames().isEmpty());
    }

    @Test
    void reportDetailsKeepTheShortReasonOfAnAbortedTest() {
        TestExecutionResult skipped = TestExecutionResult.aborted(new TestAbortedException("needs a database"));
        TestExecutionResult failed = TestExecutionResult.failed(PythonAssertionError.fromPython("assert 1 == 2", List.of(
            new PythonAssertionError.PythonFrame("test_demo", "test_failure", "tests/test_demo.py", 12)
        )));

        assertEquals("org.opentest4j.TestAbortedException: needs a database", JUnitReportWriter.details(skipped));
        assertTrue(JUnitReportWriter.details(failed).contains("\tat test_demo.test_failure(test_demo.py:12)"),
            JUnitReportWriter.details(failed));
        assertEquals("", JUnitReportWriter.details(TestExecutionResult.successful()));
    }
}
