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
package io.micronaut.test.pytest.execution;

import io.micronaut.context.python.GraalPyContextFactory;
import io.micronaut.context.python.PythonContextRuntime;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.EngineExecutionListener;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failing setup, call or teardown phase fails the test even when another phase skips,
 * and the published failure is the failing phase's.
 */
@Timeout(120)
class PhaseOutcomePrecedenceTest {
    @TempDir
    Path tempDir;

    @AfterEach
    @BeforeEach
    void resetRuntime() {
        PythonContextRuntime.setReuseContext(false);
        PythonContextRuntime.resetContext();
    }

    @Test
    void finalizerSkipDoesNotHideAFailingBody() throws Exception {
        String finished = runSingleTest("test_body_fails.py", "test_body_fails", """
            import pytest

            @pytest.fixture
            def skipping_finalizer():
                yield
                pytest.skip('finalizer skipped')

            def test_body_fails(skipping_finalizer):
                raise RuntimeError('body failed 1717')
            """);

        // The body's failure is published, not the finalizer's later skip.
        assertTrue(finished.contains("\"status\":\"FAILED\""), finished);
        // The frames are separated by the platform's line separator
        assertEquals(List.of("RuntimeError: body failed 1717", "\tat test_body_fails.test_body_fails(test_body_fails.py:9)"),
            failure(finished).lines().limit(2).toList(), finished);
        assertFalse(finished.contains("finalizer skipped"), finished);
    }

    @Test
    void failingFinalizerFailsATestSkippedInSetup() throws Exception {
        String finished = runSingleTest("test_setup_skips.py", "test_setup_skips", """
            import pytest

            @pytest.fixture
            def failing_finalizer():
                yield
                raise RuntimeError('finalizer failed 2323')

            @pytest.fixture
            def skipping_setup(failing_finalizer):
                pytest.skip('setup skipped')

            def test_setup_skips(skipping_setup):
                pass
            """);

        assertFailedInFinalizer(finished, "at test_setup_skips.failing_finalizer(test_setup_skips.py:6)");
    }

    @Test
    void finalizerErrorOfAnExpectedFailureStaysExpected() throws Exception {
        // Like pytest, which reports the teardown error of an xfail test as xfailed too.
        String finished = runSingleTest("test_body_xfails.py", "test_body_xfails", 0, """
            import pytest

            @pytest.fixture
            def failing_finalizer():
                yield
                raise RuntimeError('finalizer failed 2323')

            @pytest.mark.xfail(reason='known body failure')
            def test_body_xfails(failing_finalizer):
                raise RuntimeError('body failed 1717')
            """);

        assertTrue(finished.contains("\"status\":\"ABORTED\""), finished);
        assertTrue(finished.contains("known body failure"), finished);
    }

    private static void assertFailedInFinalizer(String finished, String location) {
        assertTrue(finished.contains("\"status\":\"FAILED\""), finished);
        assertTrue(finished.contains("RuntimeError: finalizer failed 2323"), finished);
        // The teardown error's own Python traceback is published, not the earlier skip.
        assertTrue(finished.contains(location), finished);
    }

    private String runSingleTest(String fileName, String testName, String source) throws Exception {
        return runSingleTest(fileName, testName, 1, source);
    }

    private String runSingleTest(String fileName, String testName, int expectedExitCode, String source) throws Exception {
        Path testFile = tempDir.resolve(fileName);
        Files.writeString(testFile, source, StandardCharsets.UTF_8);
        Path junitXml = tempDir.resolve("junit.xml");
        Path eventsReport = tempDir.resolve("events.ndjson");
        try (Context context = GraalPyContextFactory.bootstrapReusableContext(getClass().getClassLoader())) {
            JUnitPytestTestListener listener = new JUnitPytestTestListener(
                EngineExecutionListener.NOOP,
                Set.of(),
                tempDir.resolve("index.html").toString(),
                tempDir.resolve("last-nodeid.txt").toString(),
                eventsReport.toString()
            );
            Value runner = context.eval("python", "from pyronaut.test import run_pytest\nrun_pytest");

            Value exitCode = runner.execute(new String[]{testFile + "::" + testName}, listener, junitXml.toString());

            String events = Files.readString(eventsReport, StandardCharsets.UTF_8);
            assertEquals(expectedExitCode, exitCode.asInt(), events);
            List<String> finished = events.lines()
                .filter(line -> line.contains("\"eventType\":\"test_finished\""))
                .toList();
            assertEquals(1, finished.size(), events);
            return finished.get(0);
        }
    }

    private static final Pattern FAILURE_FIELD = Pattern.compile("\"failure\":\"((?:[^\"\\\\]|\\\\.)*)\"");

    /**
     * The failure field of a finished event, unescaped.
     */
    private static String failure(String finished) {
        Matcher matcher = FAILURE_FIELD.matcher(finished);
        assertTrue(matcher.find(), finished);
        String escaped = matcher.group(1);
        StringBuilder text = new StringBuilder(escaped.length());
        for (int i = 0; i < escaped.length(); i++) {
            char c = escaped.charAt(i);
            if (c != '\\' || i + 1 == escaped.length()) {
                text.append(c);
                continue;
            }
            char next = escaped.charAt(++i);
            switch (next) {
                case 'n' -> text.append('\n');
                case 'r' -> text.append('\r');
                case 't' -> text.append('\t');
                default -> text.append(next);
            }
        }
        return text.toString();
    }
}
