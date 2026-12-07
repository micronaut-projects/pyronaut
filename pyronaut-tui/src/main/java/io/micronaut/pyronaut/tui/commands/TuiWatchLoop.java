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

import io.micronaut.python.cli.ui.Mode;
import io.micronaut.python.cli.ui.UiController;
import io.micronaut.python.cli.ui.UiModel;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * File-tree watcher that prunes build/dependency directories without leaking directory streams or watches.
 */
final class TuiWatchLoop {

    private static final long WATCH_DEBOUNCE_MILLIS = 250;
    private static final Set<String> PRUNED_DIRECTORIES = Set.of(
        "__pyronaut__",
        ".pytest_cache",
        "build",
        ".gradle",
        ".git",
        ".venv",
        "venv",
        "node_modules",
        ".mypy_cache",
        ".ruff_cache",
        "__pycache__",
        "target",
        "dist"
    );

    private final Path project;
    private final Mode mode;
    private final boolean directSourceMode;
    private final Set<String> watchedRoots;
    private final AtomicBoolean shuttingDown;
    private final UiController controller;
    private final BiConsumer<Mode, List<Path>> onChanges;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final WatchService watchService;
    private final Map<WatchKey, Path> keyToDirectory = new HashMap<>();
    private final Set<Path> changedPaths = new HashSet<>();
    private Thread thread;
    private long lastChangeAt = -1L;

    TuiWatchLoop(Path project,
                 Mode mode,
                 boolean directSourceMode,
                 AtomicBoolean shuttingDown,
                 UiController controller,
                 BiConsumer<Mode, List<Path>> onChanges) throws IOException {
        this.project = project;
        this.mode = mode;
        this.directSourceMode = directSourceMode;
        this.watchedRoots = watchRootsForMode(mode, directSourceMode);
        this.shuttingDown = shuttingDown;
        this.controller = controller;
        this.onChanges = onChanges;
        this.watchService = FileSystems.getDefault().newWatchService();
        registerRoots();
    }

    boolean matches(Path projectDir, Mode targetMode) {
        return project.equals(projectDir) && mode == targetMode;
    }

    void start() {
        thread = Thread.ofVirtual().name("pyronaut-tui-watcher").unstarted(this::run);
        thread.start();
    }

    void stop() {
        running.set(false);
        try {
            watchService.close();
        } catch (IOException ignored) {
            // the watcher is stopping: a service that fails to close watches nothing more
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void run() {
        while (running.get() && !shuttingDown.get()) {
            try {
                WatchKey key = watchService.poll(100, TimeUnit.MILLISECONDS);
                if (key != null) {
                    collectChanges(key);
                }
                maybeFlushChanges();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                if (running.get()) {
                    controller.notify("File watcher error: " + e.getMessage(), UiModel.Severity.WARNING);
                }
                return;
            }
        }
    }

    private void collectChanges(WatchKey key) {
        Path base = keyToDirectory.get(key);
        if (base == null) {
            key.reset();
            return;
        }
        for (WatchEvent<?> rawEvent : key.pollEvents()) {
            WatchEvent.Kind<?> kind = rawEvent.kind();
            if (kind == StandardWatchEventKinds.OVERFLOW) {
                changedPaths.add(project.getFileName() == null ? Path.of(".") : Path.of("overflow"));
                lastChangeAt = System.currentTimeMillis();
                continue;
            }
            @SuppressWarnings("unchecked")
            WatchEvent<Path> event = (WatchEvent<Path>) rawEvent;
            Path changed = base.resolve(event.context()).toAbsolutePath().normalize();
            Path relative = project.relativize(changed);
            if (!isRelevant(relative)) {
                continue;
            }
            if (Files.isDirectory(changed)) {
                if (kind == StandardWatchEventKinds.ENTRY_CREATE) {
                    registerDirectoryRecursively(changed);
                }
                continue;
            }
            changedPaths.add(relative);
            lastChangeAt = System.currentTimeMillis();
        }
        if (!key.reset()) {
            keyToDirectory.remove(key);
        }
    }

    private void maybeFlushChanges() {
        if (changedPaths.isEmpty() || lastChangeAt < 0) {
            return;
        }
        long idleMillis = System.currentTimeMillis() - lastChangeAt;
        if (idleMillis < WATCH_DEBOUNCE_MILLIS) {
            return;
        }
        List<Path> batch = changedPaths.stream().sorted().toList();
        changedPaths.clear();
        onChanges.accept(mode, batch);
    }

    private void registerRoots() {
        for (String rootName : watchedRoots) {
            Path root = project.resolve(rootName).normalize();
            registerDirectoryRecursively(root);
        }
    }

    private void registerDirectoryRecursively(Path root) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    Path name = dir.getFileName();
                    if (name != null && PRUNED_DIRECTORIES.contains(name.toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    try {
                        WatchKey key = dir.register(
                            watchService,
                            StandardWatchEventKinds.ENTRY_CREATE,
                            StandardWatchEventKinds.ENTRY_DELETE,
                            StandardWatchEventKinds.ENTRY_MODIFY
                        );
                        keyToDirectory.put(key, dir);
                    } catch (IOException ignored) {
                        // a directory that cannot be watched is left out, and its siblings are still watched
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // a tree that cannot be walked is left unwatched, as a directory that cannot be registered is
        }
    }

    private boolean isRelevant(Path relativePath) {
        if (relativePath.getNameCount() == 0) {
            return false;
        }
        for (Path segment : relativePath) {
            if (PRUNED_DIRECTORIES.contains(segment.toString())) {
                return false;
            }
        }
        String first = relativePath.getName(0).toString();
        return directSourceMode || watchedRoots.contains(first);
    }

    private static Set<String> watchRootsForMode(Mode mode, boolean directSourceMode) {
        if (directSourceMode) {
            return Set.of(".");
        }
        return mode == Mode.TEST ? Set.of("src", "config", "tests") : Set.of("src", "config");
    }
}
