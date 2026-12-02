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
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/**
 * Waits for an application that was started in a process of its own, with what it logs written to a file, to listen
 * on its port. It has not started where its process ended, or where its {@code main} method failed: a JVM whose
 * {@code main} method threw goes on running while threads that are not daemons do, as those of the event loops of a
 * context that is left as its failed start left it, and the application then never listens.
 */
final class ApplicationStart {

    /**
     * What a JVM writes where its {@code main} method throws.
     */
    static final String MAIN_FAILED = "Exception in thread \"main\"";

    private static final long POLL_MILLIS = 100;
    private static final int CONNECT_MILLIS = 200;

    private ApplicationStart() {
    }

    /**
     * @param application the process of the application
     * @param port the port it listens on once it started
     * @param log the file the process writes what it logs to
     * @param timeout how long it may take
     * @return why it did not start, and nothing where it listens
     * @throws InterruptedException if the thread is interrupted while it waits
     */
    static Optional<String> await(Process application, int port, Path log, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        LogScan scan = new LogScan(log);
        while (System.nanoTime() < deadline) {
            if (!application.isAlive()) {
                return Optional.of("it ended with the exit status " + application.exitValue());
            }
            if (scan.found(MAIN_FAILED)) {
                return Optional.of("its main method failed");
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("localhost", port), CONNECT_MILLIS);
                return Optional.empty();
            } catch (IOException e) {
                Thread.sleep(POLL_MILLIS);
            }
        }
        return Optional.of("it did not listen on port " + port + " within " + timeout.toSeconds() + " s");
    }

    /**
     * Reads what was added to a file since it was last read, and keeps the end of what it read before, so that a line
     * that was written in two parts is found all the same.
     */
    private static final class LogScan {
        private final Path file;
        private long read;
        private String tail = "";

        LogScan(Path file) {
            this.file = file;
        }

        boolean found(String text) {
            try {
                if (!Files.isRegularFile(file) || Files.size(file) <= read) {
                    return false;
                }
                byte[] added;
                try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
                    in.seek(read);
                    added = new byte[(int) Math.min(Integer.MAX_VALUE, in.length() - read)];
                    in.readFully(added);
                }
                read += added.length;
                String scanned = tail + new String(added, StandardCharsets.UTF_8);
                tail = scanned.substring(Math.max(0, scanned.length() - text.length()));
                return scanned.contains(text);
            } catch (IOException e) {
                // the file is read again on the next poll
                return false;
            }
        }
    }
}
