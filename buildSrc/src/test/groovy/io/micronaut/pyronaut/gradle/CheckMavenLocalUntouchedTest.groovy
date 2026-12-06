package io.micronaut.pyronaut.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

import static org.junit.jupiter.api.Assertions.assertEquals

class CheckMavenLocalUntouchedTest {
    @TempDir
    Path directory

    @Test
    void reportsAFileWrittenThroughASymlinkedRepository() {
        Path target = Files.createDirectories(directory.resolve("target/repository"))
        Path repository = Files.createDirectories(directory.resolve("home/.m2")).resolve("repository")
        Files.createSymbolicLink(repository, target)
        FileTime since = FileTime.fromMillis(System.currentTimeMillis() - 1000)

        Path written = Files.createDirectories(repository.resolve("org/example/example/1.0")).resolve("example-1.0.jar")
        Files.writeString(written, "jar")

        assertEquals([written.toRealPath()], CheckMavenLocalUntouched.changedFiles(repository, since))
    }

    @Test
    void ignoresAMissingRepository() {
        assertEquals([], CheckMavenLocalUntouched.changedFiles(directory.resolve("missing"), FileTime.fromMillis(0)))
    }
}
