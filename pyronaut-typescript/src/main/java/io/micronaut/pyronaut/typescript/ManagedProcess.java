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

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Manages a child {@link Process} lifecycle without leaking JVM shutdown hooks or leaving orphaned descendant processes.
 */
final class ManagedProcess {

    private static final long GRACEFUL_STOP_SECONDS = 5;
    private static final long FORCE_STOP_SECONDS = 2;

    private final Process process;
    private final Thread shutdownHook;
    private boolean hookRegistered;

    private ManagedProcess(Process process, String hookName) {
        this.process = process;
        this.shutdownHook = new Thread(() -> terminateProcessTree(process), hookName);
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            this.hookRegistered = true;
        } catch (IllegalStateException _) {
            terminateProcessTree(process);
        }
    }

    static ManagedProcess start(ProcessBuilder builder, String hookName) throws IOException {
        return new ManagedProcess(builder.start(), hookName);
    }

    Process process() {
        return process;
    }

    int waitFor() throws InterruptedException {
        try {
            return process.waitFor();
        } finally {
            unregisterHook();
        }
    }

    boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        boolean ended = process.waitFor(timeout, unit);
        if (ended) {
            // a process that ended is stopped by no one: a relaunch would otherwise keep a hook for each child
            unregisterHook();
        }
        return ended;
    }

    int exitValue() {
        return process.exitValue();
    }

    void stop() {
        try {
            terminateProcessTree(process);
        } finally {
            unregisterHook();
        }
    }

    private void unregisterHook() {
        if (!hookRegistered) {
            return;
        }
        hookRegistered = false;
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException _) {
            // Shutdown already in progress.
        }
    }

    private static void terminateProcessTree(Process process) {
        // The descendants are taken before anything is asked to stop: one whose parent ends is given another parent,
        // and is then no descendant of the process any more. Each is waited for and killed on its own, so that one
        // that takes no notice of being asked does not outlive a parent that stopped.
        List<ProcessHandle> descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GRACEFUL_STOP_SECONDS);
            boolean ended = process.waitFor(GRACEFUL_STOP_SECONDS, TimeUnit.SECONDS);
            for (ProcessHandle descendant : descendants) {
                awaitExit(descendant, deadline - System.nanoTime());
            }
            if (!ended) {
                // and what it started since
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            List<ProcessHandle> killed = descendants.stream().filter(ProcessHandle::isAlive).toList();
            killed.forEach(ProcessHandle::destroyForcibly);
            // and what was killed is waited for, as briefly, so that a restart finds it gone
            long killedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(FORCE_STOP_SECONDS);
            if (!ended) {
                process.waitFor(FORCE_STOP_SECONDS, TimeUnit.SECONDS);
            }
            for (ProcessHandle descendant : killed) {
                awaitExit(descendant, killedBy - System.nanoTime());
            }
        } catch (InterruptedException _) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            descendants.forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitExit(ProcessHandle handle, long nanos) throws InterruptedException {
        if (nanos <= 0 || !handle.isAlive()) {
            return;
        }
        try {
            handle.onExit().get(nanos, TimeUnit.NANOSECONDS);
        } catch (ExecutionException | TimeoutException _) {
            // still running: it is killed
        }
    }
}
