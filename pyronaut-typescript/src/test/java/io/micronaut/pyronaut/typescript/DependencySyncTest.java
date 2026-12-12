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

import io.micronaut.pyronaut.nativemetadata.ReachabilityMetadata;
import io.micronaut.pyronaut.resolve.ProjectDependencies;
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
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What sync takes from what it resolved before, and what the command finds of the artifacts it resolved: the
 * coordinates of a jar of the local repository, the tools of GraalVM resolved beside the application and the
 * reachability metadata of a native executable.
 */
class DependencySyncTest {

    private static final String SNAPSHOTS = "pyronaut.sonatype.snapshots.enabled";

    @TempDir
    Path directory;

    private Path repository;
    private CliOptions options;
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PrintStream originalErr;

    @BeforeEach
    void localRepository() throws IOException {
        repository = Files.createDirectories(directory.resolve("m2")).toAbsolutePath().normalize();
        options = CliOptions.parse(new String[]{"sync", "--offline", "--local-repository", repository.toString()});
        originalErr = System.err;
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreErr() {
        System.setErr(originalErr);
    }

    @Test
    void aRunThatLeavesTestResourcesOutChecksTheLockAndDoesNotWriteIt() {
        CliOptions dev = CliOptions.parse(new String[]{"dev"});
        assertEquals(ProjectDependencies.Lock.UPDATE, DependencySync.lockMode(dev, false));
        // PYRONAUT_TEST_RESOURCES_DISABLED for a project with test resources: the lock keeps them for a later run
        assertEquals(ProjectDependencies.Lock.CHECK, DependencySync.lockMode(dev, true));
        assertEquals(ProjectDependencies.Lock.LOCKED, DependencySync.lockMode(CliOptions.parse(new String[]{"dev", "--locked"}), true));
        // and the lock is not recorded anew without them
        CliOptions update = CliOptions.parse(new String[]{"sync", "--update"});
        assertEquals(ProjectDependencies.Lock.RENEW, DependencySync.lockMode(update, false));
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> DependencySync.lockMode(update, true));
        assertTrue(failure.getMessage().contains("PYRONAUT_TEST_RESOURCES_DISABLED"), failure.getMessage());
    }

    @Test
    void aJarOfTheLocalRepositoryIsNamedByWhereItIs() throws IOException {
        Path jar = jar("org/example/tools/widget/1.2.0/widget-1.2.0.jar");
        assertEquals("org.example.tools:widget:1.2.0", DependencySync.coordinates(options, jar));

        // a jar elsewhere, one the repository does not have and one too near its top to have a group are none
        assertNull(DependencySync.coordinates(options, Files.writeString(directory.resolve("other.jar"), "")));
        assertNull(DependencySync.coordinates(options, repository.resolve("org/example/gone/1.0/gone-1.0.jar")));
        assertNull(DependencySync.coordinates(options, jar("widget/1.0/widget-1.0.jar")));
    }

    @Test
    void aToolOfGraalVmIsOfTheVersionOfThePolyglotApiAndAddsOnlyWhatTheApplicationHasNot() throws IOException {
        Project project = project("{}");
        Path polyglot = jar("org/graalvm/polyglot/polyglot/25.0.1/polyglot-25.0.1.jar");
        Path tool = jar("org/graalvm/tools/coverage-tool/25.0.1/coverage-tool-25.0.1.jar");
        // resolved before, beside the application: the tool and the polyglot API it needs
        JvmCommand.write(project.classpathFile("coverage-25.0.1"), polyglot + "\n" + tool + "\n");

        assertEquals(List.of(tool), DependencySync.graalTool(project, options, List.of(polyglot), "coverage", "org.graalvm.tools:coverage-tool",
            "micronaut test --coverage", "the coverage tool"));

        IllegalStateException none = assertThrows(IllegalStateException.class, () -> DependencySync.graalTool(project, options, List.of(tool), "coverage",
            "org.graalvm.tools:coverage-tool", "micronaut test --coverage", "the coverage tool"));
        assertEquals("The application has no GraalVM on its class path that the coverage tool could be added for", none.getMessage());
    }

    @Test
    void anInspectorIsAddedOnlyWhereADebuggerIsAskedFor() throws IOException {
        Project project = project("{}");
        Path polyglot = jar("org/graalvm/polyglot/polyglot/25.0.1/polyglot-25.0.1.jar");
        Path inspector = jar("org/graalvm/tools/chromeinspector-tool/25.0.1/chromeinspector-tool-25.0.1.jar");
        JvmCommand.write(project.classpathFile("inspect-25.0.1"), inspector + "\n");

        assertEquals(List.of(), DependencySync.inspector(project, options, List.of(polyglot)));
        CliOptions debugged = CliOptions.parse(new String[]{"dev", "--inspect", "--local-repository", repository.toString()});
        assertEquals(List.of(inspector), DependencySync.inspector(project, debugged, List.of(polyglot)));
    }

    @Test
    void theReachabilityMetadataIsThatOfTheLibrariesOfTheApplicationLessThoseLeftOut() throws IOException {
        Project project = project("""
            { "build": { "metadata": { "version": "1.0.0", "excludedModules": ["io.netty:netty-common"] } } }
            """);
        // extracted by an earlier build: nothing is resolved
        Path metadata = project.state().resolve("native").resolve("reachability-metadata-1.0.0").resolve("repository");
        metadataRepository(metadata);
        List<Path> runtime = List.of(
            jar("ch/qos/logback/logback-classic/1.5.7/logback-classic-1.5.7.jar"),
            jar("io/netty/netty-common/4.1.115.Final/netty-common-4.1.115.Final.jar"),
            Files.writeString(directory.resolve("classes.jar"), ""));

        ReachabilityMetadata.Selection selection = DependencySync.reachabilityMetadata(project, options, runtime);
        assertEquals(Set.of("ch.qos.logback:logback-classic"), selection.modules());
        assertEquals(List.of(metadata.resolve("ch.qos.logback/logback-classic/1.5.7").toAbsolutePath().normalize()), selection.directories());
    }

