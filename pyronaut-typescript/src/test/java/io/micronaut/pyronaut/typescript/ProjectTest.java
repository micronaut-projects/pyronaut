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
import io.micronaut.pyronaut.toolchain.JavaToolchain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
                "controlPanel": { "enabled": false }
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
        // test resources are not built into the command: they are off, and the application is not given their client
        assertFalse(configuration.testResources().enabled());
        // the name of the jar keeps nothing of the name of the package that names a directory
        assertEquals("acme-shop-1.2.3.jar", project.jarName());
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
    void aProjectNamesTheJavaVersionItNeedsAtLeast() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"toolchain\": { \"javaVersion\": 99 } } }");
        assertEquals(99, JvmCommand.requiredJavaVersion(Project.load(directory).model().settings().toolchain()));
        // and never one older than Micronaut needs
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"toolchain\": { \"javaVersion\": 17 } } }");
        assertEquals(JavaToolchain.JAVA_VERSION, JvmCommand.requiredJavaVersion(Project.load(directory).model().settings().toolchain()));
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": {} }");
        assertEquals(JavaToolchain.JAVA_VERSION, JvmCommand.requiredJavaVersion(Project.load(directory).model().settings().toolchain()));
    }

    @Test
    void blankResourceDirectoriesAreTheDefaultOnesAndNotTheProject() throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources\": { \"resources\": \"\", \"testResources\": \" \" } } }");
        Project blank = Project.load(directory);
        assertEquals(root.resolve("resources"), blank.resources());
        assertEquals(root.resolve("test-resources"), blank.testResourcesDirectory());
        Files.createDirectories(directory.resolve("resources"));
        Files.createDirectories(directory.resolve("test-resources"));
        assertEquals(List.of(root.resolve("resources")), blank.resourceRoots());
        assertEquals(List.of(root.resolve("test-resources")), blank.testResourceRoots());
    }

    @Test
    void aBlankAdditionalResourceDirectoryAddsNotTheProjectItself() throws IOException {
        Files.writeString(directory.resolve("package.json"),
            "{ \"micronaut\": { \"sources\": { \"additionalResources\": [\"\", \" \"], \"additionalTestResources\": [\"\"] } } }");
        Files.createDirectories(directory.resolve("resources"));
        Project project = Project.load(directory);

        assertEquals(List.of(project.resources()), project.resourceRoots());
        assertEquals(List.of(), project.testResourceRoots());
    }

    @Test
    void theTestsFindTheirOwnResourcesBeforeThoseOfTheApplication() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources\": { \"testResources\": \"fixtures\" } } }");
        Files.writeString(Files.createDirectories(directory.resolve("resources")).resolve("application.properties"), "from=main");
        Path fixtures = Files.createDirectories(directory.resolve("fixtures"));
        Files.writeString(fixtures.resolve("application.properties"), "from=tests");
        Files.writeString(fixtures.resolve("only-in-tests.txt"), "found");
        Project project = Project.load(directory);

        // the launcher reads the resources of the tests ahead of those of the application
        Path root = directory.toAbsolutePath().normalize();
        assertEquals(List.of(root.resolve("fixtures")), project.testResourceRoots());
        assertEquals(List.of(root.resolve("resources")), project.resourceRoots());
        List<Path> tests = new ArrayList<>(project.testResourceRoots());
        tests.addAll(project.resourceRoots());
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
        Project project = Project.load(directory);
        // the file written after it was read, as while the dependencies are resolved, is newer than the one the
        // launcher is watched against
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_700_000_005_000L));
        assertEquals(1_700_000_000_000L, project.written());
        // which is not one to start again for where it says the same dependencies, and is before a process starts
        // where it says others, as the process may end before the file is looked at while it runs
        assertFalse(assertDoesNotThrow(() -> DevAndTestRunner.editedSince(project, project.written())));
        Files.writeString(file, "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.5\" } }");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_700_000_005_000L));
        assertTrue(assertDoesNotThrow(() -> DevAndTestRunner.editedSince(project, project.written())));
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
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"sources\": { \"resources\": \"conf\" }, \"controlPanel\": { \"enabled\": \"yes\" } } }");
        assertEquals(directory.toAbsolutePath().normalize().resolve("package.json") + ": Invalid type for 'micronaut.controlPanel.enabled': expected boolean",
            assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage());
        // and a setting the command does nothing with is not one a project may think it has set
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"toolchain\": { \"downloadUrl\": \"https://example.com/jdk.tar.gz\" } } }");
        assertEquals(directory.toAbsolutePath().normalize().resolve("package.json") + ": Unknown setting 'micronaut.toolchain.downloadUrl': a project that is described in package.json does not have it",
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
    void theProcessorsAreToldWhereTheFrontEndKeepsTheClientForTheBrowser() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\", \"client\": { \"directory\": \"web/generated\" } } }");
        for (String platform : List.of("darwin-arm64", "darwin-x64", "linux-arm64", "linux-x64", "win32-arm64", "win32-x64")) {
            Path lib = Files.createDirectories(directory.resolve("node_modules/@typescript/typescript-" + platform + "/lib"));
            Files.writeString(lib.resolve(platform.startsWith("win32") ? "tsc.exe" : "tsc"), "");
        }
        Project project = Project.load(directory);
        String option = "-Amicronaut.http.browser.client.directory=" + directory.toAbsolutePath().normalize().resolve("web/generated");
        // for the sources of the application, whose routes the client is written from, and not for those of its tests
        assertTrue(project.compilerOptions(true).contains(option), project.compilerOptions(true).toString());
        assertFalse(project.compilerOptions(false).stream().anyMatch(argument -> argument.startsWith("-Amicronaut.http.browser")));

        // an option the project has for the processors is one for its sources and for those of its tests
        Files.writeString(directory.resolve("package.json"),
            "{ \"micronaut\": { \"platform\": \"5.2.4\", \"build\": { \"options\": [\"micronaut.typescript.loop.state.messages=false\"] } } }");
        assertTrue(Project.load(directory).compilerOptions(true).contains("-Amicronaut.typescript.loop.state.messages=false"));
        assertTrue(Project.load(directory).compilerOptions(false).contains("-Amicronaut.typescript.loop.state.messages=false"));
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\", \"build\": { \"options\": [\"quiet\"] } } }");
        Project unreadable = Project.load(directory);
        assertTrue(assertThrows(IllegalStateException.class, () -> unreadable.compilerOptions(true)).getMessage().contains("[quiet]"));

        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\" } }");
        assertFalse(Project.load(directory).compilerOptions(true).stream().anyMatch(argument -> argument.startsWith("-Amicronaut.http.browser")));
        assertNull(Project.load(directory).web());
        assertNull(Project.load(directory).clientDirectory());

        // a project with a front end has the client in it, unless it names another directory
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\", \"web\": { \"directory\": \"web\" } } }");
        Project withFrontEnd = Project.load(directory);
        Path root = directory.toAbsolutePath().normalize();
        assertEquals(root.resolve("web"), withFrontEnd.web());
        assertEquals(root.resolve("web/generated"), withFrontEnd.clientDirectory());
        assertTrue(withFrontEnd.compilerOptions(true).contains("-Amicronaut.http.browser.client.directory=" + root.resolve("web/generated")));
        assertEquals(root.resolve(".micronaut/web"), withFrontEnd.webOutput());
        // development mode writes its bundles apart, where a build never packages them
        assertEquals(root.resolve(".micronaut/web-dev"), withFrontEnd.webOutput(true));
        IllegalStateException missing = assertThrows(IllegalStateException.class, withFrontEnd::esbuild);
        assertTrue(missing.getMessage().contains("npm install --save-dev esbuild"), missing.getMessage());

        Files.writeString(directory.resolve("package.json"),
            "{ \"micronaut\": { \"platform\": \"5.2.4\", \"web\": { \"directory\": \"web\" }, \"client\": { \"directory\": \"web/api\" } } }");
        assertEquals(root.resolve("web/api"), Project.load(directory).clientDirectory());
    }

    @Test
    void theExecutablesOfEsbuildAndOfTheCompilerAreThoseOfThePackageOfThisMachine() throws IOException {
        // the names npm gives the platforms in the names of their packages
        assertEquals("darwin", Project.platformOf("Mac OS X"));
        assertEquals("win32", Project.platformOf("Windows 11"));
        assertEquals("linux", Project.platformOf("Linux"));
        assertEquals("arm64", Project.cpuOf("aarch64"));
        assertEquals("arm64", Project.cpuOf("arm64"));
        assertEquals("x64", Project.cpuOf("amd64"));

        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\", \"web\": { \"directory\": \"web\" } } }");
        String platform = Project.platformOf(System.getProperty("os.name", ""));
        Path installed = directory.resolve("node_modules/@esbuild/" + platform + "-" + Project.cpuOf(System.getProperty("os.arch", "")));
        Path esbuild = platform.equals("win32") ? installed.resolve("esbuild.exe") : installed.resolve("bin/esbuild");
        Files.createDirectories(esbuild.getParent());
        Files.writeString(esbuild, "");
        assertEquals(esbuild.toAbsolutePath().normalize(), Project.load(directory).esbuild().toAbsolutePath().normalize());
    }

    @Test
    void theTestsAreInADirectoryOfTheirOwnWhichTheCompilerOfTheApplicationIsTold() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\", \"sources\": { \"typescriptTest\": \"spec\" } } }");
        // the compiler is the one of the package of the platform, whichever the test runs on
        for (String platform : List.of("darwin-arm64", "darwin-x64", "linux-arm64", "linux-x64", "win32-arm64", "win32-x64")) {
            Path lib = Files.createDirectories(directory.resolve("node_modules/@typescript/typescript-" + platform + "/lib"));
            Files.writeString(lib.resolve(platform.startsWith("win32") ? "tsc.exe" : "tsc"), "");
        }
        Project project = Project.load(directory);
        Path tests = directory.toAbsolutePath().normalize().resolve("spec");
        List<String> application = project.compilerOptions(true);
        assertEquals(List.of("--tests-in", tests.toString()), application.subList(application.size() - 2, application.size()));
        assertEquals(application.subList(0, application.size() - 2), project.compilerOptions(false));
        assertEquals("--tsc", application.getFirst());

        for (String sources : List.of("{ \"typescript\": \"app\", \"typescriptTest\": \"app\" }", "{ \"typescriptTest\": \"src/test\" }",
            "{ \"typescript\": \"test/app\" }", "{ \"typescript\": \"app/../test\" }")) {
            Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\", \"sources\": " + sources + " } }");
            String refused = assertThrows(IllegalArgumentException.class, () -> Project.load(directory)).getMessage();
            assertTrue(refused.contains("the tests are in a directory of their own") && refused.endsWith("of which one is in the other"), refused);
        }
        // beside each other they are two directories, whatever their names begin with
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\", \"sources\": { \"typescript\": \"src\", \"typescriptTest\": \"src-test\" } } }");
        assertEquals(directory.toAbsolutePath().normalize().resolve("src-test"), Project.load(directory).tests());
    }

    @Test
    void theSourcesOfTheApplicationAreCompiledWithWhatTheConfigurationSwitchesOnForTheProcessors() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Path configuration = Files.createDirectories(directory.resolve("resources")).resolve("application.json");
        Files.writeString(configuration, "{\"micronaut\": {\"security\": {\"enabled\": true}}}");
        Project project = Project.load(directory);

        assertTrue(project.sourceOptions(true).contains("-Amicronaut.security.enabled=true"), project.sourceOptions(true).toString());
        // the tests are compiled with no options of the processors
        assertFalse(project.sourceOptions(false).contains("-Amicronaut.security.enabled=true"));

        // a configuration that cannot be read is said where the sources are compiled
        Files.write(configuration, new byte[] {'{', (byte) 0xC3, (byte) 0x28, '}'});
        assertThrows(UncheckedIOException.class, () -> project.sourceOptions(true));
    }

    @Test
    void aDependencyNoPackageIsInstalledUnderIsNone() throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            {
              "name": "shop",
              "dependencies": { "zod": "^4.1.0", "../../outside": "1.0.0", "@acme/codec": "1.0.0", "@acme/../../outside": "1.0.0" },
              "devDependencies": { "vitest": "^5.1.0", "..": "1.0.0", "C:outside": "1.0.0" },
              "micronaut": { "platform": "5.2.4" }
            }
            """);
        Project project = Project.load(directory);
        assertEquals(List.of("zod", "@acme/codec"), project.npmDependencies());
        assertEquals(List.of("vitest"), project.npmDevelopment());
    }

    @Test
    void theTestsHaveTheDevelopmentDependenciesTheyImport() throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            {
              "name": "shop",
              "dependencies": { "zod": "^4.1.0" },
              "devDependencies": {
                "vitest": "^5.1.0", "typescript": "7.1.0", "prettier": "^3.0.0", "test-kit": "1.0.0",
                "@acme/fixtures": "2.0.0", "@acme/unused": "2.0.0", "lazy-kit": "1.0.0", "old-kit": "1.0.0"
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
            // formatted with "prettier", as import x from "prettier" would say
            /* and never
               import y from "@acme/unused"; */
            import type { Options } from "typescript";
            export type { Unused } from "@acme/unused";
            const address = "https://example.com/a//b"; const old = require("old-kit");
            """);
        Files.writeString(directory.resolve("spec/notes.txt"), "import x from \"prettier\";\n");

        Project project = Project.load(directory);

        // what the application needs, then of the development dependencies those a test imports, by their names
        // what a comment names and what is imported for its types alone is not loaded, and what is required is
        assertEquals(List.of("zod", "vitest", "test-kit", "@acme/fixtures", "lazy-kit", "old-kit"), project.testPackages());
        assertEquals(List.of("zod"), project.npmDependencies());
        assertEquals(Set.of("a", "b"), Project.imports("import type from \"a\"; // import c from \"c\"\nconst text = '// not a comment'; import \"b\";"));
    }

    @Test
    void aStringEndsWithItsLineAndATemplateAndABlockCommentDoNot() {
        // a string that is not closed ends at the end of its line, and a comment on the next line is one
        assertEquals(Set.of("a"), Project.imports("const s = 'open\n// import \"c\"\nimport \"a\";"));
        // a template runs over lines, and its text is neither a comment nor an import
        assertEquals(Set.of("a"), Project.imports("const t = `open\n// import \"c\"\n`; import \"a\";"));
        // a template with nothing interpolated names a module where import() or require() is called with it, and
        // nowhere else; one that interpolates names none that can be known
        assertEquals(Set.of("test-kit", "@acme/fixtures", "a"), Project.imports(
            "const kit = await import(`test-kit`); const f = require( `@acme/fixtures` ); const t = `plain`; await import(`kit-${name}`); import \"a\";"));
        // however much space is between the call and the template
        assertEquals(Set.of("far-kit"), Project.imports("const kit = await import(" + " ".repeat(80) + "\n    `far-kit`);"));
        // what a template interpolates is code, in a template it interpolates as well, braces and all
        assertEquals(Set.of("d", "e", "a"), Project.imports(
            "const t = `x ${await import(\"d\")} import \"c\" ${`in ${{ k: require(\"e\") }.k} \\` import \"f\"`}`; import \"a\";"));
        // a template that is not closed takes the rest of the source
        assertEquals(Set.of(), Project.imports("const t = `open ${1} import \"a\";"));
        // a block comment that is not closed takes the rest of the source, and one that is stands for a space
        assertEquals(Set.of(), Project.imports("/* open\nimport \"a\";"));
        assertEquals(Set.of("a"), Project.imports("import/* between */\"a\"; const half = 1 /"));
        // an escaped quote does not end a string
        assertEquals(Set.of("b"), Project.imports("const q = \"\\\"// still a string\"; import \"b\";"));
    }

    @Test
    void aBraceInARegularExpressionClosesNoInterpolationAndASlashAfterAValueDivides() {
        // the brace in the regular expression is no end of the interpolation: what follows it is still code
        assertEquals(Set.of("formatter", "a"), Project.imports(
            "const t = `${/[}]/.test(value) ? require(\"formatter\").format(value) : value}`; import \"a\";"));
        // what a regular expression holds is not imported, nor is it a comment; a slash in a class ends nothing
        assertEquals(Set.of("b"), Project.imports("const r = /import \"x\"|[/]{2}/g; import \"b\";"));
        assertEquals(Set.of("c"), Project.imports("function f(v) { return /}/.test(v); }\nimport \"c\";"));
        // after a value a slash divides, and a brace after it is code
        assertEquals(Set.of("d"), Project.imports("const t = `${total / 2} and ${count / 4}`; import \"d\";"));
        // as it does after an increment or a decrement of a value, and what is between two such slashes is code
        assertEquals(Set.of("scale"), Project.imports("const r = count++ / require(\"scale\").factor / 2;"));
        assertEquals(Set.of("scale"), Project.imports("const r = count-- / require(\"scale\").factor / 2;"));
        // but an increment followed by a plus is an operator, and the brace of the regular expression after it ends
        // no interpolation
        assertEquals(Set.of("scale"), Project.imports("const t = `${count+++/[}]/.source.length + require(\"scale\").factor}`;"));
        assertEquals(Set.of("scale"), Project.imports("const t = `${count---/[}]/.source.length + require(\"scale\").factor}`;"));
        // and after a single plus or minus it starts a regular expression
        assertEquals(Set.of("e"), Project.imports("const r = 1 + /require(\"x\")/.source.length; import \"e\";"));
    }

    @Test
    void theNameOfTheJarIsAFileOfTheDirectoryItIsWrittenInto() throws IOException {
        for (String[] named : new String[][] {
            {"shop", "1.0.0", "shop-1.0.0.jar"},
            {"@acme/shop", "1.0.0-beta.1+build.5", "acme-shop-1.0.0-beta.1+build.5.jar"},
            {"shop", "../../../outside", "shop-..-..-..-outside.jar"},
            {"..", "..", "---.jar"},
            {"a b", "1/2\\3", "a-b-1-2-3.jar"}}) {
            Files.writeString(directory.resolve("package.json"), "{ \"name\": " + quoted(named[0]) + ", \"version\": " + quoted(named[1]) + ", \"micronaut\": {} }");
            String jar = Project.load(directory).jarName();
            assertEquals(named[2], jar);
            assertEquals(directory.resolve("dist").toAbsolutePath().normalize(), directory.resolve("dist").resolve(jar).toAbsolutePath().normalize().getParent());
        }
    }

    private static String quoted(String text) {
        return "\"" + text.replace("\\", "\\\\") + "\"";
    }

    @Test
    void aProjectIsStartedAgainForItsDependenciesAndSettingsAndNotForItsScripts() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"shop\", \"scripts\": { \"dev\": \"micronaut dev\" }, \"dependencies\": { \"zod\": \"1\" }, \"micronaut\": { \"platform\": \"5.2.4\" } }");
        String described = Project.load(directory).described();
        Files.writeString(directory.resolve("package.json"), "{\n  \"micronaut\": { \"platform\": \"5.2.4\" },\n  \"dependencies\": { \"zod\": \"1\" },\n  \"scripts\": { \"dev\": \"micronaut dev --timings\", \"lint\": \"eslint\" },\n  \"name\": \"shop\", \"description\": \"A shop\"\n}");
        assertEquals(described, Project.load(directory).described());
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"shop\", \"dependencies\": { \"zod\": \"1\", \"left-pad\": \"1\" }, \"micronaut\": { \"platform\": \"5.2.4\" } }");
        assertFalse(described.equals(Project.load(directory).described()));
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"shop\", \"dependencies\": { \"zod\": \"1\" }, \"micronaut\": { \"platform\": \"5.2.4\", \"dependencies\": { \"runtime\": [\"io.micronaut.validation:micronaut-validation\"] } } }");
        assertFalse(described.equals(Project.load(directory).described()));
    }

    @Test
    void theResourcesOfAProjectAreItsOwnAndTheOnesItAdds() throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            { "name": "shop", "dependencies": { "zod": "1" }, "micronaut": { "sources": {
                "additionalResources": ["static", "absent"], "additionalTestResources": ["fixtures"] } } }
            """);
        for (String made : List.of("resources", "static", "test-resources", "fixtures", "node_modules/zod", "node_modules/zod-core", "node_modules/@acme/deep")) {
            Files.createDirectories(directory.resolve(made));
        }
        Project project = Project.load(directory);
        Path root = directory.toAbsolutePath().normalize();
        assertEquals(List.of(root.resolve("resources"), root.resolve("static")), project.resourceRoots());
        assertEquals(List.of(root.resolve("test-resources"), root.resolve("fixtures")), project.testResourceRoots());

        // what is installed for a package: what it depends on, and that in turn
        Files.writeString(directory.resolve("node_modules/zod/package.json"), "{ \"name\": \"zod\", \"dependencies\": { \"zod-core\": \"1\" }, \"peerDependencies\": { \"absent\": \"1\" } }");
        Files.writeString(directory.resolve("node_modules/zod-core/package.json"), "{ \"name\": \"zod-core\", \"optionalDependencies\": { \"@acme/deep\": \"1\" } }");
        Files.writeString(directory.resolve("node_modules/@acme/deep/package.json"), "not JSON");
        assertEquals(Set.of("zod", "zod-core", "absent", "@acme/deep"), project.installedFor(List.of("zod")));
    }

    @Test
    void handlesInlineTypesNonImportStringsPnpmSiblingBinariesAndResourceContainment() throws IOException {
        assertEquals(
            Set.of("mixed", "real-req", "arktype"),
            Project.imports("""
                import { type OnlyA, type OnlyB } from "ignored-types";
                import { type as schema } from "arktype";
                import { type as as Named, type as, type Kind as Other } from "only-types";
                import { type OnlyC, valueD } from "mixed";
                const msg = 'select * from "fake-sql"';
                const txt = "import x from 'not-imported'";
                const req = require("real-req");
                """));

        // Resource escape outside project directory is rejected
        Files.writeString(directory.resolve("app/package.json").getParent() != null ? Files.createDirectories(directory.resolve("app")).resolve("package.json") : directory.resolve("package.json"),
            "{ \"micronaut\": { \"platform\": \"5.2.6\", \"sources\": { \"additionalResources\": [\"../outside\"] } } }");
        assertThrows(IllegalArgumentException.class, () -> Project.load(directory.resolve("app")).resourceRoots());

        // Pnpm sibling optional dependency lookup for esbuild & tsc
        Path pnpmApp = Files.createDirectories(directory.resolve("pnpm-app"));
        Files.writeString(pnpmApp.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.6\" } }");
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String platform = os.contains("mac") ? "darwin" : os.contains("win") ? "win32" : "linux";
        String arch = System.getProperty("os.arch", "");
        String cpu = arch.equals("aarch64") || arch.equals("arm64") ? "arm64" : "x64";
        Path pnpmStore = Files.createDirectories(pnpmApp.resolve("node_modules/.pnpm/esbuild@1.0/node_modules/esbuild"));
        Path esbuildBin = Files.createDirectories(pnpmStore.getParent().resolve("@esbuild/" + platform + "-" + cpu + (platform.equals("win32") ? "" : "/bin")))
            .resolve(platform.equals("win32") ? "esbuild.exe" : "esbuild");
        Files.writeString(esbuildBin, "");
        Files.createSymbolicLink(pnpmApp.resolve("node_modules/esbuild"), pnpmStore);

        Project loadedPnpm = Project.load(pnpmApp);
        assertEquals(esbuildBin.toRealPath(), loadedPnpm.esbuild().toRealPath());
    }

    @Test
    void theCompilerIsTheOneNpmOrPnpmInstalledAndIsSaidToBeMissingWhereNeitherDid() throws IOException {
        assumeTrue(System.getenv("MICRONAUT_TYPESCRIPT_TSC") == null, "the environment names the compiler");
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.4\" } }");
        String platform = Project.platformOf(System.getProperty("os.name", ""));
        String relative = "@typescript/typescript-" + platform + "-" + Project.cpuOf(System.getProperty("os.arch", ""));
        String binary = "lib/" + (platform.equals("win32") ? "tsc.exe" : "tsc");

        Project none = Project.load(directory);
        IllegalStateException missing = assertThrows(IllegalStateException.class, () -> none.tsc(true));
        assertTrue(missing.getMessage().startsWith("The TypeScript compiler is not installed: " + directory.resolve("node_modules").resolve(relative).resolve(binary)),
            missing.getMessage());
        assertTrue(assertThrows(IllegalStateException.class, none::tsc).getMessage().endsWith("the project needs the typescript package among its devDependencies."));

        // pnpm links typescript from its store, beside the package of the platform
        Path store = Files.createDirectories(directory.resolve("node_modules/.pnpm/typescript@7.1.0/node_modules/typescript"));
        Path linked = store.getParent().resolve(relative).resolve(binary);
        Files.createDirectories(linked.getParent());
        Files.writeString(linked, "");
        Files.createSymbolicLink(directory.resolve("node_modules/typescript"), store);
        assertEquals(linked.toRealPath(), Project.load(directory).tsc(true).toRealPath());

        // npm installs the package of the platform at the top
        Path installed = directory.resolve("node_modules").resolve(relative).resolve(binary);
        Files.createDirectories(installed.getParent());
        Files.writeString(installed, "");
        assertEquals(installed.toRealPath(), Project.load(directory).tsc(true).toRealPath());
        assertEquals(installed.toRealPath(), Project.load(directory).tsc().toRealPath());
    }

    @Test
    void aProjectIsTheSameAsAnotherReadOfItsFileUntilTheFileSaysSomethingElse() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Project project = Project.load(directory);
        Project again = Project.load(directory);
        assertEquals(project, project);
        assertEquals(project, again);
        assertEquals(project.hashCode(), again.hashCode());
        assertNotEquals(project, "shop");
        assertEquals("Project[directory=" + project.directory() + ", name=shop, version=1.0.0]", project.toString());

        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"shop\", \"version\": \"1.1.0\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        assertNotEquals(project, Project.load(directory));
    }
}
