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
package io.micronaut.pyronaut.processor;

import io.micronaut.pyronaut.config.model.PyprojectModel;
import io.micronaut.pyronaut.config.model.PyprojectModelException;
import io.micronaut.pyronaut.config.model.PyprojectModelReader;
import io.micronaut.pyronaut.config.terminal.Terminal;
import io.micronaut.pyronaut.config.terminal.TerminalInfo;
import io.micronaut.pyronaut.config.model.ExternalProjectLayout;
import io.micronaut.pyronaut.config.model.NativeProvidedJarResolver;
import io.micronaut.pyronaut.config.output.ProcessedOutputLock;
import io.micronaut.pyronaut.logback.PyronautLauncherLogging;
import io.micronaut.pyronaut.processor.report.StaticCompilationReportPage;
import io.micronaut.python.compiler.PythonIncrementalMode;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

/**
 * Entry point for {@code pyronaut-processor}.
 */
@CommandLine.Command(name = "pyronaut-processor", mixinStandardHelpOptions = true, description = "Process Python sources and generate Micronaut metadata")
public final class PyronautProcessorMain implements Callable<Integer> {
    static {
        if (System.getProperty("org.slf4j.simpleLogger.defaultLogLevel") == null) {
            System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
        }
    }

    private static final String DEFAULT_PYTHON_SRC = "src";
    private static final String DEFAULT_PYRONAUT_DIR = "__pyronaut__";
    private static final String DEFAULT_TARGET_DIR = "__pyronaut__/classes";
    private static final String RESOLVED_PROCESSOR_OPTIONS = "resolved-processor-options";
    private static final String RESOLVED_TEST_PROCESSOR_OPTIONS = "resolved-test-processor-options";
    private static final String DEFAULT_TEST_TARGET_DIR = "__pyronaut__/test-classes";
    private static final String DEFAULT_TEST_SOURCES_DIR = "__pyronaut__/test-sources";
    private static final String DEFAULT_INCREMENTAL_DIR = "__pyronaut__/incremental";
    private static final String APPLICATION_VFS_SRC = "META-INF/GRAALPY-VFS/micronaut-application/src";
    private static final String PYTHON_ENABLED_MARKER = "META-INF/pyronaut/python-enabled";
    private static final String DEFAULT_JAVA_SRC = "src-java";
    private static final String DEFAULT_TEST_PYTHON_SRC = "tests";
    private static final String DEFAULT_TEST_JAVA_SRC = "test-java";
    private static final String VERBOSE_HINT = "Re-run with --verbose for full diagnostics.";

    @CommandLine.Option(names = "--project-dir", defaultValue = ".", description = "Project directory containing pyproject.toml")
    Path projectDir = Path.of(".");

    @CommandLine.Option(names = "--python-src", defaultValue = DEFAULT_PYTHON_SRC, description = "Python source directory")
    Path pythonSrc = Path.of(DEFAULT_PYTHON_SRC);

    @CommandLine.Option(names = "--target-dir", defaultValue = DEFAULT_TARGET_DIR, description = "Target output directory")
    Path targetDir = Path.of(DEFAULT_TARGET_DIR);

    @CommandLine.Option(names = "--java-src", defaultValue = DEFAULT_JAVA_SRC, description = "Java source directory")
    Path javaSrc = Path.of(DEFAULT_JAVA_SRC);

    @CommandLine.Option(names = "--test-python-src", defaultValue = DEFAULT_TEST_PYTHON_SRC, description = "Test Python source directory")
    Path testPythonSrc = Path.of(DEFAULT_TEST_PYTHON_SRC);

    @CommandLine.Option(names = "--test-java-src", defaultValue = DEFAULT_TEST_JAVA_SRC, description = "Test Java source directory")
    Path testJavaSrc = Path.of(DEFAULT_TEST_JAVA_SRC);

    @CommandLine.Option(names = "--test-target-dir", defaultValue = DEFAULT_TEST_TARGET_DIR, description = "Test target output directory")
    Path testTargetDir = Path.of(DEFAULT_TEST_TARGET_DIR);

    @CommandLine.Option(names = "--annotation-processor-path", split = "${sys:path.separator}", description = "Override annotation processor classpath")
    List<Path> annotationProcessorPath;

    @CommandLine.Option(names = "--classpath", split = "${sys:path.separator}", description = "Override runtime classpath")
    List<Path> classpath;

    @CommandLine.Option(names = "--test-classpath", split = "${sys:path.separator}", description = "Override test classpath")
    List<Path> testClasspath;

    @CommandLine.Option(names = "--option", description = "Additional compiler option")
    List<String> options = List.of();

    @CommandLine.Option(names = "--progress", defaultValue = "auto", description = "Progress output mode: auto|on|off")
    String progress = "auto";

    @CommandLine.Option(names = "--terminal", hidden = true, description = "Terminal capabilities of the client when processing through the compiler daemon")
    String terminal;

    @CommandLine.Option(names = "--no-cache", description = "Bypass processor source cache reads/writes")
    boolean noCache;

    @CommandLine.Option(
        names = "--incremental",
        negatable = true,
        description = "Enable incremental Python and Java compilation"
    )
    Boolean incremental;

    @CommandLine.Option(
        names = "--daemon",
        negatable = true,
        description = "Use the persistent compiler daemon"
    )
    Boolean daemon;

    @CommandLine.Option(
        names = "--type-check",
        arity = "0..1",
        fallbackValue = "warn",
        description = "Check Python sources against the Java types they use: off|warn|error (the bare flag means warn)"
    )
    String typeCheck;

    @CommandLine.Option(names = "--no-type-check", description = "Switch type checking off for this invocation")
    boolean noTypeCheck;

    @CommandLine.Option(
        names = "--compile-static",
        arity = "0..1",
        fallbackValue = "annotated",
        description = "Compile Python method bodies to Java: off|annotated|all (the bare flag means annotated)"
    )
    String compileStatic;

    @CommandLine.Option(names = "--no-compile-static", description = "Switch static compilation off for this invocation")
    boolean noCompileStatic;

