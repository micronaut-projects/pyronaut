package io.micronaut.pyronaut.config.model.python;

import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.ProjectModelReader;
import io.micronaut.pyronaut.config.model.PyronautManagedVersions;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SuppressWarnings("removal")
class PyprojectReaderTest {

    @TempDir
    Path tempDir;

    private final ProjectModelReader reader = PythonProject.reader();

    @Test
    void parseCanonicalPyproject() throws URISyntaxException {
        var fixture = PyprojectReaderTest.class.getResource("/fixtures/pyproject.toml");
        assertNotNull(fixture);
        ProjectModel model = reader.readFile(Path.of(fixture.toURI()));

        assertEquals("pyronaut-demo", model.project().name());
        assertEquals("1.0.0", model.project().version());
        assertEquals("setuptools.build_meta", model.buildSystem().buildBackend());
        assertEquals(PyronautManagedVersions.micronautCoreVersion(), model.settings().coreVersion());
        assertEquals(PyronautManagedVersions.micronautPlatformVersion(), model.settings().platformVersion());
        assertEquals(2, model.settings().repositories().size());
        assertEquals(8, model.settings().dependencies().runtime().size());
        assertEquals(1, model.settings().dependencies().developmentRuntime().size());
        assertEquals("io.micronaut.controlpanel:micronaut-control-panel-management", model.settings().dependencies().developmentRuntime().getFirst());
        assertEquals(2, model.settings().dependencies().build().size());
        assertEquals(4, model.settings().dependencies().test().size());
        assertEquals(true, model.settings().run().bannerEnabled());
        assertNull(model.settings().controlPanel().enabled());
        assertEquals("/control-panel", model.settings().controlPanel().path());
        assertEquals(Boolean.FALSE, model.settings().controlPanel().productionEnabled());
        assertEquals(PythonProject.WHEEL_JVM, model.settings().packaging().format());
        assertEquals("jvm", model.settings().build().mode());
        assertEquals(Boolean.TRUE, PythonSettings.of(model).bytecodeEnabled());
        assertEquals("jvm", PythonSettings.of(model).processor().mode());
        assertEquals(Boolean.FALSE, PythonSettings.of(model).processor().incremental());
        assertEquals("conservative", PythonSettings.of(model).processor().pythonIncrementalMode());
        assertEquals(Boolean.FALSE, PythonSettings.of(model).processor().daemon());
        assertEquals("warn", PythonSettings.of(model).processor().typeCheck().mode());
        assertEquals("annotated", PythonSettings.of(model).processor().staticCompilation().mode());
        assertEquals("build/reports/static", PythonSettings.of(model).processor().staticCompilation().report());
        assertEquals(Boolean.TRUE, PythonSettings.of(model).processor().staticCompilation().strict());
        assertEquals("src", PythonSettings.of(model).sources());
        assertEquals("tests", PythonSettings.of(model).testSources());
        assertEquals("src-java", model.settings().sources().java());
        assertEquals("test-java", model.settings().sources().javaTest());
        assertEquals("config", model.settings().sources().resources());
        assertEquals("tests-config", model.settings().sources().testResources());
        assertEquals(List.of(), model.settings().sources().additionalResources());
        assertEquals(List.of(), model.settings().sources().additionalTestResources());
        assertEquals("ee", model.settings().toolchain().distribution());
        assertEquals("jvm", model.settings().toolchain().type());
        assertEquals(Integer.valueOf(25), model.settings().toolchain().javaVersion());
        assertNotNull(PythonSettings.of(model).ideStubs());
        assertEquals(Boolean.TRUE, PythonSettings.of(model).ideStubs().enabled());
        assertEquals("vscode", PythonSettings.of(model).ideStubs().ide());
        assertEquals(List.of("io.micronaut", "jakarta"), PythonSettings.of(model).ideStubs().packages());
        assertEquals(List.of("*ModuleInfo"), PythonSettings.of(model).ideStubs().excludePatterns());
        assertEquals("__pyronaut__/ide-stubs", PythonSettings.of(model).ideStubs().destinationDir());
        assertNotNull(model.settings().build().metadata());
        assertEquals(List.of(), model.settings().build().metadata().excludedModules());
        assertNotNull(model.settings().build().docker());
        assertNotNull(model.settings().validation());
        assertEquals(Boolean.TRUE, model.settings().validation().enabled());
        assertEquals(Boolean.TRUE, model.settings().validation().failOnNotPresent());
        assertEquals("both", model.settings().validation().format());
        assertEquals(List.of("dev"), model.settings().validation().run().environments());
        assertEquals(List.of("test"), model.settings().validation().test().environments());
        assertEquals(List.of(), model.settings().validation().production().environments());
        assertNotNull(model.settings().testResources());
        assertEquals(false, model.settings().testResources().configured());
        assertEquals(Boolean.TRUE, model.settings().testResources().enabled());
        assertEquals(Boolean.TRUE, model.settings().testResources().inferClasspath());
        assertEquals(Integer.valueOf(600), model.settings().testResources().clientTimeout());
        assertEquals(Boolean.FALSE, model.settings().testResources().sharedServer());
        assertEquals("none", model.settings().testResources().startupOptimization());
    }

