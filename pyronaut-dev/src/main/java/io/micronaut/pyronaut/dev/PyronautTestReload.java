/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.pyronaut.dev;

import io.micronaut.dev.MicronautDevMain;
import io.micronaut.dev.compile.SourceCompiler;
import io.micronaut.dev.compile.SourceKind;
import io.micronaut.dev.manifest.DevManifest;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.PyronautRuntimeProperties;
import io.micronaut.pyronaut.config.model.python.PythonSettings;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.config.output.ProcessedOutputLock;
import io.micronaut.pyronaut.dev.launch.DevLaunchManifest;
import io.micronaut.pyronaut.dev.launch.RelaunchMarker;
import io.micronaut.pyronaut.config.terminal.Terminal;
import io.micronaut.pyronaut.logback.PyronautLauncherLogging;
import io.micronaut.pyronaut.test.PyronautTestMain;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Continuous testing on the JVM toolchain, {@code pyronaut test -t}: the tests run in the test mode of the
 * development runtime of {@code micronaut-dev}, in one JVM. It watches the Python and Java sources, the tests and
 * the configuration, compiles a change in process with the Pyronaut compiler, and runs the tests the change can
 * affect on a new class loader generation, so the dependencies, the compilers, the JIT and the GraalPy runtime stay
 * loaded from one run to the next.
 *
 * <p>The project's dependencies are the parent tier, on the launch classpath as the test command has them; the
 * processed classes and the tests' are the reloadable tier, and the configuration directories are read live. The
 * tests compile with the Python compiler of the development runtime into an output of test mode's own,
 * {@code __pyronaut__/micronaut-dev/test/test-classes}, against the processed classes, so that a change of the
 * application is not hidden by a copy of it there, which the test pass of {@code pyronaut process} writes into
 * {@code __pyronaut__/test-classes}. The runs report
 * as JUnit XML, as a live HTML page, served by the LiveReload server, and as the {@code events.ndjson} of the test
 * command, which the editor integrations read.</p>
 *
 * <p>On a terminal, keys ask for runs: space runs the last tests again, {@code a} every test, {@code f} the failures,
 * {@code w} turns watching on or off and {@code q} exits, with the status of the last run.</p>
 */
public final class PyronautTestReload extends MicronautDevMain {

    /**
     * Where the {@link PyronautTestEventsListener} writes the events of the runs.
     */
    static final String EVENTS_PROPERTY = PyronautTestEventsListener.EVENTS_PROPERTY;
    /**
     * The project directory, for the test identifiers of the events.
     */
    static final String PROJECT_DIR_PROPERTY = PyronautTestEventsListener.PROJECT_DIR_PROPERTY;
    /**
     * The Python tests directory, relative to the project, for the test identifiers of the events.
     */
    static final String TESTS_ROOT_PROPERTY = PyronautTestEventsListener.TESTS_ROOT_PROPERTY;
    /**
     * The Python source the GraalPy context of a run evaluates after the generated launcher.
     */
    /**
     * The test engines that run, by identifier, separated by commas: {@code tool.pyronaut.test.engine}.
     */
    static final String ENGINES_PROPERTY = "pyronaut.dev.test.engines";
    /**
     * Set by the CLI on the native image's test command to run it in test mode, in process.
     */
    static final String TEST_RELOAD_PROPERTY = "pyronaut.test.reload";
    /**
     * The application's Python source root, whose modules the test runner patches rather than imports again.
     */
    static final String PYTHON_SOURCES_PROPERTY = "pyronaut.dev.test.python-sources";

    /**
     * The port of test mode's LiveReload server, which serves the live HTML report: the one after that of development
     * mode's, {@code 35729}, so that {@code pyronaut dev} and {@code pyronaut test -t} run at once.
     */
    static final int LIVERELOAD_PORT = 35730;

    private static final String TEST_DIR = "test";
    private static final String CLASSES_DIR = "classes";
    private static final String TEST_CLASSES_DIR = "test-classes";
    private static final String TEST_SOURCES_DIR = "test-sources";
    private static final String REPORTS_DIR = "reports/tests";
    private static final String RUNTIME_DEPENDENCIES_MANIFEST = "resolved-runtime-dependencies";
    private static final String TEST_DEPENDENCIES_MANIFEST = "resolved-test-dependencies";
    private static final String TEST_PROCESSOR_OPTIONS = "resolved-test-processor-options";
    private static final String[] PASSES = {"main", TEST_DIR};
    private static final int TESTS_FAILED = 7;
    private static final int PRECONDITION_FAILED = 8;

