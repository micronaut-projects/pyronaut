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

import io.micronaut.pyronaut.typescript.DevAndTestRunner.Ended;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What development mode and the tests watch while the launcher runs, and what they start it again for.
 */
class DevAndTestRunnerTest {

    private static final String DESCRIPTION = """
        { "name": "shop", "version": "1.0.0", "dependencies": { "zod": "^4.1.0" }, "micronaut": {} }
        """;

    @TempDir
    Path directory;

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream originalErr;
    private Project project;
    private DevAndTestRunner.Watching watching;
    private DevAndTestRunner.Watched watched;

    @BeforeEach
    void startedLauncher() throws IOException {
        originalErr = System.err;
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        Files.writeString(directory.resolve(Project.FILE_NAME), DESCRIPTION);
        Files.createDirectories(directory.resolve("resources"));
        Files.writeString(directory.resolve("resources/application.json"), "{}\n");
        project = Project.load(directory);
        Libraries libraries = Libraries.of(project);
        watching = new DevAndTestRunner.Watching(project, CliOptions.parse(new String[]{"dev"}), new JvmCommand(true, false));
        DevAndTestRunner.Configured configured = DevAndTestRunner.configured(project);
        watched = new DevAndTestRunner.Watched(directory.resolve(Project.FILE_NAME), directory.resolve(".env"), configured.written(), configured.processorOptions());
        watched.started(libraries);
    }

    @AfterEach
    void restoreErr() {
        System.setErr(originalErr);
    }

    @Test
    void theProjectFileIsLookedAtOnceMoreAsTheLauncherEnds() throws IOException {
        assertEquals(Ended.EXITED, DevAndTestRunner.endedAtExit(watching, watched));
        // written after the last look while the launcher ran, as it ended
        touch(directory.resolve(Project.FILE_NAME), DESCRIPTION.replace("\"zod\"", "\"valibot\""), 30);
        assertEquals(Ended.RESTART, DevAndTestRunner.endedAtExit(watching, watched));
        assertTrue(err().contains("[micronaut] package.json changed: resolving the dependencies and starting again"), this::err);
    }

