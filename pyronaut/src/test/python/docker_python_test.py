"""Python dependencies in generated Docker contexts and runtime images."""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import uuid
from contextlib import contextmanager, ExitStack
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/python"))
from pyronaut_cli_v2 import cli, python_packages

SPEC = cli._GraalPySpec("graalpy3.13-25.4.4", "25.4.4.1.1", "graal-25.4.4")


class DockerPythonTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.project = self.root / "app"
        self.project.mkdir()
        self.context = self.root / "context"
        self.context.mkdir()
        self.pyproject = self.project / "pyproject.toml"
        self.pyproject.write_text('[project]\nname = "demo"\nversion = "0.1.0"\n', encoding="utf-8")

    def test_native_build_notices_warn_about_too_little_memory(self):
        gib = 1024 ** 3
        probes = []

        def docker_info(memory):
            def capture(command_line, timeout=None):
                probes.append(command_line[1:3])
                return 0, f"{memory}\n", ""
            return capture

        with patch.object(cli.shutil, "which", return_value="/usr/bin/docker"), \
                patch.object(cli, "_doctor_capture", side_effect=docker_info(8 * gib)):
            notices = cli._native_build_notices(docker_build=True)
        # the builder image is checked later, against the Dockerfile the build uses
        self.assertEqual([["info", "--format"]], probes)
        self.assertEqual(1, len(notices))
        self.assertIn("at least 16 GB of memory, and the Docker daemon has 8.0 GB", notices[0])
        self.assertIn("Docker Desktop (Settings > Resources)", notices[0])
        # Docker Engine on a Linux host reports the host's memory, which no VM setting raises
        self.assertIn("Where Docker runs directly on this machine", notices[0])
        self.assertIn("build on a machine with more memory", notices[0])

        with patch.object(cli.shutil, "which", return_value="/usr/bin/docker"), \
                patch.object(cli, "_doctor_capture", side_effect=docker_info(32 * gib)):
            self.assertEqual([], cli._native_build_notices(docker_build=True))

        # a host build reads the host memory and never calls Docker
        with patch.object(cli, "_host_memory_bytes", return_value=12 * gib), \
                patch.object(cli, "_doctor_capture", side_effect=AssertionError("no Docker probe")):
            notices = cli._native_build_notices(docker_build=False)
            self.assertEqual(1, len(notices))
            self.assertIn("this machine has 12.0 GB", notices[0])
            with patch.object(cli, "_host_memory_bytes", return_value=None):
                self.assertEqual([], cli._native_build_notices(docker_build=False))

        # no docker CLI: nothing to probe, and the build reports the missing CLI itself
        with patch.object(cli.shutil, "which", return_value=None):
            self.assertEqual([], cli._native_build_notices(docker_build=True))

    def test_the_builder_pull_notice_needs_a_dockerfile_that_uses_the_builder_and_a_confirmed_missing_image(self):
        image = cli._DEFAULT_DOCKER_NATIVE_BUILDER_IMAGE
        dockerfile = self.project / "DockerfileNative"
        probes = []

        def inspect(result):
            def capture(command_line, timeout=None):
                probes.append(command_line[1:])
                return result
            return capture

        def notice(text, result):
            dockerfile.write_text(text, encoding="utf-8")
            with patch.object(cli.shutil, "which", return_value="/usr/bin/docker"), \
                    patch.object(cli, "_doctor_capture", side_effect=inspect(result)):
                return cli._native_builder_pull_notice(dockerfile, image)

        missing = (1, "[]\n", f"Error: No such image: {image}\n")
        expected = (
            f"The native builder image {image} is not among Docker's local images, so this build may first download "
            "it. It is several gigabytes, and native-image starts once the download completes."
        )
        # the Dockerfile Pyronaut writes names the image; a custom one may name it through the build argument
        self.assertEqual(expected, notice(f"FROM {image} AS builder\nRUN true\n", missing))
        self.assertEqual(["image", "inspect", image], probes[-1])
        self.assertEqual(expected, notice("ARG PYRONAUT_NATIVE_BUILDER_IMAGE\nFROM --platform=linux/amd64 ${PYRONAUT_NATIVE_BUILDER_IMAGE} AS builder\n", missing))
        # an instruction continued onto the next line, with a comment line between, is read as one
        self.assertEqual(expected, notice(f"FROM --platform=linux/amd64 \\\n# the builder\n    {image} AS builder\n", missing))
        # a parser directive right before FROM is not continued by its trailing backslash
        self.assertEqual(expected, notice(f"# escape=\\\nFROM {image} AS builder\n", missing))
        # a backtick escape character continues the instruction instead
        self.assertEqual(expected, notice(f"# escape=`\nFROM --platform=linux/amd64 `\n    {image} AS builder\n", missing))
        # after a directive Docker does not know, which is a comment, an escape directive is a comment too: the
        # backslash still continues the instruction
        self.assertEqual(expected, notice(f"# owner=platform\n# escape=`\nFROM --platform=linux/amd64 \\\n    {image} AS builder\n", missing))
        # a known directive before it leaves it a directive
        self.assertEqual(expected, notice(f"# syntax=docker/dockerfile:1\n# escape=`\nFROM --platform=linux/amd64 `\n    {image} AS builder\n", missing))
        # bytes that are not UTF-8, here a Latin-1 comment, do not stop the probe
        dockerfile.write_bytes(f"# Gr\xe9goire's builder\nFROM {image} AS builder\n".encode("latin-1"))
        with patch.object(cli.shutil, "which", return_value="/usr/bin/docker"), \
                patch.object(cli, "_doctor_capture", side_effect=inspect(missing)):
            self.assertEqual(expected, cli._native_builder_pull_notice(dockerfile, image))
        # a leading UTF-8 byte order mark, which BuildKit skips, does not hide a FROM on the first line
        dockerfile.write_bytes(f"\ufeffFROM {image} AS builder\n".encode("utf-8"))
        with patch.object(cli.shutil, "which", return_value="/usr/bin/docker"), \
                patch.object(cli, "_doctor_capture", side_effect=inspect(missing)):
            self.assertEqual(expected, cli._native_builder_pull_notice(dockerfile, image))
        # Podman words a missing image differently
        self.assertEqual(expected, notice(f"FROM {image}\n", (125, "", f"Error: {image}: image not known\n")))

        # a custom Dockerfile that builds from its own image never pulls the builder: Docker is not asked
        probes.clear()
        self.assertIsNone(notice("FROM example.com/own-builder:1 AS builder\nRUN true\n", missing))
        self.assertEqual([], probes)
        # a FROM in a here-document is the content of the copied file, or a script, not a build stage
        self.assertIsNone(notice(
            f"FROM example.com/own-builder:1 AS builder\nCOPY <<EOF /example.Dockerfile\nFROM {image} AS builder\nEOF\n"
            f"RUN <<-'SCRIPT' cat > /notes.txt\n\tFROM {image}\n\tSCRIPT\n"
            f"COPY <<ONE <<\"TWO\" /stages/\nFROM {image}\nONE\n# FROM {image}\nFROM {image}\nTWO\n",
            missing,
        ))
        self.assertEqual([], probes)
        # text that only looks like a here-document opens none, so a later builder stage still counts
        self.assertEqual(expected, notice(f"FROM scratch AS marker\nRUN echo 'marker=<<EOF' > /marker\nFROM {image} AS builder\n", missing))
        self.assertEqual(expected, notice(f"FROM scratch AS marker\nRUN echo \"a<<EOF\" x<<EOF > /marker\nFROM {image} AS builder\n", missing))
        # a quoted operator is text, however the quotes fall
        self.assertEqual(expected, notice(f"FROM scratch AS marker\nRUN echo '<<EOF' > /marker\nFROM {image} AS builder\n", missing))
        self.assertEqual(expected, notice(f"FROM scratch AS marker\nRUN echo \\<<EOF \"<<\"EOF > /marker\nFROM {image} AS builder\n", missing))
        # the delimiter is the whole word, so the body ends at END-FILE, not at a line reading END
        self.assertEqual(expected, notice(f"FROM scratch AS notes\nCOPY <<END-FILE /notes\nnotes\nEND-FILE\nFROM {image} AS builder\n", missing))
        self.assertIsNone(notice(f"FROM scratch AS notes\nCOPY <<\"END-FILE\" /notes\nEND\nFROM {image}\nEND-FILE\n", missing))
        # a space the quotes keep is part of the delimiter
        self.assertIsNone(notice(f"FROM scratch AS notes\nCOPY <<\"END FILE\" /notes\nEND\nFROM {image}\nEND FILE\n", missing))
        self.assertEqual(expected, notice(f"FROM scratch AS notes\nCOPY <<'END FILE' /notes\nnotes\nEND FILE\nFROM {image} AS builder\n", missing))
        # instructions after a here-document are read again
        self.assertEqual(expected, notice(f"FROM scratch AS notes\nCOPY <<EOF /notes.txt\nnotes\nEOF\nFROM {image} AS builder\n", missing))

        # Docker failing for another reason says nothing about the image
        uses_builder = f"FROM {image} AS builder\n"
        self.assertIsNone(notice(uses_builder, (1, "", "Cannot connect to the Docker daemon at unix:///var/run/docker.sock. Is the docker daemon running?\n")))
        self.assertIsNone(notice(uses_builder, (1, "", "permission denied while trying to connect to the Docker daemon socket\n")))
        self.assertIsNone(notice(uses_builder, (cli.INTERNAL_ERROR, "", "timed out after 10s")))
        # present locally
        self.assertIsNone(notice(uses_builder, (0, "[{}]\n", "")))

    def test_requirements_include_constraints_and_local_dependencies(self):
        (self.project / "requirements.txt").write_text('-r requirements/runtime.txt\n-c constraints.txt\n', encoding="utf-8")
        (self.project / "requirements").mkdir()
        (self.project / "requirements/runtime.txt").write_text('idna==3.10\n-e ./library\n-r ../requirements.txt\n', encoding="utf-8")
        (self.project / "constraints.txt").write_text('idna<4\n', encoding="utf-8")
        (self.project / "library").mkdir()
        (self.project / "library/pyproject.toml").write_text('[project]\nname = "library"\n', encoding="utf-8")
        (self.project / "library/.env").write_text('TOKEN=private\n', encoding="utf-8")
        (self.project / "requirements-test.txt").write_text('pytest\n', encoding="utf-8")
        target = self.context / "inputs"
        self.assertEqual(Path('.'), cli._stage_python_package_inputs(self.project, target, uv=False))
        for name in ("requirements.txt", "requirements/runtime.txt", "constraints.txt", "library/pyproject.toml"):
            self.assertTrue((target / name).is_file(), name)
        self.assertFalse((target / "requirements-test.txt").exists())
        self.assertFalse((target / "library/.env").exists())
        self.assertIn('\n./library\n', (target / "requirements/runtime.txt").read_text())

    def test_requirement_cannot_copy_files_outside_project(self):
        (self.root / "private.txt").write_text('private', encoding="utf-8")
        (self.project / "requirements.txt").write_text('-r ../private.txt\n', encoding="utf-8")
        with self.assertRaisesRegex(RuntimeError, "outside the project/workspace"):
            cli._stage_python_package_inputs(self.project, self.context / "inputs", uv=False)
        self.assertFalse((self.context / "private.txt").exists())

    def test_requirement_comments_and_local_project_do_not_restore_editable_installs(self):
        (self.project / "requirements.txt").write_text(
            "# Don't install development packages\n-r runtime.txt # application's packages\n-e.\n")
        (self.project / "runtime.txt").write_text("idna==3.10 # application's IDNA support\n")
        target = self.context / "inputs"
        cli._stage_python_package_inputs(self.project, target, uv=False)
        self.assertIn("\n.\n", (target / "requirements.txt").read_text())
        self.assertNotIn("-e.", (target / "requirements.txt").read_text())
        self.assertTrue((target / "runtime.txt").is_file())

    def test_relative_find_links_directory_is_staged(self):
        (self.project / "wheels").mkdir()
        (self.project / "wheels/library.whl").touch()
        (self.project / "requirements.txt").write_text("--find-links ./wheels\nlibrary==1\n")
        target = self.context / "inputs"
        cli._stage_python_package_inputs(self.project, target, uv=False)
        self.assertTrue((target / "wheels/library.whl").is_file())

    def test_local_package_cannot_copy_symlinks_outside_workspace(self):
        (self.root / "private.txt").write_text("private")
        (self.project / "library").mkdir()
        try:
            (self.project / "library/secret.txt").symlink_to(self.root / "private.txt")
        except (NotImplementedError, OSError) as exc:
            self.skipTest(f"symlink creation is unavailable: {exc}")
        (self.project / "requirements.txt").write_text("./library\n")
        with self.assertRaisesRegex(RuntimeError, "outside the project/workspace"):
            cli._stage_python_package_inputs(self.project, self.context / "inputs", uv=False)

    def test_requirements_symlink_keeps_its_declared_name(self):
        (self.project / "runtime.txt").write_text('idna\n', encoding="utf-8")
        try:
            (self.project / "requirements.txt").symlink_to('runtime.txt')
        except (NotImplementedError, OSError) as exc:
            self.skipTest(f"symlink creation is unavailable: {exc}")
        target = self.context / "inputs"
        cli._stage_python_package_inputs(self.project, target, uv=False)
        self.assertEqual('idna\n', (target / "requirements.txt").read_text())

    def test_uv_workspace_preserves_member_and_path_sources(self):
        (self.root / "pyproject.toml").write_text(
            '[tool.uv.workspace]\nmembers = ["app", "library"]\n', encoding="utf-8")
        (self.root / "uv.lock").write_text('version = 1\n', encoding="utf-8")
        self.pyproject.write_text(
            '[project]\nname = "demo"\ndependencies = ["library"]\n'
            '[tool.uv.sources]\nlibrary = { workspace = true }\n', encoding="utf-8")
        library = self.root / "library"
        library.mkdir()
        (library / "pyproject.toml").write_text('[project]\nname = "library"\nversion = "1"\n', encoding="utf-8")
        (library / "library.py").write_text('VALUE = 42\n', encoding="utf-8")
        (library / ".venv").mkdir()
        (library / ".venv/host-package.py").touch()
        target = self.context / "inputs"
        self.assertEqual(Path('app'), cli._stage_python_package_inputs(self.project, target, uv=True))
        self.assertTrue((target / "uv.lock").is_file())
        self.assertTrue((target / "app/pyproject.toml").is_file())
        self.assertTrue((target / "library/library.py").is_file())
        self.assertFalse((target / "library/.venv").exists())

    def test_uv_project_requires_lock_file(self):
        with self.assertRaisesRegex(RuntimeError, "Run uv lock"):
            cli._stage_python_package_inputs(self.project, self.context / "inputs", uv=True)

    def test_common_context_includes_dependency_manifests(self):
        for name in ("requirements.txt", "uv.lock", "uv.toml"):
            (self.project / name).touch()
        app = cli._prepare_common_docker_app_context(self.project, self.context)
        for name in ("pyproject.toml", "requirements.txt", "uv.lock", "uv.toml"):
            self.assertTrue((app / name).is_file(), name)

    def test_common_context_stages_each_absolute_resource_root_of_an_external_build(self):
        (self.project / "pom.xml").write_text("<project/>", encoding="utf-8")
        inside = [self.project / "src/main/resources", self.project / "custom-resources"]
        outside = self.root / "shared-resources"
        for index, root in enumerate((*inside, outside)):
            root.mkdir(parents=True)
            (root / f"resource-{index}.properties").write_text(f"index={index}\n", encoding="utf-8")
        # the layout the Maven and Gradle plugins write names every root by its absolute path
        layout = self.project / "target/pyronaut/project-layout.properties"
        layout.parent.mkdir(parents=True)
        roots = os.pathsep.join(str(root) for root in (*inside, outside)).replace("\\", "\\\\").replace(":", "\\:")
        layout.write_text(f"kind=MAVEN\nmainResources={roots}\n", encoding="utf-8")

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        self.assertEqual("index=0\n", (app / "src/main/resources/resource-0.properties").read_text(encoding="utf-8"))
        self.assertEqual("index=1\n", (app / "custom-resources/resource-1.properties").read_text(encoding="utf-8"))
        self.assertEqual("index=2\n", (app / "external-resources/2-shared-resources/resource-2.properties").read_text(encoding="utf-8"))
        # the sources are left as they were
        self.assertEqual(["resource-1.properties"], sorted(path.name for path in inside[1].iterdir()))
        # and the image copies each root from where it was staged
        copies = cli._additional_resource_docker_copy_lines(self.project, self.context)
        self.assertEqual([
            "COPY app/src/main/resources/ /app/src/main/resources/",
            "COPY app/custom-resources/ /app/custom-resources/",
            "COPY app/external-resources/2-shared-resources/ /app/external-resources/2-shared-resources/",
            "COPY app/__pyronaut__/resource-directories /app/__pyronaut__/resource-directories",
        ], copies)
        # which the packaged runtime reads, in class path order, since the image holds no layout naming them
        self.assertEqual(
            "src/main/resources\ncustom-resources\nexternal-resources/2-shared-resources\n",
            (app / "__pyronaut__/resource-directories").read_text(encoding="utf-8"),
        )
        jvm = self.context / "Dockerfile.jvm"
        cli._write_jvm_dockerfile(target=jvm, base_image="jdk", runner_name="run", runtime_copies=[], resource_copies=copies)
        for copy in copies:
            self.assertIn(copy, jvm.read_text(encoding="utf-8"))
        dockerfile = self.context / "Dockerfile"
        cli._write_bundled_application_dockerfile(
            target=dockerfile, runtime_image="runtime", runner_name="run",
            runtime_copies=[], resource_copies=copies,
        )
        for copy in copies:
            self.assertIn(copy, dockerfile.read_text(encoding="utf-8"))

    def test_resource_copies_of_paths_with_spaces_use_the_json_form(self):
        self.pyproject.write_text(
            '[project]\nname = "demo"\nversion = "0.1.0"\n[tool.pyronaut.sources]\nadditional-resources = ["shared resources"]\n',
            encoding="utf-8")
        (self.project / "shared resources").mkdir()
        (self.project / "shared resources/a.properties").write_text("a=1\n", encoding="utf-8")
        cli._prepare_common_docker_app_context(self.project, self.context)

        copies = cli._additional_resource_docker_copy_lines(self.project, self.context)

        self.assertEqual('COPY ["app/shared resources/", "/app/shared resources/"]', copies[0])
        dockerfile = self.context / "Dockerfile"
        cli._write_native_dockerfile(target=dockerfile, builder_image="builder", runtime_image="runtime",
                                     project_name="demo", main_class="example.Main", include_python=False,
                                     verbose=False, static_native=False, passthrough_args=[],
                                     runtime_copies=[], resource_copies=copies)
        self.assertIn('COPY ["app/shared resources/", "/workspace/app/shared resources/"]', dockerfile.read_text(encoding="utf-8"))

    def test_resource_copies_match_pattern_characters_in_a_path_literally(self):
        self.pyproject.write_text(
            '[project]\nname = "demo"\nversion = "0.1.0"\n[tool.pyronaut.sources]\nadditional-resources = ["assets[1]"]\n',
            encoding="utf-8")
        (self.project / "assets[1]").mkdir()
        (self.project / "assets[1]/a.txt").write_text("a\n", encoding="utf-8")
        cli._prepare_common_docker_app_context(self.project, self.context)

        copies = cli._additional_resource_docker_copy_lines(self.project, self.context)

        # Docker would read app/assets[1]/ as a pattern that matches app/assets1/
        self.assertEqual("COPY app/assets[[]1]/ /app/assets[1]/", copies[0])
        # Windows names no directory with ? or *, so those are checked on the line alone
        self.assertEqual("COPY app/what[?][*]/ /app/what?*/", cli._docker_copy_line("app/what?*/", "/app/what?*/"))

    def test_resource_copies_refuse_a_path_a_dockerfile_would_rewrite(self):
        for name in ("assets\\v1", "cost$HOME"):
            with self.subTest(name=name):
                with self.assertRaisesRegex(RuntimeError, "cannot copy a resource directory"):
                    cli._docker_copy_line(f"app/{name}/", f"/app/{name}/")

    def test_common_context_stages_a_project_root_resource_root_where_every_image_copies_it(self):
        self.pyproject.write_text(
            '[project]\nname = "demo"\nversion = "0.1.0"\n[tool.pyronaut.sources]\nresources = "."\n', encoding="utf-8")
        (self.project / "application.toml").write_text("[app]\n", encoding="utf-8")
        (self.project / "application-prod.yml").write_text("a: 1\n", encoding="utf-8")
        (self.project / "logback.xml").write_text("<configuration/>", encoding="utf-8")
        # names that only begin or end like configuration are not
        (self.project / "application.secret.properties").write_text("s=1\n", encoding="utf-8")
        (self.project / "application-prod.yml.bak").write_text("a: 1\n", encoding="utf-8")
        (self.project / "applications.toml").write_text("[a]\n", encoding="utf-8")
        (self.project / "__pyronaut__/classes").mkdir(parents=True)
        (self.project / ".venv").mkdir()
        (self.project / ".env").write_text("SECRET=1\n", encoding="utf-8")
        (self.project / "server.pem").write_text("key\n", encoding="utf-8")
        (self.project / "app.py").write_text("print()\n", encoding="utf-8")
        (self.project / "src").mkdir()

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        staged = app / "__pyronaut__/project-resources"
        # only its application configuration: the rest of the project must not reach a published image
        self.assertEqual(
            ["application-prod.yml", "application.toml", "logback.xml"],
            sorted(path.name for path in staged.iterdir()),
        )
        self.assertEqual("__pyronaut__/project-resources\n", (app / "__pyronaut__/resource-directories").read_text(encoding="utf-8"))
        copies = cli._additional_resource_docker_copy_lines(self.project, self.context)
        self.assertEqual([
            "COPY app/__pyronaut__/project-resources/ /app/__pyronaut__/project-resources/",
            "COPY app/__pyronaut__/resource-directories /app/__pyronaut__/resource-directories",
        ], copies)
        jvm = self.context / "Dockerfile"
        cli._write_jvm_dockerfile(target=jvm, base_image="jdk", runner_name="run", runtime_copies=[], resource_copies=copies)
        self.assertIn(copies[0], jvm.read_text(encoding="utf-8"))
        # the native builder gets it apart from its configuration, which stays filtered
        native = self.context / "Dockerfile.native"
        cli._write_native_dockerfile(target=native, builder_image="builder", runtime_image="runtime",
                                     project_name="demo", main_class="example.Main", include_python=False,
                                     verbose=False, static_native=False, passthrough_args=[],
                                     runtime_copies=[], resource_copies=copies)
        text = native.read_text(encoding="utf-8")
        self.assertIn("COPY app/__pyronaut__/project-resources/ /workspace/app/__pyronaut__/project-resources/", text)
        self.assertNotIn("COPY app/./", text)

    def _write_project_secrets(self):
        (self.project / ".env").write_text("SECRET=1\n", encoding="utf-8")
        (self.project / "app.py").write_text("print()\n", encoding="utf-8")

    def _staged_files(self, app):
        return sorted(
            path.relative_to(app).as_posix() for path in app.rglob("*")
            if path.is_file() and not path.relative_to(app).as_posix().startswith("__pyronaut__/resource-directories")
        )

    def test_common_context_stages_only_the_configuration_of_a_root_that_holds_the_project(self):
        self.pyproject.write_text(
            '[project]\nname = "demo"\nversion = "0.1.0"\n[tool.pyronaut.sources]\nresources = ".."\n', encoding="utf-8")
        self._write_project_secrets()
        (self.root / "application.yml").write_text("a: 1\n", encoding="utf-8")

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        # the parent holds the project, its sources and secrets: only its configuration is staged
        staged = [path for path in self._staged_files(app) if path != "pyproject.toml"]
        self.assertEqual([f"external-resources/0-{self.root.name}/application.yml"], staged)

    @unittest.skipIf(sys.platform == "win32", "symlinks need privileges on Windows")
    def test_common_context_stages_only_the_configuration_of_a_root_symlinked_to_the_project(self):
        self._write_project_secrets()
        (self.project / "application.toml").write_text("[app]\n", encoding="utf-8")
        (self.project / "linked-application.toml").write_text("[app]\n", encoding="utf-8")
        (self.project / "application-dev.toml").symlink_to(self.project / "linked-application.toml")
        (self.project / "config").symlink_to(self.project, target_is_directory=True)

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        # a symlinked configuration file is skipped too
        self.assertEqual(["config/application.toml"],
                         [path for path in self._staged_files(app) if path.startswith("config/")])

    @unittest.skipIf(sys.platform == "win32", "symlinks need privileges on Windows")
    def test_common_context_skips_a_link_inside_a_resource_root_back_to_the_project(self):
        self._write_project_secrets()
        (self.project / "config").mkdir()
        (self.project / "config/application.toml").write_text("[app]\n", encoding="utf-8")
        (self.project / "config/everything").symlink_to(self.project, target_is_directory=True)

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        self.assertEqual(["config/application.toml"],
                         [path for path in self._staged_files(app) if path.startswith("config/")])

    @unittest.skipIf(sys.platform == "win32", "symlinks need privileges on Windows")
    def test_common_context_follows_only_links_that_stay_inside_a_resource_root(self):
        self._write_project_secrets()
        config = self.project / "config"
        (config / "views").mkdir(parents=True)
        (config / "views/index.html").write_text("<p/>", encoding="utf-8")
        (config / "templates").symlink_to(config / "views", target_is_directory=True)
        (config / "home.html").symlink_to(config / "views/index.html")
        (config / "secret").symlink_to(self.project / ".env")
        (config / "views/loop").symlink_to(config, target_is_directory=True)

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        # links within the root are copied; one to the project's secrets, or back up the tree, is not
        self.assertEqual(
            ["config/home.html", "config/templates/index.html", "config/views/index.html"],
            [path for path in self._staged_files(app) if path.startswith("config/")],
        )

    @unittest.skipIf(sys.platform == "win32", "symlinks need privileges on Windows")
    def test_common_context_stops_a_cycle_between_sibling_resource_directories(self):
        config = self.project / "config"
        (config / "a").mkdir(parents=True)
        (config / "b").mkdir()
        (config / "application.toml").write_text("[app]\n", encoding="utf-8")
        (config / "a/x.txt").write_text("x\n", encoding="utf-8")
        (config / "b/y.txt").write_text("y\n", encoding="utf-8")
        (config / "a/to-b").symlink_to(config / "b", target_is_directory=True)
        (config / "b/to-a").symlink_to(config / "a", target_is_directory=True)

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        # each link is followed once, and stops where it would enter a directory the copy is already in
        self.assertEqual(
            ["config/a/to-b/y.txt", "config/a/x.txt", "config/application.toml", "config/b/to-a/x.txt", "config/b/y.txt"],
            [path for path in self._staged_files(app) if path.startswith("config/")],
        )

    @unittest.skipIf(sys.platform == "win32", "symlinks need privileges on Windows")
    def test_common_context_does_not_copy_a_directory_again_through_a_link_that_skipped_into_it(self):
        config = self.project / "config"
        (config / "a/b").mkdir(parents=True)
        (config / "a/b/z.txt").write_text("z\n", encoding="utf-8")
        (config / "start").symlink_to(config / "a/b", target_is_directory=True)
        (config / "a/b/up").symlink_to(config / "a", target_is_directory=True)

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        self.assertEqual(
            ["config/a/b/z.txt", "config/start/z.txt"],
            [path for path in self._staged_files(app) if path.startswith("config/")],
        )

    @unittest.skipIf(sys.platform == "win32", "symlinks need privileges on Windows")
    def test_common_context_stages_a_symlinked_config_root_where_the_image_copies_it(self):
        shared = self.project / "shared-config"
        shared.mkdir()
        (shared / "application.toml").write_text("[app]\nname = 'demo'\n", encoding="utf-8")
        (self.project / "config").symlink_to(shared, target_is_directory=True)

        app = cli._prepare_common_docker_app_context(self.project, self.context)

        self.assertTrue((app / "config/application.toml").is_file())
        self.assertFalse((app / "shared-config").exists())
        self.assertEqual("config\n", (app / "__pyronaut__/resource-directories").read_text(encoding="utf-8"))

    def test_jvm_image_trains_an_aot_cache_and_starts_without_one_when_training_made_none(self):
        target = self.context / "Dockerfile"
        cli._write_jvm_dockerfile(target=target, base_image="jdk", runner_name="pyronaut-run", runtime_copies=[])
        dockerfile = target.read_text(encoding="utf-8")
        stages = dockerfile.split("\nFROM ")
        self.assertEqual(3, len(stages), dockerfile)
        application, training, runtime = stages
        # training runs in a stage of its own, after every COPY of the application, so the cache
        # matches the image's class path and what the application writes at startup stays out of it
        self.assertTrue(application.startswith("FROM jdk AS pyronaut-application\n"), application)
        self.assertIn("COPY app/__pyronaut__/tools/pyronaut-run", application)
        self.assertNotIn("RUN", application)
        self.assertTrue(training.startswith("pyronaut-application AS pyronaut-aot-training\n"), training)
        self.assertIn("RUN sh /tmp/pyronaut-aot-train.sh", training)
        self.assertTrue(runtime.startswith("pyronaut-application\n"), runtime)
        # from /tmp, where a non-root user of the base image can write the cache when /app belongs to root
        self.assertIn("COPY --from=pyronaut-aot-training /tmp/pyronaut-aot/cache/ /app/__pyronaut__/aot/\n", runtime)
        self.assertNotIn("RUN", runtime)
        entrypoint = json.loads(dockerfile.split("ENTRYPOINT ", 1)[1].strip())
        self.assertEqual(["/bin/sh", "-c"], entrypoint[:2])
        self.assertEqual("sh", entrypoint[3])
        launch = entrypoint[2]
        self.assertIn("if [ -f /app/__pyronaut__/aot/app.aot ]; then", launch)
        self.assertIn("-XX:AOTCache=/app/__pyronaut__/aot/app.aot", launch)
        self.assertTrue(launch.endswith('exec /app/__pyronaut__/tools/pyronaut-run/bin/pyronaut-run --project-dir /app "$@"'))

        raw = (self.context / "pyronaut-aot-train.sh").read_bytes()
        # sh rejects CRLF line endings, which text mode writes on Windows
        self.assertNotIn(b"\r", raw)
        script = raw.decode("utf-8")
        # the options of the base image apply during training too
        self.assertIn('JDK_JAVA_OPTIONS="-XX:AOTCacheOutput=$training -Xlog:aot*=off,cds*=off ${JDK_JAVA_OPTIONS:-}"', script)
        self.assertIn("/app/__pyronaut__/tools/pyronaut-run/bin/pyronaut-run --project-dir /app", script)
        self.assertIn('kill -TERM "$pid"', script)
        # a shutdown that hangs is killed, and its partial cache never reaches the image
        self.assertIn('kill -KILL "$pid"', script)
        self.assertIn("training=/tmp/pyronaut-aot/app.aot", script)
        self.assertIn('mv "$training" "$staging/app.aot"', script)
        # the directory the image copies exists, empty, when training makes no cache
        self.assertLess(script.index('mkdir -p "$staging"'), script.index("JDK_JAVA_OPTIONS="))
        # a training run that fails never fails the image build
        self.assertTrue(script.rstrip().endswith("exit 0"))

    def test_aot_training_script_runs_under_sh(self):
        sh = shutil.which("sh")
        if sh is None:
            self.skipTest("no sh")
        cli._write_jvm_dockerfile(target=self.context / "Dockerfile", base_image="jdk", runner_name="pyronaut-run", runtime_copies=[])
        result = subprocess.run([sh, "-n", str(self.context / "pyronaut-aot-train.sh")], capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_aot_training_stops_waiting_for_a_stalled_server_at_its_deadline(self):
        sh = shutil.which("sh")
        if sh is None:
            self.skipTest("no sh")
        work = self.context / "stalled"
        bin_dir = work / "bin"
        bin_dir.mkdir(parents=True)
        # a server that accepts every request and never answers: curl waits out its --max-time each time
        probes = work / "probes"
        curl = bin_dir / "curl"
        curl.write_text('#!/bin/sh\nwhile [ "$1" != --max-time ]; do shift; done\n'
                        f'echo "$2" >> \'{probes}\'\nsleep "$2"\nexit 28\n',
                        encoding="utf-8", newline="\n")
        curl.chmod(0o755)
        # an application that never logs its startup and stops when told to
        runner = bin_dir / "runner"
        runner.write_text("#!/bin/sh\nexec sleep 1000\n", encoding="utf-8", newline="\n")
        runner.chmod(0o755)
        with patch.object(cli, "_DOCKER_AOT_START_SECONDS", 3), patch.object(cli, "_DOCKER_AOT_STOP_SECONDS", 5):
            script = cli._docker_aot_train_script(str(runner)).replace("/tmp/pyronaut-aot", str(work / "aot"))
        started = time.monotonic()
        result = subprocess.run([sh, "-c", script], capture_output=True, text=True, timeout=60,
                                env={**os.environ, "PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}"})
        elapsed = time.monotonic() - started
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("no JVM AOT cache", result.stdout)
        # the 3s startup deadline, a probe capped at what is left of it, the second's pause, and the stop
        self.assertLess(elapsed, 15, result.stdout)
        # the readiness loop probed the server, each time for no longer than what was left of the deadline
        max_times = [int(value) for value in (probes.read_text(encoding="utf-8").split() if probes.exists() else [])]
        self.assertTrue(max_times, result.stdout)
        self.assertTrue(all(1 <= value <= 3 for value in max_times), max_times)

    def test_jvm_image_without_aot_cache_when_disabled(self):
        (self.project / "pyproject.toml").write_text(
            '[project]\nname = "demo"\nversion = "1.0"\n\n[tool.pyronaut.build.docker]\naot-cache = false\n', encoding="utf-8")
        self.assertFalse(cli._read_pyproject_docker_aot_cache(self.project))
        target = self.context / "Dockerfile"
        cli._write_jvm_dockerfile(target=target, base_image="jdk", runner_name="pyronaut-run", runtime_copies=[], aot_cache=False)
        dockerfile = target.read_text(encoding="utf-8")
        self.assertNotIn("aot", dockerfile.lower())
        self.assertIn('ENTRYPOINT ["/app/__pyronaut__/tools/pyronaut-run/bin/pyronaut-run", "--project-dir", "/app"]', dockerfile)
        self.assertFalse((self.context / "pyronaut-aot-train.sh").exists())

    def test_aot_cache_is_on_by_default(self):
        self.assertTrue(cli._read_pyproject_docker_aot_cache(self.project))

    def test_dependency_stage_is_used_by_every_generated_image_format(self):
        (self.project / "requirements.txt").write_text('idna==3.10\n', encoding="utf-8")
        writers = {
            "jvm": lambda target: cli._write_jvm_dockerfile(target=target, base_image="jdk", runner_name="run", runtime_copies=[]),
            "native": lambda target: cli._write_native_dockerfile(target=target, builder_image="builder", runtime_image="runtime",
                project_name="demo", main_class="", include_python=True, verbose=False, static_native=False,
                passthrough_args=[], runtime_copies=[], resource_copies=[]),
            "bundled": lambda target: cli._write_bundled_application_dockerfile(target=target, runtime_image="runtime",
                runner_name="run", runtime_copies=[], resource_copies=[]),
            "crema": lambda target: cli._write_crema_application_dockerfile(target=target, base_image="base", runner_name="run", resource_copies=[]),
            "crema-base": lambda target: cli._write_crema_base_dockerfile(target=target, builder_image="builder", runtime_image="runtime",
                runner_name="run", include_python=True, verbose=False, static_native=False, passthrough_args=[], resource_copies=[]),
        }
        for name, write in writers.items():
            with self.subTest(format=name):
                context = self.context / name
                context.mkdir()
                target = context / "Dockerfile"
                write(target)
                with patch.object(cli, "_required_graalpy", return_value=SPEC):
                    cli._add_docker_python_dependencies(self.project, context, target, static_native=False)
                text = target.read_text(encoding="utf-8")
                self.assertTrue(text.startswith("FROM python:"))
                self.assertNotIn("\\\nFROM", text)
                self.assertIn("ENV VIRTUAL_ENV=/opt/pyronaut/python/venv", text)
                self.assertIn("COPY --from=pyronaut-python-dependencies /opt/pyronaut/python/", text)
                self.assertTrue((context / "python-dependencies/project/requirements.txt").is_file())
                self.assertTrue((context / "python-dependencies/builder/pyronaut_cli_v2/python_packages.py").is_file())
                self.assertNotIn("astral-sh/uv", text)

    def test_uv_builder_is_independent_of_host_uv_availability(self):
        self.pyproject.write_text('[project]\nname = "demo"\ndependencies = ["idna"]\n', encoding="utf-8")
        (self.project / "uv.lock").write_text('version = 1\n', encoding="utf-8")
        target = self.context / "Dockerfile"
        target.write_text('FROM runtime\nWORKDIR /app\nEXPOSE 8080\n', encoding="utf-8")
        with patch.object(cli, "_required_graalpy", return_value=SPEC), patch.object(cli, "_find_uv", return_value=None):
            cli._add_docker_python_dependencies(self.project, self.context, target, static_native=False)
        self.assertIn('COPY --from=ghcr.io/astral-sh/uv:0.13.6', target.read_text(encoding="utf-8"))
        config = json.loads((self.context / "python-dependencies/builder/dependencies.json").read_text())
        self.assertTrue(config["uv"])

    def test_projects_with_only_test_dependencies_do_not_add_a_runtime(self):
        (self.project / "requirements-test.txt").write_text('pytest\n', encoding="utf-8")
        target = self.context / "Dockerfile"
        target.write_text('FROM runtime\n', encoding="utf-8")
        cli._add_docker_python_dependencies(self.project, self.context, target, static_native=False)
        self.assertEqual('FROM runtime\n', target.read_text())

    def test_static_python_dependencies_fail_with_an_actionable_error(self):
        (self.project / "requirements.txt").write_text('idna\n', encoding="utf-8")
        with self.assertRaisesRegex(RuntimeError, "omit --static"):
            cli._add_docker_python_dependencies(self.project, self.context, self.context / "Dockerfile", static_native=True)

    def test_installer_uses_graalpy_pip_and_excludes_test_requirements(self):
        (self.project / "requirements.txt").write_text('idna\n', encoding="utf-8")
        with self.installer_patches() as run:
            python_packages.install(self.project, ["packaging==25.0"], uv=False)
        args = run.call_args.args[0]
        self.assertEqual([str(python_packages._venv_python(self.root / "venv")), "-m", "pip", "install"], args[:4])
        self.assertIn("requirements.txt", args)
        self.assertIn("packaging==25.0", args)
        self.assertNotIn("requirements-test.txt", args)
        self.assertEqual(self.project, run.call_args.kwargs["cwd"])

    def test_installer_uses_locked_uv_with_graalpy_and_no_development_groups(self):
        with self.installer_patches() as run:
            python_packages.install(self.project, ["idna"], uv=True)
        command = run.call_args.args[0]
        for argument in ("--locked", "--no-dev", "--no-default-groups", "--no-editable", "--no-install-project"):
            self.assertIn(argument, command)
        self.assertEqual(["--python", str(python_packages._venv_python(self.root / "venv"))], command[-2:])
        self.assertEqual(str(self.root / "venv"), run.call_args.kwargs["env"]["UV_PROJECT_ENVIRONMENT"])
        self.assertEqual("never", run.call_args.kwargs["env"]["UV_PYTHON_DOWNLOADS"])

    def test_windows_venv_python_resolves_python_or_graalpy_executable(self):
        for name in ("python.exe", "graalpy.exe"):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temporary:
                venv = Path(temporary)
                scripts = venv / "Scripts"
                scripts.mkdir()
                executable = scripts / name
                executable.touch()
                self.assertEqual(executable, python_packages._venv_python(venv))

    def test_installer_failure_is_not_ignored(self):
        with self.installer_patches() as run:
            run.side_effect = subprocess.CalledProcessError(1, "pip")
            with self.assertRaises(subprocess.CalledProcessError):
                python_packages.install(self.project, ["idna"], uv=False)

    def test_uv_cannot_replace_the_graalpy_interpreter(self):
        with self.installer_patches(), patch.object(cli, "_virtualenv_is_graalpy", return_value=False):
            with self.assertRaisesRegex(RuntimeError, "replaced GraalPy"):
                python_packages.install(self.project, ["idna"], uv=True)

    def test_provision_reuses_the_matching_interpreter(self):
        installation = cli._GraalPyInstallation(self.root / "graalpy", self.root, None, "GraalPy")
        with self.installer_patches(), patch.object(cli, "_find_graalpy", return_value=installation):
            self.assertEqual(installation, python_packages.provision())
            cli._download_and_install_graalpy.assert_not_called()

    @unittest.skipIf(os.name == "nt", "ldd and Linux shared-library paths are Linux-specific")
    def test_runtime_libraries_keep_the_base_images_glibc(self):
        library = self.root / "libstdc++.so.6"
        library.write_text("C++ runtime", encoding="utf-8")
        output = f'\tlibstdc++.so.6 => {library} (0x123)\n\tlibc.so.6 => /lib/libc.so.6 (0x456)\n'
        with patch.object(cli, "_data_home", return_value=self.root), \
                patch.object(python_packages.subprocess, "check_output", return_value=output), \
                patch.object(python_packages, "cli", cli):
            python_packages._copy_runtime_libraries(self.root / "graalpy")
        self.assertEqual("C++ runtime", (self.root / "lib/libstdc++.so.6").read_text())
        self.assertFalse((self.root / "lib/libc.so.6").exists())

    @contextmanager
    def installer_patches(self):
        with ExitStack() as stack:
            stack.enter_context(patch.object(python_packages, "cli", cli))
            stack.enter_context(patch.object(python_packages, "_copy_runtime_libraries"))
            stack.enter_context(patch.object(cli, "_required_graalpy", return_value=SPEC))
            stack.enter_context(patch.object(cli, "_find_graalpy", return_value=None))
            installation = cli._GraalPyInstallation(self.root / "graalpy", self.root, None, "GraalPy")
            stack.enter_context(patch.object(cli, "_download_and_install_graalpy", return_value=installation))
            stack.enter_context(patch.object(cli, "_data_home", return_value=self.root))
            stack.enter_context(patch.object(cli, "_virtualenv_is_graalpy", return_value=True))
            run = stack.enter_context(patch.object(python_packages.subprocess, "run"))

            def create_fake_venv(command, **kwargs):
                if command[1:3] == ["-m", "venv"]:
                    executable = Path(command[-1]) / "Scripts" / "python.exe" if os.name == "nt" else Path(command[-1]) / "bin" / "python"
                    executable.parent.mkdir(parents=True, exist_ok=True)
                    executable.touch()

            run.side_effect = create_fake_venv
            yield run


@unittest.skipUnless(os.environ.get("PYRONAUT_DOCKER_PYTHON_E2E") == "true",
                     "Set PYRONAUT_DOCKER_PYTHON_E2E=true to build and run Python dependency images")
class DockerPythonE2ETest(unittest.TestCase):
    def test_pip_and_uv_packages_are_importable_in_distroless_images(self):
        for installer in ("pip", "uv"):
            with self.subTest(installer=installer), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary).resolve()
                project = root / "app"
                project.mkdir()
                pyproject = '[project]\nname = "demo"\nversion = "0.1.0"\nrequires-python = ">=3.13"\n'
                if installer == "uv":
                    pyproject += 'dependencies = ["idna==3.10", "xxhash==3.6.0"]\n[dependency-groups]\ndev = ["pytest"]\n'
                (project / "pyproject.toml").write_text(pyproject, encoding="utf-8")
                if installer == "pip":
                    (project / "requirements.txt").write_text('idna==3.10\nxxhash==3.6.0\n', encoding="utf-8")
                else:
                    subprocess.run(["uv", "lock", "--project", str(project), "--python", sys.executable], check=True)
                context = root / "context"
                context.mkdir()
                dockerfile = context / "Dockerfile"
                dockerfile.write_text('FROM gcr.io/distroless/base\nWORKDIR /app\nEXPOSE 8080\n', encoding="utf-8")
                with patch.object(cli, "_required_graalpy", return_value=SPEC):
                    cli._add_docker_python_dependencies(project, context, dockerfile, static_native=False)
                image = f"pyronaut-python-dependencies-test:{uuid.uuid4().hex}"
                try:
                    subprocess.run(["docker", "build", "-t", image, str(context)], check=True, timeout=1200)
                    result = subprocess.run([
                        "docker", "run", "--rm", "--entrypoint", "/opt/pyronaut/python/venv/bin/python", image,
                        "-c", "import idna, importlib.util, sys, xxhash; assert sys.implementation.name == 'graalpy'; "
                        "assert xxhash.xxh64(b'').hexdigest() == 'ef46db3751d8e999'; "
                        "assert importlib.util.find_spec('pytest') is None; print(idna.encode('bücher.example').decode())",
                    ], capture_output=True, text=True, timeout=120)
                    self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                    self.assertEqual("xn--bcher-kva.example", result.stdout.strip())
                finally:
                    subprocess.run(["docker", "image", "rm", image], check=False, capture_output=True)


