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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The command line of {@code micronaut add}, and a feature added with what a stand-in for Micronaut Launch writes.
 */
class AddCommandRunTest {

    private static final String PACKAGE_JSON = """
        {
          "name": "@acme/shop",
          "version": "1.0.0",
          "micronaut": {
            "dependencies": {
              "runtime": [
                "io.micronaut:micronaut-http-server-netty"
              ]
            }
          }
        }
        """;

    @TempDir
    Path directory;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private PrintStream originalErr;
    private Path project;

    @BeforeEach
    void captureOutput() throws IOException {
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        project = Files.createDirectories(directory.resolve("project"));
        Files.writeString(project.resolve(Project.FILE_NAME), PACKAGE_JSON);
        Files.writeString(project.resolve(AddCommand.FEATURES_FILE), "sourceLanguage: typescript\nfeatures: [netty-server]\n");
    }

    @AfterEach
    void restoreOutput() {
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    @Test
    void theUsageIsAskedForOrTheCommandLineIsWrong() throws IOException, InterruptedException {
        assertEquals(0, AddCommand.run(List.of("--help")));
        assertTrue(out.toString().startsWith("Usage: micronaut add"));

        assertEquals(2, AddCommand.run(List.of("--force")));
        assertTrue(err.toString().contains("Unknown argument: --force"));

        err.reset();
        assertEquals(2, AddCommand.run(List.of("--dry-run", " , ")));
        assertTrue(err.toString().contains("No feature to add"));

        err.reset();
        // a directory that is not named is no option either
        assertEquals(2, AddCommand.run(List.of("validation", "--project-dir")));
        assertTrue(err.toString().contains("Unknown argument: --project-dir"));
    }

    @Test
    void theCommandsWithoutAProjectHaveOptionsOfTheirOwn() {
        assertEquals(0, MicronautMain.run(new String[] {"add", "--help"}));
        assertTrue(out.toString().startsWith("Usage: micronaut add"));
        out.reset();
        assertEquals(0, MicronautMain.run(new String[] {"g", "--help"}));
        assertTrue(out.toString().startsWith("Usage: micronaut generate"));
    }

    @Test
    void aFeatureIsAddedToAProjectThatLaunchCreated() throws IOException, InterruptedException {
        Path plain = Files.createDirectories(directory.resolve("plain"));
        Files.writeString(plain.resolve(Project.FILE_NAME), PACKAGE_JSON);
        assertEquals(8, AddCommand.run(List.of("validation", "--project-dir", plain.toString())));
        assertTrue(err.toString().contains("has no " + AddCommand.FEATURES_FILE), err.toString());

        err.reset();
        Files.writeString(plain.resolve(AddCommand.FEATURES_FILE), "sourceLanguage: typescript\n");
        assertEquals(8, AddCommand.run(List.of("validation", "--project-dir", plain.toString())));
        assertTrue(err.toString().contains("lists no features"), err.toString());

        err.reset();
        assertEquals(8, AddCommand.run(List.of("validation", "--project-dir", directory.resolve("none").toString())));
        assertTrue(err.toString().startsWith("micronaut: No " + Project.FILE_NAME), err.toString());
    }

    @Test
    void whatTheProjectHasIsNotAddedAgainAndAFeatureHasAName() throws IOException, InterruptedException {
        assertEquals(0, AddCommand.run(List.of("netty-server", "--project-dir", project.toString())));
        assertEquals("the project has netty-server already", out.toString().strip());

        assertEquals(2, AddCommand.run(List.of("../etc", "--project-dir", project.toString())));
        assertTrue(err.toString().contains("invalid feature name: ../etc"), err.toString());

        err.reset();
        assertEquals(2, AddCommand.run(List.of("a..b", "--project-dir", project.toString())));
        assertTrue(err.toString().contains("invalid feature name: a..b"), err.toString());
    }

    @Test
    void withoutLaunchNoFeatureIsAdded() throws IOException, InterruptedException {
        assumeTrue(System.getenv(CreateCommand.LAUNCH) == null, "the environment names Micronaut Launch");
        assertEquals(8, AddCommand.run(List.of("validation", "--project-dir", project.toString())));
        assertTrue(err.toString().contains("Name the mn command of a build that does with " + CreateCommand.LAUNCH), err.toString());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void whatLaunchWritesWithTheFeatureIsAddedToTheProject() throws IOException, InterruptedException {
        Path before = template("before", PACKAGE_JSON, "features: [netty-server]");
        Path after = template("after", PACKAGE_JSON.replace("\"io.micronaut:micronaut-http-server-netty\"",
            "\"io.micronaut.validation:micronaut-validation\",\n        \"io.micronaut:micronaut-http-server-netty\""), "features: [netty-server, validation]");
        Files.writeString(after.resolve("README.md"), "# shop\n");
        // the project has a description of its own, and so what Launch adds to package.json is merged into it
        Files.writeString(project.resolve(Project.FILE_NAME), PACKAGE_JSON.replace("\"version\": \"1.0.0\",", "\"version\": \"1.0.0\",\n  \"description\": \"ours\","));
        String launch = launch(before, after, "");

        assertEquals(0, AddCommand.add(launch, directory, project, "shop", List.of("netty-server"), List.of("validation"), true));
        assertTrue(out.toString().contains("package.json: io.micronaut.validation:micronaut-validation would be added to micronaut.dependencies.runtime"), out.toString());
        assertFalse(Files.readString(project.resolve(Project.FILE_NAME)).contains("micronaut-validation"));
        assertFalse(out.toString().contains("npm install"));

        out.reset();
        assertEquals(0, AddCommand.add(launch, directory, project, "shop", List.of("netty-server"), List.of("validation"), false));
        assertTrue(Files.readString(project.resolve(Project.FILE_NAME)).contains("io.micronaut.validation:micronaut-validation"));
        assertEquals("# shop\n", Files.readString(project.resolve("README.md")));
        assertEquals("sourceLanguage: typescript\nfeatures: [netty-server, validation]\n", Files.readString(project.resolve(AddCommand.FEATURES_FILE)));
        assertTrue(out.toString().contains("README.md: created"), out.toString());
        assertTrue(out.toString().contains("Next:"), out.toString());
        assertTrue(out.toString().contains("  npm install"), out.toString());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aLaunchNamedByAPathRelativeToTheCommandsDirectoryIsFound() throws IOException, InterruptedException {
        // Launch runs in a directory of the command's own, so ./mn is found where the command was run, as create finds it
        Path before = template("before", PACKAGE_JSON, "features: [netty-server]");
        Path after = template("after", PACKAGE_JSON.replace("\"io.micronaut:micronaut-http-server-netty\"",
            "\"io.micronaut.validation:micronaut-validation\",\n        \"io.micronaut:micronaut-http-server-netty\""), "features: [netty-server, validation]");
        Path script = Path.of(launch(before, after, ""));
        String relative = "./" + directory.relativize(script);

        assertEquals(0, AddCommand.add(relative, directory, project, "shop", List.of("netty-server"), List.of("validation"), false), err.toString());
        assertTrue(Files.readString(project.resolve(Project.FILE_NAME)).contains("io.micronaut.validation:micronaut-validation"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void whatCouldNotBeAddedIsSaidAndWhatLaunchWroteIsKept() throws IOException, InterruptedException {
        Path before = template("before", PACKAGE_JSON, "features: [netty-server]");
        Path after = template("after", PACKAGE_JSON, "features: [netty-server, validation]");
        Files.writeString(before.resolve("settings.txt"), "one\n");
        Files.writeString(after.resolve("settings.txt"), "two\n");
        Files.writeString(project.resolve("settings.txt"), "ours\n");
        String launch = launch(before, after, "");

        assertEquals(1, AddCommand.add(launch, directory, project, "shop", List.of("netty-server"), List.of("validation"), false));
        assertTrue(out.toString().contains("not added: settings.txt differs from what Launch wrote, and what Launch writes for it changed"), out.toString());
        Matcher kept = Pattern.compile("What Launch writes with validation is in (.+)").matcher(out.toString());
        assertTrue(kept.find(), out.toString());
        Path written = Path.of(kept.group(1).strip());
        assertEquals("two\n", Files.readString(written.resolve("settings.txt")));
        assertEquals("ours\n", Files.readString(project.resolve("settings.txt")));
        // the features are not listed while one of their files is left
        assertEquals("sourceLanguage: typescript\nfeatures: [netty-server]\n", Files.readString(project.resolve(AddCommand.FEATURES_FILE)));
        deleteTree(written.getParent().getParent());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aProjectLaunchDoesNotWriteEndsTheCommand() throws IOException, InterruptedException {
        Path before = template("before", PACKAGE_JSON, "features: [netty-server]");
        Path after = directory.resolve("nothing");

        assertEquals(3, AddCommand.add(launch(before, after, "echo no such feature >&2; exit 3"), directory, project, "shop", List.of("netty-server"), List.of("validation"), false));
        assertTrue(err.toString().contains("no such feature"), err.toString());
        assertTrue(err.toString().contains("micronaut: Micronaut Launch wrote no project with validation added"), err.toString());

        err.reset();
        // Launch ended well and wrote nothing, for the features the project has
        assertEquals(1, AddCommand.add(launch(after, after, ""), directory, project, "shop", List.of("netty-server"), List.of("validation"), false));
        assertTrue(err.toString().contains("micronaut: Micronaut Launch wrote no project with the features the project lists in " + AddCommand.FEATURES_FILE + ": netty-server"),
            err.toString());
    }

    @Test
    void theTestsAreAddedByThemselvesAndToAMinimalProjectAlone() throws IOException, InterruptedException {
        assertEquals(2, AddCommand.run(List.of(AddCommand.TESTS, "validation", "--project-dir", project.toString())));
        assertTrue(err.toString().contains("`tests` is added by itself, and the features after it: validation"), err.toString());

        assertEquals(0, AddCommand.run(List.of(AddCommand.TESTS, "--project-dir", project.toString())));
        assertEquals("the project has its tests already: only one that was created with --minimal has none", out.toString().strip());
    }

    @Test
    void withoutLaunchTheTestsOfAMinimalProjectWithOtherFeaturesAreNotAdded() throws IOException, InterruptedException {
        assumeTrue(System.getenv(CreateCommand.LAUNCH) == null, "the environment names Micronaut Launch");
        // what the command writes by itself is the tests of a project with nothing but --minimal
        Files.writeString(project.resolve(AddCommand.FEATURES_FILE), "sourceLanguage: typescript\nfeatures: [netty-server, " + CreateCommand.MINIMAL + "]\n");

        assertEquals(8, AddCommand.run(List.of(AddCommand.TESTS, "--project-dir", project.toString())));
        assertTrue(err.toString().contains("Name the mn command of a build that does with " + CreateCommand.LAUNCH), err.toString());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theTestsOfAMinimalProjectAreWhatLaunchWritesForTheSameFeatures() throws IOException, InterruptedException {
        Path before = template("before", PACKAGE_JSON, "features: [netty-server, " + CreateCommand.MINIMAL + "]");
        Path after = template("after", PACKAGE_JSON.replace("\"version\": \"1.0.0\",", "\"version\": \"1.0.0\",\n  \"scripts\": { \"test\": \"micronaut test\" },"),
            "features: [netty-server]");
        // an example that a project which is not minimal has: it is not added with the tests
        Files.writeString(after.resolve("README.md"), "# shop\n");
        Files.writeString(project.resolve(AddCommand.FEATURES_FILE), "sourceLanguage: typescript\nfeatures: [netty-server, " + CreateCommand.MINIMAL + "]\n");
        Path script = directory.resolve("mn-tests");
        Files.writeString(script, """
            #!/bin/sh
            name="$2"
            case "$*" in
              *%s*) source='%s' ;;
              *) source='%s' ;;
            esac
            cp -R "$source" "./$name"
            """.formatted(CreateCommand.MINIMAL, before, after));
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));

        assertEquals(0, AddCommand.addTests(script.toString(), directory, project, "shop", List.of("netty-server", CreateCommand.MINIMAL), false));

        assertTrue(Files.readString(project.resolve(Project.FILE_NAME)).contains("\"test\": \"micronaut test\""));
        assertEquals("sourceLanguage: typescript\nfeatures: [netty-server]\n", Files.readString(project.resolve(AddCommand.FEATURES_FILE)));
        assertFalse(Files.exists(project.resolve("README.md")));
    }

    // A project as Launch would write it, by the name of its directory
    private Path template(String name, String packageJson, String features) throws IOException {
        Path template = Files.createDirectories(directory.resolve("templates").resolve(name));
        Files.writeString(template.resolve(Project.FILE_NAME), packageJson);
        Files.writeString(template.resolve(AddCommand.FEATURES_FILE), "sourceLanguage: typescript\n" + features + "\n");
        return template;
    }

    // A stand-in for the mn command of Launch: create-app <name> ... writes the project of the features it is given,
    // the second template where they have validation and the first where not, unless the failure says otherwise
    private String launch(Path before, Path after, String whenAdded) throws IOException {
        Path script = directory.resolve("mn-" + System.nanoTime());
        Files.writeString(script, """
            #!/bin/sh
            name="$2"
            case "$*" in
              *validation*) %s
                source='%s' ;;
              *) source='%s' ;;
            esac
            echo "writing $name"
            if [ -d "$source" ]; then cp -R "$source" "./$name"; fi
            """.formatted(whenAdded, after, before));
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script.toString();
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walked = Files.walk(root)) {
            for (Path path : walked.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
