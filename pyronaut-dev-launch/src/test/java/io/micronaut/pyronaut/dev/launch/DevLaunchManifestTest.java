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
package io.micronaut.pyronaut.dev.launch;

import io.micronaut.dev.compile.SourceKind;
import io.micronaut.dev.manifest.DevManifest;
import io.micronaut.dev.manifest.DevMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The manifest a launcher of a guest language writes is the one the development runtime reads, and the marker of a
 * relaunch is taken once, for the status that asks for it.
 */
class DevLaunchManifestTest {

    @TempDir
    Path project;

    @Test
    void theDevelopmentRuntimeReadsWhatWasWritten() throws IOException {
        Path state = project.resolve(".state/dev");
        Path sources = Files.createDirectories(project.resolve("src"));
        // a directory may have a comma in its name, which a value of the manifest is split at
        Path resources = Files.createDirectories(project.resolve("resources, and more"));
        Path classes = project.resolve(".state/classes");
        Path library = Files.createFile(project.resolve("library.jar"));
        DevLaunchManifest described = DevLaunchManifest.in(state, project).set("main-class", "example.Main");
        Path file = described.reloadable(List.of(classes, resources))
            .classpath("compile-classpath", "compile.argfile", List.of(library))
            .sources("typescript", sources, classes, described.argumentFile("options.argfile", List.of("--tsc", "/opt/a path, with a comma/tsc")))
            // a directory that is not there is no source directory
            .sources("java", project.resolve("src-java"), classes, null)
            .set("compile.typescript.at-start", "true")
            .roots("resources.config", List.of(resources, project.resolve("no-such-directory")))
            .write("dev.properties", "Written by a test");

        DevManifest manifest = DevManifest.load(file);

        assertEquals("example.Main", manifest.mainClass());
        assertEquals(project.toAbsolutePath().normalize(), manifest.projectDir());
        assertEquals(DevMode.RUN, manifest.mode());
        assertEquals(List.of(library), manifest.compileClasspath());
        assertEquals(List.of(sources), manifest.sourceRoots(SourceKind.TYPESCRIPT).stream().map(root -> root.path()).toList());
        assertTrue(manifest.sourceRoots(SourceKind.JAVA).isEmpty());
        assertEquals(classes, manifest.classOutput(SourceKind.TYPESCRIPT));
        // an option is a line of its file, whatever it holds
        assertEquals(List.of("--tsc", "/opt/a path, with a comma/tsc"), manifest.compileOptions(SourceKind.TYPESCRIPT));
        assertTrue(manifest.isCompiledAtStart(SourceKind.TYPESCRIPT));
        assertEquals(List.of(resources), manifest.resourceRoots().stream().map(root -> root.path()).toList());
        assertEquals(List.of(classes, resources), manifest.reloadableRoots());
        // the generations are kept beside the manifest, and not below the build directory of a build tool
        assertEquals(state.toAbsolutePath().normalize().resolve("generations"), manifest.generations());
    }

    @Test
    void testModeNamesTheTestSourcesAndTheirOutput() throws IOException {
        Path state = project.resolve(".state/test");
        Path tests = Files.createDirectories(project.resolve("test"));
        Path testClasses = project.resolve(".state/test-classes");
        DevLaunchManifest described = DevLaunchManifest.in(state, project).testMode();
        Path file = described.reloadable(List.of(project.resolve(".state/classes")))
            .classpath("compile-classpath", "compile.argfile", List.of())
            .testSources("typescript", tests, testClasses, described.argumentFile("options.argfile", List.of("--tsc", "tsc")))
            .set("test.runner", "junit-platform")
            .set("test.once", "true")
            .write("test.properties", "Written by a test");

        DevManifest manifest = DevManifest.load(file);

        assertEquals(DevMode.TEST, manifest.mode());
        assertEquals(List.of(tests), manifest.testView().sourceRoots(SourceKind.TYPESCRIPT).stream().map(root -> root.path()).toList());
        assertEquals(testClasses, manifest.testView().classOutput(SourceKind.TYPESCRIPT));
        assertEquals(List.of("--tsc", "tsc"), manifest.testView().compileOptions(SourceKind.TYPESCRIPT));
        assertTrue(manifest.testSettings().once());
    }

    @Test
    void aRelaunchIsTakenOnceAndOnlyForItsStatus() throws IOException {
        Path state = project.resolve(".state/dev");
        assertFalse(RelaunchMarker.taken(state, RelaunchMarker.STATUS));

        assertTrue(RelaunchMarker.mark(state, "generation budget spent"));
        // an application that ends with any other status is not started again
        assertFalse(RelaunchMarker.taken(state, 1));
        assertTrue(RelaunchMarker.taken(state, RelaunchMarker.STATUS));
        assertFalse(RelaunchMarker.taken(state, RelaunchMarker.STATUS));

        // a manifest that is written starts a process anew
        RelaunchMarker.mark(state, "left by a process that was stopped");
        DevLaunchManifest.in(state, project).write("dev.properties", "Written by a test");
        assertFalse(Files.exists(RelaunchMarker.in(state)));
    }

    @Test
    void rejectsPathTraversalAndControlCharactersInManifestAndArgfiles() {
        Path state = project.resolve(".state/dev");
        DevLaunchManifest manifest = DevLaunchManifest.in(state, project);
        assertThrows(IllegalArgumentException.class, () -> manifest.argumentFile("../escape.argfile", List.of("a")));
        assertThrows(IllegalArgumentException.class, () -> manifest.argumentFile("bad.argfile", List.of("ok\n--evil")));
        assertThrows(IllegalArgumentException.class, () -> manifest.write("../dev.properties", "bad"));
    }
}
