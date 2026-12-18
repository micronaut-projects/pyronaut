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
package io.micronaut.test.pytest.listener;

import io.micronaut.test.pytest.PythonAssertionError;
import org.graalvm.polyglot.Value;
import org.junit.platform.engine.TestExecutionResult;

import java.util.ArrayList;
import java.util.List;


/**
 * Listener interface for pytest test execution events.
 * This interface allows Java code to receive notifications about pytest test execution.
 */
public interface PytestTestListener {

    /**
     * Forward per-test output captured by the pytest plugin.
     * @param testId pytest nodeid (e.g. path/to/test.py::test_name)
     * @param stream one of "stdout", "stderr" or "log"
     * @param text full text captured for this test phase
     */
    void onOutput(String testId, String stream, String text);

    /**
     * Take console output written through the Java standard streams (for
     * example application logging) since the previous call, so the pytest
     * plugin can attach it to the current test phase as a report section.
     *
     * @param testId pytest nodeid of the running test
     * @param stream one of "stdout" or "stderr"
     * @return the captured text, or {@code null} when console output is not being captured
     */
    default String drainConsoleOutput(String testId, String stream) {
        return null;
    }

    /**
     * Mark the end of the session bootstrap: console output written so far
     * (test session banner, application startup logging) belongs to the
     * session rather than to the first test that runs.
     */
    default void stashSessionConsoleOutput() {
    }

    /**
     * Called before pytest starts processing a test file.
     *
     * @param file the path to the Python test file
     */
    void beforeFile(String file);

    /**
     * Called after pytest finishes processing a test file.
     *
     * @param file the path to the Python test file
     * @param result The result
     */
    void afterFile(String file, TestExecutionResult result);

    /**
     * Called before an individual test starts execution.
     *
     * @param testId the unique identifier of the test
     * @param item The pytest function to be executed
     */
    void beforeTest(String testId, Value item);

    /**
     * Called when an individual test enters its teardown phase, before fixture finalizers run.
     * The test result is reported later through {@link #afterTest(String, Value, TestExecutionResult)},
     * once the teardown outcome is known.
     *
     * @param testId the unique identifier of the test
     * @param item The pytest function that was executed
     */
    default void beforeTeardown(String testId, Value item) {
    }

    /**
     * Called after an individual test finishes execution.
     *
     * @param testId the unique identifier of the test
     * @param item The pytest function that was executed
     * @param result The test execution result
     *
     */
    void afterTest(String testId, Value item, TestExecutionResult result);

    /**
     * Called when test execution is complete.
     *
     * @param result The overall test execution result
     */
    void onResult(TestExecutionResult result);

    /**
     * Called for each test the pytest arguments, such as {@code -k}, deselect.
     *
     * @param testId the pytest node id of the deselected test
     */
    default void deselected(String testId) {
    }

    /**
     * Called when pytest stopped after a failure, as {@code -x} or {@code --maxfail} make it, before running every
     * test it collected, whether the option was given on the command line or in the pytest configuration.
     */
    default void stoppedEarly() {
    }

    /**
     * The tests pytest collected but did not run that {@link #onResult} reported as skipped, so pytest's own JUnit XML
     * report can skip the same ones.
     *
     * @return the pytest node ids of those tests
     */
    default java.util.List<String> skippedUnrunTests() {
        return java.util.List.of();
    }

    /**
     * Called, once collection has finished, for each test pytest is to run: those the pytest arguments selected.
     *
     * @param testId the pytest node id of the test
     */
    default void collected(String testId) {
    }

    /**
     * Build a successful test execution result without requiring Python-side class lookup.
     *
     * @return A successful result
     */
    default TestExecutionResult successfulResult() {
        return TestExecutionResult.successful();
    }

    /**
     * Build a failed test execution result backed by a runtime exception.
     *
     * @param message The failure message
     * @return A failed result
     */
    default TestExecutionResult failedResult(String message) {
        return TestExecutionResult.failed(new RuntimeException(message));
    }

    /**
     * Build a failed test execution result backed by a PythonAssertionError.
     *
     * @param message The failure message
     * @return A failed result
     */
    default TestExecutionResult failedAssertionResult(String message) {
        return TestExecutionResult.failed(new PythonAssertionError(message));
    }

    /**
     * Build a failed test execution result for an exception Python code raised, backed by a
     * PythonAssertionError whose stack trace holds the frames of the Python traceback.
     *
     * @param message The failure as pytest reports it: for an assertion, the assertion and its explanation
     * @param frames The frames of the traceback, outermost first, each a sequence of the module, the function,
     *               the path and the line
     * @return A failed result
     * @since 0.2.0
     */
    default TestExecutionResult failedPythonResult(String message, Value frames) {
        List<PythonAssertionError.PythonFrame> pythonFrames = new ArrayList<>();
        if (frames != null && frames.hasArrayElements()) {
            for (long i = 0; i < frames.getArraySize(); i++) {
                Value frame = frames.getArrayElement(i);
                if (frame == null || !frame.hasArrayElements() || frame.getArraySize() < 4) {
                    continue;
                }
                Value module = frame.getArrayElement(0);
                Value line = frame.getArrayElement(3);
                pythonFrames.add(new PythonAssertionError.PythonFrame(
                    module.isNull() ? null : module.asString(),
                    frame.getArrayElement(1).asString(),
                    frame.getArrayElement(2).asString(),
                    line.fitsInInt() ? line.asInt() : -1
                ));
            }
        }
        return TestExecutionResult.failed(PythonAssertionError.fromPython(message, pythonFrames));
    }

    /**
     * Build an aborted test execution result for pytest skip/xfail outcomes.
     *
     * @param message The skip or xfail reason
     * @return An aborted result
     */
    default TestExecutionResult abortedResult(String message) {
        return TestExecutionResult.aborted(new RuntimeException(message));
    }
}
