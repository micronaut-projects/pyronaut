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

import io.micronaut.core.util.NativeImageUtils;
import io.micronaut.dev.DevRuntime;
import io.micronaut.dev.MicronautDevMain;
import io.micronaut.dev.compile.SourceCompiler;
import io.micronaut.dev.compile.SourceKind;
import io.micronaut.dev.loader.DevClassLoader;
import io.micronaut.dev.manifest.DevManifest;
import io.micronaut.dev.manifest.ResourceRoot;
import io.micronaut.pyronaut.config.model.PyprojectModel;
import io.micronaut.pyronaut.config.output.ProcessedOutputLock;
import io.micronaut.pyronaut.run.PyronautRunMain;


import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Development mode: the application runs in the reloading development runtime
 * of {@code micronaut-dev}, which watches the Python and Java sources and the configuration,
 * compiles what changed in process with the Pyronaut compiler, and starts the application again in a
 * new class loader generation, without a new JVM. The runtime jars, the GraalPy engine and what the
 * runtime retains stay loaded.
 *
 * <p>The project's dependencies are the parent tier; the processed classes are the reloadable tier,
 * and the configuration directories are read live. A change to the dependencies needs a new process,
 * which the CLI starts when {@code pyproject.toml} changes.</p>
 *
 * <p>On the JVM toolchain {@code micronaut-dev} is on the classpath only when the CLI runs this mode,
 * which puts this module's jar beside the run command's classpath, and the run command loads this class
 * by name, so that the production launcher does not depend on {@code micronaut-dev}. The native
 * {@code pyronaut-dev} image holds {@code micronaut-dev} and creates this class directly
 * ({@link PyronautDevRun}): the image is the parent tier, and each generation's classes are defined at
 * runtime by GraalVM's runtime class loading. A native image never unloads them, so there the runtime
 * keeps a generation budget ({@code micronaut.dev.max-generations}) and exits with
 * {@link MicronautDevMain#RELAUNCH} when it is spent, for the CLI to start the process again.</p>
 *
 * <p>On the JVM toolchain the CLI launches the process with {@code micronaut-dev} as its Java agent, and a change to
 * method bodies alone is applied in place: the JVM redefines the classes, those statically compiled from Python too,
 * and the Python modules that changed with them are patched. A native image has no such agent.</p>
 */
public final class PyronautDevReload extends MicronautDevMain implements PyronautRunMain.DevelopmentRuntime {

    static final String RELAUNCH_MARKER = "relaunch";
    private static final String RELAUNCH_MARKER_ENV = "PYRONAUT_DEV_RELAUNCH_MARKER";

    private static final String MAIN_CLASS = "pyronaut_application.PyronautMain";
    private static final String MAIN_PASS = "main";

    private ClassLoader parent;
    private Path generations;
    private Path relaunchMarker;
    private Callable<Boolean> launcher;

    /**
     * Created by name by {@link PyronautRunMain}.
     */
    public PyronautDevReload() {
        // the state of a run is set by start, which the run command calls next
    }

    /**
     * Starts the application in the development runtime, returning once the first generation started.
     *
     * @param root The project directory
     * @param layout The layout the run command resolved
     * @param model The project model
     * @param appArgs The application's arguments
     * @param launcher Starts the application in a generation, its loader the thread context loader
     * @throws IOException if the manifest cannot be written
     */
    @Override
    public void start(Path root,
                      PyronautRunMain.ResolvedProjectLayout layout,
                      PyprojectModel model,
                      List<String> appArgs,
                      Callable<Boolean> launcher) throws IOException {
        Path classes = layout.processedClassesRoot().toAbsolutePath().normalize();
        PyprojectModel.Sources sources = model.pyronaut().sources();
        Path python = DevReloadFiles.resolve(root, sources.python());
        Path java = DevReloadFiles.resolve(root, sources.java());
        Set<Path> additionalResources = new LinkedHashSet<>();
        for (String resource : sources.additionalResources()) {
            additionalResources.add(DevReloadFiles.resolve(root, resource));
        }
        Tiers tiers = tiers(layout.classpathUrls(), classes, additionalResources);
        // dev mode runs with the test resource directories too, which the run command's layout leaves out: the
        // development runtime must watch them for an edit to dev-only configuration to take effect
        List<Path> config = withDirectory(tiers.config(), DevReloadFiles.resolve(root, sources.testResources()));
        List<Path> additional = tiers.additional();
        for (String resource : sources.additionalTestResources()) {
            additional = withDirectory(additional, DevReloadFiles.resolve(root, resource));
        }
        List<Path> runtime = tiers.runtime();
        ClassLoader launcherLoader = PyronautDevReload.class.getClassLoader();
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        if (context != null && context.getParent() != null) {
            // the parent the run command gave the project's loader
            launcherLoader = context.getParent();
        }
        URL[] urls = new URL[runtime.size()];
        for (int i = 0; i < urls.length; i++) {
            urls[i] = runtime.get(i).toUri().toURL();
        }
        this.parent = new URLClassLoader("pyronaut-dev-runtime", urls, launcherLoader);
        this.launcher = launcher;

        Path pyronautDir = root.resolve(DevReloadFiles.PYRONAUT_DIR);
        Path devDir = Files.createDirectories(pyronautDir.resolve(DevReloadFiles.DEV_DIR));
        this.generations = devDir.resolve("generations");
        String marker = System.getenv(RELAUNCH_MARKER_ENV);
        this.relaunchMarker = marker == null ? null : Path.of(marker);
        List<Path> buildDependencies;
        List<String> options;
        // under the lock of the processed classes, which pyronaut process holds while it writes them and their
        // options, as pyronaut test -t may run it for a launch of its own meanwhile
        try (ProcessedOutputLock.Hold _ = ProcessedOutputLock.lock(classes, () -> { })) {
            // from here on the development runtime writes the processed classes: the next pyronaut process must not
            // take them for its own output, by its source fingerprint or its incremental state
            DevReloadFiles.forgetProcessorState(pyronautDir, MAIN_PASS);
            buildDependencies = DevReloadFiles.readLines(pyronautDir.resolve(DevReloadFiles.BUILD_DEPENDENCIES_MANIFEST));
            options = DevReloadFiles.withOpenApiAdoc(
                DevReloadFiles.withPythonBytecode(DevReloadFiles.readStrings(pyronautDir.resolve(DevReloadFiles.PROCESSOR_OPTIONS)), model),
                buildDependencies);
        }
        // in a native image the processors the image holds run from it, as pyronaut process runs them there
        List<Path> processorPath = DevReloadFiles.withoutNativeProvidedArtifacts(buildDependencies);
        // and javac compiles what they generate against the compiler jars the image was built with, as pyronaut process
        List<Path> compileClasspath = DevReloadFiles.withNativeCompilerClasspath(runtime);
        Path manifestFile = writeManifest(root, devDir, classes, python, java, config, additional, compileClasspath, processorPath, options, model.pyronaut().processor().pythonIncrementalMode());

        // the context class loader of the runtime's threads, and of those they start in turn, such as the event loop
        // threads a stopping server starts as it closes its connections: the run command's own loader also holds the
        // processed classes, so a request on such a thread would find the application's classes once more, read from there
        // rather than from the generation that serves it
        Thread launching = Thread.currentThread();
        ClassLoader previous = launching.getContextClassLoader();
        launching.setContextClassLoader(parent);
        try {
            DevRuntime devRuntime = launch(DevManifest.load(manifestFile), appArgs.toArray(String[]::new));
            Runtime.getRuntime().addShutdownHook(new Thread(devRuntime::close, "pyronaut-dev-shutdown"));
        } finally {
            launching.setContextClassLoader(previous);
        }
    }

    /**
     * Writes the manifest the development runtime reads, with its classpaths and compiler options in
     * argument files beside it.
     */
    static Path writeManifest(Path root,
                              Path devDir,
                              Path classes,
                              Path python,
                              Path java,
                              List<Path> config,
                              List<Path> additional,
                              List<Path> compileClasspath,
                              List<Path> processorPath,
                              List<String> options,
                              String pythonIncrementalMode) throws IOException {
        // every path list is an argument file, one path per line: an inline list is split on commas and the path
        // separator, which a project directory may contain
        DevReloadFiles.writeLines(devDir.resolve("compile.argfile"), compileClasspath.stream().map(Path::toString).toList());
        DevReloadFiles.writeLines(devDir.resolve("processor.argfile"), processorPath.stream().map(Path::toString).toList());
        DevReloadFiles.writeLines(devDir.resolve("options.argfile"), options);
        Properties properties = new Properties();
        properties.setProperty("micronaut.dev.main-class", MAIN_CLASS);
        properties.setProperty("micronaut.dev.project-dir", root.toString());
        properties.setProperty("micronaut.dev.strategy", strategy(NativeImageUtils.inImageRuntimeCode()));
        properties.setProperty("micronaut.dev.reloadable", DevReloadFiles.pathList(devDir, "reloadable", List.of(classes)));
        properties.setProperty("micronaut.dev.compile-classpath", "@compile.argfile");
        properties.setProperty("micronaut.dev.processor-path", "@processor.argfile");
        if (Files.isDirectory(python)) {
            properties.setProperty("micronaut.dev.sources.python", DevReloadFiles.pathList(devDir, "sources-python", List.of(python)));
            properties.setProperty("micronaut.dev.compile.python.output", classes.toString());
            properties.setProperty("micronaut.dev.compile.python.options", "@options.argfile");
            // what a reload recompiles, as pyronaut process decides it for the same setting
            properties.setProperty("micronaut.dev.compile.python.incremental-mode", pythonIncrementalMode);
        }
        if (Files.isDirectory(java)) {
            // compiled with the Python sources, into the same output
            properties.setProperty("micronaut.dev.sources.java", DevReloadFiles.pathList(devDir, "sources-java", List.of(java)));
            properties.setProperty("micronaut.dev.compile.java.output", classes.toString());
            properties.setProperty("micronaut.dev.compile.java.options", "@options.argfile");
        }
        List<Path> configRoots = config.stream().filter(Files::isDirectory).toList();
        if (!configRoots.isEmpty()) {
            properties.setProperty("micronaut.dev.resources.config", DevReloadFiles.pathList(devDir, "resources-config", configRoots));
        }
        List<Path> other = additional.stream().filter(Files::isDirectory).toList();
        if (!other.isEmpty()) {
            properties.setProperty("micronaut.dev.resources.other", DevReloadFiles.pathList(devDir, "resources-other", other));
        }
        Path manifest = devDir.resolve("dev.properties");
        try (OutputStream out = Files.newOutputStream(manifest)) {
            properties.store(out, "Written by pyronaut dev for the micronaut-dev runtime");
        }
        return manifest;
    }

    /**
     * The strategy of the runtime: a native image cannot redefine a class, so every change it does not patch in place
     * starts a generation, while on the JVM the agent the CLI launches this process with redefines a change to method
     * bodies alone.
     */
    static String strategy(boolean nativeImage) {
        return nativeImage ? "restart" : "auto";
    }

    /**
     * Sorts the run command's classpath: the processed classes and the resource directories it resolved, a
     * {@code --config-dir} included, are the reloadable tier, and the jars are the parent tier.
     */
    static Tiers tiers(List<URL> classpath, Path classes, Set<Path> additionalResources) {
        List<Path> config = new ArrayList<>();
        List<Path> additional = new ArrayList<>();
        List<Path> runtime = new ArrayList<>();
        for (URL url : classpath) {
            Path entry = DevReloadFiles.path(url);
            if (entry.equals(classes)) {
                continue;
            }
            if (!Files.isDirectory(entry)) {
                runtime.add(entry);
            } else if (additionalResources.contains(entry)) {
                additional.add(entry);
            } else {
                config.add(entry);
            }
        }
        return new Tiers(config, additional, runtime);
    }

    @Override
    protected Map<SourceKind, SourceCompiler> createCompilers(DevManifest manifest) {
        return StaticCompilationReportRefresh.refreshingAfterCompilation(DevReloadFiles.forgettingProcessorState(
            LauncherProcessorState.releasingAfterCompilation(super.createCompilers(manifest)),
            manifest.projectDir().resolve(DevReloadFiles.PYRONAUT_DIR), MAIN_PASS));
    }

    @Override
    protected ClassLoader parentClassLoader() {
        return parent;
    }

    /**
     * Marks the exit as the runtime's, then exits with {@link MicronautDevMain#RELAUNCH}.
     *
     * @param runtime The closed runtime
     */
    @Override
    protected void relaunch(DevRuntime runtime) {
        if (relaunchMarker != null) {
            try {
                Files.writeString(relaunchMarker, "generation budget of " + runtime.manifest().maxGenerations() + " spent\n", StandardCharsets.UTF_8);
            } catch (IOException e) {
                System.err.println("Cannot mark the relaunch in " + relaunchMarker + ": " + e.getMessage());
            }
        }
        super.relaunch(runtime);
    }

    @Override
    protected DevClassLoader createClassLoader(DevManifest manifest) {
        // under the runtime's own lock of the processed classes: a pyronaut process that ran after start released
        // the lock, and before the runtime took it, wrote its state again
        DevReloadFiles.forgetProcessorStateUnchecked(manifest.projectDir().resolve(DevReloadFiles.PYRONAUT_DIR), MAIN_PASS);
        // the generations live under __pyronaut__ rather than build/
        List<Path> live = new ArrayList<>();
        for (ResourceRoot resourceRoot : manifest.resourceRoots()) {
            if (Files.isDirectory(resourceRoot.path())) {
                live.add(resourceRoot.path());
            }
        }
        return new DevClassLoader(parent, live, manifest.reloadableRoots(), generations);
    }

    @Override
    protected void launchApplication(ClassLoader classLoader, String mainClass, String[] args) throws Exception {
        // the application's threads inherit the generation's loader, as the run command's do the project's
        Thread.currentThread().setContextClassLoader(classLoader);
        launcher.call();
    }

    private static List<Path> withDirectory(List<Path> paths, Path directory) {
        if (paths.contains(directory)) {
            return paths;
        }
        List<Path> result = new ArrayList<>(paths);
        result.add(directory);
        return result;
    }

    /**
     * The run command's classpath, by tier.
     *
     * @param config The configuration directories
     * @param additional The additional resource directories
     * @param runtime The jars
     */
    record Tiers(List<Path> config, List<Path> additional, List<Path> runtime) {
    }
}