    @CommandLine.Option(
        names = "--compile-static-report",
        arity = "0..1",
        fallbackValue = "",
        description = "Directory the static compilation report is written to (default __pyronaut__/reports/static-compilation)"
    )
    String compileStaticReport;

    @CommandLine.Option(names = "--compile-static-strict", description = "Fail when an explicit CompileStatic cannot be honoured")
    boolean compileStaticStrict;

    @CommandLine.Option(names = "--daemon-server", hidden = true)
    Path daemonServerDirectory;

    @CommandLine.Option(names = "--daemon-token", hidden = true)
    String daemonToken;

    @CommandLine.Option(names = "--pass", defaultValue = "all", description = "Processing pass to run: all|main|test")
    String pass = "all";

    @CommandLine.Option(names = {"-v", "--verbose"}, description = "Verbose output with stacktraces on failures")
    boolean verbose;

    @CommandLine.Spec
    CommandLine.Model.CommandSpec commandSpec;

    private final PyprojectModelReader modelReader;
    private final PyronautCompilerExecutor compilerExecutor;
    private final boolean daemonRequest;

    public PyronautProcessorMain() {
        this(new PyprojectModelReader(), new PyronautCompilerExecutor.Default(), false);
    }

    PyronautProcessorMain(PyprojectModelReader modelReader, PyronautCompilerExecutor compilerExecutor) {
        this(modelReader, compilerExecutor, false);
    }

    PyronautProcessorMain(PyprojectModelReader modelReader,
                          PyronautCompilerExecutor compilerExecutor,
                          boolean daemonRequest) {
        this.modelReader = modelReader;
        this.compilerExecutor = compilerExecutor;
        this.daemonRequest = daemonRequest;
    }

    /**
     * The type checking and static compilation settings of this run: an explicit flag, else the
     * project model, else the defaults, as {@code --incremental} resolves.
     */
    ProcessorOptions.ProcessorSettings resolveSettings(Path root, ExternalProjectLayout externalLayout, PyprojectModel model) {
        requireNoContradictingFlags();
        PyprojectModel.Processor processor = model == null ? null : model.pyronaut().processor();
        PyprojectModel.TypeCheck configuredTypeCheck = processor == null || processor.typeCheck() == null ? PyprojectModel.TypeCheck.DEFAULT : processor.typeCheck();
        PyprojectModel.StaticCompilation configuredStatic = processor == null || processor.staticCompilation() == null ? PyprojectModel.StaticCompilation.DEFAULT : processor.staticCompilation();
        String typeCheckMode = selectMode(noTypeCheck, typeCheck, configuredTypeCheck.mode());
        if (!List.of("off", "warn", "error").contains(typeCheckMode)) {
            throw new IllegalArgumentException("Unknown --type-check mode [" + typeCheckMode + "]; expected off, warn or error");
        }
        String staticMode = selectMode(noCompileStatic, compileStatic, configuredStatic.mode());
        if (!List.of("off", "annotated", "all").contains(staticMode)) {
            throw new IllegalArgumentException("Unknown --compile-static mode [" + staticMode + "]; expected off, annotated or all");
        }
        Path report = staticCompilationReport(root, externalLayout, configuredStatic);
        boolean strict = compileStaticStrict || Boolean.TRUE.equals(configuredStatic.strict());
        return new ProcessorOptions.ProcessorSettings(
            typeCheckMode,
            staticMode,
            report.toAbsolutePath().normalize(),
            strict,
            noTypeCheck || "off".equals(typeCheck),
            noCompileStatic || "off".equals(compileStatic)
        );
    }

    private static void noteTheSilentTypeChecker(ProcessorOptions.ProcessorSettings settings) {
        if (settings.compilesStatically() && !settings.typeChecks()) {
            System.out.println("Static compilation runs the type checker silently; add --type-check to see why a method is not compiled.");
        }
    }

    private void requireNoContradictingFlags() {
        if (noTypeCheck && typeCheck != null) {
            throw new IllegalArgumentException("--type-check and --no-type-check cannot both be given");
        }
        if (noCompileStatic && compileStatic != null) {
            throw new IllegalArgumentException("--compile-static and --no-compile-static cannot both be given");
        }
    }

    private static String selectMode(boolean switchedOff, String flag, String configured) {
        if (switchedOff) {
            return "off";
        }
        return flag != null ? flag : configured;
    }

    private Path staticCompilationReport(Path root, ExternalProjectLayout externalLayout, PyprojectModel.StaticCompilation configuredStatic) {
        if (compileStaticReport != null && !compileStaticReport.isBlank()) {
            return root.resolve(compileStaticReport);
        }
        if (externalLayout != null && PyprojectModel.StaticCompilation.DEFAULT.report().equals(configuredStatic.report())) {
            // a Maven or Gradle project keeps the report with its other outputs, like the incremental cache
            return ExternalProjectLayout.outputDirectory(root).resolve("reports/static-compilation");
        }
        return root.resolve(configuredStatic.report());
    }

