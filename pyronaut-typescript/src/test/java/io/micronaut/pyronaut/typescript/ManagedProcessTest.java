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
package io.micronaut.pyronaut.typescript;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A process the command starts, which it stops with what it started, and which does not outlive the command.
 */
class ManagedProcessTest {

    @Test
    void aProcessThatEndsIsWaitedForAndStoppingItAfterIsNothing() throws IOException, InterruptedException {
        assumeFalse(windows(), "the process is a shell");
        ManagedProcess ended = ManagedProcess.start(new ProcessBuilder("sh", "-c", "exit 3"), "ended");
        assertTrue(ended.waitFor(10, TimeUnit.SECONDS));
        assertEquals(3, ended.exitValue());
        ended.stop();
        assertEquals(3, ended.waitFor());
    }

    @Test
    void aProcessThatDoesNotStopWhenAskedIsKilledWithWhatItStarted() throws IOException, InterruptedException {
        assumeFalse(windows(), "the process is a shell");
        // a shell that takes no notice of being asked to stop, and starts a process after another
        ManagedProcess stubborn = ManagedProcess.start(new ProcessBuilder("sh", "-c", "trap '' TERM; while true; do sleep 1; done"), "stubborn");
        assertFalse(stubborn.waitFor(200, TimeUnit.MILLISECONDS));

        stubborn.stop();
        assertFalse(stubborn.process().isAlive());
    }

    @Test
    void whatTheProcessStartedIsKilledWhereItTakesNoNoticeAndTheProcessStopped(@TempDir Path directory) throws IOException, InterruptedException {
        assumeFalse(windows(), "the process is a shell");
        // a shell that stops when asked, having started one that does not
        Path pid = directory.resolve("pid");
        ManagedProcess parent = ManagedProcess.start(new ProcessBuilder("sh", "-c",
            "sh -c \"trap '' TERM; while true; do sleep 1; done\" & echo $! > '" + pid + "'; wait"), "parent");
        long waited = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.isRegularFile(pid) || Files.readString(pid).isBlank()) {
            assertTrue(System.nanoTime() < waited, "the shell started nothing");
            Thread.sleep(20);
        }
        ProcessHandle child = ProcessHandle.of(Long.parseLong(Files.readString(pid).trim())).orElseThrow();
        assertTrue(child.isAlive());

        parent.stop();
        assertFalse(parent.process().isAlive());
        assertFalse(child.isAlive());
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
