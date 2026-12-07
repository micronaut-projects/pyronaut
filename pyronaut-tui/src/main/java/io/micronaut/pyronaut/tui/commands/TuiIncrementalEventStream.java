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
package io.micronaut.pyronaut.tui.commands;

import io.micronaut.python.cli.ui.UiController;
import io.micronaut.python.cli.ui.UiModel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tails {@code events.ndjson} with positioned {@link FileChannel} reads and updates the TUI test tree live.
 */
final class TuiIncrementalEventStream implements AutoCloseable {

    private static final int READ_CHUNK_SIZE = 16 * 1024;
    private static final String TEST_ID = "testId";

    private final Path eventsFile;
    private final AtomicBoolean shuttingDown;
    private final AtomicBoolean running = new AtomicBoolean();
    private final IncrementalTestTracker tracker;
    private final ByteArrayOutputStream lineBytes = new ByteArrayOutputStream(512);
    private Thread thread;
    private long offset;

    TuiIncrementalEventStream(Path eventsFile, AtomicBoolean shuttingDown, UiController controller) {
        this.eventsFile = eventsFile;
        this.shuttingDown = shuttingDown;
        this.tracker = new IncrementalTestTracker(controller);
    }

    void start() {
        tracker.reset();
        offset = 0;
        lineBytes.reset();
        running.set(true);
        thread = Thread.ofVirtual().name("pyronaut-tui-test-events").unstarted(this::runLoop);
        thread.start();
    }