    /**
     * Runs the tests continuously.
     *
     * @param args {@code --project-dir <dir>} and any number of {@code --tests <pattern>}
     * @throws Exception if the development runtime fails to start
     */
    public static void main(String[] args) throws Exception {
        Terminal.notifyLaunched();
        PyronautRuntimeProperties.disableGraalVmImageSingletons();
        PyronautLauncherLogging.initialize();
        System.exit(runTests(args));
    }

    static int runTests(String[] args) throws Exception {
        Arguments arguments;
        ProjectModel model;
        Path root;
        try {
            arguments = Arguments.parse(args);
            root = arguments.projectDir().toAbsolutePath().normalize();
            model = PythonProject.reader().readFile(root.resolve(PythonProject.FILE_NAME));
        } catch (IllegalArgumentException | ProjectModelException e) {
            System.err.println(e.getMessage());
            return PRECONDITION_FAILED;
        }
        PyronautTestMain.prepareTestJvm(System.getenv());
        // as the test command does: application logging, and with --verbose trace logging, of every logger or of those named
        if (PyronautLauncherLogging.shouldInitializeApplicationDefaults(PyronautTestReload.class.getClassLoader())) {
            PyronautLauncherLogging.initializeApplicationDefaults((String) null);
        }
        if (arguments.verbose() != null) {
            PyronautLauncherLogging.initializeApplicationDefaults(arguments.verbose());
        }
        Layout layout = Layout.of(root, model);
        Path manifest = prepare(layout, arguments.tests());
        System.setProperty(EVENTS_PROPERTY, layout.reports().resolve("events.ndjson").toString());
        System.setProperty(PROJECT_DIR_PROPERTY, root.toString());
        System.setProperty(PYTHON_SOURCES_PROPERTY, layout.python().toString());
        System.setProperty(TESTS_ROOT_PROPERTY, relative(root, layout.pythonTests()));
        System.setProperty(ENGINES_PROPERTY, String.join(",", engines(PythonSettings.of(model).testEngine())));
        int status = new PyronautTestReload().runForStatus(new String[] {MANIFEST_OPTION, manifest.toString()});
        if (status == RELAUNCH) {
            // the generation budget is spent: the marker tells the CLI that the runtime, not a test, asks for a new process
            return RelaunchMarker.mark(manifest.getParent(), "generation budget spent") ? RELAUNCH : TESTS_FAILED;
        }
        return status == 0 ? 0 : TESTS_FAILED;
    }

    @Override
    protected Map<SourceKind, SourceCompiler> createCompilers(DevManifest manifest) {
        return StaticCompilationReportRefresh.refreshingAfterCompilation(forgettingProcessorState(
            LauncherProcessorState.releasingAfterCompilation(super.createCompilers(manifest)), manifest));
    }

    /**
     * The compilers, forgetting the processor's state as they compile the application into the processed classes,
     * but not as they compile the tests alone into the output of test mode, which no {@code pyronaut process} writes.
     *
     * @param compilers The compilers by language
     * @param manifest The manifest of test mode
     * @return The compilers to use
     */
    static Map<SourceKind, SourceCompiler> forgettingProcessorState(Map<SourceKind, SourceCompiler> compilers,
                                                                    DevManifest manifest) {
        return DevReloadFiles.forgettingProcessorState(compilers, manifest.projectDir().resolve(DevReloadFiles.PYRONAUT_DIR),
            DevReloadFiles.processedOutputs(manifest), PASSES);
    }

    /**
     * Whether the CLI asked the native image's test command for test mode, {@code -Dpyronaut.test.reload=true}.
     *
     * @return True when the tests run continuously in this process
     */
    static boolean isRequested() {
        return Boolean.getBoolean(TEST_RELOAD_PROPERTY);
    }

    /**
     * Runs {@link #runTests(String[])} for the native image's test command, which reports a failure as a status.
     *
     * @param args The arguments
     * @return The status
     */
    static int runTestsReportingFailures(String[] args) {
        try {
            return runTests(args);
        } catch (Exception e) {
            System.err.println("pyronaut test -t failed: " + e.getMessage());
            e.printStackTrace(System.err);
            return TESTS_FAILED;
        }
    }

