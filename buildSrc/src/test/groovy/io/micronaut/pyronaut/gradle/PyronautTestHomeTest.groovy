package io.micronaut.pyronaut.gradle

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse

class PyronautTestHomeTest {
    @TempDir
    File directory

    @Test
    void pointsPythonAtTheTestHomeOnWindows() {
        Project project = ProjectBuilder.builder().withProjectDir(directory).build()
        String home = new File(project.rootDir, ".gradle/test-home").absolutePath

        Map<String, String> environment = PyronautTestHome.environment(project, true)

        assertEquals(home, environment.HOME)
        assertEquals(home, environment.USERPROFILE)
    }

    @Test
    void leavesUserProfileAloneElsewhere() {
        Project project = ProjectBuilder.builder().withProjectDir(directory).build()

        assertFalse(PyronautTestHome.environment(project, false).containsKey("USERPROFILE"))
    }
}
