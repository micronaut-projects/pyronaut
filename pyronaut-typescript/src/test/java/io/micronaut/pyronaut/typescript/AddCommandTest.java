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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AddCommandTest {

    private static final String BEFORE = """
        {
          "name": "shop",
          "devDependencies": {
            "vitest": "5.1.0"
          },
          "micronaut": {
            "platform": "5.2.4",
            "dependencies": {
              "runtime": [
                "ch.qos.logback:logback-classic",
                "io.micronaut:micronaut-http-server-netty"
              ],
              "build": [
                "io.micronaut:micronaut-http-validation"
              ]
            }
          }
        }
        """;

    private static final String AFTER = """
        {
          "name": "shop",
          "devDependencies": {
            "vitest": "5.1.0",
            "zod": "4.4.3"
          },
          "micronaut": {
            "platform": "5.3.0",
            "dependencies": {
              "runtime": [
                "ch.qos.logback:logback-classic",
                "io.micronaut.validation:micronaut-validation",
                "io.micronaut:micronaut-http-server-netty"
              ],
              "build": [
                "io.micronaut.validation:micronaut-validation-processor",
                "io.micronaut:micronaut-http-validation"
              ],
              "test": [
                "io.micronaut:micronaut-http-client"
              ]
            },
            "testResources": {
              "enabled": true
            }
          }
        }
        """;

    @Test
    void theFeaturesOfAProjectAreThoseLaunchListed() {
        assertEquals(List.of("app-name", "netty-server", "vitest"),
            AddCommand.features("applicationType: default\nsourceLanguage: typescript\nfeatures: [app-name, netty-server, vitest]\n"));
        assertEquals(List.of(), AddCommand.features("features: []\n"));
        assertNull(AddCommand.features("applicationType: default\n"));
    }

    @Test
    void whatLaunchAddsIsAddedAndWhatTheProjectHasIsKept(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path before = Files.createDirectories(directory.resolve("before"));
        Path after = Files.createDirectories(directory.resolve("after"));
        Files.writeString(before.resolve("package.json"), BEFORE);
        Files.writeString(after.resolve("package.json"), AFTER);
        // the project went on since it was created: a script, an artifact of its own, a platform of its own, and
        // the logging it was created with is gone
        Files.writeString(project.resolve("package.json"), """
            {
              "name": "shop",
              "scripts": { "dev": "micronaut dev" },
              "devDependencies": {
                "vitest": "5.2.0"
              },
              "micronaut": {
                "platform": "5.2.9",
                "dependencies": {
                  "runtime": [
                    "io.micronaut:micronaut-http-server-netty",
                    "org.postgresql:postgresql"
                  ],
                  "build": [
                    "io.micronaut:micronaut-http-validation"
                  ]
                }
              }
            }
            """);
        Files.createDirectories(before.resolve("resources"));
        Files.createDirectories(after.resolve("resources/db"));
        Files.createDirectories(project.resolve("resources"));
        Files.writeString(before.resolve("resources/application.json"), "{\"micronaut\": {\"application\": {\"name\": \"shop\"}}}");
        Files.writeString(after.resolve("resources/application.json"), "{\"micronaut\": {\"application\": {\"name\": \"shop\"}}, \"datasources\": {\"default\": {\"db-type\": \"postgres\"}}}");
        Files.writeString(project.resolve("resources/application.json"), "{\"micronaut\": {\"application\": {\"name\": \"shop\"}, \"server\": {\"port\": 8081}}}");
        Files.writeString(after.resolve("resources/db/V1__schema.sql"), "CREATE TABLE one (id INT);\n");
        Files.writeString(before.resolve("README.md"), "# shop\n");
        Files.writeString(after.resolve("README.md"), "# shop\n\n## Validation\n");
        Files.writeString(project.resolve("README.md"), "# The shop\n\nOurs.");
        Files.writeString(before.resolve("micronaut-cli.yml"), "sourceLanguage: typescript\nfeatures: [netty-server]\n");
        Files.writeString(after.resolve("micronaut-cli.yml"), "sourceLanguage: typescript\nfeatures: [netty-server, validation]\n");
        Files.writeString(project.resolve("micronaut-cli.yml"), "sourceLanguage: typescript\nfeatures: [netty-server]\ndefaultPackage: shop\n");
        Files.writeString(before.resolve(".gitignore"), "node_modules/\n");
        Files.writeString(after.resolve(".gitignore"), "node_modules/\ndist/\n");
        Files.writeString(project.resolve(".gitignore"), "node_modules/\n");
        // a file of the feature that the project has already, written by its developers
        Files.createDirectories(after.resolve("src"));
        Files.createDirectories(project.resolve("src"));
        Files.writeString(after.resolve("src/checks.ts"), "export const launch = 1;\n");
        Files.writeString(project.resolve("src/checks.ts"), "export const ours = 1;\n");

        AddCommand.Result dry = AddCommand.merge(project, before, after, true);
        assertFalse(Files.exists(project.resolve("resources/db/V1__schema.sql")));
        assertFalse(Files.readString(project.resolve("package.json")).contains("micronaut-validation"));

        AddCommand.Result result = AddCommand.merge(project, before, after, false);
        assertEquals(dry, result);

        assertEquals("""
            {
              "name": "shop",
              "scripts": {
                "dev": "micronaut dev"
              },
              "devDependencies": {
                "vitest": "5.2.0",
                "zod": "4.4.3"
              },
              "micronaut": {
                "platform": "5.2.9",
                "dependencies": {
                  "runtime": [
                    "io.micronaut.validation:micronaut-validation",
                    "io.micronaut:micronaut-http-server-netty",
                    "org.postgresql:postgresql"
                  ],
                  "build": [
                    "io.micronaut.validation:micronaut-validation-processor",
                    "io.micronaut:micronaut-http-validation"
                  ],
                  "test": [
                    "io.micronaut:micronaut-http-client"
                  ]
                },
                "testResources": {
                  "enabled": true
                }
              }
            }
            """, Files.readString(project.resolve("package.json")));
        assertEquals(Map.of("micronaut", Map.of("application", Map.of("name", "shop"), "server", Map.of("port", 8081L)), "datasources", Map.of("default", Map.of("db-type", "postgres"))),
            Json.parse(Files.readString(project.resolve("resources/application.json"))));
        assertEquals("CREATE TABLE one (id INT);\n", Files.readString(project.resolve("resources/db/V1__schema.sql")));
        assertEquals("# The shop\n\nOurs.\n\n## Validation\n", Files.readString(project.resolve("README.md")));
        assertEquals("sourceLanguage: typescript\nfeatures: [netty-server]\ndefaultPackage: shop\n", Files.readString(project.resolve("micronaut-cli.yml")));
        assertEquals("node_modules/\ndist/\n", Files.readString(project.resolve(".gitignore")));
        assertEquals("export const ours = 1;\n", Files.readString(project.resolve("src/checks.ts")));

        assertEquals(List.of(
            ".gitignore: {}brought up to what Launch writes",
            "README.md: {}added to",
            "package.json: devDependencies.zod {}added",
            "package.json: io.micronaut.validation:micronaut-validation {}added to micronaut.dependencies.runtime",
            "package.json: io.micronaut.validation:micronaut-validation-processor {}added to micronaut.dependencies.build",
            "package.json: micronaut.dependencies.test {}added",
            "package.json: micronaut.testResources {}added",
            "resources/application.json: datasources {}added",
            "resources/db/V1__schema.sql: {}created"), result.done());
        assertEquals(List.of(
            "package.json: micronaut.platform is 5.2.9, and Launch writes 5.3.0",
            "src/checks.ts is there already"), result.left());

        // a second time there is nothing to add
        AddCommand.Result again = AddCommand.merge(project, before, after, false);
        assertEquals(List.of(), new ArrayList<>(again.done()));
    }

    @Test
    void theTestsOfAMinimalProjectAreWhatPackageJsonSaysOfThem(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path before = Files.createDirectories(directory.resolve("before"));
        Path after = Files.createDirectories(directory.resolve("after"));
        String minimal = """
            {
              "name": "notes",
              "scripts": { "dev": "micronaut dev" },
              "devDependencies": { "@micronaut-projects/cli": "1.0.0" },
              "micronaut": {
                "dependencies": {
                  "runtime": ["io.micronaut:micronaut-http-server-netty"]
                }
              }
            }
            """;
        Files.writeString(before.resolve("package.json"), minimal);
        Files.writeString(project.resolve("package.json"), minimal.replace("\"micronaut dev\"", "\"micronaut dev --verbose\""));
        Files.writeString(after.resolve("package.json"), """
            {
              "name": "notes",
              "scripts": { "dev": "micronaut dev", "test": "micronaut test", "test:watch": "micronaut test --watch" },
              "devDependencies": { "@micronaut-projects/cli": "1.0.0", "vitest": "5.1.0" },
              "micronaut": {
                "dependencies": {
                  "runtime": ["io.micronaut:micronaut-http-server-netty"],
                  "test": ["io.micronaut:micronaut-http-client"]
                }
              }
            }
            """);
        Files.writeString(before.resolve("micronaut-cli.yml"), "sourceLanguage: typescript\nfeatures: [netty-server, typescript-minimal]\n");
        Files.writeString(after.resolve("micronaut-cli.yml"), "sourceLanguage: typescript\nfeatures: [netty-server]\n");
        Files.writeString(project.resolve("micronaut-cli.yml"), "sourceLanguage: typescript\nfeatures: [netty-server, typescript-minimal]\n");
        // what a project that is not minimal has beside its tests: an example, and another entry point
        Files.createDirectories(before.resolve("src/notes"));
        Files.createDirectories(after.resolve("src/notes"));
        Files.createDirectories(after.resolve("test/notes"));
        Files.createDirectories(project.resolve("src/notes"));
        Files.writeString(before.resolve("src/notes/main.ts"), "// one file\n");
        Files.writeString(project.resolve("src/notes/main.ts"), "// one file, worked on\n");
        Files.writeString(after.resolve("src/main.ts"), "// the entry point\n");
        Files.writeString(after.resolve("src/notes/hello.ts"), "// an example\n");
        Files.writeString(after.resolve("test/notes/hello.test.ts"), "// its test\n");

        AddCommand.Result result = AddCommand.merge(project, before, after, false, file -> file.equals("package.json") || file.equals("micronaut-cli.yml"));

        assertEquals(List.of(), result.left());
        Map<?, ?> written = (Map<?, ?>) Json.parse(Files.readString(project.resolve("package.json")));
        assertEquals(Map.of("dev", "micronaut dev --verbose", "test", "micronaut test", "test:watch", "micronaut test --watch"), written.get("scripts"));
        assertEquals(Map.of("@micronaut-projects/cli", "1.0.0", "vitest", "5.1.0"), written.get("devDependencies"));
        assertEquals(List.of("io.micronaut:micronaut-http-client"), ((Map<?, ?>) ((Map<?, ?>) written.get("micronaut")).get("dependencies")).get("test"));
        assertEquals("sourceLanguage: typescript\nfeatures: [netty-server]\n", Files.readString(project.resolve("micronaut-cli.yml")));
        assertFalse(Files.exists(project.resolve("src/main.ts")));
        assertFalse(Files.exists(project.resolve("src/notes/hello.ts")));
        assertFalse(Files.exists(project.resolve("test/notes/hello.test.ts")));
        assertEquals("// one file, worked on\n", Files.readString(project.resolve("src/notes/main.ts")));
    }

    @Test
    void jsonIsWrittenAsNpmWritesIt() {
        String text = "{\n  \"name\": \"a \\\"b\\\" \\\\ c\",\n  \"private\": true,\n  \"count\": 3,\n  \"ratio\": 1.5,\n  \"none\": null,\n  \"empty\": {},\n  \"list\": [],\n"
            + "  \"nested\": [\n    {\n      \"line\": \"one\\ntwo\"\n    },\n    2\n  ]\n}\n";
        assertEquals(text, Json.write(Json.parse(text)));
    }

    @Test
    void binaryFilesAndEmptyArraysMergeWithoutCorruptingOrResorting(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Path before = Files.createDirectories(dir.resolve("before"));
        Path after = Files.createDirectories(dir.resolve("after"));
        Files.writeString(before.resolve("package.json"), "{ \"micronaut\": { \"dependencies\": { \"runtime\": [] } } }\n");
        Files.writeString(after.resolve("package.json"), "{ \"micronaut\": { \"dependencies\": { \"runtime\": [\"z\", \"a\"] } } }\n");
        Files.writeString(project.resolve("package.json"), "{ \"micronaut\": { \"dependencies\": { \"runtime\": [] } } }\n");
        byte[] binary = new byte[] {0, (byte) 0xff, (byte) 0x89, 0x50};
        Files.write(after.resolve("icon.bin"), binary);

        AddCommand.Result result = AddCommand.merge(project, before, after, false);
        assertTrue(result.left().isEmpty());
        org.junit.jupiter.api.Assertions.assertArrayEquals(binary, Files.readAllBytes(project.resolve("icon.bin")));
        assertEquals(List.of("z", "a"),
            ((Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) Json.parse(Files.readString(project.resolve("package.json"))))
                .get("micronaut")).get("dependencies")).get("runtime"));
    }

    @Test
    void theFeaturesAreNotListedWhileAFileOfThemIsLeft(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Path before = Files.createDirectories(dir.resolve("before"));
        Path after = Files.createDirectories(dir.resolve("after"));
        // the list of features is as Launch wrote it, so it would be brought up to date with the other files
        Files.writeString(before.resolve(AddCommand.FEATURES_FILE), "features: [a]\n");
        Files.writeString(project.resolve(AddCommand.FEATURES_FILE), "features: [a]\n");
        Files.writeString(after.resolve(AddCommand.FEATURES_FILE), "features: [a, b]\n");
        Files.writeString(before.resolve("config.txt"), "one\n");
        Files.writeString(project.resolve("config.txt"), "changed by the project\n");
        Files.writeString(after.resolve("config.txt"), "two\n");

        AddCommand.Result result = AddCommand.merge(project, before, after, false);

        assertFalse(result.left().isEmpty());
        assertEquals("features: [a]\n", Files.readString(project.resolve(AddCommand.FEATURES_FILE)));
        assertTrue(result.done().stream().noneMatch(line -> line.startsWith(AddCommand.FEATURES_FILE)));
    }

    @Test
    void aFileIsNotWrittenThroughALinkOutOfTheProject(@TempDir Path dir) throws IOException {
        Path project = Files.createDirectories(dir.resolve("project"));
        Path outside = Files.createDirectories(dir.resolve("outside"));
        Path before = Files.createDirectories(dir.resolve("before"));
        Path after = Files.createDirectories(dir.resolve("after/src"));
        Files.createSymbolicLink(project.resolve("src"), outside);
        Files.writeString(after.resolve("added.ts"), "export const added = 1;\n");

        AddCommand.Result result = AddCommand.merge(project, before, after.getParent(), false);

        assertFalse(result.left().isEmpty());
        assertFalse(Files.exists(outside.resolve("added.ts")));
    }
    @Test
    void aProjectCreatedMinimalWithoutLaunchIsGivenItsTestsAndARetryFinishesWhatAConflictLeft(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(System.getenv(CreateCommand.LAUNCH) == null, "Launch is named: the offline starter is not what is added from");
        Path project = dir.resolve("try-min");
        CreateCommand.createOfflineStarter(project, CreateCommand.Request.parse(List.of("try-min", "--minimal")));
        assertEquals("sourceLanguage: typescript\nfeatures: [typescript-minimal]\n", Files.readString(project.resolve(AddCommand.FEATURES_FILE)));
        // a test script of the developer's own, which the one of the command does not replace
        Path manifest = project.resolve(Project.FILE_NAME);
        String created = Files.readString(manifest);
        Files.writeString(manifest, created.replace("\"start\": \"micronaut run\",", "\"start\": \"micronaut run\",\n    \"test\": \"echo mine\","));

        assertEquals(1, AddCommand.run(List.of("tests", "--project-dir", project.toString())));
        // the project is still minimal: what was left is to be done
        assertTrue(Files.readString(project.resolve(AddCommand.FEATURES_FILE)).contains("typescript-minimal"));

        Files.writeString(manifest, Files.readString(manifest).replace("\n    \"test\": \"echo mine\",", ""));
        assertEquals(0, AddCommand.run(List.of("tests", "--project-dir", project.toString())));
        String upgraded = Files.readString(manifest);
        assertTrue(upgraded.contains("\"test\": \"micronaut test\""), upgraded);
        assertTrue(upgraded.contains("\"vitest\""), upgraded);
        assertEquals("sourceLanguage: typescript\nfeatures: []\n", Files.readString(project.resolve(AddCommand.FEATURES_FILE)));
    }
}
