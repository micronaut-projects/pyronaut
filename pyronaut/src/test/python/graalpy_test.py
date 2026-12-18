import hashlib
import importlib.util
import io
import json
import os
import shlex
import sys
import tarfile
import tempfile
import types
import unittest
import zipfile
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

_CLI_MODULE_PATH = Path(__file__).resolve().parents[2] / "main" / "python" / "pyronaut_cli_v2" / "cli.py"
_CLI_SPEC = importlib.util.spec_from_file_location("pyronaut_cli_v2.cli", _CLI_MODULE_PATH)
if _CLI_SPEC is None or _CLI_SPEC.loader is None:
    raise RuntimeError("Failed loading pyronaut_cli_v2.cli for tests")
if str(_CLI_MODULE_PATH.parent.parent) not in sys.path:
    sys.path.insert(0, str(_CLI_MODULE_PATH.parent.parent))
sys.modules.pop("pyronaut_cli_v2", None)
_pkg = types.ModuleType("pyronaut_cli_v2")
_pkg.__path__ = [str(_CLI_MODULE_PATH.parent)]
sys.modules["pyronaut_cli_v2"] = _pkg

cli = importlib.util.module_from_spec(_CLI_SPEC)
_CLI_SPEC.loader.exec_module(cli)

_VERSION_PROPERTIES = {"graalpy": "25.4.4.1.1", "graalpy.pyenv": "graalpy3.13-25.4.4"}
_SPEC = cli._GraalPySpec("graalpy3.13-25.4.4", "25.4.4.1.1", "graal-25.4.4")


def _write_fake_graalpy(home: Path, version_line: str = "GraalPy 3.13.14 (Oracle GraalVM Native 25.4.4.1.1)") -> Path:
    """A platform-native shim that answers interpreter probes like GraalPy."""
    executable = home / "bin" / ("graalpy.bat" if os.name == "nt" else "graalpy")
    executable.parent.mkdir(parents=True, exist_ok=True)
    site_packages = home / ("Lib" if os.name == "nt" else "lib") / "python3.13" / "site-packages"
    details = json.dumps({
        "implementation": "graalpy",
        "basePrefix": str(home),
        "prefix": str(home),
        "sitePackages": str(site_packages),
    })
    if os.name == "nt":
        executable.write_text(
            "@echo off\r\n"
            'if "%~1"=="--version" goto version\r\n'
            'if "%~1"=="-c" goto details\r\n'
            "exit /b 1\r\n"
            ":version\r\n"
            f"echo {version_line}\r\n"
            "exit /b 0\r\n"
            ":details\r\n"
            f"echo {details}\r\n"
            "exit /b 0\r\n",
            encoding="utf-8",
        )
    else:
        executable.write_text(
            "#!/bin/sh\n"
            f"if [ \"$1\" = \"--version\" ]; then echo '{version_line}'; exit 0; fi\n"
            f"if [ \"$1\" = \"-c\" ]; then echo '{details}'; exit 0; fi\n"
            "exit 1\n",
            encoding="utf-8",
        )
        executable.chmod(0o755)
    return executable


def _write_fake_interpreter(path: Path) -> Path:
    if os.name == "nt":
        path = path.with_suffix(".bat")
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("@echo off\r\nexit /b 0\r\n", encoding="utf-8")
    else:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
        path.chmod(0o755)
    return path


def _venv_bin(venv: Path, windows: bool | None = None) -> Path:
    if windows is None:
        windows = os.name == "nt"
    return venv / ("Scripts" if windows else "bin")


def _venv_python(venv: Path, windows: bool | None = None) -> Path:
    if windows is None:
        windows = os.name == "nt"
    name = "python.bat" if windows and os.name == "nt" else "python.exe" if windows else "python"
    return _venv_bin(venv, windows) / name


def _pip_install_command(commands):
    return next(
        command
        for command, _ in commands
        if len(command) >= 4 and command[1:4] == ["-m", "pip", "install"]
    )


