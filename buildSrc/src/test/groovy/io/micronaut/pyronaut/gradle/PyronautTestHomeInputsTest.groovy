package io.micronaut.pyronaut.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.Files
import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * Runs a task that tracks the test home as its inputs in a real build, so that the inputs are shown to make it out
 * of date rather than only to exist.
 */
class PyronautTestHomeInputsTest {
    private static final List<String> SETTINGS_FILES = [
        ".pyronaut/settings.toml",
        ".config/pyronaut/settings.toml",
        ".m2/settings.xml"
    ]

    @TempDir
    Path directory

    @BeforeEach
    void writeBuild() {
        Files.writeString(directory.resolve("settings.gradle"), "rootProject.name = 'probe'\n")
        Files.writeString(directory.resolve("build.gradle"), """
            buildscript {
                dependencies {
                    // the path comes as a property, so no character in it can break this script
                    classpath files(property('probeClasses'))
                }
            }
            tasks.register('probe') {
                def output = layout.buildDirectory.file('probe.txt')
                outputs.file(output)
                io.micronaut.pyronaut.gradle.PyronautTestHome.trackAsInputs(it)
                doLast {
                    output.get().asFile.text = 'ran'
                }
            }
        """.stripIndent())
        // two homes configured identically, so only the selection tells them apart
        ["home-a", "home-b"].each { home ->
            SETTINGS_FILES.each { path ->
                Path file = directory.resolve(home).resolve(path)
                Files.createDirectories(file.parent)
                Files.writeString(file, "settings\n")
            }
        }
    }

    @Test
    void runsAgainWhenAnotherIdenticallyConfiguredHomeIsSelected() {
        assertEquals(TaskOutcome.SUCCESS, probe("home-a"))
        assertEquals(TaskOutcome.UP_TO_DATE, probe("home-a"))

        assertEquals(TaskOutcome.SUCCESS, probe("home-b"))
        assertEquals(TaskOutcome.UP_TO_DATE, probe("home-b"))

        assertEquals(TaskOutcome.SUCCESS, probe("home-a"))
    }

    @Test
    void runsAgainWhenEachSettingsFileIsEditedInPlace() {
        assertEquals(TaskOutcome.SUCCESS, probe("home-a"))
        assertEquals(TaskOutcome.UP_TO_DATE, probe("home-a"))

        SETTINGS_FILES.eachWithIndex { path, index ->
            Files.writeString(directory.resolve("home-a").resolve(path), "edited settings ${index}\n")
            assertEquals(TaskOutcome.SUCCESS, probe("home-a"), "after editing ${path}")
            assertEquals(TaskOutcome.UP_TO_DATE, probe("home-a"), "after the run that followed editing ${path}")
        }
    }

    private TaskOutcome probe(String home) {
        String classes = new File(PyronautTestHome.protectionDomain.codeSource.location.toURI()).absolutePath
        // Without file system watching every build reads the settings files again: a watch event for an edit made
        // just before a build can reach the daemon after that build has checked its inputs.
        BuildResult result = GradleRunner.create()
            .withProjectDir(directory.toFile())
            .withArguments("probe", "-P${PyronautTestHome.PROPERTY}=${home}".toString(), "-PprobeClasses=${classes}".toString(),
                "--no-watch-fs", "--stacktrace")
            .build()
        result.task(":probe").outcome
    }
}