    @Test
    void theLauncherRunsOnWhereNothingItIsWatchedForChanged() throws IOException, InterruptedException {
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, () -> null));

        // the tests import other npm packages
        assertEquals(Ended.RESTART, DevAndTestRunner.watchOnce(watching, watched, () -> DevAndTestRunner.RESTART));
    }

    @Test
    void anEditOfTheEnvFileStartsTheLauncherAgainOnce() throws IOException, InterruptedException {
        Files.writeString(directory.resolve(".env"), "GREETING=hello\n");

        assertEquals(Ended.RESTART, DevAndTestRunner.watchOnce(watching, watched, null));
        assertTrue(err().contains("[micronaut] .env changed: starting again with the updated environment"), this::err);
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
    }

    @Test
    void anEditOfTheProjectFileStartsTheLauncherAgainWhereItSaysSomethingElse() throws IOException, InterruptedException {
        Path description = directory.resolve(Project.FILE_NAME);
        // written again as it was
        touch(description, DESCRIPTION, 10);
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));

        // in the middle of an edit: the application runs on as it was
        touch(description, "{ \"name\": ", 20);
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
        assertTrue(err().contains("[micronaut] package.json changed and cannot be read, so the application runs on as it was"), this::err);

        touch(description, DESCRIPTION.replace("\"zod\"", "\"valibot\""), 30);
        assertEquals(Ended.RESTART, DevAndTestRunner.watchOnce(watching, watched, null));
        assertTrue(err().contains("[micronaut] package.json changed: resolving the dependencies and starting again"), this::err);
    }

    @Test
    void aConfigurationThatSwitchesOtherOptionsOfTheProcessorsHasTheSourcesCompiledAgain() throws IOException, InterruptedException {
        Path configuration = directory.resolve("resources/application.json");
        // a file that is no JSON yet, and one that switches nothing the processors read
        touch(configuration, "{ \"micronaut\": ", 10);
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
        touch(configuration, "{ \"greeting\": \"hello\" }", 20);
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));

        touch(configuration, "{ \"micronaut\": { \"security\": { \"enabled\": true } } }", 30);
        assertEquals(Ended.RECOMPILE, DevAndTestRunner.watchOnce(watching, watched, null));
        assertTrue(err().contains("compiling them again and starting again"), this::err);
    }

    @Test
    void aLibraryThatChangesUnderTheLauncherIsReadAgain() throws IOException, InterruptedException {
        // a package that npm linked, which is a project that is worked on
        Path shared = Files.createDirectories(directory.resolve("packages/shared")).toRealPath();
        String description = "{ \"name\": \"shared\", \"version\": \"1.0.0\", \"micronaut\": { \"packaging\": { \"format\": \"library\" }, \"dependencies\": { \"runtime\": [%s] } } }";
        Files.writeString(shared.resolve(Project.FILE_NAME), description.formatted(""));
        Files.writeString(directory.resolve(Project.FILE_NAME), DESCRIPTION.replace("\"zod\": \"^4.1.0\"", "\"shared\": \"*\""));
        try {
            Files.createSymbolicLink(Files.createDirectories(directory.resolve("node_modules")).resolve("shared"), shared);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }
        project = Project.load(directory);
        watching = new DevAndTestRunner.Watching(project, watching.options(), watching.jvm());
        watched.started(Libraries.of(project));
        assertEquals(List.of(), runtimeOfLibrary());

        // the library is compiled against what it depends on now, not what it did as the launcher started
        touch(shared.resolve(Project.FILE_NAME), description.formatted("\"io.micronaut.validation:micronaut-validation\""), 10);
        assertTrue(DevAndTestRunner.readLibrariesAgain(project, watched));
        assertEquals(List.of("io.micronaut.validation:micronaut-validation"), runtimeOfLibrary());

        // in the middle of an edit: the application runs on, and the libraries stay as they were read
        touch(shared.resolve(Project.FILE_NAME), "{ \"name\": \"shared\", \"micronaut\": ", 20);
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
        assertTrue(err().contains("[micronaut] A library of the project changed and cannot be read, so the application runs on as it was"), this::err);
        assertEquals(List.of("io.micronaut.validation:micronaut-validation"), runtimeOfLibrary());

        // nor is it no library any more where its file is empty for a moment, as an editor writes it: the application
        // runs on, and the library is read once it is written
        touch(shared.resolve(Project.FILE_NAME), "", 30);
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
        assertEquals(List.of("io.micronaut.validation:micronaut-validation"), runtimeOfLibrary());
        String empty = watched.libraries().written();
        touch(shared.resolve(Project.FILE_NAME), description.formatted("\"io.micronaut.cache:micronaut-cache-caffeine\""), 40);
        assertNotEquals(empty, watched.libraries().written());
        assertTrue(DevAndTestRunner.readLibrariesAgain(project, watched));
        assertEquals(List.of("io.micronaut.cache:micronaut-cache-caffeine"), runtimeOfLibrary());

        // one that is moved is waited for until its package is linked to where it is now, which is watched from then on
        Path moved = directory.resolve("libraries").resolve("shared");
        Files.move(shared, Files.createDirectories(moved.getParent()).resolve("shared"));
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
        assertEquals(shared, watched.libraries().all().get(0).project().directory());
        Path link = directory.resolve("node_modules/shared");
        Files.delete(link);
        Files.createSymbolicLink(link, moved);
        assertTrue(DevAndTestRunner.readLibrariesAgain(project, watched));
        assertEquals(moved.toRealPath(), watched.libraries().all().get(0).project().directory());
        String before = watched.libraries().written();
        Files.writeString(Files.createDirectories(moved.resolve("src")).resolve("audit.ts"), "export const audit = 1;");
        assertNotEquals(before, watched.libraries().written());

        // one that says it is no library, in a file written whole, is none
        touch(moved.resolve(Project.FILE_NAME), "{ \"name\": \"shared\" }", 50);
        assertTrue(DevAndTestRunner.readLibrariesAgain(project, watched));
        assertTrue(watched.libraries().isEmpty());
    }

    @Test
    void theApplicationRunsOnWhileNpmChangesThePackagesOfItsWorkspace() throws IOException, InterruptedException {
        Path root = Files.createDirectories(directory.resolve("workspace")).toRealPath();
        Files.writeString(root.resolve(Project.FILE_NAME), "{ \"private\": true, \"workspaces\": [\"packages/*\", \"services/*\"] }");
        Path shared = Files.createDirectories(root.resolve("packages/shared"));
        Files.writeString(shared.resolve(Project.FILE_NAME), "{ \"name\": \"@acme/shared\", \"version\": \"1.0.0\", \"micronaut\": { \"repositories\": [\"../../m2\"], \"packaging\": { \"format\": \"library\" } } }");
        Path service = Files.createDirectories(root.resolve("services/orders"));
        Files.writeString(service.resolve(Project.FILE_NAME), DESCRIPTION.replace("\"zod\": \"^4.1.0\"", "\"@acme/shared\": \"*\""));
        Files.createDirectories(service.resolve("node_modules/zod"));
        try {
            Files.createSymbolicLink(Files.createDirectories(root.resolve("node_modules/@acme")).resolve("shared"), shared);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }
        project = Project.load(service);
        // the library names the repository its artifacts are resolved into, which is refused before any is looked for
        CliOptions options = CliOptions.parse(new String[]{"dev", "--offline", "--local-repository", Files.createDirectories(root.resolve("m2")).toString()});
        watching = new DevAndTestRunner.Watching(project, options, watching.jvm());
        DevAndTestRunner.Configured configured = DevAndTestRunner.configured(project);
        watched = new DevAndTestRunner.Watched(service.resolve(Project.FILE_NAME), service.resolve(".env"), configured.written(), configured.processorOptions());
        watched.started(Libraries.of(project));
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));

        // the packages of the workspace cannot be joined for a moment, here since a file is in the place of the
        // directory above theirs
        Files.move(project.state(), directory.resolve("aside"));
        Files.writeString(project.state(), "");
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));

        // nor can a library that is edited then be read, until they are joined again
        touch(shared.resolve(Project.FILE_NAME), Files.readString(shared.resolve(Project.FILE_NAME)).replace("1.0.0", "1.1.0"), 10);
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
        assertEquals("1.0.0", watched.libraries().all().get(0).project().version());
        assertFalse(err().contains("compiling it"), this::err);
        Files.delete(project.state());
        // and it is compiled then, which fails here, and is waited for as well
        assertEquals(Ended.RUNNING, DevAndTestRunner.watchOnce(watching, watched, null));
        assertEquals("1.1.0", watched.libraries().all().get(0).project().version());
        assertTrue(err().contains("[micronaut] The library cannot be compiled, so the application runs on as it was: The repository ../../m2 is the local Maven repository"), this::err);
    }

    private List<String> runtimeOfLibrary() {
        return watched.libraries().all().get(0).project().model().settings().dependencies().runtime();
    }

    @Test
    void theLauncherIsTheJarOfItsNameOnTheClassPathOfTheCommand() {
        Path launcher = directory.resolve("lib").resolve("micronaut-pyronaut-dev-launch-1.0.0.jar");
        String classpath = String.join(File.pathSeparator, directory.resolve("lib/other.jar").toString(), launcher.toString());
        assertEquals(launcher.toAbsolutePath(), DevAndTestRunner.launchLibrary(classpath));
        assertNull(DevAndTestRunner.launchLibrary(directory.resolve("lib/other.jar").toString()));
    }

    @Test
    void aTestThatImportsAPackageNoTestImportedBeforeStartsTheLauncherAgain() throws IOException {
        Path app = Files.createDirectories(directory.resolve("app"));
        Files.writeString(app.resolve(Project.FILE_NAME), """
            { "name": "app", "version": "1.0.0", "devDependencies": { "msw": "^2.0.0" },
              "micronaut": { "sources": { "typescript": "src", "typescriptTest": "test" } } }
            """);
        Files.createDirectories(app.resolve("src"));
        Path tests = Files.createDirectories(app.resolve("test"));
        Files.writeString(tests.resolve("books.test.ts"), "import { describe } from \"vitest\";\n");
        Project watchedProject = Project.load(app);
        Path sources = watchedProject.state().resolve("test").resolve("test-sources.properties");
        DevAndTestRunner.Step step = DevAndTestRunner.testsWatcher(watchedProject, sources, watchedProject.testPackages());

        // the first look reads the tests, and nothing they import is new; a look at tests that are as they were
        // reads nothing
        assertNull(step.run());
        assertEquals(List.of("books_test=test/books.test.ts"), Files.readAllLines(sources));
        assertNull(step.run());

        // a test that is added is one the listener is told of, and the package it imports is read
        Files.writeString(tests.resolve("orders.test.ts"), "import { http } from \"msw\";\n");
        assertEquals(DevAndTestRunner.RESTART, step.run());
        assertTrue(err().contains("[micronaut] the tests import other npm packages: reading them and starting again"), this::err);
        assertEquals(List.of("books_test=test/books.test.ts", "orders_test=test/orders.test.ts"), Files.readAllLines(sources));
    }

    // Writes a file as an edit does, some seconds after the launcher started
    private static void touch(Path file, String text, int seconds) throws IOException {
        FileTime started = Files.getLastModifiedTime(file);
        Files.writeString(file, text);
        Files.setLastModifiedTime(file, FileTime.fromMillis(started.toMillis() + seconds * 1000L));
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