    /**
     * Prepares the outputs of test mode beside those of {@code pyronaut process} and writes its manifest.
     *
     * @param layout The project's layout
     * @param tests The {@code --tests} selectors
     * @return The manifest
     * @throws IOException if the manifest cannot be written
     */
    static Path prepare(Layout layout, List<String> tests) throws IOException {
        Path pyronautDir = layout.root().resolve(DevReloadFiles.PYRONAUT_DIR);
        Files.createDirectories(layout.reports());
        Path devDir = Files.createDirectories(pyronautDir.resolve(DevReloadFiles.DEV_DIR).resolve(TEST_DIR));
        RelaunchMarker.clear(devDir);
        // under the locks of the processed classes, which pyronaut process holds while it writes them and their
        // options, as pyronaut dev may run it for a launch of its own meanwhile, and of the tests' output, which the
        // runtime locks instead of the processed classes in a project of tests alone
        try (ProcessedOutputLock.Hold _ = ProcessedOutputLock.lockAll(List.of(layout.classes(), layout.testClasses()), () -> { })) {
            // the processor's source fingerprints and incremental state still describe its outputs: the compilers
            // forget them as they first write the processed classes, so that a launch that compiles only the tests,
            // into an output of its own, leaves the next pyronaut process a cache hit
            // the development runtime compiles the tests alone, against the processed classes, into an output of its
            // own that no pyronaut process writes: the test pass compiles the application with the tests, and a copy in
            // the tests' output would hide a change of the application from them. The runtime compiles the tests
            // when it starts, as their output is empty
            DevReloadFiles.deleteRecursively(layout.testClasses());
            DevReloadFiles.deleteRecursively(pyronautDir.resolve(TEST_SOURCES_DIR));
            List<Path> buildDependencies = DevReloadFiles.readLines(pyronautDir.resolve(DevReloadFiles.BUILD_DEPENDENCIES_MANIFEST));
            return writeManifest(layout, devDir,
                // against the compiler jars the native image was built with, as pyronaut process compiles there
                DevReloadFiles.withNativeCompilerClasspath(DevReloadFiles.readLines(pyronautDir.resolve(RUNTIME_DEPENDENCIES_MANIFEST))),
                DevReloadFiles.withNativeCompilerClasspath(DevReloadFiles.readLines(pyronautDir.resolve(TEST_DEPENDENCIES_MANIFEST))),
                // in a native image the processors the image holds run from it, as pyronaut process runs them there
                DevReloadFiles.withoutNativeProvidedArtifacts(buildDependencies),
                DevReloadFiles.withOpenApiAdoc(
                    DevReloadFiles.withPythonBytecode(DevReloadFiles.readStrings(pyronautDir.resolve(DevReloadFiles.PROCESSOR_OPTIONS)), layout.pythonBytecode()),
                    buildDependencies),
                options(pyronautDir),
                filterPatterns(tests));
        }
    }

    private static List<String> options(Path pyronautDir) {
        Path testOptions = pyronautDir.resolve(TEST_PROCESSOR_OPTIONS);
        // a project processed before the test options were recorded compiles its tests with the application's
        return DevReloadFiles.readStrings(Files.isRegularFile(testOptions) ? testOptions : pyronautDir.resolve(DevReloadFiles.PROCESSOR_OPTIONS));
    }