    @Override
    public Integer call() {
        if (daemonServerDirectory != null) {
            return CompilerDaemon.runServer(daemonServerDirectory, daemonToken);
        }
        if (System.getProperty("java.home") == null) {
            String javaHome = System.getenv("JAVA_HOME");
            if (javaHome == null) {
                System.err.println("Please specify JAVA_HOME environment variable");
                return PyronautProcessorExitCode.PRECONDITION_FAILED.code();
            }
            System.setProperty("java.home", javaHome);
        }
        Path root = projectDir.toAbsolutePath().normalize();
        Path mergedTestRoot = null;
        Path mergedExternalMainRoot = null;
        Path mergedExternalTestRoot = null;
        ProcessedOutputLock.Hold outputHold = null;
        try {
            ExternalProjectLayout externalLayout = ExternalProjectLayout.isExternal(root)
                ? ExternalProjectLayout.read(root) : null;
            PyprojectModel model = externalLayout == null ? modelReader.readFile(root.resolve(PyprojectModelReader.FILE_NAME)) : readExternalConfiguration(root, modelReader);
            boolean daemonEnabled = daemon != null
                ? daemon
                : model != null && Boolean.TRUE.equals(model.pyronaut().processor().daemon());
            CommandLine.ParseResult parseResult = commandSpec == null
                ? null
                : commandSpec.commandLine().getParseResult();
            if (daemonEnabled && !daemonRequest && parseResult != null) {
                try {
                    // The daemon has no terminal of its own; tell it about ours so
                    // its progress region renders here through the forwarded streams.
                    List<String> daemonArguments = new java.util.ArrayList<>(parseResult.originalArgs());
                    TerminalInfo clientTerminal = TerminalInfo.detect("auto");
                    if (terminal == null && clientTerminal.interactive()) {
                        daemonArguments.add("--terminal");
                        daemonArguments.add(clientTerminal.describe());
                    }
                    return CompilerDaemon.execute(
                        root,
                        daemonArguments
                    );
                } catch (CompilerDaemon.UnavailableException e) {
                    System.err.println("Compiler daemon unavailable; processing in the current process: " + e.getMessage());
                }
            }
            if (externalLayout == null) {
                // pyronaut dev and pyronaut test -t compile into the processed classes in process, and one of them may
                // run while the other processes the project before its launch: write them under the lock they take
                outputHold = lockOutputs(root, root.resolve(targetDir));
            }
            ProcessorProgressReporter.ProgressMode.fromCliValue(progress);
            ProcessingPass selectedPass = ProcessingPass.fromCliValue(pass);
            ProcessorOptions.ProcessorSettings settings = resolveSettings(root, externalLayout, model);
            noteTheSilentTypeChecker(settings);
            List<String> mainOptions = ProcessorOptions.resolve(root, model, options, false, settings);
            writeDevelopmentOptions(root, externalLayout, mainOptions);
            List<String> testOptions = ProcessorOptions.resolve(root, model, options, true, settings);
            ProcessorOptions.ProcessorSettings mainSettings = ProcessorOptions.ProcessorSettings.ofPass(mainOptions);
            ProcessorOptions.ProcessorSettings testSettings = ProcessorOptions.ProcessorSettings.ofPass(testOptions);
            if (externalLayout == null) {
                // and test mode compiles the tests in process with the options of the test pass
                writeResolvedOptions(root.resolve(DEFAULT_PYRONAUT_DIR).resolve(RESOLVED_TEST_PROCESSOR_OPTIONS), testOptions);
            }
            List<Path> pyronautProcessorSupport = externalProcessorSupportClasspath();

            List<Path> effectiveProcessorPath = resolveProcessorPath(root, externalLayout);
            if (externalLayout != null) {
                effectiveProcessorPath = appendDistinct(effectiveProcessorPath, pyronautProcessorSupport);
            }
            effectiveProcessorPath = filterNativeProvidedArtifacts(effectiveProcessorPath);

            Path resolvedMainPythonSrc = externalLayout == null
                ? resolveConfiguredPath(root, pythonSrc, DEFAULT_PYTHON_SRC, model.pyronaut().sources().python(), "--python-src")
                : ExternalProjectLayout.outputDirectory(root).resolve("external-python");
            if (externalLayout != null) {
                prepareExternalMergedSourceRoot(root, "external-python");
                mergePythonSourceTrees(List.of(root.resolve("src/main/python")), externalLayout.mainJavaSources(), resolvedMainPythonSrc);
            }
            Path resolvedMainJavaSrc = externalLayout == null
                ? resolveConfiguredPath(root, javaSrc, DEFAULT_JAVA_SRC, model.pyronaut().sources().java(), "--java-src")
                : firstOrEmpty(root, externalLayout.mainJavaSources());
            if (externalLayout != null) {
                mergedExternalMainRoot = prepareExternalMergedSourceRoot(root, "external-main-sources");
                resolvedMainJavaSrc = mergedExternalMainRoot;
                for (Path source : externalLayout.mainJavaSources()) {
                    mergeSourceTrees(source, mergedExternalMainRoot);
                }
            }
            Path resolvedMainTargetDir = externalLayout == null
                ? root.resolve(targetDir).normalize()
                : ExternalProjectLayout.outputDirectory(root).resolve("classes");

            Path resolvedTestPythonSrc = externalLayout == null
                ? resolveConfiguredPath(root, testPythonSrc, DEFAULT_TEST_PYTHON_SRC, model.pyronaut().sources().pythonTest(), "--test-python-src")
                : ExternalProjectLayout.outputDirectory(root).resolve("external-test-python");
            if (externalLayout != null) {
                prepareExternalMergedSourceRoot(root, "external-test-python");
                mergePythonSourceTrees(List.of(root.resolve("src/test/python")), externalLayout.testJavaSources(), resolvedTestPythonSrc);
            }
            Path resolvedTestJavaSrc = externalLayout == null
                ? resolveConfiguredPath(root, testJavaSrc, DEFAULT_TEST_JAVA_SRC, model.pyronaut().sources().javaTest(), "--test-java-src")
                : firstOrEmpty(root, externalLayout.testJavaSources());
            if (externalLayout != null) {
                mergedExternalTestRoot = prepareExternalMergedSourceRoot(root, "external-test-sources");
                resolvedTestJavaSrc = mergedExternalTestRoot;
                for (Path source : externalLayout.testJavaSources()) {
                    mergeSourceTrees(source, mergedExternalTestRoot);
                }
            }
            Path resolvedTestTargetDir = externalLayout == null
                ? root.resolve(testTargetDir).normalize()
                : ExternalProjectLayout.outputDirectory(root).resolve("test-classes");
            Path resolvedTestSourcesDir = externalLayout == null
                ? root.resolve(DEFAULT_TEST_SOURCES_DIR).normalize()
                : ExternalProjectLayout.outputDirectory(root).resolve("test-sources").normalize();
            Path resolvedCacheDir = (externalLayout == null
                ? root.resolve(DEFAULT_PYRONAUT_DIR)
                : ExternalProjectLayout.outputDirectory(root)).normalize();
            boolean compilePythonBytecode = model != null
                && Boolean.TRUE.equals(model.pyronaut().build().pythonBytecodeEnabled());
            boolean incrementalCompilation = !noCache && (incremental != null
                ? incremental
                : model != null && Boolean.TRUE.equals(model.pyronaut().processor().incremental()));
            String configuredPythonIncrementalMode = model == null
                ? "conservative"
                : model.pyronaut().processor().pythonIncrementalMode();
            PythonIncrementalMode pythonIncrementalMode = PythonIncrementalMode.valueOf(
                configuredPythonIncrementalMode.toUpperCase(Locale.ROOT)
            );
            Path incrementalRoot = externalLayout == null ? root.resolve(DEFAULT_INCREMENTAL_DIR) : ExternalProjectLayout.outputDirectory(root).resolve("incremental");
            Path mainIncrementalCache = incrementalRoot.resolve("main").normalize();
            Path testIncrementalCache = incrementalRoot.resolve("test").normalize();
            ProcessorSourceCache.DigestCache sharedInputCache = ProcessorSourceCache.DigestCache.load(
                resolvedCacheDir.resolve("processor.inputs")
            );

            String mainStatus;
            String testStatus;
            try (ProcessorProgressReporter progressReporter = ProcessorProgressReporter.create(progress, terminal)) {
                if (selectedPass.includesMain()) {
                    List<Path> effectiveClasspath = resolveRuntimeClasspath(root, externalLayout);
                    if (externalLayout != null) {
                        effectiveClasspath = appendDistinct(effectiveClasspath, pyronautProcessorSupport);
                    }

                    progressReporter.startPass("main", incrementalCompilation, mainSettings.describe());
                    long mainSourceCount;

                    String mainFingerprint = null;
                    if (!noCache) {
                        ProcessorSourceCache.InputSnapshot snapshot = ProcessorSourceCache.snapshot(
                            resolvedMainPythonSrc,
                            resolvedMainJavaSrc,
                            effectiveProcessorPath,
                            effectiveClasspath,
                            compilePythonBytecode,
                            incrementalCompilation,
                            configuredPythonIncrementalMode,
                            mainOptions,
                            sharedInputCache,
                            null
                        );
                        mainSourceCount = snapshot.sourceCount();
                        mainFingerprint = snapshot.fingerprint();
                    } else {
                        mainSourceCount = ProcessorSourceCache.countSources(resolvedMainPythonSrc, ".py")
                            + ProcessorSourceCache.countSources(resolvedMainJavaSrc, ".java");
                    }
                    clearStaticCompilationReportsWithoutSources(root, resolvedCacheDir, "main", mainSourceCount);
                    if (!noCache
                        && ProcessorSourceCache.cacheHit(
                            resolvedCacheDir,
                            ProcessorSourceCache.MAIN_HASH_FILE,
                            mainFingerprint,
                            resolvedMainTargetDir,
                            incrementalCompilation || compilePythonBytecode,
                            compilePythonBytecode
                        )) {
                        progressReporter.cacheHit("main", mainSourceCount);
                        // the decisions are those of the last compilation, but its page may be missing
                        renderMissingStaticCompilationReportPage(root, resolvedCacheDir, "main", mainOptions, progressReporter);
                        mainStatus = "cache hit";
                    } else {
                        if (noCache) {
                            progressReporter.cacheBypass("main", mainSourceCount);
                        }
                        ProcessorSourceCache.invalidate(
                            resolvedCacheDir,
                            ProcessorSourceCache.MAIN_HASH_FILE
                        );
                        if (!incrementalCompilation) {
                            prepareGeneratedOutputDirectory(resolvedMainTargetDir);
                            deleteTree(mainIncrementalCache);
                        }
                        Path mainReport = ProcessorOptions.staticCompilationReport(mainOptions);
                        StaticCompilationReports.DecisionsState mainReportBefore = StaticCompilationReports.stateOf(mainReport);
                        compilerExecutor.compile(new PyronautCompilerExecutor.CompileRequest(
                            resolvedMainPythonSrc,
                            resolvedMainJavaSrc,
                            resolvedMainTargetDir,
                            effectiveProcessorPath,
                            effectiveClasspath,
                            compilePythonBytecode,
                            incrementalCompilation,
                            pythonIncrementalMode,
                            mainIncrementalCache,
                            mainOptions,
                            plan -> progressReporter.incrementalPlan(
                                "main",
                                root,
                                mainSourceCount,
                                plan
                            )
                        ));
                        if (!noCache) {
                            ProcessorSourceCache.writeHash(
                                resolvedCacheDir,
                                ProcessorSourceCache.MAIN_HASH_FILE,
                                mainFingerprint,
                                incrementalCompilation || compilePythonBytecode ? resolvedMainTargetDir : null
                            );
                        }
                        progressReporter.finishPass("main", mainSourceCount);
                        StaticCompilationSummary.report(progressReporter, mainSettings.passReportDirectory());
                        renderStaticCompilationReport(mainOptions, progressReporter, false);
                        recordStaticCompilationReport(root, resolvedCacheDir, "main", mainSourceCount, mainReport, mainReportBefore,
                            ProcessorSourceCache.MAIN_HASH_FILE);
                        mainStatus = "processed";
                    }
                    if (externalLayout != null) {
                        writeExternalRuntimeMetadata(resolvedMainTargetDir, ProcessorSourceCache.countSources(resolvedMainPythonSrc, ".py") > 0);
                    }
                } else {
                    mainStatus = "skipped";
                }

                if (selectedPass.includesTest()) {
                    List<Path> effectiveTestClasspath = resolveTestClasspath(root, externalLayout, resolvedMainTargetDir);
                    if (externalLayout != null) {
                        // Test sources can contain the generated Pyronaut
                        // application entry point too. Keep the Python
                        // annotation types compiler-only, just as for the
                        // main pass, without persisting them in the runtime
                        // test classpath.
                        effectiveTestClasspath = appendDistinct(effectiveTestClasspath, pyronautProcessorSupport);
                    }

                    mergedTestRoot = externalLayout == null
                        ? prepareExternalMergedSourceRoot(root, "test-merged-sources")
                        : prepareExternalMergedSourceRoot(root, "external-test-merged-sources");
                    Path mergedTestPythonSrc = mergedTestRoot.resolve("python");
                    Path mergedTestJavaSrc = mergedTestRoot.resolve("java");
                    mergeSourceTrees(resolvedMainPythonSrc, resolvedTestPythonSrc, mergedTestPythonSrc);
                    if (externalLayout == null) {
                        mergeSourceTrees(resolvedMainJavaSrc, resolvedTestJavaSrc, mergedTestJavaSrc);
                    } else {
                        mergeSourceTrees(resolvedTestJavaSrc, mergedTestJavaSrc);
                    }

                    progressReporter.startPass("test", incrementalCompilation, testSettings.describe());
                    long testSourceCount;
                    ProcessorSourceCache.InputSnapshot testSnapshot = null;
                    if (!noCache && (Files.isDirectory(mergedTestPythonSrc) || Files.isDirectory(mergedTestJavaSrc))) {
                        testSnapshot = ProcessorSourceCache.snapshot(
                            mergedTestPythonSrc,
                            mergedTestJavaSrc,
                            effectiveProcessorPath,
                            effectiveTestClasspath,
                            compilePythonBytecode,
                            incrementalCompilation,
                            configuredPythonIncrementalMode,
                            testOptions,
                            sharedInputCache,
                            null
                        );
                        testSourceCount = testSnapshot.sourceCount();
                    } else {
                        testSourceCount = ProcessorSourceCache.countSources(mergedTestPythonSrc, ".py")
                            + ProcessorSourceCache.countSources(mergedTestJavaSrc, ".java");
                    }
                    if (testSourceCount == 0L) {
                        ProcessorSourceCache.invalidate(
                            resolvedCacheDir,
                            ProcessorSourceCache.TEST_HASH_FILE
                        );
                        prepareGeneratedOutputDirectory(resolvedTestTargetDir);
                        deleteTree(testIncrementalCache);
                        syncProcessedTestSources(resolvedTestTargetDir, resolvedTestSourcesDir, resolvedTestPythonSrc);
                        StaticCompilationReports.clear(root, resolvedCacheDir, "test");
                        progressReporter.noSources("test");
                        testStatus = "no sources";
                    } else {
                        String testFingerprint = testSnapshot == null ? null : testSnapshot.fingerprint();
                        if (!noCache
                            && ProcessorSourceCache.cacheHit(
                                resolvedCacheDir,
                                ProcessorSourceCache.TEST_HASH_FILE,
                                testFingerprint,
                                resolvedTestTargetDir,
                                incrementalCompilation || compilePythonBytecode,
                                compilePythonBytecode
                            )) {
                            syncProcessedTestSources(resolvedTestTargetDir, resolvedTestSourcesDir, resolvedTestPythonSrc);
                            progressReporter.cacheHit("test", testSourceCount);
                            renderMissingStaticCompilationReportPage(root, resolvedCacheDir, "test", testOptions, progressReporter);
                            testStatus = "cache hit";
                        } else {
                            if (noCache) {
                                progressReporter.cacheBypass("test", testSourceCount);
                            }
                            ProcessorSourceCache.invalidate(
                                resolvedCacheDir,
                                ProcessorSourceCache.TEST_HASH_FILE
                            );
                            if (!incrementalCompilation) {
                                prepareGeneratedOutputDirectory(resolvedTestTargetDir);
                                deleteTree(testIncrementalCache);
                            }
                            Path testReport = ProcessorOptions.staticCompilationReport(testOptions);
                            StaticCompilationReports.DecisionsState testReportBefore = StaticCompilationReports.stateOf(testReport);
                            compilerExecutor.compile(new PyronautCompilerExecutor.CompileRequest(
                                mergedTestPythonSrc,
                                mergedTestJavaSrc,
                                resolvedTestTargetDir,
                                effectiveProcessorPath,
                                effectiveTestClasspath,
                                compilePythonBytecode,
                                incrementalCompilation,
                                pythonIncrementalMode,
                                testIncrementalCache,
                                testOptions,
                                plan -> progressReporter.incrementalPlan(
                                    "test",
                                    root,
                                    testSourceCount,
                                    plan
                                )
                            ));
                            if (!noCache) {
                                ProcessorSourceCache.writeHash(
                                    resolvedCacheDir,
                                    ProcessorSourceCache.TEST_HASH_FILE,
                                    testFingerprint,
                                    incrementalCompilation || compilePythonBytecode ? resolvedTestTargetDir : null
                                );
                            }
                            syncProcessedTestSources(resolvedTestTargetDir, resolvedTestSourcesDir, resolvedTestPythonSrc);
                            progressReporter.finishPass("test", testSourceCount);
                            StaticCompilationSummary.report(progressReporter, testSettings.passReportDirectory());
                            renderStaticCompilationReport(testOptions, progressReporter, false);
                            recordStaticCompilationReport(root, resolvedCacheDir, "test", testSourceCount, testReport, testReportBefore,
                                ProcessorSourceCache.TEST_HASH_FILE);
                            testStatus = "processed";
                        }
                    }
                    if (externalLayout != null) {
                        writeExternalRuntimeMetadata(resolvedTestTargetDir, ProcessorSourceCache.countSources(mergedTestPythonSrc, ".py") > 0);
                    }
                } else {
                    testStatus = "skipped";
                }

                progressReporter.complete(mainStatus, testStatus);
            }
            if (!noCache) {
                sharedInputCache.store(resolvedCacheDir.resolve("processor.inputs"));
            }
            return PyronautProcessorExitCode.SUCCESS.code();
        } catch (PyronautProcessorException e) {
            System.err.println(e.getMessage());
            return PyronautProcessorExitCode.PRECONDITION_FAILED.code();
        } catch (PyprojectModelException e) {
            System.err.println(e.getMessage());
            return PyronautProcessorExitCode.CONFIG_ERROR.code();
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return PyronautProcessorExitCode.USAGE_ERROR.code();
        } catch (RuntimeException e) {
            System.err.println("Processing failed: " + e.getMessage());
            if (verbose) {
                e.printStackTrace(System.err);
            } else {
                System.err.println(VERBOSE_HINT);
            }
            return PyronautProcessorExitCode.PROCESSING_ERROR.code();
        } catch (Exception e) {
            System.err.println("Unexpected processor failure: " + e.getMessage());
            if (verbose) {
                e.printStackTrace(System.err);
            } else {
                System.err.println(VERBOSE_HINT);
            }
            return PyronautProcessorExitCode.INTERNAL_ERROR.code();
        } finally {
            cleanupTemporaryDirectory(mergedTestRoot);
            if (outputHold != null) {
                outputHold.close();
            }
        }
    }

