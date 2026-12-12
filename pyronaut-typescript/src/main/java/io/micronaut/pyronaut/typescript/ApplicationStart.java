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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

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
        long start = System.nanoTime();
        long limitNanos = Math.max(0L, timeout.toNanos());
        LogScan scan = new LogScan(log);
        while (System.nanoTime() - start < limitNanos) {
            if (!application.isAlive()) {
                return Optional.of("it ended with the exit status " + application.exitValue());
            }
            if (scan.found(MAIN_FAILED)) {
                return Optional.of("its main method failed");
            }
            if (isListening(port)) {
                return Optional.empty();
            }
            Thread.sleep(POLL_MILLIS);
        }
        return Optional.of("it did not listen on port " + port + " within " + timeout.toSeconds() + " s");
    }

    static boolean isListening(int port) {
        Set<InetAddress> addresses = new LinkedHashSet<>();
        try {
            for (InetAddress address : InetAddress.getAllByName("localhost")) {
                addresses.add(address);
            }
        } catch (UnknownHostException ignored) {
            // Fall through to explicit IPv4/IPv6 loopback probes.
        }
        for (String loopback : new String[] {"127.0.0.1", "::1"}) {
            try {
                addresses.add(InetAddress.getByName(loopback));
            } catch (UnknownHostException ignored) {
                // IPv4 or IPv6 stack unavailable on this host.
            }
        }
        for (InetAddress address : addresses) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, port), CONNECT_MILLIS);
                return true;
            } catch (IOException ignored) {
                // Try the remaining loopback family.
            }
        }
        return false;
    }

    /**
     * Reads what was added to a file since it was last read in bounded chunks, keeping trailing UTF-8 bytes and tail
     * characters so lines or multi-byte characters split across reads are still detected without loading huge logs
     * into memory or failing on log truncation.
     */
    private static final class LogScan {
        private static final int CHUNK_BYTES = 65_536;
        private final Path file;
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private final byte[] pending = new byte[4];
        private int pendingLength;
        private long read;
        private String tail = "";

        LogScan(Path file) {
            this.file = file;
        }

        boolean found(String text) {
            if (text.isEmpty()) {
                return true;
            }
            try {
                if (!Files.isRegularFile(file)) {
                    return false;
                }
                try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
                    long length = in.length();
                    if (length < read) {
                        read = 0;
                        pendingLength = 0;
                        tail = "";
                        decoder.reset();
                    }
                    if (length <= read) {
                        return false;
                    }
                    in.seek(read);
                    byte[] buffer = new byte[CHUNK_BYTES + pending.length];
                    while (read < length) {
                        System.arraycopy(pending, 0, buffer, 0, pendingLength);
                        int maxRead = (int) Math.min(CHUNK_BYTES, length - read);
                        int n = in.read(buffer, pendingLength, maxRead);
                        if (n <= 0) {
                            break;
                        }
                        read += n;
                        int total = pendingLength + n;
                        ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, total);
                        CharBuffer chars = CharBuffer.allocate(total);
                        decoder.decode(bytes, chars, false);
                        pendingLength = bytes.remaining();
                        if (pendingLength > 0) {
                            bytes.get(pending, 0, pendingLength);
                        }
                        chars.flip();
                        String scanned = tail + chars;
                        if (scanned.contains(text)) {
                            return true;
                        }
                        tail = scanned.substring(Math.max(0, scanned.length() - text.length()));
                    }
                }
                return false;
            } catch (IOException e) {
                // the file is read again on the next poll
                return false;
            }
        }
    }
}
