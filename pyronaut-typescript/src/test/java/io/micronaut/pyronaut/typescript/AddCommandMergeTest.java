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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@code micronaut add} does with a file the project, the project Launch wrote before and the one it writes now
 * each have in their own way.
 */
class AddCommandMergeTest {

    @TempDir
    Path directory;

    private Path project;
    private Path before;
    private Path after;

    @BeforeEach
    void projects() throws IOException {
        project = Files.createDirectories(directory.resolve("project"));
        before = Files.createDirectories(directory.resolve("before"));
        after = Files.createDirectories(directory.resolve("after"));
    }

    @Test
    void aFileThatIsNoObjectOfJsonIsLeftAsItIs() throws IOException {
        write("broken.json", "{ \"a\": 1 }", "{ \"a\": 1, ", "{ \"a\": 2 }");
        write("array.json", "[1]", "[1, 2]", "[3]");

        AddCommand.Result result = AddCommand.merge(project, before, after, false);

        assertEquals(List.of("array.json is no JSON object", "broken.json is not JSON"), result.left());
        assertEquals("{ \"a\": 1, ", Files.readString(project.resolve("broken.json")));
        assertEquals("[1, 2]", Files.readString(project.resolve("array.json")));
    }

    @Test
    void aValueTheProjectKeptIsChangedAndAnArrayInOrderStaysInOrder() throws IOException {
        write("package.json", """
            { "name": "shop", "micronaut": { "platform": "5.2.4", "features": ["b", "d"] } }
            """, """
            { "name": "shop", "description": "ours", "micronaut": { "platform": "5.2.4", "features": ["b", "d"] } }
            """, """
            { "name": "shop", "micronaut": { "platform": "5.3.0", "features": ["a", "b", "c", "d"] } }
            """);

        AddCommand.Result result = AddCommand.merge(project, before, after, false);

        assertEquals(List.of("package.json: micronaut.platform {}set to 5.3.0", "package.json: a {}added to micronaut.features",
            "package.json: c {}added to micronaut.features"), result.done());
        assertEquals(List.of(), result.left());
        assertEquals("""
            {
              "name": "shop",
              "description": "ours",
              "micronaut": {
                "platform": "5.3.0",
                "features": [
                  "a",
                  "b",
                  "c",
                  "d"
                ]
              }
            }
            """, Files.readString(project.resolve("package.json")));
    }

    @Test
    void lineEndingsAloneAreNoChangeOfTheProject() throws IOException {
        write("README.md", "# shop\n", "# shop\r\n", "# shop\n\nMore.\n");
        write("NOTES.md", "one\n", "one\r\n", "one\n");
        write("grown.txt", "one\n", "ours", "one\ntwo\n");

        AddCommand.Result result = AddCommand.merge(project, before, after, false);

        assertEquals(List.of("README.md: {}brought up to what Launch writes", "grown.txt: {}added to"), result.done());
        assertEquals("# shop\n\nMore.\n", Files.readString(project.resolve("README.md")));
        assertEquals("one\r\n", Files.readString(project.resolve("NOTES.md")));
        assertEquals("ours\ntwo\n", Files.readString(project.resolve("grown.txt")));
    }

    @Test
    void aFileThatIsNoTextIsNotMergedAndTheLogOfLaunchIsNoFileOfTheProject() throws IOException {
        Files.write(before.resolve("image.bin"), new byte[] {1, 2});
        Files.write(project.resolve("image.bin"), new byte[] {1, 0});
        Files.write(after.resolve("image.bin"), new byte[] {1, 3});
        Files.write(before.resolve("latin.txt"), new byte[] {'a'});
        Files.write(project.resolve("latin.txt"), new byte[] {'b'});
        Files.write(after.resolve("latin.txt"), new byte[] {'a', (byte) 0xe9});
        Files.writeString(after.resolve("launch.log"), "written\n");
        // a file the project took away stays away
        Files.writeString(before.resolve("gone.txt"), "one\n");
        Files.writeString(after.resolve("gone.txt"), "two\n");

        AddCommand.Result result = AddCommand.merge(project, before, after, false);

        assertEquals(List.of("image.bin differs from what Launch wrote, and what Launch writes for it changed",
            "latin.txt differs from what Launch wrote, and what Launch writes for it changed"), result.left());
        assertFalse(Files.exists(project.resolve("launch.log")));
        assertFalse(Files.exists(project.resolve("gone.txt")));
    }

    @Test
    void theListOfFeaturesIsWrittenAsLaunchWritesItWhereTheProjectChangedTheRestOfTheFile() throws IOException {
        write(AddCommand.FEATURES_FILE, "features: [a]\n", "features: [a]\ndefaultPackage: shop\n", "features: [a, b]\n");

        AddCommand.Result result = AddCommand.merge(project, before, after, false);

        assertEquals(List.of(AddCommand.FEATURES_FILE + ": the features {}listed"), result.done());
        assertEquals("features: [a, b]\ndefaultPackage: shop\n", Files.readString(project.resolve(AddCommand.FEATURES_FILE)));
        assertTrue(AddCommand.writableInProject(project, project.resolve("a/b.txt")));
        assertFalse(AddCommand.writableInProject(project, project));
        assertFalse(AddCommand.writableInProject(project, directory.resolve("elsewhere.txt")));
    }

    @Test
    void jsonHasItsControlCharactersEscaped() {
        assertEquals("\"\\t\\r\\b\\f\\u0001\"\n", Json.write("\t\r\b\f\u0001"));
        assertEquals("\"\\t\\r\\b\\f\\u0001\"\n", Json.write(Json.parse(Json.write("\t\r\b\f\u0001"))));
    }

    private void write(String name, String was, String has, String wanted) throws IOException {
        Files.writeString(before.resolve(name), was);
        Files.writeString(project.resolve(name), has);
        Files.writeString(after.resolve(name), wanted);
    }
}