    /**
     * Writes the manifest of test mode, with its classpaths and compiler options in argument files beside it.
     */
    static Path writeManifest(Layout layout,
                              Path devDir,
                              List<Path> compileClasspath,
                              List<Path> testCompileClasspath,
                              List<Path> processorPath,
                              List<String> options,
                              List<String> testOptions,
                              List<String> filter) throws IOException {
        // the shape of the manifest is the one every guest language writes: what is Python's is the names
        DevLaunchManifest manifest = DevLaunchManifest.in(devDir, layout.root())
            .testMode()
            .set("strategy", "restart")
            .reloadable(List.of(layout.classes()))
            .classpath("compile-classpath", "compile.argfile", compileClasspath)
            .classpath("processor-path", "processor.argfile", processorPath)
            .classpath("test.compile-classpath", "test-compile.argfile", testCompileClasspath);
        String optionsFile = manifest.argumentFile("options.argfile", options);
        String testOptionsFile = manifest.argumentFile("test-options.argfile", testOptions);
        manifest.sources("python", layout.python(), layout.classes(), optionsFile)
            // compiled with the Python sources, into the same output
            .sources("java", layout.java(), layout.classes(), optionsFile)
            // the tests compile into an output of their own, as the test pass does, against the processed classes
            .testSources("python", layout.pythonTests(), layout.testClasses(), testOptionsFile)
            .testSources("java", layout.javaTests(), layout.testClasses(), testOptionsFile);
        // what a reload recompiles, as pyronaut process decides it for the same setting
        if (Files.isDirectory(layout.python())) {
            manifest.set("compile.python.incremental-mode", layout.pythonIncrementalMode());
        }
        if (Files.isDirectory(layout.pythonTests())) {
            manifest.set("test.compile.python.incremental-mode", layout.pythonIncrementalMode());
        }
        manifest
            .roots("resources.config", layout.config())
            .roots("resources.other", layout.additional())
            .roots("test.resources.config", layout.testResources())
            .set("test.runner", PyronautTestRunner.ID)
            .set("test.reports", layout.reports().resolve("junit").toString())
            .set("test.html-report", layout.reports().toString())
            .set("test.html-report-path", layout.reportPath())
            // a port of its own, so that the report is served while pyronaut dev runs the application of the project,
            // its LiveReload server on the default port; -Dmicronaut.dev.livereload.port chooses another
            .set("livereload.port", String.valueOf(LIVERELOAD_PORT));
        if (!filter.isEmpty()) {
            manifest.set("test.filter", String.join(",", filter));
        }
        // the pytest engine's own reports, as the test command asks for them; the HTML report and the events are the
        // runtime's, which cover every engine and keep the results of the runs that came before, so the engine writes
        // its own beside the manifest, where they are not read
        String parameters = "test.parameters.";
        Path pytest = devDir.resolve("pytest");
        return manifest.set(parameters + "pytest.report.dir", layout.reports().toString())
            .set(parameters + "pytest.report.junit", layout.reports().resolve("junit.xml").toString())
            .set(parameters + "pytest.report.nodeid", layout.reports().resolve(".pyronaut-last-nodeid.txt").toString())
            .set(parameters + "pytest.report.html", pytest.resolve("index.html").toString())
            .set(parameters + "pytest.report.events", pytest.resolve("events.ndjson").toString())
            .write("test.properties", "Written by pyronaut test -t for the test mode of the micronaut-dev runtime");
    }

    /**
     * Turns the {@code --tests} selectors of the test command into the patterns of test mode, which match a test by
     * its class and method joined by a dot. The pytest engine names a test's class by its file's absolute path, so a
     * pytest selector, {@code tests/test_app.py::test_hello} or {@code test_app.py}, matches the end of that path, and
     * the test's name after a dot; any other selector, such as {@code com.example.*Test}, is a pattern as it is.
     *
     * @param selectors The selectors
     * @return The patterns
     */
    static List<String> filterPatterns(List<String> selectors) {
        Set<String> patterns = new LinkedHashSet<>();
        for (String selector : selectors) {
            String value = selector.strip();
            if (value.isEmpty()) {
                continue;
            }
            int node = value.indexOf("::");
            String file = node >= 0 ? value.substring(0, node) : value;
            if (node >= 0 || file.endsWith(".py")) {
                String path = file.replace('\\', '/');
                while (path.startsWith("./")) {
                    path = path.substring(2);
                }
                if (!path.endsWith(".py")) {
                    path = path + ".py";
                }
                // the engine names the file by its absolute path, with the platform's separator
                String pattern = (absoluteSelector(path) ? path : "*/" + path).replace('/', File.separatorChar);
                patterns.add(node >= 0 ? pattern + "." + value.substring(node + 2) : pattern);
            } else {
                patterns.add(value);
                if (value.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
                    patterns.add("*" + File.separator + value + ".py");
                }
            }
        }
        return List.copyOf(patterns);
    }

    static List<String> engines(PythonSettings.TestEngine engine) {
        return switch (engine) {
            case JUNIT -> List.of("junit-jupiter");
            case PYTEST -> List.of("pyronaut-pytest");
            case BOTH -> List.of("junit-jupiter", "pyronaut-pytest");
        };
    }

    private static String relative(Path root, Path path) {
        return path.startsWith(root) ? root.relativize(path).toString().replace('\\', '/') : path.toString();
    }

