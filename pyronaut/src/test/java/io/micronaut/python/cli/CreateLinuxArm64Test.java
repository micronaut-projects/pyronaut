package io.micronaut.python.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CreateLinuxArm64Test {

    @Test
    void createReachesLaunchSdkOnLinuxArm64(@TempDir Path directory) throws Exception {
        // https://github.com/micronaut-projects/pyronaut/issues/520
        String script = """
            from pathlib import Path
            from unittest.mock import Mock, patch
            import os

            from pyronaut_cli_v2 import cli

            version = "5.2.6"
            sdkman = Path.cwd() / "sdkman"
            executable = sdkman / "candidates" / "micronaut" / version / "bin" / "mn"
            executable.parent.mkdir(parents=True)
            executable.touch()
            runner = Mock(return_value=cli.SUCCESS)

            with (
                patch.dict(os.environ, {"SDKMAN_DIR": str(sdkman)}),
                patch.object(cli.platform, "machine", return_value="aarch64"),
                patch.object(cli, "_micronaut_platform_version", return_value=version),
                patch.object(cli, "_valid_micronaut_launch", side_effect=lambda path, _: path == executable),
                patch.object(cli, "_align_created_core_version"),
            ):
                result = cli.run(["create", "arm-demo"], runner_with_env=runner, platform_name="linux")
            if result == cli.SUCCESS:
                runner.assert_called_once()
            raise SystemExit(result)
            """;

        Path log = directory.resolve("create.log");
        ProcessBuilder command = new ProcessBuilder("python3", "-c", script)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
        command.environment().put("PYTHONPATH", Path.of("src/main/python").toAbsolutePath().toString());

        Process process = command.start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "The create command did not finish");
            assertEquals(0, process.exitValue(), Files.readString(log));
        } finally {
            process.destroyForcibly();
        }
    }
}
