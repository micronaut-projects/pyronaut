"""
Pytest plugin for Micronaut pytest-engine integration.

This plugin hooks into pytest's event system to communicate test execution
events back to Java code via the PytestTestListener interface.
"""

import pytest
from typing import Optional, Any
import os
import sys
import traceback
import java
from typing import get_origin, get_args

PytestFunctionInvoker = java.type("io.micronaut.test.pytest.execution.PytestFunctionInvoker")
ServerErrorCapture = java.type("io.micronaut.test.pytest.execution.ServerErrorCapture")

_INTERNAL_TRACE_MARKERS = (
    "com.oracle.truffle.",
    "com.oracle.svm.",
    "com.oracle.graal.python.",
    "org.graalvm.polyglot.",
    "org.graalvm.nativeimage.builder/",
    "org.graalvm.python.embedding.",
    "org.graalvm.truffle.runtime.svm/",
    "org.junit.platform.",
    "picocli.",
    "io.micronaut.pyronaut.test.PyronautTestMain",
    "io.micronaut.test.pytest.",
    "at java.base/",
)


def _foreign_exception_failure(outcome):
    excinfo = getattr(outcome, 'excinfo', None)
    if excinfo is None:
        return None

    if isinstance(excinfo, tuple):
        if len(excinfo) >= 2:
            exc = excinfo[1]
        elif len(excinfo) == 1:
            exc = excinfo[0]
        else:
            exc = None
    else:
        exc = getattr(excinfo, 'value', excinfo)

    if exc is None:
        return None

    message = _foreign_exception_message(exc)
    if message is not None:
        return message
    name = getattr(getattr(exc, '__class__', type(exc)), '__name__', '')
    text = f"{exc}"
    if name == 'TypeError' and 'ForeignException' in text:
        return f"Java exception raised during pytest execution: {text}"
    return None


def _foreign_exception_message(exc):
    if exc is None:
        return None
    name = getattr(getattr(exc, '__class__', type(exc)), '__name__', '')
    module = getattr(getattr(exc, '__class__', type(exc)), '__module__', '')
    if name == 'ForeignException' or 'Foreign' in name or module == 'polyglot':
        message = f"{exc}"
        return message if message else "Java exception raised during pytest execution"
    return None


def _force_python_failure(outcome, message: str) -> bool:
    if message is None:
        return False
    outcome.force_exception(AssertionError(message))
    return True


def _filter_internal_traceback_frames(text: str) -> str:
    if not text:
        return text

    filtered = []
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("at ") and any(marker in stripped for marker in _INTERNAL_TRACE_MARKERS):
            continue
        filtered.append(line)

    return "\n".join(filtered)


def _compact_assertion_failure(result) -> str:
    if isinstance(result, str):
        filtered_stack = _filter_internal_traceback_frames(result)
        lines = [line.rstrip() for line in filtered_stack.splitlines() if line.strip()]
        return lines[0] if lines else "Python test function failed"
    message = getattr(result, "message", None)
    stack = getattr(result, "stack", None)
    if stack:
        filtered_stack = _filter_internal_traceback_frames(stack)
        lines = [line.rstrip() for line in filtered_stack.splitlines() if line.strip()]
        if lines:
            return "\n".join(lines)
    return message or getattr(result, "exceptionClass", None) or "Python test function failed"


def _is_foreign_exception(result) -> bool:
    exception_class = getattr(result, "exceptionClass", None) or ""
    stack = getattr(result, "stack", None) or ""
    if (exception_class.startswith("java.")
            or exception_class.startswith("javax.")
            or exception_class.startswith("io.micronaut.")):
        return False
    return (
        "ForeignException" in exception_class
        or "PolyglotException" in exception_class
        or "ForeignException" in stack
        or "org.graalvm.polyglot" in stack
    )


def _format_call_failure(result) -> str:
    message = getattr(result, "message", None)
    if _is_foreign_exception(result):
        return message or "Java exception raised during pytest execution"
    exception_class = getattr(result, "exceptionClass", None) or ""
    if message and (exception_class.startswith("java.")
                    or exception_class.startswith("javax.")
                    or exception_class.startswith("io.micronaut.")):
        return f"{exception_class}: {message}"
    return _compact_assertion_failure(result)


def _rootless_module_name(path) -> Optional[str]:
    """Return the name pytest's prepend import mode gives a test module."""
    if path.suffix != ".py" or path.name == "__init__.py":
        return None
    names = [path.stem]
    directory = path.parent
    while (directory / "__init__.py").is_file() and directory.name.isidentifier():
        names.insert(0, directory.name)
        directory = directory.parent
    return ".".join(names)


