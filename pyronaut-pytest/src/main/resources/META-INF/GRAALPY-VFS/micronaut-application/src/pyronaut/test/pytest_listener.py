"""
Pytest plugin for Micronaut pytest-engine integration.

This plugin hooks into pytest's event system to communicate test execution
events back to Java code via the PytestTestListener interface.
"""

import pytest
from typing import Optional, Any
import _imp
import importlib.machinery
import importlib.util
import marshal
import os
import sys
import traceback
import java
from typing import get_origin, get_args

try:
    from _pytest.outcomes import OutcomeException as _OutcomeException
except ImportError:  # pragma: no cover - every supported pytest has it
    _OutcomeException = ()

PytestFunctionInvoker = java.type("io.micronaut.test.pytest.execution.PytestFunctionInvoker")
ServerErrorCapture = java.type("io.micronaut.test.pytest.execution.ServerErrorCapture")

_SERVER_ERRORS_TITLE = "Server-side exceptions logged during the test"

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
    text = _safe_str(exc)
    if name == 'TypeError' and 'ForeignException' in text:
        return f"Java exception raised during pytest execution: {text}"
    return None


def _foreign_exception_message(exc):
    if exc is None:
        return None
    name = getattr(getattr(exc, '__class__', type(exc)), '__name__', '')
    module = getattr(getattr(exc, '__class__', type(exc)), '__module__', '')
    if name == 'ForeignException' or 'Foreign' in name or module == 'polyglot':
        message = _safe_str(exc)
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


def _python_error(result):
    """The exception Python code raised in a test body called through the Java boundary, or None
    when the failure is a Java one, which keeps its Java rendering."""
    error = getattr(result, "pythonError", None)
    if not isinstance(error, BaseException):
        return None
    if type(error).__name__ == "ForeignException":
        return None
    return error


def _is_pytest_outcome(exc) -> bool:
    """Whether ``exc`` is one of pytest's outcomes (``pytest.fail``, ``pytest.skip``, ``pytest.exit``),
    whose message is the whole report."""
    return isinstance(exc, _OutcomeException)


def _crash_statement(entry) -> Optional[str]:
    """The source of the statement that raised, when it is an ``assert``."""
    try:
        statement = str(entry.statement).strip()
    except Exception:
        return None
    return statement if statement.startswith("assert") else None


def _safe_str(exc) -> str:
    """``str(exc)``, or pytest's placeholder when the exception's ``__str__`` raises."""
    try:
        return f"{exc}"
    except Exception as error:
        try:
            reason = f"{type(error).__name__}"
        except Exception:
            reason = "exception"
        return f"<unprintable {type(exc).__name__} object ({reason} raised in __str__)>"


def _python_frames(item, excinfo):
    """The frames of the traceback of ``excinfo``, outermost first, as (module, function, path, line)."""
    try:
        traceback = item._traceback_filter(excinfo)
    except Exception:
        traceback = excinfo.traceback
    # A test module that declares beans is imported from the application VFS before pytest
    # collects its on-disk copy, so its frames name the VFS file: report the collected file.
    test_module = getattr(getattr(item, "module", None), "__name__", None)
    test_path = getattr(item, "path", None)
    frames = []
    for entry in traceback:
        try:
            frame_globals = entry.frame.f_globals
            module = frame_globals.get("__name__") if hasattr(frame_globals, "get") else None
            path = test_path if test_path is not None and module is not None and module == test_module else entry.path
            frames.append((module, entry.name, _display_path(path), entry.lineno + 1))
        except Exception:
            continue
    return traceback, frames


def _exception_message(excinfo, traceback) -> str:
    """The failure as pytest's short summary gives it, with the failing ``assert`` when it says nothing."""
    exc = excinfo.value
    detail = _safe_str(exc)
    try:
        message = excinfo.exconly(tryshort=True)
    except Exception:
        message = f"{type(exc).__name__}: {detail}" if detail else type(exc).__name__
    if isinstance(exc, AssertionError) and len(traceback) > 0:
        crash = traceback[-1]
        if _is_rewritten(crash):
            if detail.startswith("assert "):
                # The explanation pytest's assertion rewriting gives, with its diff
                message = detail
        else:
            # Without rewriting the exception says nothing: name the assertion that failed, then its message
            statement = _crash_statement(crash)
            if statement:
                message = f"{statement}\n{type(exc).__name__}: {detail}" if detail else statement
    return message


