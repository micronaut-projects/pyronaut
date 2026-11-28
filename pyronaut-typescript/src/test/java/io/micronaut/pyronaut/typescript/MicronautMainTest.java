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

        // Of a package that needs modules of Node.js the command says the line of the package, and the lines of its
        // files to whoever traces it; of a package the project did not ask for, as Vitest, neither
        java.util.Set<String> heard = java.util.Set.of("hashes");
        String needs = "needs: hashes: needs modules of Node.js the run time does not have (crypto) in 1 file. What of the package uses them fails.";
        String file = "warning: hashes: /node_modules/hashes/index.js requires modules of Node.js the run time does not have (crypto): the file fails when it runs";
        assertEquals("[micronaut] The npm package hashes needs modules of Node.js the run time does not have (crypto) in 1 file. What of the package uses them fails.",
            MicronautMain.said(needs, heard, false));
        assertEquals(null, MicronautMain.said(file, heard, false));
        assertEquals(file, MicronautMain.said(file, heard, true));
        assertEquals(null, MicronautMain.said(needs.replace("hashes", "vitest"), heard, true));
        assertEquals(null, MicronautMain.said(file.replace("hashes", "vitest"), heard, true));
        // what the tool says of anything else is said as it is
        String other = "warning: hashes: /node_modules/hashes/a.js requires the ECMAScript module ./b.mjs inside a block";
        assertEquals(other, MicronautMain.said(other, heard, false));
        assertEquals("Left out x", MicronautMain.said("Left out x", heard, false));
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
    }

    @Test
    void theTestsAreWatchedByTheOptionPyronautHasForIt() {
        for (String option : List.of("--watch", "-w", "-t")) {
            assertTrue(MicronautMain.Options.parse(new String[] {"test", option}).watch(), option);
        }
        assertFalse(MicronautMain.Options.parse(new String[] {"test"}).watch());
    }
}
