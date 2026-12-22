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
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What the command says and returns before it starts any process: its usage, the mistakes of its arguments and of
 * the project, a resolution that cannot be done, and clean.
 */
class MicronautMainCommandTest {

    private static final String SNAPSHOTS = "pyronaut.sonatype.snapshots.enabled";

    @TempDir
    Path directory;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private PrintStream originalErr;
    private String originalSnapshots;

    @BeforeEach
    void captureOutput() {
        originalOut = System.out;
        originalErr = System.err;
        originalSnapshots = System.getProperty(SNAPSHOTS);
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreOutput() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        if (originalSnapshots == null) {
            System.clearProperty(SNAPSHOTS);
        } else {
            System.setProperty(SNAPSHOTS, originalSnapshots);
        }
    }

    @Test
    void helpPrintsTheUsage() {
        assertEquals(0, MicronautMain.run(new String[]{"--help"}));
        assertTrue(out().startsWith("Usage: micronaut <command>"), this::out);
        assertEquals(0, MicronautMain.run(new String[]{"-h", "--offline"}));
    }

    @Test
    void createHasOptionsOfItsOwnAndNeedsNoProject() {
        assertEquals(0, MicronautMain.run(new String[]{"create", "--help"}));
        assertTrue(out().startsWith("Usage: micronaut create <name>"), this::out);

        assertEquals(2, MicronautMain.run(new String[]{"create", "--offline"}));
        assertTrue(err().startsWith("Unknown argument: --offline"), this::err);
    }

    @Test
    void argumentsTheCommandDoesNotKnowArePrintedWithTheUsage() {
        assertEquals(2, MicronautMain.run(new String[]{}));
        assertTrue(err().startsWith("No command"), this::err);
        assertTrue(err().contains("Usage: micronaut"));

        assertEquals(2, MicronautMain.run(new String[]{"build", "--fast"}));
        assertTrue(err().contains("Unknown argument: --fast"), this::err);

        assertEquals(2, MicronautMain.run(new String[]{"build", "run"}));
        assertTrue(err().contains("Unknown argument: run"), this::err);

        assertEquals(2, MicronautMain.run(new String[]{"build", "--project-dir"}));
        assertTrue(err().contains("--project-dir needs a value"), this::err);
    }

    @Test
    void aCommandTheProjectCannotBeReadForSaysWhy() {
        assertEquals(8, MicronautMain.run(new String[]{"build", "--project-dir", directory.toString()}));
        assertTrue(err().startsWith("micronaut: No package.json"), this::err);
    }

    @Test
    void anUnknownCommandIsPrintedWithTheUsage() throws IOException {
        writeProject("[\"mavenCentral\"]");

        assertEquals(2, MicronautMain.run(new String[]{"deploy", "--project-dir", directory.toString()}));
        assertTrue(err().startsWith("Unknown command: deploy"), this::err);
    }

    @Test
    void aRepositoryThatIsTheLocalRepositoryIsRefused() throws IOException {
        Path local = Files.createDirectories(directory.resolve("m2"));
        writeProject("[\"" + local.toUri() + "\"]");

        assertEquals(8, MicronautMain.run(new String[]{"sync", "--project-dir", directory.toString(), "--local-repository", local.toString()}));
        assertTrue(err().contains("is the local Maven repository the artifacts are resolved into"), this::err);
        // nothing was resolved
        assertFalse(Files.exists(directory.resolve(".micronaut/resolved/sync.sha256")));
    }

    @Test
    void anExplicitSettingOfSonatypeSnapshotsIsLeftAsItIs() throws IOException {
        Path local = Files.createDirectories(directory.resolve("empty-m2"));
        writeProject("[\"mavenCentral\"]");
        System.setProperty(SNAPSHOTS, "true");

        assertEquals(4, MicronautMain.run(new String[]{"sync", "--offline", "--project-dir", directory.toString(),
            "--local-repository", local.toString()}), this::err);
        assertEquals("true", System.getProperty(SNAPSHOTS));
    }