def _group_members(exc):
    """The exceptions an exception group holds, such as the errors of several failing fixture finalizers."""
    members = getattr(exc, "exceptions", None)
    if not isinstance(exc, BaseException) or not isinstance(members, (tuple, list)):
        return None
    if not all(isinstance(member, BaseException) for member in members):
        return None
    return list(members)


def _group_failure(item, exc, members):
    """The summary of an exception group, then each member's message and location.

    Returns the message and the frames of the first member that has any, or None.
    """
    summary = _safe_str(exc)
    sections = [f"{type(exc).__name__}: {summary}" if summary else type(exc).__name__]
    first_frames = None
    for index, member in enumerate(members, start=1):
        member_message, member_frames, nested = _group_member_failure(item, member)
        location = ""
        if member_frames and not nested:
            location = f"\n  at {member_frames[-1][2]}:{member_frames[-1][3]} in {member_frames[-1][1]}"
        sections.append(f"[{index}] {member_message}{location}")
        if first_frames is None and member_frames:
            first_frames = member_frames
    return "\n\n".join(sections), first_frames


def _raised_frames(item, exc):
    """The frames of the traceback of an exception that was raised, or [] for one that never was."""
    if getattr(exc, "__traceback__", None) is None:
        return []
    try:
        return _python_frames(item, pytest.ExceptionInfo.from_exception(exc))[1]
    except Exception:
        return []


def _group_member_failure(item, member):
    """The message and frames of one member of an exception group, and whether it is a group itself.

    A nested group lists its own members, indented, whether or not it was raised. A member
    constructed inside the group was never raised, so it has no traceback: it is reported with its
    type and message alone. A pytest outcome, such as ``pytest.fail()`` in a finalizer, keeps its
    own message and location.
    """
    nested_members = _group_members(member)
    if nested_members:
        message, frames = _group_failure(item, member, nested_members)
        lines = message.split("\n")
        # A group that was raised, such as by a fixture finalizer, names where it was raised
        own_frames = _raised_frames(item, member)
        if own_frames:
            lines.insert(1, f"at {own_frames[-1][2]}:{own_frames[-1][3]} in {own_frames[-1][1]}")
        indented = "\n".join(f"    {line}" if line else line for line in lines)
        return indented.lstrip(), frames or own_frames, True
    plain = f"{type(member).__name__}: {_safe_str(member)}" if _safe_str(member) else type(member).__name__
    if getattr(member, "__traceback__", None) is None:
        return plain, [], False
    try:
        member_info = pytest.ExceptionInfo.from_exception(member)
    except Exception:
        return plain, [], False
    if _is_pytest_outcome(member):
        _, frames = _python_frames(item, member_info)
        try:
            message = member_info.exconly(tryshort=True)
        except Exception:
            message = plain
        return message, frames, False
    failure = _python_failure(item, member_info)
    return (*failure, False) if failure is not None else (plain, [], False)


def _python_failure(item, excinfo):
    """The message and the traceback frames of an exception Python code raised during a test phase.

    The message is the one pytest shows in its short summary: a rewritten assertion's explanation
    and diff. Without assertion rewriting a bare ``AssertionError`` says nothing, so the failing
    ``assert`` statement stands in for it. An exception group, such as the errors of several
    failing fixture finalizers, lists each member's message and location, and its frames are those
    of the first member. Returns None for pytest's own outcomes.
    """
    exc = getattr(excinfo, "value", None)
    if exc is None or _is_pytest_outcome(exc):
        return None
    members = _group_members(exc)
    if members:
        message, first_frames = _group_failure(item, exc, members)
        if first_frames is None:
            _, first_frames = _python_frames(item, excinfo)
        return _filter_internal_traceback_frames(message), first_frames
    traceback, frames = _python_frames(item, excinfo)
    message = _exception_message(excinfo, traceback)
    # A message that quotes a Java exception keeps only its frames outside the runtime
    return _filter_internal_traceback_frames(message), frames


def _is_rewritten(entry) -> bool:
    """Whether pytest rewrote the assertions of the module the traceback entry runs in."""
    try:
        return "@pytest_ar" in entry.frame.f_globals
    except Exception:
        return False


def _display_path(path) -> str:
    text = f"{path}"
    try:
        relative = os.path.relpath(text)
    except ValueError:
        return text
    return text if relative.startswith("..") else relative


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


# The application VFS's Python source root, by default the one this module is served from (src/pyronaut/test/)
_VFS_SOURCE_ROOT: Optional[str] = None


