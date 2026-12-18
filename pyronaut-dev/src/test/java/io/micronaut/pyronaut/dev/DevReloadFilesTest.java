package io.micronaut.pyronaut.dev;

import io.micronaut.dev.compile.CompilationRequest;
import io.micronaut.dev.compile.CompilationResult;
import io.micronaut.dev.compile.SourceCompiler;
import io.micronaut.dev.compile.SourceKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class DevReloadFilesTest {

    private static final Path INJECT = Path.of("/repo/io/micronaut/micronaut-inject/5.3.0/micronaut-inject-5.3.0.jar");
    private static final Path INJECT_JAVA = Path.of("/repo/micronaut-inject-java-5.3.0.jar");
    private static final Path CORE = Path.of("/repo/micronaut-core-5.3.0.jar");
    private static final Path CLASSES = Path.of("/repo/micronaut-inject");
    private static final Path ROOT = Path.of("/");

    @Test
    void outsideANativeLaunchTheProcessorPathIsKept() {
        List<Path> paths = List.of(INJECT, CORE);

        assertSame(paths, DevReloadFiles.withoutNativeProvidedArtifacts(paths));
        assertSame(paths, DevReloadFiles.withoutNativeProvidedArtifacts(List.of(" ", " "), paths, Path.of("/repo")));
    }

    @Test
    void theJarsOfTheArtifactsTheImageHoldsAreDroppedByGroupAndArtifact() {
        Path otherGroup = Path.of("/repo/com/acme/io/micronaut/micronaut-inject/5.3.0/micronaut-inject-5.3.0.jar");
        List<Path> kept = DevReloadFiles.withoutNativeProvidedArtifacts(
            List.of("io.micronaut:micronaut-inject", "io.micronaut:micronaut-core-processor"),
            List.of(INJECT, otherGroup, INJECT_JAVA, CORE, CLASSES, ROOT), Path.of("/repo"));

        // micronaut-inject-java is another artifact, and a directory or a root is no jar
        assertEquals(List.of(otherGroup, INJECT_JAVA, CORE, CLASSES, ROOT), kept);
    }

    @Test
    void aJarNamedLikeTheArtifactWithoutAVersionIsKept() {
        Path unversioned = Path.of("/repo/micronaut-inject-.jar");
        Path bare = Path.of("/repo/micronaut-inject.jar");

        assertEquals(List.of(unversioned, bare),
            DevReloadFiles.withoutNativeProvidedArtifacts(List.of("micronaut-inject"), List.of(unversioned, bare), Path.of("/repo")));
    }

    @TempDir
    Path project;

    @Test
    void everyCompilationOfTheRuntimeForgetsTheStateAPyronautProcessRecordedMeanwhile() throws Exception {
        Path pyronautDir = project.resolve("__pyronaut__");
        Path fingerprint = pyronautDir.resolve("processor-main.sha256");
        Path incremental = pyronautDir.resolve("incremental/main");
        List<Boolean> seen = new ArrayList<>();
        SourceCompiler compiler = new SourceCompiler() {
            @Override
            public Set<SourceKind> kinds() {
                return Set.of(SourceKind.PYTHON, SourceKind.JAVA);
            }

            @Override
            public CompilationResult compile(CompilationRequest request) {
                seen.add(Files.exists(fingerprint) || Files.exists(incremental));
                return null;
            }
        };
        Path classes = pyronautDir.resolve("classes");
        Map<SourceKind, SourceCompiler> compilers = DevReloadFiles.forgettingProcessorState(
            Map.of(SourceKind.PYTHON, compiler, SourceKind.JAVA, compiler), pyronautDir, Set.of(classes), "main");
        // one compiler for both languages stays one compiler
        assertSame(compilers.get(SourceKind.PYTHON), compilers.get(SourceKind.JAVA));

        for (int i = 0; i < 2; i++) {
            // pyronaut process ran between two compilations of the runtime and recorded its fingerprint
            Files.createDirectories(incremental);
            Files.writeString(fingerprint, "revision A");
            compilers.get(SourceKind.PYTHON).compile(new CompilationRequest(SourceKind.PYTHON, List.of(), Set.of(), Set.of(),
                true, List.of(), List.of(), classes, pyronautDir.resolve("generated"), List.of()));
            assertFalse(Files.exists(fingerprint));
            assertFalse(Files.exists(incremental));
        }
        assertEquals(List.of(false, false), seen);
    }
}