    @Test
    void aResolutionThatCannotBeDoneOfflineFailsEveryCommandThatNeedsIt() throws IOException {
        Path local = Files.createDirectories(directory.resolve("empty-m2"));
        writeProject("[\"mavenCentral\"]");
        System.clearProperty(SNAPSHOTS);

        for (String command : new String[]{"sync", "build", "run", "dev", "test"}) {
            err.reset();
            assertEquals(4, MicronautMain.run(new String[]{command, "--offline", "--timings", "--project-dir", directory.toString(),
                "--local-repository", local.toString()}), command + ": " + err());
            assertTrue(err().startsWith("micronaut: "), this::err);
        }
        // a command of this project resolves from the repositories it names, unless the environment asks for
        // Sonatype's snapshots, and puts the setting back as it was once it resolved
        assertNull(System.getProperty(SNAPSHOTS));
        assertFalse(Files.exists(directory.resolve("micronaut.lock")));

        // checked against a lock, or verified against the one there, it fails as well, and leaves the lock alone
        assertNotEquals(0, MicronautMain.run(new String[]{"sync", "--offline", "--locked", "--project-dir", directory.toString(),
            "--local-repository", local.toString()}));
        Files.writeString(directory.resolve("micronaut.lock"), "{}");
        assertNotEquals(0, MicronautMain.run(new String[]{"sync", "--offline", "--project-dir", directory.toString(),
            "--local-repository", local.toString()}));
        assertEquals("{}", Files.readString(directory.resolve("micronaut.lock")));
    }

    @Test
    void withoutTheOptionTheLocalRepositoryIsTheOneMavenIsToldOf() throws IOException {
        assumeTrue(System.getenv("MICRONAUT_LOCAL_REPOSITORY") == null, "the environment names the local repository");
        Path local = Files.createDirectories(directory.resolve("maven-m2"));
        writeProject("[\"" + local.toUri() + "\"]");
        String previous = System.getProperty("maven.repo.local");
        System.setProperty("maven.repo.local", local.toString());
        try {
            assertEquals(8, MicronautMain.run(new String[]{"sync", "--offline", "--project-dir", directory.toString()}));
            assertTrue(err().contains("is the local Maven repository the artifacts are resolved into"), this::err);
        } finally {
            if (previous == null) {
                System.clearProperty("maven.repo.local");
            } else {
                System.setProperty("maven.repo.local", previous);
            }
        }
    }

    @Test
    void cleanRemovesTheStateOfTheProject() throws IOException {
        writeProject("[\"mavenCentral\"]");
        Path state = Files.createDirectories(directory.resolve(".micronaut/resolved"));
        Files.writeString(state.resolve("runtime.classpath"), "a.jar\n");

        assertEquals(0, MicronautMain.run(new String[]{"clean", "--project-dir", directory.toString()}));

        assertFalse(Files.exists(directory.resolve(".micronaut")));
        assertTrue(Files.exists(directory.resolve(Project.FILE_NAME)));
    }

    @Test
    void cleanRemovesTheStateOfAProjectWithALibraryInstalledWithoutItsJar() throws IOException {
        Files.writeString(directory.resolve(Project.FILE_NAME), """
            { "name": "shop", "version": "1.0.0", "dependencies": { "unbuilt": "1.0.0" }, "micronaut": { "repositories": ["mavenCentral"] } }
            """);
        Path unbuilt = Files.createDirectories(directory.resolve("node_modules/unbuilt"));
        Files.writeString(unbuilt.resolve(Project.FILE_NAME), """
            { "name": "unbuilt", "version": "1.0.0", "micronaut": { "packaging": { "format": "library" } } }
            """);
        Files.createDirectories(directory.resolve(".micronaut/resolved"));

        assertEquals(0, MicronautMain.run(new String[]{"clean", "--project-dir", directory.toString()}), this::err);
        assertFalse(Files.exists(directory.resolve(".micronaut")));
        // the libraries are read by the other commands
        assertEquals(8, MicronautMain.run(new String[]{"build", "--project-dir", directory.toString()}));
        assertTrue(err().contains("has no dist/unbuilt-1.0.0.jar"), this::err);
    }

    private void writeProject(String repositories) throws IOException {
        Files.writeString(directory.resolve(Project.FILE_NAME), """
            {
              "name": "shop",
              "version": "1.0.0",
              "micronaut": {
                "repositories": %s,
                "dependencies": { "runtime": ["io.micronaut:micronaut-http-server-netty"] }
              }
            }
            """.formatted(repositories));
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
