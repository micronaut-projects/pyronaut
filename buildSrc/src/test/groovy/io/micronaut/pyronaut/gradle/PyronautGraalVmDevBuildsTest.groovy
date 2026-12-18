package io.micronaut.pyronaut.gradle

import org.gradle.api.Project
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.Files

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertTrue

class PyronautGraalVmDevBuildsTest {
    @TempDir
    File directory

    @Test
    void javaLauncherReturnsExistingWindowsExecutableDiscoveredByFindJavaHome() {
        File installRoot = new File(directory, "graalvm-win")
        File javaHome = new File(installRoot, "graalvm-community-openjdk-25")
        File javaExe = new File(javaHome, "bin/java.exe")
        javaExe.parentFile.mkdirs()
        javaExe.text = "stub-exe"
        javaExe.setExecutable(true, false)

        Project project = ProjectBuilder.builder().withProjectDir(directory).build()
        String previousOs = System.getProperty("os.name")
        System.setProperty("os.name", "Windows 11")
        try {
            File discovered = PyronautGraalVmDevBuilds.findJavaHome(installRoot)
            assertNotNull(discovered)
            assertEquals(javaHome, discovered)

            JavaLauncher launcher = PyronautGraalVmDevBuilds.javaLauncher(project, discovered, 25, "25.0.1-dev", "Oracle")
            File resolvedExecutable = launcher.executablePath.asFile
            assertEquals(javaExe, resolvedExecutable)
            assertTrue(Files.isRegularFile(resolvedExecutable.toPath()))
            assertTrue(Files.isExecutable(resolvedExecutable.toPath()))
        } finally {
            if (previousOs == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", previousOs)
            }
        }
    }

    @Test
    void javaLauncherReturnsUnixExecutableOnNonWindows() {
        File installRoot = new File(directory, "graalvm-linux")
        File javaHome = new File(installRoot, "graalvm-community-openjdk-25")
        File javaBin = new File(javaHome, "bin/java")
        javaBin.parentFile.mkdirs()
        javaBin.text = "#!/bin/sh\n"
        javaBin.setExecutable(true, false)

        Project project = ProjectBuilder.builder().withProjectDir(directory).build()
        String previousOs = System.getProperty("os.name")
        System.setProperty("os.name", "Linux")
        try {
            File discovered = PyronautGraalVmDevBuilds.findJavaHome(installRoot)
            assertNotNull(discovered)
            assertEquals(javaHome, discovered)

            JavaLauncher launcher = PyronautGraalVmDevBuilds.javaLauncher(project, discovered, 25, "25.0.1-dev", "Oracle")
            File resolvedExecutable = launcher.executablePath.asFile
            assertEquals(javaBin, resolvedExecutable)
            assertTrue(Files.isRegularFile(resolvedExecutable.toPath()))
        } finally {
            if (previousOs == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", previousOs)
            }
        }
    }
}
