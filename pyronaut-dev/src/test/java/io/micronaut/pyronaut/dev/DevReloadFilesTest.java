package io.micronaut.pyronaut.dev;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