    /**
     * Takes the lock of the processed classes, which the development runtime holds while it compiles into them: that of
     * {@code __pyronaut__/classes}, which also guards the processor's state beside it, the fingerprints, incremental
     * state and resolved options, and that of a {@code --target-dir} elsewhere too. Both are taken in the order of their
     * lock files' paths, as every Pyronaut process takes them, so that two projects each processing into the other's
     * classes never wait for each other.
     *
     * @param root The project directory
     * @param target The main pass's output
     * @return The hold of both
     * @throws IOException if a lock cannot be taken
     */
    static ProcessedOutputLock.Hold lockOutputs(Path root, Path target) throws IOException {
        Path standard = root.resolve(DEFAULT_TARGET_DIR).toAbsolutePath().normalize();
        Path output = target.toAbsolutePath().normalize();
        return ProcessedOutputLock.lockAll(List.of(standard, output), () -> System.err.println(
            "Another Pyronaut process, pyronaut dev, pyronaut test -t or pyronaut process, is compiling into the "
                + "processed classes: waiting for it"));
    }

    static List<Path> filterNativeProvidedArtifacts(List<Path> paths) {
        Set<String> artifactIds = new HashSet<>();
        NativeProvidedJarResolver.providedArtifactCoordinates().stream()
            .map(value -> value.substring(value.lastIndexOf(':') + 1))
            .forEach(artifactIds::add);
        if (artifactIds.isEmpty()) {
            return paths;
        }
        return paths.stream()
            .filter(path -> artifactIds.stream().noneMatch(artifactId -> isArtifact(path, artifactId)))
            .toList();
    }

