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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SourceFilesTest {

    @TempDir
    Path directory;

    @Test
    void theStateChangesWithEachFileAddedWrittenAndRemoved() throws IOException {
        Path file = Files.writeString(Files.createDirectories(directory.resolve("app")).resolve("books.ts"), "one");
        List<String> first = SourceFiles.state(directory);
        assertEquals(1, first.size());
        assertEquals(first, SourceFiles.state(directory));
        assertEquals(first, SourceFiles.state(file));
        assertEquals(List.of(file), SourceFiles.list(directory));

        Files.writeString(file, "other");
        assertNotEquals(first, SourceFiles.state(directory));
        Files.delete(file);
        assertEquals(List.of(), SourceFiles.state(directory));
        // a root that is gone has no files
        assertEquals(List.of(), SourceFiles.state(directory.resolve("gone")));
    }

    @Test
    void aLinkIsTheFileItLeadsToAndOneThatLeadsToNoneIsPassedBy() throws IOException {
        Path file = Files.writeString(directory.resolve("books.test.ts"), "text");
        Path link = directory.resolve("linked.test.ts");
        Path loop = directory.resolve("loop");
        try {
            Files.createSymbolicLink(link, file);
            Files.createSymbolicLink(loop, directory.resolve("back"));
            Files.createSymbolicLink(directory.resolve("back"), loop);
            Files.createSymbolicLink(directory.resolve("nowhere"), directory.resolve("gone"));
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }

        assertEquals(List.of(file, link), SourceFiles.list(directory));
        assertEquals(2, SourceFiles.state(directory).size());
    }

    @Test
    void whatIsRemovedAsItIsLookedAtEndsNoLook() throws Exception {
        assertEquals(FileVisitResult.CONTINUE, SourceFiles.whereGone(new NoSuchFileException("books.ts")));
        assertThrows(AccessDeniedException.class, () -> SourceFiles.whereGone(new AccessDeniedException("books.ts")));

        // files and directories that come and go, as an editor and a checkout have them
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread editing = Thread.ofPlatform().start(() -> {
            try {
                while (!done.get()) {
                    for (int i = 0; i < 20; i++) {
                        Path parent = Files.createDirectories(directory.resolve("app" + i));
                        Files.move(Files.writeString(parent.resolve("books.ts.tmp"), "text"), parent.resolve("books.ts"));
                    }
                    for (int i = 0; i < 20; i++) {
                        Files.delete(directory.resolve("app" + i).resolve("books.ts"));
                        Files.delete(directory.resolve("app" + i));
                    }
                }
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        try {
            for (int i = 0; i < 300; i++) {
                SourceFiles.state(directory);
                SourceFiles.list(directory);
            }
        } finally {
            done.set(true);
            editing.join();
        }
        assertNull(failure.get());
    }
}
