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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CreateCommandTest {

    @Test
    void aProjectIsNamedAndItsFeaturesAreListsOfNames() {
        CreateCommand.Request request = CreateCommand.Request.parse(List.of("library", "--features", "data-jdbc, postgres", "-f", "flyway"));
        assertEquals("library", request.name());
        assertEquals(List.of("data-jdbc", "postgres", "flyway"), request.features());
        assertFalse(request.listFeatures());

        assertEquals(List.of("flyway", "typescript-minimal"), CreateCommand.Request.parse(List.of("try", "--minimal", "-f", "flyway")).features());
        assertEquals(List.of("typescript-minimal"), CreateCommand.Request.parse(List.of("try", "--minimal", "-f", "typescript-minimal")).features());
        assertTrue(CreateCommand.Request.parse(List.of("--list-features")).listFeatures());
        assertTrue(CreateCommand.Request.parse(List.of("--help")).help());
        assertEquals("No name for the project", assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of())).getMessage());
        assertEquals("Unknown argument: other", assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("library", "other"))).getMessage());
        // the name becomes a directory and the name of an npm package
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("../elsewhere")));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("a..b")));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("--features")));
    }

    @Test
    void semVerOrdersSnapshotsMilestonesReleaseCandidatesAndRejectsRanges() {
        assertTrue(CreateCommand.older("5.2.1", "5.3.0-SNAPSHOT"));
        assertTrue(CreateCommand.older("5.3.0-SNAPSHOT", "5.3.0-M1"));
        assertTrue(CreateCommand.older("5.3.0-M1", "5.3.0-M2"));
        assertTrue(CreateCommand.older("5.3.0-M2", "5.3.0-RC1"));
        assertTrue(CreateCommand.older("5.3.0-RC1", "5.3.0-RC2"));
        assertTrue(CreateCommand.older("5.3.0-RC2", "5.3.0"));
        assertTrue(CreateCommand.older("5.2.9", "5.10.0"));
        assertFalse(CreateCommand.older("5.3.0", "5.3.0-SNAPSHOT"));
        assertFalse(CreateCommand.older("5.3.0-RC1", "5.3.0-M2"));
        assertFalse(CreateCommand.older("5.3.0", "5.3.0"));
        assertFalse(CreateCommand.older("6.0.0", "5.9.9"));
        assertFalse(CreateCommand.older("^5.0.0", "5.4.0"));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.SemVer.parse(">=5.0.0"));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.SemVer.parse("[5.0.0,6.0.0)"));
    }

    @Test
    void alignScopesCoreAndPlatformToMicronautObjectOnly() {
        String written = """
            {
              "name": "library",
              "dependencies": {
                "core": "1.0.0"
              },
              "devDependencies": {
                "@micronaut/cli": "0.0.1"
              },
              "micronaut": {
                "core": "5.2.1",
                "platform": "5.2.4"
              }
            }
            """;
        String aligned = CreateCommand.align(written, "0.3.0", "5.4.0", "5.2.6");
        assertTrue(aligned.contains("\"dependencies\": {\n    \"core\": \"1.0.0\"\n  }"), aligned);
        assertTrue(aligned.contains("\"@micronaut/cli\": \"0.3.0\""), aligned);
        assertTrue(aligned.contains("\"core\": \"5.4.0\""), aligned);
        assertTrue(aligned.contains("\"platform\": \"5.2.6\""), aligned);
    }

    @Test
    void offlineStarterCreatesFullAndMinimalProjectsForDottedAndUppercaseNames(@TempDir Path tempDir) throws Exception {
        Path fullDir = tempDir.resolve("My.Demo");
        CreateCommand.createOfflineStarter(fullDir, CreateCommand.Request.parse(List.of("My.Demo")));
        Project loadedFull = Project.load(fullDir);
        assertEquals("my.demo", loadedFull.name());
        assertEquals(CommandVersions.CORE, loadedFull.model().settings().coreVersion());
        assertEquals(CommandVersions.PLATFORM, loadedFull.model().settings().platformVersion());
        assertTrue(Files.isRegularFile(fullDir.resolve("src/main.ts")));
        assertTrue(Files.isRegularFile(fullDir.resolve("src/hello/hello.ts")));
        assertTrue(Files.isRegularFile(fullDir.resolve("test/hello/hello.test.ts")));
        assertTrue(Files.isRegularFile(fullDir.resolve("test/tsconfig.json")));
        assertTrue(Files.isRegularFile(fullDir.resolve("resources/application.json")));
        assertTrue(Files.isRegularFile(fullDir.resolve("resources/logback.xml")));
        assertTrue(Files.isRegularFile(fullDir.resolve("tsconfig.json")));
        // the command is the package npm publishes, at the version of this command
        String fullManifest = Files.readString(fullDir.resolve("package.json"));
        assertTrue(fullManifest.contains("\"@micronaut-projects/cli\": \"" + CommandVersions.COMMAND + "\""), fullManifest);
        assertFalse(fullManifest.contains("\"@micronaut/cli\""), fullManifest);

        Path minimalDir = tempDir.resolve("try-min");
        CreateCommand.createOfflineStarter(minimalDir, CreateCommand.Request.parse(List.of("try-min", "--minimal")));
        Project loadedMinimal = Project.load(minimalDir);
        assertEquals("try-min", loadedMinimal.name());
        assertTrue(Files.isRegularFile(minimalDir.resolve("src/main.ts")));
        assertFalse(Files.exists(minimalDir.resolve("src/hello/hello.ts")));
        assertFalse(Files.exists(minimalDir.resolve("test")));
        assertTrue(Files.readString(minimalDir.resolve("package.json")).contains("\"@micronaut-projects/cli\": \"" + CommandVersions.COMMAND + "\""));
        String minimalMain = Files.readString(minimalDir.resolve("src/main.ts"));
        assertTrue(minimalMain.contains("@Controller"));
    }

    @Test
    void theProjectIsOneForTheCommandThatCreatedIt() {
        String written = """
            {
              "name": "library",
              "devDependencies": {
                "@micronaut-projects/cli": "0.0.1",
                "vitest": "5.1.0"
              },
              "micronaut": {
                "core": "5.2.1",
                "platform": "5.2.4"
              }
            }
            """;

        String aligned = CreateCommand.align(written, "0.3.0", "5.3.0-SNAPSHOT");
        assertTrue(aligned.contains("\"@micronaut-projects/cli\": \"0.3.0\""), aligned);
        assertTrue(aligned.contains("\"core\": \"5.3.0-SNAPSHOT\""), aligned);
        // and nothing else of it is other than it was
        assertEquals(written.replace("0.0.1", "0.3.0").replace("5.2.1", "5.3.0-SNAPSHOT"), aligned);

        // a command that is not installed from npm leaves the name of the package, and a Core that Launch wrote
        // newer than the command's stays
        assertEquals(written, CreateCommand.align(written, null, "5.2.0"));
        assertEquals(written, CreateCommand.align(written, null, "5.2.1"));
    }

    @Test
    void aVersionComesBeforeANewerOneAndASnapshotBeforeItsRelease() {
        assertTrue(CreateCommand.older("5.2.1", "5.3.0-SNAPSHOT"));
        assertTrue(CreateCommand.older("5.3.0-SNAPSHOT", "5.3.0"));
        assertTrue(CreateCommand.older("5.2.9", "5.10.0"));
        assertFalse(CreateCommand.older("5.3.0", "5.3.0-SNAPSHOT"));
        assertFalse(CreateCommand.older("5.3.0", "5.3.0"));
        assertFalse(CreateCommand.older("6.0.0", "5.9.9"));
    }

    @Test
    void aCreatedProjectSaysWhatACodingAgentHasToKnow(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws java.io.IOException {
        assertTrue(AgentsFile.write(directory));
        String text = java.nio.file.Files.readString(directory.resolve("AGENTS.md"));
        // the commands of the project, and the rules an agent that knows Node.js gets wrong
        for (String said : java.util.List.of("npm run dev", "npm test", "npx micronaut generate", "java:io.micronaut.http.annotation",
            "State is per event loop", "@OneObject", "@LoopLocal", "return provided();", "TaskExecutors.BLOCKING", "micronaut/test")) {
            assertTrue(text.contains(said), said);
        }
        // a line of it fits a terminal, and a file that is there is kept
        assertTrue(text.lines().allMatch(line -> line.length() <= 120));
        java.nio.file.Files.writeString(directory.resolve("AGENTS.md"), "ours");
        assertFalse(AgentsFile.write(directory));
        assertEquals("ours", java.nio.file.Files.readString(directory.resolve("AGENTS.md")));

        java.nio.file.Path minimalDir = java.nio.file.Files.createDirectories(directory.resolve("min"));
        assertTrue(AgentsFile.write(minimalDir, true));
        String minimalAgents = java.nio.file.Files.readString(minimalDir.resolve("AGENTS.md"));
        assertFalse(minimalAgents.contains("`npm test`"));
        assertTrue(minimalAgents.contains("npm run build"));
        assertTrue(minimalAgents.lines().allMatch(line -> line.length() <= 120));
    }
}