    private static boolean isArtifact(Path path, String artifactId) {
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        return name.startsWith(artifactId + "-") && name.endsWith(".jar");
    }

    /**
     * Removes the static compilation reports the earlier compilations of a pass wrote when it has no sources now, so
     * that they are not shown as the current ones.
     *
     * @param projectDirectory The project directory
     * @param stateDirectory   The directory of the processor's state
     * @param pass             The pass, {@code main} or {@code test}
     * @param sourceCount      The number of sources of the pass
     */
    private static void clearStaticCompilationReportsWithoutSources(Path projectDirectory,
                                                                    Path stateDirectory,
                                                                    String pass,
                                                                    long sourceCount) {
        if (sourceCount == 0L) {
            StaticCompilationReports.clear(projectDirectory, stateDirectory, pass);
        }
    }

    /**
     * Renders the page of the report of a pass's last compilation when it is missing or stale, and records it with
     * that report. A page that cannot be recorded is removed again, so that it is not left behind by the report.
     *
     * @param projectDirectory The project directory
     * @param stateDirectory   The directory of the processor's state
     * @param pass             The pass, {@code main} or {@code test}
     * @param options          The options of the pass
     * @param progressReporter Where the page is announced
     */
    private static void renderMissingStaticCompilationReportPage(Path projectDirectory,
                                                                 Path stateDirectory,
                                                                 String pass,
                                                                 List<String> options,
                                                                 ProcessorProgressReporter progressReporter) {
        Path html = renderStaticCompilationReport(options, progressReporter, true);
        if (html != null && !StaticCompilationReports.recordPage(projectDirectory, stateDirectory, pass, html.getParent())) {
            // a page left unrecorded would outlive its report: the next run renders it again and records it
            try {
                Files.deleteIfExists(html);
            } catch (IOException e) {
                System.err.println("Unable to remove the unrecorded static compilation report page " + html + ": " + e.getMessage());
            }
        }
    }