class GraalPyProvisioningTest(unittest.TestCase):
    def setUp(self):
        self._temp = tempfile.TemporaryDirectory()
        self.root = Path(self._temp.name).resolve()
        self.home = self.root / "home"
        self.home.mkdir()
        self._env = patch.dict(
            os.environ, {"PYENV_ROOT": str(self.home / ".pyenv"), "PATH": os.pathsep.join(("/usr/bin", "/bin")), "PYRONAUT_XDG": "false"}
        )
        self._env.start()
        os.environ.pop("PYENV_VERSION", None)
        self._home_patch = patch("pathlib.Path.home", return_value=self.home)
        self._home_patch.start()
        self._impl_patch = patch.object(cli, "_running_graalpy", return_value=None)
        self._impl_patch.start()
        cli._validated_setup_manifest = None

    def tearDown(self):
        cli._validated_setup_manifest = None
        self._impl_patch.stop()
        self._home_patch.stop()
        self._env.stop()
        self._temp.cleanup()


    def test_required_graalpy_comes_from_version_properties(self):
        with patch.object(cli, "_read_version_properties", return_value=_VERSION_PROPERTIES):
            self.assertEqual(_SPEC, cli._required_graalpy())
        with patch.object(cli, "_read_version_properties", return_value={"graalpy.pyenv": "graalpy3.13-25.3.4.1"}):
            self.assertEqual("graal-25.3.4", cli._required_graalpy().release_tag)
        with patch.object(
            cli,
            "_read_version_properties",
            return_value={**_VERSION_PROPERTIES, "graalpy.release-tag": "graal-custom"},
        ):
            self.assertEqual("graal-custom", cli._required_graalpy().release_tag)
        with patch.object(cli, "_read_version_properties", return_value={}):
            self.assertIsNone(cli._required_graalpy())

    def test_version_reports_required_graalpy_interpreter(self):
        stdout = io.StringIO()
        with patch.object(cli, "_read_version_properties", return_value=_VERSION_PROPERTIES), redirect_stdout(stdout):
            self.assertEqual(cli.SUCCESS, cli.run(["--version"]))
        self.assertIn("GraalPy: 25.4.4.1.1\n", stdout.getvalue())
        self.assertIn("GraalPy Interpreter: graalpy3.13-25.4.4\n", stdout.getvalue())

    def test_probe_accepts_matching_graalpy_and_rejects_other_versions(self):
        home = self.root / "graalpy"
        executable = _write_fake_graalpy(home)
        installation = cli._probe_graalpy(executable, _SPEC)
        self.assertIsNotNone(installation)
        self.assertEqual(executable, installation.executable)
        self.assertEqual(home, installation.home)
        site_packages = home / ("Lib" if os.name == "nt" else "lib") / "python3.13" / "site-packages"
        self.assertEqual(str(site_packages), installation.site_packages)

        other = _write_fake_graalpy(self.root / "old", "GraalPy 3.13.14 (Oracle GraalVM Native 25.3.4.1)")
        self.assertIsNone(cli._probe_graalpy(other, _SPEC))

    def test_existing_pyenv_installation_is_reused_without_installing(self):
        pyenv_graalpy = _write_fake_graalpy(self.home / ".pyenv" / "versions" / _SPEC.name)
        runner_calls = []
        with (
            patch.object(cli, "_required_graalpy", return_value=_SPEC),
            patch.object(cli, "_download_and_install_graalpy") as download,
        ):
            installation = cli._ensure_graalpy(lambda command, env=None: runner_calls.append(command) or 0)
        self.assertEqual(pyenv_graalpy, installation.executable)
        self.assertEqual([], runner_calls)
        download.assert_not_called()

    def test_sdk_installation_takes_precedence_over_pyenv(self):
        _write_fake_graalpy(self.home / ".pyenv" / "versions" / _SPEC.name)
        sdk_graalpy = _write_fake_graalpy(self.home / ".pyronaut" / "sdks" / _SPEC.name)
        with patch.object(cli, "_required_graalpy", return_value=_SPEC):
            self.assertEqual(sdk_graalpy, cli._ensure_graalpy(lambda command, env=None: 1).executable)

    def test_pyenv_installs_missing_graalpy(self):
        pyenv = self.home / ".pyenv" / "bin" / ("pyenv.bat" if os.name == "nt" else "pyenv")
        pyenv.parent.mkdir(parents=True)
        pyenv.write_text("@echo off\r\nexit /b 0\r\n" if os.name == "nt" else "#!/bin/sh\n", encoding="utf-8")
        if os.name != "nt":
            pyenv.chmod(0o755)
        commands = []

        def runner(command, env=None):
            commands.append(command)
            _write_fake_graalpy(self.home / ".pyenv" / "versions" / _SPEC.name)
            return 0

        with (
            patch.object(cli, "_required_graalpy", return_value=_SPEC),
            patch.object(cli, "_download_and_install_graalpy") as download,
            redirect_stderr(io.StringIO()),
        ):
            installation = cli._ensure_graalpy(runner)
        self.assertEqual([[str(pyenv), "install", "--skip-existing", _SPEC.name]], commands)
        self.assertEqual(_write_fake_graalpy(self.home / ".pyenv" / "versions" / _SPEC.name), installation.executable)
        download.assert_not_called()

    def test_offline_does_not_install_or_download(self):
        with (
            patch.object(cli, "_required_graalpy", return_value=_SPEC),
            patch.object(cli, "_install_graalpy_with_pyenv") as pyenv_install,
            patch.object(cli, "_download_and_install_graalpy") as download,
        ):
            self.assertIsNone(cli._ensure_graalpy(lambda command, env=None: 0, offline=True))
        pyenv_install.assert_not_called()
        download.assert_not_called()

    def _release_archive(self) -> bytes:
        staging = self.root / "staging"
        _write_fake_graalpy(staging / "graalpy3.13-25.4.4.1.1-linux-amd64")
        archive = self.root / "release.tar.gz"
        with tarfile.open(archive, "w:gz") as tar:
            tar.add(staging / "graalpy3.13-25.4.4.1.1-linux-amd64", arcname="graalpy3.13-25.4.4.1.1-linux-amd64")
        return archive.read_bytes()

    def test_windows_graalpy_archive_uses_zip_and_installs_bin_executable(self):
        archive_bytes = io.BytesIO()
        with zipfile.ZipFile(archive_bytes, "w") as archive:
            archive.writestr(f"{_SPEC.name}-windows-amd64/bin/graalpy.exe", b"fake executable")
        payload = archive_bytes.getvalue()
        downloads = []

        def download(url, destination, label, headers=None):
            downloads.append(url)
            if url.endswith(".sha256"):
                destination.write_text(hashlib.sha256(payload).hexdigest() + "\n", encoding="utf-8")
            else:
                destination.write_bytes(payload)

        expected_home = self.home / ".pyronaut" / "sdks" / _SPEC.name
        expected_executable = expected_home / "bin" / "graalpy.exe"
        installation = cli._GraalPyInstallation(expected_executable, expected_home, None, "GraalPy")
        with (
            patch.object(cli, "_native_image_platform", return_value=("windows", "amd64")),
            patch.object(cli, "_download_url_with_progress", side_effect=download),
            patch.object(cli, "_is_executable_file", side_effect=lambda path: Path(path).is_file()),
            patch.object(cli, "_probe_graalpy", return_value=installation),
            redirect_stderr(io.StringIO()),
        ):
            self.assertEqual(
                f"{_SPEC.name}-windows-amd64.zip",
                cli._graalpy_archive_name(_SPEC),
            )
            result = cli._download_and_install_graalpy(_SPEC)

        archive_name = f"{_SPEC.name}-windows-amd64.zip"
        base = f"https://github.com/oracle/graalpython/releases/download/{_SPEC.release_tag}/{archive_name}"
        self.assertEqual([base, base + ".sha256"], downloads)
        self.assertEqual(installation, result)
        self.assertEqual(b"fake executable", expected_executable.read_bytes())

    def test_graalpy_zip_rejects_path_traversal(self):
        for member_name in ("../outside.txt", r"..\outside.txt", r"C:\outside.txt"):
            with self.subTest(member_name=member_name), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                archive_path = root / "graalpy.zip"
                with zipfile.ZipFile(archive_path, "w") as archive:
                    archive.writestr(member_name, b"outside")
                with self.assertRaisesRegex(RuntimeError, "unsafe path"):
                    cli._extract_graalpy_zip(archive_path, root / "extract")
                self.assertFalse((root / "outside.txt").exists())

    def test_download_installs_verified_release_into_sdks(self):
        payload = self._release_archive()
        downloads = []

        def download(url, destination, label, headers=None):
            downloads.append(url)
            if url.endswith(".sha256"):
                destination.write_text(hashlib.sha256(payload).hexdigest() + "\n", encoding="utf-8")
            else:
                destination.write_bytes(payload)

        with (
            patch.object(cli, "_native_image_platform", return_value=("linux", "amd64")),
            patch.object(cli, "_download_url_with_progress", side_effect=download),
            redirect_stderr(io.StringIO()),
        ):
            installation = cli._download_and_install_graalpy(_SPEC)
        base = "https://github.com/oracle/graalpython/releases/download/graal-25.4.4/graalpy3.13-25.4.4-linux-amd64.tar.gz"
        self.assertEqual([base, base + ".sha256"], downloads)
        expected_home = self.home / ".pyronaut" / "sdks" / _SPEC.name
        expected_name = "graalpy.bat" if os.name == "nt" else "graalpy"
        self.assertEqual(expected_home / "bin" / expected_name, installation.executable)

    def test_download_rejects_checksum_mismatch(self):
        payload = self._release_archive()

        def download(url, destination, label, headers=None):
            if url.endswith(".sha256"):
                destination.write_text("0" * 64 + "  archive\n", encoding="utf-8")
            else:
                destination.write_bytes(payload)

        with (
            patch.object(cli, "_native_image_platform", return_value=("linux", "amd64")),
            patch.object(cli, "_download_url_with_progress", side_effect=download),
            redirect_stderr(io.StringIO()),
        ):
            with self.assertRaisesRegex(RuntimeError, "Checksum mismatch"):
                cli._download_and_install_graalpy(_SPEC)
        self.assertFalse((self.home / ".pyronaut" / "sdks" / _SPEC.name).exists())

    def test_delegated_environment_uses_configured_graalpy(self):
        graalpy = self.root / "sdks" / "graalpy" / "bin" / "graalpy"
        cli._validated_setup_manifest = {
            "graalpy": {"executable": str(graalpy), "sitePackages": "/sdks/graalpy/site-packages"}
        }
        env = cli._build_java_home_env("run", lambda: "/tmp/graalvm")
        self.assertEqual(str(graalpy), env["PYRONAUT_PYTHON_EXECUTABLE"])
        self.assertEqual("/sdks/graalpy/site-packages", env["PYRONAUT_PYTHON_SITE_PACKAGES"])
        self.assertEqual([str(Path("/tmp/graalvm/bin")), str(graalpy.parent)], env["PATH"].split(os.pathsep)[:2])

        with patch.dict(os.environ, {"PYRONAUT_PYTHON_EXECUTABLE": "/custom/python"}):
            env = cli._build_java_home_env("run", lambda: "/tmp/graalvm")
        self.assertEqual("/custom/python", env["PYRONAUT_PYTHON_EXECUTABLE"])

    def _write_settings(self, text: str) -> None:
        settings = self.home / ".pyronaut" / "settings.toml"
        settings.parent.mkdir(parents=True, exist_ok=True)
        settings.write_text(text, encoding="utf-8")

    def _setup_expectation(self) -> dict[str, object]:
        # The descriptor hashes exist only in an installed wheel.
        with (
            patch.object(cli, "_packaged_sdk_descriptor_hash", return_value="sdk"),
            patch.object(cli, "_packaged_tool_descriptor_hash", return_value="tool"),
            patch.object(cli, "_installed_pyronaut_version", return_value="0.0.0"),
        ):
            return cli._setup_expectation([])

    def test_settings_executable_replaces_discovery_and_provisioning(self):
        _write_fake_graalpy(self.home / ".pyronaut" / "sdks" / _SPEC.name)
        custom = _write_fake_graalpy(self.root / "custom")
        self._write_settings(f"[graalpy]\nexecutable = {json.dumps(str(custom))}\n")
        with (
            patch.object(cli, "_required_graalpy", return_value=_SPEC),
            patch.object(cli, "_install_graalpy_with_pyenv") as pyenv_install,
            patch.object(cli, "_download_and_install_graalpy") as download,
        ):
            installation = cli._ensure_graalpy(lambda command, env=None: 1)
            self.assertEqual(custom, installation.executable)
            self.assertEqual(custom, cli._graalpy_for_project_environment())
            self.assertEqual(str(custom), self._setup_expectation()["graalpyExecutable"])
        pyenv_install.assert_not_called()
        download.assert_not_called()
        self.assertEqual((custom, "[graalpy] executable in ~/.pyronaut/settings.toml"), cli._find_global_graalpy())

    def test_environment_variable_overrides_settings_executable(self):
        from_settings = _write_fake_graalpy(self.root / "settings")
        from_env = _write_fake_graalpy(self.root / "env")
        self._write_settings(f"[graalpy]\nexecutable = {json.dumps(str(from_settings))}\n")
        with (
            patch.dict(os.environ, {"PYRONAUT_GRAALPY": str(from_env)}),
            patch.object(cli, "_required_graalpy", return_value=_SPEC),
        ):
            self.assertEqual(from_env, cli._ensure_graalpy(lambda command, env=None: 1).executable)
            self.assertEqual((from_env, "PYRONAUT_GRAALPY"), cli._find_global_graalpy())

    def test_settings_executable_expands_home(self):
        custom = _write_fake_graalpy(self.home / "tools" / "graalpy")
        self._write_settings(
            '[graalpy]\nexecutable = "~/tools/graalpy/bin/graalpy.bat"\n'
            if os.name == "nt"
            else '[graalpy]\nexecutable = "~/tools/graalpy/bin/graalpy"\n'
        )
        with patch.dict(os.environ, {"HOME": str(self.home), "USERPROFILE": str(self.home)}), patch.object(cli, "_required_graalpy", return_value=_SPEC):
            self.assertEqual(custom, cli._ensure_graalpy(lambda command, env=None: 1).executable)

    def test_configured_executable_with_wrong_version_fails_without_fallback(self):
        _write_fake_graalpy(self.home / ".pyronaut" / "sdks" / _SPEC.name)
        other = _write_fake_graalpy(self.root / "old", "GraalPy 3.12.8 (Oracle GraalVM Native 25.3.4.1)")
        with (
            patch.dict(os.environ, {"PYRONAUT_GRAALPY": str(other)}),
            patch.object(cli, "_required_graalpy", return_value=_SPEC),
            patch.object(cli, "_download_and_install_graalpy") as download,
        ):
            with self.assertRaises(RuntimeError) as raised:
                cli._ensure_graalpy(lambda command, env=None: 1)
        message = str(raised.exception)
        self.assertIn(str(other), message)
        self.assertIn("PYRONAUT_GRAALPY", message)
        self.assertIn("25.3.4.1", message)
        self.assertIn("graalpy3.13-25.4.4 (25.4.4.1.1)", message)
        download.assert_not_called()

    def test_configured_executable_that_does_not_exist_fails(self):
        missing = self.root / "missing" / "bin" / "graalpy"
        self._write_settings(f"[graalpy]\nexecutable = {json.dumps(str(missing))}\n")
        with patch.object(cli, "_required_graalpy", return_value=_SPEC):
            with self.assertRaisesRegex(RuntimeError, "is not an executable file"):
                cli._ensure_graalpy(lambda command, env=None: 1)

    def test_invalid_graalpy_settings_are_rejected(self):
        self._write_settings('graalpy = "x"\n')
        with self.assertRaisesRegex(RuntimeError, r"\[graalpy\] in .* must be a table"):
            cli._explicit_graalpy_setting()
        self._write_settings('[graalpy]\nexecutable = ""\n')
        with self.assertRaisesRegex(RuntimeError, r"\[graalpy\]\.executable .* must be a non-empty string"):
            cli._explicit_graalpy_setting()
        self._write_settings('[graalpy]\n')
        self.assertIsNone(cli._explicit_graalpy_setting())

    def test_source_checkout_accepts_any_configured_graalpy(self):
        custom = _write_fake_graalpy(self.root / "custom", "GraalPy 3.12.8 (Oracle GraalVM Native 25.3.4.1)")
        with (
            patch.dict(os.environ, {"PYRONAUT_GRAALPY": str(custom)}),
            patch.object(cli, "_required_graalpy", return_value=None),
        ):
            self.assertEqual(custom, cli._graalpy_for_project_environment())
            self.assertIsNone(self._setup_expectation()["graalpyExecutable"])

    def test_changing_configured_executable_invalidates_setup(self):
        custom = _write_fake_graalpy(self.root / "custom")
        with patch.object(cli, "_required_graalpy", return_value=_SPEC):
            unset = self._setup_expectation()
            with patch.dict(os.environ, {"PYRONAUT_GRAALPY": str(custom)}):
                configured = self._setup_expectation()
        self.assertIsNone(unset["graalpyExecutable"])
        self.assertEqual(str(custom), configured["graalpyExecutable"])
        manifest = self.root / "setup.json"
        manifest.write_text(json.dumps(unset), encoding="utf-8")
        with (
            patch.object(cli, "_setup_manifest_path", return_value=manifest),
            patch.object(cli, "_setup_expectation", return_value=configured),
        ):
            with self.assertRaisesRegex(RuntimeError, "pyronaut setup"):
                cli._read_valid_setup_manifest([])