    @Test
    void reachabilityMetadataThatIsSwitchedOffIsNone() throws IOException {
        Project project = project("""
            { "build": { "metadata": { "enabled": false } } }
            """);
        assertSame(ReachabilityMetadata.Selection.NONE, DependencySync.reachabilityMetadata(project, options, List.of(jar("a/b/1.0/b-1.0.jar"))));
    }

    @Test
    void aClassPathThatWasNotResolvedIsSaidToBe() throws IOException {
        Project project = project("{}");
        Libraries libraries = Libraries.of(project);
        IllegalStateException unresolved = assertThrows(IllegalStateException.class, () -> DependencySync.classpath(project, libraries, "runtime"));
        assertEquals("The dependencies of the project are not resolved: run `micronaut sync`", unresolved.getMessage());
    }

    @Test
    void aRepositoryOfTheProjectIsNeverTheLocalRepositoryTheArtifactsAreResolvedInto() throws IOException {
        Project project = project("{ \"repositories\": [\"mavenCentral\", \"https://repo.example.com/maven\", \"../m2\"] }");
        IllegalStateException same = assertThrows(IllegalStateException.class, () -> DependencySync.validateRepositories(project, repository));
        assertTrue(same.getMessage().startsWith("The repository ../m2 is the local Maven repository"), same.getMessage());

        DependencySync.validateRepositories(project, Files.createDirectories(directory.resolve("other-m2")));
        DependencySync.validateRepositories(project("{}"), repository);
    }

    @Test
    void anUnchangedProjectIsNotResolvedAgain() throws IOException, InterruptedException {
        Project project = project("{}");
        Libraries libraries = Libraries.of(project);
        Path jar = jar("org/example/widget/1.0/widget-1.0.jar");
        List<Path> lists = Stream.concat(
            Stream.of("build", "runtime", "development-runtime", "test").map(project::classpathFile),
            Stream.of("runtime", "test").map(project::sourcesFile)).toList();
        for (Path list : lists) {
            JvmCommand.write(list, jar + "\n");
        }
        // the stamp of what was resolved, with the settings sync resolves with: the snapshots of Sonatype left out
        // where nothing says otherwise
        String before = System.getProperty(SNAPSHOTS);
        boolean set = before == null && System.getenv("PYRONAUT_SONATYPE_SNAPSHOTS") == null;
        if (set) {
            System.setProperty(SNAPSHOTS, "false");
        }
        try {
            JvmCommand.write(project.state().resolve("resolved").resolve("sync.sha256"),
                DependencySync.resolutionStamp(project, libraries, options, project.directory().resolve(DependencySync.LOCK_FILE), repository, lists));
        } finally {
            if (set) {
                System.clearProperty(SNAPSHOTS);
            }
        }

        assertEquals(0, DependencySync.sync(project, libraries, options, new JvmCommand(true, true), false, false));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("[micronaut] dependencies (as resolved before) in "), err::toString);
        assertEquals(before, System.getProperty(SNAPSHOTS), "the setting of the snapshots is as it was");
        assertEquals(List.of(jar), DependencySync.classpath(project, libraries, "runtime"));
    }

    private Project project(String micronaut) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Files.writeString(project.resolve(Project.FILE_NAME), """
            { "name": "shop", "version": "1.0.0", "micronaut": %s }
            """.formatted(micronaut));
        return Project.load(project);
    }

    private Path jar(String path) throws IOException {
        Path jar = repository.resolve(path);
        Files.createDirectories(jar.getParent());
        return Files.writeString(jar, "");
    }

    // a repository of reachability metadata, as one is extracted from its archive
    private static void metadataRepository(Path repository) throws IOException {
        Path schemas = Files.createDirectories(repository.resolve("schemas"));
        Files.writeString(schemas.resolve("library-and-framework-list-schema-v1.0.0.json"), "{}\n");
        Files.writeString(schemas.resolve("metadata-library-index-schema-v2.0.0.json"), "{}\n");
        Files.writeString(repository.resolve("index.json"), """
            [
              { "module": "ch.qos.logback:logback-classic", "directory": "ch.qos.logback/logback-classic" },
              { "module": "io.netty:netty-common", "directory": "io.netty/netty-common" }
            ]
            """);
        module(repository, "ch.qos.logback/logback-classic", """
            [ { "latest": true, "module": "ch.qos.logback:logback-classic", "metadata-version": "1.5.7", "tested-versions": ["1.5.7"] } ]
            """, "1.5.7");
        module(repository, "io.netty/netty-common", """
            [ { "latest": true, "module": "io.netty:netty-common", "metadata-version": "4.1.115.Final", "tested-versions": ["4.1.115.Final"] } ]
            """, "4.1.115.Final");
    }

    private static void module(Path repository, String directory, String index, String version) throws IOException {
        Path module = Files.createDirectories(repository.resolve(directory));
        Files.writeString(module.resolve("index.json"), index);
        Files.createDirectories(module.resolve(version));
        Files.writeString(module.resolve(version).resolve("reachability-metadata.json"), "{}");
    }
}
