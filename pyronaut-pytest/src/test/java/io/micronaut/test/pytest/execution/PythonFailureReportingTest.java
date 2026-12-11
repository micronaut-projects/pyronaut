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
import io.micronaut.test.pytest.PythonAssertionError;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.EngineExecutionListener;
import org.junit.platform.engine.TestExecutionResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An exception a Python test raises is published as pytest reports it: the failing assertion, with the explanation
 * when pytest rewrote it, and the Python file and line as the stack trace.
 */
@Timeout(120)
class PythonFailureReportingTest {
    private static final String SOURCE = """
        import pytest


        def check_total(values):
            assert sum(values) == 4


        def test_plain_assert():
            values = [1, 2, 3]
            assert sum(values) + 1 == len(values) * 2


        def test_assert_with_message():
            status = 500
            assert status == 200, "server said no"


        def test_nested_call():
            values = [1, 2]
            check_total(values)


        def test_key_error():
            {}["missing"]
        """;

    private static final String FIXTURE_SOURCE = """
        import pytest


        class Unprintable(Exception):
            def __str__(self):
                raise RuntimeError("no text")


        @pytest.fixture
        def broken():
            raise Unprintable()


        @pytest.fixture
        def first_cleanup():
            yield
            raise ValueError("first cleanup failed")


        @pytest.fixture
        def second_cleanup():
            yield
            raise KeyError("second cleanup failed")


        def test_unprintable_fixture_error(broken):
            pass


        def test_after_the_broken_fixture():
            assert True


        def test_two_finalizers_fail(first_cleanup, second_cleanup):
            pass


        @pytest.fixture
        def failing_cleanup():
            yield
            pytest.fail("cleanup gave up")


        def test_fail_and_raise_finalizers(first_cleanup, failing_cleanup):
            pass


        def test_group_with_a_constructed_member():
            try:
                raise ValueError("raised first")
            except ValueError as raised:
                caught = raised
            raise ExceptionGroup("several", [caught, KeyError("constructed")])


        def test_nested_group_that_was_never_raised():
            try:
                raise ValueError("deep failure")
            except ValueError as raised:
                caught = raised
            raise ExceptionGroup("outer", [ExceptionGroup("inner", [caught, KeyError("constructed")])])


        @pytest.fixture
        def group_cleanup():
            yield
            raise ExceptionGroup("cleanup group", [KeyError("a"), KeyError("b")])


        def test_group_raising_finalizer(first_cleanup, group_cleanup):
            pass


        def test_raised_group_is_the_only_located_member():
            try:
                raise ExceptionGroup("inner", [KeyError("a")])
            except ExceptionGroup as raised:
                caught = raised
            raise ExceptionGroup("outer", [KeyError("b"), caught])
        """;

    @TempDir
    Path tempDir;

    @AfterEach
    @BeforeEach
    void resetRuntime() {
        PythonContextRuntime.setReuseContext(false);
        PythonContextRuntime.resetContext();
    }

    @Test
    void failingAssertionNamesTheStatementAndItsLocation() throws Exception {
        PythonAssertionError failure = failure(run(false), "test_plain_assert");

        assertEquals("assert sum(values) + 1 == len(values) * 2", failure.getMessage());
        assertEquals("assert sum(values) + 1 == len(values) * 2", failure.toString());
        StackTraceElement top = failure.getStackTrace()[0];
        assertEquals("test_failures", top.getClassName());
        assertEquals("test_plain_assert", top.getMethodName());
        assertEquals("test_failures.py", top.getFileName());
        assertEquals(10, top.getLineNumber());
        PythonAssertionError.PythonFrame frame = failure.pythonFrames().getLast();
        assertTrue(frame.path().endsWith("test_failures.py"), frame.path());
        assertTrue(frame.location().endsWith("test_failures.py:10 in test_plain_assert"), frame.location());
        // The frames of the plugin calling the test across the Java boundary are not the test's
        assertEquals(1, failure.getStackTrace().length, List.of(failure.getStackTrace()).toString());
    }