    /**
     * Records the static compilation report a compilation of a pass wrote, its page included. A pass without sources records none: the
     * compiler writes no report then, and one in its directory is another's. When the record cannot be written, the
     * pass's fingerprint is dropped, so that the next run compiles again and records the report.
     *
     * @param projectDirectory The project directory
     * @param stateDirectory  The directory of the processor's state
     * @param pass            The pass, {@code main} or {@code test}
     * @param sourceCount     The number of sources of the pass
     * @param reportDirectory The report directory the pass's options name, or {@code null}
     * @param before          The decisions in the directory before the compilation
     * @param hashFile        The file of the pass's fingerprint
     */
    private static void recordStaticCompilationReport(Path projectDirectory,
                                                      Path stateDirectory,
                                                      String pass,
                                                      long sourceCount,
                                                      Path reportDirectory,
                                                      StaticCompilationReports.DecisionsState before,
                                                      String hashFile) {
        if (sourceCount > 0L && !StaticCompilationReports.recordWritten(projectDirectory, stateDirectory, pass, reportDirectory, before)) {
            ProcessorSourceCache.invalidate(stateDirectory, hashFile);
        }
    }

    /**
     * Renders the page of the static compilation report when the pass wrote one. A page that cannot be rendered is
     * reported, and leaves the result of the compilation as it is.
     *
     * @param options          The options of the pass
     * @param progressReporter Where the page is announced
     * @param onlyIfStale      Whether the pass compiled nothing, so that the page is rendered only when it is missing or
     *                         older than the decisions
     * @return The page written, or {@code null} when none was
     */
    static Path renderStaticCompilationReport(List<String> options, ProcessorProgressReporter progressReporter, boolean onlyIfStale) {
        Path directory = ProcessorOptions.staticCompilationReport(options);
        if (directory == null) {
            return null;
        }
        try {
            Path html = onlyIfStale ? StaticCompilationReportPage.writeIfStale(directory) : StaticCompilationReportPage.write(directory);
            if (html != null) {
                progressReporter.staticCompilationReport(html);
            }
            return html;
        } catch (IOException e) {
            System.err.println("Unable to render the static compilation report in " + directory + ": " + e.getMessage());
            return null;
        }
    }

