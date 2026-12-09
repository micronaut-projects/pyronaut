package io.micronaut.pyronaut.gradle

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.logging.Logger
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Internal
import org.gradle.process.CommandLineArgumentProvider

/**
 * The home directory tests and the Pyronaut tools they start run against.
 *
 * <p>Pyronaut resolves into {@code $HOME/.m2/repository} and reads
 * {@code $HOME/.pyronaut/settings.toml}, and a test process hands {@code HOME}
 * down to every child process while Gradle system properties such as
 * {@code -Dmaven.repo.local} never reach them. Replacing {@code HOME} is
 * therefore what keeps a test run out of the developer's own Maven repository,
 * whose jars the installed {@code pyronaut} runs.
 *
 * <p>{@code user.home} stays as it is: it comes from the passwd entry, and
 * Testcontainers reads its configuration through it.
 *
 * <p>Windows is not supported. There Python finds the home through {@code USERPROFILE}, which is redirected
 * too, but a JVM the tests start, such as a Pyronaut launcher, finds it through {@code user.home}, which the
 * environment cannot change, so it still reads the developer's settings and Maven repository.
 */
final class PyronautTestHome {
    /** Gradle property that selects another test home, for example to test against a prepared repository. */
    static final String PROPERTY = "pyronaut.test.home"

    // These take precedence over HOME in the Pyronaut CLI and tools, so a test process runs without them. They are
    // removed rather than set blank: GraalPy warns on stderr about an XDG variable that is not an absolute path.
    static final List<String> OVERRIDES_OF_HOME = [
        "PYRONAUT_HOME",
        "PYRONAUT_CONFIG_DIR",
        "PYRONAUT_CACHE_DIR",
        "PYRONAUT_DATA_DIR",
        "PYRONAUT_XDG",
        "PYRONAUT_LOCAL_REPOSITORY",
        "XDG_CONFIG_HOME",
        "XDG_CACHE_HOME",
        "XDG_DATA_HOME"
    ]

    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")

    private PyronautTestHome() {
    }

    /**
     * @return the test home: the {@value #PROPERTY} property, or a directory of this checkout that survives {@code clean}
     */
    static File directory(Project project) {
        String configured = project.providers.gradleProperty(PROPERTY).orNull
        configured ? project.rootProject.file(configured) : new File(project.rootDir, ".gradle/test-home")
    }

    /**
     * @return the Maven repository inside the test home
     */
    static File mavenRepository(Project project) {
        new File(directory(project), ".m2/repository")
    }

    /**
     * Makes a task that runs against the test home out of date when another test home is selected or the settings
     * that Pyronaut and Maven read in it change. It tracks the {@value #PROPERTY} property as given rather than the
     * directory's absolute path, which would put this checkout into the task's build cache key.
     *
     * @param task a task that runs tests or Pyronaut tools against the test home
     */
    static void trackAsInputs(Task task) {
        Project project = task.project
        File home = directory(project)
        task.inputs.property("pyronautTestHome", project.providers.gradleProperty(PROPERTY).orElse(""))
        // Which of these exist selects the settings layout Pyronaut reads
        task.inputs.property("pyronautTestHomeLayout", project.providers.provider {
            [".pyronaut", ".config/pyronaut"].findAll { new File(home, it).isDirectory() }.join(",")
        })
        [
            pyronautTestHomeSettings   : ".pyronaut/settings.toml",
            pyronautTestHomeXdgSettings: ".config/pyronaut/settings.toml",
            pyronautTestHomeMavenSettings: ".m2/settings.xml"
        ].each { name, path ->
            task.inputs.files(new File(home, path)).withPropertyName(name)
                .withPathSensitivity(PathSensitivity.NONE).optional()
        }
    }

    /**
     * @return the environment of a process that runs tests. The tools a test uses must still find what is set up
     * in the real home directory, so their locations are passed explicitly. Apply it together with
     * {@link #unsetOverridesOfHome(Map)}.
     */
    static Map<String, String> environment(Project project) {
        environment(project, WINDOWS)
    }

    static Map<String, String> environment(Project project, boolean windows) {
        File realHome = new File(System.getProperty("user.home"))
        Map<String, String> environment = [
            HOME         : directory(project).absolutePath,
            PYENV_ROOT   : PyenvVersions.root().absolutePath,
            DOCKER_CONFIG: System.getenv("DOCKER_CONFIG") ?: new File(realHome, ".docker").absolutePath
        ]
        if (windows) {
            // Python's Path.home() on Windows. Only there: other programs on Linux and macOS have no use for it.
            environment.USERPROFILE = directory(project).absolutePath
        }
        environment
    }

    /**
     * Warns that the test home does not cover the JVMs that tests start on Windows.
     *
     * @param logger the logger of the task that runs tests
     */
    static void warnIfUnsupportedPlatform(Logger logger) {
        if (WINDOWS) {
            logger.warn("Running tests on Windows is not supported: the JVMs they start read user.home, not the " +
                "test home, and can use your own Pyronaut settings and Maven repository. See CONTRIBUTING.md.")
        }
    }

    /**
     * Removes the variables that would take precedence over the test home from a process environment.
     *
     * @param environment the environment of a process that runs tests
     */
    static void unsetOverridesOfHome(Map<String, ?> environment) {
        OVERRIDES_OF_HOME.each { environment.remove(it) }
    }

    /**
     * Passes the repository as a JVM argument rather than a system property, which would put an absolute path
     * of this checkout into the task's build cache key.
     */
    static final class MavenRepositoryArgument implements CommandLineArgumentProvider {
        private final File repository

        MavenRepositoryArgument(File repository) {
            this.repository = repository
        }

        @Internal
        File getRepository() {
            repository
        }

        @Override
        Iterable<String> asArguments() {
            ["-Dmaven.repo.local=${repository.absolutePath}".toString()]
        }
    }
}
