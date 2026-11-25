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

import io.micronaut.pyronaut.install.InstallScope;
import io.micronaut.pyronaut.install.ProjectDependencies;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the command takes a resolution of the dependencies to still stand by.
 */
class MicronautMainTest {

    @TempDir
    Path directory;

    @Test
    void whatAResolutionChangedInTheLockIsTold() {
        Map<InstallScope, List<Path>> none = Map.of();
        assertEquals(Optional.empty(), MicronautMain.lockChanged(new ProjectDependencies.Resolved(none, List.of(), List.of(), List.of()), true));
        assertEquals(Optional.of("micronaut.lock written: 2 artifacts"),
            MicronautMain.lockChanged(new ProjectDependencies.Resolved(none, List.of("a:a:jar:1", "a:a:pom:1"), List.of(), List.of()), false));
        assertEquals(Optional.of("micronaut.lock updated: 1 artifact added"),
            MicronautMain.lockChanged(new ProjectDependencies.Resolved(none, List.of("a:a:jar:1"), List.of(), List.of()), true));
        assertEquals(Optional.of("micronaut.lock updated: 2 artifacts added, 1 artifact removed, 1 snapshot published again"),
            MicronautMain.lockChanged(new ProjectDependencies.Resolved(none, List.of("a:a:jar:1", "a:a:pom:1"), List.of("b:b:jar:1"), List.of("c:c:jar:1-SNAPSHOT")), true));
    }

    @Test
    void anOptionThatWritesTheLockAnewIsNotOneThatLeavesIt() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"sync", "--update", "--locked"}))
            .getMessage().contains("name one of them"));
        assertTrue(MicronautMain.Options.parse(new String[] {"sync", "--update"}).update());
        assertTrue(MicronautMain.Options.parse(new String[] {"sync", "--locked"}).locked());
    }

    @Test
    void theArtifactsOfAResolutionAreToldByTheirSizeAndTime() throws IOException {
        Path first = Files.writeString(directory.resolve("first.jar"), "one");
        Path second = Files.writeString(directory.resolve("second.jar"), "two");
        Path runtime = Files.write(directory.resolve("runtime.classpath"), List.of(first.toString(), second.toString()));
        Path test = Files.write(directory.resolve("test.classpath"), List.of(first.toString(), second.toString(), ""));
        List<Path> lists = List.of(runtime, test);

        String resolved = MicronautMain.artifacts(lists);
        assertEquals(resolved, MicronautMain.artifacts(lists));
        // an artifact that two scopes list is told once
        assertEquals(2, resolved.lines().count());

        // one that was replaced
        Files.writeString(second, "another");
        String replaced = MicronautMain.artifacts(lists);
        assertNotEquals(resolved, replaced);
        // and one that is gone
        Files.delete(first);
        String deleted = MicronautMain.artifacts(lists);
        assertNotEquals(replaced, deleted);
        assertTrue(deleted.contains(first + " missing"), deleted);
    }
}
