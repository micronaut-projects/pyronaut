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
package io.micronaut.pyronaut.config.output;

import io.micronaut.core.annotation.Internal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The lock of the processed classes, {@code __pyronaut__/classes}, which {@code pyronaut process} writes and which the
 * development runtime of {@code micronaut-dev} compiles into in {@code pyronaut dev} and {@code pyronaut test -t}.
 * The runtime holds its own lock, {@code io.micronaut.dev.compile.OutputLock}, across each compilation and each whole
 * read of the output: a file beside the output, named after it with {@value #SUFFIX}, locked whole with
 * {@link FileChannel#lock()}. This lock is the same file, locked the same way, so that a development process and the
 * processing that precedes another one's launch never write the output at once.
 *
 * <p>Between processes it is the file lock, an {@code fcntl} record lock on macOS and Linux and a {@code LockFileEx}
 * lock on Windows; within one process a reentrant lock, since the JVM holds a file lock for the process and not for a
 * thread. The runtime's lock in the same JVM is a different one: a process takes this lock only while no development
 * runtime of its own holds the output.</p>
 */
@Internal
public final class ProcessedOutputLock {

    /**
     * The suffix of the lock file's name, after the output's.
     */
    public static final String SUFFIX = ".micronaut-dev.lock";

    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private ProcessedOutputLock() {
    }

    /**
     * The lock file of an output: beside it, as the development runtime names it.
     *
     * @param output The class output
     * @return The lock file
     */
    public static Path lockFile(Path output) {
        Path normalized = output.toAbsolutePath().normalize();
        Path name = normalized.getFileName();
        if (name == null) {
            throw new IllegalArgumentException("No lock file beside the root directory " + normalized);
        }
        return normalized.resolveSibling(name + SUFFIX);
    }

    /**
     * Takes the lock of an output, waiting for another process that holds it.
     *
     * @param output The class output
     * @param onWait Called once, before waiting, when another process holds the lock
     * @return The hold, to close
     * @throws IOException if the lock file cannot be created or locked
     */
    public static Hold lock(Path output, Runnable onWait) throws IOException {
        Path file = lockFile(output);
        ReentrantLock local = LOCKS.computeIfAbsent(file, path -> new ReentrantLock());
        // held by the returned hold, which its close releases
        local.lock(); // NOSONAR
        if (local.getHoldCount() > 1) {
            return local::unlock;
        }
        try {
            return FileHold.take(file, local, onWait);
        } catch (IOException | RuntimeException e) {
            local.unlock();
            throw e;
        }
    }

    /**
     * Takes the locks of several outputs, in the order of their lock files' paths, so that two processes that lock the
     * same outputs never each hold one while waiting for the other's; the hold releases them in the reverse order.
     *
     * @param outputs The class outputs
     * @param onWait Called before waiting for each lock another process holds
     * @return The hold of them all, to close
     * @throws IOException if a lock file cannot be created or locked
     */
    public static Hold lockAll(Collection<Path> outputs, Runnable onWait) throws IOException {
        TreeSet<Path> sorted = new TreeSet<>();
        for (Path output : outputs) {
            sorted.add(output.toAbsolutePath().normalize());
        }
        List<Hold> holds = new ArrayList<>(sorted.size());
        try {
            for (Path output : sorted) {
                holds.add(lock(output, onWait));
            }
        } catch (IOException | RuntimeException e) {
            release(holds);
            throw e;
        }
        return () -> release(holds);
    }

    private static void release(List<Hold> holds) {
        RuntimeException failure = null;
        for (int i = holds.size() - 1; i >= 0; i--) {
            try {
                holds.get(i).close();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * The hold of the process's first holder: the file lock, with the lock within the process.
     *
     * @param channel The channel of the lock file, whose lock closing it releases
     * @param local The lock within the process
     */
    private record FileHold(FileChannel channel, ReentrantLock local) implements Hold {

        static FileHold take(Path file, ReentrantLock local, Runnable onWait) throws IOException {
            Path parent = file.getParent();
            boolean waited = false;
            while (true) {
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                BasicFileAttributes before = attributes(file);
                FileChannel channel;
                try {
                    channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                } catch (NoSuchFileException e) {
                    // its directory was deleted while it was opened
                    continue;
                }
                try {
                    BasicFileAttributes opened = attributes(file);
                    // a file this call created has no earlier identity to compare: another pass opens it knowing one
                    if (before == null || opened == null || !sameFile(before, opened)) {
                        close(channel, null);
                        continue;
                    }
                    if (channel.tryLock() == null) {
                        if (!waited) {
                            waited = true;
                            onWait.run();
                        }
                        channel.lock();
                    }
                    // a clean deletes the lock file and another process creates it again: the lock of the unlinked
                    // file excludes nobody, so take the lock of the file the path names now, as the development
                    // runtime's own lock does
                    BasicFileAttributes current = attributes(file);
                    if (current == null || !sameFile(opened, current)) {
                        close(channel, null);
                        continue;
                    }
                } catch (IOException | RuntimeException e) {
                    close(channel, e);
                    throw e;
                }
                return new FileHold(channel, local);
            }
        }

        private static void close(FileChannel channel, Exception failure) throws IOException {
            try {
                channel.close();
            } catch (IOException e) {
                if (failure == null) {
                    throw e;
                }
                failure.addSuppressed(e);
            }
        }

        private static BasicFileAttributes attributes(Path file) throws IOException {
            try {
                return Files.readAttributes(file, BasicFileAttributes.class);
            } catch (NoSuchFileException e) {
                return null;
            }
        }

        private static boolean sameFile(BasicFileAttributes first, BasicFileAttributes second) {
            Object key = first.fileKey();
            if (key != null) {
                return key.equals(second.fileKey());
            }
            // no file key, as on Windows: a file created again at the path has a later creation time
            return first.creationTime().equals(second.creationTime());
        }

        @Override
        public void close() {
            try {
                // closing the channel releases its lock
                channel.close();
            } catch (IOException _) {
                // the process releases the lock when it exits
            } finally {
                local.unlock();
            }
        }
    }

    /**
     * A hold of the lock, released when closed.
     */
    @FunctionalInterface
    public interface Hold extends AutoCloseable {
        @Override
        void close();
    }
}
