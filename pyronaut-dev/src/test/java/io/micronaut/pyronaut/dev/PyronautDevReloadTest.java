package io.micronaut.pyronaut.dev;

import io.micronaut.context.ApplicationContext;
import io.micronaut.dev.DevRuntime;
import io.micronaut.dev.compile.CompilationRequest;
import io.micronaut.dev.compile.SourceCompiler;
import io.micronaut.dev.compile.SourceKind;
import io.micronaut.dev.compile.SourceRoot;
import io.micronaut.openapi.visitor.Utils;
import io.micronaut.dev.manifest.DevManifest;
import io.micronaut.dev.manifest.DevReloadStrategy;
import io.micronaut.pyronaut.config.model.NativeProvidedJarResolver;
import io.micronaut.pyronaut.config.model.PyprojectModel;
import io.micronaut.pyronaut.config.model.PyprojectModelReader;
import io.micronaut.pyronaut.run.PyronautRunMain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PyronautDevReloadTest {

    @TempDir
    Path project;

    @AfterEach
    void closeTheDevelopmentRuntime() {
        DevRuntime runtime = DevRuntime.current();
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void anEditedSourceIsCompiledAndServedByTheNextGenerationInTheSameJvm() throws Exception {
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "app"
            version = "0.1.0"
            """);
        PyprojectModel model = new PyprojectModelReader().readFile(project.resolve("pyproject.toml"));
        Path classes = Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Path source = Files.createDirectories(project.resolve(model.pyronaut().sources().java()).resolve("demo"))
            .resolve("Greeting.java");
        Files.writeString(source, greeting("hello"));
        // what pyronaut process compiled before dev mode started
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null, "-proc:none", "-d", classes.toString(), source.toString()));
        PyronautRunMain.ResolvedProjectLayout layout = new PyronautRunMain.ResolvedProjectLayout(
            classes, List.of(classes.toUri().toURL()));

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader projectLoader = new URLClassLoader(new URL[0], getClass().getClassLoader())) {
            Thread.currentThread().setContextClassLoader(projectLoader);
            new PyronautDevReload().start(project, layout, model, List.of(), () -> {
                // what the run command's application starter does: a context over the generation's loader
                ClassLoader loader = Thread.currentThread().getContextClassLoader();
                ApplicationContext.builder().classLoader(loader).start();
                return true;
            });
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
        DevRuntime runtime = DevRuntime.current();
        ApplicationContext first = runtime.awaitGeneration(1, Duration.ofSeconds(30));
        assertEquals("hello", readGreeting(first));

        Files.writeString(source, greeting("goodbye"));

        ApplicationContext second = runtime.awaitGeneration(2, Duration.ofMinutes(2));
        assertNotSame(first, second);
        assertFalse(first.isRunning());
        assertTrue(second.isRunning());
        assertEquals("goodbye", readGreeting(second));
    }

    private static String readGreeting(ApplicationContext context) throws ReflectiveOperationException {
        Class<?> type = context.getClassLoader().loadClass("demo.Greeting");
        return (String) type.getMethod("text").invoke(type.getConstructor().newInstance());
    }

    private static String greeting(String text) {
        return """
            package demo;

            public class Greeting {
                public String text() {
                    return "%s";
                }
            }
            """.formatted(text);
    }

    @Test
    void theManifestKeepsAPathWithACommaWholeAndWatchesTheTestResources() throws Exception {
        Path root = Files.createDirectories(project.resolve("demo,copy"));
        Path classes = Files.createDirectories(root.resolve("__pyronaut__/classes"));
        Path python = Files.createDirectories(root.resolve("src"));
        Path config = Files.createDirectories(root.resolve("config"));
        Path testConfig = Files.createDirectories(root.resolve("tests-config"));
        Path devDir = Files.createDirectories(root.resolve("__pyronaut__/micronaut-dev"));

        DevManifest manifest = DevManifest.load(PyronautDevReload.writeManifest(root, devDir, classes, python,
            root.resolve("src-java"), List.of(config, testConfig), List.of(), List.of(), List.of(), List.of(), "conservative"));

        assertEquals(List.of(classes), manifest.reloadableRoots());
        assertEquals(List.of(python), manifest.sourceRoots(SourceKind.PYTHON).stream().map(r -> r.path()).toList());
        assertTrue(manifest.resourceRoots().stream().anyMatch(r -> r.path().equals(config)));
        assertTrue(manifest.resourceRoots().stream().anyMatch(r -> r.path().equals(testConfig)));
    }

    @Test
    void theResourceDirectoriesTheRunCommandResolvedAreReloadableAndTheJarsAreTheParentTier() throws Exception {
        Path classes = Files.createDirectories(project.resolve("__pyronaut__/classes"));
        // a --config-dir override, not the configured resources directory
        Path override = Files.createDirectories(project.resolve("other-config"));
        Path views = Files.createDirectories(project.resolve("views"));
        Path jar = Files.createDirectories(project.resolve("lib")).resolve("micronaut-context.jar");
        Files.writeString(jar, "");

        PyronautDevReload.Tiers tiers = PyronautDevReload.tiers(
            List.of(jar.toUri().toURL(), classes.toUri().toURL(), override.toUri().toURL(), views.toUri().toURL()),
            classes, java.util.Set.of(views));

        assertEquals(List.of(override), tiers.config());
        assertEquals(List.of(views), tiers.additional());
        assertEquals(List.of(jar), tiers.runtime());
    }

    @Test
    void inANativeLaunchTheProcessorsTheImageHoldsRunFromTheImage() throws Exception {
        Path processors = project.resolve("repo");
        List<Path> path = List.of(
            processors.resolve("micronaut-inject-java-5.3.0-SNAPSHOT.jar"),
            processors.resolve("io/micronaut/micronaut-inject/5.3.0-SNAPSHOT/micronaut-inject-5.3.0-SNAPSHOT.jar"),
            processors.resolve("io/micronaut/data/micronaut-data-processor/5.0.0/micronaut-data-processor-5.0.0.jar"),
            processors.resolve("acme-processor-1.0.jar"),
            processors.resolve("classes"));
        // outside a native launch the CLI names no provided artifact
        assertEquals(path, DevReloadFiles.withoutNativeProvidedArtifacts(List.of(), path, processors));
        // micronaut-inject is provided, micronaut-inject-java is not: only the jar of the artifact itself goes
        assertEquals(
            List.of(path.get(0), path.get(3), path.get(4)),
            DevReloadFiles.withoutNativeProvidedArtifacts(List.of("io.micronaut:micronaut-inject", "io.micronaut.data:micronaut-data-processor"), path, processors));
        // the CLI names them in a manifest, one per line, to keep the command line short
        Path manifest = project.resolve("native-provided-classpath.txt");
        Files.writeString(manifest, "# provided\nio.micronaut:micronaut-inject\nio.micronaut.data:micronaut-data-processor\n");
        String previous = System.getProperty("pyronaut.dev.native.provided.artifacts");
        try {
            System.setProperty("pyronaut.dev.native.provided.artifacts", "@" + manifest);
            assertEquals(List.of(path.get(0), path.get(3), path.get(4)), DevReloadFiles.withoutNativeProvidedArtifacts(
                NativeProvidedJarResolver.providedArtifactCoordinates(), path, processors));
        } finally {
            if (previous == null) {
                System.clearProperty("pyronaut.dev.native.provided.artifacts");
            } else {
                System.setProperty("pyronaut.dev.native.provided.artifacts", previous);
            }
        }
    }

    @Test
    void aNativeLaunchCompilesAgainstTheCompilerJarsOfTheImageAfterTheProjectsOwn() {
        Path repository = project.resolve("repository");
        List<Path> runtime = List.of(
            repository.resolve("micronaut-sourcegen-annotations-2.1.0.jar"),
            repository.resolve("micronaut-runtime-5.1.0.jar"));
        Path annotations = project.resolve("lib").resolve("micronaut-sourcegen-annotations-2.2.4.jar");
        // outside a native launch the CLI names no compiler jar
        assertEquals(runtime, DevReloadFiles.withCompilerClasspath(runtime, ""));
        // the image's sourcegen annotations hold @GeneratedSource, which the project's 2.1.0 does not
        String compiler = String.join(File.pathSeparator, annotations.toString(), runtime.get(1).toString(), "");
        assertEquals(
            List.of(runtime.get(0), runtime.get(1), annotations),
            DevReloadFiles.withCompilerClasspath(runtime, compiler));
        String previous = System.getProperty("pyronaut.dev.compiler.class.path");
        try {
            System.setProperty("pyronaut.dev.compiler.class.path", compiler);
            assertEquals(List.of(runtime.get(0), runtime.get(1), annotations), DevReloadFiles.withNativeCompilerClasspath(runtime));
        } finally {
            if (previous == null) {
                System.clearProperty("pyronaut.dev.compiler.class.path");
            } else {
                System.setProperty("pyronaut.dev.compiler.class.path", previous);
            }
        }
    }

    @Test
    void theRuntimesThreadsDoNotTakeTheRunCommandsLoaderOfTheProcessedClassesAsTheirContextClassLoader() throws Exception {
        Path pyronaut = Files.createDirectories(project.resolve("__pyronaut__"));
        Path classes = Files.createDirectories(pyronaut.resolve("classes"));
        Files.writeString(pyronaut.resolve(DevReloadFiles.BUILD_DEPENDENCIES_MANIFEST), "");
        Files.writeString(pyronaut.resolve(DevReloadFiles.PROCESSOR_OPTIONS), "");
        Files.writeString(project.resolve("pyproject.toml"), "[project]\nname = 'demo'\nversion = '0.1.0'\n");
        PyprojectModel model = new PyprojectModelReader().readProjectDirectory(project);
        URL processed = classes.toUri().toURL();
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        PyronautDevReload reload = new PyronautDevReload();
        // the loader the run command gives the application: the jars and the processed classes
        try (URLClassLoader runCommandLoader = new URLClassLoader(new URL[] {processed}, previous)) {
            thread.setContextClassLoader(runCommandLoader);
            reload.start(project, new PyronautRunMain.ResolvedProjectLayout(classes, List.of(processed)), model, List.of(), () -> {
                ApplicationContext.builder().classLoader(Thread.currentThread().getContextClassLoader()).start();
                return true;
            });
            // the worker that restarts the application, which starts threads a request then runs on
            Thread worker = Thread.getAllStackTraces().keySet().stream()
                .filter(candidate -> candidate.getName().equals("micronaut-dev-reload"))
                .findFirst()
                .orElseThrow();
            assertEquals(reload.parentClassLoader(), worker.getContextClassLoader());
            assertEquals(runCommandLoader, thread.getContextClassLoader());
        } finally {
            thread.setContextClassLoader(previous);
            if (DevRuntime.current() != null) {
                DevRuntime.current().close();
            }
        }
    }

    @Test
    void theNativeRunCommandCreatesTheDevelopmentRuntimeOnlyWhenTheCliAsksForIt() {
        String previous = System.getProperty("pyronaut.dev.reload");
        try {
            System.clearProperty("pyronaut.dev.reload");
            assertEquals(null, new PyronautDevRun().createDevelopmentRuntime());
            System.setProperty("pyronaut.dev.reload", "true");
            assertTrue(new PyronautDevRun().createDevelopmentRuntime() instanceof PyronautDevReload);
        } finally {
            if (previous == null) {
                System.clearProperty("pyronaut.dev.reload");
            } else {
                System.setProperty("pyronaut.dev.reload", previous);
            }
        }
    }

    @Test
    void theManifestCompilesTheJavaSourcesWithThePythonModuleIntoTheProcessedClasses() throws Exception {
        Path classes = Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Path python = Files.createDirectories(project.resolve("src"));
        Path java = Files.createDirectories(project.resolve("src-java"));
        Path config = Files.createDirectories(project.resolve("config"));
        Path views = Files.createDirectories(project.resolve("views"));
        Path devDir = Files.createDirectories(project.resolve("__pyronaut__/micronaut-dev"));
        Path jar = project.resolve("lib/micronaut-context.jar");
        Path processor = project.resolve("lib/micronaut-inject-python.jar");

        Path file = PyronautDevReload.writeManifest(project, devDir, classes, python, java, List.of(config), List.of(views),
            List.of(jar), List.of(processor), List.of("-Amicronaut.openapi.enabled=true"), "optimistic");
        DevManifest manifest = DevManifest.load(file);

        assertEquals("pyronaut_application.PyronautMain", manifest.mainClass());
        // the agent the CLI adds on the JVM decides; a native image has none
        assertEquals(DevReloadStrategy.AUTO, manifest.strategy());
        assertEquals("restart", PyronautDevReload.strategy(true));
        assertEquals(List.of(classes), manifest.reloadableRoots());
        assertEquals(List.of(jar), manifest.compileClasspath());
        assertEquals(List.of(processor), manifest.processorPath());
        assertEquals(python, manifest.sourceRoots(SourceKind.PYTHON).getFirst().path());
        assertEquals(java, manifest.sourceRoots(SourceKind.JAVA).getFirst().path());
        // one output: the Python compiler compiles the Java sources with the module
        assertEquals(manifest.classOutput(SourceKind.PYTHON), manifest.classOutput(SourceKind.JAVA));
        assertEquals(List.of("-Amicronaut.openapi.enabled=true"), manifest.compileOptions(SourceKind.PYTHON));
        // the setting of the project, which the runtime of the same version reads
        assertEquals("optimistic", properties(file).getProperty("micronaut.dev.compile.python.incremental-mode"));
        assertTrue(manifest.resourceRoots().stream().anyMatch(root -> root.path().equals(config)));
        assertTrue(manifest.resourceRoots().stream().anyMatch(root -> root.path().equals(views)));
    }

    @Test
    void startRunsTheFirstGenerationOverTheJarsAndKeepsTheProcessorState() throws Exception {
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "app"
            version = "0.1.0"
            """);
        Path pyronautDir = project.resolve("__pyronaut__");
        Path classes = Files.createDirectories(pyronautDir.resolve("classes"));
        Path config = Files.createDirectories(project.resolve("config"));
        Path testConfig = Files.createDirectories(project.resolve("tests-config"));
        Path jar = Files.createDirectories(project.resolve("lib")).resolve("micronaut-context.jar");
        Files.writeString(jar, "");
        Path processor = project.resolve("lib/micronaut-inject-python.jar");
        Files.writeString(pyronautDir.resolve("resolved-build-dependencies"), processor + "\n\n");
        Files.writeString(pyronautDir.resolve("resolved-processor-options"), "-Amicronaut.openapi.enabled=true\n \n");
        // what pyronaut process recorded of the processed classes, which a launch that compiles nothing leaves as they are
        Path hash = Files.writeString(pyronautDir.resolve("processor-main.sha256"), "current");
        Path incremental = Files.createDirectories(pyronautDir.resolve("incremental/main/state"));
        Files.writeString(incremental.resolve("sources"), "current");
        PyprojectModel model = new PyprojectModelReader().readFile(project.resolve("pyproject.toml"));
        PyronautRunMain.ResolvedProjectLayout layout = new PyronautRunMain.ResolvedProjectLayout(
            classes, List.of(jar.toUri().toURL(), classes.toUri().toURL(), config.toUri().toURL()));
        // the compiler jar a native image names, which the CLI passes in a native launch
        Path image = project.resolve("image").resolve("micronaut-sourcegen-annotations-2.2.4.jar");

        ClassLoader launcherLoader = getClass().getClassLoader();
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        String previousCompilerClasspath = System.getProperty(DevReloadFiles.COMPILER_CLASSPATH_PROPERTY);
        AtomicReference<ClassLoader> generation = new AtomicReference<>();
        // the run command's project loader, whose parent is the launcher's
        try (URLClassLoader projectLoader = new URLClassLoader(new URL[0], launcherLoader)) {
            System.setProperty(DevReloadFiles.COMPILER_CLASSPATH_PROPERTY, image.toString());
            Thread.currentThread().setContextClassLoader(projectLoader);
            PyronautDevReload reload = new PyronautDevReload();
            reload.start(project, layout, model, List.of(), () -> {
                generation.set(Thread.currentThread().getContextClassLoader());
                return true;
            });

            // the generation's loader holds the reloadable tier over the jars, not the run command's project loader
            ClassLoader runtime = reload.parentClassLoader();
            assertSame(runtime, generation.get().getParent());
            assertSame(launcherLoader, runtime.getParent());
            assertEquals(List.of(jar.toUri().toURL()), List.of(((URLClassLoader) runtime).getURLs()));
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
            restoreCompilerClasspath(previousCompilerClasspath);
        }

        // the next pyronaut process is a cache hit: only a compilation of the runtime forgets the processor's state
        assertTrue(Files.exists(hash));
        assertTrue(Files.exists(incremental.resolve("sources")));
        Path devDir = pyronautDir.resolve("micronaut-dev");
        assertEquals(List.of(processor.toString()), Files.readAllLines(devDir.resolve("processor.argfile")));
        // the options of the main pass, with the settings the development runtime adds to them
        assertTrue(Files.readAllLines(devDir.resolve("options.argfile")).contains("-Amicronaut.openapi.enabled=true"));
        DevManifest manifest = DevManifest.load(devDir.resolve("dev.properties"));
        assertEquals(List.of(classes), manifest.reloadableRoots());
        assertTrue(manifest.resourceRoots().stream().anyMatch(root -> root.path().equals(config)));
        // the test resources, which the run command's layout leaves out
        assertTrue(manifest.resourceRoots().stream().anyMatch(root -> root.path().equals(testConfig)));
        // changed sources compile against the image's compiler jar, after the project's
        assertCompilerJarAfter(manifest.compileClasspath(), jar, image);
    }

    static void assertCompilerJarAfter(List<Path> classpath, Path projectJar, Path compilerJar) {
        int project = classpath.indexOf(projectJar.toAbsolutePath().normalize());
        int compiler = classpath.indexOf(compilerJar.toAbsolutePath().normalize());
        assertTrue(project >= 0, () -> projectJar + " is not on " + classpath);
        assertTrue(compiler > project, () -> compilerJar + " is not after " + projectJar + " on " + classpath);
    }

    static void restoreCompilerClasspath(String previous) {
        if (previous == null) {
            System.clearProperty(DevReloadFiles.COMPILER_CLASSPATH_PROPERTY);
        } else {
            System.setProperty(DevReloadFiles.COMPILER_CLASSPATH_PROPERTY, previous);
        }
    }

    @Test
    void theCompilersOfDevAndTestModeReleaseTheLaunchersProcessorStateAfterEachCompilation() throws Exception {
        Path classes = Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Path python = Files.createDirectories(project.resolve("src"));
        Path java = Files.createDirectories(project.resolve("src-java"));
        Path devDir = Files.createDirectories(project.resolve("__pyronaut__/micronaut-dev"));
        DevManifest manifest = DevManifest.load(PyronautDevReload.writeManifest(project, devDir, classes, python, java,
            List.of(), List.of(), List.of(), List.of(), List.of(), "conservative"));

        Path source = Files.createDirectories(java.resolve("demo")).resolve("Greeting.java");
        Files.writeString(source, greeting("hello"));
        CompilationRequest request = new CompilationRequest(SourceKind.JAVA, List.of(new SourceRoot(SourceKind.JAVA, java)),
            Set.of(source), Set.of(), true, List.of(), List.of(), classes, devDir.resolve("generated"), List.of("-proc:none"));
        assertReleasesOpenApiState(new PyronautDevReload().createCompilers(manifest).get(SourceKind.JAVA), request);
        assertReleasesOpenApiState(new PyronautTestReload().createCompilers(manifest).get(SourceKind.JAVA), request);
    }

    private static void assertReleasesOpenApiState(SourceCompiler compiler, CompilationRequest request) {
        Utils.setEndpointInfos(new HashMap<>());
        try (compiler) {
            compiler.compile(request);
            assertTrue(Files.isRegularFile(request.classOutput().resolve("demo/Greeting.class")));
            assertNull(Utils.getEndpointInfos());
        } finally {
            Utils.clean();
        }
    }

    private static Properties properties(Path file) throws Exception {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            properties.load(in);
        }
        return properties;
    }
}