# Stands in for the pyronaut-run launcher: an HTTP server that writes a first-run marker at startup, as
# applications do, and, when config/hang-on-stop exists, a shutdown hook that never returns
_AOT_STAND_IN_SERVER = r"""
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

public class Server {
    public static void main(String[] args) throws Exception {
        if (java.util.List.of(args).contains("--print-args")) {
            System.out.println("args=" + String.join(" ", args));
            return;
        }
        Files.writeString(Path.of("/app/first-run"), "started");
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", 8080), 0);
        server.createContext("/", exchange -> {
            byte[] body = "ok".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        boolean hang = Files.exists(Path.of("/app/config/hang-on-stop"));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            while (hang) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ignored) {
                }
            }
            server.stop(0);
        }));
        System.out.println("Startup completed");
    }
}
"""


@unittest.skipUnless(os.environ.get("PYRONAUT_DOCKER_JVM_E2E") == "true",
                     "Set PYRONAUT_DOCKER_JVM_E2E=true to build and run docker-jvm images with an AOT cache")
class DockerJvmAotE2ETest(unittest.TestCase):
    """Builds the generated docker-jvm Dockerfile on the default JDK 25 base image (#528)."""

    def _context(self, root: Path, *, hang_on_stop: bool) -> Path:
        context = root / ("hang" if hang_on_stop else "train")
        tool = context / "app/__pyronaut__/tools/pyronaut-run"
        for directory in ("app/config", "app/__pyronaut__/classes", "app/__pyronaut__/tools/shared", "app/__pyronaut__/tools/pyronaut-run/bin"):
            (context / directory).mkdir(parents=True, exist_ok=True)
            (context / directory / ".keep").write_text("", encoding="utf-8")
        if hang_on_stop:
            (context / "app/config/hang-on-stop").write_text("", encoding="utf-8")
        sources = root / "server"
        sources.mkdir(exist_ok=True)
        (sources / "Server.java").write_text(_AOT_STAND_IN_SERVER, encoding="utf-8")
        javac = shutil.which("javac")
        jar = shutil.which("jar")
        if javac is None or jar is None:
            self.skipTest("needs a JDK on PATH to compile the stand-in launcher")
        subprocess.run([javac, "--release", "21", "-d", str(sources / "classes"), str(sources / "Server.java")], check=True)
        (tool / "lib").mkdir(exist_ok=True)
        subprocess.run([jar, "--create", "--file", str(tool / "lib/server.jar"), "-C", str(sources / "classes"), "."], check=True)
        launcher = tool / "bin/pyronaut-run"
        launcher.write_text('#!/bin/sh\nexec java -cp /app/__pyronaut__/tools/pyronaut-run/lib/server.jar Server "$@"\n',
                            encoding="utf-8", newline="\n")
        launcher.chmod(0o755)
        cli._write_jvm_dockerfile(target=context / "Dockerfile", base_image=cli._DEFAULT_DOCKER_JVM_BASE_IMAGE,
                                  runner_name="pyronaut-run", runtime_copies=[])
        return context

    def _build(self, context: Path) -> tuple[str, str]:
        image = f"pyronaut-docker-jvm-aot-test:{uuid.uuid4().hex}"
        self.addCleanup(subprocess.run, ["docker", "image", "rm", "-f", image], check=False, capture_output=True)
        build = subprocess.run(["docker", "build", "-t", image, str(context)], capture_output=True, text=True, timeout=1200)
        self.assertEqual(0, build.returncode, build.stdout + build.stderr)
        return image, build.stdout + build.stderr

    def _run(self, image: str, *args: str, env: dict[str, str] | None = None, entrypoint: str | None = None):
        command = ["docker", "run", "--rm"]
        for name, value in (env or {}).items():
            command += ["-e", f"{name}={value}"]
        if entrypoint:
            command += ["--entrypoint", entrypoint]
        return subprocess.run([*command, image, *args], capture_output=True, text=True, timeout=300)

    def test_the_image_starts_from_the_cache_its_build_trained(self):
        with tempfile.TemporaryDirectory() as temporary:
            image, log = self._build(self._context(Path(temporary), hang_on_stop=False))
        self.assertIn("Pyronaut: created the JVM AOT cache of the image", log)
        # AOTMode=on refuses to start without a usable cache
        started = self._run(image, "--print-args", env={"JDK_JAVA_OPTIONS": "-XX:AOTMode=on"})
        self.assertEqual(0, started.returncode, started.stdout + started.stderr)
        self.assertIn("args=--project-dir /app --print-args", started.stdout)
        # what the application wrote while training stayed in the training stage
        image_files = self._run(image, "-c", "test -f /app/__pyronaut__/aot/app.aot && test ! -e /app/first-run",
                                entrypoint="/bin/sh")
        self.assertEqual(0, image_files.returncode, image_files.stdout + image_files.stderr)

    def test_a_training_run_that_does_not_stop_leaves_an_image_that_starts_without_a_cache(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(cli, "_DOCKER_AOT_STOP_SECONDS", 5):
            image, log = self._build(self._context(Path(temporary), hang_on_stop=True))
        self.assertIn("did not stop within 5s", log)
        image_files = self._run(image, "-c", "test -d /app/__pyronaut__/aot && test ! -e /app/__pyronaut__/aot/app.aot",
                                entrypoint="/bin/sh")
        self.assertEqual(0, image_files.returncode, image_files.stdout + image_files.stderr)
        started = self._run(image, "--print-args")
        self.assertEqual(0, started.returncode, started.stdout + started.stderr)
        self.assertIn("args=--project-dir /app --print-args", started.stdout)
        # the check the other test makes: without a cache, AOTMode=on does not start
        refused = self._run(image, "--print-args", env={"JDK_JAVA_OPTIONS": "-XX:AOTMode=on"})
        self.assertNotEqual(0, refused.returncode, refused.stdout + refused.stderr)