class RunningGraalPyTest(unittest.TestCase):
    def test_running_graalpy_finds_windows_executable_in_base_prefix(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            executable = home / "bin" / ("graalpy.bat" if os.name == "nt" else "graalpy.exe")
            executable.parent.mkdir()
            executable.write_text(
                "@echo off\r\nexit /b 0\r\n" if os.name == "nt" else "fake GraalPy executable\n",
                encoding="utf-8",
            )
            if os.name != "nt":
                executable.chmod(0o755)

            with (
                patch.object(cli.sys, "implementation", types.SimpleNamespace(name="graalpy")),
                patch.object(cli.sys, "base_prefix", str(home)),
            ):
                self.assertEqual(executable, cli._running_graalpy())


class ProjectVirtualenvTest(unittest.TestCase):
    def setUp(self):
        self._temp = tempfile.TemporaryDirectory()
        self.root = Path(self._temp.name).resolve()
        self.project = self.root / "app"
        self.project.mkdir()
        self.graalpy_home = self.root / "graalpy"
        self.graalpy = _write_fake_graalpy(self.graalpy_home)
        self.commands = []
        self.windows_venv = False
        self.pip_probe_exit_code = 0
        cli._validated_setup_manifest = {"graalpy": {"executable": str(self.graalpy)}}

    def tearDown(self):
        cli._validated_setup_manifest = None
        self._temp.cleanup()

    def runner(self, command, env=None):
        self.commands.append((command, env))
        if command[1:3] == ["-m", "venv"]:
            venv = Path(command[3])
            windows_venv = self.windows_venv or os.name == "nt"
            venv_bin = venv / ("Scripts" if windows_venv else "bin")
            python_name = "python.bat" if os.name == "nt" else "python.exe" if windows_venv else "python"
            python = venv_bin / python_name
            python.parent.mkdir(parents=True)
            python.write_text(
                "@echo off\r\nexit /b 0\r\n" if os.name == "nt" else "#!/bin/sh\nexit 0\n",
                encoding="utf-8",
            )
            (venv / "pyvenv.cfg").write_text(f"home = {self.graalpy.parent}\n", encoding="utf-8")
        if command[1:4] == ["-m", "pip", "--version"]:
            return self.pip_probe_exit_code
        return 0

    def ensure(self, **kwargs):
        with redirect_stderr(io.StringIO()):
            return cli._ensure_project_virtualenv(self.project, self.runner, **kwargs)

    def test_project_without_python_dependencies_is_left_alone(self):
        (self.project / "pyproject.toml").write_text("[project]\nname = 'app'\n", encoding="utf-8")
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual([], self.commands)
        self.assertFalse((self.project / ".venv").exists())

    def test_creates_graalpy_venv_and_installs_declared_dependencies(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['requests>=2', 'pydantic']\n\n"
            "[dependency-groups]\ndev = [{include-group = 'test'}, 'ruff']\ntest = ['pytest>=8']\n",
            encoding="utf-8",
        )
        (self.project / "requirements.txt").write_text("attrs==24.2.0\n", encoding="utf-8")

        self.assertEqual(cli.SUCCESS, self.ensure())

        venv = self.project / ".venv"
        self.assertEqual([str(self.graalpy), "-m", "venv", str(venv)], self.commands[0][0])
        pip_install_index = 2 if os.name == "nt" else 1
        pip_command, pip_env = self.commands[pip_install_index]
        venv_python = _venv_python(venv)
        self.assertEqual(
            [
                str(venv_python), "-m", "pip", "install", "--disable-pip-version-check",
                "-r", str(self.project / "requirements.txt"),
                "requests>=2", "pydantic", "pytest>=8", "ruff",
            ],
            pip_command,
        )
        self.assertNotIn("VIRTUAL_ENV", self.commands[0][1])
        self.assertNotIn("VIRTUAL_ENV", pip_env)
        self.assertEqual(str(venv_python.parent), pip_env["PATH"].split(os.pathsep)[0])

        # Unchanged declarations do not reinstall.
        self.commands.clear()
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual([], self.commands)

        # Changing requirements.txt does.
        (self.project / "requirements.txt").write_text("attrs==25.1.0\n", encoding="utf-8")
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual(2 if os.name == "nt" else 1, len(self.commands))
        self.assertIn("pip", self.commands[-1][0])

        self.commands.clear()
        self.assertEqual(cli.SUCCESS, self.ensure(refresh=True))
        self.assertEqual(2 if os.name == "nt" else 1, len(self.commands))

    def test_windows_venv_uses_scripts_and_python_exe(self):
        self.windows_venv = True
        (self.project / "requirements.txt").write_text("pytest\n", encoding="utf-8")
        with patch.dict(os.environ, {"VIRTUAL_ENV": str(self.root / "outer-venv"), "PYTHONHOME": "invalid"}):
            self.assertEqual(cli.SUCCESS, self.ensure())

        venv = self.project / ".venv"
        scripts = venv / "Scripts"
        expected_python = _venv_python(venv, windows=True)
        pip_install_index = 2 if os.name == "nt" else 1
        self.assertEqual(str(expected_python), self.commands[pip_install_index][0][0])
        self.assertNotIn("VIRTUAL_ENV", self.commands[0][1])
        self.assertNotIn("VIRTUAL_ENV", self.commands[pip_install_index][1])
        self.assertNotIn("PYTHONHOME", self.commands[0][1])
        self.assertNotIn("PYTHONHOME", self.commands[pip_install_index][1])
        self.assertEqual(str(scripts), self.commands[pip_install_index][1]["PATH"].split(os.pathsep)[0])

        activated = cli._apply_project_virtualenv({}, self.project)
        self.assertEqual(str(venv), activated["VIRTUAL_ENV"])
        self.assertEqual(str(expected_python), activated["PYRONAUT_PYTHON_EXECUTABLE"])

    def test_windows_venv_bootstraps_pip_when_missing(self):
        (self.project / "requirements.txt").write_text("pytest\n", encoding="utf-8")
        self.pip_probe_exit_code = 1
        with patch.object(cli.sys, "platform", "win32"):
            self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual(["-m", "pip", "--version"], self.commands[1][0][1:])
        self.assertEqual(["-m", "ensurepip", "--upgrade"], self.commands[2][0][1:])
        self.assertEqual("install", self.commands[3][0][3])

    def test_adds_pytest_when_project_has_tests(self):
        (self.project / "pyproject.toml").write_text("[project]\nname = 'app'\n", encoding="utf-8")
        (self.project / "tests").mkdir()
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual("pytest", _pip_install_command(self.commands)[-1])

    def test_offline_skips_pip(self):
        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        self.assertEqual(cli.SUCCESS, self.ensure(offline=True))
        self.assertEqual(1, len(self.commands))
        self.assertEqual(["-m", "venv"], self.commands[0][0][1:3])

    def test_rejects_venv_not_created_by_graalpy(self):
        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        venv_dir = self.project / ".venv"
        venv_bin = _venv_bin(venv_dir)
        venv_bin.mkdir(parents=True)
        cpython = _write_fake_interpreter(_venv_python(self.root / "cpython"))
        _write_fake_interpreter(_venv_python(venv_dir))
        (self.project / ".venv" / "pyvenv.cfg").write_text(f"home = {cpython.parent}\n", encoding="utf-8")
        stderr = io.StringIO()
        with patch.dict(os.environ, {}, clear=False), redirect_stderr(stderr):
            os.environ.pop("UV", None)
            self.assertEqual(cli.PRECONDITION_FAILED, cli._ensure_project_virtualenv(self.project, self.runner))
        self.assertEqual([], self.commands)
        self.assertIn(f"Remove {self.project / '.venv'} and run pyronaut install again.", stderr.getvalue())

    def test_rejects_uv_created_cpython_venv_with_a_uv_venv_command(self):
        # uv run recreates a removed .venv with its own interpreter choice, so
        # the fix recreates it with GraalPy instead of asking to remove it.
        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        venv_dir = self.project / ".venv"
        venv_bin = _venv_bin(venv_dir)
        venv_bin.mkdir(parents=True)
        cpython = _write_fake_interpreter(_venv_python(self.root / "cpython"))
        _write_fake_interpreter(_venv_python(venv_dir))
        (self.project / ".venv" / "pyvenv.cfg").write_text(
            f"home = {cpython.parent}\nimplementation = CPython\nuv = 0.12.19\nversion_info = 3.13.7\n", encoding="utf-8"
        )
        stderr = io.StringIO()
        with patch.dict(os.environ, {}, clear=False), redirect_stderr(stderr):
            os.environ.pop("UV", None)
            self.assertEqual(cli.PRECONDITION_FAILED, cli._ensure_project_virtualenv(self.project, self.runner))
        self.assertEqual([], self.commands)
        message = stderr.getvalue()
        self.assertIn("was not created with GraalPy", message)
        expected_fix = shlex.join(
            ["uv", "venv", "--clear", "--python", str(self.graalpy), str(self.project / ".venv")]
        ) + " && uv run pyronaut install"
        self.assertIn(expected_fix, message)
        self.assertNotIn("Remove", message)

    def test_rejects_cpython_venv_under_uv_run_with_a_uv_venv_command(self):
        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        venv_dir = self.project / ".venv"
        venv_bin = _venv_bin(venv_dir)
        venv_bin.mkdir(parents=True)
        _write_fake_interpreter(_venv_python(venv_dir))
        (self.project / ".venv" / "pyvenv.cfg").write_text("home = /usr/bin\n", encoding="utf-8")
        stderr = io.StringIO()
        with patch.dict(os.environ, {"UV": "/usr/local/bin/uv"}), redirect_stderr(stderr):
            self.assertEqual(cli.PRECONDITION_FAILED, cli._ensure_project_virtualenv(self.project, self.runner))
        expected_fix = shlex.join(
            ["uv", "venv", "--clear", "--python", str(self.graalpy), str(self.project / ".venv")]
        ) + " && uv run pyronaut install"
        self.assertIn(expected_fix, stderr.getvalue())

    def test_install_command_prepares_venv_before_resolving_java_dependencies(self):
        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        (self.project / "pyproject.toml").write_text("[project]\nname = 'app'\n", encoding="utf-8")
        with (
            patch.object(cli, "_delegate", side_effect=lambda *args, **kwargs: self.commands.append(("delegate", args[0])) or 0),
            patch.object(cli, "_graalpy_for_project_environment", return_value=self.graalpy),
            redirect_stderr(io.StringIO()) as stderr,
        ):
            exit_code = cli.run(
                ["install", "--project-dir", str(self.project)],
                runner_with_env=self.runner,
                resolver=lambda name: None,
                platform_name="linux",
                java_home_provider=lambda: "/tmp/graalvm",
            )
        self.assertEqual(cli.SUCCESS, exit_code, stderr.getvalue())
        self.assertEqual(["-m", "venv"], self.commands[0][0][1:3])
        self.assertEqual("install", _pip_install_command(self.commands)[3])
        self.assertIn(("delegate", "install"), self.commands)

    def create_graalpy_venv(self):
        self.runner([str(self.graalpy), "-m", "venv", str(self.project / ".venv")])
        self.commands.clear()

    def test_uv_project_is_synced_with_uv_instead_of_pip(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['weather-core']\n\n"
            "[tool.uv.sources]\nweather-core = { workspace = true }\n",
            encoding="utf-8",
        )
        (self.project / "uv.lock").write_text("version = 1\n", encoding="utf-8")

        with (
            patch.object(cli, "_find_uv", return_value="/usr/bin/uv"),
            patch.dict(os.environ, {"VIRTUAL_ENV": str(self.root / "outer-venv")}),
        ):
            self.assertEqual(cli.SUCCESS, self.ensure())

            venv = self.project / ".venv"
            self.assertEqual(["-m", "venv"], self.commands[0][0][1:3])
            uv_command, uv_env = self.commands[1]
            self.assertEqual(
                ["/usr/bin/uv", "sync", "--project", str(self.project), "--python", str(_venv_python(venv))],
                uv_command,
            )
            self.assertEqual(str(venv), uv_env["UV_PROJECT_ENVIRONMENT"])
            self.assertNotIn("VIRTUAL_ENV", uv_env)
            state = json.loads((venv / ".pyronaut-requirements.json").read_text(encoding="utf-8"))
            self.assertEqual("uv", state["installer"])

            # An unchanged lock file does not sync again; a changed one does.
            self.commands.clear()
            self.assertEqual(cli.SUCCESS, self.ensure())
            self.assertEqual([], self.commands)
            (self.project / "uv.lock").write_text("version = 1\nrevision = 2\n", encoding="utf-8")
            self.assertEqual(cli.SUCCESS, self.ensure())
            self.assertEqual(["/usr/bin/uv", "sync"], self.commands[0][0][:2])

    def test_uv_workspace_member_uses_the_workspace_lock_file(self):
        workspace = self.root
        (workspace / "pyproject.toml").write_text(
            "[project]\nname = 'ws'\n\n[tool.uv.workspace]\nmembers = ['app']\n", encoding="utf-8"
        )
        (workspace / "uv.lock").write_text("version = 1\n", encoding="utf-8")
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['weather-core']\n", encoding="utf-8"
        )
        self.assertEqual(workspace / "uv.lock", cli._uv_lock_file(self.project))
        self.assertTrue(cli._is_uv_project(self.project))
        with patch.object(cli, "_find_uv", return_value="uv"):
            self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual(["uv", "sync"], self.commands[1][0][:2])

    def test_uv_project_falls_back_to_pip_without_uv_on_path(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['attrs']\n\n[tool.uv]\npackage = false\n",
            encoding="utf-8",
        )
        self.assertTrue(cli._is_uv_project(self.project))
        with patch.object(cli, "_find_uv", return_value=None):
            self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual("install", _pip_install_command(self.commands)[3])

    def test_switching_to_uv_resyncs_a_venv_installed_with_pip(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['attrs']\n", encoding="utf-8"
        )
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.commands.clear()
        (self.project / "uv.lock").write_text("version = 1\n", encoding="utf-8")
        with patch.object(cli, "_find_uv", return_value="uv"):
            self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual(["uv", "sync"], self.commands[0][0][:2])

    def test_uv_sync_that_replaces_graalpy_fails(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['attrs']\n\n[tool.uv]\n", encoding="utf-8"
        )
        cpython = _venv_bin(self.root / "cpython")

        def runner(command, env=None):
            if command[:2] == ["uv", "sync"]:
                self.commands.append((command, env))
                (self.project / ".venv" / "pyvenv.cfg").write_text(f"home = {cpython}\n", encoding="utf-8")
                return 0
            return self.runner(command, env)

        with patch.object(cli, "_find_uv", return_value="uv"), redirect_stderr(io.StringIO()) as stderr:
            self.assertEqual(cli.PRECONDITION_FAILED, cli._ensure_project_virtualenv(self.project, runner))
        self.assertIn("other than GraalPy", stderr.getvalue())
        self.assertFalse((self.project / ".venv" / ".pyronaut-requirements.json").exists())

    def test_manage_dependencies_false_trusts_existing_graalpy_venv(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['attrs']\n\n"
            "[tool.pyronaut.python]\nmanage-dependencies = false\n",
            encoding="utf-8",
        )
        self.create_graalpy_venv()
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual([], self.commands)
        self.assertFalse((self.project / ".venv" / ".pyronaut-requirements.json").exists())

    def test_no_python_deps_still_rejects_a_venv_not_created_by_graalpy(self):
        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        venv_dir = self.project / ".venv"
        venv_bin = _venv_bin(venv_dir)
        venv_bin.mkdir(parents=True)
        _write_fake_interpreter(_venv_python(venv_dir))
        (self.project / ".venv" / "pyvenv.cfg").write_text(f"home = {_venv_bin(self.root / 'cpython')}\n", encoding="utf-8")
        self.assertEqual(cli.PRECONDITION_FAILED, self.ensure(manage_dependencies=False))
        self.assertEqual([], self.commands)

    def test_no_python_deps_requires_an_existing_venv(self):
        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        with redirect_stderr(io.StringIO()) as stderr:
            exit_code = cli._ensure_project_virtualenv(self.project, self.runner, manage_dependencies=False)
        self.assertEqual(cli.PRECONDITION_FAILED, exit_code)
        self.assertIn("does not exist", stderr.getvalue())
        self.assertEqual([], self.commands)

    def test_invalid_manage_dependencies_value_is_a_usage_error(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['attrs']\n\n"
            "[tool.pyronaut.python]\nmanage-dependencies = 'no'\n",
            encoding="utf-8",
        )
        self.assertEqual(cli.USAGE_ERROR, self.ensure())
        self.assertEqual([], self.commands)

    def test_install_command_no_python_deps_skips_pip_and_is_not_forwarded(self):
        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        (self.project / "pyproject.toml").write_text("[project]\nname = 'app'\n", encoding="utf-8")
        self.create_graalpy_venv()
        delegated = []
        with (
            patch.object(cli, "_delegate", side_effect=lambda *args, **kwargs: delegated.append(list(args[1])) or 0),
            redirect_stderr(io.StringIO()),
        ):
            exit_code = cli.run(
                ["install", "--project-dir", str(self.project), "--no-python-deps"],
                runner_with_env=self.runner,
                resolver=lambda name: None,
                platform_name="linux",
                java_home_provider=lambda: "/tmp/graalvm",
            )
        self.assertEqual(cli.SUCCESS, exit_code)
        self.assertEqual([], self.commands)
        self.assertEqual(1, len(delegated))
        self.assertNotIn("--no-python-deps", delegated[0])

    def test_staleness_check_agrees_with_pip_install(self):
        (self.project / "requirements.txt").write_text("attrs==24.2.0\n", encoding="utf-8")
        self.assertTrue(cli._python_requirements_stale(self.project))
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertFalse(cli._python_requirements_stale(self.project))
        (self.project / "requirements.txt").write_text("attrs==25.1.0\n", encoding="utf-8")
        self.assertTrue(cli._python_requirements_stale(self.project))

    def test_staleness_check_agrees_with_uv_sync(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['weather-core']\n", encoding="utf-8"
        )
        (self.project / "uv.lock").write_text("version = 1\n", encoding="utf-8")
        with patch.object(cli, "_find_uv", return_value="uv"):
            self.assertTrue(cli._python_requirements_stale(self.project))
            self.assertEqual(cli.SUCCESS, self.ensure())
            self.assertFalse(cli._python_requirements_stale(self.project))
            (self.project / "uv.lock").write_text("version = 1\nrevision = 2\n", encoding="utf-8")
            self.assertTrue(cli._python_requirements_stale(self.project))

    def test_installs_requirements_test_file_after_requirements_file(self):
        (self.project / "pyproject.toml").write_text("[project]\nname = 'app'\n", encoding="utf-8")
        (self.project / "requirements.txt").write_text("attrs==24.2.0\n", encoding="utf-8")
        (self.project / "requirements-test.txt").write_text("pypdf==5.1.0\n", encoding="utf-8")

        self.assertEqual(cli.SUCCESS, self.ensure())

        venv = self.project / ".venv"
        pip_install_index = 2 if os.name == "nt" else 1
        self.assertEqual(
            [
                str(_venv_python(venv)), "-m", "pip", "install", "--disable-pip-version-check",
                "-r", str(self.project / "requirements.txt"),
                "-r", str(self.project / "requirements-test.txt"),
            ],
            self.commands[pip_install_index][0],
        )

        # Unchanged files do not reinstall; a changed test file does.
        self.commands.clear()
        self.assertFalse(cli._python_requirements_stale(self.project))
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual([], self.commands)
        (self.project / "requirements-test.txt").write_text("pypdf==5.2.0\n", encoding="utf-8")
        self.assertTrue(cli._python_requirements_stale(self.project))
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual(2 if os.name == "nt" else 1, len(self.commands))
        self.assertIn(str(self.project / "requirements-test.txt"), _pip_install_command(self.commands))

    def test_requirements_test_file_alone_is_installed(self):
        (self.project / "pyproject.toml").write_text("[project]\nname = 'app'\n", encoding="utf-8")
        (self.project / "requirements-test.txt").write_text("pypdf\n", encoding="utf-8")

        self.assertEqual(cli.SUCCESS, self.ensure())

        self.assertEqual(
            ["-r", str(self.project / "requirements-test.txt")], _pip_install_command(self.commands)[5:]
        )

    def test_requirements_test_file_that_declares_pytest_replaces_the_implicit_one(self):
        (self.project / "pyproject.toml").write_text("[project]\nname = 'app'\n", encoding="utf-8")
        (self.project / "requirements-test.txt").write_text("pytest>=8\npypdf\n", encoding="utf-8")
        (self.project / "tests").mkdir()

        self.assertEqual(cli.SUCCESS, self.ensure())

        self.assertEqual(
            ["-r", str(self.project / "requirements-test.txt")], _pip_install_command(self.commands)[5:]
        )

    def test_absent_requirements_test_file_installs_nothing_extra(self):
        (self.project / "pyproject.toml").write_text("[project]\nname = 'app'\n", encoding="utf-8")
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual([], self.commands)
        self.assertFalse((self.project / ".venv").exists())

        (self.project / "requirements.txt").write_text("attrs\n", encoding="utf-8")
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertEqual(
            ["-r", str(self.project / "requirements.txt")], _pip_install_command(self.commands)[5:]
        )
        self.assertFalse(any("requirements-test.txt" in argument for argument in _pip_install_command(self.commands)))

    def test_requirements_test_file_is_not_pip_installed_into_a_uv_project(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['weather-core']\n\n"
            "[tool.uv.sources]\nweather-core = { workspace = true }\n",
            encoding="utf-8",
        )
        (self.project / "uv.lock").write_text("version = 1\n", encoding="utf-8")
        (self.project / "requirements-test.txt").write_text("pypdf==5.1.0\n", encoding="utf-8")

        with patch.object(cli, "_find_uv", return_value="/usr/bin/uv"):
            self.assertEqual(cli.SUCCESS, self.ensure())

            self.assertEqual(["/usr/bin/uv", "sync"], self.commands[1][0][:2])
            self.assertEqual(2, len(self.commands))
            for command, _env in self.commands:
                self.assertNotIn("pip", command)
                self.assertNotIn("-r", command)
                self.assertFalse(any("requirements-test.txt" in argument for argument in command))

            # uv ignores the file, so editing it neither goes stale nor syncs again.
            self.commands.clear()
            (self.project / "requirements-test.txt").write_text("pypdf==5.2.0\n", encoding="utf-8")
            self.assertFalse(cli._python_requirements_stale(self.project))
            self.assertEqual(cli.SUCCESS, self.ensure())
            self.assertEqual([], self.commands)

    def test_self_managed_venv_is_never_stale(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['attrs']\n\n"
            "[tool.pyronaut.python]\nmanage-dependencies = false\n",
            encoding="utf-8",
        )
        self.create_graalpy_venv()
        self.assertEqual(cli.SUCCESS, self.ensure())
        self.assertFalse(cli._python_requirements_stale(self.project))

    def test_invalid_manage_dependencies_value_is_stale_so_install_reports_it(self):
        (self.project / "pyproject.toml").write_text(
            "[project]\nname = 'app'\ndependencies = ['attrs']\n\n"
            "[tool.pyronaut.python]\nmanage-dependencies = 'no'\n",
            encoding="utf-8",
        )
        self.assertTrue(cli._python_requirements_stale(self.project))


