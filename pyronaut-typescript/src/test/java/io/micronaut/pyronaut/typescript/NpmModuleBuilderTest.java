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
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * What a command that ended in the middle of writing the modules of the npm packages left, as the next finds it.
 */
class NpmModuleBuilderTest {

    @TempDir
    Path directory;

    @Test
    void theLatestLayoutThatWasMovedAsideIsPutBackWhereNoneTookItsPlace() throws IOException {
        Path output = directory.resolve("npm").resolve("main");
        Path older = layout("main.old.1", "older", 1_000);
        Path latest = layout("main.old.2", "latest", 2_000);
        Path unfinished = layout("main.new.3", "unfinished", 3_000);
        Path other = layout("test.old.1", "of the tests", 1_000);

        NpmModuleBuilder.recoverInterruptedSwap(output);

        assertEquals("latest", Files.readString(output.resolve("module.js")));
        assertFalse(Files.exists(older));
        assertFalse(Files.exists(latest));
        assertFalse(Files.exists(unfinished));
        assertEquals("of the tests", Files.readString(other.resolve("module.js")));
    }

    @Test
    void aLayoutMovedAsideByAnEarlierVersionOfTheCommandIsPutBackToo() throws IOException {
        Path output = directory.resolve("npm").resolve("main");
        Path earlier = layout("main.old-4242", "earlier", 1_000);
        Path unfinished = layout("main.new-4242", "unfinished", 2_000);

        NpmModuleBuilder.recoverInterruptedSwap(output);

        assertEquals("earlier", Files.readString(output.resolve("module.js")));
        assertFalse(Files.exists(earlier));
        assertFalse(Files.exists(unfinished));
    }

    @Test
    void aLayoutThatIsWholeIsKeptAndWhatWasLeftBesideItIsRemoved() throws IOException {
        Path output = layout("main", "whole", 3_000);
        layout("main.old.1", "replaced", 1_000);
        layout("main.new.2", "unfinished", 2_000);

        NpmModuleBuilder.recoverInterruptedSwap(output);

        assertEquals("whole", Files.readString(output.resolve("module.js")));
        try (Stream<Path> left = Files.list(output.getParent())) {
            assertEquals(List.of(output), left.toList());
        }
        // nothing is there before the first build
        NpmModuleBuilder.recoverInterruptedSwap(directory.resolve("none").resolve("main"));
        assertFalse(Files.exists(directory.resolve("none")));
    }

    private Path layout(String name, String module, long written) throws IOException {
        Path layout = Files.createDirectories(directory.resolve("npm").resolve(name));
        Files.writeString(layout.resolve("module.js"), module);
        Files.setLastModifiedTime(layout, FileTime.fromMillis(written));
        return layout;
    }
}
