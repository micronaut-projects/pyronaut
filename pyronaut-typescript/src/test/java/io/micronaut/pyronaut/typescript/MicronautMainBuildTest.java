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

import io.micronaut.context.typescript.TypeScriptApplication;
import io.micronaut.pyronaut.config.model.PyronautHome;
import io.micronaut.pyronaut.toolchain.JavaToolchain;
import io.micronaut.testresources.server.TestResourcesService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.Reader;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The commands that start the tools and the application, on a project whose dependencies were resolved before, with
 * classes of the tests standing in for the compile tool, the tool of the npm packages and the application.
 */
class MicronautMainBuildTest {

    @TempDir
    Path directory;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private PrintStream originalErr;
    private Path project;
    private Path localRepository;

    @BeforeEach
    void prepareProject() throws IOException, URISyntaxException {
        // the tools run with a GraalVM, which the command finds as it would for a user
        assumeTrue(JavaToolchain.ofThisMachine(line -> { }).find(JavaToolchain.JAVA_VERSION).isPresent(), "no GraalVM to run the tools with");
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));

        project = directory.resolve("shop").toAbsolutePath().normalize();
        localRepository = Files.createDirectories(directory.resolve("m2")).toAbsolutePath().normalize();
        Files.createDirectories(project);
        Files.writeString(project.resolve(Project.FILE_NAME), """
            {
              "name": "shop",
              "version": "1.0.0",
              "dependencies": { "zod": "^4.1.0" },
              "devDependencies": { "vitest": "^5.1.0" },
              "micronaut": {
                "repositories": ["mavenCentral"],
                "sources": { "typescript": "src", "typescriptTest": "test" }
              }
            }
            """);
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("src/main.ts"), "export {}\n");
        Files.createDirectories(project.resolve("test/api"));
        Files.writeString(project.resolve("test/books.test.ts"), "");
        Files.writeString(project.resolve("test/api/orders-v2.spec.ts"), "");
        Files.writeString(project.resolve("test/README.md"), "");
        Files.createDirectories(project.resolve("resources"));
        Files.writeString(project.resolve("resources/application.json"), "{}\n");
        Path tsc = project.resolve("node_modules/@typescript/typescript-" + platform() + "-" + cpu() + "/lib/" + (platform().equals("win32") ? "tsc.exe" : "tsc"));
        Files.createDirectories(tsc.getParent());
        Files.writeString(tsc, "");
        for (String name : List.of("zod", "vitest")) {
            Files.createDirectories(project.resolve("node_modules").resolve(name));
            Files.writeString(project.resolve("node_modules").resolve(name).resolve("package.json"), "{\"name\": \"" + name + "\"}");
        }

        // resolved before: the tools run on the class path of these tests, the application on the classes that
        // stand in for it, and development mode on nothing it can start with
        Path empty = Files.createDirectories(directory.resolve("empty"));
        Path testClasses = Path.of(TypeScriptApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        // the tools that stand in for the compiler and npm use only the JDK: the absolute directory of these test
        // classes is all they need, whatever class loader or working directory the tests run with
        writeClasspath("build", List.of(testClasses.toString()));
        writeClasspath("runtime", List.of(testClasses.toString()));
        writeClasspath("development-runtime", List.of(empty.toString()));
        writeClasspath("test", List.of(empty.toString()));
        // the stamp is of the settings the command resolves with, and it leaves out the snapshots of Sonatype on its
        // first resolution in this JVM
        if (System.getProperty("pyronaut.sonatype.snapshots.enabled") == null && System.getenv("PYRONAUT_SONATYPE_SNAPSHOTS") == null) {
            System.setProperty("pyronaut.sonatype.snapshots.enabled", "false");
        }
        // the sources of the libraries an editor shows the documentation of
        Path resolved = project.resolve(".micronaut/resolved");
        Files.writeString(resolved.resolve("runtime.sources"), "\n");
        Files.writeString(resolved.resolve("test.sources"), "\n");
        stamp(List.of("build", "runtime", "development-runtime", "test"));
    }

    // what was resolved stands: the stamp is of the class paths of the scopes and of the sources of the libraries
    private void stamp(List<String> scopes) throws IOException {
        String[] options = {"sync", "--offline"};
        Path resolved = project.resolve(".micronaut/resolved");
        List<Path> lists = Stream.concat(scopes.stream().map(scope -> resolved.resolve(scope + ".classpath")),
            Stream.of("runtime", "test").map(scope -> resolved.resolve(scope + ".sources"))).toList();
        Project loaded = Project.load(project);
        Files.writeString(resolved.resolve("sync.sha256"), DependencySync.resolutionStamp(loaded, Libraries.of(loaded), CliOptions.parse(options),
            project.resolve("micronaut.lock"), localRepository, lists));
    }

    @AfterEach
    void restoreOutput() {
        if (originalOut != null) {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    @Test
    void theStampOfASyncIsOfTheProjectItResolvedEvenWhereItsFileChangedSince() throws IOException {
        CliOptions options = CliOptions.parse(new String[] {"sync", "--offline"});
        Path lock = project.resolve("micronaut.lock");
        List<Path> lists = Stream.of("build", "runtime", "development-runtime", "test").map(scope -> project.resolve(".micronaut/resolved").resolve(scope + ".classpath")).toList();
        Project resolved = Project.load(project);
        String before = DependencySync.resolutionStamp(resolved, Libraries.of(resolved), options, lock, localRepository, lists);

        // a dependency added while the sync downloads: the stamp it writes is of what it resolved, so the next sync
        // resolves the new dependency
        Path file = project.resolve(Project.FILE_NAME);
        Files.writeString(file, Files.readString(file).replace("\"zod\": \"^4.1.0\"", "\"zod\": \"^4.1.0\", \"added\": \"1.0.0\""));
        assertEquals(before, DependencySync.resolutionStamp(resolved, Libraries.of(resolved), options, lock, localRepository, lists));
        assertNotEquals(before, DependencySync.resolutionStamp(Project.load(project), Libraries.of(Project.load(project)), options, lock, localRepository, lists));
    }

    @Test
    void aSyncAfterAVersionOverrideChangedResolvesAgain() throws IOException {
        String previous = System.getProperty(PyronautHome.PROPERTY);
        Path home = Files.createDirectories(directory.resolve("home"));
        Path settings = home.resolve("settings.toml");
        System.setProperty(PyronautHome.PROPERTY, home.toString());
        try {
            Files.writeString(settings, "[maven.version-overrides]\n\"io.micronaut:micronaut-core\" = \"5.3.0\"\n");
            stamp(List.of("build", "runtime", "development-runtime", "test"));
            command("sync", "--timings");
            assertTrue(err().contains("[micronaut] dependencies (as resolved before) in "), this::err);

            // the override changes what is resolved: the class paths of before are not used again, and the resolver,
            // offline in an empty repository, says what it could not download
            Files.writeString(settings, "[maven.version-overrides]\n\"io.micronaut:micronaut-core\" = \"5.3.1\"\n");
            assertNotEquals(0, command("sync", "--timings"));
            assertFalse(err().contains("(as resolved before)"), this::err);
            assertTrue(err().contains("Dependency resolution failed for scope"), this::err);
            assertTrue(err().contains("in offline mode"), this::err);
        } finally {
            if (previous == null) {
                System.clearProperty(PyronautHome.PROPERTY);
            } else {
                System.setProperty(PyronautHome.PROPERTY, previous);
            }
        }
    }

    @Test
    void syncCompilesTheSourcesAndWritesTheConfigurationAnEditorReads() throws IOException {
        assertEquals(0, command("sync", "--timings"), this::err);

        assertTrue(err().contains("[micronaut] dependencies (as resolved before) in "), this::err);
        assertTrue(err().contains("[micronaut] sources compiled in "), this::err);
        assertEquals("{\n  \"extends\": \"./.micronaut/work/main/tsconfig.editor.json\"\n}\n", Files.readString(project.resolve("tsconfig.json")));
        List<String> arguments = Files.readAllLines(project.resolve(".micronaut/work/main/arguments.txt"));
        assertEquals(project.resolve("src").toString(), arguments.get(arguments.indexOf("--sources") + 1));
        assertEquals(project.resolve("node_modules").toString(), arguments.get(arguments.indexOf("--node-modules") + 1));

        // a configuration of the project's own is left alone
        Files.writeString(project.resolve("tsconfig.json"), "{}");
        assertEquals(0, command("sync"));
        assertEquals("{}", Files.readString(project.resolve("tsconfig.json")));
    }

    @Test
    void syncWritesTheSchemaOfTheConfigurationAndNamesItInTheConfigurationInJson() throws IOException, URISyntaxException {
        // a module of the runtime class path that describes what it is configured with
        Path module = directory.resolve("module");
        Path schemas = Files.createDirectories(module.resolve("META-INF/micronaut-configuration-schemas"));
        Files.writeString(schemas.resolve("greeting.json"), """
            {"x-micronaut": {"prefix": "greeting"}, "type": "object", "properties": {"word": {"type": "string"}}}
            """);
        Path testClasses = Path.of(TypeScriptApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        writeClasspath("runtime", List.of(testClasses.toString(), module.toString()));
        stamp(List.of("build", "runtime", "development-runtime", "test"));

        assertEquals(0, command("sync"), this::err);
        Path schema = project.resolve(".micronaut/schemas/micronaut-application.schema.json");
        assertTrue(Files.readString(schema).contains("\"greeting\""));
        assertTrue(Files.readString(project.resolve("resources/application.json"))
            .startsWith("{\n  \"$schema\": \"../.micronaut/schemas/micronaut-application.schema.json\""));
        assertTrue(err().contains("[micronaut] " + Path.of("resources", "application.json") + " names the schema of its configuration now"), this::err);

        // and named once
        assertEquals(0, command("sync"), this::err);
        assertFalse(err().contains("names the schema of its configuration now"), this::err);
    }

    @Test
    void buildWritesTheJarOfTheApplicationAndCleanRemovesIt() throws IOException {
        assertEquals(0, command("build", "--timings"), this::err);

        Path jar = project.resolve("dist/shop-1.0.0.jar");
        assertTrue(Files.isRegularFile(jar));
        assertEquals("dist" + File.separator + "shop-1.0.0.jar", out().trim());
        assertTrue(err().contains("warning: zod: index.js needs the module fs of Node.js"), this::err);
        assertTrue(err().contains("[micronaut] jar written in "), this::err);
        Path packages = project.resolve(".micronaut/npm/main/packages.txt");
        assertEquals(List.of("zod"), Files.readAllLines(packages));

        // the npm packages did not change: their modules are not written again
        Files.delete(packages);
        assertEquals(0, command("build"));
        assertFalse(Files.exists(packages));

        assertEquals(0, command("clean"));
        assertFalse(Files.exists(project.resolve("dist")));
        assertFalse(Files.exists(project.resolve(".micronaut")));
    }

    @Test
    void aJarThatIsAsItWasIsNotWrittenAgainAndAnApplicationIsNoLibrary() throws IOException {
        assertEquals(0, command("build"), this::err);
        assertEquals(0, command("build", "--timings"), this::err);
        assertTrue(err().contains("[micronaut] jar (as written before) in "), this::err);
        assertEquals("dist" + File.separator + "shop-1.0.0.jar", out().trim());

        assertEquals(8, command("build", "--format", "library"));
        assertTrue(err().contains("micronaut: A library says so in its package.json"), this::err);
    }

    @Test
    void aLibraryIsAJarOfItsOwnClassesAndIsBuiltAsNothingElse() throws IOException {
        Path description = project.resolve(Project.FILE_NAME);
        Files.writeString(description, Files.readString(description).replace("\"repositories\": [\"mavenCentral\"],",
            "\"repositories\": [\"mavenCentral\"],\n    \"packaging\": { \"format\": \"library\" },"));
        stamp(List.of("build", "runtime", "development-runtime", "test"));

        assertEquals(0, command("build"), this::err);
        Path jar = project.resolve("dist/shop-1.0.0.jar");
        try (java.util.jar.JarFile written = new java.util.jar.JarFile(jar.toFile())) {
            assertEquals("shop", written.getManifest().getMainAttributes().getValue("Implementation-Title"));
            assertTrue(written.stream().noneMatch(entry -> entry.getName().endsWith("TypeScriptApplication.class")));
        }

        assertEquals(8, command("build", "--format", "fat-jar"));
        assertTrue(err().contains("micronaut: The project is a library, which is built as one: a jar of its own classes"), this::err);
    }

    @Test
    void buildAndRunHaveTheResourcesOfTheDirectoriesTheProjectAddsAndNotTheProjectItself() throws IOException {
        String described = Files.readString(project.resolve(Project.FILE_NAME));
        Files.writeString(project.resolve(Project.FILE_NAME), described.replace("\"sources\": { ",
            "\"sources\": { \"additionalResources\": [\"shared\", \"\"], "));
        Files.writeString(Files.createDirectories(project.resolve("shared")).resolve("shared.txt"), "only here");
        stamp(List.of("build", "runtime", "development-runtime", "test"));

        assertEquals(0, command("run"), this::err);
        assertEquals(List.of("application.json", "shared.txt"), Files.readAllLines(project.resolve("resources-found.txt")));

        assertEquals(0, command("build"), this::err);
        try (java.util.zip.ZipFile jar = new java.util.zip.ZipFile(project.resolve("dist/shop-1.0.0.jar").toFile())) {
            // each directory of resources is a root of its own in the jar
            List<String> entries = jar.stream().map(java.util.zip.ZipEntry::getName).toList();
            assertTrue(entries.stream().anyMatch(name -> name.endsWith("/shared.txt")), entries::toString);
            assertFalse(entries.stream().anyMatch(name -> name.endsWith("/package.json") || name.endsWith("/src/main.ts")), entries::toString);
        }
    }

    @Test
    void runStartsTheApplicationWithItsArguments() throws IOException {
        assertEquals(0, command("run", "--", "--port", "8081"), this::err);

        assertEquals(List.of("--port", "8081"), Files.readAllLines(project.resolve("ran.txt")));
    }

    @Test
    void aDebuggerIsAttachedOnlyWithTheGraalVmOfTheApplication() throws IOException {
        // the application of these tests runs on classes that stand in for it, without the polyglot API
        assertEquals(8, command("run", "--inspect-brk=9300"));
        assertTrue(err().contains("micronaut: The application has no GraalVM on its class path that an inspector could be added for"), this::err);
    }

    @Test
    void aCompilationThatFailsEndsTheCommandWithItsStatus() throws IOException {
        Files.writeString(project.resolve("src/exit-status"), "3");
        Files.writeString(project.resolve("src/said"), "src/app/books.ts(3,5): error TS2304: Cannot find name 'shelf'.\n");

        // sync says the sources do not compile and does not fail: npm runs it when the project is installed
        assertEquals(0, command("sync"));
        assertTrue(err().contains("The sources do not compile."), this::err);
        assertTrue(err().contains("Cannot find name 'shelf'"), this::err);
        // a compiler that failed of itself is no error of the sources, and fails sync, declarations of an earlier
        // run or not
        Files.writeString(project.resolve("src/said"), "Exception in thread \"main\" java.lang.IllegalStateException: no compiler service\n");
        assertEquals(3, command("sync"));
        assertFalse(err().contains("The sources do not compile."), this::err);
        Files.delete(project.resolve("src/said"));
        assertEquals(3, command("sync"));
        assertEquals(3, command("build"));
        assertEquals(3, command("run"));
        assertFalse(Files.exists(project.resolve("dist")));
    }

    @Test
    void aProjectWithoutSourcesSaysSo() throws IOException {
        try (Stream<Path> files = Files.walk(project.resolve("src"))) {
            for (Path file : files.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.delete(file);
            }
        }

        assertEquals(8, command("build"));
        assertTrue(err().contains("micronaut: The project has no sources: "), this::err);
    }

    @Test
    void developmentModeAndTheTestsDescribeTheProjectToTheLauncher() throws IOException {
        // the launcher cannot start without the development runtime, and the command ends with it
        assertNotEquals(0, command("dev"));
        assertTrue(Files.isRegularFile(project.resolve(".micronaut/dev/dev.properties")));

        // a run of the tests runs them once, and one that watches them runs them until it is stopped
        assertNotEquals(0, command("test"));
        assertEquals("true", testProperties().getProperty("micronaut.dev.test.once"));
        assertNotEquals(0, command("test", "--watch"));
        assertNull(testProperties().getProperty("micronaut.dev.test.once"));
        assertEquals(List.of("api.orders_v2_spec=test/api/orders-v2.spec.ts", "books_test=test/books.test.ts"),
            Files.readAllLines(project.resolve(".micronaut/test/test-sources.properties")));
        // the tests have Vitest among their npm packages, and hear nothing of its modules
        assertEquals(List.of("zod", "vitest"), Files.readAllLines(project.resolve(".micronaut/npm/test/packages.txt")));
        assertFalse(err().contains("warning: vitest"), this::err);
    }

    @Test
    void theTestsAreToldTheNameTheyAreSelectedByAndCoverageNeedsTheGraalVmOfTheApplication() throws IOException {
        // the launcher cannot start without the development runtime, and the command ends with it
        assertNotEquals(0, command("test", "--name", "lists books"));
        assertTrue(Files.isRegularFile(project.resolve(".micronaut/test/test.properties")));

        // the application of these tests runs on classes that stand in for it, without the polyglot API
        assertEquals(8, command("test", "--coverage"));
        assertTrue(err().contains("micronaut: The application has no GraalVM on its class path that the coverage tool could be added for"), this::err);
    }

    @Test
    void syncCompilesTheTestsForAnEditorAndSaysWhereTheyDoNotCompile() throws IOException {
        assertEquals(0, command("sync"), this::err);

        // the tests are compiled against the classes of the application, and have a configuration an editor reads
        List<String> arguments = Files.readAllLines(project.resolve(".micronaut/work/test/arguments.txt"));
        assertEquals(project.resolve("test").toString(), arguments.get(arguments.indexOf("--sources") + 1));
        assertFalse(arguments.contains("--tests-in"), arguments::toString);
        assertEquals(MicronautMain.testConfiguration(project.resolve("test"), project.resolve("src"), project.resolve(".micronaut/work/test/tsconfig.editor.json")),
            Files.readString(project.resolve("test/tsconfig.json")));

        Files.writeString(project.resolve("test/exit-status"), "2");
        Files.writeString(project.resolve("test/said"), "test/books.test.ts(3,5): error TS2304: Cannot find name 'shelf'.\n");
        assertEquals(0, command("sync"));
        assertTrue(err().contains("The tests do not compile."), this::err);
        // a compiler that failed of itself fails sync here as well, declarations of an earlier run or not
        Files.writeString(project.resolve("test/said"), "Exception in thread \"main\" java.lang.IllegalStateException: no compiler service\n");
        assertEquals(2, command("sync"));
        assertFalse(err().contains("The tests do not compile."), this::err);

        // for sources that are elsewhere now, what was written is written again, and what the project changed is not
        Path tests = project.resolve("test/tsconfig.json");
        String expected = Files.readString(tests);
        String moved = MicronautMain.testConfiguration(project.resolve("test"), project.resolve("before"), project.resolve(".micronaut/work/test/tsconfig.editor.json"));
        Path record = EditorConfiguration.writtenLast(Project.load(project), tests);
        assertEquals(expected, Files.readString(record));
        for (String lines : List.of("\n", "\r\n")) {
            Files.writeString(record, moved);
            Files.writeString(tests, moved.replace("\n", lines));
            assertEquals(2, command("sync"));
            assertEquals(expected, Files.readString(tests));
            assertEquals(expected, Files.readString(record));
        }
        for (String own : List.of(moved, moved.replace("\"include\"", "\"exclude\": [\"fixtures\"],\n  \"include\""), "// ours\n" + moved, "{}")) {
            Files.writeString(tests, own);
            assertEquals(2, command("sync"));
            assertEquals(own, Files.readString(tests));
        }

        // nor one there is no record of, as after a clone, unless it is what is written now
        Files.delete(record);
        Files.writeString(tests, moved);
        assertEquals(2, command("sync"));
        assertEquals(moved, Files.readString(tests));
        assertFalse(Files.exists(record));
        Files.writeString(tests, expected);
        assertEquals(2, command("sync"));
        assertEquals(expected, Files.readString(record));

        // nor one in another directory of tests, which says what was written for the tests before but not by this command
        String description = Files.readString(project.resolve("package.json"));
        Path other = Files.createDirectories(project.resolve("integration")).resolve("tsconfig.json");
        Files.writeString(other, expected);
        Files.move(project.resolve("src"), project.resolve("app"));
        Files.writeString(project.resolve("package.json"), description.replace("\"typescript\": \"src\", \"typescriptTest\": \"test\"",
            "\"typescript\": \"app\", \"typescriptTest\": \"integration\""));
        stamp(List.of("build", "runtime", "development-runtime", "test"));
        assertEquals(0, command("sync"), this::err);
        assertEquals(expected, Files.readString(other));
        assertEquals(expected, Files.readString(tests));
        Files.move(project.resolve("app"), project.resolve("src"));
        deleteTree(project.resolve("integration"));
        Files.writeString(project.resolve("package.json"), description);
        stamp(List.of("build", "runtime", "development-runtime", "test"));

        // without Vitest the tests are not compiled, which is said
        deleteTree(project.resolve("node_modules/vitest"));
        assertEquals(0, command("sync"));
        assertTrue(err().contains("vitest is not installed"), this::err);
        assertFalse(err().contains("The tests do not compile."), this::err);

        // nor are they where there are none
        deleteTree(project.resolve("test"));
        assertEquals(0, command("sync"));
        assertFalse(err().contains("vitest is not installed"), this::err);
    }

    @Test
    void theCompileToolIsGivenTheSourcesOfTheLibrariesForTheirDocumentation() throws IOException {
        Path sources = directory.resolve("library-sources.jar");
        Files.writeString(project.resolve(".micronaut/resolved/runtime.sources"), sources + "\n\n");
        stamp(List.of("build", "runtime", "development-runtime", "test"));

        assertEquals(0, command("sync"), this::err);

        List<String> arguments = Files.readAllLines(project.resolve(".micronaut/work/main/arguments.txt"));
        assertEquals(sources.toString(), arguments.get(arguments.indexOf("--documentation") + 1));
        assertFalse(Files.readAllLines(project.resolve(".micronaut/work/test/arguments.txt")).contains("--documentation"));
    }

    @Test
    void theServerOfTestResourcesIsStartedOnceForTheCommandAndAnewForOtherSettings() throws IOException, URISyntaxException {
        // the server that stands in for that of test resources is among the classes of these tests
        writeClasspath("test-resources-server", List.of(Path.of(TestResourcesService.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString()));
        writeTestResources("{ \"enabled\": true }");
        Path settings = project.resolve(".micronaut/test-resources/test-resources.properties");

        // a command starts the server before the application, and stops it as it ends
        assertNotEquals(0, command("dev"));
        assertTrue(err().contains("[micronaut] test resources at http://localhost:"), this::err);
        assertFalse(Files.exists(settings));

        // development mode that starts again within the command keeps the server, unless its settings changed
        try (TestResourcesManager testResources = new TestResourcesManager()) {
            JvmCommand jvm = new JvmCommand(true, false);
            Project loaded = Project.load(project);
            List<String> first = testResources.properties(loaded, Libraries.of(loaded), jvm);
            assertTrue(Files.isRegularFile(settings));
            assertEquals(first, testResources.properties(loaded, Libraries.of(loaded), jvm));

            writeTestResources("{ \"enabled\": true, \"clientTimeout\": 90 }");
            loaded = Project.load(project);
            assertNotEquals(first, testResources.properties(loaded, Libraries.of(loaded), jvm));

            // and a project without test resources has the server stopped
            writeTestResources("{ \"enabled\": false }");
            loaded = Project.load(project);
            assertEquals(List.of(), testResources.properties(loaded, Libraries.of(loaded), jvm));
            assertFalse(Files.exists(settings));
        }
    }

    @Test
    void buildChecksTheFrontEndAndBundlesItIntoTheJar() throws IOException {
        Path web = frontEnd();
        Files.writeString(web.resolve("tsconfig.json"), "{}");
        Files.writeString(web.resolve("server.tsx"), "");
        Files.writeString(web.resolve("client.tsx"), "");

        assertEquals(0, command("build", "--timings"), this::err);
        assertTrue(err().contains("[micronaut] front end in "), this::err);
        // the pages are checked and nothing is written beside them, whatever their configuration says
        assertEquals(List.of("-p", web.toString(), "--noEmit"), Files.readAllLines(project.resolve("tsc-ran.txt")));
        Path bundles = project.resolve(".micronaut/web");
        List<String> server = Files.readAllLines(bundles.resolve(FrontEnd.SERVER_BUNDLE));
        assertTrue(server.containsAll(List.of(web.resolve("server.tsx").toString(), "--format=esm", "--define:process.env.NODE_ENV=\"production\"")),
            server::toString);
        List<String> browser = Files.readAllLines(bundles.resolve(FrontEnd.BROWSER_BUNDLE));
        assertTrue(browser.containsAll(List.of(web.resolve("client.tsx").toString(), "--format=iife", "--minify")), browser::toString);
        // the bundles are resources of the application
        try (JarFile jar = new JarFile(project.resolve("dist/shop-1.0.0.jar").toFile())) {
            List<String> entries = jar.stream().map(JarEntry::getName).toList();
            assertTrue(entries.stream().anyMatch(entry -> entry.endsWith("/" + FrontEnd.SERVER_BUNDLE)), entries::toString);
            assertTrue(entries.stream().anyMatch(entry -> entry.endsWith("/" + FrontEnd.BROWSER_BUNDLE)), entries::toString);
        }
        // a file of the project's resources by the name of a bundle does not stand in for the bundle: the bundles
        // are the first of the resources, and the first resource of a name is the one the application loads
        Path stale = project.resolve("resources").resolve(FrontEnd.BROWSER_BUNDLE);
        Files.createDirectories(stale.getParent());
        Files.writeString(stale, "stale\n");
        assertEquals(0, command("build"), this::err);
        try (JarFile jar = new JarFile(project.resolve("dist/shop-1.0.0.jar").toFile())) {
            JarEntry first = jar.stream().filter(entry -> entry.getName().endsWith("/" + FrontEnd.BROWSER_BUNDLE))
                .min(Comparator.comparing(JarEntry::getName)).orElseThrow();
            try (InputStream in = jar.getInputStream(first)) {
                assertTrue(new String(in.readAllBytes(), StandardCharsets.UTF_8).contains(web.resolve("client.tsx").toString()), first::getName);
            }
        }
        Files.delete(stale);

        // the stylesheet of the CSS the entry of the browser imports is a resource as well, and goes with the import
        Files.writeString(web.resolve("client.tsx"), "import './shelf.css';\n");
        assertEquals(0, command("build"), this::err);
        Path stylesheet = bundles.resolve("static/client.css");
        assertTrue(Files.isRegularFile(stylesheet));
        assertTrue(jarEntries().stream().anyMatch(entry -> entry.endsWith("/static/client.css")));
        Files.writeString(web.resolve("client.tsx"), "");
        assertEquals(0, command("build"), this::err);
        assertFalse(Files.exists(stylesheet));
        assertFalse(jarEntries().stream().anyMatch(entry -> entry.endsWith("/static/client.css")));
        assertTrue(Files.isRegularFile(bundles.resolve(FrontEnd.BROWSER_BUNDLE)));

        // dev, watching, bundled the pages while the entry imported CSS, and the import was taken away after it
        // stopped: what esbuild wrote as it watched, which no record has, goes with the next build as well
        Files.writeString(stylesheet, "body {}");
        assertEquals(0, command("build"), this::err);
        assertFalse(Files.exists(stylesheet));
        assertFalse(jarEntries().stream().anyMatch(entry -> entry.endsWith("/static/client.css")));

        // a bundle that fails leaves the one written before
        Files.writeString(web.resolve("esbuild-fails"), "");
        assertNotEquals(0, command("build"));
        assertTrue(Files.isRegularFile(bundles.resolve(FrontEnd.BROWSER_BUNDLE)));
        Files.delete(web.resolve("esbuild-fails"));

        // the bundle of an entry that was taken away goes with it
        Files.delete(web.resolve("client.tsx"));
        assertEquals(0, command("build"), this::err);
        assertTrue(Files.isRegularFile(bundles.resolve(FrontEnd.SERVER_BUNDLE)));
        assertFalse(Files.exists(bundles.resolve(FrontEnd.BROWSER_BUNDLE)));

        // pages that do not compile end a build and a run
        Files.writeString(web.resolve("tsc-fails"), "");
        assertEquals(2, command("build"));
        assertTrue(err().contains("[micronaut] The front end does not compile"), this::err);
        assertEquals(2, command("run"));
        assertFalse(Files.exists(project.resolve("ran.txt")));

        // and a front end that the project names is there
        deleteTree(web);
        assertEquals(8, command("build"));
        assertTrue(err().contains("micronaut: The front end of the project, web, is not there"), this::err);
    }

    @Test
    void developmentModeCompilesForTheClientOfThePagesAndGoesOnWhereThePagesDoNotCompile() throws IOException {
        Path web = frontEnd();
        Files.writeString(web.resolve("tsconfig.json"), "{}");
        Files.writeString(web.resolve("tsc-fails"), "");
        Files.writeString(web.resolve("client.tsx"), "");
        // the build writes the client the pages import from the routes, where it has the module that writes it
        Path classpath = project.resolve(".micronaut/resolved/build.classpath");
        List<String> build = new ArrayList<>(Files.readAllLines(classpath));
        build.add(Files.createDirectories(directory.resolve("micronaut-http-browser-client-5.0.0")).toString());
        writeClasspath("build", build);
        stamp(List.of("build", "runtime", "development-runtime", "test"));
        Path inputs = project.resolve(".micronaut/front-end-client.inputs");

        // a first bundle that fails: the directory of the bundles is among the resources of the application all the
        // same, which has the bundle once the page is fixed and esbuild writes it
        Files.writeString(web.resolve("esbuild-fails"), "");
        assertNotEquals(0, command("dev"));
        Path bundles = project.resolve(".micronaut/web-dev");
        assertFalse(Files.exists(bundles.resolve(FrontEnd.BROWSER_BUNDLE)));
        assertTrue(Files.isDirectory(bundles));
        assertTrue(Files.readString(project.resolve(".micronaut/dev/resources-other.argfile")).contains(bundles.toString()), this::err);
        // and on the class path before the project's own resources, as at run time
        List<String> reloadable = Files.readAllLines(project.resolve(".micronaut/dev/reloadable.argfile"));
        assertTrue(reloadable.indexOf(bundles.toString()) >= 0, reloadable::toString);
        assertTrue(reloadable.indexOf(bundles.toString()) < reloadable.indexOf(project.resolve("resources").toString()), reloadable::toString);
        Files.delete(web.resolve("esbuild-fails"));

        // the launcher cannot start without the development runtime, and the command ends with it
        assertNotEquals(0, command("dev"));
        assertTrue(err().contains("[micronaut] The front end does not compile"), this::err);
        // the client was missing, so the sources were compiled first and what they were is noted
        assertTrue(Files.readString(inputs).contains(project.resolve("src/main.ts").toString()));
        List<String> browser = Files.readAllLines(bundles.resolve(FrontEnd.BROWSER_BUNDLE));
        assertTrue(browser.containsAll(List.of("--define:process.env.NODE_ENV=\"development\"", "--sourcemap=inline")), browser::toString);
        assertFalse(browser.contains("--minify"), browser::toString);
        // nor are they the bundles a build packages
        assertFalse(Files.exists(project.resolve(".micronaut/web").resolve(FrontEnd.BROWSER_BUNDLE)));
    }

    @Test
    void theTestsOfThePagesRunOnNodeAndThoseOfAPageThatCallsTheApplicationStartIt() throws IOException, URISyntaxException {
        assumeTrue(nodeInstalled(), "no Node.js to run the tests of the pages on");
        Path web = frontEnd();
        Files.writeString(web.resolve("Shelf.test.tsx"), "");
        Files.writeString(web.resolve("Shelf.integration.test.tsx"), "");
        // Vitest notes what it was run with, and fails where the front end says so
        Files.writeString(project.resolve("node_modules/vitest/vitest.mjs"), """
            import { existsSync, writeFileSync } from 'node:fs';
            writeFileSync('vitest-ran.json', JSON.stringify({ args: process.argv.slice(2), url: process.env.MICRONAUT_APPLICATION_URL ?? null }));
            process.exit(existsSync('web/failing') ? 1 : 0);
            """);
        // the application the pages call runs with what its tests have
        Path testClasses = Path.of(TypeScriptApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        writeClasspath("test", List.of(testClasses.toString()));
        stamp(List.of("build", "runtime", "development-runtime", "test"));
        Path ran = project.resolve("vitest-ran.json");

        // a test of a page that was asked for runs alone, by its name in the front end, and without the application
        assertEquals(0, command("test", "--name", "adds", "web/Shelf.test.tsx"), this::err);
        String run = Files.readString(ran);
        assertTrue(run.contains("\"run\",\"--root\",\"" + web + "\",\"-t\",\"adds\",\"Shelf.test.tsx\"]"), run);
        assertTrue(run.contains("\"url\":null"), run);
        assertFalse(Files.exists(project.resolve("listened.txt")));

        // a test of a page that calls the application has it started in its test environment, and is told where; the
        // application serves the bundles the tests wrote, not those of a build
        Files.writeString(web.resolve("client.tsx"), "");
        assertEquals(0, command("test", "web/Shelf.integration.test.tsx"), this::err);
        run = Files.readString(ran);
        assertTrue(run.contains("\"url\":\"http://localhost:"), run);
        assertEquals("test", Files.readString(project.resolve("listened.txt")));
        String served = Files.readString(project.resolve("bundle-served.txt"));
        assertTrue(served.endsWith(".micronaut/web-dev/" + FrontEnd.BROWSER_BUNDLE), served);
        assertTrue(err().contains("[micronaut] Starting the application for the tests of the pages, which logs to "
            + Path.of(".micronaut", "test", "pages-application-" + ProcessHandle.current().pid(), "application.log")), this::err);

        // as it is where the start of its name is asked for, which Vitest runs it for
        Files.delete(project.resolve("listened.txt"));
        assertEquals(0, command("test", "web/Shelf"), this::err);
        run = Files.readString(ran);
        assertTrue(run.contains("\"Shelf\"]"), run);
        assertTrue(run.contains("\"url\":\"http://localhost:"), run);

        // the application runs with the options of its JVM the project names
        Path description = project.resolve(Project.FILE_NAME);
        String described = Files.readString(description);
        Files.writeString(description, described.replace("\"micronaut\": {\n", "\"micronaut\": {\n    \"jvm\": { \"options\": [\"-Dshop.marker=configured\"] },\n"));
        stamp(List.of("build", "runtime", "development-runtime", "test"));
        assertEquals(0, command("test", "web/Shelf.integration.test.tsx"), this::err);
        assertEquals("test\nconfigured", Files.readString(project.resolve("listened.txt")));
        Files.writeString(description, described);
        stamp(List.of("build", "runtime", "development-runtime", "test"));

        // a test that is asked for and is not there, as one that was taken away, fails the command
        Files.delete(ran);
        assertEquals(1, command("test", "web/Gone.test.tsx"));
        assertTrue(err().contains("[micronaut] No test of the pages is among " + Path.of("web", "Gone.test.tsx")), this::err);
        assertFalse(Files.exists(ran));

        // under --watch Vitest goes on and runs the tests again as they change
        assertEquals(0, command("test", "--watch", "web/Shelf.test.tsx"), this::err);
        assertTrue(Files.readString(ran).contains("\"args\":[\"watch\",\"--root\""), Files.readString(ran));

        // a test of a page that fails fails the command
        Files.writeString(web.resolve("failing"), "");
        assertEquals(1, command("test", "web"));
        Files.delete(web.resolve("failing"));

        // an application that does not start is said to, with the end of what it logged
        Files.writeString(project.resolve(".env"), TypeScriptApplication.FAIL + "=1\n");
        assertEquals(1, command("test", "web/Shelf.integration.test.tsx"));
        assertTrue(err().contains("[micronaut] The application did not start for the tests of the pages: "), this::err);
        assertTrue(err().contains("The application does not start: " + TypeScriptApplication.FAIL + " is set"), this::err);

        // without a selection the tests of the pages and those of the application run, and those of the
        // application, which cannot start here, end the command
        Files.delete(project.resolve(".env"));
        Files.delete(ran);
        assertNotEquals(0, command("test"));
        assertTrue(Files.readString(ran).contains("\"run\",\"--root\",\"" + web + "\"]"));
    }

    // A project whose front end is the directory web, with executables that stand in for esbuild and for the
    // compiler of TypeScript: esbuild writes what it was run with as the bundle, and the compiler fails where the
    // front end has a file tsc-fails
    private Path frontEnd() throws IOException {
        assumeFalse(platform().equals("win32"), "the executables that stand in for the tools are shell scripts");
        Path description = project.resolve(Project.FILE_NAME);
        Files.writeString(description, Files.readString(description).replace("\"micronaut\": {\n", "\"micronaut\": {\n    \"web\": { \"directory\": \"web\" },\n"));
        stamp(List.of("build", "runtime", "development-runtime", "test"));
        executable(project.resolve("node_modules/@esbuild/" + platform() + "-" + cpu() + "/bin/esbuild"), """
            #!/bin/sh
            # the bundle that is written again as its files change is written once, before
            case "$*" in *--watch=forever*) exit 0 ;; esac
            if [ -f "$(dirname "$1")/esbuild-fails" ]; then
              exit 1
            fi
            for argument in "$@"; do
              case "$argument" in --outfile=*) out="${argument#--outfile=}" ;; esac
            done
            mkdir -p "$(dirname "$out")"
            printf '%s\\n' "$@" > "$out"
            # an entry that imports CSS has its stylesheet written beside the bundle
            if grep -q css "$1"; then
              printf 'body {}\\n' > "${out%.*}.css"
            fi
            """);
        executable(project.resolve("node_modules/@typescript/typescript-" + platform() + "-" + cpu() + "/lib/tsc"), """
            #!/bin/sh
            # the checker that goes on as the pages change is started, and not followed here
            case "$*" in *--watch*) exit 0 ;; esac
            printf '%s\\n' "$@" > "$2/../tsc-ran.txt"
            if [ -f "$2/tsc-fails" ]; then
              exit 2
            fi
            """);
        return Files.createDirectories(project.resolve("web"));
    }

    private static void executable(Path file, String script) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, script);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private static boolean nodeInstalled() {
        try {
            return new ProcessBuilder("node", "--version").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void writeTestResources(String testResources) throws IOException {
        String described = Files.readString(project.resolve(Project.FILE_NAME));
        int start = described.indexOf("\"testResources\"");
        if (start >= 0) {
            described = described.substring(0, start) + described.substring(described.indexOf('\n', start) + 1);
        }
        Files.writeString(project.resolve(Project.FILE_NAME),
            described.replace("\"micronaut\": {\n", "\"micronaut\": {\n    \"testResources\": " + testResources + ",\n"));
        stamp(testResources.contains("true")
            ? List.of("build", "runtime", "development-runtime", "test", "test-resources-server")
            : List.of("build", "runtime", "development-runtime", "test"));
    }

    @Test
    void aNativeExecutableIsBuiltByTheNativeImageOfTheJdkWithWhatTheApplicationHas() throws IOException, InterruptedException {
        assumeFalse(platform().equals("win32"), "native-image stands in as a shell script");
        // no reachability metadata: none is resolved
        Path description = project.resolve(Project.FILE_NAME);
        Files.writeString(description, Files.readString(description).replace("\"repositories\": [\"mavenCentral\"],",
            "\"repositories\": [\"mavenCentral\"],\n    \"build\": { \"metadata\": { \"enabled\": false } },"));
        stamp(List.of("build", "runtime", "development-runtime", "test"));
        assertEquals(0, command("sync"), this::err);
        Path given = directory.resolve("native-image-arguments.txt");
        Path nativeImage = script(directory.resolve("graalvm/bin/native-image"), "cat \"${1#@}\" > '" + given + "'\n");
        Project loaded = Project.load(project);
        Libraries libraries = Libraries.of(loaded);
        JvmCommand jvm = new JvmCommand(true, false);
        CliOptions options = CliOptions.parse(new String[] {"build", "--offline", "--local-repository", localRepository.toString(), "--format", "native"});
        out.reset();

        assertEquals(0, BuildCommand.nativeExecutable(loaded, libraries, options, jvm, nativeImage, false), this::err);
        assertEquals("dist" + File.separator + "shop-1.0.0", out().trim());
        List<String> arguments = Files.readAllLines(given);
        assertEquals(project.resolve("dist/shop-1.0.0").toString(), arguments.get(arguments.indexOf("-o") + 1));
        assertEquals(Project.MAIN_CLASS, arguments.getLast());
        // the resources of the application are the image's, and the file of the arguments is removed
        assertTrue(Files.isRegularFile(project.resolve(".micronaut/native/resources/resource-config.json")));
        assertFalse(Files.exists(project.resolve(".micronaut/native-image.args")));

        // a native-image that fails ends the build with its status
        Path failing = script(directory.resolve("failing/bin/native-image"), "exit 4\n");
        out.reset();
        assertEquals(4, BuildCommand.nativeExecutable(loaded, libraries, options, jvm, failing, false));
        assertEquals("", out());

        Path missing = directory.resolve("jdk/bin/native-image");
        IllegalStateException none = assertThrows(IllegalStateException.class, () -> BuildCommand.nativeExecutable(loaded, libraries, options, jvm, missing, false));
        assertTrue(none.getMessage().startsWith("The JDK the application is built with has no native-image: "), none.getMessage());
    }

    @Test
    void anImageIsBuiltByTheContainerToolFromTheJarAndTheDockerfileBesideIt() throws IOException, InterruptedException {
        assumeFalse(platform().equals("win32"), "the container tool stands in as a shell script");
        assertEquals(0, command("build"), this::err);
        Path jar = project.resolve("dist/shop-1.0.0.jar");
        Path given = directory.resolve("container-tool-arguments.txt");
        Path listed = directory.resolve("container-tool-context.txt");
        Path tool = script(directory.resolve("bin/docker"), "printf '%s\\n' \"$@\" > '" + given + "'\nls \"$6\" > '" + listed + "'\n");
        Project loaded = Project.load(project);
        JvmCommand jvm = new JvmCommand(true, false);
        out.reset();

        assertEquals(0, BuildCommand.containerImage(loaded, jvm, jar, tool.toString()), this::err);
        String image = Packaging.imageName("shop", "1.0.0");
        assertEquals(List.of("build", "--tag", image, "--file"), Files.readAllLines(given).subList(0, 4));
        // the image is built from a directory of the jar and the Dockerfile alone, which is removed after
        assertEquals(List.of("Dockerfile", "shop-1.0.0.jar"), Files.readAllLines(listed));
        assertFalse(Files.exists(project.resolve(".micronaut/dist/image")));
        assertEquals(List.of("dist" + File.separator + "Dockerfile", image), out().lines().toList());

        IllegalStateException none = assertThrows(IllegalStateException.class, () -> BuildCommand.containerImage(loaded, jvm, jar, null));
        assertTrue(none.getMessage().startsWith("Neither docker nor podman is on the path, so no image was built."), none.getMessage());
    }

    // A program of the machine, as a shell script
    private static Path script(Path file, String body) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "#!/bin/sh\n" + body);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return file;
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.delete(file);
            }
        }
    }

    private List<String> jarEntries() throws IOException {
        try (JarFile jar = new JarFile(project.resolve("dist/shop-1.0.0.jar").toFile())) {
            return jar.stream().map(JarEntry::getName).toList();
        }
    }

    private Properties testProperties() throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(project.resolve(".micronaut/test/test.properties"))) {
            properties.load(reader);
        }
        return properties;
    }

    private int command(String... arguments) {
        out.reset();
        err.reset();
        String[] options = Stream.concat(Stream.of(arguments[0], "--offline", "--project-dir", project.toString(), "--local-repository", localRepository.toString()),
            Arrays.stream(arguments).skip(1)).toArray(String[]::new);
        return MicronautMain.run(options);
    }

    private void writeClasspath(String scope, List<String> entries) throws IOException {
        Path file = project.resolve(".micronaut/resolved").resolve(scope + ".classpath");
        Files.createDirectories(file.getParent());
        Files.write(file, entries);
    }

    private static String platform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            return "darwin";
        }
        return os.contains("win") ? "win32" : "linux";
    }

    private static String cpu() {
        String arch = System.getProperty("os.arch", "");
        return arch.equals("aarch64") || arch.equals("arm64") ? "arm64" : "x64";
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