    @Test
    void parsesPythonBytecodeConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.build.python-bytecode]
            enabled = true
            """);

        ProjectModel model = reader.readFile(file);

        assertEquals(Boolean.TRUE, PythonSettings.of(model).bytecodeEnabled());
    }

    @Test
    void pythonBytecodeConfigurationDefaultsToEnabled() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"
            """);

        ProjectModel model = reader.readFile(file);

        assertEquals(Boolean.TRUE, PythonSettings.of(model).bytecodeEnabled());
    }

    @Test
    void packagingDefaultsToJvmWheel() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, "[project]\nname = \"demo\"\n");

        ProjectModel model = reader.readFile(file);

        assertEquals(PythonProject.WHEEL_JVM, model.settings().packaging().format());
        assertEquals("jvm", model.settings().build().mode());
    }

    @Test
    void parsesEveryPackagingFormat() throws IOException {
        for (ProjectModel.PackagingFormat format : PythonProject.PYPROJECT.formats()) {
            Path file = tempDir.resolve("pyproject.toml");
            Files.writeString(file, """
                [project]
                name = "demo"

                [tool.pyronaut.packaging]
                format = "%s"
                """.formatted(format.value()));

            ProjectModel model = reader.readFile(file);

            assertEquals(format, model.settings().packaging().format());
            assertEquals(format.legacyMode(), model.settings().build().mode());
        }
    }

    @Test
    void javaCompatibilityModelDerivesLegacyModeFromPackagingFormat() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, "[project]\nname = \"demo\"\n");
        ProjectModel.Settings defaults = reader.readFile(file).settings();
        ProjectModel.Build contradictoryBuild = new ProjectModel.Build(
            "jvm",
            defaults.build().nativeBase(),
            defaults.build().metadata(),
            defaults.build().docker()
        );

        ProjectModel.Settings canonical = new ProjectModel.Settings(
            defaults.coreVersion(), defaults.platformVersion(), defaults.repositories(),
            new ProjectModel.Packaging(ProjectModel.PackagingFormat.DOCKER_NATIVE),
            defaults.dependencies(), defaults.run(), defaults.controlPanel(), contradictoryBuild,
            defaults.test(), defaults.sources(), defaults.toolchain(),
            defaults.validation(), defaults.testResources(), defaults.controlPanelConfigured(), defaults.language()
        );
        assertEquals("native", canonical.build().mode());

        ProjectModel.Settings unpackaged = new ProjectModel.Settings(
            defaults.coreVersion(), defaults.platformVersion(), defaults.repositories(), null, defaults.dependencies(),
            defaults.run(), defaults.controlPanel(), contradictoryBuild, defaults.test(),
            defaults.sources(), defaults.toolchain(), defaults.validation(),
            defaults.testResources(), defaults.controlPanelConfigured(), defaults.language()
        );
        // a model that was made by hand and names no format has the one every language has: the wheel is what
        // a pyproject.toml has where it names none
        assertEquals(ProjectModel.PackagingFormat.FAT_JAR, unpackaged.packaging().format());
        assertEquals("jvm", unpackaged.build().mode());
        assertEquals(PythonProject.WHEEL_JVM, defaults.packaging().format());
    }

    @Test
    void rejectsLegacyBuildMode() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.build]
            mode = "native"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));

        assertEquals(
            "Unsupported configuration 'tool.pyronaut.build.mode'; use 'tool.pyronaut.packaging.format'",
            exception.getMessage()
        );
    }

    @Test
    void rejectsPackagingAliasesCaseVariantsAndBlankValues() throws IOException {
        for (String value : List.of("jar", "FAT-JAR", "")) {
            Path file = tempDir.resolve("pyproject.toml");
            Files.writeString(file, """
                [project]
                name = "demo"

                [tool.pyronaut.packaging]
                format = "%s"
                """.formatted(value));

            ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));

            assertTrue(exception.getMessage().contains("fat-jar"), exception.getMessage());
        }
    }

    @Test
    void parseCustomSourcesConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.sources]
            python = "app"
            python-test = "spec"
            java = "java-src"
            java-test = "java-test"
            resources = "app-config"
            test-resources = "test-config"
            additional-resources = ["assets", "views"]
            additional-test-resources = ["test-assets", "test-fixtures"]
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("app", PythonSettings.of(model).sources());
        assertEquals("spec", PythonSettings.of(model).testSources());
        assertEquals("java-src", model.settings().sources().java());
        assertEquals("java-test", model.settings().sources().javaTest());
        assertEquals("app-config", model.settings().sources().resources());
        assertEquals("test-config", model.settings().sources().testResources());
        assertEquals(List.of("assets", "views"), model.settings().sources().additionalResources());
        assertEquals(List.of("test-assets", "test-fixtures"), model.settings().sources().additionalTestResources());
        assertEquals(List.of("app-config", "assets", "views", "src/main/resources"), model.settings().validation().run().resourcesDirs());
        assertEquals(List.of("app-config", "assets", "views", "src/main/resources", "test-config", "test-assets", "test-fixtures"), model.settings().validation().test().resourcesDirs());
    }

    @Test
    void parseRunConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.run]
            banner-enabled = false
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(false, model.settings().run().bannerEnabled());
    }

    @Test
    void parseControlPanelConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.control-panel]
            enabled = false
            path = "/admin/control-panel"
            production-enabled = true
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(Boolean.FALSE, model.settings().controlPanel().enabled());
        assertEquals("/admin/control-panel", model.settings().controlPanel().path());
        assertEquals(Boolean.TRUE, model.settings().controlPanel().productionEnabled());
    }

    @Test
    void rejectRelativeControlPanelPath() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.control-panel]
            path = "control-panel"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals(
            "Invalid value for 'tool.pyronaut.control-panel.path': expected an absolute URL path starting with '/'",
            exception.getMessage()
        );
    }

    @Test
    void rejectInvalidFilename() throws IOException {
        Path file = tempDir.resolve("pyroject.toml");
        Files.writeString(file, "[project]\nname='x'\n");

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid config filename 'pyroject.toml'. Expected 'pyproject.toml'", exception.getMessage());
    }

    @Test
    void rejectMissingFile() {
        Path file = tempDir.resolve("pyproject.toml");

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Missing required file 'pyproject.toml' at: " + file, exception.getMessage());
    }

    @Test
    void parseLegacyDependencyKeys() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]
            annotationProcessor = ["io.micronaut:micronaut-context-python"]

            [tool.pyronaut.dependencies]
            compile = ["io.micronaut:micronaut-inject-python"]
            test = ["org.junit.jupiter:junit-jupiter-engine"]
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(1, model.settings().dependencies().runtime().size());
        assertEquals("io.micronaut:micronaut-inject-python", model.settings().dependencies().runtime().getFirst());
        assertEquals(1, model.settings().dependencies().build().size());
        assertEquals("io.micronaut:micronaut-context-python", model.settings().dependencies().build().getFirst());
    }

    @Test
    void parsesBomsAndDependencyExclusions() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"
            [tool.pyronaut.dependencies]
            boms = ["io.netty:netty-bom:4.2.17.Final"]
            exclusions = ["commons:commons-lang"]
            [tool.pyronaut.dependencies.artifact-exclusions]
            "io.netty:netty-handler" = ["commons:commons-lang"]
            """);
        ProjectModel.Dependencies dependencies = reader.readFile(file).settings().dependencies();
        assertEquals(List.of("io.netty:netty-bom:4.2.17.Final"), dependencies.boms());
        assertEquals(List.of("commons:commons-lang"), dependencies.exclusions());
        assertEquals(List.of("commons:commons-lang"), dependencies.artifactExclusions().get("io.netty:netty-handler"));
    }

    @Test
    void readsTablesOfNamesInTheOrderOfTheFile() throws IOException {
        // the text of the model is what a command compares a run with the one before by: a table it reads keeps the
        // order of the file, which is the same in every run
        List<String> names = List.of("zeta", "alpha", "omega", "beta", "kappa", "delta", "sigma", "gamma", "epsilon");
        StringBuilder toml = new StringBuilder("[project]\nname = \"demo\"\n[tool.pyronaut.dependencies.artifact-exclusions]\n");
        names.forEach(name -> toml.append('"').append(name).append(":").append(name).append("\" = [\"x:x\"]\n"));
        toml.append("[tool.pyronaut.test-resources]\nenabled = true\n[tool.pyronaut.test-resources.server-system-properties]\n");
        names.forEach(name -> toml.append(name).append(" = \"x\"\n"));
        toml.append("[tool.pyronaut.test-resources.server-environment]\n");
        names.forEach(name -> toml.append(name).append(" = \"x\"\n"));
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, toml.toString());

        ProjectModel.Settings settings = reader.readFile(file).settings();
        assertEquals(names.stream().map(name -> name + ":" + name).toList(), List.copyOf(settings.dependencies().artifactExclusions().keySet()));
        assertEquals(names, List.copyOf(settings.testResources().serverSystemProperties().keySet()));
        assertEquals(names, List.copyOf(settings.testResources().serverEnvironment().keySet()));
    }

    @Test
    void rejectInvalidToml() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, "[project\nname = \"broken\"\n");

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertTrue(exception.getMessage().startsWith("Invalid TOML in "));
    }

    @Test
    void rejectInvalidRepositoriesType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]
            repositories = "mavenCentral"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid type for 'tool.pyronaut.repositories': expected array", exception.getMessage());
    }

    @Test
    void parseBuildModeDefaultsToJvmWhenMissing() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("jvm", model.settings().build().mode());
    }

    @Test
    void rejectInvalidBuildModeType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.build]
            mode = ["native"]
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals(
            "Unsupported configuration 'tool.pyronaut.build.mode'; use 'tool.pyronaut.packaging.format'",
            exception.getMessage()
        );
    }

    @Test
    void rejectInvalidBuildModeValue() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.build]
            mode = "fast"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals(
            "Unsupported configuration 'tool.pyronaut.build.mode'; use 'tool.pyronaut.packaging.format'",
            exception.getMessage()
        );
    }

    @Test
    void parseProcessorModeDefaultsToJvmWhenMissing() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("jvm", PythonSettings.of(model).processor().mode());
        assertEquals(Boolean.FALSE, PythonSettings.of(model).processor().incremental());
        assertEquals("conservative", PythonSettings.of(model).processor().pythonIncrementalMode());
        assertEquals(Boolean.FALSE, PythonSettings.of(model).processor().daemon());
        assertEquals("off", PythonSettings.of(model).processor().typeCheck().mode());
        assertEquals("off", PythonSettings.of(model).processor().staticCompilation().mode());
        assertEquals("__pyronaut__/reports/static-compilation", PythonSettings.of(model).processor().staticCompilation().report());
        assertEquals(Boolean.FALSE, PythonSettings.of(model).processor().staticCompilation().strict());
    }

    @Test
    void parseProcessorModeWhenConfigured() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.processor]
            mode = "native"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("native", PythonSettings.of(model).processor().mode());
    }

    @Test
    void readsTheProcessorModeAndTestEngineInAnyCase() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.processor]
            mode = "NATIVE"

            [tool.pyronaut.test]
            engine = "JUNIT"
            mode = "Native"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("native", PythonSettings.of(model).processor().mode());
        assertEquals(PythonSettings.TestEngine.JUNIT, PythonSettings.of(model).testEngine());
    }

    @Test
    void parseIncrementalProcessorCompilationWhenConfigured() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.processor]
            incremental = true
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(Boolean.TRUE, PythonSettings.of(model).processor().incremental());
    }

    @Test
    void parsePythonIncrementalModeWhenConfigured() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.processor]
            python-incremental-mode = "optimistic"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("optimistic", PythonSettings.of(model).processor().pythonIncrementalMode());
    }

    @Test
    void parseProcessorDaemonWhenConfigured() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.processor]
            daemon = true
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(Boolean.TRUE, PythonSettings.of(model).processor().daemon());
    }

    @Test
    void rejectInvalidPythonIncrementalMode() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.processor]
            python-incremental-mode = "fast"
            """);

        ProjectModelException exception = assertThrows(
            ProjectModelException.class,
            () -> reader.readFile(file)
        );
        assertEquals(
            "Invalid value for 'tool.pyronaut.processor.python-incremental-mode': "
                + "expected one of [conservative, optimistic]",
            exception.getMessage()
        );
    }

    @Test
    void rejectInvalidIncrementalProcessorType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.processor]
            incremental = "yes"
            """);

        ProjectModelException exception = assertThrows(
            ProjectModelException.class,
            () -> reader.readFile(file)
        );
        assertEquals(
            "Invalid type for 'tool.pyronaut.processor.incremental': expected boolean",
            exception.getMessage()
        );
    }

    @Test
    void rejectInvalidProcessorModeType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.processor]
            mode = ["native"]
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid type for 'tool.pyronaut.processor.mode': expected string", exception.getMessage());
    }

    @Test
    void rejectInvalidProcessorModeValue() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.processor]
            mode = "fast"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid value for 'tool.pyronaut.processor.mode': expected one of [jvm, native]", exception.getMessage());
    }

    @Test
    void parseTestModeDefaultsToJvmWhenMissing() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("jvm", model.settings().test().mode());
        assertEquals(PythonSettings.TestEngine.BOTH, PythonSettings.of(model).testEngine());
    }

    @Test
    void parseTestEngineWhenConfigured() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.test]
            engine = "junit"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(PythonSettings.TestEngine.JUNIT, PythonSettings.of(model).testEngine());
    }

    @Test
    void parseTestModeWhenConfigured() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.test]
            mode = "native"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("native", model.settings().test().mode());
    }

    @Test
    void parseToolchainConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [build-system]
            requires = ["setuptools"]
            build-backend = "setuptools.build_meta"

            [tool.pyronaut]

            [tool.pyronaut.toolchain]
            distribution = "dev"
            type = "native"
            version = "25.1.0-dev+10.1"
            java-version = 25
            release-tag = "jdk-25.1.0-dev-20260429_0111"
            download-url = "https://example.invalid/graalvm-dev.tar.gz"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("dev", model.settings().toolchain().distribution());
        assertEquals("native", model.settings().toolchain().type());
        assertEquals("25.1.0-dev+10.1", model.settings().toolchain().version());
        assertEquals(Integer.valueOf(25), model.settings().toolchain().javaVersion());
        assertEquals("jdk-25.1.0-dev-20260429_0111", model.settings().toolchain().releaseTag());
        assertEquals("https://example.invalid/graalvm-dev.tar.gz", model.settings().toolchain().downloadUrl());
    }

    @Test
    void parseToolchainCamelCaseAliases() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [build-system]
            requires = ["setuptools"]
            build-backend = "setuptools.build_meta"

            [tool.pyronaut]

            [tool.pyronaut.toolchain]
            distribution = "ee"
            javaVersion = 25
            releaseTag = "jdk-25.1.0-dev-20260429_0111"
            downloadUrl = "https://example.invalid/graalvm-ee.tar.gz"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("ee", model.settings().toolchain().distribution());
        assertEquals("jvm", model.settings().toolchain().type());
        assertEquals(Integer.valueOf(25), model.settings().toolchain().javaVersion());
        assertEquals("jdk-25.1.0-dev-20260429_0111", model.settings().toolchain().releaseTag());
        assertEquals("https://example.invalid/graalvm-ee.tar.gz", model.settings().toolchain().downloadUrl());
    }

    @Test
    void rejectInvalidToolchainTypeValue() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.toolchain]
            type = "jit"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid value for 'tool.pyronaut.toolchain.type': expected one of [jvm, native]", exception.getMessage());
    }

    @Test
    void rejectInvalidTestModeType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.test]
            mode = ["native"]
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid type for 'tool.pyronaut.test.mode': expected string", exception.getMessage());
    }

    @Test
    void rejectInvalidTestModeValue() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.test]
            mode = "fast"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid value for 'tool.pyronaut.test.mode': expected one of [jvm, native]", exception.getMessage());
    }

    @Test
    void rejectInvalidTestEngineValue() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.test]
            engine = "fast"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid value for 'tool.pyronaut.test.engine': expected one of [junit, pytest, both]", exception.getMessage());
    }

    @Test
    void acceptTheContinuousTestingModes() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        for (String mode : new String[] {"restart", "process"}) {
            Files.writeString(file, """
                [project]
                name = "demo"

                [tool.pyronaut.test]
                continuous = "%s"
                """.formatted(mode));
            assertEquals(mode, reader.readFile(file).settings().test().continuous());
        }
    }

    @Test
    void readTheLiveTestReportPath() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"
            """);
        assertEquals("/tests/", reader.readFile(file).settings().test().reportPathOrDefault());

        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.test]
            report-path = "/pyronaut/tests/"
            """);
        assertEquals("/pyronaut/tests/", reader.readFile(file).settings().test().reportPathOrDefault());
    }

    @Test
    void rejectInvalidContinuousTestingMode() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.test]
            continuous = "reload"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid value for 'tool.pyronaut.test.continuous': expected one of [restart, process]", exception.getMessage());
    }

    @Test
    void rejectInvalidTestEngineType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.test]
            engine = ["junit"]
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid type for 'tool.pyronaut.test.engine': expected string", exception.getMessage());
    }

    @Test
    void parseBuildMetadataConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.packaging]
            format = "wheel-native"

            [tool.pyronaut.build.metadata]
            enabled = false
            version = "0.9.0"
            repository-url = "https://example.test/metadata.zip"
            excluded-modules = ["org.slf4j:slf4j-api", "ch.qos.logback:logback-classic"]
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("native", model.settings().build().mode());
        assertEquals(Boolean.FALSE, model.settings().build().metadata().enabled());
        assertEquals("0.9.0", model.settings().build().metadata().version());
        assertEquals("https://example.test/metadata.zip", model.settings().build().metadata().repositoryUrl());
        assertEquals(List.of("org.slf4j:slf4j-api", "ch.qos.logback:logback-classic"), model.settings().build().metadata().excludedModules());
    }

    @Test
    void parseBuildDockerConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.build]
            native-base = "build/pyronaut-base/pyronaut-run"

            [tool.pyronaut.build.docker]
            image-name = "example/demo"
            dockerfile = "docker/Dockerfile.jvm"
            dockerfile-native = "docker/Dockerfile.native"
            jvm-base-image = "container-registry.oracle.com/graalvm/jdk:25i6"
            native-builder-image = "container-registry.oracle.com/graalvm/native-image:25i6"
            native-base-image = "gcr.io/distroless/base"
            static-native-builder-image = "container-registry.oracle.com/graalvm/native-image:25i6-muslib-ol8"
            static-native-base-image = "scratch"
            base-image = "registry.example.com/acme/pyronaut-runtime:1"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("build/pyronaut-base/pyronaut-run", model.settings().build().nativeBase());
        assertEquals("example/demo", model.settings().build().docker().imageName());
        assertEquals("docker/Dockerfile.jvm", model.settings().build().docker().dockerfile());
        assertEquals("docker/Dockerfile.native", model.settings().build().docker().dockerfileNative());
        assertEquals("container-registry.oracle.com/graalvm/jdk:25i6", model.settings().build().docker().jvmBaseImage());
        assertEquals("container-registry.oracle.com/graalvm/native-image:25i6", model.settings().build().docker().nativeBuilderImage());
        assertEquals("gcr.io/distroless/base", model.settings().build().docker().nativeBaseImage());
        assertEquals("container-registry.oracle.com/graalvm/native-image:25i6-muslib-ol8", model.settings().build().docker().staticNativeBuilderImage());
        assertEquals("scratch", model.settings().build().docker().staticNativeBaseImage());
        assertEquals("registry.example.com/acme/pyronaut-runtime:1", model.settings().build().docker().baseImage());
    }

    @Test
    void rejectsRemovedBuildBaseImageConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.build]
            base-image = "default"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));

        assertTrue(exception.getMessage().contains("base-image"), exception.getMessage());
    }

    @Test
    void parseBuildDockerCamelCaseAliases() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.build]
            [tool.pyronaut.build.docker]
            imageName = "example/demo"
            dockerfileNative = "DockerfileNative"
            jvmBaseImage = "example/jvm"
            nativeBuilderImage = "example/builder"
            nativeBaseImage = "example/native"
            staticNativeBuilderImage = "example/static-builder"
            staticNativeBaseImage = "example/static-native"
            baseImage = "example/runtime"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(null, model.settings().build().nativeBase());
        assertEquals("example/demo", model.settings().build().docker().imageName());
        assertEquals("DockerfileNative", model.settings().build().docker().dockerfileNative());
        assertEquals("example/jvm", model.settings().build().docker().jvmBaseImage());
        assertEquals("example/builder", model.settings().build().docker().nativeBuilderImage());
        assertEquals("example/native", model.settings().build().docker().nativeBaseImage());
        assertEquals("example/static-builder", model.settings().build().docker().staticNativeBuilderImage());
        assertEquals("example/static-native", model.settings().build().docker().staticNativeBaseImage());
        assertEquals("example/runtime", model.settings().build().docker().baseImage());
    }

    @Test
    void parseIdeStubConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.ide-stubs]
            enabled = false
            ide = "pycharm"
            packages = ["io.micronaut.http", "jakarta.inject"]
            exclude-patterns = ["*ModuleInfo", "io.micronaut.http.internal.*"]
            destination-dir = "__pyronaut__/custom-stubs"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(Boolean.FALSE, PythonSettings.of(model).ideStubs().enabled());
        assertEquals("pycharm", PythonSettings.of(model).ideStubs().ide());
        assertEquals(List.of("io.micronaut.http", "jakarta.inject"), PythonSettings.of(model).ideStubs().packages());
        assertEquals(List.of("*ModuleInfo", "io.micronaut.http.internal.*"), PythonSettings.of(model).ideStubs().excludePatterns());
        assertEquals("__pyronaut__/custom-stubs", PythonSettings.of(model).ideStubs().destinationDir());
    }

    @Test
    void rejectInvalidBuildMetadataEnabledType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.build.metadata]
            enabled = "yes"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid type for 'tool.pyronaut.build.metadata.enabled': expected boolean", exception.getMessage());
    }

    @Test
    void parseValidationConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.validation]
            enabled = true
            fail-on-not-present = false
            deduce-environments = true
            validate-dependency-injection = true
            dependency-injection-validation-strategy = "all-beans"
            format = "json"
            suppressions = ["micronaut.config.deprecated"]
            suppress-inject-errors = ["missing.bean"]
            project-base-dir = "src"
            resources-dirs = ["src/main/resources"]

            [tool.pyronaut.validation.run]
            environments = ["dev", "cloud"]
            include-default-environment = false
            override-classpath = true
            classpath = ["/tmp/run-cp"]
            additional-classpath = ["/tmp/additional"]
            resources-dirs = ["src/run/resources"]
            output-dir = "build/reports/run"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals(Boolean.TRUE, model.settings().validation().enabled());
        assertEquals(Boolean.FALSE, model.settings().validation().failOnNotPresent());
        assertEquals(Boolean.TRUE, model.settings().validation().validateDependencyInjection());
        assertEquals("all-beans", model.settings().validation().dependencyInjectionValidationStrategy());
        assertEquals("json", model.settings().validation().format());
        assertEquals(List.of("micronaut.config.deprecated"), model.settings().validation().suppressions());
        assertEquals(List.of("missing.bean"), model.settings().validation().suppressInjectErrors());
        assertEquals(List.of("dev", "cloud"), model.settings().validation().run().environments());
        assertEquals(Boolean.TRUE, model.settings().validation().run().overrideClasspath());
        assertEquals(List.of("/tmp/run-cp"), model.settings().validation().run().classpath());
    }

    @Test
    void rejectInvalidValidationFailOnNotPresentType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.validation]
            fail-on-not-present = "yes"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid type for 'tool.pyronaut.validation.fail-on-not-present': expected boolean", exception.getMessage());
    }

    @Test
    void parseTestResourcesConfiguration() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.test-resources]
            enabled = true
            version = "2.9.0"
            explicit-port = 18081
            infer-classpath = false
            additional-modules = ["jdbc-postgresql"]
            client-timeout = 90
            shared-server = true
            shared-server-namespace = "demo"
            logs-dir = "var/test-resources-logs"
            server-idle-timeout-minutes = 15
            debug-server = true
            java-executable = "/opt/jdk/bin/java"
            startup-optimization = "leyden"
            leyden-jvm-args = ["--enable-preview", "-XX:+UseFastUnorderedTimeStamps"]

            [tool.pyronaut.test-resources.server-system-properties]
            "micronaut.server.host" = "127.0.0.1"

            [tool.pyronaut.test-resources.server-environment]
            "TEST_RESOURCES_MODE" = "standalone"
            """);

        ProjectModel model = reader.readFile(file);
        ProjectModel.TestResources testResources = model.settings().testResources();
        assertEquals(true, testResources.configured());
        assertEquals(Boolean.TRUE, testResources.enabled());
        assertEquals("2.9.0", testResources.version());
        assertEquals(Integer.valueOf(18081), testResources.explicitPort());
        assertEquals(Boolean.FALSE, testResources.inferClasspath());
        assertEquals(List.of("jdbc-postgresql"), testResources.additionalModules());
        assertEquals(Integer.valueOf(90), testResources.clientTimeout());
        assertEquals(Boolean.TRUE, testResources.sharedServer());
        assertEquals("demo", testResources.sharedServerNamespace());
        assertEquals("var/test-resources-logs", testResources.logsDir());
        assertEquals(Integer.valueOf(15), testResources.serverIdleTimeoutMinutes());
        assertEquals(Map.of("micronaut.server.host", "127.0.0.1"), testResources.serverSystemProperties());
        assertEquals(Map.of("TEST_RESOURCES_MODE", "standalone"), testResources.serverEnvironment());
        assertEquals(Boolean.TRUE, testResources.debugServer());
        assertEquals("/opt/jdk/bin/java", testResources.javaExecutable());
        assertEquals("leyden", testResources.startupOptimization());
        assertEquals(List.of("--enable-preview", "-XX:+UseFastUnorderedTimeStamps"), testResources.leydenJvmArgs());
    }

    @Test
    void rejectInvalidTestResourcesClientTimeoutType() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.test-resources]
            client-timeout = "fast"
            """);

        ProjectModelException exception = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid type for 'tool.pyronaut.test-resources.client-timeout': expected integer", exception.getMessage());
    }

    @Test
    void parseCamelCaseAliasesForCompatibility() throws IOException {
        Path file = tempDir.resolve("pyproject.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.build.metadata]
            repositoryUrl = "https://example.test/metadata.zip"
            excludedModules = ["org.slf4j:slf4j-api"]

            [tool.pyronaut.validation]
            failOnNotPresent = false
            validateDependencyInjection = true
            dependencyInjectionValidationStrategy = "all-beans"

            [tool.pyronaut.testResources]
            explicitPort = 18081
            inferClasspath = false
            clientTimeout = 90
            sharedServer = true
            sharedServerNamespace = "demo"
            logsDir = "logs"
            serverIdleTimeoutMinutes = 15
            debugServer = true
            javaExecutable = "/opt/jdk/bin/java"
            startupOptimization = "leyden"
            leydenJvmArgs = ["--enable-preview"]

            [tool.pyronaut.testResources.serverSystemProperties]
            "micronaut.server.host" = "127.0.0.1"
            """);

        ProjectModel model = reader.readFile(file);
        assertEquals("https://example.test/metadata.zip", model.settings().build().metadata().repositoryUrl());
        assertEquals(List.of("org.slf4j:slf4j-api"), model.settings().build().metadata().excludedModules());
        assertEquals(Boolean.FALSE, model.settings().validation().failOnNotPresent());
        assertEquals(Boolean.TRUE, model.settings().validation().validateDependencyInjection());
        assertEquals("all-beans", model.settings().validation().dependencyInjectionValidationStrategy());
        assertEquals(Boolean.TRUE, model.settings().testResources().configured());
        assertEquals(Integer.valueOf(18081), model.settings().testResources().explicitPort());
        assertEquals(Boolean.FALSE, model.settings().testResources().inferClasspath());
        assertEquals(Integer.valueOf(90), model.settings().testResources().clientTimeout());
        assertEquals(Boolean.TRUE, model.settings().testResources().sharedServer());
        assertEquals("demo", model.settings().testResources().sharedServerNamespace());
        assertEquals("logs", model.settings().testResources().logsDir());
        assertEquals(Integer.valueOf(15), model.settings().testResources().serverIdleTimeoutMinutes());
        assertEquals(Boolean.TRUE, model.settings().testResources().debugServer());
        assertEquals("/opt/jdk/bin/java", model.settings().testResources().javaExecutable());
        assertEquals("leyden", model.settings().testResources().startupOptimization());
        assertEquals(List.of("--enable-preview"), model.settings().testResources().leydenJvmArgs());
        assertEquals(Map.of("micronaut.server.host", "127.0.0.1"), model.settings().testResources().serverSystemProperties());
    }
}
