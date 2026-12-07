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
import java.util.concurrent.TimeUnit;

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
        } catch (IllegalStateException ignored) {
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

    void stop() throws InterruptedException {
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
        } catch (IllegalStateException ignored) {
            // Shutdown already in progress.
        }
    }

    private static void terminateProcessTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(GRACEFUL_STOP_SECONDS, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(FORCE_STOP_SECONDS, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
