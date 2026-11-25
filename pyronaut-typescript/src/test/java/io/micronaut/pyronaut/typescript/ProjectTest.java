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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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
    void aProjectWithoutTheFieldOrWithoutThePackageSaysSo() throws IOException {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage().contains("No package.json"));
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"shop\" }");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage().contains("\"micronaut\""));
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
    @Test
    void theTestsHaveTheDevelopmentDependenciesTheyImport() throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            {
              "name": "shop",
              "dependencies": { "zod": "^4.1.0" },
              "devDependencies": {
                "vitest": "^5.1.0", "typescript": "7.1.0", "prettier": "^3.0.0", "test-kit": "1.0.0",
                "@acme/fixtures": "2.0.0", "@acme/unused": "2.0.0", "lazy-kit": "1.0.0"
              },
              "micronaut": { "platform": "5.2.4", "sources": { "typescriptTest": "spec" } }
            }
            """);
        Files.createDirectories(directory.resolve("spec/shop"));
        Files.createDirectories(directory.resolve("src"));
        Files.writeString(directory.resolve("spec/shop/books.test.ts"), """
            import { expect, it } from "vitest";
            import { quoted } from 'test-kit';
            import books from "@acme/fixtures/books";
            import { Shelf } from "./books";
            import { readFileSync } from "node:fs";
            it("loads a helper when it is needed", async () => {
                const lazy = await import("lazy-kit/async");
            });
            """);
        Files.writeString(directory.resolve("spec/notes.txt"), "import x from \"prettier\";\n");

        Project project = Project.load(directory);

        // what the application needs, then of the development dependencies those a test imports, by their names
        assertEquals(List.of("zod", "vitest", "test-kit", "@acme/fixtures", "lazy-kit"), project.testPackages());
        assertEquals(List.of("zod"), project.npmDependencies());
    }
}