    public static void main(String[] args) {
        Terminal.notifyLaunched();
        PyronautLauncherLogging.initialize();
        int exitCode = new CommandLine(new PyronautProcessorMain()).execute(args);
        System.exit(exitCode);
    }

    private Path resolveConfiguredPath(Path root,
                                       Path cliValue,
                                       String defaultValue,
                                       String configuredValue,
                                       String optionName) {
        if (isExplicitlyConfigured(optionName)) {
            return root.resolve(cliValue).normalize();
        }
        if (Path.of(defaultValue).equals(cliValue)) {
            return root.resolve(configuredValue).normalize();
        }
        return root.resolve(cliValue).normalize();
    }

    private static Path firstOrEmpty(Path root, List<Path> paths) {
        return paths == null || paths.isEmpty() ? ExternalProjectLayout.outputDirectory(root).resolve("external-java") : paths.get(0);
    }

    private List<Path> resolveProcessorPath(Path root, ExternalProjectLayout externalLayout) {
        if (annotationProcessorPath != null && !annotationProcessorPath.isEmpty()) {
            return annotationProcessorPath;
        }
        if (externalLayout != null) {
            return externalLayout.annotationProcessorClasspath().isEmpty()
                ? externalLayout.buildClasspath()
                : externalLayout.annotationProcessorClasspath();
        }
        return ClasspathManifestReader.read(
            root.resolve(DEFAULT_PYRONAUT_DIR).resolve("resolved-build-dependencies"),
            "Missing build scope cache. Run pyronaut install first"
        );
    }

    private List<Path> resolveRuntimeClasspath(Path root, ExternalProjectLayout externalLayout) {
        if (classpath != null && !classpath.isEmpty()) {
            return classpath;
        }
        if (externalLayout != null) {
            return externalLayout.runtimeClasspath();
        }
        return ClasspathManifestReader.read(
            root.resolve(DEFAULT_PYRONAUT_DIR).resolve("resolved-runtime-dependencies"),
            "Missing runtime scope cache. Run pyronaut install first"
        );
    }

    private List<Path> resolveTestClasspath(Path root, ExternalProjectLayout externalLayout, Path mainClasses) {
        if (testClasspath != null && !testClasspath.isEmpty()) {
            return testClasspath;
        }
        if (externalLayout != null) {
            return externalTestClasspath(externalLayout, mainClasses);
        }
        return ClasspathManifestReader.read(
            root.resolve(DEFAULT_PYRONAUT_DIR).resolve("resolved-test-dependencies"),
            "Missing test scope cache. Run pyronaut install first"
        );
    }

    private static List<Path> externalTestClasspath(ExternalProjectLayout layout, Path mainClasses) {
        List<Path> classpath = new ArrayList<>(layout.testClasspath());
        if (Files.exists(mainClasses)) {
            classpath.add(mainClasses);
        }
        return classpath;
    }

    private static PyprojectModel readExternalConfiguration(Path root, PyprojectModelReader reader) {
        Path projectToml = root.resolve("project.toml");
        return Files.isRegularFile(projectToml) ? reader.readProjectToml(projectToml) : null;
    }

