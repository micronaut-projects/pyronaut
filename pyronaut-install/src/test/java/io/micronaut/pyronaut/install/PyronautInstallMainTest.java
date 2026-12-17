package io.micronaut.pyronaut.install;

import io.micronaut.pyronaut.config.model.ProjectModel;

import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.PyronautManagedVersions;
import io.micronaut.pyronaut.config.model.python.PyprojectSchema;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.resolve.ChecksumWarningFilter;
import io.micronaut.pyronaut.resolve.DependencyProgressListener;
import io.micronaut.pyronaut.resolve.InstallScope;
import io.micronaut.pyronaut.resolve.MavenClasspathResolver;
import io.micronaut.pyronaut.resolve.MicronautApplicationJsonSchemaBundler;
import io.micronaut.pyronaut.resolve.ProxyConfigurationLoader;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.resolution.ArtifactDescriptorRequest;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transport.file.FileTransporterFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PyronautInstallMainTest {

    @TempDir
    Path tempDir;

    private String previousIdeStubsCacheDir;
    private String previousMavenRepoLocal;
    private String previousSonatypeSnapshotsEnabled;

    @BeforeEach
    void setSharedTestState() {
        previousIdeStubsCacheDir = System.getProperty("pyronaut.ide-stubs.cache-dir");
        System.setProperty("pyronaut.ide-stubs.cache-dir", tempDir.resolve("shared-ide-stubs-cache").toString());
        previousMavenRepoLocal = System.getProperty("maven.repo.local");
        System.setProperty("maven.repo.local", tempDir.resolve("maven-local").toString());
        previousSonatypeSnapshotsEnabled = System.getProperty("pyronaut.sonatype.snapshots.enabled");
        System.setProperty("pyronaut.sonatype.snapshots.enabled", "false");
    }

    @AfterEach
    void restoreSharedTestState() {
        restoreSystemProperty("pyronaut.ide-stubs.cache-dir", previousIdeStubsCacheDir);
        restoreSystemProperty("maven.repo.local", previousMavenRepoLocal);
        restoreSystemProperty("pyronaut.sonatype.snapshots.enabled", previousSonatypeSnapshotsEnabled);
    }

    @Test
    void initializesJavaHomeFromEnvironmentWhenMissing() {
        String previousJavaHome = System.getProperty("java.home");
        try {
            System.clearProperty("java.home");

            PyronautInstallMain.initializeJavaHomeIfMissing(() -> "/tmp/graalvm-home");

            assertEquals("/tmp/graalvm-home", System.getProperty("java.home"));
        } finally {
            restoreJavaHome(previousJavaHome);
        }
    }

    @Test
    void leavesJavaHomeUnsetWhenEnvironmentMissing() {
        String previousJavaHome = System.getProperty("java.home");
        try {
            System.clearProperty("java.home");

            PyronautInstallMain.initializeJavaHomeIfMissing(() -> null);

            assertNull(System.getProperty("java.home"));
        } finally {
            restoreJavaHome(previousJavaHome);
        }
    }

    @Test
    void toolsOnlyBootstrapDoesNotRequireProjectAndForwardsResolutionSettings() throws Exception {
        record Invocation(ProjectModel model, Path repository, boolean offline, boolean refresh) {
        }
        List<Invocation> invocations = new ArrayList<>();
        PyronautInstallMain command = new PyronautInstallMain(
            PythonProject.reader(),
            new MavenClasspathResolver(),
            new PyprojectEditorSupport(),
            new PythonEditorSupport(),
            new ExternalBuildResolver(),
            (model, repository, offline, refresh, progressListener) -> {
                invocations.add(new Invocation(model, repository, offline, refresh));
                return tempDir.resolve("tool-cache/current");
            }
        );
        Path projectlessDirectory = tempDir.resolve("projectless");
        Files.createDirectories(projectlessDirectory);
        command.projectDir = projectlessDirectory;
        command.localRepository = Path.of("custom-repository");
        command.offline = true;
        command.refresh = true;
        command.resolveToolsOnly = true;
        command.progress = "off";

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        assertEquals(1, invocations.size());
        Invocation invocation = invocations.getFirst();
        assertEquals(List.of(), invocation.model().settings().repositories());
        assertNull(invocation.model().settings().coreVersion());
        assertNull(invocation.model().settings().platformVersion());
        assertEquals(projectlessDirectory.resolve("custom-repository").toAbsolutePath().normalize(), invocation.repository());
        assertTrue(invocation.offline());
        assertTrue(invocation.refresh());
    }

    @Test
    void resolvesAndWritesScopedManifests() throws Exception {
        Path repository = tempDir.resolve("repo");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        List<ProjectModel> installedToolModels = new ArrayList<>();
        PyronautInstallMain command = new PyronautInstallMain(
            PythonProject.reader(),
            new MavenClasspathResolver(),
            new PyprojectEditorSupport(),
            new PythonEditorSupport(),
            new ExternalBuildResolver(),
            (model, localRepository, offline, refresh, progressListener) -> {
                installedToolModels.add(model);
                return tempDir.resolve("tool-cache/current");
            }
        );
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        Path buildManifest = cacheDir.resolve("resolved-build-dependencies");
        Path runtimeManifest = cacheDir.resolve("resolved-runtime-dependencies");
        Path developmentRuntimeManifest = cacheDir.resolve("resolved-development-runtime-dependencies");
        Path testManifest = cacheDir.resolve("resolved-test-dependencies");
        Path testResourcesServerManifest = cacheDir.resolve("resolved-test-resources-server-dependencies");
        assertTrue(Files.exists(buildManifest));
        assertTrue(Files.exists(runtimeManifest));
        assertTrue(Files.exists(developmentRuntimeManifest));
        assertTrue(Files.exists(testManifest));
        assertFalse(Files.exists(testResourcesServerManifest));

        List<String> buildEntries = Files.readAllLines(buildManifest, StandardCharsets.UTF_8);
        List<String> runtimeEntries = Files.readAllLines(runtimeManifest, StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(testManifest, StandardCharsets.UTF_8);
        assertEquals(1, buildEntries.size());
        assertTrue(buildEntries.stream().anyMatch(entry -> entry.contains("build-dep")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("test-dep")));
        assertTrue(buildEntries.stream().allMatch(entry -> entry.startsWith(defaultLocalRepository().toString())));
        assertTrue(runtimeEntries.stream().allMatch(entry -> entry.startsWith(defaultLocalRepository().toString())));
        assertTrue(testEntries.stream().allMatch(entry -> entry.startsWith(defaultLocalRepository().toString())));
        assertFalse(Files.exists(project.resolve("__pyronaut__").resolve("m2-repository")));
        assertEquals(1, installedToolModels.size());
        assertEquals("install-test", installedToolModels.getFirst().project().name());
    }

    @Test
    void localRepositoryOptionOverridesDefaultMavenLocal() throws Exception {
        Path repository = tempDir.resolve("repo-local-repository-option");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");

        Path project = tempDir.resolve("project-local-repository-option");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "local-repository-option"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.localRepository = Path.of("custom-local-repository");

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path expectedRuntimeJar = project
            .resolve("custom-local-repository")
            .resolve("com/example/runtime-dep/1.0.0/runtime-dep-1.0.0.jar");
        assertTrue(Files.exists(expectedRuntimeJar));
        assertFalse(Files.exists(defaultLocalRepository().resolve("com/example/runtime-dep/1.0.0/runtime-dep-1.0.0.jar")));
        List<String> runtimeEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(runtimeEntries.contains(expectedRuntimeJar.toAbsolutePath().normalize().toString()));
        assertTrue(runtimeEntries.stream().allMatch(entry -> entry.startsWith(
            project.resolve("custom-local-repository").toAbsolutePath().normalize().toString()
        )));
    }

    @Test
    void cacheMissesWhenLocalRepositoryChanges() throws Exception {
        Path repository = tempDir.resolve("repo-local-repository-cache");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");

        Path project = tempDir.resolve("project-local-repository-cache");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "local-repository-cache"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain firstRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        firstRun.projectDir = project;
        firstRun.localRepository = Path.of("first-local-repository");
        assertEquals(InstallExitCode.SUCCESS.code(), firstRun.call());

        PyronautInstallMain secondRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        secondRun.projectDir = project;
        secondRun.localRepository = Path.of("second-local-repository");
        assertEquals(InstallExitCode.SUCCESS.code(), secondRun.call());

        List<String> runtimeEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"),
            StandardCharsets.UTF_8
        );
        Path expectedRuntimeJar = project
            .resolve("second-local-repository")
            .resolve("com/example/runtime-dep/1.0.0/runtime-dep-1.0.0.jar")
            .toAbsolutePath()
            .normalize();
        assertTrue(runtimeEntries.contains(expectedRuntimeJar.toString()));
        assertTrue(runtimeEntries.stream().allMatch(entry -> entry.startsWith(
            project.resolve("second-local-repository").toAbsolutePath().normalize().toString()
        )));
    }

    @Test
    void installHashChangesWhenBundledControlPanelVersionChanges() throws Exception {
        Path project = tempDir.resolve("project-managed-version-cache");
        Files.createDirectories(project);
        Path pyproject = project.resolve("pyproject.toml");
        Files.writeString(pyproject, """
            [project]
            name = "managed-version-cache"

            [tool.pyronaut]
            """);
        Path localRepository = tempDir.resolve("local-repository");
        String previousControlPanelVersion = System.getProperty("pyronaut.micronaut.control-panel.version");
        String previousProblemJsonVersion = System.getProperty("pyronaut.micronaut.problem-json.version");
        try {
            System.setProperty("pyronaut.micronaut.control-panel.version", "1.0.0");
            String firstHash = ResolutionCache.installHash(pyproject, localRepository);
            System.setProperty("pyronaut.micronaut.control-panel.version", "1.0.1");
            String secondHash = ResolutionCache.installHash(pyproject, localRepository);
            assertNotEquals(firstHash, secondHash);
            // the Problem JSON version the runtime is raised to can change what is resolved too
            System.setProperty("pyronaut.micronaut.problem-json.version", "5.3.0");
            assertNotEquals(secondHash, ResolutionCache.installHash(pyproject, localRepository));
        } finally {
            restoreSystemProperty("pyronaut.micronaut.control-panel.version", previousControlPanelVersion);
            restoreSystemProperty("pyronaut.micronaut.problem-json.version", previousProblemJsonVersion);
        }
    }

    @Test
    void aModelWithOnlyTheCoreVersionTakesThePlatformOfThatVersion() throws Exception {
        Path repository = tempDir.resolve("repo-core-version-only");
        writeArtifact(repository, "com.example", "platform-managed", "2.3.4");
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "1.0.0",
            List.of(new ManagedDependency("com.example", "platform-managed", "2.3.4"))
        );

        Path project = tempDir.resolve("project-core-version-only");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "1.0.0"

            [tool.pyronaut.platform]
            version = ""

            [tool.pyronaut.dependencies]
            runtime = ["com.example:platform-managed"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> runtimeEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.endsWith("platform-managed-2.3.4.jar")));
    }

    @Test
    void injectsMicronautManagementOnlyIntoDevelopmentRuntimeManifest() throws Exception {
        Path repository = tempDir.resolve("repo-management-default");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "development-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut", "micronaut-management", "1.2.3");
        writeArtifact(repository, "io.micronaut.cache", "micronaut-cache-caffeine", "1.2.3");
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "1.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-management", "1.2.3"),
                new ManagedDependency("io.micronaut.cache", "micronaut-cache-caffeine", "1.2.3")
            )
        );

        Path project = tempDir.resolve("project-management-default");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "1.0.0"

            [tool.pyronaut.platform]
            version = "1.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            development-runtime = ["com.example:development-dep:1.0.0"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> developmentEntries = Files.readAllLines(cacheDir.resolve("resolved-development-runtime-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("development-dep")));
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-management")));
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-cache-caffeine")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("development-dep")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-management")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-cache-caffeine")));
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-control-panel-ui")));
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-control-panel-management")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-control-panel-ui")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-control-panel-management")));
    }

    @Test
    void addsControlPanelFeaturesDetectedInDevelopmentRuntimeDependencies() throws Exception {
        Path repository = tempDir.resolve("repo-control-panel-features");
        String controlPanelVersion = PyronautManagedVersions.micronautControlPanelVersion();
        writeArtifact(repository, "io.micronaut.sql", "micronaut-jdbc", "1.0.0");
        writeArtifactWithDependencies(repository, "com.example", "data-dep", "1.0.0",
            List.of(new DependencyCoordinate("io.micronaut.sql", "micronaut-jdbc", "1.0.0")));
        writeArtifact(repository, "io.micronaut", "micronaut-management", "1.2.3");
        writeArtifact(repository, "io.micronaut.cache", "micronaut-cache-caffeine", "1.2.3");
        writeArtifact(repository, "io.micronaut.controlpanel", "micronaut-control-panel-datasource", controlPanelVersion);
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "1.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-management", "1.2.3"),
                new ManagedDependency("io.micronaut.cache", "micronaut-cache-caffeine", "1.2.3")
            )
        );

        Path project = tempDir.resolve("project-control-panel-features");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "1.0.0"

            [tool.pyronaut.platform]
            version = "1.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["com.example:data-dep:1.0.0"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> developmentEntries = Files.readAllLines(cacheDir.resolve("resolved-development-runtime-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-control-panel-datasource")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-control-panel-datasource")));
        // The Caffeine fallback is injected by Pyronaut, not used by the application.
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-cache-caffeine")));
        assertTrue(developmentEntries.stream().noneMatch(entry -> entry.contains("micronaut-control-panel-cache")));
        assertTrue(developmentEntries.stream().noneMatch(entry -> entry.contains("micronaut-control-panel-kafka")));
    }

    @Test
    void doesNotInjectCaffeineWhenCacheImplementationIsAlreadyPresent() throws Exception {
        Path repository = tempDir.resolve("repo-management-existing-cache");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut", "micronaut-management", "1.2.3");
        writeArtifact(repository, "io.micronaut.cache", "micronaut-cache-ehcache", "1.2.3");
        writeArtifact(repository, "io.micronaut.controlpanel", "micronaut-control-panel-cache",
            PyronautManagedVersions.micronautControlPanelVersion());
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "1.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-management", "1.2.3"),
                new ManagedDependency("io.micronaut.cache", "micronaut-cache-caffeine", "1.2.3"),
                new ManagedDependency("io.micronaut.cache", "micronaut-cache-ehcache", "1.2.3")
            )
        );

        Path project = tempDir.resolve("project-management-existing-cache");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "1.0.0"

            [tool.pyronaut.platform]
            version = "1.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0", "io.micronaut.cache:micronaut-cache-ehcache"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> developmentEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-development-runtime-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-management")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-cache-ehcache")));
        assertTrue(developmentEntries.stream().noneMatch(entry -> entry.contains("micronaut-cache-caffeine")));
        // An application cache implementation enables the cache panel.
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-control-panel-cache")));
    }

    @Test
    void skipsDevelopmentControlPanelWhenDisabled() throws Exception {
        Path repository = tempDir.resolve("repo-control-panel-disabled");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut", "micronaut-management", "1.2.3");
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "1.0.0",
            List.of(new ManagedDependency("io.micronaut", "micronaut-management", "1.2.3"))
        );

        Path project = tempDir.resolve("project-control-panel-disabled");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository) + """

            [tool.pyronaut.control-panel]
            enabled = false
            """);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> developmentEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-development-runtime-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(developmentEntries.stream().noneMatch(entry -> entry.contains("micronaut-control-panel-ui")));
        assertTrue(developmentEntries.stream().noneMatch(entry -> entry.contains("micronaut-control-panel-management")));
    }

    @Test
    void productionControlPanelRequiresMicronautSecurity() throws Exception {
        Path repository = tempDir.resolve("repo-control-panel-production-no-security");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-control-panel-production-no-security");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository) + """

            [tool.pyronaut.control-panel]
            production-enabled = true
            """);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.CONFIG_ERROR.code(), command.call());
    }

    @Test
    void productionControlPanelIsIncludedWhenSecurityIsPresent() throws Exception {
        Path repository = tempDir.resolve("repo-control-panel-production-security");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut", "micronaut-management", "5.0.0");
        writeArtifact(repository, "io.micronaut.cache", "micronaut-cache-caffeine", "5.0.0");
        writeArtifact(repository, "io.micronaut.security", "micronaut-security", "4.0.0");
        writeBom(
            repository,
            "io.micronaut",
            "micronaut-core-bom",
            "5.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-management", "5.0.0"),
                new ManagedDependency("io.micronaut.cache", "micronaut-cache-caffeine", "5.0.0")
            )
        );
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "5.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-management", "5.0.0"),
                new ManagedDependency("io.micronaut.cache", "micronaut-cache-caffeine", "5.0.0")
            )
        );

        Path project = tempDir.resolve("project-control-panel-production-security");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            core.version = "5.0.0"
            platform.version = "5.0.0"
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0", "io.micronaut.security:micronaut-security:4.0.0"]
            build = []
            test = []

            [tool.pyronaut.control-panel]
            production-enabled = true

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> runtimeEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-security")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-management")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-cache-caffeine")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-control-panel-ui")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-control-panel-management")));
    }

    @Test
    void injectsMicronautTomlByDefaultWhenManagedByPlatform() throws Exception {
        Path repository = tempDir.resolve("repo-toml-default");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut.toml", "micronaut-toml", "1.2.3");
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "1.0.0",
            List.of(new ManagedDependency("io.micronaut.toml", "micronaut-toml", "1.2.3"))
        );

        Path project = tempDir.resolve("project-toml-default");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "1.0.0"

            [tool.pyronaut.platform]
            version = "1.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            build = ["com.example:build-dep:1.0.0"]
            test = ["com.example:test-dep:1.0.0"]

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-toml")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("test-dep")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-toml")));
    }

    @Test
    void resolvesVersionlessRuntimeDependencyManagedByPlatform() throws Exception {
        Path repository = tempDir.resolve("repo-platform-managed-runtime");
        writeArtifact(repository, "io.micrometer", "context-propagation", "1.2.1");
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "1.0.0",
            List.of(new ManagedDependency("io.micrometer", "context-propagation", "1.2.1"))
        );

        Path project = tempDir.resolve("project-platform-managed-runtime");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "1.0.0"

            [tool.pyronaut.platform]
            version = "1.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["io.micrometer:context-propagation"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("context-propagation-1.2.1.jar")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("context-propagation-1.2.1.jar")));
    }

    @Test
    void resolvesVersionlessPyronautModulesFromPyronautBom() throws Exception {
        Path repository = tempDir.resolve("repo-pyronaut-bom");
        writeArtifact(repository, "io.micronaut.pyronaut", "micronaut-pyronaut-logback", "0.0.99");
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(repository, "io.micronaut.platform", "micronaut-platform", "1.0.0", List.of());
        writeBom(
            repository,
            "io.micronaut.pyronaut",
            "micronaut-pyronaut-bom",
            "9.9.9",
            List.of(new ManagedDependency("io.micronaut.pyronaut", "micronaut-pyronaut-logback", "0.0.99"))
        );

        Path project = tempDir.resolve("project-pyronaut-bom");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "1.0.0"

            [tool.pyronaut.platform]
            version = "1.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["io.micronaut.pyronaut:micronaut-pyronaut-logback"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        MavenClasspathResolver resolver = new MavenClasspathResolver(
            new ProxyConfigurationLoader(),
            System::getenv,
            () -> "9.9.9"
        );
        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), resolver);
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> runtimeEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"),
            StandardCharsets.UTF_8
        );
        assertEquals(1, runtimeEntries.size());
        assertTrue(runtimeEntries.getFirst().contains("micronaut-pyronaut-logback"));
    }

    @Test
    void fallsBackToToolVersionWhenPyronautBomIsUnavailable() throws Exception {
        Path repository = tempDir.resolve("repo-pyronaut-bom-unavailable");
        writeArtifact(repository, "io.micronaut.pyronaut", "micronaut-pyronaut-requests", "9.9.9");
        writeBom(repository, "io.micronaut", "micronaut-core-bom", "1.0.0", List.of());
        writeBom(repository, "io.micronaut.platform", "micronaut-platform", "1.0.0", List.of());

        Path project = tempDir.resolve("project-pyronaut-bom-unavailable");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "1.0.0"

            [tool.pyronaut.platform]
            version = "1.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["io.micronaut.pyronaut:micronaut-pyronaut-requests"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        MavenClasspathResolver resolver = new MavenClasspathResolver(
            new ProxyConfigurationLoader(),
            System::getenv,
            () -> "9.9.9"
        );
        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), resolver);
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> runtimeEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(runtimeEntries.stream().anyMatch(
            entry -> entry.contains("micronaut-pyronaut-requests") && entry.contains("9.9.9")
        ));
    }

    @Test
    void injectsTestResourcesClientOnlyForDevelopmentAndTestWhenConfiguredAndEnabled() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-enabled");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-control-panel", "2.9.0");
        writeBom(repository, "io.micronaut.testresources", "micronaut-test-resources-bom", "2.9.0", List.of());
        writeTestResourcesServerDefaultsBom(repository);

        Path project = tempDir.resolve("project-test-resources-enabled");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyprojectWithTestResources(repository, true));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> buildEntries = Files.readAllLines(cacheDir.resolve("resolved-build-dependencies"), StandardCharsets.UTF_8);
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> developmentEntries = Files.readAllLines(cacheDir.resolve("resolved-development-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);
        List<String> serverEntries = Files.readAllLines(cacheDir.resolve("resolved-test-resources-server-dependencies"), StandardCharsets.UTF_8);

        assertTrue(buildEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        // the client serves the server pyronaut dev or test owns: never on the runtime of run or a packaged application
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")), runtimeEntries::toString);
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client-2.9.0")), developmentEntries::toString);
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("test-dep")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-server")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-core")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-control-panel")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-testcontainers")));
    }

    @Test
    void movesADeclaredTestResourcesClientFromTheRuntimeToTheDevelopmentAndTestClasspaths() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-declared-client");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.8.0");

        // projects generated with test resources declare the client as a runtime dependency
        Path project = tempDir.resolve("project-test-resources-declared-client");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyprojectWithTestResources(repository, false).replace(
            "runtime = [\"com.example:runtime-dep:1.0.0\"]",
            "runtime = [\"com.example:runtime-dep:1.0.0\", \"io.micronaut.testresources:micronaut-test-resources-client:2.8.0\"]"
        ));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> developmentEntries = Files.readAllLines(cacheDir.resolve("resolved-development-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")), runtimeEntries::toString);
        // the declared version moves with it, and is the only client on those classpaths
        for (List<String> entries : List.of(developmentEntries, testEntries)) {
            assertTrue(entries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client-2.8.0")), entries::toString);
            assertEquals(1, entries.stream().filter(entry -> entry.contains("micronaut-test-resources-client")).count(), entries::toString);
        }
    }

    @Test
    void keepsATransitiveTestResourcesClientOffTheRuntimeClasspath() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-transitive-client");
        // a runtime dependency whose POM pulls the client in
        writeArtifactWithDependencies(repository, "com.example", "runtime-dep", "1.0.0",
            List.of(new DependencyCoordinate("io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0")));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");

        Path project = tempDir.resolve("project-test-resources-transitive-client");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyprojectWithTestResources(repository, false));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")), runtimeEntries::toString);
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")), runtimeEntries::toString);
        // dev and test still load it
        for (String file : List.of("resolved-development-runtime-dependencies", "resolved-test-dependencies")) {
            List<String> entries = Files.readAllLines(cacheDir.resolve(file), StandardCharsets.UTF_8);
            assertEquals(1, entries.stream().filter(entry -> entry.contains("micronaut-test-resources-client-2.9.0")).count(), entries::toString);
        }
    }

    @Test
    void testResourcesServerIsTheThinJarFromTheVersionThatPublishesIt() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-thin-server");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "4.3.1");
        // both servers are published; the fat one, which the build tools name, bundles a Micronaut core of its own
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "4.3.1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server-thin", "4.3.1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "4.3.1");
        // a module the project adds that depends on the fat server
        writeArtifactWithDependencies(repository, "com.example", "resources-provider", "1.0.0",
            List.of(new DependencyCoordinate("io.micronaut.testresources", "micronaut-test-resources-server", "4.3.1")));
        writeBom(repository, "io.micronaut.testresources", "micronaut-test-resources-bom", "4.3.1", List.of());
        writeTestResourcesServerDefaultsBom(repository);

        Path project = tempDir.resolve("project-test-resources-thin-server");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"),
            pyprojectWithTestResources(repository, true).replace("version = \"2.9.0\"", "version = \"4.3.1\"")
                + "additional-modules = [\"com.example:resources-provider:1.0.0\"]\n");

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> serverEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-test-resources-server-dependencies"), StandardCharsets.UTF_8);
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.endsWith("micronaut-test-resources-server-thin-4.3.1.jar")));
        assertTrue(serverEntries.stream().noneMatch(entry -> entry.endsWith("micronaut-test-resources-server-4.3.1.jar")), serverEntries::toString);
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.endsWith("resources-provider-1.0.0.jar")), serverEntries::toString);
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-testcontainers")));
    }

    @Test
    void testResourcesServerManifestIncludesInferredAndAdditionalModulesWithFiltering() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-server-manifest");
        writeArtifact(repository, "com.mysql", "mysql-connector-j", "8.3.0");
        writeArtifact(repository, "io.micronaut.data", "micronaut-data-jdbc", "4.0.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-control-panel", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-jdbc-mysql", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-jdbc-postgresql", "2.9.0");
        writeArtifact(repository, "org.openjdk.nashorn", "nashorn-core", "15.4");
        writeArtifactWithDependencies(
            repository,
            "io.micronaut.testresources",
            "micronaut-test-resources-control-panel",
            "2.9.0",
            List.of(new DependencyCoordinate("org.openjdk.nashorn", "nashorn-core", "15.4"))
        );
        writeBom(repository, "io.micronaut.testresources", "micronaut-test-resources-bom", "2.9.0", List.of());
        writeTestResourcesServerDefaultsBom(repository);

        Path project = tempDir.resolve("project-test-resources-server-manifest");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = [
              "com.mysql:mysql-connector-j:8.3.0",
              "io.micronaut.data:micronaut-data-jdbc:4.0.0"
            ]
            build = []
            test = []
            boms = ["com.example:test-resources-server-defaults-bom:1.0.0"]

            [tool.pyronaut.testResources]
            enabled = true
            version = "2.9.0"
            additionalModules = [
              "jdbc-postgresql",
              "server",
              "io.micronaut.testresources:micronaut-test-resources-build-tools"
            ]
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.scope = "test-resources-server";

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> serverEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-test-resources-server-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-server")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-core")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-control-panel")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-testcontainers")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-jdbc-mysql")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-jdbc-postgresql")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("mysql-connector-j")));
        assertTrue(serverEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-build-tools")));
        assertTrue(serverEntries.stream().noneMatch(entry -> entry.contains("nashorn-core")));
    }

    @Test
    void testResourcesServerManifestIncludesTransitiveRuntimeJdbcDriver() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-transitive-jdbc-driver");
        writeArtifact(repository, "com.oracle.database.jdbc", "ojdbc11", "23.26.3.0.0");
        writeArtifactWithDependencies(
            repository,
            "io.micronaut.oraclecloud",
            "micronaut-oraclecloud-atp",
            "6.1.3",
            List.of(new DependencyCoordinate("com.oracle.database.jdbc", "ojdbc11", "23.26.3.0.0"))
        );
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-jdbc-oracle-free", "2.9.0");
        writeTestResourcesServerDefaultsBom(repository);

        Path project = tempDir.resolve("project-test-resources-transitive-jdbc-driver");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = ["io.micronaut.oraclecloud:micronaut-oraclecloud-atp:6.1.3"]
            build = []
            test = []
            boms = ["com.example:test-resources-server-defaults-bom:1.0.0"]

            [tool.pyronaut.testResources]
            enabled = true
            version = "2.9.0"
            additionalModules = ["jdbc-oracle-free"]
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.scope = "test-resources-server";

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        List<String> serverEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-test-resources-server-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-jdbc-oracle-free")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("ojdbc11-23.26.3.0.0")),
            "The server needs the JDBC driver resolved transitively on the application runtime classpath: " + serverEntries);
    }

    @Test
    void disabledTestResourcesInferenceDoesNotResolveApplicationDependencies() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-inference-disabled");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-jdbc-oracle-free", "2.9.0");
        writeTestResourcesServerDefaultsBom(repository);

        Path project = tempDir.resolve("project-test-resources-inference-disabled");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = ["com.example:missing-runtime:1.0.0"]
            build = []
            test = []
            boms = ["com.example:test-resources-server-defaults-bom:1.0.0"]

            [tool.pyronaut.testResources]
            enabled = true
            version = "2.9.0"
            inferClasspath = false
            additionalModules = ["jdbc-oracle-free", "testcontainers"]
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.scope = "test-resources-server";

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        List<String> serverEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-test-resources-server-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-jdbc-oracle-free")));
        assertTrue(serverEntries.stream().noneMatch(entry -> entry.contains("missing-runtime")));
    }

    @Test
    void doesNotInjectTestResourcesClientWhenConfiguredButDisabled() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-disabled");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");

        Path project = tempDir.resolve("project-test-resources-disabled");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyprojectWithTestResources(repository, false));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")));
        assertTrue(testEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-test-resources-server-dependencies")));
        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        assertFalse(Files.exists(cacheDir.resolve("resolved-test-resources-server-dependencies")));
    }

    @Test
    void envKillSwitchDisablesTestResourcesClientInjection() throws Exception {
        Path repository = tempDir.resolve("repo-test-resources-env-disabled");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");

        Path project = tempDir.resolve("project-test-resources-env-disabled");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyprojectWithTestResources(repository, true));

        MavenClasspathResolver resolver = new MavenClasspathResolver(
            new ProxyConfigurationLoader(),
            name -> "PYRONAUT_TEST_RESOURCES_DISABLED".equals(name) ? "true" : null
        );
        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), resolver);
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")));
        assertTrue(testEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")));
    }

    @Test
    void unchangedPyprojectUsesCache() throws Exception {
        Path repository = tempDir.resolve("repo-cache");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-cache");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path runtimeManifest = project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies");
        long firstModified = Files.getLastModifiedTime(runtimeManifest).toMillis();
        Thread.sleep(25);

        PyronautInstallMain secondRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        secondRun.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), secondRun.call());
        long secondModified = Files.getLastModifiedTime(runtimeManifest).toMillis();

        assertEquals(firstModified, secondModified);
    }

    @Test
    void installWritesPyprojectSchemaAndDirective() throws Exception {
        Path repository = tempDir.resolve("repo-editor-support");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-editor-support");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path schemaFile = project.resolve("__pyronaut__")
            .resolve("schemas")
            .resolve(PyprojectSchema.FILE_NAME);
        String pyproject = Files.readString(project.resolve("pyproject.toml"), StandardCharsets.UTF_8);

        assertTrue(Files.exists(schemaFile));
        assertTrue(Files.readString(schemaFile, StandardCharsets.UTF_8).contains("\"tool\""));
        assertTrue(pyproject.startsWith(PyprojectEditorSupport.managedDirectiveBlock()));
    }

    @Test
    void installWritesApplicationSchemaAndDirective() throws Exception {
        Path repository = tempDir.resolve("repo-app-schema");
        writeArtifactWithEntries(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "META-INF/micronaut-configuration-schemas/example.HttpServerConfiguration.json", """
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "$id": "urn:test:http-server",
                  "title": "HttpServerConfiguration",
                  "type": "object",
                  "x-micronaut": {
                    "prefix": "micronaut.server",
                    "kind": "configuration-properties"
                  },
                  "properties": {
                    "port": {
                      "type": "integer"
                    }
                  }
                }
                """,
            "META-INF/micronaut-configuration-schemas/example.NettyHttpServerConfiguration.json", """
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "$id": "urn:test:netty-http-server",
                  "title": "NettyHttpServerConfiguration",
                  "type": "object",
                  "x-micronaut": {
                    "prefix": "micronaut.server.netty",
                    "kind": "configuration-properties"
                  },
                  "properties": {
                    "log-level": {
                      "type": "string"
                    }
                  }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-app-schema");
        Files.createDirectories(project.resolve("config"));
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));
        Files.writeString(project.resolve("config/application.toml"), "micronaut.server.port = 8080\n");

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path schemaFile = project.resolve("__pyronaut__")
            .resolve("schemas")
            .resolve(MicronautApplicationJsonSchemaBundler.SCHEMA_FILE_NAME);
        Path stateFile = project.resolve("__pyronaut__")
            .resolve("schemas")
            .resolve(MicronautApplicationJsonSchemaBundler.STATE_FILE_NAME);
        String applicationToml = Files.readString(project.resolve("config/application.toml"), StandardCharsets.UTF_8);
        String schema = Files.readString(schemaFile, StandardCharsets.UTF_8);

        assertTrue(Files.exists(schemaFile));
        assertTrue(Files.exists(stateFile));
        assertTrue(applicationToml.startsWith(PyprojectEditorSupport.applicationManagedDirectiveBlock()));
        assertTrue(schema.contains("\"micronaut\""));
        assertTrue(schema.contains("\"server\""));
        assertTrue(schema.contains("\"port\""));
        assertTrue(schema.contains("\"netty\""));
        assertTrue(schema.contains("\"log-level\""));
    }

    @Test
    void installUsesConfiguredResourcesDirectoryForApplicationSchemaDirective() throws Exception {
        Path repository = tempDir.resolve("repo-custom-app-schema");
        writeArtifactWithEntries(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "META-INF/micronaut-configuration-schemas/example.ApplicationConfiguration.json", """
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "$id": "urn:test:application",
                  "title": "ApplicationConfiguration",
                  "type": "object",
                  "x-micronaut": {
                    "prefix": "micronaut.application",
                    "kind": "configuration-properties"
                  },
                  "properties": {
                    "name": {
                      "type": "string"
                    }
                  }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-custom-app-schema");
        Files.createDirectories(project.resolve("app-config"));
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository) + """

            [tool.pyronaut.sources]
            resources = "app-config"
            """);
        Files.writeString(project.resolve("app-config/application.toml"), "micronaut.application.name = \"demo\"\n");

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String applicationToml = Files.readString(project.resolve("app-config/application.toml"), StandardCharsets.UTF_8);
        assertTrue(applicationToml.startsWith("#:schema ../__pyronaut__/schemas/" + MicronautApplicationJsonSchemaBundler.SCHEMA_FILE_NAME));
    }

    @Test
    void installMergesApplicationEachPropertySchemasByPrefix() throws Exception {
        Path repository = tempDir.resolve("repo-app-schema-merge");
        writeArtifactWithEntries(repository, "com.example", "runtime-a", "1.0.0", Map.of(
            "META-INF/micronaut-configuration-schemas/example.DataJdbcConfiguration.json", """
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "$id": "urn:test:data-jdbc",
                  "title": "DataJdbcConfiguration",
                  "type": "object",
                  "x-micronaut": {
                    "prefix": "datasources",
                    "kind": "each-property",
                    "container": "map"
                  },
                  "additionalProperties": {
                    "$ref": "#/$defs/Entry"
                  },
                  "$defs": {
                    "Entry": {
                      "type": "object",
                      "properties": {
                        "dialect": {
                          "type": "string"
                        }
                      }
                    }
                  }
                }
                """
        ));
        writeArtifactWithEntries(repository, "com.example", "runtime-b", "1.0.0", Map.of(
            "META-INF/micronaut-configuration-schemas/example.HikariConfiguration.json", """
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "$id": "urn:test:hikari",
                  "title": "DatasourceConfiguration",
                  "type": "object",
                  "x-micronaut": {
                    "prefix": "datasources",
                    "kind": "each-property",
                    "container": "map"
                  },
                  "additionalProperties": {
                    "$ref": "#/$defs/Entry"
                  },
                  "$defs": {
                    "Entry": {
                      "type": "object",
                      "properties": {
                        "url": {
                          "type": "string"
                        }
                      }
                    }
                  }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-app-schema-merge");
        Files.createDirectories(project.resolve("config"));
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = ""

            [tool.pyronaut.platform]
            version = ""

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-a:1.0.0", "com.example:runtime-b:1.0.0"]
            build = ["com.example:build-dep:1.0.0"]
            test = ["com.example:test-dep:1.0.0"]

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));
        Files.writeString(project.resolve("config/application.toml"), "[datasources.default]\n");

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String schema = Files.readString(
            project.resolve("__pyronaut__").resolve("schemas").resolve(MicronautApplicationJsonSchemaBundler.SCHEMA_FILE_NAME),
            StandardCharsets.UTF_8
        );
        assertTrue(schema.contains("\"datasources\""));
        assertTrue(schema.contains("\"dialect\""));
        assertTrue(schema.contains("\"url\""));
    }

    @Test
    void applicationSchemaIncludesNativeProvidedJarOutsideProjectRuntimeClasspath() throws Exception {
        Path repository = tempDir.resolve("repo-native-provided-schema");
        writeArtifactWithEntries(repository, "com.example", "native-datasource", "1.0.0", Map.of(
            "META-INF/micronaut-configuration-schemas/example.NativeDatasource.json", """
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "type": "object",
                  "x-micronaut": { "prefix": "datasources" },
                  "properties": { "url": { "type": "string" } }
                }
                """
        ));
        Path nativeJar = repository.resolve("com/example/native-datasource/1.0.0/native-datasource-1.0.0.jar");
        String previousArtifacts = System.getProperty(io.micronaut.pyronaut.config.model.NativeProvidedJarResolver.ARTIFACTS_PROPERTY);
        String previousJars = System.getProperty(io.micronaut.pyronaut.config.model.NativeProvidedJarResolver.JARS_PROPERTY);
        try {
            System.setProperty(io.micronaut.pyronaut.config.model.NativeProvidedJarResolver.ARTIFACTS_PROPERTY, "com.example:native-datasource");
            System.setProperty(io.micronaut.pyronaut.config.model.NativeProvidedJarResolver.JARS_PROPERTY, nativeJar.toString());

            Path schemaFile = tempDir.resolve("native-provided-schema.json");
            MicronautApplicationJsonSchemaBundler.SchemaWriteResult result = new MicronautApplicationJsonSchemaBundler()
                .write(List.of(), schemaFile);

            assertEquals(MicronautApplicationJsonSchemaBundler.Status.GENERATED, result.status());
            assertTrue(Files.readString(schemaFile).contains("\"datasources\""));
        } finally {
            restoreSystemProperty(io.micronaut.pyronaut.config.model.NativeProvidedJarResolver.ARTIFACTS_PROPERTY, previousArtifacts);
            restoreSystemProperty(io.micronaut.pyronaut.config.model.NativeProvidedJarResolver.JARS_PROPERTY, previousJars);
        }
    }

    @Test
    void installPreservesUserManagedTaploConfig() throws Exception {
        Path repository = tempDir.resolve("repo-user-taplo");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-user-taplo");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));
        Files.writeString(project.resolve(PyprojectEditorSupport.TAPLO_FILE_NAME), "[[rule]]\ninclude = [\"*.toml\"]\n", StandardCharsets.UTF_8);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        assertEquals("[[rule]]\ninclude = [\"*.toml\"]\n", Files.readString(project.resolve(PyprojectEditorSupport.TAPLO_FILE_NAME), StandardCharsets.UTF_8));
    }

    @Test
    void installRemovesGeneratedTaploConfig() throws Exception {
        Path repository = tempDir.resolve("repo-generated-taplo");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-generated-taplo");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));
        Files.writeString(project.resolve(PyprojectEditorSupport.TAPLO_FILE_NAME),
            "# Generated by pyronaut-install for Pyronaut TOML schema support.\n[[rule]]\ninclude = [\"pyproject.toml\"]\n",
            StandardCharsets.UTF_8);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        assertFalse(Files.exists(project.resolve(PyprojectEditorSupport.TAPLO_FILE_NAME)));
    }

    @Test
    void cacheHitRegeneratesMissingSchemaAndDirective() throws Exception {
        Path repository = tempDir.resolve("repo-cache-editor-support");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-cache-editor-support");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain firstRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        firstRun.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), firstRun.call());

        Path schemaFile = project.resolve("__pyronaut__")
            .resolve("schemas")
            .resolve(PyprojectSchema.FILE_NAME);
        Files.deleteIfExists(schemaFile);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository), StandardCharsets.UTF_8);

        PyronautInstallMain secondRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        secondRun.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), secondRun.call());

        assertTrue(Files.exists(schemaFile));
        assertTrue(Files.readString(project.resolve("pyproject.toml"), StandardCharsets.UTF_8)
            .startsWith(PyprojectEditorSupport.managedDirectiveBlock()));
    }

    @Test
    void cacheHitRegeneratesMissingApplicationSchemaAndDirective() throws Exception {
        Path repository = tempDir.resolve("repo-cache-app-editor-support");
        writeArtifactWithEntries(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "META-INF/micronaut-configuration-schemas/example.ApplicationConfiguration.json", """
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "$id": "urn:test:application",
                  "title": "ApplicationConfiguration",
                  "type": "object",
                  "x-micronaut": {
                    "prefix": "micronaut.application",
                    "kind": "configuration-properties"
                  },
                  "properties": {
                    "name": {
                      "type": "string"
                    }
                  }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-cache-app-editor-support");
        Files.createDirectories(project.resolve("config"));
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));
        Files.writeString(project.resolve("config/application.toml"), "micronaut.application.name = \"demo\"\n");

        PyronautInstallMain firstRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        firstRun.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), firstRun.call());

        Path schemaFile = project.resolve("__pyronaut__")
            .resolve("schemas")
            .resolve(MicronautApplicationJsonSchemaBundler.SCHEMA_FILE_NAME);
        Files.deleteIfExists(schemaFile);
        Files.writeString(project.resolve("config/application.toml"), "micronaut.application.name = \"demo\"\n", StandardCharsets.UTF_8);

        PyronautInstallMain secondRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        secondRun.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), secondRun.call());

        assertTrue(Files.exists(schemaFile));
        assertTrue(Files.readString(project.resolve("config/application.toml"), StandardCharsets.UTF_8)
            .startsWith(PyprojectEditorSupport.applicationManagedDirectiveBlock()));
    }

    @Test
    void refreshForcesManifestRewrite() throws Exception {
        Path repository = tempDir.resolve("repo-refresh");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-refresh");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain firstRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        firstRun.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), firstRun.call());

        Path runtimeManifest = project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies");
        long firstModified = Files.getLastModifiedTime(runtimeManifest).toMillis();
        Thread.sleep(25L);

        PyronautInstallMain refreshRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        refreshRun.projectDir = project;
        refreshRun.refresh = true;
        assertEquals(InstallExitCode.SUCCESS.code(), refreshRun.call());

        long refreshedModified = Files.getLastModifiedTime(runtimeManifest).toMillis();
        assertTrue(refreshedModified > firstModified);
    }

    @Test
    void refreshUpdatesChangedSameVersionArtifactsWithoutClearingLocalRepository() throws Exception {
        Path repository = tempDir.resolve("repo-refresh-local-repo");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0", new byte[]{1});
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-refresh-local-repo");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain firstRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        firstRun.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), firstRun.call());

        Path cachedRuntimeJar = defaultLocalRepository()
            .resolve("com/example/runtime-dep/1.0.0/runtime-dep-1.0.0.jar");
        assertTrue(Files.exists(cachedRuntimeJar));
        assertEquals((byte) 1, Files.readAllBytes(cachedRuntimeJar)[0]);

        Path sentinel = defaultLocalRepository().resolve("sentinel.txt");
        Files.writeString(sentinel, "keep");
        Thread.sleep(25L);
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0", new byte[]{2});

        PyronautInstallMain refreshRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        refreshRun.projectDir = project;
        refreshRun.refresh = true;
        assertEquals(InstallExitCode.SUCCESS.code(), refreshRun.call());

        assertTrue(Files.exists(cachedRuntimeJar));
        assertTrue(Files.exists(sentinel));
        assertEquals((byte) 2, Files.readAllBytes(cachedRuntimeJar)[0]);
    }

    @Test
    void noCachePreservesLocalRepositoryContents() throws Exception {
        Path repository = tempDir.resolve("repo-no-cache-local-repo");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0", new byte[]{1});
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-no-cache-local-repo");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain firstRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        firstRun.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), firstRun.call());

        Path cachedRuntimeJar = defaultLocalRepository()
            .resolve("com/example/runtime-dep/1.0.0/runtime-dep-1.0.0.jar");
        assertTrue(Files.exists(cachedRuntimeJar));
        assertEquals((byte) 1, Files.readAllBytes(cachedRuntimeJar)[0]);

        Path sentinel = defaultLocalRepository().resolve("sentinel.txt");
        Files.writeString(sentinel, "keep");

        PyronautInstallMain noCacheRun = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        noCacheRun.projectDir = project;
        noCacheRun.noCache = true;
        assertEquals(InstallExitCode.SUCCESS.code(), noCacheRun.call());

        assertTrue(Files.exists(sentinel));
        assertEquals((byte) 1, Files.readAllBytes(cachedRuntimeJar)[0]);
    }

    @Test
    void unresolvedDependencyReturnsResolutionError() throws Exception {
        Path project = tempDir.resolve("project-failure");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "broken"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = ["com.example:missing:1.0.0"]
            build = []
            test = []
            """.formatted(project.resolve("empty-repo").toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.RESOLUTION_ERROR.code(), command.call());
        assertFalse(Files.exists(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies")));
    }

    @Test
    void malformedTomlReturnsConfigError() throws Exception {
        Path project = tempDir.resolve("project-malformed-toml");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project
            name = "broken"
            """);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.CONFIG_ERROR.code(), command.call());
        assertFalse(Files.exists(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies")));
    }

    @Test
    void invalidDependencyCoordinateReturnsConfigError() throws Exception {
        Path project = tempDir.resolve("project-invalid-coordinate");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "invalid-coordinate"

            [tool.pyronaut]
            repositories = ["mavenLocal"]

            [tool.pyronaut.dependencies]
            runtime = ["invalid-coordinate"]
            build = []
            test = []
            """);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.CONFIG_ERROR.code(), command.call());
        assertFalse(Files.exists(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies")));
    }

    @Test
    void mavenLocalAliasUsesConfiguredMavenRepoLocal() throws Exception {
        Path repository = tempDir.resolve("custom-m2-repository");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");

        Path project = tempDir.resolve("project-custom-m2");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "custom-m2"

            [tool.pyronaut]
            repositories = ["mavenLocal"]

            [tool.pyronaut.core]
            version = ""

            [tool.pyronaut.platform]
            version = ""

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """);

        String previousMavenRepoLocal = System.getProperty("maven.repo.local");
        try {
            System.setProperty("maven.repo.local", repository.toString());
            PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
            command.projectDir = project;

            assertEquals(InstallExitCode.SUCCESS.code(), command.call());

            Path cacheDir = project.resolve("__pyronaut__");
            List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
            assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("runtime-dep")));
        } finally {
            restoreSystemProperty("maven.repo.local", previousMavenRepoLocal);
        }
    }

    @Test
    void explicitRepositoryListDoesNotImplicitlyActivateMavenCentral() {
        var repositories = MavenClasspathResolver.toRepositories(List.of("mavenLocal"), false);

        assertEquals(List.of("mavenLocal"), repositories.stream().map(repository -> repository.getId()).toList());
    }

    @Test
    void snapshotCoreVersionUsesMavenLocalForStaleRepositoryConfiguration() throws Exception {
        Path repository = defaultLocalRepository();
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        Path artifactDir = repository.resolve("com/example/runtime-dep/1.0.0");
        Files.writeString(artifactDir.resolve("_remote.repositories"), """
            #NOTE: This is a Maven Resolver internal implementation file, its format can be changed without prior notice.
            runtime-dep-1.0.0.jar>=
            runtime-dep-1.0.0.pom>=
            """);

        Path project = tempDir.resolve("project-snapshot-core-maven-local");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "snapshot-core-maven-local"

            [tool.pyronaut]
            repositories = ["mavenCentral"]

            [tool.pyronaut.core]
            version = "5.1.0-SNAPSHOT"

            [tool.pyronaut.platform]
            version = ""

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            build = []
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.noCache = true;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        List<String> runtimeEntries = Files.readAllLines(
            project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("runtime-dep-1.0.0.jar")));
        assertTrue(runtimeEntries.stream().allMatch(entry -> entry.startsWith(repository.toString())));
    }

    @Test
    void resolvesVersionlessDependenciesUsingManagedBoms() throws Exception {
        Path repository = tempDir.resolve("repo-managed");
        writeBom(
            repository,
            "io.micronaut",
            "micronaut-core-bom",
            "5.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-context-python", "5.0.0"),
                new ManagedDependency("io.micronaut", "micronaut-inject-python", "5.0.0")
            )
        );
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "5.0.0",
            withTestResourcesServerDefaults("5.0.0", List.of(
                new ManagedDependency("io.micronaut.test", "micronaut-test-junit5", "5.0.0"),
                new ManagedDependency("org.junit.platform", "junit-platform-launcher", "1.12.2"),
                new ManagedDependency("org.junit.jupiter", "junit-jupiter-engine", "5.12.2"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0")
            ))
        );

        writeArtifact(repository, "io.micronaut", "micronaut-context-python", "5.0.0");
        writeArtifact(repository, "io.micronaut", "micronaut-inject-python", "5.0.0");
        writeArtifact(repository, "io.micronaut.test", "micronaut-test-junit5", "5.0.0");
        writeArtifact(repository, "org.junit.platform", "junit-platform-launcher", "1.12.2");
        writeArtifact(repository, "org.junit.jupiter", "junit-jupiter-engine", "5.12.2");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-control-panel", "2.9.0");
        writeTestResourcesServerDefaultArtifacts(repository, "5.0.0");

        Path project = tempDir.resolve("project-managed");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "managed-test"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "5.0.0"

            [tool.pyronaut.platform]
            version = "5.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["io.micronaut:micronaut-inject-python"]
            build = ["io.micronaut:micronaut-context-python"]
            test = ["io.micronaut.test:micronaut-test-junit5"]
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> buildEntries = Files.readAllLines(cacheDir.resolve("resolved-build-dependencies"), StandardCharsets.UTF_8);
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);

        assertEquals(2, buildEntries.size());
        assertTrue(buildEntries.stream().anyMatch(entry -> entry.contains("micronaut-inject-python")));
        assertTrue(buildEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python")));

        assertEquals(2, runtimeEntries.size());
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-inject-python")));
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")));

        assertEquals(6, testEntries.size());
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-junit5")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-junit5") && entry.contains("5.0.0")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-inject-python")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("junit-platform-launcher")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("junit-jupiter-engine")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client")));
    }

    @Test
    void resolvesCustomBomVersionAndExcludesTransitiveDependency() throws Exception {
        Path repository = tempDir.resolve("repo-custom-bom");
        writeBom(repository, "com.example", "example-bom", "1.0.0",
            List.of(new ManagedDependency("com.example", "root", "1.0.0")));
        writeArtifactWithDependencies(repository, "com.example", "root", "1.0.0",
            List.of(new DependencyCoordinate("com.example", "transitive", "1.0.0")));
        writeArtifact(repository, "com.example", "transitive", "1.0.0");
        ProjectModel model = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(repository.toUri().toString()), null,
            new ProjectModel.Dependencies(List.of("com.example:root"), List.of(), List.of(), List.of(),
                List.of("com.example:example-bom:1.0.0"), List.of("com.example:transitive"), Map.of()),
            null, null, null, null, null, null, null, null, false, null));
        MavenClasspathResolver.ResolvedScopeDetails result = new MavenClasspathResolver().resolveScopeDetails(
            model, InstallScope.RUNTIME, tempDir.resolve("m2-custom-bom"), false);
        assertTrue(result.classpath().stream().anyMatch(path -> path.getFileName().toString().contains("root-1.0.0")));
        assertTrue(result.classpath().stream().noneMatch(path -> path.getFileName().toString().contains("transitive-1.0.0")));
    }

    @Test
    void resolvesUnusedVersionlessBomEntryAlongsideGenuineImport() throws Exception {
        Path repository = tempDir.resolve("repo-unused-versionless-bom");
        writeBom(repository, "com.example", "imported-bom", "1.0.0",
            List.of(new ManagedDependency("com.example", "root", "2.3.4")));
        Path customBom = repository.resolve("com/example/custom-bom/1.0.0/custom-bom-1.0.0.pom");
        Files.createDirectories(customBom.getParent());
        Files.writeString(customBom, """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>com.example</groupId>
              <artifactId>custom-bom</artifactId>
              <version>1.0.0</version>
              <packaging>pom</packaging>
              <dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>com.example</groupId>
                    <artifactId>imported-bom</artifactId>
                    <version>1.0.0</version>
                    <type>pom</type>
                    <scope>import</scope>
                  </dependency>
                  <dependency>
                    <groupId>io.grpc</groupId>
                    <artifactId>grpc-bom</artifactId>
                    <exclusions>
                      <exclusion>
                        <groupId>io.grpc</groupId>
                        <artifactId>grpc-netty-shaded</artifactId>
                      </exclusion>
                    </exclusions>
                  </dependency>
                  <dependency>
                    <groupId>com.example</groupId>
                    <artifactId>metadata-pom</artifactId>
                    <type>pom</type>
                    <scope>runtime</scope>
                  </dependency>
                </dependencies>
              </dependencyManagement>
            </project>
            """, StandardCharsets.UTF_8);
        writeArtifact(repository, "com.example", "root", "2.3.4");
        Path localRepository = tempDir.resolve("m2-unused-versionless-bom");
        RepositorySystem delegate = new RepositorySystemSupplier() {
            @Override
            protected Map<String, TransporterFactory> createTransporterFactories() {
                return Map.of(FileTransporterFactory.NAME, new FileTransporterFactory());
            }
        }.get();
        RepositorySystem recordingSystem = (RepositorySystem) Proxy.newProxyInstance(
            RepositorySystem.class.getClassLoader(), new Class<?>[]{RepositorySystem.class}, (proxy, method, args) -> {
                if ("readArtifactDescriptor".equals(method.getName())) {
                    var requested = ((ArtifactDescriptorRequest) args[1]).getArtifact();
                    assertFalse(List.of("io.grpc:grpc-bom", "com.example:metadata-pom")
                            .contains(requested.getGroupId() + ":" + requested.getArtifactId()),
                        "Versionless managed entries must not trigger a descriptor lookup");
                }
                try {
                    return method.invoke(delegate, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        MavenClasspathResolver resolver = new MavenClasspathResolver(recordingSystem, new ProxyConfigurationLoader());
        MavenClasspathResolver.ResolvedScopeDetails result = resolver.resolveScopeDetails(
            bomManagementModel(repository, "com.example:root", "custom-bom"),
            InstallScope.RUNTIME, localRepository, false);
        assertTrue(hasJar(result, "root-2.3.4.jar"));
        assertFalse(Files.exists(localRepository.resolve("io/grpc/grpc-bom")));
        assertFalse(Files.exists(localRepository.resolve("com/example/metadata-pom")));
    }

    @Test
    void reportsInvalidConfiguredBomCoordinates() throws Exception {
        Path repository = tempDir.resolve("repo-invalid-bom-coordinates");
        Files.createDirectories(repository);
        ProjectModel model = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(repository.toUri().toString()), null,
            new ProjectModel.Dependencies(List.of("com.example:root:2.3.4"), List.of(), List.of(), List.of(),
                List.of("com.example:invalid-bom:.."), List.of(), Map.of()),
            null, null, null, null, null, null, null, null, false, null));
        ProjectModelException failure = assertThrows(ProjectModelException.class, () ->
            new MavenClasspathResolver().resolveScopeDetails(model, InstallScope.RUNTIME,
                tempDir.resolve("m2-invalid-bom-coordinates"), false));
        assertTrue(failure.getMessage().contains("com.example:invalid-bom:pom:.."), failure.getMessage());
        assertTrue(failure.getCause() instanceof IllegalArgumentException, failure.toString());
    }

    @Test
    void keepsFailedInferredBomLookupsOptional() throws Exception {
        Path repository = tempDir.resolve("repo-invalid-optional-bom-coordinates");
        writeBom(repository, "com.example", "custom-bom", "1.0.0", List.of(
            new ManagedDependency("com.example", "root", "2.3.4"),
            new ManagedDependency("com.example", "invalid-bom", ".."),
            new ManagedDependency("com.example", "unavailable-bom", "1.0.0")));
        writeArtifact(repository, "com.example", "root", "2.3.4");
        MavenClasspathResolver.ResolvedScopeDetails result = new MavenClasspathResolver().resolveScopeDetails(
            bomManagementModel(repository, "com.example:root", "custom-bom"), InstallScope.RUNTIME,
            tempDir.resolve("m2-invalid-optional-bom-coordinates"), false);
        assertTrue(hasJar(result, "root-2.3.4.jar"));
    }

    private static ProjectModel bomManagementModel(Path repository, String dependency, String... bomNames) {
        return new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(repository.toUri().toString()), null,
            new ProjectModel.Dependencies(List.of(dependency), List.of(dependency), List.of(dependency), List.of(dependency),
                Stream.of(bomNames).map(name -> "com.example:" + name + ":1.0.0").toList(), List.of(), Map.of()),
            null, null, null, null, null, null, null, null, false, null));
    }

    private static boolean hasJar(MavenClasspathResolver.ResolvedScopeDetails result, String filename) {
        return result.classpath().stream().anyMatch(path -> path.getFileName().toString().equals(filename));
    }

    @Test
    void fetchesTheMissingPomOfABinaryOnlyLocalArtifact(@TempDir Path tempDir) throws Exception {
        Path repository = tempDir.resolve("repo");
        writeArtifactWithDependencies(repository, "com.example", "root", "1.0.0",
            List.of(new DependencyCoordinate("com.example", "transitive", "1.0.0")));
        writeArtifact(repository, "com.example", "transitive", "1.0.0");
        Path localRepository = tempDir.resolve("m2");
        writeBinaryOnlyLocalArtifact(localRepository, "com.example", "root", "1.0.0", "repo-0");

        MavenClasspathResolver.ResolvedScopeDetails result = new MavenClasspathResolver().resolveScopeDetails(
            binaryOnlyRootModel(repository), InstallScope.RUNTIME, localRepository, false);

        assertTrue(result.classpath().stream()
            .anyMatch(path -> path.getFileName().toString().equals("transitive-1.0.0.jar")));
        assertTrue(Files.isRegularFile(localRepository.resolve("com/example/root/1.0.0/root-1.0.0.pom")));
    }

    @Test
    void offlineResolutionFailsInsteadOfDroppingTransitivesOfABinaryOnlyLocalArtifact(@TempDir Path tempDir) throws Exception {
        Path repository = tempDir.resolve("repo");
        writeArtifactWithDependencies(repository, "com.example", "root", "1.0.0",
            List.of(new DependencyCoordinate("com.example", "transitive", "1.0.0")));
        writeArtifact(repository, "com.example", "transitive", "1.0.0");
        Path localRepository = tempDir.resolve("m2");
        writeBinaryOnlyLocalArtifact(localRepository, "com.example", "root", "1.0.0", "repo-0");

        ProjectModelException failure = assertThrows(ProjectModelException.class, () ->
            new MavenClasspathResolver().resolveScopeDetails(
                binaryOnlyRootModel(repository), InstallScope.RUNTIME, localRepository, true));

        assertTrue(failure.getMessage().contains("com.example:root:pom:1.0.0"), failure.getMessage());
        assertTrue(failure.getMessage().contains(
            "Delete " + localRepository.toAbsolutePath().normalize().resolve("com/example/root/1.0.0")
                + " and rerun without --offline"), failure.getMessage());
    }

    private static ProjectModel binaryOnlyRootModel(Path repository) {
        return new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(repository.toUri().toString()), null,
            new ProjectModel.Dependencies(List.of("com.example:root:1.0.0"), List.of(), List.of(),
                List.of(), List.of(), List.of(), Map.of()),
            null, null, null, null, null, null, null, null, false, null));
    }

    private static void writeBinaryOnlyLocalArtifact(Path localRepository,
                                                     String groupId,
                                                     String artifactId,
                                                     String version,
                                                     String repositoryId) throws IOException {
        Path artifactDir = localRepository
            .resolve(groupId.replace('.', '/'))
            .resolve(artifactId)
            .resolve(version);
        Files.createDirectories(artifactDir);
        String jarName = artifactId + "-" + version + ".jar";
        Files.write(artifactDir.resolve(jarName), new byte[]{0});
        Files.writeString(artifactDir.resolve("_remote.repositories"), jarName + ">" + repositoryId + "=\n");
    }

    @Test
    void resolvesPomOnlyDependencyDeclaredWithAnExplicitExtension(@TempDir Path tempDir) throws Exception {
        Path repository = tempDir.resolve("repo");
        writePomOnlyArtifact(repository, "com.example", "aggregator", "1.0.0",
            List.of(new DependencyCoordinate("com.example", "engine", "1.0.0")));
        writeArtifact(repository, "com.example", "engine", "1.0.0");

        ProjectModel model = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(repository.toUri().toString()), null,
            new ProjectModel.Dependencies(List.of("com.example:aggregator:pom:1.0.0"), List.of(), List.of(),
                List.of(), List.of(), List.of(), Map.of()),
            null, null, null, null, null, null, null, null, false, null));

        MavenClasspathResolver.ResolvedScopeDetails result = new MavenClasspathResolver().resolveScopeDetails(
            model, InstallScope.RUNTIME, tempDir.resolve("m2-pom-type"), false);

        // The artifacts the aggregator exists to pull in are on the classpath.
        assertTrue(result.classpath().stream()
            .anyMatch(path -> path.getFileName().toString().equals("engine-1.0.0.jar")));
        // The aggregator's own .pom is not classpath content.
        assertTrue(result.classpath().stream()
            .noneMatch(path -> path.getFileName().toString().endsWith(".pom")));
    }

    @Test
    void rejectsACoordinateWithTooManySegments(@TempDir Path tempDir) throws Exception {
        Path repository = tempDir.resolve("repo");
        writeArtifact(repository, "com.example", "root", "1.0.0");

        ProjectModel model = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(repository.toUri().toString()), null,
            new ProjectModel.Dependencies(List.of("a:b:c:d:e:f"), List.of(), List.of(),
                List.of(), List.of(), List.of(), Map.of()),
            null, null, null, null, null, null, null, null, false, null));

        ProjectModelException failure = assertThrows(ProjectModelException.class, () ->
            new MavenClasspathResolver().resolveScopeDetails(
                model, InstallScope.RUNTIME, tempDir.resolve("m2-bad-coordinate"), false));
        assertTrue(failure.getMessage().contains("Invalid dependency coordinate"));
    }

    @Test
    void resolvesDependenciesManagedByNestedPomBomDependencies() throws Exception {
        Path repository = tempDir.resolve("repo-nested-managed-bom");
        writeBom(
            repository,
            "io.micronaut",
            "micronaut-core-bom",
            "5.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-context-python", "5.0.0"),
                new ManagedDependency("io.micronaut", "micronaut-inject-python", "5.0.0")
            )
        );
        writeBom(
            repository,
            "io.opentelemetry",
            "opentelemetry-bom",
            "1.54.1",
            List.of(new ManagedDependency("io.opentelemetry", "opentelemetry-exporter-otlp", "1.54.1"))
        );
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "5.0.0",
            withTestResourcesServerDefaults("5.0.0", List.of(
                new ManagedDependency("io.opentelemetry", "opentelemetry-bom", "1.54.1"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0")
            ))
        );

        writeArtifact(repository, "io.micronaut", "micronaut-context-python", "5.0.0");
        writeArtifact(repository, "io.micronaut", "micronaut-inject-python", "5.0.0");
        writeArtifact(repository, "io.opentelemetry", "opentelemetry-exporter-otlp", "1.54.1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-control-panel", "2.9.0");
        writeTestResourcesServerDefaultArtifacts(repository, "5.0.0");

        Path project = tempDir.resolve("project-nested-managed-bom");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "nested-managed-bom-test"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "5.0.0"

            [tool.pyronaut.platform]
            version = "5.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["io.opentelemetry:opentelemetry-exporter-otlp"]
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("opentelemetry-exporter-otlp-1.54.1")));
    }

    @Test
    void addsDefaultRuntimeBuildAndTestDependenciesWhenOmittedFromPyproject() throws Exception {
        Path repository = tempDir.resolve("repo-default-dependencies");
        writeBom(
            repository,
            "io.micronaut",
            "micronaut-core-bom",
            "5.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-context-python", "5.0.0"),
                new ManagedDependency("io.micronaut", "micronaut-inject-python", "5.0.0"),
                new ManagedDependency("io.micronaut.toml", "micronaut-toml", "5.0.0")
            )
        );
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "5.0.0",
            List.of(
                new ManagedDependency("org.junit.platform", "junit-platform-launcher", "1.12.2"),
                new ManagedDependency("org.junit.jupiter", "junit-jupiter-engine", "5.12.2")
            )
        );

        writeArtifact(repository, "io.micronaut", "micronaut-context-python", "5.0.0");
        writeArtifact(repository, "io.micronaut", "micronaut-inject-python", "5.0.0");
        writeArtifact(repository, "io.micronaut.toml", "micronaut-toml", "5.0.0");
        writeArtifact(repository, "org.junit.platform", "junit-platform-launcher", "1.12.2");
        writeArtifact(repository, "org.junit.jupiter", "junit-jupiter-engine", "5.12.2");

        Path project = tempDir.resolve("project-default-dependencies");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "default-dependencies-test"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "5.0.0"

            [tool.pyronaut.platform]
            version = "5.0.0"

            [tool.pyronaut.dependencies]
            runtime = []
            build = []
            test = []

            [tool.pyronaut.testResources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> buildEntries = Files.readAllLines(cacheDir.resolve("resolved-build-dependencies"), StandardCharsets.UTF_8);
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);

        assertEquals(2, buildEntries.size());
        assertTrue(buildEntries.stream().anyMatch(entry -> entry.contains("micronaut-inject-python")));
        assertTrue(buildEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python")));

        assertEquals(2, runtimeEntries.size());
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-toml")));

        assertEquals(4, testEntries.size());
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("junit-platform-launcher")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("junit-jupiter-engine")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-toml")));
    }

    @Test
    void usesPyronautSnapshotVersionForPlatformManagedDependencies() throws Exception {
        Path repository = tempDir.resolve("repo-managed-snapshot");
        writeBom(
            repository,
            "io.micronaut",
            "micronaut-core-bom",
            "5.1.0-SNAPSHOT",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-inject-python", "5.1.0-SNAPSHOT"),
                new ManagedDependency("io.micronaut", "micronaut-context-python", "5.1.0-SNAPSHOT")
            )
        );
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "5.1.0-SNAPSHOT",
            List.of(
                new ManagedDependency("io.micronaut.test", "micronaut-test-junit5", "5.1.0-SNAPSHOT"),
                new ManagedDependency("org.junit.platform", "junit-platform-launcher", "1.12.2"),
                new ManagedDependency("org.junit.jupiter", "junit-jupiter-engine", "5.12.2")
            )
        );

        writeArtifact(repository, "io.micronaut", "micronaut-inject-python", "5.1.0-SNAPSHOT");
        writeArtifact(repository, "io.micronaut", "micronaut-context-python", "5.1.0-SNAPSHOT");
        writeArtifact(repository, "io.micronaut.test", "micronaut-test-junit5", "5.1.0-SNAPSHOT");
        writeArtifact(repository, "org.junit.platform", "junit-platform-launcher", "1.12.2");
        writeArtifact(repository, "org.junit.jupiter", "junit-jupiter-engine", "5.12.2");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-control-panel", "2.9.0");

        Path project = tempDir.resolve("project-managed-snapshot");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "managed-snapshot-test"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "5.1.0-SNAPSHOT"

            [tool.pyronaut.platform]
            version = "5.1.0-SNAPSHOT"

            [tool.pyronaut.dependencies]
            runtime = ["io.micronaut:micronaut-inject-python"]
            build = []
            test = ["io.micronaut.test:micronaut-test-junit5"]

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);

        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-inject-python") && entry.contains("5.1.0-SNAPSHOT")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python") && entry.contains("5.1.0-SNAPSHOT")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-junit5") && entry.contains("5.1.0-SNAPSHOT")));
    }

    @Test
    void usesCoreVersionForMicronautArtifactsAndPlatformVersionForEcosystem() throws Exception {
        Path repository = tempDir.resolve("repo-split-core-platform");
        writeBom(
            repository,
            "io.micronaut",
            "micronaut-core-bom",
            "5.1.0-SNAPSHOT",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-inject-python", "5.1.0-SNAPSHOT"),
                new ManagedDependency("io.micronaut", "micronaut-context-python", "5.1.0-SNAPSHOT")
            )
        );
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "5.0.0-RC1",
            withTestResourcesServerDefaults("5.0.0-RC1", List.of(
                new ManagedDependency("io.micronaut", "micronaut-context-python", "5.0.0-RC2"),
                new ManagedDependency("io.micronaut.test", "micronaut-test-junit5", "5.0.0-RC1"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-client", "4.0.0-RC1"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-server", "4.0.0-RC1"),
                new ManagedDependency("io.micronaut.toml", "micronaut-toml", "3.0.0-RC1"),
                new ManagedDependency("org.junit.platform", "junit-platform-launcher", "1.12.2"),
                new ManagedDependency("org.junit.jupiter", "junit-jupiter-engine", "5.12.2")
            ))
        );

        writeArtifact(repository, "io.micronaut", "micronaut-inject-python", "5.1.0-SNAPSHOT");
        writeArtifact(repository, "io.micronaut", "micronaut-context-python", "5.1.0-SNAPSHOT");
        writeArtifact(repository, "io.micronaut", "micronaut-context-python", "5.0.0-RC2");
        writeArtifact(repository, "io.micronaut.test", "micronaut-test-junit5", "5.0.0-RC1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "4.0.0-RC1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "4.0.0-RC1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "4.0.0-RC1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-control-panel", "4.0.0-RC1");
        writeArtifact(repository, "io.micronaut.toml", "micronaut-toml", "3.0.0-RC1");
        writeArtifact(repository, "org.junit.platform", "junit-platform-launcher", "1.12.2");
        writeArtifact(repository, "org.junit.jupiter", "junit-jupiter-engine", "5.12.2");
        writeTestResourcesServerDefaultArtifacts(repository, "5.0.0-RC1");

        Path project = tempDir.resolve("project-split-core-platform");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "split-core-platform-test"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "5.1.0-SNAPSHOT"

            [tool.pyronaut.platform]
            version = "5.0.0-RC1"

            [tool.pyronaut.test-resources]
            enabled = true

            [tool.pyronaut.dependencies]
            runtime = ["io.micronaut:micronaut-inject-python"]
            build = []
            test = ["io.micronaut.test:micronaut-test-junit5"]
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);
        List<String> serverEntries = Files.readAllLines(cacheDir.resolve("resolved-test-resources-server-dependencies"), StandardCharsets.UTF_8);

        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-inject-python") && entry.contains("5.1.0-SNAPSHOT")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python") && entry.contains("5.1.0-SNAPSHOT")));
        assertFalse(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-context-python") && entry.contains("5.0.0-RC2")));
        assertTrue(runtimeEntries.stream().anyMatch(entry -> entry.contains("micronaut-toml") && entry.contains("3.0.0-RC1")));
        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")));
        List<String> developmentEntries = Files.readAllLines(cacheDir.resolve("resolved-development-runtime-dependencies"), StandardCharsets.UTF_8);
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client") && entry.contains("4.0.0-RC1")));
        assertFalse(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client") && entry.contains("2.9.0")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-junit5") && entry.contains("5.0.0-RC1")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client") && entry.contains("4.0.0-RC1")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-server")));
        assertTrue(serverEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-core")));
    }

    @Test
    void prefersPlatformManagedTestResourcesVersionOverBuildToolsFallback() throws Exception {
        Path repository = tempDir.resolve("repo-managed-test-resources-version");
        writeBom(
            repository,
            "io.micronaut",
            "micronaut-core-bom",
            "5.0.0",
            List.of(
                new ManagedDependency("io.micronaut", "micronaut-inject-python", "5.0.0")
            )
        );
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "5.0.0",
            withTestResourcesServerDefaults("5.0.0", List.of(
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-client", "4.0.0-M1")
            ))
        );

        writeArtifact(repository, "io.micronaut", "micronaut-inject-python", "5.0.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "2.9.0");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-client", "4.0.0-M1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "4.0.0-M1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-testcontainers", "4.0.0-M1");
        writeArtifact(repository, "io.micronaut.testresources", "micronaut-test-resources-control-panel", "4.0.0-M1");
        writeTestResourcesServerDefaultArtifacts(repository, "5.0.0");

        Path project = tempDir.resolve("project-managed-test-resources-version");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "managed-test-resources-version"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = "5.0.0"

            [tool.pyronaut.platform]
            version = "5.0.0"

            [tool.pyronaut.dependencies]
            runtime = ["io.micronaut:micronaut-inject-python"]
            build = []
            test = []
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        List<String> runtimeEntries = Files.readAllLines(cacheDir.resolve("resolved-runtime-dependencies"), StandardCharsets.UTF_8);
        List<String> testEntries = Files.readAllLines(cacheDir.resolve("resolved-test-dependencies"), StandardCharsets.UTF_8);

        assertTrue(runtimeEntries.stream().noneMatch(entry -> entry.contains("micronaut-test-resources-client")));
        List<String> developmentEntries = Files.readAllLines(cacheDir.resolve("resolved-development-runtime-dependencies"), StandardCharsets.UTF_8);
        assertTrue(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client") && entry.contains("4.0.0-M1")));
        assertFalse(developmentEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client") && entry.contains("2.9.0")));
        assertTrue(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client") && entry.contains("4.0.0-M1")));
        assertFalse(testEntries.stream().anyMatch(entry -> entry.contains("micronaut-test-resources-client") && entry.contains("2.9.0")));
    }

    @Test
    void alignsTransitiveDependenciesWithConfiguredTestResourcesVersion() throws Exception {
        Path repository = tempDir.resolve("repo-configured-test-resources-version");
        writeBom(
            repository,
            "io.micronaut.platform",
            "micronaut-platform",
            "5.1.0",
            List.of(
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-client", "4.1.0"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-core", "4.1.0"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-codec", "4.1.0")
            )
        );
        writeBom(
            repository,
            "io.micronaut.testresources",
            "micronaut-test-resources-bom",
            "4.3.0",
            List.of(
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-client", "4.3.0"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-core", "4.3.0"),
                new ManagedDependency("io.micronaut.testresources", "micronaut-test-resources-codec", "4.3.0")
            )
        );
        writeArtifactWithDependencies(
            repository,
            "io.micronaut.testresources",
            "micronaut-test-resources-client",
            "4.3.0",
            List.of(
                new DependencyCoordinate("io.micronaut.testresources", "micronaut-test-resources-core", "4.3.0"),
                new DependencyCoordinate("io.micronaut.testresources", "micronaut-test-resources-codec", "4.3.0")
            )
        );
        for (String artifact : List.of("micronaut-test-resources-core", "micronaut-test-resources-codec")) {
            writeArtifact(repository, "io.micronaut.testresources", artifact, "4.1.0");
            writeArtifact(repository, "io.micronaut.testresources", artifact, "4.3.0");
        }

        Path project = tempDir.resolve("project-configured-test-resources-version");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "configured-test-resources-version"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.platform]
            version = "5.1.0"

            [tool.pyronaut.test-resources]
            enabled = true
            version = "4.3.0"
            """.formatted(repository.toUri()));

        ProjectModel model = PythonProject.reader().readProjectDirectory(project);
        MavenClasspathResolver.ResolvedScopeDetails result = new MavenClasspathResolver().resolveScopeDetails(
            model,
            InstallScope.DEVELOPMENT_RUNTIME,
            tempDir.resolve("m2-configured-test-resources-version"),
            false
        );

        assertTrue(result.classpath().stream().anyMatch(path -> path.getFileName().toString().equals("micronaut-test-resources-client-4.3.0.jar")));
        assertTrue(result.classpath().stream().anyMatch(path -> path.getFileName().toString().equals("micronaut-test-resources-core-4.3.0.jar")));
        assertTrue(result.classpath().stream().anyMatch(path -> path.getFileName().toString().equals("micronaut-test-resources-codec-4.3.0.jar")));
        assertFalse(result.classpath().stream().anyMatch(path -> path.getFileName().toString().contains("4.1.0")));
    }

    @Test
    void dependenciesModeDefaultsToRuntimeScope() throws Exception {
        Path repository = tempDir.resolve("repo-runtime-default");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");

        Path project = tempDir.resolve("project-runtime-default");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.dependencies = true;
        command.progress = "off";
        command.color = "never";

        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        try {
            assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        } finally {
            System.setOut(originalOut);
        }

        String output = stdout.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Dependency tree (runtime):"));
        assertFalse(output.contains("Dependency tree (build):"));
        assertFalse(output.contains("Dependency tree (test):"));

        Path cacheDir = project.resolve("__pyronaut__");
        assertFalse(Files.exists(cacheDir.resolve("resolved-build-dependencies")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-runtime-dependencies")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-test-dependencies")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-test-resources-server-dependencies")));
    }

    @Test
    void scopeAllResolvesAllScopes() throws Exception {
        Path repository = tempDir.resolve("repo-all-scope");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-all-scope");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.scope = "all";

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path cacheDir = project.resolve("__pyronaut__");
        assertTrue(Files.exists(cacheDir.resolve("resolved-build-dependencies")));
        assertTrue(Files.exists(cacheDir.resolve("resolved-runtime-dependencies")));
        assertTrue(Files.exists(cacheDir.resolve("resolved-test-dependencies")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-test-resources-server-dependencies")));
    }

    @Test
    void invalidScopeReturnsConfigError() {
        Path project = tempDir.resolve("project-invalid-scope");

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.scope = "invalid";

        assertEquals(InstallExitCode.CONFIG_ERROR.code(), command.call());
    }

    @Test
    void invalidProgressModeReturnsConfigError() {
        Path project = tempDir.resolve("project-invalid-progress");

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.progress = "invalid";

        assertEquals(InstallExitCode.CONFIG_ERROR.code(), command.call());
    }

    @Test
    void invalidColorModeReturnsConfigError() {
        Path project = tempDir.resolve("project-invalid-color");

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.color = "invalid";

        assertEquals(InstallExitCode.CONFIG_ERROR.code(), command.call());
    }

    @Test
    void dependenciesModePrintsTreeWithoutWritingManifests() throws Exception {
        Path repository = tempDir.resolve("repo-dependencies-tree");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");

        Path project = tempDir.resolve("project-dependencies-tree");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.dependencies = true;
        command.progress = "off";
        command.color = "never";

        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        try {
            assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        } finally {
            System.setOut(originalOut);
        }

        String output = stdout.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Dependency tree (runtime):"));
        assertTrue(output.contains("com.example:runtime-dep:1.0.0"));

        Path cacheDir = project.resolve("__pyronaut__");
        assertFalse(Files.exists(cacheDir.resolve("resolved-build-dependencies")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-runtime-dependencies")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-test-dependencies")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-test-resources-server-dependencies")));
    }

    @Test
    void dependenciesModePrintsResolutionErrorAndReturnsResolutionCode() throws Exception {
        Path repository = tempDir.resolve("repo-tree-failure");
        writeArtifactWithDependencies(
            repository,
            "com.example",
            "runtime-root",
            "1.0.0",
            List.of(new DependencyCoordinate("com.example", "missing-child", "1.0.0"))
        );

        Path project = tempDir.resolve("project-tree-failure");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "broken-tree"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-root:1.0.0"]
            build = []
            test = []
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;
        command.dependencies = true;
        command.progress = "off";
        command.color = "never";

        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        try {
            assertEquals(InstallExitCode.RESOLUTION_ERROR.code(), command.call());
        } finally {
            System.setOut(originalOut);
        }

        String output = stdout.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Dependency tree (runtime):"));
        assertTrue(output.contains("ERROR: Dependency resolution failed for scope 'runtime'"));
        assertTrue(output.contains("com.example:missing-child:1.0.0 [runtime] [ERROR]"));
        assertTrue(output.contains("ERROR path: com.example:runtime-root:1.0.0 -> com.example:missing-child:1.0.0"));
    }

    @Test
    void resolutionErrorIncludesProxySourceSummaryWhenProxyConfigured() throws Exception {
        Path project = tempDir.resolve("project-proxy-failure");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "broken-proxy-tree"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.dependencies]
            runtime = ["com.example:missing:1.0.0"]
            build = []
            test = []
            """.formatted(project.resolve("empty-repo").toUri()));

        ProxyConfigurationLoader proxyConfigurationLoader = new ProxyConfigurationLoader(
            Map.of("HTTPS_PROXY", "http://proxy.example:3128"),
            tempDir.resolve("missing-pyronaut-settings.toml"),
            tempDir.resolve("missing-m2-settings.xml")
        );
        MavenClasspathResolver resolver = new MavenClasspathResolver(proxyConfigurationLoader);
        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), resolver);
        command.projectDir = project;
        command.dependencies = true;
        command.progress = "off";
        command.color = "never";

        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        PrintStream originalOut = System.out;
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        try {
            assertEquals(InstallExitCode.RESOLUTION_ERROR.code(), command.call());
        } finally {
            System.setOut(originalOut);
        }

        String output = stdout.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("proxy environment -> http://proxy.example:3128"));
    }

    @Test
    void installSucceedsWithProxyConfigurationPresent() throws Exception {
        Path repository = tempDir.resolve("repo-proxy-success");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-proxy-success");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        ProxyConfigurationLoader proxyConfigurationLoader = new ProxyConfigurationLoader(
            Map.of("HTTPS_PROXY", "http://proxy.example:3128"),
            tempDir.resolve("missing-pyronaut-settings.toml"),
            tempDir.resolve("missing-m2-settings.xml")
        );
        MavenClasspathResolver resolver = new MavenClasspathResolver(proxyConfigurationLoader);
        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), resolver);
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        Path cacheDir = project.resolve("__pyronaut__");
        assertTrue(Files.exists(cacheDir.resolve("resolved-build-dependencies")));
        assertTrue(Files.exists(cacheDir.resolve("resolved-runtime-dependencies")));
        assertTrue(Files.exists(cacheDir.resolve("resolved-test-dependencies")));
        assertFalse(Files.exists(cacheDir.resolve("resolved-test-resources-server-dependencies")));
    }

    @Test
    void filtersChecksumStackTraceButKeepsWarningLine() {
        boolean[] suppressChecksumTrace = new boolean[1];

        String warning = ChecksumWarningFilter.filterLine(
            "[main] WARN org.eclipse.aether.internal.impl.WarnChecksumPolicy - Could not validate integrity of download from file:///tmp/repo/example.pom",
            suppressChecksumTrace
        );
        String exception = ChecksumWarningFilter.filterLine(
            "org.eclipse.aether.transfer.ChecksumFailureException: Checksum validation failed, no checksums available",
            suppressChecksumTrace
        );
        String stackFrame = ChecksumWarningFilter.filterLine(
            "\tat org.eclipse.aether.internal.impl.AbstractChecksumPolicy.onNoMoreChecksums(AbstractChecksumPolicy.java:63)",
            suppressChecksumTrace
        );
        String unrelatedWarning = ChecksumWarningFilter.filterLine(
            "[main] WARN org.eclipse.aether.internal.impl.DefaultArtifactResolver - Continuing resolution",
            suppressChecksumTrace
        );

        assertTrue(suppressChecksumTrace[0] == false);
        assertTrue(warning.contains("Could not validate integrity of download"));
        assertEquals(null, exception);
        assertEquals(null, stackFrame);
        assertTrue(unrelatedWarning.contains("Continuing resolution"));
    }

    @Test
    void ideStubsRenderGenericConstructorsOfInnerClasses() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-stubs-inner-class");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.Outer", """
                package io.micronaut.http;

                import java.util.List;

                public class Outer {
                    /**
                     * Its generic signature omits the enclosing instance its descriptor leads with.
                     */
                    public class Inner<T> {
                        public Inner(List<T> items, T first) {
                        }
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-stubs-inner-class");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String httpStub = Files.readString(project.resolve("__pyronaut__/ide-stubs/micronaut/http/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(httpStub.contains("def __init__(self, arg0: Outer, items: list[_Inner_T], first: _Inner_T) -> None"), httpStub);
    }

    @Test
    void ideStubsImportJavaOptionalUnderAnAliasNoGeneratedTypeHas() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-stubs-optional-alias");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            // a type of its own named like the alias, which would hide the import
            "io.micronaut.http._JavaOptional", """
                package io.micronaut.http;

                public class _JavaOptional {
                }
                """,
            "io.micronaut.http.Titles", """
                package io.micronaut.http;

                public interface Titles {
                    java.util.Optional<String> title();

                    _JavaOptional local();
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-stubs-optional-alias");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String httpStub = Files.readString(project.resolve("__pyronaut__/ide-stubs/micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8);
        // java.util.Optional takes the next free alias, and the class keeps its own name
        assertTrue(httpStub.contains("from java.util import Optional as _JavaOptional_\n"), httpStub);
        assertFalse(httpStub.contains("Optional as _JavaOptional\n"), httpStub);
        assertTrue(httpStub.contains("class _JavaOptional:"), httpStub);
        assertTrue(httpStub.contains("def title(self) -> _JavaOptional_[str]: ..."), httpStub);
        assertTrue(httpStub.contains("def local(self) -> _JavaOptional: ..."), httpStub);
        assertStubsParseWherePythonIsAvailable(project.resolve("__pyronaut__/ide-stubs"));
    }

    @Test
    void ideStubsTypeJavaOptionalAsTheJavaObjectPythonReceives() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-stubs-optional");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.Books", """
                package io.micronaut.http;

                import java.util.Optional;

                public interface Books<E> {
                    Optional<E> findById(Long id);

                    Optional<String> title();

                    io.micronaut.http.Optional<String> local();
                }
                """,
            // a type of its own named Optional, which the module and those importing it keep
            "io.micronaut.http.Optional", """
                package io.micronaut.http;

                public interface Optional<T> {
                    T value();
                }
                """,
            "io.micronaut.data.Repo", """
                package io.micronaut.data;

                public interface Repo {
                    io.micronaut.http.Optional<String> imported();

                    java.util.Optional<String> java();

                    @SuppressWarnings("rawtypes")
                    java.util.Optional raw();

                    @SuppressWarnings("rawtypes")
                    java.util.List<java.util.Optional> rawNested();
                }
                """,
            // java.util.Optional only in a type parameter's bound, which is declared apart from the signatures,
            // in a package where no other signature needs the import
            "io.micronaut.lookup.Lookup", """
                package io.micronaut.lookup;

                public class Lookup<T extends java.util.Optional<String>> {
                }
                """,
            // and only in an annotation member, alone in its package too
            "io.micronaut.marker.Marker", """
                package io.micronaut.marker;

                public @interface Marker {
                    Class<java.util.Optional> value();
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-stubs-optional");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        Path stubs = project.resolve("__pyronaut__/ide-stubs");
        String httpStub = Files.readString(stubs.resolve("micronaut/http/__init__.pyi"), StandardCharsets.UTF_8);
        // Optional is java.util's, not typing's, which a type checker would read as "the value or None",
        // under an alias that leaves the name Optional to the types of the module and those it imports
        assertTrue(httpStub.contains("from java.util import Optional as _JavaOptional\n"), httpStub);
        assertFalse(httpStub.contains("from typing import Any, Callable, ClassVar, Generic, Optional"), httpStub);
        assertFalse(httpStub.contains("from java.util import Optional\n"), httpStub);
        assertTrue(httpStub.contains("def title(self) -> _JavaOptional[str]: ..."), httpStub);
        // the interface's type parameter, so that the value .get() returns is the entity
        assertTrue(httpStub.matches("(?s).*def findById\\(self[^)]*\\) -> _JavaOptional\\[_Books_E]: \\.\\.\\..*"), httpStub);
        assertTrue(httpStub.contains("def local(self) -> Optional[str]: ..."), httpStub);
        String dataStub = Files.readString(stubs.resolve("micronaut/data/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(dataStub.contains("from java.util import Optional as _JavaOptional\n"), dataStub);
        assertTrue(dataStub.contains("from micronaut.http import Optional\n"), dataStub);
        assertTrue(dataStub.contains("def imported(self) -> Optional[str]: ..."), dataStub);
        assertTrue(dataStub.contains("def java(self) -> _JavaOptional[str]: ..."), dataStub);
        // a raw Optional has no generic signature, and is still java.util's
        assertTrue(dataStub.contains("def raw(self) -> _JavaOptional[Any]: ..."), dataStub);
        // and so is one that is a type argument
        assertTrue(dataStub.contains("def rawNested(self) -> list[_JavaOptional[Any]]: ..."), dataStub);
        // the bound of a type parameter and an annotation member get the import too
        String lookupStub = Files.readString(stubs.resolve("micronaut/lookup/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(lookupStub.contains("from java.util import Optional as _JavaOptional\n"), lookupStub);
        assertTrue(lookupStub.contains("_Lookup_T = TypeVar(\"_Lookup_T\", bound=_JavaOptional[str])"), lookupStub);
        String markerStub = Files.readString(stubs.resolve("micronaut/marker/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(markerStub.contains("from java.util import Optional as _JavaOptional\n"), markerStub);
        assertTrue(markerStub.contains("type[_JavaOptional[Any]]"), markerStub);
        String javaUtilStub = Files.readString(stubs.resolve("java/util/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(javaUtilStub.contains("class Optional(Generic[_T]):"), javaUtilStub);
        // GraalPy passes arguments to Java methods by position only
        assertTrue(javaUtilStub.contains("def orElse(self, other: _U, /) -> _T | _U: ..."), javaUtilStub);
        assertTrue(javaUtilStub.contains("def of(value: _U, /) -> Optional[_U]: ..."), javaUtilStub);
        assertTrue(javaUtilStub.contains("def isPresent(self) -> bool: ..."), javaUtilStub);
        // the Java methods Python can call, and no public constructor
        assertTrue(javaUtilStub.contains("def stream(self) -> Any: ..."), javaUtilStub);
        assertTrue(javaUtilStub.contains("def equals(self, obj: object, /) -> bool: ..."), javaUtilStub);
        assertTrue(javaUtilStub.contains("def hashCode(self) -> int: ..."), javaUtilStub);
        assertTrue(javaUtilStub.contains("def toString(self) -> str: ..."), javaUtilStub);
        assertTrue(javaUtilStub.contains("def __init__(self, no_public_constructor: NoReturn, /) -> None: ..."), javaUtilStub);
        // the stub of the java package keeps java.type(...) typed
        assertTrue(Files.readString(stubs.resolve("java/__init__.pyi"), StandardCharsets.UTF_8).contains("def type(name: str) -> Any: ..."));
        assertStubsParseWherePythonIsAvailable(stubs);
    }

    @Test
    void ideStubsKeepJavaOptionalWhenAFacadeGeneratesAJavaUtilSubpackage() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-stubs-java-util-subpackage");
        // a facade whose member is in a java.util subpackage, which the stubs generate, with placeholders for the
        // parent packages java and java.util
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "java.util.extra.Extra", """
                package java.util.extra;

                public class Extra {
                    public java.util.Optional<String> name() {
                        return java.util.Optional.empty();
                    }
                }
                """,
            "com.example.facade.ExtraMapper", """
                package com.example.facade;

                import io.micronaut.python.imports.PythonImportMapper;
                import io.micronaut.python.imports.PythonModuleMapping;
                import java.util.List;

                public final class ExtraMapper implements PythonImportMapper {
                    @Override
                    public List<PythonModuleMapping> getMappings() {
                        return List.of(PythonModuleMapping.builder("pyronaut.extra").javaType("java.util.extra.Extra").build());
                    }
                }
                """
        ), true, List.of(
            Path.of(io.micronaut.python.imports.PythonImportMapper.class.getProtectionDomain().getCodeSource().getLocation().toURI()),
            Path.of(io.micronaut.core.order.Ordered.class.getProtectionDomain().getCodeSource().getLocation().toURI())
        ));
        Path runtimeJar = repository.resolve("com/example/runtime-dep/1.0.0/runtime-dep-1.0.0.jar");
        try (java.nio.file.FileSystem jar = java.nio.file.FileSystems.newFileSystem(runtimeJar)) {
            Path service = jar.getPath("META-INF/services/io.micronaut.python.imports.PythonImportMapper");
            Files.createDirectories(service.getParent());
            Files.writeString(service, "com.example.facade.ExtraMapper\n", StandardCharsets.UTF_8);
        }
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        // the facades index every jar, so this one is a real jar
        writeCompiledArtifact(repository, "com.example", "test-dep", "1.0.0", Map.of(
            "com.example.testing.Fixture", """
                package com.example.testing;

                public class Fixture {
                }
                """
        ));

        Path project = tempDir.resolve("project-python-ide-stubs-java-util-subpackage");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        Path stubs = project.resolve("__pyronaut__/ide-stubs");
        String extraStub = Files.readString(stubs.resolve("java/util/extra/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(extraStub.contains("from java.util import Optional as _JavaOptional\n"), extraStub);
        // the stub of java.util that the import names replaces the placeholder of the parent package
        String javaUtilStub = Files.readString(stubs.resolve("java/util/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(javaUtilStub.contains("class Optional(Generic[_T]):"), javaUtilStub);
        assertTrue(Files.readString(stubs.resolve("java/__init__.pyi"), StandardCharsets.UTF_8).contains("def type(name: str) -> Any: ..."));
        assertStubsParseWherePythonIsAvailable(stubs);
    }

    @Test
    void ideStubsUseOnlyNamesPythonAccepts() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-stubs-python-names");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.Source", """
                package io.micronaut.http;

                public class Source {
                    public String $anchor;
                    public String name;
                    public String \u037Avalue;
                    public String mark\u2E2F;

                    public void set(String None, boolean True, boolean False) {
                    }

                    public void pair(String None, String None_, String self) {
                    }

                    public static void of(String self) {
                    }

                    public String __debug__;

                    public void debug(boolean __debug__) {
                    }

                    public boolean __debug__() {
                        return false;
                    }

                    public Object $unbox() {
                        return null;
                    }

                    public String value() {
                        return name;
                    }

                    /**
                     * Its constructor takes the enclosing instance, named by the compiler, and it has no generic signature.
                     */
                    public class Message {
                        public Message(String text) {
                        }
                    }
                }
                """,
            "io.micronaut.http.Kind", """
                package io.micronaut.http;

                public enum Kind {
                    PLAIN, None, None_, $SPECIAL
                }
                """,
            "io.micronaut.core.async.Signal", """
                package io.micronaut.core.async;

                public class Signal {
                }
                """,
            "io.micronaut.http.Emitter", """
                package io.micronaut.http;

                public class Emitter {
                    public io.micronaut.core.async.Signal signal() {
                        return null;
                    }
                }
                """,
            "io.micronaut.http.Flag", """
                package io.micronaut.http;

                public enum Flag {
                    None
                }
                """,
            "io.micronaut.http.Holder", """
                package io.micronaut.http;

                public class Holder {
                    public String None;

                    public static class None_ {
                    }

                    public @interface Tag {
                        boolean self() default false;
                    }
                }
                """,
            "io.micronaut.http.Only", """
                package io.micronaut.http;

                public enum Only {
                    $ONLY
                }
                """,
            "io.micronaut.http.annotation.Schema", """
                package io.micronaut.http.annotation;

                public @interface Schema {
                    String $anchor() default "";
                    String title() default "";
                }
                """,
            "io.micronaut.http.annotation.Marked", """
                package io.micronaut.http.annotation;

                public @interface Marked {
                    boolean self();

                    String None() default "";

                    boolean __debug__() default false;

                    String arg1() default "";

                    String arg2() default "";

                    /**
                     * The literal member.
                     */
                    String None_() default "";
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-stubs-python-names");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        Path stubs = project.resolve("__pyronaut__/ide-stubs");
        String httpStub = Files.readString(stubs.resolve("micronaut/http/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(httpStub.contains("def __init__(self, arg0: Source, text: str) -> None"), httpStub);
        assertTrue(httpStub.contains("    name: str"), httpStub);
        assertTrue(httpStub.contains("def value(self) -> str"), httpStub);
        assertTrue(httpStub.contains("    PLAIN = ..."), httpStub);
        assertTrue(httpStub.contains("def set(self, None_: str, True_: bool, False_: bool) -> None"), httpStub);
        // a signature never repeats a name, nor takes the receiver's
        assertTrue(httpStub.contains("def pair(self, None_: str, arg1: str, arg2: str) -> None"), httpStub);
        // a static method has no receiver, so self is the parameter's own name
        assertTrue(httpStub.contains("def of(self: str) -> None"), httpStub);
        // Python never lets a stub bind __debug__: the parameter falls back to its position, the members are left out
        assertTrue(httpStub.contains("def debug(self, arg0: bool) -> None"), httpStub);
        assertFalse(httpStub.contains("__debug__"), httpStub);
        // the nested type keeps its name; the field None has no free alias
        assertTrue(httpStub.contains("class Holder:\n    class None_:"), httpStub);
        assertFalse(httpStub.contains("    None_: str"), httpStub);
        assertFalse(httpStub.contains("value: str"), httpStub);
        // Java takes U+2E2F VERTICAL TILDE as a letter, Python does not
        assertFalse(httpStub.contains("mark\u2E2F"), httpStub);
        // Kind declares None_ itself, so its None has no free alias; Flag.None_ resolves to Flag.None at runtime
        assertTrue(httpStub.contains("class Kind(Enum):\n    PLAIN = ...\n    None_ = ...\n\n"), httpStub);
        assertTrue(httpStub.contains("class Flag(Enum):\n    None_ = ...\n"), httpStub);
        // a type in a package whose name is a Python keyword is imported from the escaped module
        assertTrue(httpStub.contains("from micronaut.core.async_ import Signal"), httpStub);
        assertTrue(Files.exists(stubs.resolve("micronaut/core/async_/__init__.pyi")));
        assertTrue(httpStub.contains("class Only(Enum):\n    ...\n"), httpStub);
        String annotationStub = Files.readString(stubs.resolve("micronaut/http/annotation/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(annotationStub.contains("title: str = ..."), annotationStub);
        // members keep their own names; None has no free alias next to None_, and its docs go to None_
        assertTrue(annotationStub.contains("def Marked(*, None_: str = ..., arg1: str = ..., arg2: str = ..., self: bool = ...)"), annotationStub);
        assertTrue(annotationStub.contains(":param None_: The literal member."), annotationStub);
        assertFalse(annotationStub.contains("__debug__"), annotationStub);
        // a nested annotation's receiver takes a name its members leave free
        assertTrue(httpStub.contains("def Tag(_self, *, self: bool = ...)"), httpStub);
        try (var files = Files.walk(stubs)) {
            for (Path stub : files.filter(file -> file.toString().endsWith(".pyi")).toList()) {
                String text = Files.readString(stub, StandardCharsets.UTF_8);
                assertFalse(text.contains("$"), () -> stub + " names a member Python cannot parse:\n" + text);
            }
        }
        assertStubsParseWherePythonIsAvailable(stubs);
    }

    @Test
    void ideStubsNameTypesLikeTheRuntime() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-stubs-type-names");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.None", """
                package io.micronaut.http;

                public class None {
                    public static class pass {
                    }
                }
                """,
            "io.micronaut.http.__debug__", """
                package io.micronaut.http;

                public class __debug__ {
                }
                """,
            "io.micronaut.http.Carrier", """
                package io.micronaut.http;

                public class Carrier extends None {
                    public None none;
                    public None.pass passed;
                    public __debug__ debug;
                    public java.util.List<None> nones;
                }
                """,
            "io.micronaut.http.flag.True", """
                package io.micronaut.http.flag;

                public class True {
                    public void fromKeyword() {
                    }
                }
                """,
            "io.micronaut.http.flag.True_", """
                package io.micronaut.http.flag;

                public class True_ {
                    public void literal() {
                    }
                }
                """,
            "io.micronaut.http.flag.Switch", """
                package io.micronaut.http.flag;

                public class Switch {
                    public True keyword;
                    public True_ literal;
                }
                """,
            "io.micronaut.http.base.Any", """
                package io.micronaut.http.base;

                public class Any<T> {
                    public T inherited() {
                        return null;
                    }
                }
                """,
            "io.micronaut.http.base.Child", """
                package io.micronaut.http.base;

                public class Child extends Any<String> {
                }
                """,
            "io.micronaut.http.client.Remote", """
                package io.micronaut.http.client;

                public class Remote {
                    public io.micronaut.http.None none;
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-stubs-type-names");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        Path stubs = project.resolve("__pyronaut__/ide-stubs");
        String httpStub = Files.readString(stubs.resolve("micronaut/http/__init__.pyi"), StandardCharsets.UTF_8);
        // a type named like a keyword is declared and referenced under its escaped name, as the runtime names it;
        // one Python never binds is left out, and a reference to it is typed Any
        assertTrue(httpStub.contains("class None_:\n"), httpStub);
        assertTrue(httpStub.contains("    class pass_:"), httpStub);
        assertTrue(httpStub.contains("class Carrier(None_):"), httpStub);
        assertTrue(httpStub.contains("    none: None_"), httpStub);
        assertTrue(httpStub.contains("    passed: None_.pass_"), httpStub);
        // a class named Any is among the types, so every stub spells the typing fallback _typing.Any
        assertTrue(httpStub.contains("    debug: _typing.Any"), httpStub);
        assertTrue(httpStub.contains("    nones: list[None_]"), httpStub);
        assertFalse(httpStub.contains("class None:"), httpStub);
        String clientStub = Files.readString(stubs.resolve("micronaut/http/client/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(clientStub.contains("from micronaut.http import None_"), clientStub);
        assertTrue(clientStub.contains("    none: None_"), clientStub);
        assertFalse(httpStub.contains("__debug__"), httpStub);
        // None_ is the literal class's name, so the class named True beside True_ has none, and is typed Any
        String flagStub = Files.readString(stubs.resolve("micronaut/http/flag/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(flagStub.contains("def literal(self) -> None"), flagStub);
        assertFalse(flagStub.contains("fromKeyword"), flagStub);
        assertTrue(flagStub.contains("    keyword: _typing.Any"), flagStub);
        assertTrue(flagStub.contains("    literal: True_"), flagStub);
        // a Java class named Any is a base like any other, with its type argument
        String baseStub = Files.readString(stubs.resolve("micronaut/http/base/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(baseStub.contains("class Child(Any[str]):"), baseStub);
        // the class is the only Any in its stub: typing's is imported under another name, not redefined
        assertTrue(baseStub.contains("import typing as _typing\n"), baseStub);
        assertFalse(baseStub.contains("from typing import Any"), baseStub);
        assertTrue(baseStub.contains("class Any(Generic[_Any_T]):"), baseStub);
        assertTrue(baseStub.contains("def inherited(self) -> _Any_T"), baseStub);
        // an Object bound is no bound, rather than a name the stub never defines
        assertTrue(baseStub.contains("_Any_T = TypeVar(\"_Any_T\")\n"), baseStub);
        // GraalPy's java and java.util module stubs, fixed text, spell it so too
        try (var files = Files.walk(stubs)) {
            for (Path stub : files.filter(file -> file.toString().endsWith(".pyi")).toList()) {
                String text = Files.readString(stub, StandardCharsets.UTF_8);
                assertFalse(text.contains("from typing import Any"), stub + "\n" + text);
            }
        }
        String javaUtilStub = Files.readString(stubs.resolve("java/util/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(javaUtilStub.contains("import typing as _typing\nfrom typing import Callable, Generic, NoReturn, TypeVar\n"),
            javaUtilStub);
        assertTrue(javaUtilStub.contains("    def empty() -> Optional[_typing.Any]: ..."), javaUtilStub);
        assertFalse(javaUtilStub.matches("(?s).*(?<![.\\w])Any\\b.*"), javaUtilStub);
        String javaStub = Files.readString(stubs.resolve("java/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(javaStub.contains("import typing as _typing\n"), javaStub);
        assertFalse(javaStub.matches("(?s).*(?<![.\\w])Any\\b.*"), javaStub);
        assertStubsParseWherePythonIsAvailable(stubs);
    }

    /**
     * Compile every stub with Python, when a {@code python3} is on the path, which also rejects what
     * parsing accepts, such as a repeated parameter name; the orchestrator e2e suite checks the stubs
     * of real dependencies in any case.
     */
    private static void assertStubsParseWherePythonIsAvailable(Path stubs) throws Exception {
        String script = """
            import pathlib, sys
            failures = []
            for stub in sorted(pathlib.Path(sys.argv[1]).rglob("*.pyi")):
                try:
                    compile(stub.read_text(encoding="utf-8"), str(stub), "exec", dont_inherit=True)
                except SyntaxError as error:
                    failures.append(f"{stub}:{error.lineno}: {error.msg}: {(error.text or '').strip()}")
            print("\\n".join(failures))
            sys.exit(1 if failures else 0)
            """;
        // output goes to a file, so a stalled interpreter cannot block a read before the timeout applies
        Path outputFile = Files.createTempFile("pyronaut-stub-compile", ".log");
        try {
            Process process;
            try {
                process = new ProcessBuilder("python3", "-I", "-c", script, stubs.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(outputFile.toFile())
                    .start();
            } catch (IOException noPython) {
                return;
            }
            boolean finished = process.waitFor(2, java.util.concurrent.TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly().waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            }
            String output = Files.readString(outputFile, StandardCharsets.UTF_8);
            assertTrue(finished, () -> "python3 did not compile the stubs within two minutes:\n" + output);
            assertEquals(0, process.exitValue(), output);
        } finally {
            Files.deleteIfExists(outputFile);
        }
    }

    @Test
    void installGeneratesPythonIdeStubsAndVsCodeSettings() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-stubs");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.ofEntries(
            Map.entry("io.micronaut.http.HttpResponse", """
                package io.micronaut.http;

                /**
                 * Represents an HTTP response exposed to Python code.
                 */
                public class HttpResponse {
                    /**
                     * The default response status code.
                     */
                    public static final int DEFAULT_CODE = 200;

                    public static HttpResponse ok(Object body) {
                        return new HttpResponse();
                    }

                    public int code() {
                        return 200;
                    }
                }
                """),
            Map.entry("io.micronaut.http.HttpRequest", """
                package io.micronaut.http;

                public class HttpRequest {
                }
                """),
            Map.entry("io.micronaut.http.client.HttpClient", """
                package io.micronaut.http.client;

                import io.micronaut.http.HttpRequest;
                import io.micronaut.http.HttpResponse;

                public class HttpClient {
                    /**
                     * Exchanges a request for a response.
                     */
                    public HttpResponse exchange(HttpRequest request) {
                        return new HttpResponse();
                    }
                }
                """),
            Map.entry("io.micronaut.http.client.HttpClientBuilder", """
                package io.micronaut.http.client;

                import io.micronaut.http.HttpRequest;

                public class HttpClientBuilder {
                    /**
                     * Creates an empty builder.
                     */
                    public HttpClientBuilder() {
                    }

                    /**
                     * Creates a builder preloaded with a request.
                     */
                    public HttpClientBuilder(HttpRequest request) {
                    }

                    /**
                     * Builds a client without a preset request.
                     */
                    public HttpClient create() {
                        return new HttpClient();
                    }

                    /**
                     * Builds a client for the given request.
                     */
                    public HttpClient create(HttpRequest request) {
                        return new HttpClient();
                    }
                }
                """),
            Map.entry("io.micronaut.http.annotation.Get", """
                package io.micronaut.http.annotation;

                /**
                 * Handles HTTP GET requests.
                 */
                public @interface Get {
                    /**
                     * @return The URI of the GET route
                     */
                    String value() default "";

                    /**
                     * The produced {@code MediaType} values.
                     */
                    String[] produces() default {};
                }
                """),
            Map.entry("io.micronaut.http.annotation.Post", """
                package io.micronaut.http.annotation;

                public @interface Post {
                    String value() default "";
                    String[] consumes() default {};
                }
                """),
            Map.entry("io.micronaut.http.HttpMethod", """
                package io.micronaut.http;

                public enum HttpMethod {
                    /**
                     * See https://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.3.
                     */
                    GET,
                    /** Path C:\\Users ends with a quote " */
                    POST
                }
                """),
            Map.entry("org.reactivestreams.Publisher", """
                package org.reactivestreams;

                public interface Publisher {
                }
                """),
            Map.entry("io.micronaut.core.async.annotation.SingleResult", """
                package io.micronaut.core.async.annotation;

                public @interface SingleResult {
                }
                """),
            Map.entry("reactor.core.publisher.Flux", """
                package reactor.core.publisher;

                public class Flux {
                    public static Flux from(Object source) {
                        return new Flux();
                    }
                }
                """),
            Map.entry("io.micronaut.http.annotation.Body", """
                package io.micronaut.http.annotation;

                public @interface Body {
                }
                """)
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeCompiledArtifact(repository, "com.example", "test-dep", "1.0.0", Map.of(
            "jakarta.inject.Inject", """
                package jakarta.inject;

                /**
                 * Injects a dependency from the Micronaut context.
                 */
                public @interface Inject {
                }
                """,
            "jakarta.inject.Singleton", """
                package jakarta.inject;

                public @interface Singleton {
                }
                """
        ));

        Path project = tempDir.resolve("project-python-ide-stubs");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        Path stubsRoot = project.resolve("__pyronaut__").resolve("ide-stubs");
        String editorManifest = Files.readString(project.resolve("__pyronaut__").resolve("resolved-editor-artifacts.json"), StandardCharsets.UTF_8);
        String annotationStub = Files.readString(stubsRoot.resolve("micronaut/http/annotation/__init__.pyi"), StandardCharsets.UTF_8);
        String httpStub = Files.readString(stubsRoot.resolve("micronaut/http/__init__.pyi"), StandardCharsets.UTF_8);
        String httpClientStub = Files.readString(stubsRoot.resolve("micronaut/http/client/__init__.pyi"), StandardCharsets.UTF_8);
        String injectStub = Files.readString(stubsRoot.resolve("jakarta/inject/__init__.pyi"), StandardCharsets.UTF_8);
        String settings = Files.readString(project.resolve(".vscode/settings.json"), StandardCharsets.UTF_8);

        assertTrue(editorManifest.contains("\"scope\":\"runtime\""));
        assertTrue(editorManifest.contains("\"sourceJar\""));
        String getDocstring = """
                \"\"\"
                Handles HTTP GET requests.
                :param value: The URI of the GET route
                :param produces: The produced `MediaType` values.
                \"\"\"
                ...
            """;
        assertTrue(annotationStub.contains("@overload\ndef Get(target: _T, /) -> _T:\n" + getDocstring), annotationStub);
        assertTrue(annotationStub.contains("@overload\ndef Get(value: str = ..., *, produces: str | list[str] = ...) -> _M:\n" + getDocstring));
        assertTrue(annotationStub.contains("def Get(*args: Any, **kwargs: Any) -> Callable[[_T], _T] | _T:\n" + getDocstring));
        assertTrue(annotationStub.contains("@overload\ndef Post(value: str = ..., *, consumes: str | list[str] = ...) -> _M: ..."));
        assertTrue(annotationStub.contains("def Post(*args: Any, **kwargs: Any) -> Callable[[_T], _T] | _T:"));
        assertTrue(annotationStub.contains("def Body(*args: Any, **kwargs: Any) -> Callable[[_T], _T] | _T:"));
        assertTrue(annotationStub.contains("@overload\ndef Body() -> _M: ..."));
        assertTrue(httpStub.contains("    DEFAULT_CODE: ClassVar[int]\n    \"\"\"\n    The default response status code.\n    \"\"\"\n"), httpStub);
        assertTrue(httpStub.contains("    GET = ...\n    \"\"\"\n    See https://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.3.\n    \"\"\"\n    POST = ...\n"), httpStub);
        assertTrue(httpStub.contains("class HttpResponse:"));
        assertTrue(httpStub.contains("Represents an HTTP response exposed to Python code"));
        assertTrue(httpStub.contains("def ok(body: Any) -> HttpResponse: ..."));
        assertTrue(httpClientStub.contains("from micronaut.http import HttpRequest, HttpResponse"));
        assertTrue(httpClientStub.contains("        Exchanges a request for a response."));
        assertTrue(httpClientStub.contains("def exchange(self, request: HttpRequest) -> HttpResponse:\n        \"\"\""));
        assertTrue(httpClientStub.contains("class HttpClientBuilder:"));
        assertTrue(httpClientStub.contains("@overload\n    def __init__(self) -> None: ..."));
        assertTrue(httpClientStub.contains("def __init__(self, *args: Any, **kwargs: Any) -> None:\n        \"\"\""));
        assertTrue(httpClientStub.contains("        Creates an empty builder."));
        assertTrue(httpClientStub.contains("@overload\n    def __init__(self, request: HttpRequest) -> None: ..."));
        assertTrue(httpClientStub.contains("@overload\n    def create(self) -> HttpClient: ..."));
        assertTrue(httpClientStub.contains("def create(self, *args: Any, **kwargs: Any) -> HttpClient:\n        \"\"\""));
        assertTrue(httpClientStub.contains("        Builds a client without a preset request."));
        assertTrue(httpClientStub.contains("@overload\n    def create(self, request: HttpRequest) -> HttpClient: ..."));
        assertTrue(injectStub.contains("@overload\ndef Inject(target: _T, /) -> _T:\n    \"\"\"\n    Injects a dependency from the Micronaut context."));
        assertTrue(injectStub.contains("@overload\ndef Singleton() -> _M: ..."));
        assertTrue(injectStub.contains("@overload\ndef Singleton(target: _T, /) -> _T: ..."));
        assertTrue(injectStub.contains("def Inject(*args: Any, **kwargs: Any) -> Callable[[_T], _T] | _T:\n    \"\"\""));
        assertTrue(injectStub.contains("    Injects a dependency from the Micronaut context."));
        assertTrue(settings.contains("__pyronaut__/ide-stubs"));

        // the facades re-export the Java types and alias the static methods and constants of their declaring types
        String httpFacade = Files.readString(stubsRoot.resolve("pyronaut/http/__init__.pyi"), StandardCharsets.UTF_8);
        // with the snake_case aliases core gives the annotations
        assertTrue(httpFacade.contains("from micronaut.http.annotation import Body as Body, Get as Get, Post as Post, Body as body, Get as get, Post as post\n"), httpFacade);
        assertTrue(httpFacade.contains("from micronaut.http import HttpMethod as HttpMethod, HttpRequest as HttpRequest, HttpResponse as HttpResponse\n"), httpFacade);
        assertTrue(httpFacade.contains("\nok = HttpResponse.ok\n"), httpFacade);
        assertTrue(httpFacade.contains("\nGET = HttpMethod.GET\n\"\"\"See https://www.w3.org/Protocols/rfc2616/rfc2616-sec9.html#sec9.3.\"\"\"\n"), httpFacade);
        assertTrue(httpFacade.contains("    Get (annotation, io.micronaut.http.annotation.Get): Handles HTTP GET requests.\n"), httpFacade);
        assertTrue(httpFacade.contains("    ok (function, io.micronaut.http.HttpResponse#ok)\n"), httpFacade);
        assertTrue(httpFacade.contains("    \"ok\",\n"), httpFacade);
        String contextFacade = Files.readString(stubsRoot.resolve("pyronaut/context/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(contextFacade.contains("from jakarta.inject import Inject as Inject, Singleton as Singleton, Inject as inject, Singleton as singleton\n"), contextFacade);
        String reactive = Files.readString(stubsRoot.resolve("pyronaut/reactive/__init__.pyi"));
        assertTrue(reactive.contains("from micronaut.core.async_.annotation import SingleResult as SingleResult"), reactive);
        assertTrue(Files.isRegularFile(stubsRoot.resolve("micronaut/core/async_/annotation/__init__.pyi")));
        String flux = Files.readString(stubsRoot.resolve("reactor/core/publisher/__init__.pyi"));
        assertTrue(flux.contains("def from_("), flux);
        Process parse = new ProcessBuilder("python3", "-c", """
            import ast
            from pathlib import Path
            import sys

            for name in sys.argv[1:]:
                path = Path(name)
                tree = ast.parse(path.read_text(encoding="utf-8"), filename=name)
                if path.parent.as_posix().endswith("/pyronaut/http"):
                    assert any(isinstance(node, ast.Constant) and isinstance(node.value, str)
                               and node.value.strip() == r'Path C:\\Users ends with a quote "'
                               for node in ast.walk(tree))
            """,
            stubsRoot.resolve("pyronaut/http/__init__.pyi").toString(),
            stubsRoot.resolve("pyronaut/reactive/__init__.pyi").toString(),
            stubsRoot.resolve("reactor/core/publisher/__init__.pyi").toString())
            .redirectErrorStream(true).start();
        String parseOutput = new String(parse.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, parse.waitFor(), parseOutput);
        // a facade whose first package is missing has no stub
        assertFalse(Files.exists(stubsRoot.resolve("pyronaut/http/client/__init__.pyi")));
        assertTrue(Files.exists(stubsRoot.resolve("pyronaut/__init__.pyi")));
        String index = Files.readString(stubsRoot.resolve("FACADES.md"), StandardCharsets.UTF_8);
        assertTrue(index.contains("## pyronaut.http\n"), index);
        assertTrue(index.contains("| `Get` | annotation | `io.micronaut.http.annotation.Get` | Handles HTTP GET requests. |\n"), index);
    }

    @Test
    void installCopiesPythonIdeStubsFromSharedCacheForEquivalentArtifacts() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-shared-cache");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpResponse", """
                package io.micronaut.http;

                public class HttpResponse {
                    public static HttpResponse ok() {
                        return new HttpResponse();
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path firstProject = tempDir.resolve("project-python-ide-shared-cache-a");
        Path secondProject = tempDir.resolve("project-python-ide-shared-cache-b");
        Files.createDirectories(firstProject);
        Files.createDirectories(secondProject);
        Files.writeString(firstProject.resolve("pyproject.toml"), pyproject(repository));
        Files.writeString(secondProject.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain firstCommand = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        firstCommand.projectDir = firstProject;
        assertEquals(InstallExitCode.SUCCESS.code(), firstCommand.call());

        PyronautInstallMain secondCommand = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        secondCommand.projectDir = secondProject;
        assertEquals(InstallExitCode.SUCCESS.code(), secondCommand.call());

        Path firstState = firstProject.resolve("__pyronaut__/ide-stubs").resolve(PythonIdeStubGenerator.STATE_FILE_NAME);
        Path secondState = secondProject.resolve("__pyronaut__/ide-stubs").resolve(PythonIdeStubGenerator.STATE_FILE_NAME);
        assertEquals(Files.readString(firstState), Files.readString(secondState));
        assertTrue(Files.exists(secondProject.resolve("__pyronaut__/ide-stubs/micronaut/http/__init__.pyi")));
        try (Stream<Path> cacheFiles = Files.walk(tempDir.resolve("shared-ide-stubs-cache"))) {
            assertTrue(cacheFiles.anyMatch(path -> path.getFileName().toString().equals(".generated")));
        }
    }

    @Test
    void installGeneratesPyronautTestStubsFromPackagedPythonVfs() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-pyronaut-test-vfs");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifactWithEntries(repository, "io.micronaut.pyronaut", "micronaut-pyronaut-pytest", "1.0.0", Map.of(
            "META-INF/GRAALPY-VFS/micronaut-application/src/pyronaut/__init__.py", "",
            "META-INF/GRAALPY-VFS/micronaut-application/src/pyronaut/test/__init__.py", "from .test import MicronautTest, micronaut_test_fixture\n",
            "META-INF/GRAALPY-VFS/micronaut-application/src/pyronaut/test/test.py", "class MicronautTest:\n    pass\n"
        ));

        Path project = tempDir.resolve("project-python-ide-pyronaut-test-vfs");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = ""

            [tool.pyronaut.platform]
            version = ""

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            build = ["com.example:build-dep:1.0.0"]
            test = ["io.micronaut.pyronaut:micronaut-pyronaut-pytest:1.0.0"]

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        List<String> testEntries = Files.readAllLines(
            project.resolve("__pyronaut__/resolved-test-dependencies"),
            StandardCharsets.UTF_8
        );
        assertTrue(testEntries.stream().noneMatch(entry -> entry.contains("micronaut-pyronaut-pytest")));
        String pyronautTestStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("pyronaut/test/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(pyronautTestStub.contains("class MicronautTest:"));
        assertTrue(pyronautTestStub.contains("from micronaut.context import ApplicationContext"));
        assertTrue(pyronautTestStub.contains("class ApplicationContextWrapper(ApplicationContext):"));
        assertTrue(pyronautTestStub.contains("def stop(self) -> ApplicationContextWrapper: ..."));
        assertTrue(pyronautTestStub.contains("def close(self) -> ApplicationContextWrapper: ..."));
        assertTrue(pyronautTestStub.contains("def get_bean(self, key: Any, *, name: str | None = ...) -> Any: ..."));
        assertTrue(pyronautTestStub.contains("def micronaut_test_fixture(request: Any, micronaut_test: MicronautTest | None = ...) -> ApplicationContextWrapper: ..."));
    }

    @Test
    void pyronautTestStubSpellsAnyAsTheOtherStubsDo() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-pyronaut-test-any");
        // a dependency declares a class named Any, so the stubs spell the typing fallback _typing.Any
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.base.Any", """
                package io.micronaut.http.base;

                public class Any<T> {
                    public T inherited() {
                        return null;
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifactWithEntries(repository, "io.micronaut.pyronaut", "micronaut-pyronaut-pytest", "1.0.0", Map.of(
            "META-INF/GRAALPY-VFS/micronaut-application/src/pyronaut/__init__.py", "",
            "META-INF/GRAALPY-VFS/micronaut-application/src/pyronaut/test/__init__.py", "from .test import MicronautTest, micronaut_test_fixture\n",
            "META-INF/GRAALPY-VFS/micronaut-application/src/pyronaut/test/test.py", "class MicronautTest:\n    pass\n"
        ));

        Path project = tempDir.resolve("project-python-ide-pyronaut-test-any");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = ""

            [tool.pyronaut.platform]
            version = ""

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            build = ["com.example:build-dep:1.0.0"]
            test = ["io.micronaut.pyronaut:micronaut-pyronaut-pytest:1.0.0"]

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        Path stubs = project.resolve("__pyronaut__/ide-stubs");
        String baseStub = Files.readString(stubs.resolve("micronaut/http/base/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(baseStub.contains("class Any(Generic[_Any_T]):"), baseStub);
        String pyronautTestStub = Files.readString(stubs.resolve("pyronaut/test/__init__.pyi"), StandardCharsets.UTF_8);
        assertTrue(pyronautTestStub.contains("import typing as _typing\n"), pyronautTestStub);
        assertFalse(pyronautTestStub.contains("from typing import Any"), pyronautTestStub);
        assertTrue(pyronautTestStub.contains("    context_builder: _typing.Any\n"), pyronautTestStub);
        assertTrue(pyronautTestStub.contains("def get_bean(self, key: _typing.Any, *, name: str | None = ...) -> _typing.Any: ..."), pyronautTestStub);
        assertFalse(pyronautTestStub.matches("(?s).*(?<![.\\w])Any\\b.*"), pyronautTestStub);
        assertStubsParseWherePythonIsAvailable(stubs);
    }

    @Test
    void installCopiesPackagedPythonVfsSourcesIntoIdeStubs() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-vfs-sources");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifactWithEntries(repository, "io.micronaut.pyronaut", "micronaut-pyronaut-logback", "1.0.0", Map.of(
            "META-INF/GRAALPY-VFS/micronaut-application/src/logback/__init__.py", "from .config import dictConfig\n",
            "META-INF/GRAALPY-VFS/micronaut-application/src/logback/config.py", "def dictConfig(config):\n    return config\n"
        ));

        Path project = tempDir.resolve("project-python-ide-vfs-sources");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = ""

            [tool.pyronaut.platform]
            version = ""

            [tool.pyronaut.dependencies]
            runtime = ["io.micronaut.pyronaut:micronaut-pyronaut-logback:1.0.0"]
            build = ["com.example:build-dep:1.0.0"]
            test = []

            [tool.pyronaut.test-resources]
            enabled = false
            """.formatted(repository.toUri()));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        Path stubsRoot = project.resolve("__pyronaut__/ide-stubs");
        String logbackInit = Files.readString(stubsRoot.resolve("logback/__init__.py"), StandardCharsets.UTF_8);
        String logbackConfig = Files.readString(stubsRoot.resolve("logback/config.py"), StandardCharsets.UTF_8);
        assertTrue(logbackInit.contains("from .config import dictConfig"));
        assertTrue(logbackConfig.contains("def dictConfig(config):"));
    }

    @Test
    void vscodeSettingsIncludePythonInterpreterAndSitePackagesWhenKnown() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-vscode-python");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpResponse", """
                package io.micronaut.http;

                public class HttpResponse {
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        Path pythonExecutable = tempDir.resolve("venv/bin/python");
        Path sitePackages = tempDir.resolve("venv/lib/python/site-packages");
        Files.createDirectories(pythonExecutable.getParent());
        Files.createDirectories(sitePackages);
        Files.writeString(pythonExecutable, "#!/usr/bin/env python\n", StandardCharsets.UTF_8);
        String previousExecutable = System.getProperty("pyronaut.python.executable");
        String previousSitePackages = System.getProperty("pyronaut.python.site-packages");
        try {
            System.setProperty("pyronaut.python.executable", pythonExecutable.toString());
            System.setProperty("pyronaut.python.site-packages", sitePackages.toString());

            Path project = tempDir.resolve("project-python-ide-vscode-python");
            Files.createDirectories(project);
            Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

            PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
            command.projectDir = project;

            assertEquals(InstallExitCode.SUCCESS.code(), command.call());
            String settings = Files.readString(project.resolve(".vscode/settings.json"), StandardCharsets.UTF_8);
            assertTrue(settings.contains("\"python.defaultInterpreterPath\":\"" + pythonExecutable.toAbsolutePath().normalize()));
            assertTrue(settings.contains(sitePackages.toAbsolutePath().normalize().toString()));
        } finally {
            restoreSystemProperty("pyronaut.python.executable", previousExecutable);
            restoreSystemProperty("pyronaut.python.site-packages", previousSitePackages);
        }
    }

    @Test
    void charSequenceEnumsRetainEnumTypeInMethodParameters() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-charsequence-enum");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpStatus", """
                package io.micronaut.http;

                public enum HttpStatus implements CharSequence {
                    OK,
                    NOT_FOUND;

                    @Override
                    public int length() {
                        return name().length();
                    }

                    @Override
                    public char charAt(int index) {
                        return name().charAt(index);
                    }

                    @Override
                    public CharSequence subSequence(int start, int end) {
                        return name().subSequence(start, end);
                    }
                }
                """,
            "io.micronaut.http.HttpResponse", """
                package io.micronaut.http;

                public class HttpResponse {
                    public static HttpResponse status(HttpStatus status) {
                        return new HttpResponse();
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-charsequence-enum");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("class HttpStatus(Enum):"));
        assertTrue(httpStub.contains("def status(status: HttpStatus) -> HttpResponse: ..."));
        assertFalse(httpStub.contains("def status(status: str) -> HttpResponse: ..."));
    }

    @Test
    void annotationStubsRenderValidKeywordAndAnnotationMemberTypes() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-annotation-signatures");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.annotation.Header", """
                package io.micronaut.http.annotation;

                public @interface Header {
                    String value() default "";
                    String name() default "";
                    String defaultValue() default "";
                }
                """,
            "io.micronaut.http.annotation.Headers", """
                package io.micronaut.http.annotation;

                public @interface Headers {
                    Header[] value() default {};
                }
                """,
            "io.micronaut.http.annotation.Error", """
                package io.micronaut.http.annotation;

                public @interface Error {
                    Class<?> value() default Object.class;
                    Class<?> exception() default Throwable.class;
                    boolean global() default false;
                    String status() default "";
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-annotation-signatures");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String annotationStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/annotation/__init__.pyi"),
            StandardCharsets.UTF_8
        );

        assertTrue(annotationStub.contains("@overload\ndef Header(value: str = ..., *, defaultValue: str = ..., name: str = ...) -> _M: ..."));
        // an annotation call takes the type expected of it (a marked parameter's), else the type of an applied annotation
        assertTrue(annotationStub.contains("_M = _TypeVarWithDefault(\"_M\", default=_Annotation)"));
        assertTrue(annotationStub.contains("    def __call__(self, target: _T, /) -> _T: ...\n    def __and__(self, other: object, /) -> _M: ..."));
        assertTrue(annotationStub.contains("@overload\ndef Headers(value: Callable[..., Any] | list[Callable[..., Any]] = ...) -> _M: ..."));
        assertTrue(annotationStub.contains("@overload\ndef Error(value: type[Any] = ..., *, exception: type[Any] = ..., global_: bool = ..., status: str = ...) -> _M: ..."), annotationStub);
        assertFalse(annotationStub.contains("type[Any][Any]"));
        assertFalse(annotationStub.contains(" global: "));
    }

    @Test
    void installSkipsVsCodeSettingsWhenPyrightConfigExists() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-pyright");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.annotation.Get", """
                package io.micronaut.http.annotation;

                public @interface Get {
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-pyright");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));
        Files.writeString(project.resolve("pyrightconfig.json"), "{\"extraPaths\":[\"src\"]}", StandardCharsets.UTF_8);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        assertFalse(Files.exists(project.resolve(".vscode/settings.json")));
        assertTrue(Files.exists(project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/annotation/__init__.pyi")));
    }

    @Test
    void installGeneratesPythonIdeStubsAndPyCharmModule() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-pycharm");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.annotation.Get", """
                package io.micronaut.http.annotation;

                public @interface Get {
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeCompiledArtifact(repository, "com.example", "test-dep", "1.0.0", Map.of(
            "jakarta.inject.Inject", """
                package jakarta.inject;

                public @interface Inject {
                }
                """
        ));

        Path project = tempDir.resolve("project-python-ide-pycharm");
        Files.createDirectories(project.resolve(".idea"));
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository) + """

            [tool.pyronaut.ide-stubs]
            ide = "pycharm"
            destination-dir = "__pyronaut__/custom-stubs"
            """);
        Files.writeString(project.resolve(".idea/modules.xml"), """
            <?xml version="1.0" encoding="UTF-8"?>
            <project version="4">
              <component name="ProjectModuleManager">
                <modules>
                  <module fileurl="file://$PROJECT_DIR$/.idea/existing.iml" filepath="$PROJECT_DIR$/.idea/existing.iml" />
                </modules>
              </component>
            </project>
            """, StandardCharsets.UTF_8);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        assertTrue(Files.exists(project.resolve("__pyronaut__/custom-stubs").resolve("micronaut/http/annotation/__init__.pyi")));
        assertFalse(Files.exists(project.resolve(".vscode/settings.json")));

        String modulesXml = Files.readString(project.resolve(".idea/modules.xml"), StandardCharsets.UTF_8);
        String generatedModule = Files.readString(
            project.resolve(".idea").resolve(PyCharmSettingsWriter.GENERATED_MODULE_FILE),
            StandardCharsets.UTF_8
        );
        assertTrue(modulesXml.contains("existing.iml"));
        assertTrue(modulesXml.contains(PyCharmSettingsWriter.GENERATED_MODULE_FILE));
        assertTrue(generatedModule.contains("type=\"PYTHON_MODULE\""));
        assertTrue(generatedModule.contains("file://$MODULE_DIR$/../__pyronaut__/custom-stubs"));
        assertTrue(generatedModule.contains("file://$MODULE_DIR$/.."));
    }

    @Test
    void installHonorsConfiguredIdeStubDestinationAndPackages() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-configured");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.annotation.Get", """
                package io.micronaut.http.annotation;

                public @interface Get {
                }
                """,
            "io.micronaut.context.BeanContext", """
                package io.micronaut.context;

                public class BeanContext {
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeCompiledArtifact(repository, "com.example", "test-dep", "1.0.0", Map.of(
            "jakarta.inject.Inject", """
                package jakarta.inject;

                public @interface Inject {
                }
                """
        ));

        Path project = tempDir.resolve("project-python-ide-configured");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository) + """

            [tool.pyronaut.ide-stubs]
            packages = ["io.micronaut.http.annotation"]
            destination-dir = "__pyronaut__/custom-stubs"
            """);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        assertTrue(Files.exists(project.resolve("__pyronaut__/custom-stubs").resolve("micronaut/http/annotation/__init__.pyi")));
        assertFalse(Files.exists(project.resolve("__pyronaut__/custom-stubs").resolve("micronaut/context/__init__.pyi")));
        String settings = Files.readString(project.resolve(".vscode/settings.json"), StandardCharsets.UTF_8);
        assertTrue(settings.contains("__pyronaut__/custom-stubs"));
    }

    @Test
    void sourceMetadataSuppliesParameterNamesWhenBytecodeOmitsThem() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-source-params");
        writeCompiledArtifactWithoutParameterMetadata(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpRequest", """
                package io.micronaut.http;

                public class HttpRequest {
                }
                """,
            "io.micronaut.http.client.ParameterNameClient", """
                package io.micronaut.http.client;

                import io.micronaut.http.HttpRequest;

                public class ParameterNameClient {
                    public ParameterNameClient(HttpRequest requestTemplate) {
                    }

                    public String send(HttpRequest requestTemplate, String routeName) {
                        return routeName;
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-source-params");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String httpClientStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/client/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpClientStub.contains("def __init__(self, requestTemplate: HttpRequest) -> None: ..."));
        assertTrue(httpClientStub.contains("def send(self, requestTemplate: HttpRequest, routeName: str) -> str: ..."));
        assertFalse(httpClientStub.contains("arg0"));
        assertFalse(httpClientStub.contains("arg1"));
    }

    @Test
    void sourceMetadataDocumentsTheConstructorOfAClassNamedForAKeyword() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-keyword-constructor");
        writeCompiledArtifactWithoutParameterMetadata(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.None", """
                package io.micronaut.http;

                public class None {
                    /**
                     * Creates the empty value.
                     *
                     * @param message Why it is empty
                     */
                    public None(String message) {
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-keyword-constructor");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String httpStub = Files.readString(project.resolve("__pyronaut__/ide-stubs/micronaut/http/__init__.pyi"), StandardCharsets.UTF_8);
        // the source declares the constructor as None, not as the stub's None_
        assertTrue(httpStub.contains("class None_:"), httpStub);
        assertTrue(httpStub.contains("def __init__(self, message: str) -> None"), httpStub);
        assertTrue(httpStub.contains("Creates the empty value."), httpStub);
        assertFalse(httpStub.contains("arg0"), httpStub);
    }

    @Test
    void sourceMetadataDisambiguatesSameArityOverloads() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-overload-signatures");
        writeCompiledArtifactWithoutParameterMetadata(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpRequest", """
                package io.micronaut.http;

                public class HttpRequest {
                }
                """,
            "io.micronaut.http.client.OverloadDocClient", """
                package io.micronaut.http.client;

                import io.micronaut.http.HttpRequest;

                public class OverloadDocClient {
                    /**
                     * Sends the template request.
                     */
                    public String send(HttpRequest requestTemplate) {
                        return "request";
                    }

                    /**
                     * Sends the route by name.
                     */
                    public String send(String routeName) {
                        return routeName;
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-overload-signatures");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String httpClientStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/client/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpClientStub.contains("        Sends the template request."));
        assertTrue(httpClientStub.contains("@overload\n    def send(self, requestTemplate: HttpRequest) -> str: ..."));
        assertTrue(httpClientStub.contains("@overload\n    def send(self, routeName: str) -> str: ..."));
        assertTrue(httpClientStub.contains("def send(self, *args: Any, **kwargs: Any) -> str:\n        \"\"\""));
    }

    @Test
    void sourceParameterNamesBelongToTheOverloadWithMatchingTypes() throws Exception {
        // Regression for #344: nested, generic and varargs parameter types never matched the source
        // signature, so names were borrowed from whichever same-arity overload a hash map yielded first.
        Path repository = tempDir.resolve("repo-python-ide-overload-names");
        writeCompiledArtifactWithoutParameterMetadata(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.context.env.PropertySource", """
                package io.micronaut.context.env;

                import java.util.Map;

                public class PropertySource {
                    public enum Origin { FILE, ENV }

                    public enum Convention { JAVA, ENVIRONMENT }

                    public static PropertySource of(String name, Map<String, Object> map, Convention convention, Origin origin) {
                        return new PropertySource();
                    }

                    public static PropertySource of(String name, Map<String, Object> map, Origin origin, int priority) {
                        return new PropertySource();
                    }

                    public static <T extends CharSequence> PropertySource named(T label, Origin origin) {
                        return new PropertySource();
                    }

                    public static PropertySource named(String name, int priority) {
                        return new PropertySource();
                    }

                    public static PropertySource merge(Origin origin, String... names) {
                        return new PropertySource();
                    }

                    public static PropertySource merge(Convention convention, Origin... origins) {
                        return new PropertySource();
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-overload-names");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String stub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/context/env/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(stub.contains(
            "def of(name: str, map: dict[str, Any], convention: PropertySource.Convention, origin: PropertySource.Origin) -> PropertySource: ..."),
            stub);
        assertTrue(stub.contains(
            "def of(name: str, map: dict[str, Any], origin: PropertySource.Origin, priority: int) -> PropertySource: ..."),
            stub);
        assertTrue(stub.contains("def named(label: "), stub);
        assertTrue(stub.contains("def named(name: str, priority: int) -> PropertySource: ..."), stub);
        assertTrue(stub.contains("def merge(origin: PropertySource.Origin, names: "), stub);
        assertTrue(stub.contains("def merge(convention: PropertySource.Convention, origins: "), stub);
        assertFalse(stub.contains("arg0"), stub);
    }

    @Test
    void ideStubGenerationCanBeDisabledWithoutEditingPyproject() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-disabled");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0");
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");
        Path project = tempDir.resolve("project-python-ide-disabled");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        String previous = System.getProperty(PythonEditorSupport.IDE_STUBS_ENABLED_PROPERTY);
        System.setProperty(PythonEditorSupport.IDE_STUBS_ENABLED_PROPERTY, "false");
        try {
            PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
            command.projectDir = project;

            assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        } finally {
            restoreSystemProperty(PythonEditorSupport.IDE_STUBS_ENABLED_PROPERTY, previous);
        }

        assertFalse(Files.exists(project.resolve("__pyronaut__/ide-stubs")));
    }

    @Test
    void overloadedStaticMethodsRetainVisibleImplementationDocstrings() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-overloaded-static");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpResponse", """
                package io.micronaut.http;

                public class HttpResponse {
                    /**
                     * Creates a response without a body.
                     */
                    public static HttpResponse ok() {
                        return new HttpResponse();
                    }

                    /**
                     * Creates a response with a body.
                     */
                    public static HttpResponse ok(Object body) {
                        return new HttpResponse();
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-overloaded-static");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("@overload\n    @staticmethod\n    def ok() -> HttpResponse: ..."));
        assertTrue(httpStub.contains("@overload\n    @staticmethod\n    def ok(body: Any) -> HttpResponse: ..."));
        assertTrue(httpStub.contains("@staticmethod\n    def ok(*args: Any, **kwargs: Any) -> HttpResponse:\n        \"\"\""));
        assertTrue(httpStub.contains("        Overloads for `ok`:"));
        assertTrue(httpStub.contains("        Creates a response without a body."));
        assertTrue(httpStub.contains("        Creates a response with a body."));
    }

    @Test
    void realisticHttpResponseInterfaceRetainsClassAndStaticMethodDocstrings() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-http-response-interface");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpMessage", """
                package io.micronaut.http;

                import java.util.Optional;

                public interface HttpMessage<B> {
                    /**
                     * @return The request body
                     */
                    default Optional<B> getBody() {
                        return Optional.empty();
                    }
                }
                """,
            "io.micronaut.http.MutableHttpResponse", """
                package io.micronaut.http;

                public interface MutableHttpResponse<B> extends HttpResponse<B> {
                }
                """,
            "io.micronaut.http.HttpResponseFactory", """
                package io.micronaut.http;

                public interface HttpResponseFactory {
                    HttpResponseFactory INSTANCE = null;

                    <T> MutableHttpResponse<T> ok();

                    <T> MutableHttpResponse<T> ok(T body);
                }
                """,
            "io.micronaut.http.HttpResponse", """
                package io.micronaut.http;

                import org.jspecify.annotations.Nullable;

                import java.util.Optional;

                /**
                 * <p>Common interface for HTTP response implementations.</p>
                 *
                 * @param <B> The Http body type
                 */
                public interface HttpResponse<B> extends HttpMessage<B> {
                    /**
                     * @return The response status code
                     */
                    int code();

                    /**
                     * @return The HTTP status reason phrase
                     */
                    String reason();

                    /**
                     * Return an {@link io.micronaut.http.HttpStatus#OK} response with an empty body.
                     *
                     * @param <T> The response type
                     * @return The ok response
                     */
                    static <T> MutableHttpResponse<T> ok() {
                        return HttpResponseFactory.INSTANCE.ok();
                    }

                    /**
                     * Return an {@link io.micronaut.http.HttpStatus#OK} response with a body.
                     *
                     * @param body The response body
                     * @param <T>  The body type
                     * @return The ok response
                     */
                    static <T> MutableHttpResponse<T> ok(T body) {
                        return HttpResponseFactory.INSTANCE.ok(body);
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-http-response-interface");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("class HttpResponse(HttpMessage[_HttpResponse_B], Protocol[_HttpResponse_B]):\n    \"\"\""));
        assertTrue(httpStub.contains("Common interface for HTTP response implementations."));
        assertTrue(httpStub.contains("@staticmethod\n    def ok(*args: Any, **kwargs: Any) -> MutableHttpResponse[_HttpResponse_ok_T]:\n        \"\"\""));
        assertTrue(httpStub.contains("Overloads for `ok`:"));
        assertTrue(httpStub.contains("Return an `HttpStatus.OK` response with an empty body."));
        assertTrue(httpStub.contains("Return an `HttpStatus.OK` response with a body."));
    }

    @Test
    void sourceMetadataIncludesPublicFieldsAndConstants() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-fields");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpStatus", """
                package io.micronaut.http;

                public class HttpStatus {
                    /**
                     * Successful response status.
                     */
                    public static final int OK = 200;

                    /**
                     * Human readable reason.
                     */
                    public String reason;
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-fields");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("    OK: ClassVar[int]\n    \"\"\"\n    Successful response status.\n    \"\"\"\n"), httpStub);
        assertTrue(httpStub.contains("    reason: str\n    \"\"\"\n    Human readable reason.\n    \"\"\"\n"), httpStub);
        assertFalse(httpStub.contains("# Successful response status."));
    }

    @Test
    void installSkipsMicronautInternalTypesWhenAnnotated() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-internal");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.core.annotation.Internal", """
                package io.micronaut.core.annotation;

                public @interface Internal {
                }
                """,
            "io.micronaut.http.PublicThing", """
                package io.micronaut.http;

                public class PublicThing {
                    public String value() {
                        return "ok";
                    }
                }
                """,
            "io.micronaut.http.InternalThing", """
                package io.micronaut.http;

                import io.micronaut.core.annotation.Internal;

                @Internal
                public class InternalThing {
                    public String hidden() {
                        return "hidden";
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-internal");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("class PublicThing:"));
        assertFalse(httpStub.contains("class InternalThing:"));
    }

    @Test
    void genericsUseUsefulBoundsInsteadOfFallingBackToAny() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-generics");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpRequest", """
                package io.micronaut.http;

                public class HttpRequest {
                }
                """,
            "io.micronaut.http.client.GenericClient", """
                package io.micronaut.http.client;

                import io.micronaut.http.HttpRequest;
                import java.util.List;

                public class GenericClient {
                    public <T extends HttpRequest> List<T> echoAll(List<? extends T> requests) {
                        return java.util.List.of();
                    }

                    public <T extends HttpRequest> T[] copyArray(T[] requests) {
                        return requests;
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-generics");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String clientStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/client/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(clientStub.contains("_GenericClient_echoAll_T = TypeVar(\"_GenericClient_echoAll_T\", bound=HttpRequest)"));
        assertTrue(clientStub.contains("_GenericClient_copyArray_T = TypeVar(\"_GenericClient_copyArray_T\", bound=HttpRequest)"));
        assertTrue(clientStub.contains("def echoAll(self, requests: list[_GenericClient_echoAll_T]) -> list[_GenericClient_echoAll_T]: ..."));
        assertTrue(clientStub.contains("def copyArray(self, requests: list[_GenericClient_copyArray_T]) -> list[_GenericClient_copyArray_T]: ..."));
        assertFalse(clientStub.contains("list[Any]"));
    }

    @Test
    void classGenericsArePreservedWithGenericBase() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-class-generics");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpRequest", """
                package io.micronaut.http;

                public class HttpRequest {
                }
                """,
            "io.micronaut.http.client.GenericHolder", """
                package io.micronaut.http.client;

                import io.micronaut.http.HttpRequest;
                import java.util.List;

                public class GenericHolder<T extends HttpRequest> {
                    public T current;

                    public GenericHolder(T current) {
                        this.current = current;
                    }

                    public List<T> all() {
                        return java.util.List.of();
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-class-generics");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String clientStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/client/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(clientStub.contains("_GenericHolder_T = TypeVar(\"_GenericHolder_T\", bound=HttpRequest)"));
        assertTrue(clientStub.contains("class GenericHolder(Generic[_GenericHolder_T]):"));
        assertTrue(clientStub.contains("current: _GenericHolder_T"));
        assertTrue(clientStub.contains("def __init__(self, current: _GenericHolder_T) -> None: ..."));
        assertTrue(clientStub.contains("def all(self) -> list[_GenericHolder_T]: ..."));
    }

    @Test
    void selfReferentialGenericBoundsDoNotOverflow() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-lifecycle");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.context.LifeCycle", """
                package io.micronaut.context;

                import java.io.Closeable;

                public interface LifeCycle<T extends LifeCycle<T>> extends Closeable, AutoCloseable {
                    boolean isRunning();

                    default T start() {
                        return (T) this;
                    }

                    default T stop() {
                        return (T) this;
                    }

                    @Override
                    default void close() {
                        stop();
                    }
                }
                """,
            "io.micronaut.context.Names", """
                package io.micronaut.context;

                import java.io.Closeable;
                import java.util.Iterator;

                public class Names implements Iterable<String>, Closeable, AutoCloseable {
                    public io.micronaut.$events.Signal signal;

                    @Override
                    public Iterator<String> iterator() {
                        return java.util.List.<String>of().iterator();
                    }

                    @Override
                    public void close() {
                    }
                }
                """,
            "io.micronaut.context.NameSource", """
                package io.micronaut.context;

                public interface NameSource extends Iterable<String>, java.util.Map<String, String> {
                }
                """,
            "io.micronaut.context.NameList", """
                package io.micronaut.context;

                public interface NameList extends java.util.List<String>, LifeCycle<NameList> {
                }
                """,
            "io.micronaut.context.NameCollection", """
                package io.micronaut.context;

                public interface NameCollection extends Iterable<String>, java.util.Collection<String> {
                }
                """,
            "io.micronaut.$events.Signal", """
                package io.micronaut.$events;

                public class Signal {
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-lifecycle");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String contextStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/context/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        String warningReport = Files.readString(
            project.resolve("__pyronaut__/reports/editor-stubs/stub-generation-report.txt"),
            StandardCharsets.UTF_8
        );
        assertFalse(warningReport.contains("StackOverflowError"));
        assertTrue(contextStub.contains("_LifeCycle_T = TypeVar(\"_LifeCycle_T\""));
        // Closeable and AutoCloseable are not stubbed, so neither is a base, rather than each an Any
        assertTrue(contextStub.contains("class LifeCycle(Protocol[_LifeCycle_T]):\n"), contextStub);
        // a base Python maps is kept, so iterating Names yields str, while the unstubbed ones are still left out
        assertTrue(contextStub.contains("class Names(list[str]):\n"), contextStub);
        // a protocol extends only protocols, with Protocol last: an interface's collection is the collections.abc
        // protocol, and a Map, which is none, is left out
        assertTrue(contextStub.contains("import collections.abc as _abc\n"), contextStub);
        assertTrue(contextStub.contains("class NameSource(_abc.Iterable[str], Protocol):\n"), contextStub);
        assertTrue(contextStub.contains("class NameList(_abc.Collection[str], LifeCycle[NameList], Protocol):\n"), contextStub);
        // a Collection is already an Iterable, which would otherwise precede its own subtype
        assertTrue(contextStub.contains("class NameCollection(_abc.Collection[str], Protocol):\n"), contextStub);
        // io.micronaut.$events names no Python module, so its type is neither stubbed nor imported
        assertTrue(contextStub.contains("    signal: Any\n"), contextStub);
        assertFalse(contextStub.contains("$events"), contextStub);
        assertFalse(Files.exists(project.resolve("__pyronaut__/ide-stubs/micronaut/$events")));
        assertStubsParseWherePythonIsAvailable(project.resolve("__pyronaut__/ide-stubs"));
        assertTrue(contextStub.contains("def start(self) -> _LifeCycle_T:"));
        assertTrue(contextStub.contains("def stop(self) -> _LifeCycle_T:"));
    }

    @Test
    void annotationsWithNestedEnumMembersRenderWithoutSkippingTheType() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-nested-annotation");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.test.annotation.Sql", """
                package io.micronaut.test.annotation;

                import java.lang.annotation.Documented;
                import java.lang.annotation.ElementType;
                import java.lang.annotation.Inherited;
                import java.lang.annotation.Repeatable;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                import java.lang.annotation.Target;

                @Target({ElementType.TYPE})
                @Retention(RetentionPolicy.RUNTIME)
                @Documented
                @Inherited
                @Repeatable(Sql.Sqls.class)
                public @interface Sql {
                    String[] value() default {};

                    Phase phase() default Phase.BEFORE_ALL;

                    @Target({ElementType.TYPE})
                    @Retention(RetentionPolicy.RUNTIME)
                    @Documented
                    @Inherited
                    @interface Sqls {
                        Sql[] value();
                    }

                    enum Phase {
                        BEFORE_ALL,
                        AFTER_ALL
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-nested-annotation");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String annotationStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/test/annotation/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        // An annotation carrying nested types is rendered as a callable class, because a bare `def`
        // holds no names. `@Sql` still applies, and `Sql.Phase` now resolves.
        assertTrue(annotationStub.contains("class _SqlAnnotation(Protocol):"));
        assertTrue(annotationStub.contains("\nSql: _SqlAnnotation"));
        assertTrue(annotationStub.contains("    def __call__(self, *args: Any, **kwargs: Any) -> Callable[[_T], _T] | _T: ..."));
        assertTrue(annotationStub.contains("    @overload\n    def __call__(self, target: _T, /) -> _T: ..."));

        // The nested types are reachable through it, and a nested annotation takes a receiver
        // because it is a method now.
        assertTrue(annotationStub.contains("    class Phase(Enum):\n        BEFORE_ALL = ...\n        AFTER_ALL = ..."));
        assertTrue(annotationStub.contains("    def Sqls(self, *args: Any, **kwargs: Any) -> Callable[[_T], _T] | _T: ..."));

        // A member typed by a nested enum is referenced through its enclosing type rather than by a
        // bare name that has no Java type behind it.
        assertTrue(annotationStub.contains("phase: Sql.Phase = ..."));

        // And neither nested type is advertised at module level, where the import it suggests
        // (`from micronaut.test.annotation import Phase`) does not compile.
        assertFalse(annotationStub.contains("\nclass Phase(Enum):"));
        assertFalse(annotationStub.contains("\ndef Sqls("));
    }

    @Test
    void nestedTypesSharingASimpleNameAreBothEmitted() throws Exception {
        // Two enclosing annotations in one package, each with a nested enum of the same name. Both
        // used to collapse onto a single module-level `Visibility`; collection kept the first and
        // dropped the second silently, so one of the two was missing from the stub altogether.
        Path repository = tempDir.resolve("repo-python-ide-nested-collision");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.test.collision.Introspected", """
                package io.micronaut.test.collision;

                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;

                @Retention(RetentionPolicy.RUNTIME)
                public @interface Introspected {
                    Visibility visibility() default Visibility.DEFAULT;

                    enum Visibility {
                        DEFAULT,
                        PUBLIC
                    }
                }
                """,
            "io.micronaut.test.collision.BeanProperties", """
                package io.micronaut.test.collision;

                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;

                @Retention(RetentionPolicy.RUNTIME)
                public @interface BeanProperties {
                    Visibility visibility() default Visibility.ANY;

                    enum Visibility {
                        ANY,
                        NONE
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-nested-collision");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String stub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/test/collision/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(stub.contains("class _IntrospectedAnnotation(Protocol):"));
        assertTrue(stub.contains("class _BeanPropertiesAnnotation(Protocol):"));
        // Each keeps its own members, which is what the dropped type used to cost.
        assertTrue(stub.contains("    class Visibility(Enum):\n        DEFAULT = ...\n        PUBLIC = ..."));
        assertTrue(stub.contains("    class Visibility(Enum):\n        ANY = ...\n        NONE = ..."));
        assertTrue(stub.contains("visibility: Introspected.Visibility = ..."));
        assertTrue(stub.contains("visibility: BeanProperties.Visibility = ..."));
        assertFalse(stub.contains("\nclass Visibility(Enum):"));
    }

    @Test
    void defaultExcludePatternsSkipModuleInfoTypesWithoutWarnings() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-module-info");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.data.info.MicronautDataModelModuleInfo", """
                package io.micronaut.data.info;

                public class MicronautDataModelModuleInfo {
                }
                """,
            "io.micronaut.http.HttpResponse", """
                package io.micronaut.http;

                public class HttpResponse {
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-module-info");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String warningReport = Files.readString(
            project.resolve("__pyronaut__/reports/editor-stubs/stub-generation-report.txt"),
            StandardCharsets.UTF_8
        );
        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("class HttpResponse:"));
        assertFalse(Files.exists(project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/data/info/__init__.pyi")));
        assertFalse(warningReport.contains("MicronautDataModelModuleInfo"));
    }

    @Test
    void configuredExcludePatternsSkipMatchingTypes() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-custom-excludes");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpResponse", """
                package io.micronaut.http;

                public class HttpResponse {
                }
                """,
            "io.micronaut.http.internal.HiddenClient", """
                package io.micronaut.http.internal;

                public class HiddenClient {
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-custom-excludes");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository) + """

            [tool.pyronaut.ide-stubs]
            exclude-patterns = ["*ModuleInfo", "io.micronaut.http.internal.*"]
            """);

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("class HttpResponse:"));
        assertFalse(httpStub.contains("class HiddenClient:"));
    }

    @Test
    void classFileStubGenerationDoesNotRequireKotlinLinkage() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-kotlin-linkage");
        writeCompiledArtifact(repository, "com.example", "compile-only-dep", "1.0.0", Map.of(
            "kotlinx.pyronaut.missing.Continuation", """
                package kotlinx.pyronaut.missing;

                public interface Continuation<T> {
                }
                """
        ));
        Path compileOnlyJar = repository.resolve("com/example/compile-only-dep/1.0.0/compile-only-dep-1.0.0.jar");
        writeCompiledArtifact(
            repository,
            "com.example",
            "runtime-dep",
            "1.0.0",
            Map.of(
                "io.micronaut.http.HttpResponse", """
                    package io.micronaut.http;

                    public class HttpResponse {
                    }
                    """,
                "io.micronaut.http.CoroutineBridge", """
                    package io.micronaut.http;

                    public class CoroutineBridge {
                        public kotlinx.pyronaut.missing.Continuation<?> continuation;
                    }
                    """
            ),
            true,
            List.of(compileOnlyJar)
        );
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-kotlin-linkage");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String warningReport = Files.readString(
            project.resolve("__pyronaut__/reports/editor-stubs/stub-generation-report.txt"),
            StandardCharsets.UTF_8
        );
        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("class HttpResponse:"));
        assertTrue(httpStub.contains("class CoroutineBridge:"));
        assertFalse(warningReport.contains("CoroutineBridge"));
        assertFalse(warningReport.contains("kotlinx.pyronaut.missing.Continuation"));
    }

    @Test
    void classHeadersPreserveMappedSuperclassesAndInterfaces() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-inheritance");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpRequest", """
                package io.micronaut.http;

                public class HttpRequest {
                }
                """,
            "io.micronaut.http.client.HttpOperations", """
                package io.micronaut.http.client;

                public interface HttpOperations {
                    String route();
                }
                """,
            "io.micronaut.http.client.BaseClient", """
                package io.micronaut.http.client;

                import io.micronaut.http.HttpRequest;

                public class BaseClient<T extends HttpRequest> {
                    public T request;
                }
                """,
            "io.micronaut.http.client.AdvancedClient", """
                package io.micronaut.http.client;

                import io.micronaut.http.HttpRequest;

                public class AdvancedClient extends BaseClient<HttpRequest> implements HttpOperations {
                    public String route() {
                        return "/advanced";
                    }
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-inheritance");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String clientStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/client/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(clientStub.contains("class HttpOperations(Protocol):"));
        assertTrue(clientStub.contains("class BaseClient(Generic[_BaseClient_T]):"));
        assertTrue(clientStub.contains("class AdvancedClient(BaseClient[HttpRequest], HttpOperations):"));
    }

    @Test
    void enumsRenderAsPythonEnums() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-enums");
        writeCompiledArtifact(repository, "com.example", "runtime-dep", "1.0.0", Map.of(
            "io.micronaut.http.HttpMethod", """
                package io.micronaut.http;

                /**
                 * Supported HTTP methods.
                 */
                public enum HttpMethod {
                    GET,
                    POST
                }
                """
        ));
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-enums");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());

        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("from enum import Enum"));
        assertTrue(httpStub.contains("class HttpMethod(Enum):"));
        assertTrue(httpStub.contains("Supported HTTP methods."));
        assertTrue(httpStub.contains("GET = ..."));
        assertTrue(httpStub.contains("POST = ..."));
    }

    @Test
    void stubGenerationIsBestEffortForInvalidArtifacts() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-invalid");
        writeArtifact(repository, "com.example", "runtime-dep", "1.0.0", new byte[]{1, 2, 3});
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeCompiledArtifact(repository, "com.example", "test-dep", "1.0.0", Map.of(
            "jakarta.inject.Inject", """
                package jakarta.inject;

                public @interface Inject {
                }
                """
        ));

        Path project = tempDir.resolve("project-python-ide-invalid");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        assertTrue(Files.exists(project.resolve("__pyronaut__/ide-stubs").resolve("jakarta/inject/__init__.pyi")));
        assertTrue(Files.exists(project.resolve("__pyronaut__/reports/editor-stubs/stub-generation-report.txt")));
    }

    @Test
    void stubGenerationIsBestEffortWhenTypeRenderingHitsMissingTransitiveClass() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-missing-transitive");
        writeCompiledArtifact(repository, "com.example", "compile-only-dep", "1.0.0", Map.of(
            "io.micronaut.http.MissingDependency", """
                package io.micronaut.http;

                public enum MissingDependency {
                    VALUE
                }
                """
        ));
        Path compileOnlyJar = repository.resolve("com/example/compile-only-dep/1.0.0/compile-only-dep-1.0.0.jar");
        writeCompiledArtifact(
            repository,
            "com.example",
            "runtime-dep",
            "1.0.0",
            Map.of(
                "io.micronaut.http.HttpResponse", """
                    package io.micronaut.http;

                    public class HttpResponse {
                    }
                    """,
                "io.micronaut.http.BrokenType", """
                    package io.micronaut.http;

                    public class BrokenType {
                        public MissingDependency missing;
                    }
                    """
            ),
            true,
            List.of(compileOnlyJar)
        );
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeCompiledArtifact(repository, "com.example", "test-dep", "1.0.0", Map.of(
            "jakarta.inject.Inject", """
                package jakarta.inject;

                public @interface Inject {
                }
                """
        ));

        Path project = tempDir.resolve("project-python-ide-missing-transitive");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("class HttpResponse:"));
        assertFalse(httpStub.contains("class BrokenType:"));
    }

    @Test
    void stubGenerationUsesSlf4jSupportJarFromInstallClasspath() throws Exception {
        Path repository = tempDir.resolve("repo-python-ide-slf4j-support");
        Path slf4jApiJar = currentClasspathArtifact("org.slf4j.Logger");
        writeCompiledArtifact(
            repository,
            "com.example",
            "runtime-dep",
            "1.0.0",
            Map.of(
                "io.micronaut.http.HttpResponse", """
                    package io.micronaut.http;

                    public class HttpResponse {
                    }
                    """,
                "io.micronaut.http.LoggingSupport", """
                    package io.micronaut.http;

                    public class LoggingSupport {
                        public org.slf4j.Logger logger;
                    }
                    """
            ),
            true,
            List.of(slf4jApiJar)
        );
        writeArtifact(repository, "com.example", "build-dep", "1.0.0");
        writeArtifact(repository, "com.example", "test-dep", "1.0.0");

        Path project = tempDir.resolve("project-python-ide-slf4j-support");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), pyproject(repository));

        PyronautInstallMain command = new PyronautInstallMain(PythonProject.reader(), new MavenClasspathResolver());
        command.projectDir = project;

        assertEquals(InstallExitCode.SUCCESS.code(), command.call());
        String httpStub = Files.readString(
            project.resolve("__pyronaut__/ide-stubs").resolve("micronaut/http/__init__.pyi"),
            StandardCharsets.UTF_8
        );
        assertTrue(httpStub.contains("class HttpResponse:"));
        assertTrue(httpStub.contains("class LoggingSupport:"));
        assertTrue(httpStub.contains("logger: Any"));
        Path warningReport = project.resolve("__pyronaut__/reports/editor-stubs/stub-generation-report.txt");
        if (Files.exists(warningReport)) {
            String report = Files.readString(warningReport, StandardCharsets.UTF_8);
            assertFalse(report.contains("LoggingSupport"));
            assertFalse(report.contains("org/slf4j/Logger"));
        }
    }

    private static String pyproject(Path repository) {
        return pyprojectBase(repository) + """

            [tool.pyronaut.test-resources]
            enabled = false
            """;
    }

    private static String pyprojectBase(Path repository) {
        return """
            [project]
            name = "install-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["%s"]

            [tool.pyronaut.core]
            version = ""

            [tool.pyronaut.platform]
            version = ""

            [tool.pyronaut.dependencies]
            runtime = ["com.example:runtime-dep:1.0.0"]
            build = ["com.example:build-dep:1.0.0"]
            test = ["com.example:test-dep:1.0.0"]
            """.formatted(repository.toUri());
    }

    private static Path defaultLocalRepository() {
        return Path.of(System.getProperty("maven.repo.local")).toAbsolutePath().normalize();
    }

    private static void restoreJavaHome(String previousJavaHome) {
        if (previousJavaHome == null) {
            System.clearProperty("java.home");
        } else {
            System.setProperty("java.home", previousJavaHome);
        }
    }

    private static void restoreSystemProperty(String key, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previousValue);
        }
    }

    private static Path currentClasspathArtifact(String className) throws IOException {
        try {
            Class<?> type = Class.forName(className);
            if (type.getProtectionDomain() == null
                || type.getProtectionDomain().getCodeSource() == null
                || type.getProtectionDomain().getCodeSource().getLocation() == null) {
                throw new IOException("Could not determine classpath artifact for " + className);
            }
            return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            throw new IOException("Could not determine classpath artifact for " + className, e);
        }
    }

    private static String pyprojectWithTestResources(Path repository, boolean enabled) {
        String defaultsBom = enabled
            ? "\nboms = [\"com.example:test-resources-server-defaults-bom:1.0.0\"]\n"
            : "";
        return pyprojectBase(repository) + defaultsBom + "\n" + "[tool.pyronaut.test-resources]\n"
            + "enabled = " + enabled + "\n"
            + "version = \"2.9.0\"\n";
    }

    private static void writeTestResourcesServerDefaultsBom(Path repository) throws IOException {
        List<ManagedDependency> dependencies = InstallScope.TEST_RESOURCES_SERVER.defaultDependencies().stream()
            .map(dependency -> dependency.split(":"))
            .filter(parts -> !"io.micronaut.testresources".equals(parts[0]))
            .map(parts -> new ManagedDependency(parts[0], parts[1], "1.0.0"))
            .toList();
        writeBom(repository, "com.example", "test-resources-server-defaults-bom", "1.0.0", dependencies);
        for (ManagedDependency dependency : dependencies) {
            writeArtifactRaw(repository, dependency.groupId(), dependency.artifactId(), dependency.version(), new byte[]{0});
        }
    }

    private static List<ManagedDependency> withTestResourcesServerDefaults(String version,
                                                                            List<ManagedDependency> dependencies) {
        List<ManagedDependency> result = new ArrayList<>(dependencies);
        InstallScope.TEST_RESOURCES_SERVER.defaultDependencies().stream()
            .map(dependency -> dependency.split(":"))
            .filter(parts -> !"io.micronaut.testresources".equals(parts[0]))
            .map(parts -> new ManagedDependency(parts[0], parts[1], version))
            .forEach(result::add);
        return List.copyOf(result);
    }

    private static void writeTestResourcesServerDefaultArtifacts(Path repository, String version) throws IOException {
        for (String dependency : InstallScope.TEST_RESOURCES_SERVER.defaultDependencies()) {
            String[] parts = dependency.split(":");
            if (!"io.micronaut.testresources".equals(parts[0])) {
                writeArtifactRaw(repository, parts[0], parts[1], version, new byte[]{0});
            }
        }
    }

    private static void writeArtifact(Path repository, String groupId, String artifactId, String version) throws IOException {
        writeArtifact(repository, groupId, artifactId, version, new byte[]{0});
    }

    private static void writeArtifact(Path repository, String groupId, String artifactId, String version, byte[] jarBytes) throws IOException {
        writeArtifactRaw(repository, groupId, artifactId, version, jarBytes);
        if ("io.micronaut.testresources".equals(groupId)
            && "micronaut-test-resources-server".equals(artifactId)) {
            writeArtifactRaw(repository, groupId, "micronaut-test-resources-core", version, new byte[]{0});
            writeArtifactRaw(repository, groupId, "micronaut-test-resources-control-panel", version, new byte[]{0});
        }
        ensureDefaultControlPanelArtifact(repository);
    }

    private static void writeArtifactRaw(Path repository, String groupId, String artifactId, String version, byte[] jarBytes) throws IOException {
        Path artifactDir = repository
            .resolve(groupId.replace('.', '/'))
            .resolve(artifactId)
            .resolve(version);
        Files.createDirectories(artifactDir);

        Path pomFile = artifactDir.resolve(artifactId + "-" + version + ".pom");
        Files.writeString(pomFile, """
            <project xmlns=\"http://maven.apache.org/POM/4.0.0\"
                     xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"
                     xsi:schemaLocation=\"http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd\">
              <modelVersion>4.0.0</modelVersion>
              <groupId>%s</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
            </project>
            """.formatted(groupId, artifactId, version));

        Path jarFile = artifactDir.resolve(artifactId + "-" + version + ".jar");
        Files.write(jarFile, jarBytes);
    }

    private static void ensureDefaultControlPanelArtifact(Path repository) throws IOException {
        String version = PyronautManagedVersions.micronautControlPanelVersion();
        if (version == null || version.isBlank()) {
            return;
        }
        Path jarFile = repository
            .resolve("io/micronaut/controlpanel/micronaut-control-panel-ui")
            .resolve(version)
            .resolve("micronaut-control-panel-ui-" + version + ".jar");
        if (!Files.exists(jarFile)) {
            writeArtifactRaw(
                repository,
                "io.micronaut.controlpanel",
                "micronaut-control-panel-ui",
                version,
                new byte[]{0}
            );
        }
        Path managementJarFile = repository
            .resolve("io/micronaut/controlpanel/micronaut-control-panel-management")
            .resolve(version)
            .resolve("micronaut-control-panel-management-" + version + ".jar");
        if (!Files.exists(managementJarFile)) {
            writeArtifactRaw(
                repository,
                "io.micronaut.controlpanel",
                "micronaut-control-panel-management",
                version,
                new byte[]{0}
            );
        }
    }

    private static void writeArtifactWithEntries(Path repository,
                                                 String groupId,
                                                 String artifactId,
                                                 String version,
                                                 Map<String, String> entries) throws IOException {
        Path artifactDir = repository
            .resolve(groupId.replace('.', '/'))
            .resolve(artifactId)
            .resolve(version);
        Files.createDirectories(artifactDir);

        Path pomFile = artifactDir.resolve(artifactId + "-" + version + ".pom");
        Files.writeString(pomFile, """
            <project xmlns=\"http://maven.apache.org/POM/4.0.0\"
                     xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"
                     xsi:schemaLocation=\"http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd\">
              <modelVersion>4.0.0</modelVersion>
              <groupId>%s</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
            </project>
            """.formatted(groupId, artifactId, version));

        Path jarFile = artifactDir.resolve(artifactId + "-" + version + ".jar");
        try (ZipOutputStream outputStream = new ZipOutputStream(Files.newOutputStream(jarFile))) {
            Map<String, String> ordered = new LinkedHashMap<>(entries);
            for (Map.Entry<String, String> entry : ordered.entrySet()) {
                outputStream.putNextEntry(new ZipEntry(entry.getKey()));
                outputStream.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                outputStream.closeEntry();
            }
        }
        ensureDefaultControlPanelArtifact(repository);
    }

    private static void writeArtifactWithDependencies(Path repository,
                                                      String groupId,
                                                      String artifactId,
                                                      String version,
                                                      List<DependencyCoordinate> dependencies) throws IOException {
        Path artifactDir = repository
            .resolve(groupId.replace('.', '/'))
            .resolve(artifactId)
            .resolve(version);
        Files.createDirectories(artifactDir);

        StringBuilder dependencyBlock = new StringBuilder();
        for (DependencyCoordinate dependency : dependencies) {
            dependencyBlock
                .append("    <dependency>\n")
                .append("      <groupId>").append(dependency.groupId()).append("</groupId>\n")
                .append("      <artifactId>").append(dependency.artifactId()).append("</artifactId>\n")
                .append("      <version>").append(dependency.version()).append("</version>\n")
                .append("    </dependency>\n");
        }

        Files.writeString(artifactDir.resolve(artifactId + "-" + version + ".pom"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0"
                     xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                     xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd">
              <modelVersion>4.0.0</modelVersion>
              <groupId>%s</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
              <dependencies>
            %s  </dependencies>
            </project>
            """.formatted(groupId, artifactId, version, dependencyBlock), StandardCharsets.UTF_8);

        Path jarFile = artifactDir.resolve(artifactId + "-" + version + ".jar");
        Files.write(jarFile, new byte[]{0});
        ensureDefaultControlPanelArtifact(repository);
    }

    /**
     * Writes an artifact published only as a POM, with no jar alongside it —
     * the shape used by aggregators such as {@code org.graalvm.polyglot:js},
     * whose purpose is to pull in a set of real artifacts.
     */
    private static void writePomOnlyArtifact(Path repository,
                                             String groupId,
                                             String artifactId,
                                             String version,
                                             List<DependencyCoordinate> dependencies) throws IOException {
        Path artifactDir = repository
            .resolve(groupId.replace('.', '/'))
            .resolve(artifactId)
            .resolve(version);
        Files.createDirectories(artifactDir);

        StringBuilder dependencyBlock = new StringBuilder();
        for (DependencyCoordinate dependency : dependencies) {
            dependencyBlock
                .append("    <dependency>\n")
                .append("      <groupId>").append(dependency.groupId()).append("</groupId>\n")
                .append("      <artifactId>").append(dependency.artifactId()).append("</artifactId>\n")
                .append("      <version>").append(dependency.version()).append("</version>\n")
                .append("    </dependency>\n");
        }

        Files.writeString(artifactDir.resolve(artifactId + "-" + version + ".pom"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0"
                     xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                     xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd">
              <modelVersion>4.0.0</modelVersion>
              <groupId>%s</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
              <packaging>pom</packaging>
              <dependencies>
            %s  </dependencies>
            </project>
            """.formatted(groupId, artifactId, version, dependencyBlock), StandardCharsets.UTF_8);
        ensureDefaultControlPanelArtifact(repository);
    }

    private static void writeCompiledArtifact(Path repository,
                                              String groupId,
                                              String artifactId,
                                              String version,
                                              Map<String, String> sources) throws IOException {
        writeCompiledArtifact(repository, groupId, artifactId, version, sources, true);
    }

    private static void writeCompiledArtifactWithoutParameterMetadata(Path repository,
                                                                      String groupId,
                                                                      String artifactId,
                                                                      String version,
                                                                      Map<String, String> sources) throws IOException {
        writeCompiledArtifact(repository, groupId, artifactId, version, sources, false);
    }

    private static void writeCompiledArtifact(Path repository,
                                              String groupId,
                                              String artifactId,
                                              String version,
                                              Map<String, String> sources,
                                              boolean includeParameterMetadata) throws IOException {
        writeCompiledArtifact(repository, groupId, artifactId, version, sources, includeParameterMetadata, List.of());
    }

    private static void writeCompiledArtifact(Path repository,
                                              String groupId,
                                              String artifactId,
                                              String version,
                                              Map<String, String> sources,
                                              boolean includeParameterMetadata,
                                              List<Path> compileClasspath) throws IOException {
        Path artifactDir = repository
            .resolve(groupId.replace('.', '/'))
            .resolve(artifactId)
            .resolve(version);
        Files.createDirectories(artifactDir);

        Files.writeString(artifactDir.resolve(artifactId + "-" + version + ".pom"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0"
                     xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                     xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd">
              <modelVersion>4.0.0</modelVersion>
              <groupId>%s</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
            </project>
            """.formatted(groupId, artifactId, version), StandardCharsets.UTF_8);

        Path sourceDir = Files.createTempDirectory("pyronaut-install-sources");
        Path classesDir = Files.createTempDirectory("pyronaut-install-classes");
        List<Path> sourceFiles = new ArrayList<>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            Path sourceFile = sourceDir.resolve(entry.getKey().replace('.', '/') + ".java");
            Files.createDirectories(sourceFile.getParent());
            Files.writeString(sourceFile, entry.getValue(), StandardCharsets.UTF_8);
            sourceFiles.add(sourceFile);
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IOException("No system Java compiler is available");
        }
        StringWriter compilerOutput = new StringWriter();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            List<String> compilerOptions = new ArrayList<>();
            if (includeParameterMetadata) {
                compilerOptions.add("-parameters");
            }
            if (compileClasspath != null && !compileClasspath.isEmpty()) {
                compilerOptions.add("-classpath");
                compilerOptions.add(compileClasspath.stream()
                    .map(Path::toString)
                    .reduce((left, right) -> left + java.io.File.pathSeparator + right)
                    .orElse(""));
            }
            compilerOptions.add("-d");
            compilerOptions.add(classesDir.toString());
            boolean success = compiler.getTask(
                compilerOutput,
                fileManager,
                null,
                compilerOptions,
                null,
                fileManager.getJavaFileObjectsFromFiles(sourceFiles.stream().map(Path::toFile).toList())
            ).call();
            if (!success) {
                throw new IOException("Compilation failed: " + compilerOutput);
            }
        }

        Path jarFile = artifactDir.resolve(artifactId + "-" + version + ".jar");
        try (ZipOutputStream outputStream = new ZipOutputStream(Files.newOutputStream(jarFile));
             Stream<Path> walk = Files.walk(classesDir)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String entryName = classesDir.relativize(file).toString().replace('\\', '/');
                outputStream.putNextEntry(new ZipEntry(entryName));
                outputStream.write(Files.readAllBytes(file));
                outputStream.closeEntry();
            }
        }

        Path sourceJarFile = artifactDir.resolve(artifactId + "-" + version + "-sources.jar");
        try (ZipOutputStream outputStream = new ZipOutputStream(Files.newOutputStream(sourceJarFile));
             Stream<Path> walk = Files.walk(sourceDir)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String entryName = sourceDir.relativize(file).toString().replace('\\', '/');
                outputStream.putNextEntry(new ZipEntry(entryName));
                outputStream.write(Files.readAllBytes(file));
                outputStream.closeEntry();
            }
        }
        ensureDefaultControlPanelArtifact(repository);
    }

    private static void writeBom(Path repository,
                                 String groupId,
                                 String artifactId,
                                 String version,
                                 List<ManagedDependency> managedDependencies) throws IOException {
        Path artifactDir = repository
            .resolve(groupId.replace('.', '/'))
            .resolve(artifactId)
            .resolve(version);
        Files.createDirectories(artifactDir);

        StringBuilder dependencyManagement = new StringBuilder();
        for (ManagedDependency dependency : managedDependencies) {
            dependencyManagement
                .append("      <dependency>\n")
                .append("        <groupId>").append(dependency.groupId()).append("</groupId>\n")
                .append("        <artifactId>").append(dependency.artifactId()).append("</artifactId>\n")
                .append("        <version>").append(dependency.version()).append("</version>\n")
                .append("      </dependency>\n");
        }

        Files.writeString(
            artifactDir.resolve(artifactId + "-" + version + ".pom"),
            """
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                    <dependencies>
            %s        </dependencies>
                  </dependencyManagement>
                </project>
                """.formatted(groupId, artifactId, version, dependencyManagement),
            StandardCharsets.UTF_8
        );
    }

    private record ManagedDependency(String groupId, String artifactId, String version) {
    }

    private record DependencyCoordinate(String groupId, String artifactId, String version) {
    }
}
