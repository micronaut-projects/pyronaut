import io
import os
import tempfile
import unittest
from contextlib import redirect_stderr
from pathlib import Path
from unittest.mock import Mock, patch

from pyronaut_cli_v2 import cli


class CreateLinuxArm64Test(unittest.TestCase):
    def test_create_reaches_launch_sdk_on_linux_arm64(self):
        # https://github.com/micronaut-projects/pyronaut/issues/520
        version = "5.2.6"
        runner = Mock(return_value=cli.SUCCESS)
        stderr = io.StringIO()
        with tempfile.TemporaryDirectory() as directory:
            sdkman = Path(directory)
            executable = sdkman / "candidates" / "micronaut" / version / "bin" / "mn"
            executable.parent.mkdir(parents=True)
            executable.touch()
            with (
                patch.dict(os.environ, {"SDKMAN_DIR": str(sdkman)}),
                patch.object(cli.platform, "machine", return_value="aarch64"),
                patch.object(cli, "_micronaut_platform_version", return_value=version),
                patch.object(cli, "_valid_micronaut_launch", side_effect=lambda path, _: path == executable),
                patch.object(cli, "_align_created_core_version"),
                redirect_stderr(stderr),
            ):
                result = cli.run(["create", "arm-demo"], runner_with_env=runner, platform_name="linux")

        self.assertEqual(result, cli.SUCCESS, stderr.getvalue())
        runner.assert_called_once()