    @Test
    void assertionMessageFollowsTheStatement() throws Exception {
        PythonAssertionError failure = failure(run(false), "test_assert_with_message");

        assertEquals("assert status == 200, \"server said no\"\nAssertionError: server said no", failure.getMessage());
        assertEquals(15, failure.getStackTrace()[0].getLineNumber());
    }

    @Test
    void framesListTheInnermostCallFirst() throws Exception {
        PythonAssertionError failure = failure(run(false), "test_nested_call");

        assertEquals("assert sum(values) == 4", failure.getMessage());
        StackTraceElement[] stack = failure.getStackTrace();
        assertEquals("check_total", stack[0].getMethodName());
        assertEquals(5, stack[0].getLineNumber());
        assertEquals("test_nested_call", stack[1].getMethodName());
        assertEquals(20, stack[1].getLineNumber());
    }

    @Test
    void otherExceptionsKeepTheirPythonType() throws Exception {
        PythonAssertionError failure = failure(run(false), "test_key_error");

        assertEquals("KeyError: 'missing'", failure.getMessage());
        assertEquals("test_key_error", failure.getStackTrace()[0].getMethodName());
        assertEquals(24, failure.getStackTrace()[0].getLineNumber());
    }

    @Test
    void rewrittenAssertionCarriesPytestsExplanation() throws Exception {
        List<Finished> results = run(true);

        PythonAssertionError plain = failure(results, "test_plain_assert");
        assertEquals("""
            assert (6 + 1) == (3 * 2)
             +  where 6 = sum([1, 2, 3])
             +  and   3 = len([1, 2, 3])""", plain.getMessage());
        assertEquals(10, plain.getStackTrace()[0].getLineNumber());

        PythonAssertionError nested = failure(results, "test_nested_call");
        assertTrue(nested.getMessage().startsWith("assert 3 == 4"), nested.getMessage());

        PythonAssertionError withMessage = failure(results, "test_assert_with_message");
        assertTrue(withMessage.getMessage().contains("server said no"), withMessage.getMessage());
        assertTrue(withMessage.getMessage().contains("assert 500 == 200"), withMessage.getMessage());
    }

    @Test
    void reportsShowTheMessageAndThePythonFrames() throws Exception {
        PythonAssertionError failure = failure(run(false), "test_plain_assert");

        String details = JUnitReportWriter.details(failure);
        assertTrue(details.startsWith("assert sum(values) + 1 == len(values) * 2"), details);
        assertTrue(details.contains("\tat test_failures.test_plain_assert(test_failures.py:10)"), details);
        assertEquals("assert sum(values) + 1 == len(values) * 2", JUnitReportWriter.failureMessage(details));
        assertFalse(details.contains("PythonAssertionError"), details);
    }

