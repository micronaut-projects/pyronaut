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

import io.micronaut.pyronaut.resolve.InstallScope;
import io.micronaut.pyronaut.resolve.ProjectDependencies;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    void aJarWrittenAgainWhereItWasChangesTheStateOfTheJars() throws IOException {
        Path jar = directory.resolve("repository/io/micronaut/micronaut-typescript-compile/1.0.0-SNAPSHOT/compile.jar");
        Files.createDirectories(jar.getParent());
        Files.write(jar, new byte[] {1, 2, 3});
        Path classpath = Files.writeString(directory.resolve("build.classpath"), jar + "\n");
        String before = MicronautMain.jarsState(classpath);

        Files.write(jar, new byte[] {1, 2, 3, 4});
        Files.setLastModifiedTime(jar, java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 2000));

        assertNotEquals(before, MicronautMain.jarsState(classpath));
        assertEquals(MicronautMain.jarsState(classpath), MicronautMain.jarsState(classpath));
    }

    @Test
    void aTestFileThatIsAddedChangesTheStateOfTheSources() throws IOException {
        Path tests = Files.createDirectories(directory.resolve("watched/test"));
        Files.writeString(tests.resolve("first.test.ts"), "import { expect } from 'vitest';\n");
        long before = MicronautMain.sourcesState(java.util.Set.of(tests));

        Files.writeString(tests.resolve("second.test.ts"), "import dayjs from 'dayjs';\n");

        assertNotEquals(before, MicronautMain.sourcesState(java.util.Set.of(tests)));
    }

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
    void aWarningIsOfThePackageItNamesFirst() {
        assertEquals("zod", MicronautMain.warned("warning: zod: /node_modules/zod/index.js imports modules of Node.js the run time does not have (fs)"));
        assertEquals("@acme/kit", MicronautMain.warned("warning: @acme/kit: /node_modules/@acme/kit/a.js imports modules"));
        // a package whose name another starts with is another package
        assertNotEquals(MicronautMain.warned("warning: zod-core: x"), MicronautMain.warned("warning: zod: x"));
        assertEquals("no package", MicronautMain.warned("warning: no package"));
    }

    @Test
    void theSourcesOfTheTestsAreWrittenAsAPropertiesFileIsRead() throws IOException {
        String key = "shop.b\u00fccher_test";
        String value = "test/shop/b\u00fccher: one = two.test.ts";
        Path file = directory.resolve("sources.properties");
        Files.writeString(file, MicronautMain.property(key, true) + "=" + MicronautMain.property(value, false) + "\n"
            + MicronautMain.property("a b:c=d#e!f", true) + "=" + MicronautMain.property(" led by a space \\ and a backslash", false) + "\n", java.nio.charset.StandardCharsets.ISO_8859_1);
        java.util.Properties read = new java.util.Properties();
        try (java.io.InputStream in = Files.newInputStream(file)) {
            read.load(in);
        }
        assertEquals(value, read.getProperty(key));
        assertEquals(" led by a space \\ and a backslash", read.getProperty("a b:c=d#e!f"));
        assertEquals(2, read.size());
    }

    @Test
    void aFileIsWrittenWholeAndTheCommandIsToldFromAnotherBuildOfIt() throws IOException {
        Path file = directory.resolve("state/resolved/runtime.classpath");
        MicronautMain.write(file, "one\n");
        MicronautMain.write(file, "two\n");
        assertEquals("two\n", Files.readString(file));
        try (java.util.stream.Stream<Path> left = Files.list(file.getParent())) {
            assertEquals(List.of(file), left.toList());
        }
        assertTrue(MicronautMain.installed().lines().count() > 0);
        assertEquals(MicronautMain.installed(), MicronautMain.installed());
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

    @Test
    void theLauncherOfDevelopmentModeHasWhatTheProjectNamesForItsBuild() {
        Path repository = directory.resolve("repository");
        Path core = repository.resolve("io/micronaut/micronaut-core/5.3.0/micronaut-core-5.3.0.jar");
        Path older = repository.resolve("io/micronaut/micronaut-core/5.2.0/micronaut-core-5.2.0.jar");
        Path processor = repository.resolve("io/micronaut/data/micronaut-data-processor/5.2.4/micronaut-data-processor-5.2.4.jar");
        Path modules = directory.resolve("npm/main");

        // the visitors of a compilation are those of the class path the launcher has: what the application runs with
        // comes first, and an artifact that is there in another version is not there twice
        assertEquals(List.of(modules, core, processor), MicronautMain.withBuildScope(List.of(modules, core), List.of(older, processor, modules)));
        assertEquals(List.of(core), MicronautMain.withBuildScope(List.of(core), List.of()));
        // and one with a classifier of its own is another artifact, in the same version or another, as a snapshot too
        Path example = repository.resolve("com/example/example/1.0/example-1.0.jar");
        Path exampleProcessor = repository.resolve("com/example/example/1.0/example-1.0-processor.jar");
        Path snapshot = repository.resolve("com/example/tool/1.1-SNAPSHOT/tool-1.1-20261209.101500-3.jar");
        Path snapshotProcessor = repository.resolve("com/example/tool/1.1-SNAPSHOT/tool-1.1-20261209.101500-3-processor.jar");
        Path olderSnapshot = repository.resolve("com/example/tool/1.0-SNAPSHOT/tool-1.0-SNAPSHOT.jar");
        assertEquals(List.of(example, snapshot, exampleProcessor, snapshotProcessor),
            MicronautMain.withBuildScope(List.of(example, snapshot), List.of(exampleProcessor, example, olderSnapshot, snapshotProcessor)));
    }

    @Test
    void theTestsHaveAConfigurationOfTheirOwnForAnEditor() {
        Path project = directory.resolve("shop");
        // an editor takes the tsconfig.json nearest to a file: that of the tests names what the tests are compiled
        // against, and the sources of the application themselves
        assertEquals("""
            {
              "extends": "../.micronaut/work/test/tsconfig.editor.json",
              "compilerOptions": {
                "rootDirs": [".", "../src"]
              },
              "include": [".", "../src", "../.micronaut/work/test/.micronaut/types"]
            }
            """, MicronautMain.testConfiguration(project.resolve("test"), project.resolve("src"), project.resolve(".micronaut/work/test/tsconfig.editor.json")));
        // a directory named as every file system allows is named as it is, in JSON
        String sources = "src of the shop's 'café'";
        Object read = Json.parse(MicronautMain.testConfiguration(project.resolve("test"), project.resolve(sources),
            project.resolve(".micronaut/work/test/tsconfig.editor.json")));
        assertEquals(List.of(".", "../" + sources), ((Map<?, ?>) ((Map<?, ?>) read).get("compilerOptions")).get("rootDirs"));
        assertEquals(List.of(".", "../" + sources, "../.micronaut/work/test/.micronaut/types"), ((Map<?, ?>) read).get("include"));
        assertEquals("../.micronaut/work/test/tsconfig.editor.json", ((Map<?, ?>) read).get("extends"));
        // and what JSON escapes, which a directory on Linux or macOS may be named with but one on Windows may not, is
        // escaped: the configuration is JSON still
        for (String named : List.of("src \"quoted\"", "back\\slash", "tab\t", "line\nbreak", "bell\u0007")) {
            assertEquals(named, Json.parse(MicronautMain.jsonString(named)), named);
        }
    }

    @Test
    void theTestsAreWatchedByTheOptionPyronautHasForIt() {
        for (String option : List.of("--watch", "-w", "-t")) {
            assertTrue(MicronautMain.Options.parse(new String[] {"test", option}).watch(), option);
        }
        assertFalse(MicronautMain.Options.parse(new String[] {"test"}).watch());
    }

    @Test
    void theLayoutACommandMovedAsideIsPutBackWhereItEndedBeforeItsNewOneWasInPlace(@TempDir Path directory) throws IOException {
        Path output = directory.resolve("npm-modules-main");
        // ended between the two renames: the whole layout is the one moved aside, and the new one is not whole
        Files.writeString(Files.createDirectories(output.resolveSibling("npm-modules-main.old-41")).resolve("module.js"), "whole");
        Files.writeString(Files.createDirectories(output.resolveSibling("npm-modules-main.new-41")).resolve("module.js"), "partial");

        MicronautMain.recoverInterruptedSwap(output);

        assertEquals("whole", Files.readString(output.resolve("module.js")));
        assertFalse(Files.exists(output.resolveSibling("npm-modules-main.old-41")));
        assertFalse(Files.exists(output.resolveSibling("npm-modules-main.new-41")));

        // a rebuild that then fails leaves what is in place, and a layout in place is kept over one moved aside
        Files.createDirectories(output.resolveSibling("npm-modules-main.old-42"));
        MicronautMain.recoverInterruptedSwap(output);
        assertEquals("whole", Files.readString(output.resolve("module.js")));
        assertFalse(Files.exists(output.resolveSibling("npm-modules-main.old-42")));
    }
}
