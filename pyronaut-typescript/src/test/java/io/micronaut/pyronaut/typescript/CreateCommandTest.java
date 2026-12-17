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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CreateCommandTest {

    @TempDir
    Path directory;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private PrintStream originalErr;

    @BeforeEach
    void captureOutput() {
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreOutput() {
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    @Test
    void theUsageIsPrintedWhereItIsAskedForOrTheArgumentsAreWrong() throws Exception {
        assertEquals(0, CreateCommand.run(List.of("--help"), directory, null));
        assertTrue(out().startsWith("Usage: micronaut create <name>"), this::out);

        assertEquals(2, CreateCommand.run(List.of("library", "--other"), directory, "launch"));
        assertTrue(err().startsWith("Unknown argument: --other"), this::err);
        assertTrue(err().contains("Usage: micronaut create <name>"), this::err);
    }

    @Test
    void theOfflineStarterListsTheOneFeatureItHas() throws Exception {
        assertEquals(0, CreateCommand.run(List.of("--list-features"), directory, " "));
        assertTrue(out().contains("  typescript-minimal - "), this::out);
    }

    @Test
    void theOfflineStarterCreatesTheProjectInTheWorkingDirectoryAndSaysWhatIsNext() throws Exception {
        assertEquals(0, CreateCommand.run(List.of("shop"), directory, null));
        Project created = Project.load(directory.resolve("shop"));
        assertEquals("shop", created.name());
        // the lines as the platform ends them
        assertTrue(out().lines().toList().contains("  cd shop"), this::out);
        assertTrue(out().lines().toList().contains("  npm test"), this::out);
        // a snapshot of Micronaut Core is resolved where a checkout of Core publishes it, or from the snapshots of
        // Maven Central: the first sync of the project has them, whatever is in the local repository
        if (CreateCommand.isSnapshot(CommandVersions.CORE)) {
            assertEquals(List.of("mavenCentral", "mavenLocal", "https://central.sonatype.com/repository/maven-snapshots/"),
                created.model().settings().repositories());
        }

        // a directory that is there is left as it is
        assertEquals(2, CreateCommand.run(List.of("shop"), directory, null));
        assertTrue(err().startsWith("micronaut: " + directory.resolve("shop").toAbsolutePath().normalize() + " is there already"), this::err);

        // the minimal project has no tests to run
        out.reset();
        assertEquals(0, CreateCommand.run(List.of("try", "--minimal"), directory, null));
        assertFalse(out().lines().toList().contains("  npm test"), this::out);
    }

    @Test
    void theProjectIsCreatedInTheDirectoryItIsToldOf() throws Exception {
        assertEquals(0, CreateCommand.run(List.of("shop", "--project-dir", "projects"), directory, null));
        assertTrue(Files.isRegularFile(directory.resolve("projects/shop/package.json")));
        assertTrue(Files.isRegularFile(directory.resolve("projects/shop/AGENTS.md")));
        assertTrue(out().lines().anyMatch(("  cd " + Path.of("projects", "shop"))::equals), this::out);
        assertEquals(directory.resolve("elsewhere/shop").toAbsolutePath().normalize(),
            CreateCommand.Request.parse(List.of("shop", "--project-dir", directory.resolve("elsewhere").toString())).directory());
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("shop", "--project-dir")));
    }

    @Test
    void theOfflineStarterHasNoFeatureButTheMinimalOne() throws Exception {
        assertEquals(8, CreateCommand.run(List.of("library", "-f", "data-jdbc,typescript-minimal,postgres"), directory, null));
        assertTrue(err().contains("set MICRONAUT_LAUNCH to create a project with features: data-jdbc, postgres"), this::err);
        assertFalse(Files.exists(directory.resolve("library")));
    }

    @Test
    void aCreationThatFindsTheDirectoryClaimedLeavesWhatIsInIt() throws IOException {
        // another creation of the same name claimed it between the check and the writing
        Path project = Files.createDirectories(directory.resolve("shop"));
        Path winners = Files.writeString(project.resolve("package.json"), "{}");
        assertThrows(FileAlreadyExistsException.class, () -> CreateCommand.createOfflineStarter(project, CreateCommand.Request.parse(List.of("shop"))));
        assertEquals("{}", Files.readString(winners));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void launchCreatesTheProjectAndItIsOneForThisCommand() throws Exception {
        String launch = launch().toString();
        assertEquals(0, CreateCommand.run(List.of("library", "-f", "data-jdbc,postgres"), directory, launch));
        assertEquals("create-app library --lang typescript --build npm --test vitest --features data-jdbc,postgres",
            Files.readString(directory.resolve("arguments.txt")).strip());
        String description = Files.readString(directory.resolve("library/package.json"));
        assertTrue(description.contains("\"core\": \"" + CommandVersions.CORE + "\""), description);
        assertTrue(description.contains("\"platform\": \"" + CommandVersions.PLATFORM + "\""), description);
        if (CreateCommand.isSnapshot(CommandVersions.CORE)) {
            assertEquals(List.of("mavenCentral", "mavenLocal", "https://central.sonatype.com/repository/maven-snapshots/"),
                Project.load(directory.resolve("library")).model().settings().repositories());
        }
        assertTrue(out().lines().toList().contains("  cd library"), this::out);
        // what Launch wrote apart is moved in, and nothing is left beside the project
        try (var listed = Files.list(directory)) {
            assertEquals(List.of(), listed.map(path -> path.getFileName().toString()).filter(name -> name.startsWith(".")).toList());
        }

        // a project Launch wrote with what this command has is left as it was written
        assertEquals(0, CreateCommand.run(List.of("current"), directory, launch));
        assertEquals("create-app current --lang typescript --build npm --test vitest", Files.readString(directory.resolve("arguments.txt")).strip());
        assertEquals("{\"micronaut\": \"none\"}\n", Files.readString(directory.resolve("current/package.json")));

        assertEquals(0, CreateCommand.run(List.of("--list-features"), directory, launch));
        assertEquals("create-app --list-features --lang typescript --build npm --test vitest", Files.readString(directory.resolve("arguments.txt")).strip());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void whatLaunchCouldNotCreateIsSaid() throws Exception {
        String launch = launch().toString();
        // nothing is left of a project that was not created: the directory it claimed goes
        assertEquals(3, CreateCommand.run(List.of("failing"), directory, launch));
        assertFalse(Files.exists(directory.resolve("failing")));

        assertEquals(1, CreateCommand.run(List.of("empty"), directory, launch));
        assertTrue(err().contains("micronaut: Micronaut Launch wrote no package.json in " + directory.resolve("empty").toAbsolutePath().normalize()), this::err);
        assertFalse(Files.exists(directory.resolve("empty")));

        // a directory another creation claimed is left as it is, and Launch is not run
        Path winners = Files.writeString(Files.createDirectories(directory.resolve("taken")).resolve("package.json"), "{}");
        Files.deleteIfExists(directory.resolve("arguments.txt"));
        assertEquals(2, CreateCommand.run(List.of("taken"), directory, launch));
        assertTrue(err().contains(" is there already"), this::err);
        assertEquals("{}", Files.readString(winners));
        assertFalse(Files.exists(directory.resolve("arguments.txt")));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aLaunchNamedByAPathRelativeToTheWorkingDirectoryIsFoundThough() throws Exception {
        launch();
        // Launch runs in a directory of its own, and is found where the command was run
        assertEquals(0, CreateCommand.run(List.of("library"), directory, "./launch.sh"), this::err);
        assertTrue(Files.isRegularFile(directory.resolve("library/package.json")));
        assertEquals(directory.toAbsolutePath().resolve("tools/mn").toString(), CreateCommand.launchPath("tools/mn", directory));
        // a .. is followed as the file system follows it: after a link, to the directory the link leads into
        Path real = Files.createDirectories(directory.resolve("real/bin"));
        Files.copy(directory.resolve("launch.sh"), real.getParent().resolve("launch.sh"));
        assertTrue(real.getParent().resolve("launch.sh").toFile().setExecutable(true));
        Files.createDirectories(directory.resolve("tools"));
        Files.createSymbolicLink(directory.resolve("tools/current"), real);
        Files.writeString(directory.resolve("tools/launch.sh"), "#!/bin/sh\nexit 9\n");
        assertTrue(directory.resolve("tools/launch.sh").toFile().setExecutable(true));
        assertEquals(directory.toAbsolutePath().resolve("tools/current/../launch.sh").toString(), CreateCommand.launchPath("tools/current/../launch.sh", directory));
        assertEquals(0, CreateCommand.run(List.of("linked"), directory, "tools/current/../launch.sh"), this::err);
        assertTrue(Files.isRegularFile(directory.resolve("linked/package.json")));
        // a bare name is looked for on the PATH, and an absolute path is as it is
        assertEquals("mn", CreateCommand.launchPath("mn", directory));
        assertEquals("/opt/mn", CreateCommand.launchPath("/opt/mn", directory));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void anInterruptedWaitForLaunchEndsItBeforeItIsThrown() throws Exception {
        // a script that starts the process that does the work, as Launch's does
        Path started = directory.resolve("started.pid");
        Process process = new ProcessBuilder("sh", "-c", "sleep 60 & echo $! > \"$0\"; wait", started.toString()).start();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!(Files.isRegularFile(started) && Files.readString(started).endsWith("\n")) && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        ProcessHandle worker = ProcessHandle.of(Long.parseLong(Files.readString(started).strip())).orElseThrow();
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, () -> CreateCommand.awaitExit(process, 1, java.util.concurrent.TimeUnit.MINUTES));
            // what Launch was writing is cleaned up only once it and what it started have ended
            assertFalse(process.isAlive());
            assertFalse(worker.isAlive());
        } finally {
            worker.destroyForcibly();
            Thread.interrupted();
            process.destroyForcibly();
        }
    }

    @Test
    void aLaunchThatStartedNothingIsEndedAtOnceWhenItsWaitIsCutShort() throws Exception {
        // a process that started nothing is ended before its exit is waited for: no while is given to reap
        List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        Process process = new Process() {
            private volatile boolean destroyed;

            @Override
            public java.io.OutputStream getOutputStream() {
                return java.io.OutputStream.nullOutputStream();
            }

            @Override
            public java.io.InputStream getInputStream() {
                return java.io.InputStream.nullInputStream();
            }

            @Override
            public java.io.InputStream getErrorStream() {
                return java.io.InputStream.nullInputStream();
            }

            @Override
            public int waitFor() {
                return 0;
            }

            @Override
            public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) {
                return false;
            }

            @Override
            public int exitValue() {
                return 0;
            }

            @Override
            public void destroy() {
                destroyed = true;
            }

            @Override
            public Process destroyForcibly() {
                calls.add("destroyForcibly");
                destroyed = true;
                return this;
            }

            @Override
            public boolean isAlive() {
                return !destroyed;
            }

            @Override
            public java.util.stream.Stream<ProcessHandle> descendants() {
                return java.util.stream.Stream.empty();
            }

            @Override
            public java.util.concurrent.CompletableFuture<Process> onExit() {
                calls.add("onExit");
                return java.util.concurrent.CompletableFuture.completedFuture(this);
            }
        };
        assertFalse(CreateCommand.awaitExit(process, 1, java.util.concurrent.TimeUnit.MILLISECONDS));
        assertEquals(List.of("destroyForcibly", "onExit"), calls);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aWaitForLaunchCutShortEndsInTimeWhereNothingReapsWhatItStarted() throws Exception {
        // a parent that never reaps the process it started: that one is a zombie once ended, until its parent is gone
        Path started = directory.resolve("started.pid");
        Process process = new ProcessBuilder("sh", "-c", "sleep 60 & echo $! > \"$0\"; exec sleep 61", started.toString()).start();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!(Files.isRegularFile(started) && Files.readString(started).endsWith("\n")) && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        ProcessHandle worker = ProcessHandle.of(Long.parseLong(Files.readString(started).strip())).orElseThrow();
        try {
            // the wait for what is ended is bounded, whether or not something reaps it: a wait that hangs fails here
            assertFalse(assertTimeoutPreemptively(java.time.Duration.ofSeconds(30),
                () -> CreateCommand.awaitExit(process, 1, java.util.concurrent.TimeUnit.MILLISECONDS)));
            assertFalse(process.isAlive());
        } finally {
            worker.destroyForcibly();
            process.destroyForcibly();
        }
    }

    @Test
    void aWindowsScriptOfLaunchIsRunByItsShellOnlyWithArgumentsTheShellReadsAsThey() {
        List<String> arguments = List.of("library", "--lang", "typescript", "--features", "data-jdbc,postgres");
        assertEquals(List.of("cmd.exe", "/c", "C:\\Launch\\mn.bat", "create-app", "library", "--lang", "typescript", "--features", "data-jdbc,postgres"),
            CreateCommand.launchCommand("C:\\Launch\\mn.bat", arguments, true));
        // an executable is run as it is, and elsewhere a script as well
        assertEquals(List.of("C:\\Launch\\mn.exe", "create-app", "library"), CreateCommand.launchCommand("C:\\Launch\\mn.exe", List.of("library"), true));
        assertEquals(List.of("/opt/mn.cmd", "create-app", "a&b"), CreateCommand.launchCommand("/opt/mn.cmd", List.of("a&b"), false));
        // what the shell would read as more than an argument, or a path, is refused
        for (String argument : List.of("a&calc", "a|b", "%PATH%", "a^b", "\"a\"", "a b", "!x!", "a<b", "a>b", "a(b)")) {
            assertThrows(IllegalArgumentException.class, () -> CreateCommand.launchCommand("C:\\mn.cmd", List.of(argument), true), argument);
        }
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.launchCommand("C:\\a&b\\mn.bat", List.of("library"), true));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.launchCommand("C:\\%TEMP%\\mn.bat", List.of("library"), true));
    }

    @Test
    void theVersionOfTheCommandIsThatOfTheNpmPackageItsExecutableIsIn() throws IOException {
        Path bin = Files.createDirectories(directory.resolve("node_modules/@micronaut/cli/bin"));
        Path executable = Files.writeString(bin.resolve("micronaut"), "");
        assertEquals(Optional.empty(), CreateCommand.packageVersion(executable));
        Files.writeString(bin.resolveSibling("package.json"), "{\"name\": \"@micronaut/cli\", \"version\": \"0.4.1\"}");
        assertEquals(Optional.of("0.4.1"), CreateCommand.packageVersion(executable));
        Files.writeString(bin.resolveSibling("package.json"), "{\"name\": \"@micronaut/cli\"}");
        assertEquals(Optional.empty(), CreateCommand.packageVersion(executable));
        // an executable in no directory of a package
        assertEquals(Optional.empty(), CreateCommand.packageVersion(Path.of("/micronaut")));
    }

    @Test
    void theMicronautObjectIsTheOneOfTheTopLevelObject() {
        assertEquals(0, CreateCommand.objectOfKey("[{\"micronaut\": {}}]", "micronaut").length);
        assertEquals(0, CreateCommand.objectOfKey("   ", "micronaut").length);
        assertEquals(0, CreateCommand.objectOfKey("{\"micronaut\": \"5.2.1\"}", "micronaut").length);
        assertEquals(0, CreateCommand.objectOfKey("{\"a\": {\"micronaut\": {}}}", "micronaut").length);
        assertEquals(0, CreateCommand.objectOfKey("{\"names\": [\"micronaut\", {}]}", "micronaut").length);
        assertEquals(0, CreateCommand.objectOfKey("{\"micronaut\"", "micronaut").length);
        assertEquals(0, CreateCommand.objectOfKey("{\"micronaut\": {\"core\": \"5", "micronaut").length);
        assertEquals(0, CreateCommand.objectOfKey("{\"micronaut\": {\"core\": {}", "micronaut").length);
        assertEquals(0, CreateCommand.objectOfKey("{\"unclosed", "micronaut").length);

        String json = "{\"a\": \"{\\\"}\", \"b\": {\"micronaut\": 1}, \"micronaut\" : {\"core\": \"}\"}}";
        int[] span = CreateCommand.objectOfKey(json, "micronaut");
        assertEquals("{\"core\": \"}\"}", json.substring(span[0], span[1]));
    }

    @Test
    void aDescriptionWithoutAMicronautObjectHasOnlyTheCommandAligned() {
        String written = "{\"devDependencies\": {\"@micronaut/cli\": \"0.0.1\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}}", CreateCommand.align(written, "0.3.0", "5.4.0", "5.2.6"));
        assertEquals("{\"micronaut\": {}}", CreateCommand.align("{\"micronaut\": {}}", "0.3.0", "5.4.0", "5.2.6"));
        // a platform that Launch wrote newer than the command's stays
        String newer = "{\"micronaut\": {\"core\": \"5.2.1\", \"platform\": \"9.0.0\"}}";
        assertEquals("{\"micronaut\": {\"core\": \"5.4.0\", \"platform\": \"9.0.0\"}}", CreateCommand.align(newer, null, "5.4.0", "5.2.6"));
    }

    @Test
    void preReleasesAreOrderedByTheirIdentifiers() {
        assertTrue(CreateCommand.older("1.0.0-alpha", "1.0.0-alpha.1"));
        assertTrue(CreateCommand.older("1.0.0-alpha.1", "1.0.0-alpha.beta"));
        assertTrue(CreateCommand.older("1.0.0-alpha.beta", "1.0.0-beta"));
        assertTrue(CreateCommand.older("1.0.0-beta.2", "1.0.0-beta.11"));
        assertTrue(CreateCommand.older("1.0.0-M", "1.0.0-M1"));
        assertTrue(CreateCommand.older("1.0.0-rc1", "1.0.0-RC2"));
        assertTrue(CreateCommand.older("1.0.0-RC1.1", "1.0.0-RC1.2"));
        assertEquals(new CreateCommand.SemVer(1, 2, 3, "rc.1"), CreateCommand.SemVer.parse(" 1.2.3-rc.1+build.5 "));
        assertFalse(CreateCommand.older(null, "1.0.0"));
        assertFalse(CreateCommand.older("", "1.0.0"));
        assertFalse(CreateCommand.older("1.0", "1.0.1"));
        assertFalse(CreateCommand.older("99999999999.0.0", "1.0.1"));
        // a numeric identifier of a prerelease, and the number of a milestone, have no bound
        assertTrue(CreateCommand.older("1.0.0-99999999999", "1.0.0-100000000000000000000"));
        assertFalse(CreateCommand.older("1.0.0-100000000000000000000", "1.0.0-99999999999"));
        assertTrue(CreateCommand.older("1.0.0-2", "1.0.0-0010"));
        assertTrue(CreateCommand.older("1.0.0-M99999999999", "1.0.0-M100000000000"));
        assertFalse(CreateCommand.older("1.0.0-RC007", "1.0.0-RC7"));
        for (String range : Set.of("1.x", "1.0.0 - 2.0.0", "~1.0.0", "<2.0.0", "(1.0,2.0]", "*")) {
            assertFalse(CreateCommand.older(range, "9.0.0"), range);
        }
    }

    @Test
    void aProjectIsNamedAndItsFeaturesAreListsOfNames() {
        CreateCommand.Request request = CreateCommand.Request.parse(List.of("library", "--features", "data-jdbc, postgres", "-f", "flyway"));
        assertEquals("library", request.name());
        assertEquals(List.of("data-jdbc", "postgres", "flyway"), request.features());
        assertFalse(request.listFeatures());

        assertEquals(List.of("flyway", "typescript-minimal"), CreateCommand.Request.parse(List.of("try", "--minimal", "-f", "flyway")).features());
        assertEquals(List.of("typescript-minimal"), CreateCommand.Request.parse(List.of("try", "--minimal", "-f", "typescript-minimal")).features());
        assertTrue(CreateCommand.Request.parse(List.of("--list-features")).listFeatures());
        assertTrue(CreateCommand.Request.parse(List.of("--help")).help());
        assertEquals("No name for the project", assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of())).getMessage());
        assertEquals("Unknown argument: other", assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("library", "other"))).getMessage());
        // the name becomes a directory and the name of an npm package
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("../elsewhere")));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("a..b")));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("--features")));
        // a feature is a name, and nothing a shell reads more in
        assertEquals(List.of("views-react", "micronaut:x.y_z"), CreateCommand.Request.parse(List.of("library", "-f", "views-react,micronaut:x.y_z")).features());
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("library", "-f", "a&calc")));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.Request.parse(List.of("library", "-f", "%PATH%")));
    }

    @Test
    void semVerOrdersSnapshotsMilestonesReleaseCandidatesAndRejectsRanges() {
        assertTrue(CreateCommand.older("5.2.1", "5.3.0-SNAPSHOT"));
        assertTrue(CreateCommand.older("5.3.0-SNAPSHOT", "5.3.0-M1"));
        assertTrue(CreateCommand.older("5.3.0-M1", "5.3.0-M2"));
        assertTrue(CreateCommand.older("5.3.0-M2", "5.3.0-RC1"));
        assertTrue(CreateCommand.older("5.3.0-RC1", "5.3.0-RC2"));
        assertTrue(CreateCommand.older("5.3.0-RC2", "5.3.0"));
        assertTrue(CreateCommand.older("5.2.9", "5.10.0"));
        assertFalse(CreateCommand.older("5.3.0", "5.3.0-SNAPSHOT"));
        assertFalse(CreateCommand.older("5.3.0-RC1", "5.3.0-M2"));
        assertFalse(CreateCommand.older("5.3.0", "5.3.0"));
        assertFalse(CreateCommand.older("6.0.0", "5.9.9"));
        assertFalse(CreateCommand.older("^5.0.0", "5.4.0"));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.SemVer.parse(">=5.0.0"));
        assertThrows(IllegalArgumentException.class, () -> CreateCommand.SemVer.parse("[5.0.0,6.0.0)"));
    }

    @Test
    void alignScopesCoreAndPlatformToMicronautObjectOnly() {
        String written = """
            {
              "name": "library",
              "dependencies": {
                "core": "1.0.0"
              },
              "devDependencies": {
                "@micronaut/cli": "0.0.1"
              },
              "micronaut": {
                "core": "5.2.1",
                "platform": "5.2.4"
              }
            }
            """;
        String aligned = CreateCommand.align(written, "0.3.0", "5.4.0", "5.2.6");
        assertTrue(aligned.contains("\"dependencies\": {\n    \"core\": \"1.0.0\"\n  }"), aligned);
        assertTrue(aligned.contains("\"@micronaut-projects/cli\": \"0.3.0\""), aligned);
        assertTrue(aligned.contains("\"core\": \"5.4.0\""), aligned);
        assertTrue(aligned.contains("\"platform\": \"5.2.6\""), aligned);
    }

    @Test
    void alignPinsTheCompilerCoreWorksWithInAManifestOfAnOlderLaunch() {
        // an older Launch writes the compiler of its own release, which the Core of this command refuses
        String written = """
            {
              "devDependencies": {
                "@micronaut/cli": "0.0.1",
                "typescript": "7.1.0-beta",
                "vitest": "5.1.0"
              },
              "optionalDependencies": {
                "@typescript/typescript-linux-x64": "7.1.0-beta"
              },
              "micronaut": {
                "core": "5.2.1"
              }
            }
            """;
        String aligned = CreateCommand.align(written, "0.3.0", "5.4.0", "5.2.6", "7.1.1-rc");
        assertTrue(aligned.contains("\"typescript\": \"7.1.1-rc\""), aligned);
        assertFalse(aligned.contains("\"typescript\": \"7.1.0-beta\""), aligned);
        // the package of the compiler's executable a manifest names is what runs, and is pinned with it
        assertTrue(aligned.contains("\"@typescript/typescript-linux-x64\": \"7.1.1-rc\""), aligned);
        assertFalse(aligned.contains("7.1.0-beta"), aligned);
        assertTrue(aligned.contains("\"core\": \"5.4.0\""), aligned);
        // a newer release is no release Core works with either
        assertTrue(CreateCommand.align(written.replace("7.1.0-beta", "7.2.0"), null, null, null, "7.1.1-rc")
            .contains("\"typescript\": \"7.1.1-rc\""));
        // and without a release to pin, the compiler the manifest names stands
        assertEquals(written, CreateCommand.align(written, null, null, null, null));
    }

    @Test
    void alignKeepsTheCompilerOfANewerCoreTheManifestKeeps() {
        // a newer Launch writes a newer Core and the compiler that Core works with: both stand
        String written = """
            {
              "dependencies": {
                "@typescript/typescript-darwin-arm64": "7.2.0"
              },
              "devDependencies": {
                "typescript": "7.2.0"
              },
              "micronaut": {
                "core": "5.5.0"
              }
            }
            """;
        String aligned = CreateCommand.align(written, null, "5.4.0", null, "7.1.1-rc");
        assertEquals(written, aligned);
        // and with the Core of this command, or an older one, the compiler is the one this Core works with
        for (String core : List.of("5.4.0", "5.3.0")) {
            String pinned = CreateCommand.align(written.replace("5.5.0", core), null, "5.4.0", null, "7.1.1-rc");
            assertTrue(pinned.contains("\"typescript\": \"7.1.1-rc\""), pinned);
            assertTrue(pinned.contains("\"@typescript/typescript-darwin-arm64\": \"7.1.1-rc\""), pinned);
            assertTrue(pinned.contains("\"core\": \"5.4.0\""), pinned);
        }
    }

    @Test
    void offlineStarterPinsTheCompilerCoreWorksWith(@TempDir Path tempDir) throws Exception {
        Path directory = tempDir.resolve("pinned");
        CreateCommand.createOfflineStarter(directory, CreateCommand.Request.parse(List.of("pinned")));
        String description = Files.readString(directory.resolve(Project.FILE_NAME));
        assertTrue(description.contains("\"typescript\": \"" + CommandVersions.TYPESCRIPT + "\""), description);
    }

    @Test
    void offlineStarterCreatesFullAndMinimalProjectsForDottedAndUppercaseNames(@TempDir Path tempDir) throws Exception {
        Path fullDir = tempDir.resolve("My.Demo");
        CreateCommand.createOfflineStarter(fullDir, CreateCommand.Request.parse(List.of("My.Demo")));
        Project loadedFull = Project.load(fullDir);
        assertEquals("my.demo", loadedFull.name());
        assertEquals(CommandVersions.CORE, loadedFull.model().settings().coreVersion());
        assertEquals(CommandVersions.PLATFORM, loadedFull.model().settings().platformVersion());
        assertTrue(Files.isRegularFile(fullDir.resolve("src/main.ts")));
        assertTrue(Files.isRegularFile(fullDir.resolve("src/hello/hello.ts")));
        assertTrue(Files.isRegularFile(fullDir.resolve("test/hello/hello.test.ts")));
        assertTrue(Files.isRegularFile(fullDir.resolve("test/tsconfig.json")));
        assertTrue(Files.isRegularFile(fullDir.resolve("resources/application.json")));
        assertTrue(Files.isRegularFile(fullDir.resolve("resources/logback.xml")));
        assertTrue(Files.isRegularFile(fullDir.resolve("tsconfig.json")));
        // the command is the package npm publishes, at the version of this command
        String fullManifest = Files.readString(fullDir.resolve("package.json"));
        assertTrue(fullManifest.contains("\"@micronaut-projects/cli\": \"" + CommandVersions.COMMAND + "\""), fullManifest);
        assertFalse(fullManifest.contains("\"@micronaut/cli\""), fullManifest);

        Path minimalDir = tempDir.resolve("try-min");
        CreateCommand.createOfflineStarter(minimalDir, CreateCommand.Request.parse(List.of("try-min", "--minimal")));
        Project loadedMinimal = Project.load(minimalDir);
        assertEquals("try-min", loadedMinimal.name());
        assertTrue(Files.isRegularFile(minimalDir.resolve("src/main.ts")));
        assertFalse(Files.exists(minimalDir.resolve("src/hello/hello.ts")));
        assertFalse(Files.exists(minimalDir.resolve("test")));
        assertTrue(Files.readString(minimalDir.resolve("package.json")).contains("\"@micronaut-projects/cli\": \"" + CommandVersions.COMMAND + "\""));
        String minimalMain = Files.readString(minimalDir.resolve("src/main.ts"));
        assertTrue(minimalMain.contains("@Controller"));
    }

    @Test
    void theProjectIsOneForTheCommandThatCreatedIt() {
        String written = """
            {
              "name": "library",
              "devDependencies": {
                "@micronaut-projects/cli": "0.0.1",
                "vitest": "5.1.0"
              },
              "micronaut": {
                "core": "5.2.1",
                "platform": "5.2.4"
              }
            }
            """;

        String aligned = CreateCommand.align(written, "0.3.0", "5.3.0-SNAPSHOT");
        assertTrue(aligned.contains("\"@micronaut-projects/cli\": \"0.3.0\""), aligned);
        assertTrue(aligned.contains("\"core\": \"5.3.0-SNAPSHOT\""), aligned);
        // and nothing else of it is other than it was, but the repositories of a snapshot of Core, which Maven Central
        // does not have
        assertEquals(written.replace("0.0.1", "0.3.0").replace("5.2.1", "5.3.0-SNAPSHOT").replace("\"micronaut\": {\n",
            "\"micronaut\": {\n    \"repositories\": [\"mavenCentral\", \"mavenLocal\", \"https://central.sonatype.com/repository/maven-snapshots/\"],\n"), aligned);
        // repositories the project names are its own
        String named = written.replace("\"micronaut\": {\n", "\"micronaut\": {\n    \"repositories\": [\"https://repo.example.com/maven\"],\n");
        assertFalse(CreateCommand.align(named, "0.3.0", "5.3.0-SNAPSHOT").contains("sonatype"));
        // a release has none added
        assertFalse(CreateCommand.align(written, "0.3.0", "5.3.0").contains("repositories"));

        // a command that is not installed from npm leaves the name of the package, and a Core that Launch wrote
        // newer than the command's stays
        assertEquals(written, CreateCommand.align(written, null, "5.2.0"));
        assertEquals(written, CreateCommand.align(written, null, "5.2.1"));
    }

    @Test
    void aProjectLaunchWroteForTheOlderNameOfTheCommandAsksForTheCommandUnderItsName() {
        String written = """
            {
              "devDependencies": {
                "@micronaut/cli": "0.0.1"
              },
              "micronaut": {
                "core": "5.2.1"
              }
            }
            """;
        assertEquals(written.replace("@micronaut/cli\": \"0.0.1", "@micronaut-projects/cli\": \"0.3.0").replace("5.2.1", "5.3.0"),
            CreateCommand.align(written, "0.3.0", "5.3.0"));
        // a command that is not installed from npm leaves the name as it is
        assertEquals(written, CreateCommand.align(written, null, "5.2.1"));
        // and where both names are there, in either order, the package npm publishes the command under has the
        // version and the older one stays as it was
        assertEquals("{\"devDependencies\": {\"@micronaut/cli\": \"0.0.1\", \"@micronaut-projects/cli\": \"0.3.0\"}}",
            CreateCommand.align("{\"devDependencies\": {\"@micronaut/cli\": \"0.0.1\", \"@micronaut-projects/cli\": \"0.0.2\"}}", "0.3.0", null));
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\", \"@micronaut/cli\": \"0.0.1\"}}",
            CreateCommand.align("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.0.2\", \"@micronaut/cli\": \"0.0.1\"}}", "0.3.0", null));
        // and the older name alone, in the dependencies and the devDependencies, is renamed in both: npm would
        // otherwise still fetch the package of the older name
        assertEquals("{\"dependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}, \"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}}",
            CreateCommand.align("{\"dependencies\": {\"@micronaut/cli\": \"0.0.1\"}, \"devDependencies\": {\"@micronaut/cli\": \"0.0.1\"}}", "0.3.0", null));
    }

    @Test
    void anOverrideThatRefersToTheCommandUnderItsOlderNameRefersToItUnderItsName() {
        String written = """
            {
              "overrides": {
                "@micronaut/cli": "$@micronaut/cli",
                "some-tool": { "@micronaut/cli": "$@micronaut/cli", "other": "\\u0024@micronaut/cli" },
                "kept": "@micronaut/cli"
              },
              "devDependencies": { "@micronaut/cli": "0.0.1" }
            }
            """;
        String aligned = CreateCommand.align(written, "0.3.0", null);
        // the override of the command itself is renamed with it, and one of what another package depends on stays
        assertEquals("""
            {
              "overrides": {
                "@micronaut-projects/cli": "$@micronaut-projects/cli",
                "some-tool": { "@micronaut/cli": "$@micronaut-projects/cli", "other": "$@micronaut-projects/cli" },
                "kept": "@micronaut/cli"
              },
              "devDependencies": { "@micronaut-projects/cli": "0.3.0" }
            }
            """, aligned);
        // an override of what the command depends on is renamed with it, with a version or without, and an
        // override object that has the command under both names keeps them as they are
        String nested = "{\"overrides\": {\"@micronaut/cli\": {\"semver\": \"7\"}, \"@micronaut/cli@0.0.1\": {\"ws\": \"8\"}}, \"devDependencies\": {\"@micronaut/cli\": \"0.0.1\"}}";
        assertEquals("{\"overrides\": {\"@micronaut-projects/cli\": {\"semver\": \"7\"}, \"@micronaut-projects/cli@0.0.1\": {\"ws\": \"8\"}}, \"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}}",
            CreateCommand.align(nested, "0.3.0", null));
        String twice = "{\"overrides\": {\"@micronaut/cli\": {\"semver\": \"7\"}, \"@micronaut-projects/cli\": {\"semver\": \"6\"}}, \"devDependencies\": {\"@micronaut/cli\": \"0.0.1\"}}";
        assertEquals(twice.replace("\"devDependencies\": {\"@micronaut/cli\": \"0.0.1\"}", "\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}"),
            CreateCommand.align(twice, "0.3.0", null));
        // a version of the command written out in its renamed override, as its value or as the "." of its object, is
        // the reference to the dependency, which npm requires it to agree with
        String pinned = "{\"devDependencies\": {\"@micronaut/cli\": \"0.0.1\"}, \"overrides\": {\"@micronaut/cli\": \"0.0.1\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}, \"overrides\": {\"@micronaut-projects/cli\": \"$@micronaut-projects/cli\"}}",
            CreateCommand.align(pinned, "0.3.0", null));
        String pinnedObject = "{\"devDependencies\": {\"@micronaut/cli\": \"0.0.1\"}, \"overrides\": {\"@micronaut/cli\": {\".\": \"0.0.1\", \"semver\": \"7\", \"ws\": {\".\": \"8\"}}, \"other\": \"1\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}, \"overrides\": {\"@micronaut-projects/cli\": {\".\": \"$@micronaut-projects/cli\", \"semver\": \"7\", \"ws\": {\".\": \"8\"}}, \"other\": \"1\"}}",
            CreateCommand.align(pinnedObject, "0.3.0", null));
        String pinnedRange = "{\"devDependencies\": {\"@micronaut/cli\": \"0.0.1\"}, \"overrides\": {\"@micronaut/cli@*\": \"0.0.1\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}, \"overrides\": {\"@micronaut-projects/cli@*\": \"$@micronaut-projects/cli\"}}",
            CreateCommand.align(pinnedRange, "0.3.0", null));
        // an override whose key selects versions the new one is not in is of what other packages depend on, and
        // what it gives them stays
        String transitive = "{\"devDependencies\": {\"@micronaut/cli\": \"2.0.0\"}, \"overrides\": {\"@micronaut/cli@^1\": \"1.9.9\", \"@micronaut/cli@^3\": \"2.0.0\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"3.0.0\"}, \"overrides\": {\"@micronaut-projects/cli@^1\": \"1.9.9\", \"@micronaut-projects/cli@^3\": \"$@micronaut-projects/cli\"}}",
            CreateCommand.align(transitive, "3.0.0", null));
        // a prerelease is selected by "@*", and by another range only where it names a prerelease of its version
        String prerelease = "{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.2.0\"}, \"overrides\": {\"@micronaut-projects/cli@*\": \"0.2.0\", \"@micronaut-projects/cli@^0.3.0-0\": \"0.2.0\", \"@micronaut-projects/cli@^0.2\": \"0.2.1\", \"@micronaut-projects/cli@>=0.2.0 <1.0.0\": \"0.2.2\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0-RC1\"}, \"overrides\": {\"@micronaut-projects/cli@*\": \"$@micronaut-projects/cli\", \"@micronaut-projects/cli@^0.3.0-0\": \"$@micronaut-projects/cli\", \"@micronaut-projects/cli@^0.2\": \"0.2.1\", \"@micronaut-projects/cli@>=0.2.0 <1.0.0\": \"0.2.2\"}}",
            CreateCommand.align(prerelease, "0.3.0-RC1", null));
        // "@x" is a range as another is, which a prerelease is not in, where "@*" selects it
        String anyRelease = "{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.2.0\"}, \"overrides\": {\"@micronaut-projects/cli@x\": \"0.2.0\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0-RC1\"}, \"overrides\": {\"@micronaut-projects/cli@x\": \"0.2.0\"}}",
            CreateCommand.align(anyRelease, "0.3.0-RC1", null));
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}, \"overrides\": {\"@micronaut-projects/cli@x\": \"$@micronaut-projects/cli\"}}",
            CreateCommand.align(anyRelease, "0.3.0", null));
        // a key that ends with "@" is one for any version, a prerelease too
        String bare = "{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.2.0\"}, \"overrides\": {\"@micronaut-projects/cli@\": \"0.2.0\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0-RC1\"}, \"overrides\": {\"@micronaut-projects/cli@\": \"$@micronaut-projects/cli\"}}",
            CreateCommand.align(bare, "0.3.0-RC1", null));
        // a project that depends on the command by its name now has its override of it aligned too
        String current = "{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.2.0\"}, \"overrides\": {\"@micronaut-projects/cli\": \"0.2.0\", \"@micronaut-projects/cli@^0.1\": \"0.1.5\", \"x\": \"$@micronaut/cli\"}}";
        assertEquals("{\"devDependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}, \"overrides\": {\"@micronaut-projects/cli\": \"$@micronaut-projects/cli\", \"@micronaut-projects/cli@^0.1\": \"0.1.5\", \"x\": \"$@micronaut/cli\"}}",
            CreateCommand.align(current, "0.3.0", null));
        // where the project keeps the older name beside the newer one, what refers to it stays
        String both = "{\"overrides\": {\"x\": \"$@micronaut/cli\"}, \"devDependencies\": {\"@micronaut/cli\": \"0.0.1\", \"@micronaut-projects/cli\": \"0.0.2\"}}";
        assertEquals(both.replace("0.0.2", "0.3.0"), CreateCommand.align(both, "0.3.0", null));
    }

    @Test
    void onlyTheDependencyOnTheCommandIsAlignedAndAnOverrideThatRefersToItIsKept() {
        String written = """
            {
              "overrides": { "@micronaut-projects/cli": "$@micronaut-projects/cli" },
              "devDependencies": { "@micronaut-projects/cli": "0.0.2" }
            }
            """;
        String aligned = CreateCommand.align(written, "0.3.0", null);
        assertTrue(aligned.contains("\"devDependencies\": { \"@micronaut-projects/cli\": \"0.3.0\" }"), aligned);
        assertTrue(aligned.contains("\"overrides\": { \"@micronaut-projects/cli\": \"$@micronaut-projects/cli\" }"), aligned);
        // in either order: the override after the dependency is the one an earlier version took for it
        String overrideLast = """
            {
              "devDependencies": { "@micronaut-projects/cli": "0.0.2" },
              "overrides": { "@micronaut-projects/cli": "$@micronaut-projects/cli" }
            }
            """;
        assertEquals(overrideLast.replace("0.0.2", "0.3.0"), CreateCommand.align(overrideLast, "0.3.0", null));
        // and one in dependencies is aligned as one in devDependencies is
        assertEquals("{\"dependencies\": {\"@micronaut-projects/cli\": \"0.3.0\"}}",
            CreateCommand.align("{\"dependencies\": {\"@micronaut-projects/cli\": \"0.0.2\"}}", "0.3.0", null));
        // a text that depends on no command is left as it is
        String overridden = "{\"overrides\": {\"@micronaut-projects/cli\": \"0.0.2\"}}";
        assertEquals(overridden, CreateCommand.align(overridden, "0.3.0", null));
    }

    @Test
    void aVersionComesBeforeANewerOneAndASnapshotBeforeItsRelease() {
        assertTrue(CreateCommand.older("5.2.1", "5.3.0-SNAPSHOT"));
        assertTrue(CreateCommand.older("5.3.0-SNAPSHOT", "5.3.0"));
        assertTrue(CreateCommand.older("5.2.9", "5.10.0"));
        assertFalse(CreateCommand.older("5.3.0", "5.3.0-SNAPSHOT"));
        assertFalse(CreateCommand.older("5.3.0", "5.3.0"));
        assertFalse(CreateCommand.older("6.0.0", "5.9.9"));
    }

    @Test
    void aCreatedProjectSaysWhatACodingAgentHasToKnow(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws java.io.IOException {
        assertTrue(AgentsFile.write(directory));
        String text = java.nio.file.Files.readString(directory.resolve("AGENTS.md"));
        // the commands of the project, and the rules an agent that knows Node.js gets wrong
        for (String said : java.util.List.of("npm run dev", "npm test", "npx micronaut generate", "java:io.micronaut.http.annotation",
            "State is per event loop", "@OneObject", "@LoopLocal", "return provided();", "TaskExecutors.BLOCKING", "micronaut/test")) {
            assertTrue(text.contains(said), said);
        }
        // a line of it fits a terminal, and a file that is there is kept
        assertTrue(text.lines().allMatch(line -> line.length() <= 120));
        java.nio.file.Files.writeString(directory.resolve("AGENTS.md"), "ours");
        assertFalse(AgentsFile.write(directory));
        assertEquals("ours", java.nio.file.Files.readString(directory.resolve("AGENTS.md")));

        java.nio.file.Path minimalDir = java.nio.file.Files.createDirectories(directory.resolve("min"));
        assertTrue(AgentsFile.write(minimalDir, true));
        String minimalAgents = java.nio.file.Files.readString(minimalDir.resolve("AGENTS.md"));
        assertFalse(minimalAgents.contains("`npm test`"));
        assertTrue(minimalAgents.contains("npm run build"));
        assertTrue(minimalAgents.lines().allMatch(line -> line.length() <= 120));
    }

    // A Launch that writes what it was asked for: a package.json of older versions, one of no versions for the project
    // current, none for empty, and an error for failing
    private Path launch() throws IOException {
        Path script = directory.resolve("launch.sh");
        Files.writeString(script, """
            #!/bin/sh
            echo "$@" > "%s"
            case "$2" in
              --list-features) exit 0 ;;
              failing) exit 3 ;;
              empty) mkdir empty; exit 0 ;;
              current) mkdir current; echo '{"micronaut": "none"}' > current/package.json; exit 0 ;;
            esac
            mkdir "$2"
            printf '{\\n  "micronaut": {\\n    "core": "1.0.0",\\n    "platform": "1.0.0"\\n  }\\n}\\n' > "$2/package.json"
            """.formatted(directory.resolve("arguments.txt").toAbsolutePath()));
        assertTrue(script.toFile().setExecutable(true));
        return script;
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
