package io.micronaut.pyronaut.tui.commands;

import io.micronaut.pyronaut.config.model.ProjectModelReader;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.python.cli.ui.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TuiCommandBuilderTest {

    @TempDir
    Path tempDir;

    @Test
    void theDirectCommandOfTestsCarriesTheToolchainAndTheReportsBeforeTheSeparatorAndNoControlPanel() {
        Path executable = tempDir.resolve("pyronaut-dev");
        Path reports = tempDir.resolve("reports");

        List<String> command = TuiCommandBuilder.buildDirectSourceCommand(Mode.TEST, reports, executable, "/jdk", "graalvm",
            new TuiCommandBuilder.ControlPanelSettings(true, "/control-panel"),
            List.of("tests/", "--", "-k", "books"));

        assertEquals(List.of(
            executable.toString(),
            "-Djava.home=/jdk",
            "-Dpyronaut.dev.toolchain.type=graalvm",
            "-Dpyronaut.dev.direct.command=test",
            "-Dmicronaut.environments=test",
            "test",
            "tests/",
            "--report",
            reports.toAbsolutePath().normalize().toString(),
            "--",
            "-k",
            "books"), command);
    }

    @Test
    void theDirectCommandOfDevelopmentModeTurnsTheControlPanelOffAndKeepsTheEnvironmentsItIsGiven() {
        Path executable = tempDir.resolve("pyronaut-dev");

        List<String> command = TuiCommandBuilder.buildDirectSourceCommand(Mode.RUN, null, executable, " ", null,
            TuiCommandBuilder.ControlPanelSettings.disabled(),
            List.of("-Dmicronaut.environments=local"));

        assertEquals(List.of(
            executable.toString(),
            "-Dpyronaut.dev.direct.command=dev",
            "-Dmicronaut.control-panel.enabled=false",
            "-Dmicronaut.environments=local"), command);
    }

    @Test
    void aForegroundCommandRunsTheToolOrTheNativeDevelopmentExecutable() throws IOException {
        Path project = tempDir.resolve("project");
        Path tool = tempDir.resolve("tool/bin/pyronaut-install");

        assertEquals(List.of(tool.toString(), "--project-dir", project.toString()),
            TuiCommandBuilder.buildForegroundCommand(project, "install", tool, List.of("--project-dir", project.toString()), null, Set.of("install")));

        Path nativeDev = nativeExecutable("native/pyronaut-dev");
        assertEquals(List.of(nativeDev.toString(), "install", "--offline"),
            TuiCommandBuilder.buildForegroundCommand(project, "install", tool, List.of("--offline"), nativeDev, Set.of("install")));
        assertEquals(List.of(tool.toString()),
            TuiCommandBuilder.buildForegroundCommand(project, "build", tool, List.of(), nativeDev, Set.of("install")));
    }

    @Test
    void theNativeTestCommandHasTheTestClassPathWithoutWhatTheExecutableProvides() throws IOException {
        Path project = tempDir.resolve("project");
        Path testClasses = Files.createDirectories(project.resolve("__pyronaut__/test-classes"));
        Path testJar = jar("deps/micronaut-test-4.1.0.jar");
        Path runtimeJar = jar("deps/micronaut-core-5.0.0.jar");
        Path buildJar = jar("deps/tool-1.0.jar");
        Path clientJar = jar("deps/micronaut-test-resources-client-3.0.0.jar");
        manifest(project, "test", testJar, clientJar);
        manifest(project, "runtime", runtimeJar);
        manifest(project, "build", buildJar);
        Path nativeDev = nativeExecutable("tools/native/pyronaut-dev");
        // the executable says which jars it was built with
        Files.writeString(nativeDev.resolveSibling("native-provided-classpath.txt"), "# provided\nmicronaut-core-5.0.0.jar\n\n");
        TuiTestResourcesMonitor.Connection connection = new TuiTestResourcesMonitor.Connection("http://localhost:1", "token", null);

        List<String> command = TuiCommandBuilder.buildManagedTestCommand(project, tempDir.resolve("unused"), nativeDev, Set.of("test"), null,
            Optional.of(connection));

        assertEquals(List.of(
            nativeDev.toString(),
            "-Djava.class.path=" + String.join(File.pathSeparator, testJar.toString(), buildJar.toString(), testClasses.toString()),
            "-Dpyronaut.dev.test.resources.client.classpath=" + clientJar,
            "-Dmicronaut.test.resources.server.uri=http://localhost:1",
            "-Dmicronaut.test.resources.server.access.token=token",
            "test",
            "--project-dir",
            project.toString()), command);
    }

    @Test
    void withoutAListTheJarsBesideTheNativeExecutableAreProvidedByItInAnyVersion() throws IOException {
        Path project = tempDir.resolve("project");
        Path classes = Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Path testJar = jar("deps/micronaut-test-4.1.0.jar");
        Path otherJar = jar("deps/other-2.0.jar");
        manifest(project, "test", testJar, otherJar);
        Path nativeDev = nativeExecutable("dist/native/pyronaut-dev");
        Files.createDirectories(tempDir.resolve("dist/lib"));
        Files.writeString(tempDir.resolve("dist/lib/micronaut-test-4.0.0.jar"), "");
        Files.writeString(tempDir.resolve("dist/lib/README.txt"), "");

        List<String> command = TuiCommandBuilder.buildManagedTestCommand(project, tempDir.resolve("unused"), nativeDev, Set.of("test"), null,
            Optional.empty());

        // no test classes: the classes of the application are tested
        assertEquals("-Djava.class.path=" + String.join(File.pathSeparator, otherJar.toString(), classes.toString()), command.get(1));
        assertEquals(List.of("test", "--project-dir", project.toString()), command.subList(2, command.size()));
    }

    @Test
    void aListOfProvidedJarsIsFoundWhereTheBuildGeneratesIt() throws IOException {
        Path project = tempDir.resolve("project");
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Path provided = jar("deps/provided-1.0.jar");
        Path kept = jar("deps/kept-1.0.jar");
        manifest(project, "runtime", provided, kept);
        Path nativeDev = nativeExecutable("build/native/nativeCompile/pyronaut-dev");
        Path list = tempDir.resolve("build/generated/native-classpaths/native-provided-classpath.txt");
        Files.createDirectories(list.getParent());
        Files.writeString(list, "provided-1.0.jar\n");

        TuiCommandBuilder.ManagedCommand command = TuiCommandBuilder.buildManagedRunCommand(project, tempDir.resolve("unused"), nativeDev,
            Set.of("run"), null, PythonProject.reader(), line -> { }, Optional.empty());

        assertNull(command.managementServerUri());
        // nothing guards the Control Panel of a TUI launch: it is off unless the project turns it on, ahead of the rest
        assertEquals("-Dmicronaut.control-panel.enabled=false", command.command().get(1));
        assertTrue(command.command().get(2).startsWith("-Djava.class.path=" + kept + File.pathSeparator), command.command()::toString);
        assertFalse(command.command().get(2).contains(provided.toString()));
    }

    @Test
    void aNativeCommandFailsWithoutTheClassesOrTheScopesItNeeds() throws IOException {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path nativeDev = nativeExecutable("native/pyronaut-dev");

        IllegalStateException noScope = assertThrows(IllegalStateException.class, () -> TuiCommandBuilder.buildManagedTestCommand(project,
            tempDir.resolve("unused"), nativeDev, Set.of("test"), null, Optional.empty()));
        assertTrue(noScope.getMessage().startsWith("Missing test scope cache: "), noScope::getMessage);

        manifest(project, "test", jar("deps/one-1.0.jar"));
        IllegalStateException noClasses = assertThrows(IllegalStateException.class, () -> TuiCommandBuilder.buildManagedTestCommand(project,
            tempDir.resolve("unused"), nativeDev, Set.of("test"), null, Optional.empty()));
        assertTrue(noClasses.getMessage().startsWith("Missing processed classes directory: "), noClasses::getMessage);

        manifest(project, "runtime", jar("deps/two-1.0.jar"));
        IllegalStateException noRunClasses = assertThrows(IllegalStateException.class, () -> TuiCommandBuilder.buildManagedRunCommand(project,
            tempDir.resolve("unused"), nativeDev, Set.of("run"), null, PythonProject.reader(), line -> { }, Optional.empty()));
        assertTrue(noRunClasses.getMessage().startsWith("Missing processed classes directory: "), noRunClasses::getMessage);
    }

    @Test
    void theJavaTestCommandRunsTheTestMainOnTheTestClassPathAndTheJarsOfTheTool() throws IOException {
        Path project = tempDir.resolve("project");
        Path testClasses = Files.createDirectories(project.resolve("__pyronaut__/test-classes"));
        Path testJar = jar("deps/test-one.jar");
        Path runtimeJar = jar("deps/runtime-one.jar");
        manifest(project, "test", testJar);
        manifest(project, "runtime", runtimeJar);
        Path toolRoot = tempDir.resolve("pyronaut-test");
        Path executable = Files.createDirectories(toolRoot.resolve("bin")).resolve("pyronaut-test");
        Files.writeString(executable, "#!/bin/sh\n");
        Files.createDirectories(toolRoot.resolve("lib"));
        Files.writeString(toolRoot.resolve("lib/b.jar"), "");
        Files.writeString(toolRoot.resolve("lib/a.jar"), "");
        Files.writeString(toolRoot.resolve("lib/notes.txt"), "");

        List<String> command = TuiCommandBuilder.buildManagedTestCommand(project, executable, null, Set.of(), tempDir.resolve("no-jdk").toString(),
            Optional.empty());

        assertEquals("java", command.getFirst().replace(".exe", ""));
        int classpath = command.indexOf("-cp") + 1;
        assertEquals(String.join(File.pathSeparator, testJar.toString(), runtimeJar.toString(), testClasses.toString(),
            toolRoot.resolve("lib/a.jar").toString(), toolRoot.resolve("lib/b.jar").toString()), command.get(classpath));
        assertEquals(List.of("io.micronaut.pyronaut.test.PyronautTestMain", "--project-dir", project.toString()),
            command.subList(classpath + 1, command.size()));
    }

    @Test
    void theJarsOfAToolInstalledFromAWheelAreTheOnesItsClassPathListsInTheSharedLibraries() throws IOException {
        Path project = tempDir.resolve("project");
        Path classes = Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Path testJar = jar("deps/test-one.jar");
        manifest(project, "test", testJar);
        Path toolRoot = tempDir.resolve("wheel/pyronaut-test");
        Path executable = Files.createDirectories(toolRoot.resolve("bin")).resolve("pyronaut-test");
        Files.writeString(executable, "#!/bin/sh\n");
        Files.createDirectories(toolRoot.resolve("lib"));
        Path shared = Files.createDirectories(tempDir.resolve("wheel/shared/lib"));
        Files.writeString(shared.resolve("shared-1.0.jar"), "");
        Files.writeString(toolRoot.resolve("bin/pyronaut-classpath.txt"), "shared-1.0.jar\n\nmissing-1.0.jar\n");

        List<String> command = TuiCommandBuilder.buildManagedTestCommand(project, executable, null, Set.of(), null, Optional.empty());

        assertEquals(String.join(File.pathSeparator, testJar.toString(), classes.toString(), shared.resolve("shared-1.0.jar").toString()),
            command.get(command.indexOf("-cp") + 1));

        // a class path whose jars are all gone falls back to the libraries of the tool
        Files.writeString(toolRoot.resolve("bin/pyronaut-classpath.txt"), "missing-1.0.jar\n");
        Files.writeString(toolRoot.resolve("lib/tool.jar"), "");
        List<String> fallback = TuiCommandBuilder.buildManagedTestCommand(project, executable, null, Set.of(), null, Optional.empty());
        assertTrue(fallback.get(fallback.indexOf("-cp") + 1).endsWith(toolRoot.resolve("lib/tool.jar").toString()));
    }

    @Test
    void aTestToolThatIsNoJavaDistributionIsRunAsItIs() throws IOException {
        Path project = tempDir.resolve("project");
        Path executable = tempDir.resolve("elsewhere/pyronaut-test");

        assertEquals(List.of(executable.toString(), "--project-dir", project.toString()),
            TuiCommandBuilder.buildManagedTestCommand(project, executable, null, Set.of(), null, Optional.empty()));
    }

    @Test
    void theControlPanelIsOnOnlyWhenTheProjectSaysSo() throws IOException {
        ProjectModelReader reader = PythonProject.reader();
        List<String> logged = new ArrayList<>();

        assertEquals(TuiCommandBuilder.ControlPanelSettings.disabled(), TuiCommandBuilder.controlPanelSettings(null, reader, logged::add, null));

        Path project = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "panel"

            [tool.pyronaut]
            """);
        assertFalse(TuiCommandBuilder.controlPanelSettings(project, reader, logged::add, null).enabled());

        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "panel"

            [tool.pyronaut.control-panel]
            enabled = false
            """);
        assertFalse(TuiCommandBuilder.controlPanelSettings(project, reader, logged::add, null).enabled());

        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "panel"

            [tool.pyronaut.control-panel]
            enabled = true
            path = "/panel"
            """);
        assertEquals(new TuiCommandBuilder.ControlPanelSettings(true, "/panel"),
            TuiCommandBuilder.controlPanelSettings(project, reader, logged::add, null));
        assertTrue(logged.isEmpty(), logged::toString);

        Files.writeString(project.resolve("pyproject.toml"), "[project\nname = ");
        assertFalse(TuiCommandBuilder.controlPanelSettings(project, reader, logged::add, null).enabled());
        assertTrue(logged.getFirst().startsWith("[control-panel] failed reading configuration: "), logged::toString);
    }

    @Test
    void theEnvironmentTurnsTheControlPanelOnOrOffWhateverTheProjectSays() throws IOException {
        ProjectModelReader reader = PythonProject.reader();
        List<String> logged = new ArrayList<>();

        assertEquals(new TuiCommandBuilder.ControlPanelSettings(true, "/control-panel"),
            TuiCommandBuilder.controlPanelSettings(null, reader, logged::add, "true"));
        assertEquals(TuiCommandBuilder.ControlPanelSettings.disabled(), TuiCommandBuilder.controlPanelSettings(null, reader, logged::add, "false"));
        // a blank value is no value
        assertEquals(TuiCommandBuilder.ControlPanelSettings.disabled(), TuiCommandBuilder.controlPanelSettings(null, reader, logged::add, " "));

        Path project = Files.createDirectories(tempDir.resolve("environment"));
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "panel"

            [tool.pyronaut.control-panel]
            enabled = false
            path = "/panel"
            """);
        assertEquals(new TuiCommandBuilder.ControlPanelSettings(true, "/panel"),
            TuiCommandBuilder.controlPanelSettings(project, reader, logged::add, " true "));

        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "panel"

            [tool.pyronaut.control-panel]
            enabled = true
            """);
        assertFalse(TuiCommandBuilder.controlPanelSettings(project, reader, logged::add, "false").enabled());
        assertTrue(logged.isEmpty(), logged::toString);
    }

    @Test
    void theDevelopmentEnvironmentIsAddedToTheEnvironmentsAlreadyNamed() throws IOException {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        manifest(project, "runtime", jar("deps/one-1.0.jar"));
        Path toolRoot = tempDir.resolve("pyronaut-run");
        Path executable = Files.createDirectories(toolRoot.resolve("bin")).resolve("pyronaut-run");
        Files.createDirectories(toolRoot.resolve("lib"));
        // the Control Panel, which the development environment comes with, turned on by the project
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "panel"

            [tool.pyronaut.control-panel]
            enabled = true
            """);
        String previous = System.getProperty("micronaut.environments");
        System.setProperty("micronaut.environments", " local, ,dev,cloud ");
        try {
            TuiCommandBuilder.ManagedCommand command = TuiCommandBuilder.buildManagedRunCommand(project, executable, null, Set.of(), null,
                PythonProject.reader(), line -> { }, Optional.empty());

            assertTrue(command.command().contains("-Dmicronaut.environments=local,dev,cloud"), command.command()::toString);
            assertTrue(command.managementServerUri().startsWith("http://127.0.0.1:"));
        } finally {
            if (previous == null) {
                System.clearProperty("micronaut.environments");
            } else {
                System.setProperty("micronaut.environments", previous);
            }
        }
    }

    @Test
    void aRunToolWithoutLibrariesIsReported() throws IOException {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        manifest(project, "runtime", jar("deps/one-1.0.jar"));
        Path executable = tempDir.resolve("bare/bin/pyronaut-run");

        IllegalStateException missing = assertThrows(IllegalStateException.class, () -> TuiCommandBuilder.buildManagedRunCommand(project,
            executable, null, Set.of(), null, PythonProject.reader(), line -> { }, Optional.empty()));
        assertTrue(missing.getMessage().startsWith("Missing delegate library directory: "), missing::getMessage);
    }

    @Test
    void theJavaExecutableIsTheOneOfTheHomeItIsGivenWhereThereIsOne() throws IOException {
        Path home = tempDir.resolve("jdk");
        String name = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        Path java = Files.createDirectories(home.resolve("bin")).resolve(name);
        Files.writeString(java, "");
        assertTrue(java.toFile().setExecutable(true));

        assertEquals(java.toAbsolutePath().normalize().toString(), TuiCommandBuilder.resolveJavaExecutable(home.toString()));
        assertEquals(name, TuiCommandBuilder.resolveJavaExecutable(tempDir.resolve("no-jdk").toString()));
        // a java without the permission to execute it, where the file system has one, is passed over for that on PATH
        Path plainHome = tempDir.resolve("plain-jdk");
        Path plain = Files.createDirectories(plainHome.resolve("bin")).resolve(name);
        Files.writeString(plain, "");
        if (plain.toFile().setExecutable(false, false) && !Files.isExecutable(plain)) {
            assertEquals(name, TuiCommandBuilder.resolveJavaExecutable(plainHome.toString()));
        }
        // without a home of its own the JDK of JAVA_HOME or of this JVM is taken
        assertTrue(TuiCommandBuilder.resolveJavaExecutable(null).endsWith(name));
    }

    private Path nativeExecutable(String relative) throws IOException {
        Path executable = tempDir.resolve(relative);
        Files.createDirectories(executable.getParent());
        Files.writeString(executable, "#!/bin/sh\n");
        return executable;
    }

    private Path jar(String relative) throws IOException {
        Path jar = tempDir.resolve(relative).toAbsolutePath().normalize();
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "");
        return jar;
    }

    private static void manifest(Path project, String scope, Path... jars) throws IOException {
        Path manifest = project.resolve("__pyronaut__/resolved-" + scope + "-dependencies");
        Files.createDirectories(manifest.getParent());
        StringBuilder lines = new StringBuilder();
        for (Path jar : jars) {
            lines.append(jar).append('\n').append("  \n");
        }
        Files.writeString(manifest, lines.toString());
    }
}
