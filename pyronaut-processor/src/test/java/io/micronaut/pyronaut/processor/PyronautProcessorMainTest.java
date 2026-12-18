package io.micronaut.pyronaut.processor;

import io.micronaut.pyronaut.config.model.PyprojectModelReader;
import io.micronaut.pyronaut.config.model.ExternalProjectLayout;
import io.micronaut.python.compiler.PythonIncrementalMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PyronautProcessorMainTest {

    @TempDir
    Path tempDir;

    @Test
    void standardArgumentFilesPreserveNestedFilesAndWindowsValues() throws Exception {
        Path userOptions = Files.writeString(tempDir.resolve("user.args"),
            "--project-dir \"C:/app with spaces\"\n");
        Path generatedOptions = Files.writeString(tempDir.resolve("process.args"),
            "\"@" + userOptions.toString().replace("\\", "\\\\") + "\"\n"
                + "\"--classpath\"\n\"dependency with spaces.jar\"\n"
                + "\"--option\"\n\"C:\\\\app #1\\\\\\\"quoted\\\"\\\\\"\n"
                + "\"--option\"\n\"\"\n"
                + "\"--option\"\n\"@@literal\"\n"
                + "\"--option\"\n\"line\\nbreak\\rvalue\"\n"
                + "\"--option\"\n\"café\"\n");
        PyronautProcessorMain command = new PyronautProcessorMain();

        new CommandLine(command).parseArgs("@" + generatedOptions);

        assertEquals(Path.of("C:/app with spaces"), command.projectDir);
        assertEquals(List.of(Path.of("dependency with spaces.jar")), command.classpath);
        assertEquals(List.of("C:\\app #1\\\"quoted\"\\", "", "@literal", "line\nbreak\rvalue", "café"), command.options);
    }

    @Test
    void usesCachedDefaultPaths() throws Exception {
        Path project = tempDir.resolve("project");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("tests"));
        Files.writeString(project.resolve("tests").resolve("sample_test.py"), "def test_example():\n    assert True\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-test-dependencies"), List.of("/tmp/test-a.jar"), StandardCharsets.UTF_8);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());

        PyronautCompilerExecutor.CompileRequest mainRequest = executor.requests.get(0);
        assertEquals(project.resolve("src").toAbsolutePath().normalize(), mainRequest.pythonSrc());
        assertEquals(project.resolve("src-java").toAbsolutePath().normalize(), mainRequest.javaSrc());
        assertEquals(project.resolve("__pyronaut__/classes").toAbsolutePath().normalize(), mainRequest.targetDir());
        assertEquals(Path.of("/tmp/build-a.jar"), mainRequest.annotationProcessorPath().getFirst());
        assertEquals(Path.of("/tmp/runtime-a.jar"), mainRequest.classpath().getFirst());
        assertTrue(mainRequest.compilePythonBytecode());
        assertFalse(mainRequest.incremental());
        assertEquals(PythonIncrementalMode.CONSERVATIVE, mainRequest.pythonIncrementalMode());
        assertEquals(
            project.resolve("__pyronaut__/incremental/main").toAbsolutePath().normalize(),
            mainRequest.incrementalCacheDirectory()
        );

        PyronautCompilerExecutor.CompileRequest testRequest = executor.requests.get(1);
        assertEquals("python", testRequest.pythonSrc().getFileName().toString());
        assertEquals("java", testRequest.javaSrc().getFileName().toString());
        assertEquals(testRequest.pythonSrc().getParent(), testRequest.javaSrc().getParent());
        assertEquals(
            project.resolve("__pyronaut__/test-merged-sources").toAbsolutePath().normalize(),
            testRequest.pythonSrc().getParent()
        );
        assertEquals(project.resolve("__pyronaut__/test-classes").toAbsolutePath().normalize(), testRequest.targetDir());
        assertEquals(Path.of("/tmp/build-a.jar"), testRequest.annotationProcessorPath().getFirst());
        assertEquals(Path.of("/tmp/test-a.jar"), testRequest.classpath().getFirst());
        assertFalse(testRequest.classpath().contains(project.resolve("__pyronaut__/classes").toAbsolutePath().normalize()));
        assertFalse(testRequest.incremental());
        assertEquals(PythonIncrementalMode.CONSERVATIVE, testRequest.pythonIncrementalMode());
        assertEquals(
            project.resolve("__pyronaut__/incremental/test").toAbsolutePath().normalize(),
            testRequest.incrementalCacheDirectory()
        );

        Files.delete(project.resolve("__pyronaut__/processor-main.sha256"));
        Files.delete(project.resolve("__pyronaut__/processor-test.sha256"));
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(testRequest.pythonSrc(), executor.requests.get(3).pythonSrc());
        assertEquals(testRequest.javaSrc(), executor.requests.get(3).javaSrc());
    }

    @Test
    void filtersNativeProvidedProcessorArtifacts() {
        String previous = System.getProperty("pyronaut.dev.native.provided.artifacts");
        try {
            System.setProperty(
                "pyronaut.dev.native.provided.artifacts",
                "io.micronaut.openapi:micronaut-openapi,io.micronaut.openapi:micronaut-openapi-common"
            );
            List<Path> filtered = PyronautProcessorMain.filterNativeProvidedArtifacts(List.of(
                Path.of("/tmp/micronaut-openapi-7.0.0.jar"),
                Path.of("/tmp/micronaut-openapi-common-7.0.0.jar"),
                Path.of("/tmp/custom-processor-1.0.jar")
            ));
            assertEquals(List.of(Path.of("/tmp/custom-processor-1.0.jar")), filtered);
        } finally {
            if (previous == null) {
                System.clearProperty("pyronaut.dev.native.provided.artifacts");
            } else {
                System.setProperty("pyronaut.dev.native.provided.artifacts", previous);
            }
        }
    }

    @Test
    void resolvesTypeCheckingAndStaticCompilationFromConfigurationAndFlags() throws Exception {
        Path project = tempDir.resolve("project-static");
        prepareCachedProject(project);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        CapturingExecutor defaultExecutor = new CapturingExecutor();
        PyronautProcessorMain defaults = new PyronautProcessorMain(new PyprojectModelReader(), defaultExecutor);
        defaults.projectDir = project;
        defaults.pass = "main";
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), defaults.call());
        List<String> defaultOptions = defaultExecutor.requests.getFirst().options();
        assertTrue(defaultOptions.stream().noneMatch(option -> option.startsWith("-Amicronaut.python.")), defaultOptions.toString());

        Files.writeString(
            project.resolve("pyproject.toml"),
            minimalPyproject()
                + "\n[tool.pyronaut.processor.type-check]\n"
                + "mode = \"warn\"\n"
                + "\n[tool.pyronaut.processor.static-compilation]\n"
                + "mode = \"annotated\"\n"
                + "strict = true\n"
        );
        Files.deleteIfExists(project.resolve("__pyronaut__/processor-main.sha256"));
        CapturingExecutor configuredExecutor = new CapturingExecutor();
        PyronautProcessorMain configured = new PyronautProcessorMain(new PyprojectModelReader(), configuredExecutor);
        configured.projectDir = project;
        configured.pass = "all";
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), configured.call());
        List<String> mainOptions = configuredExecutor.requests.getFirst().options();
        assertTrue(mainOptions.contains("-Amicronaut.python.typecheck=warn"), mainOptions.toString());
        assertTrue(mainOptions.contains("-Amicronaut.python.compile.static=annotated"), mainOptions.toString());
        assertTrue(mainOptions.contains("-Amicronaut.python.compile.static.strict=true"), mainOptions.toString());
        String expectedReport = project.resolve("__pyronaut__/reports/static-compilation/main").toAbsolutePath().normalize().toString();
        assertTrue(mainOptions.contains("-Amicronaut.python.compile.static.report=" + expectedReport), mainOptions.toString());
        if (configuredExecutor.requests.size() > 1) {
            List<String> testOptions = configuredExecutor.requests.get(1).options();
            String expectedTestReport = project.resolve("__pyronaut__/reports/static-compilation/test").toAbsolutePath().normalize().toString();
            assertTrue(testOptions.contains("-Amicronaut.python.compile.static.report=" + expectedTestReport), testOptions.toString());
        }

        Files.deleteIfExists(project.resolve("__pyronaut__/processor-main.sha256"));
        CapturingExecutor overriddenExecutor = new CapturingExecutor();
        PyronautProcessorMain overridden = new PyronautProcessorMain(new PyprojectModelReader(), overriddenExecutor);
        int exitCode = new CommandLine(overridden).execute(
            "--project-dir", project.toString(),
            "--pass", "main",
            "--progress", "off",
            "--no-type-check",
            "--compile-static=all",
            "--compile-static-report", "reports/static"
        );
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), exitCode);
        List<String> overriddenOptions = overriddenExecutor.requests.getFirst().options();
        assertTrue(overriddenOptions.stream().noneMatch(option -> option.startsWith("-Amicronaut.python.typecheck=")), overriddenOptions.toString());
        assertTrue(overriddenOptions.contains("-Amicronaut.python.compile.static=all"), overriddenOptions.toString());
        assertTrue(overriddenOptions.contains("-Amicronaut.python.compile.static.report=" + project.resolve("reports/static/main").toAbsolutePath().normalize()), overriddenOptions.toString());

        Files.deleteIfExists(project.resolve("__pyronaut__/processor-main.sha256"));
        CapturingExecutor bareExecutor = new CapturingExecutor();
        PyronautProcessorMain bare = new PyronautProcessorMain(new PyprojectModelReader(), bareExecutor);
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), new CommandLine(bare).execute(
            "--project-dir", project.toString(), "--pass", "main", "--progress", "off", "--type-check", "--no-compile-static"
        ));
        List<String> bareOptions = bareExecutor.requests.getFirst().options();
        assertTrue(bareOptions.contains("-Amicronaut.python.typecheck=warn"), bareOptions.toString());
        assertTrue(bareOptions.stream().noneMatch(option -> option.startsWith("-Amicronaut.python.compile.static")), bareOptions.toString());

        PyronautProcessorMain contradictory = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        assertEquals(PyronautProcessorExitCode.USAGE_ERROR.code(), new CommandLine(contradictory).execute(
            "--project-dir", project.toString(), "--pass", "main", "--progress", "off", "--type-check=error", "--no-type-check"
        ));
    }

    @Test
    void refusesContradictingFlagsAndUnknownModesOfTheSettings() {
        Path root = tempDir.resolve("project-settings");
        PyronautProcessorMain typeCheck = new PyronautProcessorMain();
        typeCheck.typeCheck = "warn";
        typeCheck.noTypeCheck = true;
        assertEquals("--type-check and --no-type-check cannot both be given",
            assertThrows(IllegalArgumentException.class, () -> typeCheck.resolveSettings(root, null, null)).getMessage());

        PyronautProcessorMain compileStatic = new PyronautProcessorMain();
        compileStatic.typeCheck = "unknown";
        compileStatic.compileStatic = "all";
        compileStatic.noCompileStatic = true;
        assertEquals("--compile-static and --no-compile-static cannot both be given",
            assertThrows(IllegalArgumentException.class, () -> compileStatic.resolveSettings(root, null, null)).getMessage(),
            "contradicting flags are reported before an unknown mode");

        PyronautProcessorMain unknownTypeCheck = new PyronautProcessorMain();
        unknownTypeCheck.typeCheck = "strict";
        assertEquals("Unknown --type-check mode [strict]; expected off, warn or error",
            assertThrows(IllegalArgumentException.class, () -> unknownTypeCheck.resolveSettings(root, null, null)).getMessage());

        PyronautProcessorMain unknownStatic = new PyronautProcessorMain();
        unknownStatic.compileStatic = "some";
        assertEquals("Unknown --compile-static mode [some]; expected off, annotated or all",
            assertThrows(IllegalArgumentException.class, () -> unknownStatic.resolveSettings(root, null, null)).getMessage());
    }

    @Test
    void tellsASettingSwitchedOffFromOneLeftUnset() {
        Path root = tempDir.resolve("project-switched-off");
        PyronautProcessorMain unset = new PyronautProcessorMain();
        ProcessorOptions.ProcessorSettings none = unset.resolveSettings(root, null, null);
        assertFalse(none.typeCheckSwitchedOff());
        assertFalse(none.staticCompilationSwitchedOff());

        PyronautProcessorMain negated = new PyronautProcessorMain();
        negated.noTypeCheck = true;
        negated.compileStatic = "off";
        ProcessorOptions.ProcessorSettings off = negated.resolveSettings(root, null, null);
        assertTrue(off.typeCheckSwitchedOff());
        assertTrue(off.staticCompilationSwitchedOff());
    }

    @Test
    void keepsTheStaticCompilationReportOfAnExternalProjectWithItsOtherOutputs() {
        Path root = tempDir.resolve("project-report").toAbsolutePath().normalize();
        ExternalProjectLayout layout = new ExternalProjectLayout(null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), false, List.of());
        PyronautProcessorMain main = new PyronautProcessorMain();

        Path external = main.resolveSettings(root, layout, null).staticCompilationReport();
        assertEquals(ExternalProjectLayout.outputDirectory(root).resolve("reports/static-compilation"), external);

        main.compileStaticReport = " ";
        assertEquals(external, main.resolveSettings(root, layout, null).staticCompilationReport(), "a blank directory names none");

        main.compileStaticReport = "elsewhere";
        assertEquals(root.resolve("elsewhere"), main.resolveSettings(root, layout, null).staticCompilationReport());
    }

    @Test
    void enablesIncrementalCompilationFromConfigurationAndAllowsCliOverride() throws Exception {
        Path project = tempDir.resolve("project-incremental");
        prepareCachedProject(project);
        Files.writeString(
            project.resolve("pyproject.toml"),
            minimalPyproject()
                + "\n[tool.pyronaut.processor]\n"
                + "incremental = true\n"
                + "python-incremental-mode = \"optimistic\"\n"
        );

        CapturingExecutor configuredExecutor = new CapturingExecutor();
        PyronautProcessorMain configured = new PyronautProcessorMain(
            new PyprojectModelReader(),
            configuredExecutor
        );
        configured.projectDir = project;
        configured.pass = "main";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), configured.call());
        assertTrue(configuredExecutor.requests.getFirst().incremental());
        assertEquals(
            PythonIncrementalMode.OPTIMISTIC,
            configuredExecutor.requests.getFirst().pythonIncrementalMode()
        );

        Files.deleteIfExists(project.resolve("__pyronaut__/processor-main.sha256"));
        CapturingExecutor overriddenExecutor = new CapturingExecutor();
        PyronautProcessorMain overridden = new PyronautProcessorMain(
            new PyprojectModelReader(),
            overriddenExecutor
        );
        int exitCode = new CommandLine(overridden).execute(
            "--project-dir", project.toString(),
            "--pass", "main",
            "--progress", "off",
            "--no-incremental"
        );

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), exitCode);
        assertFalse(overriddenExecutor.requests.getFirst().incremental());

        Files.writeString(
            project.resolve("pyproject.toml"),
            minimalPyproject() + "\n[tool.pyronaut.processor]\nincremental = false\n"
        );
        CapturingExecutor enabledExecutor = new CapturingExecutor();
        PyronautProcessorMain enabled = new PyronautProcessorMain(
            new PyprojectModelReader(),
            enabledExecutor
        );
        exitCode = new CommandLine(enabled).execute(
            "--project-dir", project.toString(),
            "--pass", "main",
            "--progress", "off",
            "--incremental"
        );

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), exitCode);
        assertTrue(enabledExecutor.requests.getFirst().incremental());
    }

    @Test
    void noDaemonCliOptionOverridesProjectConfiguration() throws Exception {
        Path project = tempDir.resolve("project-daemon-override");
        prepareCachedProject(project);
        Files.writeString(
            project.resolve("pyproject.toml"),
            minimalPyproject() + "\n[tool.pyronaut.processor]\ndaemon = true\n"
        );
        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(
            new PyprojectModelReader(),
            executor
        );

        int exitCode = new CommandLine(command).execute(
            "--project-dir", project.toString(),
            "--pass", "main",
            "--progress", "off",
            "--no-daemon"
        );

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), exitCode);
        assertEquals(1, executor.requests.size());
    }

    @Test
    void enablesPythonBytecodeFromProjectConfiguration() throws Exception {
        Path project = tempDir.resolve("project-bytecode");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("src/sample.py"), "answer = 42\n");
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject() + "\n[tool.pyronaut.build.python-bytecode]\nenabled = true\n");
        Files.write(project.resolve("__pyronaut__/resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__/resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__/resolved-test-dependencies"), List.of("/tmp/test-a.jar"), StandardCharsets.UTF_8);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertTrue(executor.requests.getFirst().compilePythonBytecode());
        assertTrue(executor.requests.get(1).compilePythonBytecode());
    }

    @Test
    void mirrorsProcessedRuntimeTestSourcesForPytest() throws Exception {
        Path project = tempDir.resolve("project-runtime-test-sources");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("tests"));
        Files.writeString(project.resolve("tests").resolve("sample_test.py"), "def test_example():\n    assert True\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-test-dependencies"), List.of("/tmp/test-a.jar"), StandardCharsets.UTF_8);

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), request -> {
            try {
                Path outputFile = request.targetDir()
                    .resolve("META-INF/GRAALPY-VFS/micronaut-application/src/sample_test.py");
                Files.createDirectories(outputFile.getParent());
                Files.writeString(outputFile, "TRANSFORMED = True\n", StandardCharsets.UTF_8);
                Files.setLastModifiedTime(outputFile, java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L));
                Path bytecode = outputFile.resolveSibling("__pycache__/sample_test.graalpy253-313.pyc");
                Files.createDirectories(bytecode.getParent());
                Files.write(bytecode, new byte[]{1, 2, 3});
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        Path mirrored = project.resolve("__pyronaut__/test-sources/sample_test.py");
        Path processed = project.resolve("__pyronaut__/test-classes/META-INF/GRAALPY-VFS/micronaut-application/src/sample_test.py");
        assertTrue(Files.isRegularFile(mirrored));
        assertEquals("TRANSFORMED = True\n", Files.readString(mirrored));
        assertEquals(Files.getLastModifiedTime(processed), Files.getLastModifiedTime(mirrored));
        assertTrue(Files.isRegularFile(mirrored.resolveSibling("__pycache__/sample_test.graalpy253-313.pyc")));
    }

    @Test
    void failsWhenBuildCacheMissing() throws Exception {
        Path project = tempDir.resolve("project-missing-cache");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        command.projectDir = project;

        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        try {
            assertEquals(PyronautProcessorExitCode.PRECONDITION_FAILED.code(), command.call());
        } finally {
            System.setErr(originalErr);
        }

        // Name the command users run, not the internal pyronaut-install tool.
        assertTrue(stderr.toString(StandardCharsets.UTF_8).contains("Missing build scope cache. Run pyronaut install first"));
    }

    @Test
    void allowsExplicitClasspathOverrides() throws Exception {
        Path project = tempDir.resolve("project-overrides");
        Files.createDirectories(project);
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("tests"));
        Files.writeString(project.resolve("tests").resolve("sample_test.py"), "def test_example():\n    assert True\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.annotationProcessorPath = List.of(Path.of("/tmp/processor-override.jar"));
        command.classpath = List.of(Path.of("/tmp/runtime-override.jar"));
        command.testClasspath = List.of(Path.of("/tmp/test-override.jar"));
        command.options = List.of("-parameters");

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());
        PyronautCompilerExecutor.CompileRequest mainRequest = executor.requests.get(0);
        assertEquals(Path.of("/tmp/processor-override.jar"), mainRequest.annotationProcessorPath().getFirst());
        assertEquals(Path.of("/tmp/runtime-override.jar"), mainRequest.classpath().getFirst());
        assertEquals(List.of("-parameters"), mainRequest.options());

        PyronautCompilerExecutor.CompileRequest testRequest = executor.requests.get(1);
        assertEquals(Path.of("/tmp/processor-override.jar"), testRequest.annotationProcessorPath().getFirst());
        assertEquals(Path.of("/tmp/test-override.jar"), testRequest.classpath().getFirst());
        assertFalse(testRequest.classpath().contains(project.resolve("__pyronaut__/classes").toAbsolutePath().normalize()));
        // The test pass also names the pytest of the active virtual environment, when it has one
        assertEquals(List.of("-parameters"), testRequest.options().stream()
            .filter(option -> !option.startsWith("-A" + ProcessorOptions.PYTEST_PATH + "="))
            .toList());
    }

    @Test
    void mainPassOnlyProcessesMainSourcesAndDoesNotRequireTestCache() throws Exception {
        Path project = tempDir.resolve("project-main-pass");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("tests"));
        Files.writeString(project.resolve("src").resolve("sample.py"), "VALUE = 42\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("tests").resolve("sample_test.py"), "def test_example():\n    assert True\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.pass = "main";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(1, executor.requests.size());
        assertEquals(project.resolve("__pyronaut__/classes").toAbsolutePath().normalize(), executor.requests.getFirst().targetDir());
    }

    @Test
    void processingWritesTheOutputsUnderTheLockOfTheDevelopmentRuntime() throws Exception {
        Path project = tempDir.resolve("project-locked");
        setupProjectWithSourcesAndCaches(project);
        Path lockFile = project.resolve("__pyronaut__/classes.micronaut-dev.lock").toAbsolutePath().normalize();
        List<Boolean> heldWhileCompiling = new ArrayList<>();
        PyronautCompilerExecutor executor = request -> {
            // pyronaut dev or pyronaut test -t, compiling into the same classes, waits for the file lock
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
                Files.createDirectories(request.targetDir());
                channel.tryLock().close();
                heldWhileCompiling.add(false);
            } catch (OverlappingFileLockException e) {
                heldWhileCompiling.add(true);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());

        assertEquals(List.of(true, true), heldWhileCompiling);
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE); FileLock released = channel.tryLock()) {
            assertNotNull(released);
        }
    }

    @Test
    void processingIntoAnotherTargetDirectoryAlsoTakesTheLockOfTheProjectsProcessedClasses() throws Exception {
        Path project = tempDir.resolve("project-locked-target");
        setupProjectWithSourcesAndCaches(project);
        List<Path> lockFiles = List.of(
            project.resolve("__pyronaut__/classes.micronaut-dev.lock").toAbsolutePath().normalize(),
            project.resolve("out/classes.micronaut-dev.lock").toAbsolutePath().normalize());
        List<Boolean> heldWhileCompiling = new ArrayList<>();
        PyronautCompilerExecutor executor = request -> {
            try {
                Files.createDirectories(request.targetDir());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            for (Path lockFile : lockFiles) {
                try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
                    channel.tryLock().close();
                    heldWhileCompiling.add(false);
                } catch (OverlappingFileLockException e) {
                    heldWhileCompiling.add(true);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.targetDir = Path.of("out/classes");
        command.pass = "main";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());

        assertEquals(List.of(true, true), heldWhileCompiling);
        for (Path lockFile : lockFiles) {
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE); FileLock released = channel.tryLock()) {
                assertNotNull(released);
            }
        }
    }

    @Test
    void processingAnExternalBuildTakesNoLock() throws Exception {
        Path project = externalProject("external-unlocked");

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        try (Stream<Path> files = Files.walk(project)) {
            assertTrue(files.noneMatch(file -> file.getFileName().toString().endsWith(".micronaut-dev.lock")));
        }
    }

    @Test
    void testPassOnlyProcessesTestSourcesAndDoesNotRequireRuntimeCache() throws Exception {
        Path project = tempDir.resolve("project-test-pass");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("tests"));
        Files.writeString(project.resolve("src").resolve("sample.py"), "VALUE = 42\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("tests").resolve("sample_test.py"), "def test_example():\n    assert True\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-test-dependencies"), List.of("/tmp/test-a.jar"), StandardCharsets.UTF_8);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.pass = "test";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(1, executor.requests.size());
        assertEquals(project.resolve("__pyronaut__/test-classes").toAbsolutePath().normalize(), executor.requests.getFirst().targetDir());
        assertEquals(Path.of("/tmp/test-a.jar"), executor.requests.getFirst().classpath().getFirst());
    }

    @Test
    void invalidPassReturnsUsageError() throws Exception {
        Path project = tempDir.resolve("project-invalid-pass");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        command.projectDir = project;
        command.pass = "everything";

        assertEquals(PyronautProcessorExitCode.USAGE_ERROR.code(), command.call());
    }

    @Test
    void failsWhenTestCacheMissing() throws Exception {
        Path project = tempDir.resolve("project-missing-test-cache");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.PRECONDITION_FAILED.code(), command.call());
    }

    @Test
    void compilesMergedSourcesIntoTestTargetWhenNoDedicatedTestSourcesExist() throws Exception {
        Path project = tempDir.resolve("project-without-tests");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("src").resolve("sample.py"), "VALUE = 42\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-test-dependencies"), List.of("/tmp/test-a.jar"), StandardCharsets.UTF_8);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());
        PyronautCompilerExecutor.CompileRequest testRequest = executor.requests.get(1);
        assertEquals("python", testRequest.pythonSrc().getFileName().toString());
        assertEquals("java", testRequest.javaSrc().getFileName().toString());
        assertEquals(testRequest.pythonSrc().getParent(), testRequest.javaSrc().getParent());
        assertEquals(project.resolve("__pyronaut__/test-classes").toAbsolutePath().normalize(), testRequest.targetDir());
    }

    @Test
    void missingPyprojectReturnsConfigErrorWithoutVerboseHint() throws Exception {
        Path project = tempDir.resolve("project-missing-pyproject");
        Files.createDirectories(project);

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        command.projectDir = project;

        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        try {
            assertEquals(PyronautProcessorExitCode.CONFIG_ERROR.code(), command.call());
        } finally {
            System.setErr(originalErr);
        }

        String output = stderr.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Missing required file 'pyproject.toml'"));
        assertFalse(output.contains("Processing failed"));
        assertFalse(output.contains("Re-run with --verbose"));
    }

    @Test
    void runtimeFailureIncludesVerboseHintWithoutStacktrace() throws Exception {
        Path project = tempDir.resolve("project-runtime-failure");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());

        PyronautProcessorMain command = new PyronautProcessorMain(
            new PyprojectModelReader(),
            new FailingExecutor(new RuntimeException("boom"))
        );
        command.projectDir = project;
        command.annotationProcessorPath = List.of(Path.of("/tmp/processor-override.jar"));
        command.classpath = List.of(Path.of("/tmp/runtime-override.jar"));
        command.testClasspath = List.of(Path.of("/tmp/test-override.jar"));

        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        try {
            assertEquals(PyronautProcessorExitCode.PROCESSING_ERROR.code(), command.call());
        } finally {
            System.setErr(originalErr);
        }

        String output = stderr.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Processing failed: boom"));
        assertTrue(output.contains("Re-run with --verbose for full diagnostics."));
        assertFalse(output.contains("java.lang.RuntimeException: boom"));
        assertFalse(output.contains("\tat "));
    }

    @Test
    void verboseRuntimeFailurePrintsStacktrace() throws Exception {
        Path project = tempDir.resolve("project-verbose-runtime-failure");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());

        PyronautProcessorMain command = new PyronautProcessorMain(
            new PyprojectModelReader(),
            new FailingExecutor(new RuntimeException("boom"))
        );
        command.projectDir = project;
        command.verbose = true;
        command.annotationProcessorPath = List.of(Path.of("/tmp/processor-override.jar"));
        command.classpath = List.of(Path.of("/tmp/runtime-override.jar"));
        command.testClasspath = List.of(Path.of("/tmp/test-override.jar"));

        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        try {
            assertEquals(PyronautProcessorExitCode.PROCESSING_ERROR.code(), command.call());
        } finally {
            System.setErr(originalErr);
        }

        String output = stderr.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Processing failed: boom"));
        assertTrue(output.contains("java.lang.RuntimeException: boom"));
        assertTrue(output.contains("\tat "));
        assertFalse(output.contains("Re-run with --verbose for full diagnostics."));
    }

    @Test
    void skipsCompilationOnCacheHitForUnchangedSources() throws Exception {
        Path project = tempDir.resolve("project-cache-hit");
        setupProjectWithSourcesAndCaches(project);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());
        assertTrue(Files.exists(project.resolve("__pyronaut__").resolve(ProcessorSourceCache.MAIN_HASH_FILE)));
        assertTrue(Files.exists(project.resolve("__pyronaut__").resolve(ProcessorSourceCache.TEST_HASH_FILE)));

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());
    }

    @Test
    void aBuildThatFindsTheSourcesUnchangedRendersAMissingStaticCompilationReportPageAgain() throws Exception {
        Path project = tempDir.resolve("project-static-report-cache-hit");
        setupProjectWithSourcesAndCaches(project);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject()
            + "\n[tool.pyronaut.processor.static-compilation]\nmode = \"all\"\n");
        DecisionsExecutor executor = new DecisionsExecutor(DECISIONS);
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());
        Path main = project.resolve("__pyronaut__/reports/static-compilation/main/index.html");
        Path test = project.resolve("__pyronaut__/reports/static-compilation/test/index.html");
        assertTrue(Files.isRegularFile(main));
        assertTrue(Files.isRegularFile(test));

        // the pages were deleted, or their first write failed
        Files.delete(main);
        Files.delete(test);
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size(), "the sources are unchanged");
        assertTrue(Files.readString(main).contains("OwnerService.total"));
        assertTrue(Files.readString(test).contains("OwnerService.total"));
    }

    @Test
    void aPassWithoutSourcesClearsTheStaticCompilationReportOfAnEarlierCompilation() throws Exception {
        aPassWithoutSourcesClearsTheStaticCompilationReport("project-static-report-no-sources", false);
    }

    @Test
    void aPassWithoutSourcesClearsTheStaticCompilationReportAfterStaticCompilationIsSwitchedOff() throws Exception {
        aPassWithoutSourcesClearsTheStaticCompilationReport("project-static-report-no-sources-off", true);
    }

    private void aPassWithoutSourcesClearsTheStaticCompilationReport(String name, boolean switchOff) throws Exception {
        Path project = tempDir.resolve(name);
        setupProjectWithSourcesAndCaches(project);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject()
            + "\n[tool.pyronaut.processor.static-compilation]\nmode = \"all\"\n");
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new DecisionsExecutor(DECISIONS));
        command.projectDir = project;
        command.progress = "off";
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        Path reports = project.resolve("__pyronaut__/reports/static-compilation");
        for (String pass : List.of("main", "test")) {
            Files.writeString(reports.resolve(pass).resolve("summary.txt"), "1 compiled\n", StandardCharsets.UTF_8);
            assertTrue(Files.isRegularFile(reports.resolve(pass).resolve("index.html")), pass);
        }

        // without sources the compiler writes no report, so the last one would be shown as this build's
        Files.delete(project.resolve("src/sample.py"));
        Files.delete(project.resolve("tests/sample_test.py"));
        command = noSourcesCommand(project);
        command.noCompileStatic = switchOff;
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        for (String pass : List.of("main", "test")) {
            for (String file : REPORT_FILES) {
                assertFalse(Files.exists(reports.resolve(pass).resolve(file)), pass + "/" + file);
            }
        }
        assertFalse(Files.exists(project.resolve("__pyronaut__").resolve(StaticCompilationReports.RECORD_FILE)));
    }

    @Test
    void aPassWithoutSourcesClearsTheReportOfAFolderTheRunNoLongerNames() throws Exception {
        Path project = tempDir.resolve("project-static-report-former-folder");
        setupProjectWithSourcesAndCaches(project);
        Path custom = project.resolve("custom").toAbsolutePath();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new DecisionsExecutor(DECISIONS));
        command.projectDir = project;
        command.progress = "off";
        command.compileStatic = "all";
        command.compileStaticReport = custom.toString();
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        Path unrelated = Files.writeString(custom.resolve("main/notes.txt"), "kept\n", StandardCharsets.UTF_8);
        for (String pass : List.of("main", "test")) {
            assertTrue(Files.isRegularFile(custom.resolve(pass).resolve("decisions.jsonl")), pass);
        }

        // the last source is gone and the next run switches static compilation off without naming the folder again
        Files.delete(project.resolve("src/sample.py"));
        Files.delete(project.resolve("tests/sample_test.py"));
        command = noSourcesCommand(project);
        command.noCompileStatic = true;
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());

        for (String pass : List.of("main", "test")) {
            for (String file : REPORT_FILES) {
                assertFalse(Files.exists(custom.resolve(pass).resolve(file)), pass + "/" + file);
            }
        }
        assertTrue(Files.exists(unrelated), "only the report's own files are removed");
    }

    @Test
    void aPassWithoutSourcesKeepsReportFilesTheProcessorNeverWrote() throws Exception {
        Path project = tempDir.resolve("project-static-report-never-written");
        setupProjectWithSourcesAndCaches(project);
        Files.delete(project.resolve("src/sample.py"));
        Files.delete(project.resolve("tests/sample_test.py"));
        // files of the report's names in the folders a report would go to, which no compilation of the project wrote
        Path resources = Files.createDirectories(project.resolve("config"));
        Path configured = project.resolve("custom-report").toAbsolutePath();
        Files.writeString(resources.resolve("application.toml"), "[micronaut.python.compile]\n\"static.report\" = \""
            + configured.toString().replace('\\', '/') + "\"\n");
        List<Path> folders = List.of(
            configured,
            project.resolve("__pyronaut__/reports/static-compilation/main"),
            project.resolve("__pyronaut__/reports/static-compilation/test"));
        for (Path folder : folders) {
            Files.createDirectories(folder);
            for (String file : REPORT_FILES) {
                Files.writeString(folder.resolve(file), "not Pyronaut's\n", StandardCharsets.UTF_8);
            }
        }

        for (boolean switchOff : List.of(false, true)) {
            PyronautProcessorMain command = noSourcesCommand(project);
            command.noCompileStatic = switchOff;
            assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        }

        for (Path folder : folders) {
            for (String file : REPORT_FILES) {
                assertTrue(Files.exists(folder.resolve(file)), folder.resolve(file).toString());
            }
        }
    }

    @Test
    void aPassWithoutSourcesKeepsTheReportAnotherPassWroteToTheSameFolder() throws Exception {
        Path project = tempDir.resolve("project-static-report-shared-folder");
        setupProjectWithSourcesAndCaches(project);
        // the application configuration names one folder, so both passes write their report to it
        Path resources = Files.createDirectories(project.resolve("config"));
        Path shared = project.resolve("shared-report").toAbsolutePath();
        Files.writeString(resources.resolve("application.toml"), "[micronaut.python.compile]\nstatic = \"all\"\n\"static.report\" = \""
            + shared.toString().replace('\\', '/') + "\"\n");
        // the compiler's options the processor discovered, which the application configuration may set
        Files.writeString(project.resolve("__pyronaut__/annotation-processor-options.properties"),
            "options=micronaut.python.compile.static,micronaut.python.compile.static.report\n", StandardCharsets.UTF_8);
        DecisionsExecutor executor = new DecisionsExecutor(DECISIONS);

        // main compiles, then test writes the folder over
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(List.of(shared, shared), executor.requests.stream()
            .map(request -> ProcessorOptions.staticCompilationReport(request.options()).toAbsolutePath().normalize())
            .toList());

        // only test sources are left: the test pass's report is current, whatever the main pass finds
        Files.delete(project.resolve("src/sample.py"));
        command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";
        command.pass = "test";
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        // the main pass still compiles without sources, and again when the cache is bypassed
        for (boolean noCache : List.of(false, true)) {
            command = noSourcesCommand(project);
            command.pass = "main";
            command.noCache = noCache;
            assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        }

        for (String file : List.of("decisions.jsonl", "index.html")) {
            assertTrue(Files.exists(shared.resolve(file)), file);
        }
    }

    private static PyronautProcessorMain noSourcesCommand(Path project) {
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), request -> {
            try {
                Files.createDirectories(request.targetDir());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        command.projectDir = project;
        command.progress = "off";
        return command;
    }

    @Test
    void aStaticCompilationReportThatCannotBeRenderedIsReportedAndKeepsTheCompilation() throws Exception {
        Path project = tempDir.resolve("project-static-report-truncated");
        setupProjectWithSourcesAndCaches(project);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject()
            + "\n[tool.pyronaut.processor.static-compilation]\nmode = \"all\"\n");
        // a line the processor did not finish writing
        DecisionsExecutor executor = new DecisionsExecutor("{\"record\":\"plan\",\"mode\":\"all\"}\n{\"record\":\"decision\",\"na");
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        PrintStream originalErr = System.err;
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exitCode;
        try {
            System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
            exitCode = command.call();
        } finally {
            System.setErr(originalErr);
        }

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), exitCode);
        assertEquals(2, executor.requests.size());
        assertTrue(Files.exists(project.resolve("__pyronaut__").resolve(ProcessorSourceCache.MAIN_HASH_FILE)), "the compilation is kept");
        String output = stderr.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Unable to render the static compilation report in "), output);
        assertTrue(output.contains("is not valid JSON"), output);
        assertFalse(Files.exists(project.resolve("__pyronaut__/reports/static-compilation/main/index.html")));
    }

    @Test
    void clearsMainOutputBeforeRecompileWhenSourcesChange() throws Exception {
        Path project = tempDir.resolve("project-clear-main-output");
        setupProjectWithSourcesAndCaches(project);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());

        Path staleOutput = project.resolve("__pyronaut__/classes/stale/BeanDefinition.class");
        Files.createDirectories(staleOutput.getParent());
        Files.writeString(staleOutput, "stale", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("src").resolve("sample.py"), "VALUE = 99\n", StandardCharsets.UTF_8);

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(4, executor.requests.size());
        assertFalse(Files.exists(staleOutput));
    }

    @Test
    void clearsTestOutputBeforeRecompileWhenSourcesChange() throws Exception {
        Path project = tempDir.resolve("project-clear-test-output");
        setupProjectWithSourcesAndCaches(project);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());

        Path staleOutput = project.resolve("__pyronaut__/test-classes/stale/TestBeanDefinition.class");
        Files.createDirectories(staleOutput.getParent());
        Files.writeString(staleOutput, "stale", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("tests").resolve("sample_test.py"), "def test_example():\n    assert 2 == 2\n", StandardCharsets.UTF_8);

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(3, executor.requests.size());
        assertEquals(project.resolve("__pyronaut__/test-classes").toAbsolutePath().normalize(), executor.requests.get(2).targetDir());
        assertFalse(Files.exists(staleOutput));
    }

    @Test
    void preservesTargetOutputOnCacheHitForUnchangedSources() throws Exception {
        Path project = tempDir.resolve("project-cache-hit-preserves-output");
        setupProjectWithSourcesAndCaches(project);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());

        Path mainOutput = project.resolve("__pyronaut__/classes/keep-main.txt");
        Path testOutput = project.resolve("__pyronaut__/test-classes/keep-test.txt");
        Files.writeString(mainOutput, "keep", StandardCharsets.UTF_8);
        Files.writeString(testOutput, "keep", StandardCharsets.UTF_8);

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());
        assertTrue(Files.isRegularFile(mainOutput));
        assertTrue(Files.isRegularFile(testOutput));
    }

    @Test
    void clearsStaleTestOutputWhenNoProcessableTestSourcesRemain() throws Exception {
        Path project = tempDir.resolve("project-clear-empty-test-output");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("tests"));
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-test-dependencies"), List.of("/tmp/test-a.jar"), StandardCharsets.UTF_8);

        Path staleOutput = project.resolve("__pyronaut__/test-classes/stale/TestBeanDefinition.class");
        Files.createDirectories(staleOutput.getParent());
        Files.writeString(staleOutput, "stale", StandardCharsets.UTF_8);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertFalse(Files.exists(staleOutput));
        assertTrue(Files.isDirectory(project.resolve("__pyronaut__/test-classes")));
        assertTrue(Files.isDirectory(project.resolve("__pyronaut__/test-sources")));
    }

    @Test
    void recompilesOnlyAffectedPassesWhenSourcesChange() throws Exception {
        Path project = tempDir.resolve("project-cache-invalidation");
        setupProjectWithSourcesAndCaches(project);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());

        Files.writeString(project.resolve("tests").resolve("sample_test.py"), "def test_example():\n    assert 2 == 2\n", StandardCharsets.UTF_8);
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(3, executor.requests.size());
        assertEquals(project.resolve("__pyronaut__/test-classes").toAbsolutePath().normalize(), executor.requests.get(2).targetDir());

        Files.writeString(project.resolve("src").resolve("sample.py"), "VALUE = 99\n", StandardCharsets.UTF_8);
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(5, executor.requests.size());
        assertEquals(project.resolve("__pyronaut__/classes").toAbsolutePath().normalize(), executor.requests.get(3).targetDir());
        assertEquals(project.resolve("__pyronaut__/test-classes").toAbsolutePath().normalize(), executor.requests.get(4).targetDir());
    }

    @Test
    void changingCompilerOptionsInvalidatesBothPasses() throws Exception {
        Path project = tempDir.resolve("project-options-invalidation");
        setupProjectWithSourcesAndCaches(project);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;
        command.progress = "off";

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(2, executor.requests.size());

        command.options = List.of("-parameters");
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(4, executor.requests.size());
    }

    @Test
    void usesConfiguredSourceDirectoriesFromPyproject() throws Exception {
        Path project = tempDir.resolve("project-custom-sources");
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("python"));
        Files.createDirectories(project.resolve("python-tests"));
        Files.createDirectories(project.resolve("src/main/java"));
        Files.createDirectories(project.resolve("src/test/java"));
        Files.writeString(project.resolve("python-tests").resolve("sample_test.py"), "def test_example():\n    assert True\n", StandardCharsets.UTF_8);
        Files.writeString(
            project.resolve("pyproject.toml"),
            """
                [project]
                name = "processor-test"
                version = "1.0.0"

                [tool.pyronaut]
                repositories = ["mavenCentral"]

                [tool.pyronaut.dependencies]
                runtime = []
                build = []
                test = []

                [tool.pyronaut.sources]
                python = "python"
                python-test = "python-tests"
                java = "src/main/java"
                java-test = "src/test/java"
                """,
            StandardCharsets.UTF_8
        );
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-test-dependencies"), List.of("/tmp/test-a.jar"), StandardCharsets.UTF_8);

        CapturingExecutor executor = new CapturingExecutor();
        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertEquals(project.resolve("python").toAbsolutePath().normalize(), executor.requests.get(0).pythonSrc());
        assertEquals(project.resolve("src/main/java").toAbsolutePath().normalize(), executor.requests.get(0).javaSrc());
    }

    @Test
    void externalJavaProjectDoesNotGenerateContextConfigurerOrPythonMarker() throws Exception {
        Path project = externalProject("external-java-only");
        CapturingExecutor executor = new CapturingExecutor();

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), executor);
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertTrue(executor.requests.stream().noneMatch(
            PyronautCompilerExecutor.CompileRequest::incremental
        ));
        Path output = ExternalProjectLayout.outputDirectory(project);
        Path classes = output.resolve("classes");
        assertFalse(Files.exists(output.resolve("external-main-sources/io/micronaut/pyronaut/generated/PyronautPythonContextConfigurer.java")));
        assertFalse(Files.exists(classes.resolve("META-INF/services/io.micronaut.context.ApplicationContextConfigurer")));
        assertFalse(Files.exists(classes.resolve("META-INF/pyronaut/python-enabled")));

        int defaultRequestCount = executor.requests.size();
        command.incremental = Boolean.TRUE;
        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertTrue(executor.requests.subList(defaultRequestCount, executor.requests.size()).stream()
            .allMatch(PyronautCompilerExecutor.CompileRequest::incremental));
    }

    @Test
    void externalProjectWithMainPythonWritesMarker() throws Exception {
        Path project = externalProject("external-main-python");
        Path python = project.resolve("src/main/python/example/app.py");
        Files.createDirectories(python.getParent());
        Files.writeString(python, "VALUE = 1\n", StandardCharsets.UTF_8);

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        assertTrue(Files.isRegularFile(ExternalProjectLayout.outputDirectory(project).resolve("classes/META-INF/pyronaut/python-enabled")));
    }

    @Test
    void externalProjectWithTestOnlyPythonWritesTestMarker() throws Exception {
        Path project = externalProject("external-test-python");
        Path python = project.resolve("src/test/python/example/test_app.py");
        Files.createDirectories(python.getParent());
        Files.writeString(python, "def test_app():\n    pass\n", StandardCharsets.UTF_8);

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        command.projectDir = project;

        assertEquals(PyronautProcessorExitCode.SUCCESS.code(), command.call());
        Path output = ExternalProjectLayout.outputDirectory(project);
        assertFalse(Files.exists(output.resolve("classes/META-INF/pyronaut/python-enabled")));
        assertTrue(Files.isRegularFile(output.resolve("test-classes/META-INF/pyronaut/python-enabled")));
    }

    @Test
    void invalidProgressModeReturnsUsageError() throws Exception {
        Path project = tempDir.resolve("project-invalid-progress");
        Files.createDirectories(project);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());

        PyronautProcessorMain command = new PyronautProcessorMain(new PyprojectModelReader(), new CapturingExecutor());
        command.projectDir = project;
        command.progress = "loud";

        assertEquals(PyronautProcessorExitCode.USAGE_ERROR.code(), command.call());
    }

    private static void setupProjectWithSourcesAndCaches(Path project) throws Exception {
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("tests"));
        Files.writeString(project.resolve("src").resolve("sample.py"), "VALUE = 42\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("tests").resolve("sample_test.py"), "def test_example():\n    assert True\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("pyproject.toml"), minimalPyproject());
        Files.write(project.resolve("__pyronaut__").resolve("resolved-build-dependencies"), List.of("/tmp/build-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies"), List.of("/tmp/runtime-a.jar"), StandardCharsets.UTF_8);
        Files.write(project.resolve("__pyronaut__").resolve("resolved-test-dependencies"), List.of("/tmp/test-a.jar"), StandardCharsets.UTF_8);
    }

    private Path externalProject(String name) throws Exception {
        Path project = tempDir.resolve(name);
        Files.createDirectories(project.resolve("src/main/java"));
        Files.createDirectories(project.resolve("src/test/java"));
        Files.writeString(project.resolve("pom.xml"), "<project/>\n", StandardCharsets.UTF_8);
        new ExternalProjectLayout(
            ExternalProjectLayout.ProjectKind.MAVEN,
            List.of(project.resolve("src/main/java")), List.of(project.resolve("src/test/java")),
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of()
        ).write(project);
        return project;
    }

    private static void prepareCachedProject(Path project) throws Exception {
        Files.createDirectories(project.resolve("__pyronaut__"));
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("src-java"));
        Files.writeString(project.resolve("src/sample.py"), "VALUE = 1\n");
        Files.write(
            project.resolve("__pyronaut__/resolved-build-dependencies"),
            List.of("/tmp/build-a.jar"),
            StandardCharsets.UTF_8
        );
        Files.write(
            project.resolve("__pyronaut__/resolved-runtime-dependencies"),
            List.of("/tmp/runtime-a.jar"),
            StandardCharsets.UTF_8
        );
        Files.write(
            project.resolve("__pyronaut__/resolved-test-dependencies"),
            List.of("/tmp/test-a.jar"),
            StandardCharsets.UTF_8
        );
    }

    private static String minimalPyproject() {
        return """
            [project]
            name = "processor-test"
            version = "1.0.0"

            [tool.pyronaut]
            repositories = ["mavenCentral"]

            [tool.pyronaut.dependencies]
            runtime = []
            build = []
            test = []
            """;
    }

    private static final class CapturingExecutor implements PyronautCompilerExecutor {
        private final List<CompileRequest> requests = new ArrayList<>();

        @Override
        public void compile(CompileRequest request) {
            requests.add(request);
            try {
                Files.createDirectories(request.targetDir());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static final List<String> REPORT_FILES = List.of("decisions.jsonl", "summary.txt", "index.html");

    private static final String DECISIONS = """
        {"record":"plan","mode":"all","coverage":"full","written":"2026-09-28T09:15:30Z"}
        {"record":"decision","name":"OwnerService.total","source":"src/owners.py","line":12,"column":4,"outcome":"COMPILED","scope":"MODE","reasons":[]}
        """;

    /**
     * Writes the decisions of a static compilation to the report directory the options name, as the Python annotation
     * processor does.
     */
    private static final class DecisionsExecutor implements PyronautCompilerExecutor {
        private final List<CompileRequest> requests = new ArrayList<>();
        private final String decisions;

        private DecisionsExecutor(String decisions) {
            this.decisions = decisions;
        }

        @Override
        public void compile(CompileRequest request) {
            requests.add(request);
            try {
                Files.createDirectories(request.targetDir());
                Path report = ProcessorOptions.staticCompilationReport(request.options());
                assertNotNull(report, request.options().toString());
                Files.createDirectories(report);
                Files.writeString(report.resolve("decisions.jsonl"), decisions, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private record FailingExecutor(RuntimeException error) implements PyronautCompilerExecutor {
        @Override
        public void compile(CompileRequest request) {
            throw error;
        }
    }
}
