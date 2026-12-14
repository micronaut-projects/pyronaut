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
package io.micronaut.pyronaut.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledOnOs({OS.LINUX, OS.MAC})
final class DevHangupTest {
    @Test
    void stopsDelegatedChildOnHangup(@TempDir Path workDir) throws Exception {
        // https://github.com/micronaut-projects/pyronaut/issues/515
        // Exercise the CLI's signal handling with a lightweight stand-in for the dev launcher.
        Path child = workDir.resolve("child.py");
        Files.writeString(child, """
            import fcntl
            import time
            from pathlib import Path

            with open("child.lock", "w") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                Path("ready").touch()
                deadline = time.monotonic() + 35
                while not Path("stop").exists() and time.monotonic() < deadline:
                    time.sleep(0.05)
            """);
        Path output = workDir.resolve("output.log");
        ProcessBuilder builder = new ProcessBuilder("python3", "-c", """
            import fcntl
            import signal
            import subprocess
            import sys
            import time
            from pathlib import Path

            launcher = '''
            import sys
            from pyronaut_cli_v2 import cli

            cli._export_pyronaut_home = lambda: None
            cli.run = lambda argv: cli._run_subprocess([sys.executable, "child.py"])
            cli.main()
            '''
            cli_process = subprocess.Popen([sys.executable, "-c", launcher, "dev"])
            try:
                deadline = time.monotonic() + 10
                while not Path("ready").exists():
                    if cli_process.poll() is not None or time.monotonic() >= deadline:
                        raise AssertionError("The dev child did not start")
                    time.sleep(0.05)
                cli_process.send_signal(signal.SIGHUP)
                cli_process.wait(timeout=20)
                with open("child.lock") as lock:
                    try:
                        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    except BlockingIOError:
                        raise AssertionError("The dev child was still running after the CLI exited on SIGHUP") from None
            finally:
                Path("stop").touch()
                if cli_process.poll() is None:
                    cli_process.kill()
                    cli_process.wait()
            """).directory(workDir.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().put("PYTHONPATH", Path.of("src/main/python").toAbsolutePath().toString());

        Process verifier = builder.start();
        try {
            assertTrue(verifier.waitFor(35, TimeUnit.SECONDS), "The signal test timed out");
            assertEquals(0, verifier.exitValue(), Files.readString(output));
        } finally {
            Files.writeString(workDir.resolve("stop"), "");
            if (verifier.isAlive()) {
                verifier.destroyForcibly().waitFor();
            }
        }
    }
}