    private static List<Path> externalProcessorSupportClasspath() {
        String classpath = System.getProperty("pyronaut.dev.compiler.class.path", "")
            + java.io.File.pathSeparator
            + System.getProperty("java.class.path", "");
        if (classpath.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
            .map(Path::of)
            .filter(path -> {
                String name = path.getFileName() == null ? "" : path.getFileName().toString();
                return name.startsWith("micronaut-context-python-")
                    || name.startsWith("micronaut-inject-python-")
                    || name.startsWith("python-language-")
                    || name.startsWith("micronaut-python-");
            })
            .toList();
    }

    private static List<Path> appendDistinct(List<Path> first, List<Path> second) {
        List<Path> result = new ArrayList<>(first);
        for (Path path : second) {
            if (!result.contains(path)) {
                result.add(path);
            }
        }
        return result;
    }

    private static Path prepareExternalMergedSourceRoot(Path root, String name) {
        Path base = ExternalProjectLayout.isExternal(root) ? ExternalProjectLayout.outputDirectory(root) : root.resolve(DEFAULT_PYRONAUT_DIR);
        Path directory = base.resolve(name).normalize();
        deleteTree(directory);
        try {
            Files.createDirectories(directory);
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed to create external source directory: " + directory, e);
        }
        return directory;
    }

    private boolean isExplicitlyConfigured(String optionName) {
        return commandSpec != null
            && commandSpec.commandLine() != null
            && commandSpec.commandLine().getParseResult() != null
            && commandSpec.commandLine().getParseResult().hasMatchedOption(optionName);
    }

    private static void mergeSourceTrees(Path primarySource, Path overlaySource, Path targetDirectory) {
        copyTree(primarySource, targetDirectory);
        copyTree(overlaySource, targetDirectory);
    }

    private static void mergeSourceTrees(Path source, Path targetDirectory) {
        copyTree(source, targetDirectory);
    }

    private static void mergePythonSourceTrees(List<Path> conventionalSources, List<Path> externalSources, Path targetDirectory) {
        for (Path source : conventionalSources) {
            copyPythonFiles(source, targetDirectory);
        }
        for (Path source : externalSources) {
            copyPythonFiles(source, targetDirectory);
        }
    }

    private static void writeExternalRuntimeMetadata(Path targetDirectory, boolean pythonEnabled) {
        try {
            Path marker = targetDirectory.resolve(PYTHON_ENABLED_MARKER);
            if (pythonEnabled) {
                Files.createDirectories(marker.getParent());
                Files.writeString(marker, "");
            } else {
                Files.deleteIfExists(marker);
            }
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed to write external Python runtime metadata", e);
        }
    }

    private static void prepareGeneratedOutputDirectory(Path targetDirectory) {
        deleteTree(targetDirectory);
        try {
            Files.createDirectories(targetDirectory);
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed to create generated output directory: " + targetDirectory, e);
        }
    }

    private static void syncProcessedTestSources(Path testTargetDir, Path testSourcesDir, Path originalTestSourceDir) {
        deleteTree(testSourcesDir);
        Path generatedSources = testTargetDir.resolve(APPLICATION_VFS_SRC).normalize();
        if (!Files.isDirectory(generatedSources) || !Files.isDirectory(originalTestSourceDir)) {
            try {
                Files.createDirectories(testSourcesDir);
            } catch (Exception e) {
                throw new PyronautProcessorException("Failed to create processed test sources directory: " + testSourcesDir, e);
            }
            return;
        }
        try (Stream<Path> paths = Files.walk(originalTestSourceDir)) {
            paths.filter(Files::isRegularFile)
                .filter(path -> path.toString().endsWith(".py"))
                .forEach(path -> {
                    Path relative = originalTestSourceDir.relativize(path);
                    Path generatedPath = generatedSources.resolve(relative).normalize();
                    if (Files.isRegularFile(generatedPath)) {
                        copyProcessedTestModule(generatedPath, testSourcesDir.resolve(relative));
                    }
                });
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed to mirror processed test sources from: " + generatedSources, e);
        }
    }

    private static void copyProcessedTestModule(Path source, Path target) {
        try {
            Files.createDirectories(target.getParent());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            Path cacheDirectory = source.resolveSibling("__pycache__");
            if (!Files.isDirectory(cacheDirectory)) {
                return;
            }
            String fileName = source.getFileName().toString();
            String prefix = fileName.substring(0, fileName.length() - 3) + ".";
            try (Stream<Path> paths = Files.list(cacheDirectory)) {
                paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().startsWith(prefix))
                    .filter(path -> path.getFileName().toString().endsWith(".pyc"))
                    .forEach(path -> copyFile(path, target.resolveSibling("__pycache__").resolve(path.getFileName())));
            }
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed copying processed test module " + source + " to " + target, e);
        }
    }

    private static void copyTree(Path sourceDirectory, Path targetDirectory) {
        if (!Files.isDirectory(sourceDirectory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(sourceDirectory)) {
            paths.forEach(path -> {
                try {
                    Path relative = sourceDirectory.relativize(path);
                    Path targetPath = targetDirectory.resolve(relative);
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(targetPath);
                    } else {
                        Path parent = targetPath.getParent();
                        if (parent != null) {
                            Files.createDirectories(parent);
                        }
                        copyFile(path, targetPath);
                    }
                } catch (Exception e) {
                    throw new PyronautProcessorException("Failed to merge source tree from: " + sourceDirectory, e);
                }
            });
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed walking source tree: " + sourceDirectory, e);
        }
    }

    private static void copyPythonFiles(Path sourceDirectory, Path targetDirectory) {
        if (!Files.isDirectory(sourceDirectory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(sourceDirectory)) {
            paths.filter(Files::isRegularFile)
                .filter(path -> path.toString().endsWith(".py"))
                .forEach(path -> {
                    Path relative = sourceDirectory.relativize(path);
                    copyFile(path, targetDirectory.resolve(relative));
                });
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed to merge Python source tree from: " + sourceDirectory, e);
        }
    }

    private static void copyFile(Path source, Path target) {
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed copying " + source + " to " + target, e);
        }
    }

    private static void deleteTree(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception e) {
                    throw new PyronautProcessorException("Failed deleting path: " + path, e);
                }
            });
        } catch (PyronautProcessorException e) {
            throw e;
        } catch (Exception e) {
            throw new PyronautProcessorException("Failed walking path: " + directory, e);
        }
    }

    private enum ProcessingPass {
        ALL,
        MAIN,
        TEST;

        static ProcessingPass fromCliValue(String value) {
            if (value == null || value.isBlank()) {
                return ALL;
            }
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "all" -> ALL;
                case "main" -> MAIN;
                case "test" -> TEST;
                default -> throw new IllegalArgumentException("Invalid value for --pass. Use all|main|test");
            };
        }

        boolean includesMain() {
            return this == ALL || this == MAIN;
        }

        boolean includesTest() {
            return this == ALL || this == TEST;
        }
    }

    private void cleanupTemporaryDirectory(Path temporaryDirectory) {
        if (temporaryDirectory == null || !Files.exists(temporaryDirectory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(temporaryDirectory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception e) {
                    throw new PyronautProcessorException("Failed deleting temporary path: " + path, e);
                }
            });
        } catch (PyronautProcessorException e) {
            if (verbose) {
                e.printStackTrace(System.err);
            }
        } catch (Exception e) {
            if (verbose) {
                e.printStackTrace(System.err);
            }
        }
    }

    /**
     * Development mode compiles in process with the options the main pass of a Pyronaut project uses.
     */
    private static void writeDevelopmentOptions(Path root, ExternalProjectLayout externalLayout, List<String> mainOptions) {
        if (externalLayout == null) {
            writeResolvedOptions(root.resolve(DEFAULT_PYRONAUT_DIR).resolve(RESOLVED_PROCESSOR_OPTIONS), mainOptions);
        }
    }

    private static void writeResolvedOptions(Path file, List<String> options) {
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, options, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new PyronautProcessorException("Failed writing " + file, e);
        }
    }
}