# Abridged `pip install` output of GraalPy 25.4 on macOS arm64 (issue #445).
_PIP_SOURCE_BUILD_OUTPUT = """\
Looking in indexes: https://pypi.org/simple, https://www.graalvm.org/python/wheels/
Collecting pandas
  Downloading pandas-3.0.3.tar.gz (4.6 MB)
  Looking for GraalPy patches for pandas
Collecting pyarrow
  Using cached pyarrow-24.0.0.tar.gz (1.2 MB)
  Installing build dependencies: started
      Collecting libcst>=1.8.6
        Downloading libcst-1.9.0.tar.gz (914 kB)
Collecting numpy>=1.26.0 (from pandas)
  Using cached numpy-2.4.4-graalpy313-graalpy253_313_native-macosx_27_0_arm64.whl
Collecting pydantic-core
  Downloading pydantic_core-2.50.5-graalpy313-graalpy253_313_native-macosx_11_0_arm64.whl (1.9 MB)
Collecting PANDAS
  Downloading pandas-3.0.3.tar.gz (4.6 MB)
Building wheels for collected packages: pandas, pyarrow
  Building wheel for pandas (pyproject.toml): started
  Building wheel for pyarrow (pyproject.toml): started
  Building wheel for pyarrow (pyproject.toml): finished with status 'error'
ERROR: Failed to build 'pyarrow'
"""


