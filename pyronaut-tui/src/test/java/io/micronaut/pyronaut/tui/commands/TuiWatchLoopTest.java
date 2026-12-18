package io.micronaut.pyronaut.tui.commands;

import io.micronaut.python.cli.ui.Mode;
import io.micronaut.python.cli.ui.UiController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TuiWatchLoopTest {

    @TempDir
    Path project;

    @Test
    void reportsTheChangedSourcesOfTheModeAndLeavesBuildOutputsOut() throws Exception {
        Files.createDirectories(project.resolve("src/build"));
        Files.createDirectories(project.resolve("tests"));
        Files.createDirectories(project.resolve("config"));
        List<Mode> modes = new CopyOnWriteArrayList<>();
        List<List<Path>> batches = new CopyOnWriteArrayList<>();
        TuiWatchLoop loop = new TuiWatchLoop(project, Mode.RUN, false, new AtomicBoolean(), new UiController(), (mode, batch) -> {
            modes.add(mode);
            batches.add(batch);
        });
        assertTrue(loop.matches(project, Mode.RUN));
        assertFalse(loop.matches(project, Mode.TEST));
        assertFalse(loop.matches(project.resolve("other"), Mode.RUN));
        loop.start();
        try {
            Files.writeString(project.resolve("src/build/generated.py"), "x = 1\n");
            Files.writeString(project.resolve("tests/test_app.py"), "def test(): pass\n");
            Files.writeString(project.resolve("src/app.py"), "print('hello')\n");
            Files.writeString(project.resolve("config/application.yml"), "micronaut: {}\n");

            long deadline = System.nanoTime() + 60_000_000_000L;
            while (batches.stream().flatMap(List::stream).distinct().count() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
        } finally {
            loop.stop();
        }

        List<Path> changed = batches.stream().flatMap(List::stream).distinct().sorted().toList();
        assertEquals(List.of(Path.of("config/application.yml"), Path.of("src/app.py")), changed);
        assertTrue(modes.stream().allMatch(Mode.RUN::equals));
    }

    @Test
    void watchesTheTestsInTestModeAndEverythingForASourceFile() throws Exception {
        Files.createDirectories(project.resolve("tests"));
        List<Path> changed = new CopyOnWriteArrayList<>();
        TuiWatchLoop loop = new TuiWatchLoop(project, Mode.TEST, false, new AtomicBoolean(), new UiController(),
            (mode, batch) -> changed.addAll(batch));
        loop.start();
        try {
            Files.writeString(project.resolve("tests/test_app.py"), "def test(): pass\n");
            long deadline = System.nanoTime() + 60_000_000_000L;
            while (changed.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
        } finally {
            loop.stop();
        }
        assertEquals(List.of(Path.of("tests/test_app.py")), changed.stream().distinct().toList());

        TuiWatchLoop direct = new TuiWatchLoop(project, Mode.RUN, true, new AtomicBoolean(), new UiController(), (mode, batch) -> { });
        assertTrue(direct.matches(project, Mode.RUN));
        // stopped before it was started: there is no thread to interrupt
        direct.stop();
    }
}