def _vfs_source_root() -> Optional[str]:
    if _VFS_SOURCE_ROOT is not None:
        return _VFS_SOURCE_ROOT
    module_file = globals().get("__file__")
    return os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(module_file)))) if module_file else None


class _CompiledTestModuleLoader(importlib.machinery.SourceFileLoader):
    """Loads a test module from its file with the code the Micronaut compiler produced for it."""

    def __init__(self, fullname, path, code):
        super().__init__(fullname, path)
        self._code = code

    def get_code(self, fullname):
        try:
            _imp._fix_co_filename(self._code, self.path)
        except Exception:
            pass
        return self._code


def _compiled_code(source_path):
    """The code in the bytecode cache of a source file, or None."""
    try:
        with open(importlib.util.cache_from_source(source_path), "rb") as cached:
            data = cached.read()
        if data[:4] != importlib.util.MAGIC_NUMBER:
            return None
        return marshal.loads(memoryview(data)[16:])
    except Exception:
        return None


class _CompiledTestModuleFinder:
    """
    Finds a test module, while pytest collects it, in its file with the code
    the Micronaut compiler produced for it.

    pytest's own import then runs the module, once, and handles what it raises
    as it handles any test module: a skip skips the module and any other error
    is the module's collection error.
    """

    def __init__(self, module_name, path, code):
        self._module_name = module_name
        self._path = path
        self._code = code

    def find_spec(self, fullname, path=None, target=None):
        if fullname != self._module_name:
            return None
        loader = _CompiledTestModuleLoader(fullname, self._path, self._code)
        return importlib.util.spec_from_file_location(fullname, self._path, loader=loader)


def _compiled_test_module_finder(path) -> Optional[_CompiledTestModuleFinder]:
    """
    A finder for the test module at ``path`` that gives pytest's import the
    code the Micronaut compiler produced for its copy in the application VFS,
    when the copy is identical, or None.

    pytest imports a test file from its source, so under ``--assert=plain`` it
    would compile its plain asserts. The compiled code also carries pytest's
    assertion rewriting when the compiler applied it, so a failing ``assert``
    explains its operands. ``pyronaut test`` collects copies that come with
    that code; continuous testing collects the test roots themselves. Only a
    top-level test module is found this way; any other is imported by pytest.
    """
    module_name = _rootless_module_name(path)
    source_root = _vfs_source_root()
    if not module_name or "." in module_name or module_name in sys.modules or source_root is None:
        return None
    compiled_source = os.path.join(source_root, module_name + ".py")
    try:
        if os.path.samefile(compiled_source, path):
            return None
    except OSError:
        pass
    disk_source = _read_bytes(path)
    if disk_source is None or disk_source != _read_bytes(compiled_source):
        return None
    code = _compiled_code(compiled_source)
    if code is None:
        return None
    return _CompiledTestModuleFinder(module_name, str(path), code)


class _ExpectedFailure:
    def __init__(self, reason: str):
        self.reason = reason or "Expected failure"


class _PythonFailure:
    """An exception Python code raised in a test phase, as pytest reports it."""

    def __init__(self, message: str, frames):
        self.message = message
        self.frames = frames

    def __str__(self):
        return self.message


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


def _report_skipped_in_junit_xml(items, reason):
    """Adds tests that never ran to pytest's JUnit XML report as skipped, for the given reason.

    pytest leaves the tests the pytest arguments deselect, and those an early stop such as ``-x`` never reaches, out
    of the report it writes for ``--junitxml``, while the console and the HTML report count them as skipped. Each one
    is given to the report as a test skipped in its setup, as pytest reports a ``pytest.skip`` there, and its entry is
    then closed, as a teardown report would.
    """
    if not items:
        return
    try:
        from _pytest.junitxml import xml_key
        from _pytest.reports import TestReport
    except ImportError:
        return
    xml = items[0].config.stash.get(xml_key, None)
    if xml is None:
        return
    for item in items:
        path, lineno, _ = item.location
        report = TestReport(
            nodeid=item.nodeid, location=item.location, keywords={}, outcome="skipped",
            longrepr=(str(path), (lineno or 0) + 1, reason), when="setup"
        )
        xml.pytest_runtest_logreport(report)
        xml.finalize(report)


