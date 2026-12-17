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

import io.micronaut.pyronaut.config.model.ProjectModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code "micronaut"} field of a {@code package.json} is read into the model the {@code [tool.pyronaut]} tables
 * of a {@code pyproject.toml} are read into.
 */
class ProjectTest {

    @TempDir
    Path directory;

    @Test
    void theFieldIsReadIntoTheProjectModel() throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            {
              "name": "@acme/shop",
              "version": "1.2.3",
              "dependencies": { "zod": "^4.1.0" },
              "devDependencies": { "vitest": "^5.1.0", "typescript": "7.1.0" },
              "micronaut": {
                "core": { "version": "5.3.0" },
                "platform": "5.2.4",
                "repositories": ["mavenCentral"],
                "dependencies": {
                  "runtime": ["io.micronaut:micronaut-http-server-netty"],
                  "developmentRuntime": ["io.micronaut:micronaut-management"],
                  "build": ["io.micronaut.serde:micronaut-serde-processor"],
                  "test": ["io.micronaut:micronaut-http-client"],
                  "exclusions": ["io.micronaut:micronaut-dev"]
                },
                "sources": { "typescript": "app", "typescriptTest": "spec" },
                "controlPanel": { "enabled": false },
                "testResources": { "enabled": true, "version": "3.0.1" }
              }
            }
            """);

        Project project = Project.load(directory);

        assertEquals("@acme/shop", project.name());
        assertEquals("1.2.3", project.version());
        assertEquals(List.of("zod"), project.npmDependencies());
        assertEquals(List.of("vitest", "typescript"), project.npmDevelopment());
        assertEquals(directory.toAbsolutePath().normalize().resolve("app"), project.sources());
        assertEquals(directory.toAbsolutePath().normalize().resolve("spec"), project.tests());
        ProjectModel.Settings configuration = project.model().settings();
        assertEquals("5.3.0", configuration.coreVersion());
        assertEquals("5.2.4", configuration.platformVersion());
        assertEquals(List.of("mavenCentral"), configuration.repositories());
        assertEquals(List.of("io.micronaut:micronaut-http-server-netty"), configuration.dependencies().runtime());
        assertEquals(List.of("io.micronaut:micronaut-management"), configuration.dependencies().developmentRuntime());
        assertEquals(List.of("io.micronaut.serde:micronaut-serde-processor"), configuration.dependencies().build());
        assertEquals(List.of("io.micronaut:micronaut-http-client"), configuration.dependencies().test());
        assertEquals(List.of("io.micronaut:micronaut-dev"), configuration.dependencies().exclusions());
        assertFalse(configuration.controlPanel().enabled());
        assertTrue(configuration.testResources().enabled());
        assertEquals("3.0.1", configuration.testResources().version());
        assertEquals("@acme/shop", project.model().project().name());
        assertEquals(directory.toAbsolutePath().normalize().resolve("resources"), project.resources());
    }

    @Test
    void blankOrNullSourceDirectoriesAreTheDefaultOnes() throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources\": { \"typescript\": \"\", \"typescriptTest\": \" \" } } }");
        Project blank = Project.load(directory);
        assertEquals(root.resolve("src"), blank.sources());
        assertEquals(root.resolve("test"), blank.tests());
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources\": { \"typescript\": null, \"typescriptTest\": null } } }");
        Project none = Project.load(directory);
        assertEquals(root.resolve("src"), none.sources());
        assertEquals(root.resolve("test"), none.tests());
    }

    @Test
    void blankResourceDirectoriesAreTheDefaultOnesAndNotTheProject() throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources\": { \"resources\": \"\", \"testResources\": \" \" } } }");
        Project blank = Project.load(directory);
        assertEquals(root.resolve("resources"), blank.resources());
        assertEquals(root.resolve("test-resources"), blank.testResources());
    }

    @Test
    void aBlankAdditionalResourceDirectoryAddsNotTheProjectItself() throws IOException {
        Files.writeString(directory.resolve("package.json"),
            "{ \"micronaut\": { \"sources\": { \"additionalResources\": [\"\", \" \"], \"additionalTestResources\": [\"\"] } } }");
        Files.createDirectories(directory.resolve("resources"));
        Project project = Project.load(directory);

        assertEquals(List.of(project.resources()), project.resourceRoots());
        assertEquals(List.of(), project.testResourceRoots());
        assertFalse(MicronautMain.resourceRoots(project, "test").contains(project.directory()));
    }

    @Test
    void theAdditionalResourceDirectoriesAreFoundInTheirOwnScope() throws IOException {
        Files.writeString(directory.resolve("package.json"),
            "{ \"micronaut\": { \"sources\": { \"additionalResources\": [\"shared\"], \"additionalTestResources\": [\"more-fixtures\", \"absent\"] } } }");
        Files.createDirectories(directory.resolve("resources"));
        Files.createDirectories(directory.resolve("shared"));
        Path moreFixtures = Files.createDirectories(directory.resolve("more-fixtures"));
        Files.writeString(moreFixtures.resolve("only-in-additional.txt"), "found");
        Project project = Project.load(directory);

        List<Path> tests = MicronautMain.resourceRoots(project, "test");
        assertEquals(List.of(project.directory().resolve("more-fixtures"), project.resources(), project.directory().resolve("shared")), tests);
        assertEquals(List.of(project.resources(), project.directory().resolve("shared")), MicronautMain.resourceRoots(project, "runtime"));
        try (URLClassLoader loader = new URLClassLoader(new URL[] {tests.getFirst().toUri().toURL()}, null)) {
            assertEquals("found", new String(loader.getResourceAsStream("only-in-additional.txt").readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void theTestsFindTheirOwnResourcesBeforeThoseOfTheApplication() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources\": { \"testResources\": \"fixtures\" } } }");
        Files.writeString(Files.createDirectories(directory.resolve("resources")).resolve("application.properties"), "from=main");
        Path fixtures = Files.createDirectories(directory.resolve("fixtures"));
        Files.writeString(fixtures.resolve("application.properties"), "from=tests");
        Files.writeString(fixtures.resolve("only-in-tests.txt"), "found");
        Project project = Project.load(directory);

        List<Path> tests = MicronautMain.resourceRoots(project, "test");
        assertEquals(List.of(project.testResources(), project.resources()), tests);
        assertEquals(List.of(project.resources()), MicronautMain.resourceRoots(project, "runtime"));
        URL[] urls = new URL[tests.size()];
        for (int i = 0; i < urls.length; i++) {
            urls[i] = tests.get(i).toUri().toURL();
        }
        try (URLClassLoader loader = new URLClassLoader(urls, null)) {
            assertEquals("found", new String(loader.getResourceAsStream("only-in-tests.txt").readAllBytes(), StandardCharsets.UTF_8));
            assertEquals("from=tests", new String(loader.getResourceAsStream("application.properties").readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void developmentModeStartsAgainForAnEditMadeWhileTheProjectWasRead() throws IOException {
        Path file = directory.resolve("package.json");
        Files.writeString(file, "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L));
        MicronautMain main = MicronautMain.load(MicronautMain.Options.parse(new String[] {"dev", "--project-dir", directory.toString()}));
        // the file written after it was read, as while the dependencies are resolved, is newer than the one the
        // launcher is watched against
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_700_000_005_000L));
        assertEquals(1_700_000_000_000L, main.projectWritten());
        // and development mode starts again before it starts a process, which may end before the file is looked at
        assertEquals(MicronautMain.RESTART, assertDoesNotThrow(() -> main.develop(directory, List.of("no-such-command"))));
    }

    @Test
    void developmentModeStartsAgainForAnEditMadeAsTheProcessEnds() throws IOException {
        Path file = directory.resolve("package.json");
        Files.writeString(file, "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L));
        MicronautMain main = MicronautMain.load(MicronautMain.Options.parse(new String[] {"dev", "--project-dir", directory.toString()}));
        // a process that writes the file and ends at once, between two looks while it runs
        Path edit = directory.resolve("Edit.java");
        Files.writeString(edit, """
            class Edit {
                public static void main(String[] args) throws Exception {
                    java.nio.file.Path file = java.nio.file.Path.of(args[0]);
                    java.nio.file.Files.writeString(file, java.nio.file.Files.readString(file).replace("5.2.4", "5.2.5"));
                }
            }
            """);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        assertEquals(MicronautMain.RESTART, assertDoesNotThrow(() -> main.develop(directory, List.of(java, edit.toString(), file.toString()))));
    }

    @Test
    void aProjectWithoutTheFieldOrWithoutThePackageSaysSo() throws IOException {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage().contains("No package.json"));
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"shop\" }");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage().contains("\"micronaut\""));
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"shop\", \"micronaut\": null }");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage().contains("\"micronaut\""));
        // a key with a dot is not a section and a setting in it, which nothing would read
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources.typescript\": \"app\" } }");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage().contains("Unknown setting 'micronaut.sources.typescript'"));
        Files.writeString(directory.resolve("package.json"), "{ \"name\": ");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage().contains("Not JSON"));
        // what the model refuses is said of the file, by the name the setting has in it
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"dependencies\": { \"development-runtime\": [] } } }");
        assertEquals(directory.toAbsolutePath().normalize().resolve("package.json") + ": Unknown setting 'micronaut.dependencies.development-runtime': it is written 'micronaut.dependencies.developmentRuntime'",
            assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage());
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources\": { \"resources\": \"conf\" }, \"toolchain\": { \"javaVersion\": \"25\" } } }");
        assertEquals(directory.toAbsolutePath().normalize().resolve("package.json") + ": Invalid type for 'micronaut.toolchain.javaVersion': expected integer",
            assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage());
    }

    @Test
    void jsonIsReadIntoMapsListsAndValues() {
        Object read = Json.parse("{ \"a\": [1, 2.5, -3e2, true, false, null], \"b\": { \"c\": \"d\\n\\u0041\\\"\" }, \"e\": {}, \"f\": [] }");
        assertEquals(Map.of("c", "d\nA\""), ((Map<?, ?>) read).get("b"));
        assertEquals(java.util.Arrays.asList(1L, 2.5, -300.0, true, false, null), ((Map<?, ?>) read).get("a"));
        assertEquals(Map.of(), ((Map<?, ?>) read).get("e"));
        assertEquals(List.of(), ((Map<?, ?>) read).get("f"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{ \"a\": 1 } x"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{ a: 1 }"));
    }

    @Test
    void theOptionsOfTheCommandAreRead() {
        MicronautMain.Options options = MicronautMain.Options.parse(new String[] {"test", "--watch", "--project-dir", "shop", "--offline", "--", "-micronaut.server.port=0", "--watch"});
        assertEquals("test", options.command());
        assertTrue(options.watch());
        assertTrue(options.offline());
        assertEquals(Path.of("shop"), options.projectDirectory());
        assertEquals(List.of("-micronaut.server.port=0", "--watch"), options.applicationArguments());
        assertEquals("help", MicronautMain.Options.parse(new String[] {"--help"}).command());
        assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {}));
        assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"dev", "--nope"}));
        assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"dev", "--project-dir"}));
    }
}
