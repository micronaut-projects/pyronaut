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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An application that fails to start is known not to have started once its process ended or its {@code main} method
 * failed, not only once the time it may take is over.
 */
@DisabledOnOs(OS.WINDOWS)
@Timeout(30)
class ApplicationStartTest {

    private static final Duration LONG = Duration.ofSeconds(60);

    @Test
    void anApplicationThatListensHasStarted(@TempDir Path directory) throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            Process application = start(directory, "sleep 30");
            try {
                assertEquals(Optional.empty(), ApplicationStart.await(application, server.getLocalPort(), directory.resolve("log"), LONG));
            } finally {
                application.destroy();
            }
        }
    }

    @Test
    void anApplicationWhoseMainMethodFailedHasNotStartedThoughItsProcessRuns(@TempDir Path directory) throws Exception {
        // as a JVM whose main method threw while threads that are not daemons go on
        Process application = start(directory, "printf 'starting\\nException in thread \"main\" java.lang.IllegalStateException\\n'; sleep 30");
        try {
            assertEquals(Optional.of("its main method failed"), ApplicationStart.await(application, freePort(), directory.resolve("log"), LONG));
        } finally {
            application.destroy();
        }
    }

    @Test
    void anApplicationWhoseProcessEndedHasNotStarted(@TempDir Path directory) throws Exception {
        Process application = start(directory, "exit 3");
        application.waitFor();
        assertEquals(Optional.of("it ended with the exit status 3"), ApplicationStart.await(application, freePort(), directory.resolve("log"), LONG));
    }

    @Test
    void anApplicationThatDoesNotListenInTimeHasNotStarted(@TempDir Path directory) throws Exception {
        Process application = start(directory, "sleep 30");
        try {
            int port = freePort();
            assertEquals(Optional.of("it did not listen on port " + port + " within 1 s"),
                ApplicationStart.await(application, port, directory.resolve("log"), Duration.ofSeconds(1)));
        } finally {
            application.destroy();
        }
    }

    private static Process start(Path directory, String script) throws IOException {
        return new ProcessBuilder("sh", "-c", script)
            .redirectErrorStream(true)
            .redirectOutput(directory.resolve("log").toFile())
            .start();
    }

    private static int freePort() throws IOException {
        try (ServerSocket free = new ServerSocket(0)) {
            return free.getLocalPort();
        }
    }
}