    @Override
    public void close() {
        running.set(false);
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void runLoop() {
        while (running.get() && !shuttingDown.get()) {
            try {
                drainNewLines();
                Thread.sleep(80);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception ignored) {
                // the live tree is a view only: an event that cannot be read leaves it as it is, and the next pass reads on
            }
        }
        try {
            drainNewLines();
        } catch (Exception ignored) {
            // the stream is closing: what cannot be read is left out of the live tree
        }
    }

    private void drainNewLines() throws IOException {
        if (!Files.isRegularFile(eventsFile)) {
            return;
        }
        try (FileChannel channel = FileChannel.open(eventsFile, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size < offset) {
                offset = 0;
                lineBytes.reset();
                tracker.reset();
            }
            if (size == offset) {
                return;
            }
            channel.position(offset);
            ByteBuffer buffer = ByteBuffer.allocate(READ_CHUNK_SIZE);
            while (channel.position() < size) {
                buffer.clear();
                int read = channel.read(buffer);
                if (read <= 0) {
                    break;
                }
                offset += read;
                buffer.flip();
                acceptBytes(buffer.array(), read);
            }
        }
    }

    // Collects bytes into lines, a line ending at a line feed and without its carriage return, and hands each line
    // that is not blank to the tracker
    private void acceptBytes(byte[] chunk, int length) {
        for (int i = 0; i < length; i++) {
            byte value = chunk[i];
            if (value == '\n') {
                String line = lineBytes.toString(StandardCharsets.UTF_8).trim();
                lineBytes.reset();
                if (!line.isEmpty()) {
                    tracker.accept(line);
                }
            } else if (value != '\r') {
                lineBytes.write(value);
            }
        }
    }

    private static final class IncrementalTestTracker {
        private final UiController controller;
        private final Map<String, Integer> classNodeIds = new LinkedHashMap<>();
        private final Map<String, Integer> methodNodeIds = new LinkedHashMap<>();
        private final Map<String, UiModel.Status> methodStatuses = new LinkedHashMap<>();
        private int nextNodeId = 1;
        private String activeRunId;
        private long lastSeq;

        private IncrementalTestTracker(UiController controller) {
            this.controller = controller;
        }

        private void reset() {
            classNodeIds.clear();
            methodNodeIds.clear();
            methodStatuses.clear();
            nextNodeId = 1;
            activeRunId = null;
            lastSeq = 0;
            controller.startTesting();
            controller.resetTestTree();
            controller.updateTestSummary(0, 0, 0, 0, 0);
        }

        private void accept(String line) {
            Map<String, Object> event = TuiJsonCodec.parseObject(line);
            String eventType = TuiJsonCodec.jsonString(event, "eventType");
            if (eventType == null) {
                return;
            }
            String runId = TuiJsonCodec.jsonString(event, "runId");
            long seq = TuiJsonCodec.jsonLong(event, "seq", 0L);
            if ("session_started".equals(eventType)) {
                if (activeRunId != null && runId != null && !activeRunId.equals(runId)) {
                    // A new pyronaut-test session superseded the tracked one: start over
                    // instead of ignoring every event of the new run.
                    reset();
                }
                if (activeRunId == null) {
                    activeRunId = runId;
                    lastSeq = 0;
                }
            }
            if (activeRunId != null && runId != null && !activeRunId.equals(runId)) {
                return;
            }
            if (seq > 0 && seq <= lastSeq) {
                return;
            }
            if (seq > 0) {
                lastSeq = seq;
            }

            Map<?, ?> payload = event.get("payload") instanceof Map<?, ?> nested ? nested : event;
            switch (eventType) {
                case "session_started" -> {
                    controller.startTesting();
                    controller.resetTestTree();
                    controller.notify("Tests running (live updates)", UiModel.Severity.INFO);
                }
                case "test_started" -> onTestStarted(TuiJsonCodec.jsonString(event, TEST_ID));
                case "test_output" -> onTestOutput(
                    TuiJsonCodec.jsonString(event, TEST_ID),
                    TuiJsonCodec.jsonString(payload, "stream"),
                    TuiJsonCodec.jsonString(payload, "text")
                );
                case "test_finished" -> onTestFinished(
                    TuiJsonCodec.jsonString(event, TEST_ID),
                    TuiJsonCodec.jsonString(event, "status"),
                    TuiJsonCodec.jsonString(payload, "failure")
                );
                case "session_finished" -> updateSummary();
                default -> {
                    // other events change nothing in the tree
                }
            }
        }

        private void onTestStarted(String testId) {
            if (testId == null || testId.isBlank()) {
                return;
            }
            int methodId = ensureNode(testId);
            methodStatuses.put(testId, UiModel.Status.RUNNING);
            controller.nodeStarted(methodId);
            updateSummary();
        }

        private void onTestOutput(String testId, String stream, String text) {
            if (testId == null || testId.isBlank() || text == null || text.isBlank()) {
                return;
            }
            int methodId = ensureNode(testId);
            String prefix = stream == null || stream.isBlank() ? "output" : stream;
            controller.addTestLog(methodId, "[" + prefix + "] " + text.strip());
        }

        private void onTestFinished(String testId, String status, String failureMessage) {
            if (testId == null || testId.isBlank()) {
                return;
            }
            int methodId = ensureNode(testId);
            UiModel.Status mapped = mapTestStatus(status);
            methodStatuses.put(testId, mapped);
            controller.nodeFinished(methodId, mapped, failureMessage);
            updateSummary();
        }

        private int ensureNode(String testId) {
            Integer existing = methodNodeIds.get(testId);
            if (existing != null) {
                return existing;
            }
            String className = testId;
            String methodName = testId;
            int sep = testId.indexOf("::");
            if (sep >= 0) {
                className = testId.substring(0, sep);
                methodName = testId.substring(sep + 2);
            }

            Integer classId = classNodeIds.get(className);
            if (classId == null) {
                classId = nextNodeId++;
                classNodeIds.put(className, classId);
                controller.addTestNode(classId, 0, (byte) 1, className, className);
            }

            int methodId = nextNodeId++;
            methodNodeIds.put(testId, methodId);
            controller.addTestNode(methodId, classId, (byte) 2, methodName, methodName);
            return methodId;
        }

        private UiModel.Status mapTestStatus(String status) {
            if (status == null) {
                return UiModel.Status.PASSED;
            }
            return switch (status.trim().toUpperCase(Locale.ROOT)) {
                case "FAILED" -> UiModel.Status.FAILED;
                case "ABORTED", "SKIPPED" -> UiModel.Status.SKIPPED;
                case "RUNNING" -> UiModel.Status.RUNNING;
                case "PENDING" -> UiModel.Status.PENDING;
                default -> UiModel.Status.PASSED;
            };
        }

        private void updateSummary() {
            long passed = methodStatuses.values().stream().filter(s -> s == UiModel.Status.PASSED).count();
            long failed = methodStatuses.values().stream().filter(s -> s == UiModel.Status.FAILED).count();
            long skipped = methodStatuses.values().stream().filter(s -> s == UiModel.Status.SKIPPED).count();
            long running = methodStatuses.values().stream().filter(s -> s == UiModel.Status.RUNNING).count();
            long pending = methodStatuses.values().stream().filter(s -> s == UiModel.Status.PENDING).count();
            controller.updateTestSummary(passed, failed, skipped, running, pending);
        }
    }
}