# the reasons the Java listener gives the tests the pytest arguments leave unrun
_DESELECTED_REASON = "deselected by the pytest arguments"
_NOT_RUN_REASON = "not run by pytest with the given arguments"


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
        self._reported_tests = set()  # The tests pytest reported a phase of

    def pytest_sessionstart(self, session):
        """Called when pytest session starts."""
        pass

    @pytest.hookimpl(hookwrapper=True, tryfirst=True)
    def pytest_fixture_setup(self, fixturedef, request):
        outcome = yield
        failure = _foreign_exception_failure(outcome)
        _force_python_failure(outcome, failure)

    @pytest.hookimpl(tryfirst=True)
    def pytest_sessionfinish(self, session, exitstatus):
        """Called when pytest session finishes, before pytest's JUnit XML report is written."""
        # Convert pytest exit status to JUnit TestExecutionResult
        if exitstatus == pytest.ExitCode.OK or (
            # the pytest arguments deselected every test: not a failed session
            exitstatus == pytest.ExitCode.NO_TESTS_COLLECTED and self._deselected
        ):
            result = self.listener.successfulResult()
        else:
            result = self.listener.failedResult(f"Pytest session failed with exit code: {exitstatus}")

        self.listener.onResult(result)
        # the Java listener decides, from the session's outcome, which of the tests pytest did not run it skips:
        # pytest's JUnit XML report skips the same ones
        skipped_unrun_tests = getattr(self.listener, "skippedUnrunTests", None)
        if skipped_unrun_tests is not None:
            skipped = {str(test_id) for test_id in skipped_unrun_tests()}
            items = getattr(session, "items", None) or []
            _report_skipped_in_junit_xml([item for item in items if item.nodeid in skipped], _NOT_RUN_REASON)

    def pytest_deselected(self, items):
        """Called for the tests the pytest arguments, such as ``-k``, deselect."""
        self._deselected = True
        _report_skipped_in_junit_xml(items, _DESELECTED_REASON)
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
        """
        Collect a test module with the code the compiler produced for it, or,
        when it is already imported from an identical copy, with that module.
        """
        path = getattr(collector, "path", None)
        if not isinstance(collector, pytest.Module) or path is None:
            yield
            return
        finder = _compiled_test_module_finder(path)
        if finder is not None:
            sys.meta_path.insert(0, finder)
            try:
                yield
            finally:
                try:
                    sys.meta_path.remove(finder)
                except ValueError:
                    pass
            return
        if not _is_preloaded_copy(path):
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
        python_error = _python_error(result)
        if python_error is not None:
            # The Java result holds the exception: dropping it keeps the traceback of the exception
            # raised here from referring back to it across the Java boundary.
            result = None
            # The exception the test raised, with its traceback: pytest reports it as it reports any
            # failing test, with the failing line, the assertion explanation and the location.
            raise python_error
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
        # an early stop after a failure, such as -x or --maxfail given on the command line or in the pytest
        # configuration, leaves collected tests unrun: the Java listener skips them, as it does for pytest arguments
        if session.shouldfail and session.testsfailed:
            if any(item.nodeid not in self._reported_tests for item in session.items):
                listener_stopped_early = getattr(self.listener, "stoppedEarly", None)
                if listener_stopped_early is not None:
                    listener_stopped_early()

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
        server_errors = self._attach_server_errors(report)
        if call.when == "teardown":
            # Capture stays active until the teardown report is built so a
            # fixture finalizer's server exception reaches its failure report.
            try:
                ServerErrorCapture.end()
            except Exception:
                pass
        self._record_call_result(test_id, call, report, item, server_errors)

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
        title = _SERVER_ERRORS_TITLE
        text = str(text)
        longrepr = getattr(report, "longrepr", None)
        if hasattr(longrepr, "addsection"):
            longrepr.addsection(title, text)
            return text
        failure = report.longreprtext if longrepr is not None else ""
        report.longrepr = f"{failure}\n{title}:\n{text}".lstrip("\n")
        return text

    def _record_call_result(self, test_id, call, report, item=None, server_errors=None):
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
                try:
                    failure = _python_failure(item, call.excinfo) if item is not None else None
                except Exception:
                    # Reporting must never stop the session: fall back to the exception itself
                    failure = None
                if failure is not None:
                    message, frames = failure
                    if server_errors:
                        message = f"{message}\n\n{_SERVER_ERRORS_TITLE}:\n{server_errors}"
                    result = _PythonFailure(message, frames)
                else:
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
        self._reported_tests.add(test_id)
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
        elif isinstance(exception, _PythonFailure):
            result = self.listener.failedPythonResult(exception.message, exception.frames)
        elif exception is not None:
            result = self.listener.failedAssertionResult(
                self.failure_messages.get(test_id) or _safe_str(exception)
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