    @Test
    void unprintableFixtureErrorFailsOnlyItsTest() throws Exception {
        List<Finished> results = run(FIXTURE_SOURCE, false, 8);

        PythonAssertionError failure = failure(results, "test_unprintable_fixture_error");
        assertTrue(failure.getMessage().contains("Unprintable"), failure.getMessage());
        assertEquals("broken", failure.getStackTrace()[0].getMethodName());
        Finished after = results.stream()
            .filter(result -> result.testId().endsWith("::test_after_the_broken_fixture"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("The session stopped after the broken fixture: " + results));
        assertEquals(TestExecutionResult.Status.SUCCESSFUL, after.result().getStatus(), after.toString());
    }

    @Test
    void everyFailingFinalizerIsReported() throws Exception {
        PythonAssertionError failure = failure(run(FIXTURE_SOURCE, false, 8), "test_two_finalizers_fail");

        String message = failure.getMessage();
        assertTrue(message.contains("ValueError: first cleanup failed"), message);
        assertTrue(message.contains("KeyError: 'second cleanup failed'"), message);
        assertTrue(message.contains("test_failures.py:17 in first_cleanup"), message);
        assertTrue(message.contains("test_failures.py:23 in second_cleanup"), message);
        assertTrue(failure.getStackTrace().length > 0, message);
    }

    @Test
    void aFinalizerCallingPytestFailKeepsItsLocation() throws Exception {
        PythonAssertionError failure = failure(run(FIXTURE_SOURCE, false, 8), "test_fail_and_raise_finalizers");

        String message = failure.getMessage();
        assertTrue(message.contains("ValueError: first cleanup failed"), message);
        assertTrue(message.contains("test_failures.py:17 in first_cleanup"), message);
        assertTrue(message.contains("cleanup gave up"), message);
        assertTrue(message.contains("test_failures.py:41 in failing_cleanup"), message);
    }

    @Test
    void aGroupMemberThatWasNeverRaisedIsReportedWithItsSiblings() throws Exception {
        PythonAssertionError failure = failure(run(FIXTURE_SOURCE, false, 8), "test_group_with_a_constructed_member");

        String message = failure.getMessage();
        assertTrue(message.contains("[1] ValueError: raised first\n  at "), message);
        assertTrue(message.contains("test_failures.py:50 in test_group_with_a_constructed_member"), message);
        assertTrue(message.endsWith("[2] KeyError: 'constructed'"), message);
        assertEquals("test_group_with_a_constructed_member", failure.getStackTrace()[0].getMethodName());
        assertEquals(50, failure.getStackTrace()[0].getLineNumber());
    }

    @Test
    void aNestedGroupThatWasNeverRaisedListsItsMembers() throws Exception {
        PythonAssertionError failure = failure(run(FIXTURE_SOURCE, false, 8), "test_nested_group_that_was_never_raised");

        String message = failure.getMessage();
        assertTrue(message.contains("[1] ExceptionGroup: inner"), message);
        assertTrue(message.contains("[1] ValueError: deep failure"), message);
        assertTrue(message.contains("test_failures.py:58 in test_nested_group_that_was_never_raised"), message);
        assertTrue(message.contains("[2] KeyError: 'constructed'"), message);
        assertEquals("test_nested_group_that_was_never_raised", failure.getStackTrace()[0].getMethodName());
        assertEquals(58, failure.getStackTrace()[0].getLineNumber());
    }

    @Test
    void aGroupRaisedByAFinalizerKeepsWhereItWasRaised() throws Exception {
        PythonAssertionError failure = failure(run(FIXTURE_SOURCE, false, 8), "test_group_raising_finalizer");

        String message = failure.getMessage();
        assertTrue(message.contains("ExceptionGroup: cleanup group"), message);
        assertTrue(message.contains("test_failures.py:67 in group_cleanup"), message);
        assertTrue(message.contains("KeyError: 'a'"), message);
        assertTrue(message.contains("KeyError: 'b'"), message);
        assertTrue(message.contains("test_failures.py:17 in first_cleanup"), message);
    }

    @Test
    void aRaisedNestedGroupLocatesTheFailureWhenNoOtherMemberCan() throws Exception {
        PythonAssertionError failure = failure(run(FIXTURE_SOURCE, false, 8), "test_raised_group_is_the_only_located_member");

        String message = failure.getMessage();
        assertTrue(message.contains("test_failures.py:76 in test_raised_group_is_the_only_located_member"), message);
        StackTraceElement top = failure.getStackTrace()[0];
        assertEquals("test_raised_group_is_the_only_located_member", top.getMethodName());
        assertEquals(76, top.getLineNumber());
    }

    @Test
    void aTestModuleRunsTheCodeTheCompilerProducedForItsIdenticalCopy() throws Exception {
        // An identical compiled copy whose code differs from its source, as code with rewritten asserts does
        Path compiled = Files.createDirectories(tempDir.resolve("vfs-src"));
        Files.writeString(compiled.resolve("test_failures.py"), SOURCE, StandardCharsets.UTF_8);
        String setup = compiledCopySetup(compiled.resolve("test_failures.py"));

        List<Finished> results = run(SOURCE, false, 1, setup);

        PythonAssertionError failure = failure(results, "test_plain_assert");
        assertEquals("ValueError: compiled code", failure.getMessage());
        // The module is the collected file's, as the frames show
        assertEquals("test_failures.py", failure.getStackTrace()[0].getFileName());
        assertEquals(2, failure.getStackTrace()[0].getLineNumber());
    }

    @Test
    void aTestModuleWhoseCompiledCopyDiffersIsImportedFromItsSource() throws Exception {
        Path compiled = Files.createDirectories(tempDir.resolve("vfs-src"));
        Files.writeString(compiled.resolve("test_failures.py"), SOURCE + "\n# edited since\n", StandardCharsets.UTF_8);
        String setup = compiledCopySetup(compiled.resolve("test_failures.py"));

        PythonAssertionError failure = failure(run(SOURCE, false, 4, setup), "test_plain_assert");

        assertEquals("assert sum(values) + 1 == len(values) * 2", failure.getMessage());
    }

    /**
     * Makes the file the application VFS copy of the test module, with a bytecode cache that holds other code
     * than its source.
     */
    private static String compiledCopySetup(Path copy) {
        return """
            import importlib.util, marshal, pathlib
            from pyronaut.test import pytest_listener
            source = pathlib.Path(%s)
            code = compile('def test_plain_assert():\\n    raise ValueError("compiled code")\\n', str(source), 'exec')
            cache = pathlib.Path(importlib.util.cache_from_source(str(source)))
            cache.parent.mkdir(exist_ok=True)
            cache.write_bytes(importlib.util.MAGIC_NUMBER + bytes(12) + marshal.dumps(code))
            pytest_listener._VFS_SOURCE_ROOT = str(source.parent)
            """.formatted("'" + copy.toString().replace("\\", "\\\\") + "'");
    }

    private static PythonAssertionError failure(List<Finished> results, String testName) {
        Finished finished = results.stream()
            .filter(result -> result.testId().endsWith("::" + testName))
            .findFirst()
            .orElseThrow(() -> new AssertionError("No result for " + testName + " in " + results));
        assertEquals(TestExecutionResult.Status.FAILED, finished.result().getStatus(), finished.toString());
        return assertInstanceOf(PythonAssertionError.class, finished.result().getThrowable().orElseThrow());
    }

    private List<Finished> run(boolean rewriteAssertions) throws Exception {
        return run(SOURCE, rewriteAssertions, 4);
    }

    private List<Finished> run(String source, boolean rewriteAssertions, int expectedResults) throws Exception {
        return run(source, rewriteAssertions, expectedResults, null);
    }

    private List<Finished> run(String source, boolean rewriteAssertions, int expectedResults, String setup) throws Exception {
        Path testFile = tempDir.resolve("test_failures.py");
        Files.writeString(testFile, source, StandardCharsets.UTF_8);
        List<Finished> results = new ArrayList<>();
        try (Context context = GraalPyContextFactory.bootstrapReusableContext(getClass().getClassLoader())) {
            JUnitPytestTestListener listener = new JUnitPytestTestListener(
                EngineExecutionListener.NOOP,
                Set.of(),
                tempDir.resolve("index.html").toString(),
                tempDir.resolve("last-nodeid.txt").toString(),
                tempDir.resolve("events.ndjson").toString()
            ) {
                @Override
                public void afterTest(String testId, Value item, TestExecutionResult result) {
                    results.add(new Finished(testId, result));
                    super.afterTest(testId, item, result);
                }
            };
            if (rewriteAssertions) {
                // Assertion rewriting is off in Pyronaut runs (Micronaut's mapped bytecode must be used); with it on,
                // the explanation pytest gives is what the failure carries.
                context.eval("python", """
                    import pyronaut.test.pytest_runner as _runner
                    import pytest as _pytest
                    _main = _pytest.main
                    def _rewriting_main(args, plugins=None):
                        return _main([arg for arg in args if arg != "--assert=plain"], plugins=plugins)
                    _pytest.main = _rewriting_main
                    """);
            }
            if (setup != null) {
                context.eval("python", setup);
            }
            Value runner = context.eval("python", "from pyronaut.test import run_pytest\nrun_pytest");
            Value exitCode = runner.execute(new String[]{testFile.toString()}, listener, tempDir.resolve("junit.xml").toString());
            assertEquals(1, exitCode.asInt(), results.toString());
        }
        assertEquals(expectedResults, results.size(), results.toString());
        return results;
    }

    private record Finished(String testId, TestExecutionResult result) {
    }
}