def _read_bytes(path) -> Optional[bytes]:
    try:
        with open(path, "rb") as source:
            return source.read()
    except OSError:
        return None


def _is_preloaded_copy(path) -> bool:
    """
    Whether the test module at ``path`` is already imported, under the name
    pytest will give it, from an identical copy somewhere else.

    Processed test modules are served from the application VFS and mirrored to
    ``__pyronaut__/test-sources`` for collection. Starting the application
    context imports a module that declares beans from the VFS first, so pytest
    finds a top-level test module in ``sys.modules`` with a VFS ``__file__``
    and would reject the on-disk copy as an import file mismatch.
    """
    module_name = _rootless_module_name(path)
    module = sys.modules.get(module_name) if module_name else None
    module_file = getattr(module, "__file__", None)
    if not module_file:
        return False
    if module_file.endswith((".pyc", ".pyo")):
        module_file = module_file[:-1]
    try:
        if os.path.samefile(module_file, path):
            return False
    except OSError:
        pass
    disk_source = _read_bytes(path)
    return disk_source is not None and disk_source == _read_bytes(module_file)


class _ExpectedFailure:
    def __init__(self, reason: str):
        self.reason = reason or "Expected failure"


class _SkippedTest:
    def __init__(self, reason: str):
        self.reason = reason or "Skipped"


def _outcome_rank(result) -> int:
    """Rank a phase outcome: a failure (2) outranks a skip or expected failure (1), which outranks a pass (0)."""
    if result is None:
        return 0
    if isinstance(result, (_ExpectedFailure, _SkippedTest)):
        return 1
    return 2


def _skip_reason(report) -> str:
    longrepr = getattr(report, "longrepr", None)
    if isinstance(longrepr, tuple) and len(longrepr) >= 3:
        return f"{longrepr[2]}"
    if longrepr is None:
        return "Skipped"
    return f"{longrepr}"


