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
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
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
    void theEndOfALogIsReadFromItsLastBytesWhateverItHolds(@TempDir Path directory) throws Exception {
        Path log = directory.resolve("log");
        StringBuilder large = new StringBuilder();
        for (int line = 0; line < 20_000; line++) {
            large.append("line ").append(line).append('\n');
        }
        Files.writeString(log, large, StandardCharsets.UTF_8);
        // bytes that are no UTF-8 in what is read
        Files.write(log, new byte[] {(byte) 0xC3, (byte) 0x28, '\n'}, StandardOpenOption.APPEND);
        Files.writeString(log, "failed\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        List<String> tail = ApplicationStart.tail(log, 3);
        assertEquals(3, tail.size(), tail::toString);
        assertEquals("line 19999", tail.get(0));
        assertEquals("\uFFFD(", tail.get(1));
        assertEquals("failed", tail.get(2));
        // a short log is all of it, and one that is not there says so
        Files.writeString(log, "one\ntwo\n");
        assertEquals(List.of("one", "two"), ApplicationStart.tail(log, 30));
        assertEquals(1, ApplicationStart.tail(directory.resolve("missing"), 30).size());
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

    @Test
    void handlesLoopbackIpv4AndLargeOrTruncatedUtf8Logs(@TempDir Path directory) throws Exception {
        try (ServerSocket ipv4 = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Process application = start(directory, "sleep 30");
            try {
                assertEquals(Optional.empty(), ApplicationStart.await(application, ipv4.getLocalPort(), directory.resolve("log-v4"), LONG));
            } finally {
                application.destroy();
            }
        }

        // Write a >70 KB UTF-8 prefix so LogScan advances `read`, then truncate and emit split UTF-8 + MAIN_FAILED.
        Path log = directory.resolve("log-utf8");
        Files.writeString(log, "a".repeat(70_000) + "\u00e9", StandardCharsets.UTF_8);
        Process truncating = new ProcessBuilder("sh", "-c",
            "sleep 0.25; : > '" + log + "'; printf 'start \\303' >> '" + log
                + "'; sleep 0.05; printf '\\251\\n" + ApplicationStart.MAIN_FAILED + "\\n' >> '" + log + "'; sleep 30")
            .start();
        try {
            assertEquals(Optional.of("its main method failed"), ApplicationStart.await(truncating, freePort(), log, Duration.ofSeconds(5)));
        } finally {
            truncating.destroy();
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
