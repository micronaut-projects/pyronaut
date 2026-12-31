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
import java.io.PrintStream;
import java.io.Reader;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
        Files.writeString(resolved.resolve("sync.sha256"), MicronautMain.syncStamp(loaded, Libraries.of(loaded), MicronautMain.Options.parse(options),
            project.resolve("micronaut.lock"), localRepository, lists));
    }

    @AfterEach
    void restoreOutput() {
        MicronautMain.stopTestResources();
        if (originalOut != null) {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    @Test
    void theStampOfASyncIsOfTheProjectItResolvedEvenWhereItsFileChangedSince() throws IOException {
        MicronautMain.Options options = MicronautMain.Options.parse(new String[] {"sync", "--offline"});
        Path lock = project.resolve("micronaut.lock");
        List<Path> lists = Stream.of("build", "runtime", "development-runtime", "test").map(scope -> project.resolve(".micronaut/resolved").resolve(scope + ".classpath")).toList();
        Project resolved = Project.load(project);
        String before = MicronautMain.syncStamp(resolved, Libraries.of(resolved), options, lock, localRepository, lists);

        // a dependency added while the sync downloads: the stamp it writes is of what it resolved, so the next sync
        // resolves the new dependency
        Path file = project.resolve(Project.FILE_NAME);
        Files.writeString(file, Files.readString(file).replace("\"zod\": \"^4.1.0\"", "\"zod\": \"^4.1.0\", \"added\": \"1.0.0\""));
        assertEquals(before, MicronautMain.syncStamp(resolved, Libraries.of(resolved), options, lock, localRepository, lists));
        assertNotEquals(before, MicronautMain.syncStamp(Project.load(project), Libraries.of(Project.load(project)), options, lock, localRepository, lists));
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
        Path record = MicronautMain.writtenLast(Project.load(project), tests);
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

        assertNotEquals(0, command("dev"));
        assertTrue(err().contains("[micronaut] test resources at http://localhost:"), this::err);
        assertTrue(Files.isRegularFile(settings));
        String first = Files.readString(settings);

        // the tests of the same command use the server that runs
        assertNotEquals(0, command("test"));
        assertFalse(err().contains("[micronaut] test resources at"), this::err);
        assertEquals(first, Files.readString(settings));

        // a server of other settings is started anew
        writeTestResources("{ \"enabled\": true, \"clientTimeout\": 90 }");
        assertNotEquals(0, command("dev"));
        assertTrue(err().contains("[micronaut] test resources at http://localhost:"), this::err);
        assertNotEquals(first, Files.readString(settings));

        // and a project without test resources has the server stopped
        writeTestResources("{ \"enabled\": false }");
        assertNotEquals(0, command("dev"));
        assertFalse(Files.exists(settings));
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

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.delete(file);
            }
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
