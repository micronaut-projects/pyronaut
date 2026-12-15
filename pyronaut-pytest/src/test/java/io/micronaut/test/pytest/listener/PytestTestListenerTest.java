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
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.TestExecutionResult;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PytestTestListenerTest {

    private final PytestTestListener listener = new PytestTestListener() {
        @Override
        public void onOutput(String testId, String stream, String text) {
        }

        @Override
        public void beforeFile(String file) {
        }

        @Override
        public void afterFile(String file, TestExecutionResult result) {
        }

        @Override
        public void beforeTest(String testId, Value item) {
        }

        @Override
        public void afterTest(String testId, Value item, TestExecutionResult result) {
        }

        @Override
        public void onResult(TestExecutionResult result) {
        }
    };

    @Test
    void failedPythonResultSkipsMalformedFrames() {
        try (Context context = Context.create("python")) {
            Value frames = context.eval("python", """
                [
                    ("tests.test_app", "test_sum", "tests/test_app.py", 9),
                    None,
                    ("too", "short"),
                    (None, "helper", "/abs/helper.py", "not a line"),
                ]
                """);

            TestExecutionResult result = listener.failedPythonResult("assert 1 == 2", frames);

            assertEquals(TestExecutionResult.Status.FAILED, result.getStatus());
            PythonAssertionError error = assertInstanceOf(PythonAssertionError.class, result.getThrowable().orElseThrow());
            assertEquals("assert 1 == 2", error.getMessage());
            assertEquals(List.of(
                new PythonAssertionError.PythonFrame("tests.test_app", "test_sum", "tests/test_app.py", 9),
                new PythonAssertionError.PythonFrame(null, "helper", "/abs/helper.py", -1)
            ), error.pythonFrames());
        }
    }

    @Test
    void failedPythonResultWithoutFramesKeepsTheMessage() {
        TestExecutionResult result = listener.failedPythonResult("ValueError: bad", null);

        PythonAssertionError error = assertInstanceOf(PythonAssertionError.class, result.getThrowable().orElseThrow());
        assertTrue(error.pythonFrames().isEmpty());
        assertEquals("ValueError: bad", error.getMessage());
    }
}