class MicronautPytestPlugin:
    """
    Pytest plugin that communicates with Java PytestTestListener.
    """

    def __init__(self, listener: Any):
        """
        Initialize the plugin with a Java listener object.

        Args:
            listener: Java object implementing PytestTestListener interface
        """
        self.listener = listener
        self.current_file = None
        self.test_results = {}  # Store test results by test id
        self.failure_messages = {}  # Store pytest-rendered failure details by test id
        self._failure_reported = set()  # Track tests for which failure block was forwarded
        self._finishing_items = {}  # Items whose result is published once the teardown report exists
        self._deselected = False  # Whether the pytest arguments, such as -k, deselected any test

    def pytest_sessionstart(self, session):
        """Called when pytest session starts."""
        pass

    @pytest.hookimpl(hookwrapper=True, tryfirst=True)
    def pytest_fixture_setup(self, fixturedef, request):
        outcome = yield
        failure = _foreign_exception_failure(outcome)
        _force_python_failure(outcome, failure)

    def pytest_sessionfinish(self, session, exitstatus):
        """Called when pytest session finishes."""
        # Convert pytest exit status to JUnit TestExecutionResult
        if exitstatus == pytest.ExitCode.OK or (
            # the pytest arguments deselected every test: not a failed session
            exitstatus == pytest.ExitCode.NO_TESTS_COLLECTED and self._deselected
        ):
            result = self.listener.successfulResult()
        else:
            result = self.listener.failedResult(f"Pytest session failed with exit code: {exitstatus}")

        self.listener.onResult(result)

    def pytest_deselected(self, items):
        """Called for the tests the pytest arguments, such as ``-k``, deselect."""
        self._deselected = True
        deselected = getattr(self.listener, "deselected", None)
        if deselected is None:
            return
        for item in items:
            deselected(item.nodeid)

    def pytest_collectstart(self, collector):
        """Called when collection starts for a file."""
        if hasattr(collector, 'fspath') and collector.fspath:
            self.current_file = collector.fspath
            self.listener.beforeFile(f"{collector.fspath}")

    @pytest.hookimpl(hookwrapper=True, tryfirst=True)
    def pytest_make_collect_report(self, collector):
        """Collect a test module that is already imported from an identical copy."""
        path = getattr(collector, "path", None)
        if not isinstance(collector, pytest.Module) or path is None or not _is_preloaded_copy(path):
            yield
            return
        # Reuse the imported module so bean classes and tests share one module
        # object, scoping pytest's mismatch escape hatch to this module only.
        previous = os.environ.get("PY_IGNORE_IMPORTMISMATCH")
        os.environ["PY_IGNORE_IMPORTMISMATCH"] = "1"
        try:
            yield
        finally:
            if previous is None:
                os.environ.pop("PY_IGNORE_IMPORTMISMATCH", None)
            else:
                os.environ["PY_IGNORE_IMPORTMISMATCH"] = previous

    @pytest.hookimpl(tryfirst=True)
    def pytest_pyfunc_call(self, pyfuncitem):
        """Run Python test functions behind the Java foreign-exception boundary."""
        testfunction = pyfuncitem.obj
        fixtureinfo = getattr(pyfuncitem, "_fixtureinfo", None)
        if fixtureinfo is None:
            return None

        testargs = {
            arg: pyfuncitem.funcargs[arg]
            for arg in fixtureinfo.argnames
        }

        result = PytestFunctionInvoker.call(lambda: testfunction(**testargs), self._get_test_id(pyfuncitem))
        if getattr(result, "success", False):
            return True
        pytest.fail(_format_call_failure(result), pytrace=False)
        return True

    def pytest_collection_finish(self, session):
        files = vars(sys).setdefault("_pyronaut_collected_test_files", set())
        files.update(str(item.path) for item in session.items)
        # every test pytest is to run, after deselection: those it does not run, as when -x stops it, are skipped
        collected = getattr(self.listener, "collected", None)
        if collected is not None:
            for item in session.items:
                collected(self._get_test_id(item))

    @pytest.hookimpl(hookwrapper=True, tryfirst=True)
    def pytest_runtest_setup(self, item):
        """Notify Java that a test started once its setup phase completes.

        pytest never invokes ``pytest_runtest_call`` when setup skips or fails, so the
        start notification must come from the setup phase to guarantee that
        ``executionStarted`` precedes ``executionFinished``.  The notification is sent
        after fixtures ran so the Micronaut extension attached by the fixture is visible
        to the Java listener; when setup did not succeed the item is withheld so no
        Java lifecycle callbacks run for a test that will not execute.
        """
        test_id = self._get_test_id(item)
        try:
            ServerErrorCapture.begin()
        except Exception:
            pass
        outcome = yield
        setup_ok = getattr(outcome, 'excinfo', None) is None
        self.listener.beforeTest(test_id, item if setup_ok else None)

    @pytest.hookimpl(hookwrapper=True, tryfirst=True)
    def pytest_runtest_call(self, item):
        """Wrap the test call to capture stdout/stderr reliably and forward to Java.
        Avoid double emission with pytest capture by not forwarding here when pytest has already captured output.
        """
        test_id = self._get_test_id(item)
        import io, contextlib
        buf_out = io.StringIO()
        buf_err = io.StringIO()
        with contextlib.redirect_stdout(buf_out), contextlib.redirect_stderr(buf_err):
            outcome = yield
        failure = _foreign_exception_failure(outcome)
        if _force_python_failure(outcome, failure):
            self._pending_wrap = (test_id, "", "")
            return
        # Heuristic: if pytest capture is active, capstdout/capstderr will be non-empty in logreport(call),
        # so skip forwarding here to avoid duplicates. We only forward here if buffers are non-empty
        # AND we detect that pytest capture is likely disabled (-s) by checking for empty capstdout later.
        out = buf_out.getvalue()
        err = buf_err.getvalue()
        # Only forward here if capture is off (best-effort): if both out/err exist, they'll be forwarded later by logreport
        # so we do nothing here to avoid duplicates.
        # If user ran with -s (capture=no), logreport capstdout/capstderr will be empty → forward here.
        self._pending_wrap = (test_id, out, err)

    @pytest.hookimpl(hookwrapper=True, tryfirst=True)
    def pytest_runtestloop(self, session):
        """Console output produced while pytest started up is session output,
        not part of the first test's setup phase."""
        try:
            self.listener.stashSessionConsoleOutput()
        except Exception:
            pass
        yield

    @pytest.hookimpl(hookwrapper=True, tryfirst=True)
    def pytest_runtest_makereport(self, item, call):
        """Called when test report is created.

        Console output written through the Java standard streams (application
        logging, framework diagnostics) during this phase is attached as a
        report section first, so the default report picks it up exactly like
        pytest's own captured output: it lands in the JUnit XML system-out and
        system-err elements, the HTML report and the event log.
        """
        test_id = self._get_test_id(item)
        self._attach_console_output(item, call.when, test_id)
        outcome = yield
        report = outcome.get_result()
        self._attach_server_errors(report)
        if call.when == "teardown":
            # Capture stays active until the teardown report is built so a
            # fixture finalizer's server exception reaches its failure report.
            try:
                ServerErrorCapture.end()
            except Exception:
                pass
        self._record_call_result(test_id, call, report)

    def _attach_console_output(self, item, when, test_id):
        for stream, key in (("stdout", "stdout"), ("stderr", "stderr")):
            try:
                text = self.listener.drainConsoleOutput(test_id, stream)
            except Exception:
                text = None
            if text:
                item.add_report_section(when, key, str(text))

    def _attach_server_errors(self, report):
        """Show the exceptions the application logged during a failing test
        with its failure: an HTTP 500 is rarely enough to tell what went wrong
        on the server."""
        if not getattr(report, "failed", False):
            return
        try:
            text = ServerErrorCapture.drain()
        except Exception:
            return
        if not text:
            return
        title = "Server-side exceptions logged during the test"
        text = str(text)
        longrepr = getattr(report, "longrepr", None)
        if hasattr(longrepr, "addsection"):
            longrepr.addsection(title, text)
            return
        failure = report.longreprtext if longrepr is not None else ""
        report.longrepr = f"{failure}\n{title}:\n{text}".lstrip("\n")

    def _record_call_result(self, test_id, call, report):
        """Store the outcome of a test phase for the result published after teardown.

        The outcome is read from the phase report, so it is the one pytest reports: a
        skip keeps pytest's reason, and an exception pytest's xfail handling turns into
        an expected failure (in any phase) is not counted as a failure.
        """
        was_xfail = getattr(report, "wasxfail", None)
        if getattr(report, "failed", False):
            if was_xfail:
                # Strict XPASS is a real failure: preserve it so PendingFeature-style tests fail when fixed.
                result = f"XPASS(strict): {was_xfail}"
            elif call.excinfo is not None:
                result = call.excinfo.value
            else:
                result = getattr(report, "longreprtext", None) or "Test failed"
        elif getattr(report, "skipped", False):
            # Skipped (pytest.skip(), @pytest.mark.skip, skipif) is not a failure
            result = _ExpectedFailure(str(was_xfail)) if was_xfail else _SkippedTest(_skip_reason(report))
        else:
            result = None
        self._merge_result(test_id, result)

    def _merge_result(self, test_id, result):
        """Combine a phase outcome with those of the earlier setup, call and teardown phases.

        A failure outranks a skip, which outranks a pass, and the first outcome of a rank
        is kept: a teardown error turns a passing or skipped test into a failure, while a
        finalizer that skips never hides an earlier setup or call failure.
        """
        if test_id not in self.test_results or _outcome_rank(result) > _outcome_rank(self.test_results[test_id]):
            self.test_results[test_id] = result

    def pytest_runtest_logreport(self, report):
        """Forward captured stdout/stderr and framework-formatted failure details per test phase.
        Also handle -s (capture=no) by emitting wrap-captured buffers if pytest didn't capture.

        The test result is published from the teardown report, so a failing fixture
        finalizer fails the test exactly as it does in pytest's own reports.
        """
        test_id = getattr(report, "nodeid", None)
        if not test_id:
            return
        try:
            self._log_phase_report(test_id, report)
        finally:
            if getattr(report, "when", None) == "teardown":
                self._finish_test(test_id)

    def _log_phase_report(self, test_id, report):
        phase = getattr(report, "when", None)
        # Forward captured streams only for the call phase to avoid duplicates
        if phase == "call":
            out = getattr(report, "capstdout", "") or ""
            err = getattr(report, "capstderr", "") or ""
            if out:
                try:
                    self.listener.onOutput(test_id, "stdout", out)
                except Exception:
                    import traceback; traceback.print_exc()
            if err:
                try:
                    self.listener.onOutput(test_id, "stderr", err)
                except Exception:
                    import traceback; traceback.print_exc()

            # If capture is disabled (-s) capstdout/err are empty; emit from wrap buffers once at 'call'
            if not out and not err:
                pend = getattr(self, "_pending_wrap", None)
                if pend and pend[0] == test_id:
                    _, wout, werr = pend
                    if wout:
                        try:
                            self.listener.onOutput(test_id, "stdout", wout)
                        except Exception:
                            import traceback; traceback.print_exc()
                    if werr:
                        try:
                            self.listener.onOutput(test_id, "stderr", werr)
                        except Exception:
                            import traceback; traceback.print_exc()
                    self._pending_wrap = None

        # On failure, forward framework-formatted details similar to terminal output (once per test)
        if getattr(report, "failed", False) and test_id not in self._failure_reported:
            self._failure_reported.add(test_id)
            failure_text = getattr(report, "longreprtext", None)
            if not failure_text and getattr(report, "longrepr", None) is not None:
                try:
                    failure_text = str(report.longrepr)
                except Exception:
                    failure_text = None
            if not failure_text:
                failure_text = ""
            else:
                failure_text = _filter_internal_traceback_frames(failure_text)
            if failure_text:
                self.failure_messages[test_id] = failure_text
            sections = getattr(report, "sections", []) or []
            parts = []
            sep = "_" * 53
            parts.append(f"{sep} {test_id} {sep}")
            if failure_text:
                parts.append(failure_text)
            for (name, content) in sections:
                # sections content often already includes trailing newlines; keep as-is
                if content is not None:
                    parts.append(f"{name}\n{content}")
            text = "\n".join(parts)
            try:
                self.listener.onOutput(test_id, "log", text)
            except Exception:
                import traceback; traceback.print_exc()

    @pytest.hookimpl(tryfirst=True)
    def pytest_runtest_teardown(self, item):
        """Run the Micronaut afterEach callbacks before fixture finalizers stop the context.

        The test result itself is published once the teardown report exists.
        """
        test_id = self._get_test_id(item)
        self._finishing_items[test_id] = item
        self.listener.beforeTeardown(test_id, item)

    def _finish_test(self, test_id):
        """Publish the test result combining the setup, call and teardown outcomes."""
        if test_id not in self._finishing_items:
            return
        item = self._finishing_items.pop(test_id)
        exception = self.test_results.get(test_id)

        if isinstance(exception, (_ExpectedFailure, _SkippedTest)):
            result = self.listener.abortedResult(exception.reason)
        elif exception is not None:
            result = self.listener.failedAssertionResult(
                self.failure_messages.get(test_id) or f"{exception}"
            )
        else:
            result = self.listener.successfulResult()

        self.listener.afterTest(test_id, item, result)

        # Clean up stored result
        self.test_results.pop(test_id, None)
        self.failure_messages.pop(test_id, None)

    def pytest_collectreport(self, report):
        """Called when collection report is generated."""
        if report.failed:
            file_id = f"{self.current_file or getattr(report, 'fspath', None) or getattr(report, 'nodeid', 'collection')}"
            failure_text = _filter_internal_traceback_frames(f"{report.longrepr}")
            message = f"Collection failed: {failure_text}"
            result = self.listener.failedAssertionResult(message)
            self.listener.onOutput(file_id, "log", message)
            self.listener.afterFile(file_id, result)
        else:
            if self.current_file:
                self.listener.afterFile(f"{self.current_file}", self.listener.successfulResult())

    def _resolve_bean_for_type(self, context, python_type):
        """Resolve a bean based on Python type hint."""
        if self._is_list_type(python_type):
            # Handle List[SomeType]
            element_type = get_args(python_type)[0]
            java_class_name = self._python_type_to_java_class(element_type)
            if java_class_name:
                try:
                    java_class = java.type(java_class_name)
                    collection = context.getBeansOfType(java_class)
                    return list(collection)  # Convert to Python list
                except:
                    pass
        elif self._is_dict_type(python_type):
            # Handle Dict[str, SomeType]
            key_type, value_type = get_args(python_type)
            if key_type == str:
                java_class_name = self._python_type_to_java_class(value_type)
                if java_class_name:
                    try:
                        java_class = java.type(java_class_name)
                        java_map = context.mapOfType(java_class)
                        return dict(java_map)  # Convert to Python dict
                    except:
                        pass
        else:
            # Handle single bean
            java_class_name = self._python_type_to_java_class(python_type)
            if java_class_name:
                try:
                    return context.getBean(java.type(java_class_name))
                except:
                    pass

        return None

    def _is_list_type(self, python_type):
        """Check if type is List[T]."""
        return get_origin(python_type) is list

    def _is_dict_type(self, python_type):
        """Check if type is Dict[K, V]."""
        return get_origin(python_type) is dict

    def _python_type_to_java_class(self, python_type):
        """Convert Python type to fully qualified Java class name."""
        if hasattr(python_type, '__module__') and hasattr(python_type, '__qualname__'):
            module = python_type.__module__
            qualname = python_type.__qualname__
            return f"{module}.{qualname}"
        return None

    def _get_test_id(self, item) -> str:
        """
        Generate a unique test ID from pytest item.

        Args:
            item: pytest test item

        Returns:
            Unique test identifier string
        """
        if hasattr(item, 'nodeid'):
            return item.nodeid
        else:
            # Fallback for older pytest versions
            return f"{item.parent.name}::{item.name}"


def create_plugin(listener: Any) -> MicronautPytestPlugin:
    """
    Factory function to create the pytest plugin.

    Args:
        listener: Java object implementing PytestTestListener interface

    Returns:
        Configured MicronautPytestPlugin instance
    """
    return MicronautPytestPlugin(listener)