    private static boolean absoluteSelector(String path) {
        if (File.separatorChar == '\\') {
            return path.startsWith("//") || path.matches("[a-zA-Z]:/.*");
        }
        return path.startsWith("/");
    }

    /**
     * Where the project's sources, outputs and reports are.
     *
     * @param root The project directory
     * @param classes The processed classes
     * @param testClasses The tests' classes
     * @param python The Python sources
     * @param java The Java sources
     * @param pythonTests The Python tests
     * @param javaTests The Java tests
     * @param config The configuration directories
     * @param additional The additional resource directories
     * @param testResources The test resource directories
     * @param reports The test reports
     * @param reportPath The path the LiveReload server serves the live HTML report at
     * @param pythonBytecode Whether the build compiles Python modules to bytecode
     * @param pythonIncrementalMode What a reload recompiles, the setting of the project
     */
    record Layout(Path root,
                  Path classes,
                  Path testClasses,
                  Path python,
                  Path java,
                  Path pythonTests,
                  Path javaTests,
                  List<Path> config,
                  List<Path> additional,
                  List<Path> testResources,
                  Path reports,
                  String reportPath,
                  boolean pythonBytecode,
                  String pythonIncrementalMode) {

        static Layout of(Path root, ProjectModel model) {
            ProjectModel.Sources sources = model.settings().sources();
            PythonSettings python = PythonSettings.of(model);
            Path pyronautDir = root.resolve(DevReloadFiles.PYRONAUT_DIR);
            List<Path> additional = new ArrayList<>();
            for (String resource : sources.additionalResources()) {
                additional.add(DevReloadFiles.resolve(root, resource));
            }
            List<Path> testResources = new ArrayList<>();
            testResources.add(DevReloadFiles.resolve(root, sources.testResources()));
            for (String resource : sources.additionalTestResources()) {
                testResources.add(DevReloadFiles.resolve(root, resource));
            }
            return new Layout(root,
                pyronautDir.resolve(CLASSES_DIR),
                // test mode's own, beside its manifest: see prepare
                pyronautDir.resolve(DevReloadFiles.DEV_DIR).resolve(TEST_DIR).resolve(TEST_CLASSES_DIR),
                DevReloadFiles.resolve(root, python.sources()),
                DevReloadFiles.resolve(root, sources.java()),
                DevReloadFiles.resolve(root, python.testSources()),
                DevReloadFiles.resolve(root, sources.javaTest()),
                List.of(DevReloadFiles.resolve(root, sources.resources())),
                List.copyOf(additional),
                List.copyOf(testResources),
                pyronautDir.resolve(REPORTS_DIR),
                model.settings().test().reportPathOrDefault(),
                Boolean.TRUE.equals(python.bytecodeEnabled()),
                python.processor().pythonIncrementalMode());
        }
    }

    /**
     * The arguments the CLI passes: those of the test command that test mode supports.
     *
     * @param projectDir The project directory
     * @param tests The {@code --tests} selectors
     * @param verbose The loggers {@code --verbose} names, empty for every logger, null without {@code --verbose}
     */
    record Arguments(Path projectDir, List<String> tests, String verbose) {

        static Arguments parse(String[] args) {
            Path projectDir = Path.of(".");
            List<String> tests = new ArrayList<>();
            String verbose = null;
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg.equals("--project-dir") || arg.equals("--tests")) {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("Missing the value of " + arg);
                    }
                    String value = args[++i];
                    if (arg.equals("--tests")) {
                        tests.add(value);
                    } else {
                        projectDir = Path.of(value);
                    }
                } else if (arg.startsWith("--project-dir=")) {
                    projectDir = Path.of(arg.substring("--project-dir=".length()));
                } else if (arg.startsWith("--tests=")) {
                    tests.add(arg.substring("--tests=".length()));
                } else if (arg.equals("--verbose")) {
                    verbose = "";
                } else if (arg.startsWith("--verbose=")) {
                    verbose = arg.substring("--verbose=".length());
                } else if (!arg.equals("--debug-vm")) {
                    throw new IllegalArgumentException("pyronaut test -t does not support " + arg
                        + " on the JVM toolchain. Set tool.pyronaut.test.continuous = \"process\" to run it in a new process for every run.");
                }
            }
            return new Arguments(projectDir, List.copyOf(tests), verbose);
        }
    }
}
