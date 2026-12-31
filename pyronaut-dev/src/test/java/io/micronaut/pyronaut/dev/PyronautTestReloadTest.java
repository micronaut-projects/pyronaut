package io.micronaut.pyronaut.dev;

import io.micronaut.dev.compile.CompilationRequest;
import io.micronaut.dev.compile.CompilationResult;
import io.micronaut.dev.compile.IncrementalMode;
import io.micronaut.dev.compile.SourceCompiler;
import io.micronaut.dev.compile.SourceKind;
import io.micronaut.dev.livereload.LiveReloadScript;
import io.micronaut.dev.manifest.DevManifest;
import io.micronaut.dev.manifest.DevMode;
import io.micronaut.dev.manifest.TestSettings;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.python.PythonSettings;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.config.output.ProcessedOutputLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PyronautTestReloadTest {

    @TempDir
    Path project;

    private PyronautTestReload.Layout layout(String extra) throws Exception {
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"

            [tool.pyronaut.sources]
            python = "src"
            python-test = "tests"
            resources = "config"
            test-resources = "tests-config"
            """ + extra);
        for (String directory : List.of("src", "tests", "config", "tests-config", "__pyronaut__/classes")) {
            Files.createDirectories(project.resolve(directory));
        }
        ProjectModel model = PythonProject.reader().readFile(project.resolve("pyproject.toml"));
        return PyronautTestReload.Layout.of(project.toAbsolutePath().normalize(), model);
    }

    @Test
    void theManifestRunsThePythonTestsInTestModeAgainstTheProcessedClasses() throws Exception {
        PyronautTestReload.Layout layout = layout("");
        Path pyronaut = project.resolve("__pyronaut__").toAbsolutePath().normalize();
        Path devDir = Files.createDirectories(pyronaut.resolve("micronaut-dev/test"));
        Path runtimeJar = project.resolve("lib/micronaut-context.jar");
        Path testJar = project.resolve("lib/micronaut-pyronaut-pytest.jar");
        Path processor = project.resolve("lib/micronaut-inject-python.jar");

        Path file = PyronautTestReload.writeManifest(layout, devDir, List.of(runtimeJar), List.of(runtimeJar, testJar), List.of(processor),
            List.of("-Amicronaut.openapi.enabled=true"), List.of("-Amicronaut.openapi.enabled=false"), List.of("test_app.py"));
        DevManifest manifest = DevManifest.load(file);

        assertEquals(DevMode.TEST, manifest.mode());
        Path classes = pyronaut.resolve("classes");
        // test mode's own output, which no pyronaut process writes
        Path testClasses = pyronaut.resolve("micronaut-dev/test/test-classes");
        // the tests load ahead of the classes under test, from one generation
        assertEquals(List.of(testClasses, classes), manifest.reloadableRoots());
        assertEquals(project.resolve("src").toAbsolutePath().normalize(), manifest.sourceRoots(SourceKind.PYTHON).getFirst().path());
        assertEquals(project.resolve("tests").toAbsolutePath().normalize(), manifest.testSourceRoots().getFirst().path());
        assertEquals(SourceKind.PYTHON, manifest.testSourceRoots().getFirst().kind());
        assertEquals(testClasses, manifest.testClassOutput(SourceKind.PYTHON));
        assertEquals(pyronaut.resolve("micronaut-dev/test/generations"), manifest.generations());
        assertEquals(List.of("-Amicronaut.openapi.enabled=true"), manifest.compileOptions(SourceKind.PYTHON));
        assertTrue(manifest.resourceRoots().stream().anyMatch(root -> root.path().equals(project.resolve("tests-config").toAbsolutePath().normalize())));
        assertTrue(manifest.resourceRoots().stream().anyMatch(root -> root.path().equals(project.resolve("config").toAbsolutePath().normalize())));

        // the tests compile with the test scope and the test options, against the processed classes
        DevManifest tests = manifest.testView();
        assertEquals(List.of(runtimeJar.toAbsolutePath().normalize(), testJar.toAbsolutePath().normalize(), classes), tests.compileClasspath());
        assertEquals(List.of(processor.toAbsolutePath().normalize()), tests.processorPath());
        assertEquals(List.of("-Amicronaut.openapi.enabled=false"), tests.compileOptions(SourceKind.PYTHON));
        assertEquals(testClasses, tests.classOutput(SourceKind.PYTHON));

        TestSettings settings = manifest.testSettings();
        assertEquals(PyronautTestRunner.ID, settings.runner());
        Path reports = pyronaut.resolve("reports/tests");
        assertEquals(reports.resolve("junit"), settings.reports());
        assertEquals(reports, settings.htmlReport());
        assertEquals("/tests/", settings.htmlReportPath());
        assertEquals(List.of("test_app.py"), settings.patterns());
        // the pytest engine writes its own JUnit report and last node id as for the test command; the events and the
        // HTML report are test mode's, so the engine writes its own where they are not read
        assertEquals(Map.of(
            "pytest.report.dir", reports.toString(),
            "pytest.report.junit", reports.resolve("junit.xml").toString(),
            "pytest.report.nodeid", reports.resolve(".pyronaut-last-nodeid.txt").toString(),
            "pytest.report.html", devDir.resolve("pytest/index.html").toString(),
            "pytest.report.events", devDir.resolve("pytest/events.ndjson").toString()), settings.parameters());
    }

    @Test
    void theApplicationAndTheTestsAreCompiledWithThePythonIncrementalModeOfTheProject() throws Exception {
        Path devDir = Files.createDirectories(project.resolve("__pyronaut__/micronaut-dev/test"));
        // read as the runtime reads it, so that a key it ignores fails here rather than falling back to conservative
        DevManifest conservative = manifest(layout(""), devDir);
        assertEquals(IncrementalMode.CONSERVATIVE, conservative.incrementalMode(SourceKind.PYTHON));
        assertEquals(IncrementalMode.CONSERVATIVE, conservative.testView().incrementalMode(SourceKind.PYTHON));

        DevManifest optimistic = manifest(layout("""

            [tool.pyronaut.processor]
            python-incremental-mode = "optimistic"
            """), devDir);
        assertEquals(IncrementalMode.OPTIMISTIC, optimistic.incrementalMode(SourceKind.PYTHON));
        assertEquals(IncrementalMode.OPTIMISTIC, optimistic.testView().incrementalMode(SourceKind.PYTHON));
    }

    private static DevManifest manifest(PyronautTestReload.Layout layout, Path devDir) throws Exception {
        return DevManifest.load(PyronautTestReload.writeManifest(layout, devDir, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
    }

    @Test
    void theLiveReportIsServedAtTheConfiguredPath() throws Exception {
        PyronautTestReload.Layout layout = layout("""

            [tool.pyronaut.test]
            report-path = "/pyronaut/tests"
            """);
        Path devDir = Files.createDirectories(project.resolve("__pyronaut__/micronaut-dev/test"));
        Path file = PyronautTestReload.writeManifest(layout, devDir, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        assertEquals("/pyronaut/tests/", DevManifest.load(file).testSettings().htmlReportPath());
    }

    @Test
    void thePythonBytecodeSettingIsAddedUnlessTheOptionsHoldOne() {
        assertEquals(List.of("-Aa=b", "-Amicronaut.python.bytecode=false"), DevReloadFiles.withPythonBytecode(List.of("-Aa=b"), false));
        assertEquals(List.of("-Amicronaut.python.bytecode=false"), DevReloadFiles.withPythonBytecode(List.of("-Amicronaut.python.bytecode=false"), true));
    }

    @Test
    void theOpenApiAdocOutputIsTurnedOffOnTheJvmUnlessTheBuildDependenciesHoldTheConverter() {
        List<Path> visitor = List.of(Path.of("/repo/micronaut-openapi-7.3.0.jar"));
        List<Path> withConverter = List.of(Path.of("/repo/micronaut-openapi-7.3.0.jar"), Path.of("/repo/micronaut-openapi-adoc-7.3.0.jar"));
        assertEquals(List.of("-Aa=b", "-Amicronaut.openapi.adoc.enabled=false"), DevReloadFiles.withOpenApiAdoc(List.of("-Aa=b"), visitor, false));
        assertEquals(List.of("-Aa=b"), DevReloadFiles.withOpenApiAdoc(List.of("-Aa=b"), withConverter, false));
        // a native image holds the converter for pyronaut process too
        assertEquals(List.of("-Aa=b"), DevReloadFiles.withOpenApiAdoc(List.of("-Aa=b"), visitor, true));
        assertEquals(List.of("-Aa=b"), DevReloadFiles.withOpenApiAdoc(List.of("-Aa=b"), List.of(Path.of("/repo/micronaut-inject-5.3.0.jar")), false));
        assertEquals(List.of("-Amicronaut.openapi.adoc.enabled=true"),
            DevReloadFiles.withOpenApiAdoc(List.of("-Amicronaut.openapi.adoc.enabled=true"), visitor, false));
    }

    @Test
    void preparingLeavesThePyronautProcessorItsOwnOutputsAndState() throws Exception {
        PyronautTestReload.Layout layout = layout("");
        Path pyronaut = project.resolve("__pyronaut__");
        // what an earlier run of test mode left in its own output
        Path stale = layout.testClasses().resolve("META-INF/GRAALPY-VFS/micronaut-application/src/demo/hello.py");
        Files.createDirectories(stale.getParent());
        Files.writeString(stale, "def hello(): return 'old'\n");
        // what pyronaut process --pass all leaves: the test pass compiles the application with the tests into its own
        // output, which test mode neither reads nor needs to delete
        Path processorTests = pyronaut.resolve("test-classes/META-INF/GRAALPY-VFS/micronaut-application/src/demo/hello.py");
        Files.createDirectories(processorTests.getParent());
        Files.writeString(processorTests, "def hello(): return 'old'\n");
        Files.createDirectories(pyronaut.resolve("test-sources"));
        Files.createDirectories(pyronaut.resolve("incremental/test"));
        Files.createDirectories(pyronaut.resolve("incremental/main"));
        Files.writeString(pyronaut.resolve("processor-test.sha256"), "x");
        Files.writeString(pyronaut.resolve("processor-main.sha256"), "x");
        Files.writeString(pyronaut.resolve("resolved-processor-options"), "-Amain=true\n");
        Files.writeString(pyronaut.resolve("resolved-test-processor-options"), "-Atest=true\n");
        Path runtimeJar = project.resolve("lib/micronaut-context.jar");
        Path testJar = project.resolve("lib/micronaut-pyronaut-pytest.jar");
        Files.writeString(pyronaut.resolve("resolved-runtime-dependencies"), runtimeJar + "\n");
        Files.writeString(pyronaut.resolve("resolved-test-dependencies"), runtimeJar + "\n" + testJar + "\n");
        // the compiler jar a native image names, which the CLI passes in a native launch
        Path image = project.resolve("image/micronaut-sourcegen-annotations-2.2.4.jar");

        String previousCompilerClasspath = System.getProperty(DevReloadFiles.COMPILER_CLASSPATH_PROPERTY);
        Path file;
        try {
            System.setProperty(DevReloadFiles.COMPILER_CLASSPATH_PROPERTY, image.toString());
            file = PyronautTestReload.prepare(layout, List.of());
        } finally {
            PyronautDevReloadTest.restoreCompilerClasspath(previousCompilerClasspath);
        }

        assertFalse(Files.exists(layout.testClasses()));
        assertFalse(Files.exists(pyronaut.resolve("test-sources")));
        // a test pass of pyronaut process, run before or after this, writes elsewhere: the runtime compiles the tests
        // into an output of its own when it starts
        assertTrue(Files.exists(processorTests));
        assertFalse(layout.testClasses().startsWith(pyronaut.resolve("test-classes")));
        // and its fingerprints and incremental state still describe them: only a compilation of the runtime into the
        // processed classes forgets them, so that the next pyronaut process after a launch that compiled only the tests
        // is a cache hit
        assertTrue(Files.exists(pyronaut.resolve("processor-test.sha256")));
        assertTrue(Files.exists(pyronaut.resolve("processor-main.sha256")));
        assertTrue(Files.exists(pyronaut.resolve("incremental/test")));
        assertTrue(Files.exists(pyronaut.resolve("incremental/main")));
        assertTrue(Files.isDirectory(pyronaut.resolve("reports/tests")));
        DevManifest manifest = DevManifest.load(file);
        // the application compiles with the bytecode setting pyronaut process compiled it with, so that both write the same files
        assertEquals(List.of("-Amain=true", "-Amicronaut.python.bytecode=true"), manifest.compileOptions(SourceKind.PYTHON));
        assertEquals(List.of("-Atest=true"), manifest.testView().compileOptions(SourceKind.PYTHON));
        // the application and the tests compile against the image's compiler jar, after the project's
        PyronautDevReloadTest.assertCompilerJarAfter(manifest.compileClasspath(), runtimeJar, image);
        PyronautDevReloadTest.assertCompilerJarAfter(manifest.testView().compileClasspath(), testJar, image);

        // the runtime starts by compiling the tests alone into their output, which leaves the state alone
        List<Path> compiled = new ArrayList<>();
        SourceCompiler compiler = new SourceCompiler() {
            @Override
            public Set<SourceKind> kinds() {
                return Set.of(SourceKind.PYTHON);
            }

            @Override
            public CompilationResult compile(CompilationRequest request) {
                compiled.add(request.classOutput());
                return null;
            }
        };
        SourceCompiler compilers = PyronautTestReload.forgettingProcessorState(Map.of(SourceKind.PYTHON, compiler), manifest)
            .get(SourceKind.PYTHON);
        compilers.compile(request(manifest.testView()));
        assertEquals(List.of(manifest.testClassOutput(SourceKind.PYTHON)), compiled);
        assertTrue(Files.exists(pyronaut.resolve("processor-test.sha256")));
        assertTrue(Files.exists(pyronaut.resolve("processor-main.sha256")));
        assertTrue(Files.exists(pyronaut.resolve("incremental/test")));
        assertTrue(Files.exists(pyronaut.resolve("incremental/main")));
        // a change of the application compiles into the processed classes, which pyronaut process wrote
        compilers.compile(request(manifest));
        assertEquals(List.of(manifest.testClassOutput(SourceKind.PYTHON), layout.classes()), compiled);
        assertFalse(Files.exists(pyronaut.resolve("processor-test.sha256")));
        assertFalse(Files.exists(pyronaut.resolve("processor-main.sha256")));
        assertFalse(Files.exists(pyronaut.resolve("incremental/test")));
        assertFalse(Files.exists(pyronaut.resolve("incremental/main")));
    }

    private static CompilationRequest request(DevManifest manifest) {
        return new CompilationRequest(SourceKind.PYTHON, List.of(), Set.of(), Set.of(), true, List.of(), List.of(),
            manifest.classOutput(SourceKind.PYTHON), manifest.generatedSources(SourceKind.PYTHON), List.of());
    }

    @Test
    void theLiveReportIsServedOnAPortOtherThanThatOfDevelopmentMode() throws Exception {
        PyronautTestReload.Layout layout = layout("");
        Path pyronaut = project.resolve("__pyronaut__").toAbsolutePath().normalize();
        Path testDir = Files.createDirectories(pyronaut.resolve("micronaut-dev/test"));
        Path devDir = pyronaut.resolve("micronaut-dev");

        DevManifest tests = DevManifest.load(PyronautTestReload.writeManifest(layout, testDir, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
        DevManifest dev = DevManifest.load(PyronautDevReload.writeManifest(project, devDir, layout.classes(), layout.python(), layout.java(),
            List.of(), List.of(), List.of(), List.of(), List.of(), "conservative"));

        // pyronaut dev keeps the default port; the report of pyronaut test -t is served beside it
        assertEquals(LiveReloadScript.DEFAULT_PORT, dev.liveReload().port());
        assertEquals(PyronautTestReload.LIVERELOAD_PORT, tests.liveReload().port());
        assertNotEquals(dev.liveReload().port(), tests.liveReload().port());
        // and both compile into the processed classes, under the same lock, each with generations of its own
        assertEquals(dev.classOutput(SourceKind.PYTHON), tests.classOutput(SourceKind.PYTHON));
        assertEquals(pyronaut.resolve("micronaut-dev/test/generations"), tests.generations());
    }

    @Test
    void preparingWaitsForAProcessWritingTheProcessedClasses() throws Exception {
        PyronautTestReload.Layout layout = layout("");
        Path hash = project.resolve("__pyronaut__/processor-main.sha256");
        Files.writeString(hash, "x");

        CompletableFuture<Path> prepared;
        // as pyronaut process holds it, run by pyronaut dev for its launch
        try (ProcessedOutputLock.Hold hold = ProcessedOutputLock.lock(layout.classes(), () -> { })) {
            prepared = CompletableFuture.supplyAsync(() -> {
                try {
                    return PyronautTestReload.prepare(layout, List.of());
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThrows(TimeoutException.class, () -> prepared.get(300, TimeUnit.MILLISECONDS));
        }
        Path manifest = prepared.get(10, TimeUnit.SECONDS);
        assertTrue(Files.exists(manifest));
        assertTrue(Files.exists(hash));
    }

    @Test
    void pytestSelectorsMatchByFileAndOtherSelectorsAsPatterns() {
        char separator = java.io.File.separatorChar;
        String absolutePath = separator == '\\' ? "C:/work/tests/test_app.py" : "/work/tests/test_app.py";
        assertEquals(List.of("*/tests/test_app.py.test_hello", "*/test_app.py", "*/test_other.py.test", "com.example.*Test",
                "*/tests/test_*.py", absolutePath, "test_bare", "*/test_bare.py").stream()
                .map(pattern -> pattern.replace('/', separator))
                .toList(),
            PyronautTestReload.filterPatterns(List.of(
                "tests/test_app.py::test_hello", "./test_app.py", "test_other::test", "com.example.*Test",
                "tests\\test_*.py", absolutePath, "test_bare", " ")));
    }

    @Test
    void theArgumentsOfTheTestCommandThatTestModeSupports() {
        PyronautTestReload.Arguments arguments = PyronautTestReload.Arguments.parse(new String[] {
            "--project-dir", "demo", "--tests", "test_app.py", "--tests=com.example.*", "--verbose", "--debug-vm"});
        assertEquals(Path.of("demo"), arguments.projectDir());
        assertEquals(List.of("test_app.py", "com.example.*"), arguments.tests());
        assertEquals("", arguments.verbose());
        assertEquals("io.micronaut.http,demo", PyronautTestReload.Arguments.parse(new String[] {"--verbose=io.micronaut.http,demo"}).verbose());
        assertEquals(null, PyronautTestReload.Arguments.parse(new String[0]).verbose());
        IllegalArgumentException unsupported = assertThrows(IllegalArgumentException.class,
            () -> PyronautTestReload.Arguments.parse(new String[] {"--select-class", "com.example.AppTest"}));
        assertTrue(unsupported.getMessage().contains("tool.pyronaut.test.continuous"));
    }

    @Test
    void theEnginesTheProjectSelects() {
        // the engines of the test command, not any other on the classpath
        assertEquals(List.of("junit-jupiter", "pyronaut-pytest"), PyronautTestReload.engines(PythonSettings.TestEngine.BOTH));
        assertEquals(List.of("junit-jupiter"), PyronautTestReload.engines(PythonSettings.TestEngine.JUNIT));
        assertEquals(List.of("pyronaut-pytest"), PyronautTestReload.engines(PythonSettings.TestEngine.PYTEST));
    }
}