class PipSourceBuildTest(unittest.TestCase):
    def test_reports_top_level_source_distributions_once(self):
        watcher = cli._PipSourceBuildWatcher()
        announced = [event for line in _PIP_SOURCE_BUILD_OUTPUT.splitlines() if (event := watcher.feed(line))]
        self.assertEqual([("pandas", "3.0.3"), ("pyarrow", "24.0.0")], announced)
        self.assertEqual({"pandas": "3.0.3", "pyarrow": "24.0.0"}, watcher.source_builds)
        building = [name for line in _PIP_SOURCE_BUILD_OUTPUT.splitlines() if (name := watcher.building(line))]
        self.assertEqual(["pandas", "pyarrow", "pyarrow"], building)

    def test_failed_install_names_the_packages_built_from_source(self):
        script = self._temp_script(_PIP_SOURCE_BUILD_OUTPUT, exit_code=1)
        step = types.SimpleNamespace(label="Installing Python dependencies into .venv")
        stderr = io.StringIO()
        with patch.object(cli.sys, "platform", "darwin"), patch.object(cli.platform, "machine", return_value="arm64"), \
                redirect_stderr(stderr):
            exit_code = cli._run_pip_install(cli._run_subprocess, [sys.executable, str(script)], None, step)
        output = stderr.getvalue()
        self.assertEqual(1, exit_code)
        self.assertEqual("Installing Python dependencies into .venv", step.label)
        self.assertIn("No GraalPy wheel of pandas 3.0.3 for macOS arm64; pip is building it from source", output)
        self.assertIn("No GraalPy wheel of pyarrow 24.0.0 for macOS arm64", output)
        self.assertNotIn("libcst", output.split("ERROR: Failed to build 'pyarrow'")[1])
        self.assertIn("ERROR: Failed to build 'pyarrow'", output)
        self.assertIn(
            "pip had to build pandas, pyarrow from source because it found no GraalPy wheel for macOS arm64 "
            "on PyPI or https://www.graalvm.org/python/wheels/",
            output,
        )
        # The warnings come before pip's output, which is shown only on failure.
        self.assertLess(output.index("No GraalPy wheel of pandas"), output.index("Looking in indexes"))

    def test_successful_install_only_warns(self):
        script = self._temp_script(_PIP_SOURCE_BUILD_OUTPUT.replace("ERROR: Failed to build 'pyarrow'\n", ""), exit_code=0)
        step = types.SimpleNamespace(label="Installing")
        stderr = io.StringIO()
        with redirect_stderr(stderr):
            exit_code = cli._run_pip_install(cli._run_subprocess, [sys.executable, str(script)], None, step)
        self.assertEqual(0, exit_code)
        output = stderr.getvalue()
        self.assertIn("No GraalPy wheel of pyarrow 24.0.0", output)
        self.assertNotIn("Looking in indexes", output)
        self.assertNotIn("pip had to build", output)

    def _temp_script(self, text: str, *, exit_code: int) -> Path:
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        script = Path(temp.name) / "fake_pip.py"
        script.write_text(f"import sys\nsys.stdout.write({text!r})\nsys.exit({exit_code})\n", encoding="utf-8")
        return script


if __name__ == "__main__":
    unittest.main()
