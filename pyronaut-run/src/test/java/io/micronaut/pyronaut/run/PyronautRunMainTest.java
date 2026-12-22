package io.micronaut.pyronaut.run;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.env.Environment;
import io.micronaut.pyronaut.config.model.PyprojectModelReader;
import io.micronaut.pyronaut.config.model.ExternalProjectLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class PyronautRunMainTest {

    @TempDir
    Path tempDir;

    @Test
    void externalPythonDefaultHonorsMarkerAndExplicitConfiguration() throws Exception {
        String property = "micronaut.python.enabled";
        String previous = System.getProperty(property);
        Path classes = Files.createDirectories(tempDir.resolve("external-python-default"));
        try (java.net.URLClassLoader classLoader = new java.net.URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            System.clearProperty(property);
            assertTrue(PyronautRunMain.applyExternalPythonDefault(classLoader, Map.of()));
            assertEquals("false", System.getProperty(property));

            System.clearProperty(property);
            Files.createDirectories(classes.resolve("META-INF/pyronaut"));
            Files.writeString(classes.resolve("META-INF/pyronaut/python-enabled"), "");
            assertFalse(PyronautRunMain.applyExternalPythonDefault(classLoader, Map.of()));
            assertNull(System.getProperty(property));

            Files.delete(classes.resolve("META-INF/pyronaut/python-enabled"));
            System.setProperty(property, "true");
            assertFalse(PyronautRunMain.applyExternalPythonDefault(classLoader, Map.of()));
            assertEquals("true", System.getProperty(property));

            System.clearProperty(property);
            assertFalse(PyronautRunMain.applyExternalPythonDefault(classLoader, Map.of("MICRONAUT_PYTHON_ENABLED", "true")));
            assertNull(System.getProperty(property));
        } finally {
            restoreProperty(property, previous);
        }
    }

    @Test
    void enablesContextClassLoaderIntrospectionsWhileApplicationRuns() throws Exception {
        String property = "micronaut.introspections.use.context.classloader";
        String previous = System.getProperty(property);
        System.clearProperty(property);
        try {
            Path project = tempDir.resolve("project-introspections");
            Files.createDirectories(project.resolve("__pyronaut__/classes"));
            writeMinimalPyproject(project);

            AtomicReference<String> propertyDuringStart = new AtomicReference<>();
            PyronautRunMain runMain = new PyronautRunMain(
                new PyprojectModelReader(),
                classLoader -> { },
                (loadedClass, appArgs) -> {
                    propertyDuringStart.set(System.getProperty(property));
                    return false;
                }
            );
            runMain.projectDir = project;

            assertEquals(0, runMain.call());
            assertEquals("true", propertyDuringStart.get());
            assertFalse(System.getProperties().containsKey(property));
        } finally {
            restoreProperty(property, previous);
        }
    }

    private static final List<String> OPENAPI_ROUTE_PROPERTIES = List.of(
        "micronaut.router.static-resources.swagger.paths",
        "micronaut.router.static-resources.swagger.mapping",
        "micronaut.router.static-resources.swagger-ui.paths",
        "micronaut.router.static-resources.swagger-ui.mapping",
        "micronaut.router.static-resources.redoc.paths",
        "micronaut.router.static-resources.redoc.mapping"
    );

    @Test
    void exposesOpenApiViewsForProjectsInTheDevEnvironment() throws Exception {
        String previousEnvironments = System.getProperty("micronaut.environments");
        try {
            Path project = tempDir.resolve("project-openapi-dev");
            Files.createDirectories(project.resolve("__pyronaut__/classes"));
            writeMinimalPyproject(project);

            System.setProperty("micronaut.environments", "dev");
            Map<String, Object> routes = startAndResolveRoutes(project);
            assertEquals("/swagger/**", routes.get("micronaut.router.static-resources.swagger.mapping"));
            assertEquals(List.of("classpath:META-INF/swagger"), routes.get("micronaut.router.static-resources.swagger.paths"));
            assertEquals("/swagger-ui/**", routes.get("micronaut.router.static-resources.swagger-ui.mapping"));
            assertEquals(List.of("classpath:META-INF/swagger/views/swagger-ui"), routes.get("micronaut.router.static-resources.swagger-ui.paths"));
            assertEquals("/redoc/**", routes.get("micronaut.router.static-resources.redoc.mapping"));
            assertEquals(List.of("classpath:META-INF/swagger/views/redoc"), routes.get("micronaut.router.static-resources.redoc.paths"));
            OPENAPI_ROUTE_PROPERTIES.forEach(name -> assertNull(System.getProperty(name), name));

            // Production runs keep the routes opt-in.
            System.clearProperty("micronaut.environments");
            routes = startAndResolveRoutes(project);
            assertNull(routes.get("micronaut.router.static-resources.swagger-ui.mapping"));
            assertNull(routes.get("micronaut.router.static-resources.redoc.mapping"));
        } finally {
            restoreProperty("micronaut.environments", previousEnvironments);
        }
    }

    @Test
    void environmentSpecificApplicationConfigurationOverridesOpenApiViewDefaults() throws Exception {
        String previousEnvironments = System.getProperty("micronaut.environments");
        try {
            Path project = tempDir.resolve("project-openapi-custom-mapping");
            Files.createDirectories(project.resolve("__pyronaut__/classes"));
            Files.writeString(
                project.resolve("pyproject.toml"),
                """
                    [project]
                    name = "demo"
                    version = "1.0.0"

                    [tool.pyronaut]
                    repositories = ["mavenCentral"]

                    [tool.pyronaut.dependencies]
                    runtime = []
                    build = []
                    test = []

                    [tool.pyronaut.sources]
                    resources = "app-config"
                    """,
                StandardCharsets.UTF_8
            );
            // The mapping lives in an environment-specific file of a
            // non-default resources directory, so it only wins when the
            // runner puts that directory on the classpath and the defaults
            // sit below application configuration.
            Files.createDirectories(project.resolve("app-config"));
            Files.writeString(project.resolve("app-config/application-dev.toml"), """
                [micronaut.router.static-resources.swagger-ui]
                mapping = "/docs/**"
                """, StandardCharsets.UTF_8);

            System.setProperty("micronaut.environments", "dev");
            Map<String, Object> routes = startAndResolveRoutes(project);
            assertEquals("/docs/**", routes.get("micronaut.router.static-resources.swagger-ui.mapping"));
            assertEquals(List.of("classpath:META-INF/swagger/views/swagger-ui"), routes.get("micronaut.router.static-resources.swagger-ui.paths"));
            assertEquals("/redoc/**", routes.get("micronaut.router.static-resources.redoc.mapping"));
        } finally {
            restoreProperty("micronaut.environments", previousEnvironments);
        }
    }

    @Test
    void packagedJarReadsItsOwnAndTheWorkingDirectoryConfigurationOverTheOpenApiViewDefaults() throws Exception {
        // The JAR's own resources, on the launched JVM's class path.
        Path jarResources = tempDir.resolve("packaged-openapi-resources");
        Files.createDirectories(jarResources);
        Files.writeString(jarResources.resolve("application-dev.toml"), """
            [micronaut.router.static-resources.swagger-ui]
            mapping = "/docs/**"
            """, StandardCharsets.UTF_8);
        Path plainDirectory = tempDir.resolve("packaged-cwd-plain");
        Files.createDirectories(plainDirectory);
        // Micronaut resolves its implicit file:config/ location against the
        // process working directory, which only a new JVM can change, so each
        // launch runs in its own process from its own directory. A deployment
        // that mounts ./config beside the JAR relies on that location.
        Path projectDirectory = tempDir.resolve("packaged-cwd-project");
        Files.createDirectories(projectDirectory.resolve("config"));
        Files.writeString(projectDirectory.resolve("config/application-dev.toml"), """
            [micronaut.router.static-resources.redoc]
            mapping = "/elsewhere/**"
            """, StandardCharsets.UTF_8);
        writeMinimalPyproject(projectDirectory);

        Map<String, String> fromPlain = launchPackagedJarProbe(jarResources, plainDirectory);
        Map<String, String> fromProject = launchPackagedJarProbe(jarResources, projectDirectory);

        assertEquals("/docs/**", fromPlain.get("micronaut.router.static-resources.swagger-ui.mapping"));
        assertEquals("/redoc/**", fromPlain.get("micronaut.router.static-resources.redoc.mapping"));
        assertEquals("/docs/**", fromProject.get("micronaut.router.static-resources.swagger-ui.mapping"));
        assertEquals("/elsewhere/**", fromProject.get("micronaut.router.static-resources.redoc.mapping"));

        // Configuration the user names explicitly still applies.
        Path explicit = tempDir.resolve("explicit-openapi.toml");
        Files.writeString(explicit, """
            [micronaut.router.static-resources.redoc]
            mapping = "/explicit/**"
            """, StandardCharsets.UTF_8);
        Map<String, String> fromExplicit = launchPackagedJarProbe(
            jarResources, projectDirectory, "-Dmicronaut.config.files=" + explicit.toAbsolutePath()
        );
        assertEquals("/explicit/**", fromExplicit.get("micronaut.router.static-resources.redoc.mapping"));
        assertEquals("/docs/**", fromExplicit.get("micronaut.router.static-resources.swagger-ui.mapping"));
    }

    @Test
    void exposesOpenApiViewsWhenOnlyTheEnvironmentVariableSelectsTheDevEnvironment() throws Exception {
        assertEquals("dev", PyronautRunMain.explicitEnvironments(null, "dev"));
        assertEquals("test,dev", PyronautRunMain.explicitEnvironments("test", "dev"));
        assertEquals("", PyronautRunMain.explicitEnvironments(null, null));
        assertTrue(PyronautRunMain.developmentOpenApiDefaults(PyronautRunMain.explicitEnvironments(null, "prod")).isEmpty());

        // A launch whose only selector is MICRONAUT_ENVIRONMENTS, which Micronaut
        // reads to activate the environment and its application-dev files.
        Path jarResources = tempDir.resolve("environment-variable-resources");
        Files.createDirectories(jarResources);
        Path workingDirectory = tempDir.resolve("environment-variable-cwd");
        Files.createDirectories(workingDirectory);
        Map<String, String> routes = launchPackagedJarProbe(
            jarResources, workingDirectory, Map.of("MICRONAUT_ENVIRONMENTS", "dev"), PackagedJarRouteProbe.ENVIRONMENT_VARIABLE_ONLY
        );
        assertEquals("/swagger-ui/**", routes.get("micronaut.router.static-resources.swagger-ui.mapping"));
        assertEquals("/redoc/**", routes.get("micronaut.router.static-resources.redoc.mapping"));
    }

    /**
     * Launch {@link PackagedJarRouteProbe} in a new JVM, with the JAR's
     * resources first on its class path and the given working directory, and
     * collect the OpenAPI view routes it resolves.
     */
    private static Map<String, String> launchPackagedJarProbe(Path jarResources,
                                                              Path workingDirectory,
                                                              String... jvmArguments) throws Exception {
        return launchPackagedJarProbe(jarResources, workingDirectory, Map.of(), null, jvmArguments);
    }

    private static Map<String, String> launchPackagedJarProbe(Path jarResources,
                                                              Path workingDirectory,
                                                              Map<String, String> environment,
                                                              String probeArgument,
                                                              String... jvmArguments) throws Exception {
        List<String> command = new java.util.ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(jvmArguments));
        command.add("-cp");
        command.add(jarResources.toAbsolutePath() + java.io.File.pathSeparator + System.getProperty("java.class.path"));
        command.add(PackagedJarRouteProbe.class.getName());
        if (probeArgument != null) {
            command.add(probeArgument);
        }
        // output goes to a file, so a probe that hangs cannot block the read before the timeout applies
        Path outputFile = Files.createTempFile("pyronaut-packaged-jar-probe", ".log");
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                .directory(workingDirectory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(outputFile.toFile());
            builder.environment().remove("MICRONAUT_ENVIRONMENTS");
            builder.environment().putAll(environment);
            Process process = builder.start();
            boolean finished = process.waitFor(2, java.util.concurrent.TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly().waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            }
            String output = Files.readString(outputFile, StandardCharsets.UTF_8);
            assertTrue(finished, () -> "the packaged JAR probe did not finish within two minutes:\n" + output);
            assertEquals(0, process.exitValue(), output);
            return probedRoutes(output);
        } finally {
            Files.deleteIfExists(outputFile);
        }
    }

    private static Map<String, String> probedRoutes(String output) {
        Map<String, String> routes = new java.util.HashMap<>();
        output.lines()
            .filter(line -> line.startsWith(PackagedJarRouteProbe.PREFIX))
            .map(line -> line.substring(PackagedJarRouteProbe.PREFIX.length()).split("=", 2))
            .forEach(entry -> routes.put(entry[0], entry[1]));
        assertFalse(routes.isEmpty(), output);
        return routes;
    }

    /**
     * Runs the launcher as a packaged JAR in the {@code dev} environment from
     * the process working directory, builds the application context with the
     * launcher's own {@link PyronautRunMain#buildMicronaut} builder, and prints
     * the OpenAPI view routes it resolves. With {@link #ENVIRONMENT_VARIABLE_ONLY}
     * the environment comes from {@code MICRONAUT_ENVIRONMENTS} alone.
     */
    public static final class PackagedJarRouteProbe {
        static final String PREFIX = "ROUTE ";
        static final String ENVIRONMENT_VARIABLE_ONLY = "--environment-variable-only";

        public static void main(String[] args) {
            System.setProperty("pyronaut.packaged.jar", "true");
            if (args.length == 0 || !ENVIRONMENT_VARIABLE_ONLY.equals(args[0])) {
                System.setProperty("micronaut.environments", "dev");
            }
            PyronautRunMain runMain = new PyronautRunMain(
                new PyprojectModelReader(),
                classLoader -> { },
                (classesDir, applicationArgs) -> {
                    io.micronaut.runtime.Micronaut micronaut = PyronautRunMain.buildMicronaut(applicationArgs);
                    micronaut.classLoader(Thread.currentThread().getContextClassLoader());
                    micronaut.deduceEnvironment(false);
                    try (io.micronaut.context.ApplicationContext context = micronaut.build()) {
                        context.getEnvironment().start();
                        for (String name : OPENAPI_ROUTE_PROPERTIES) {
                            if (name.endsWith(".mapping")) {
                                context.getProperty(name, String.class)
                                    .ifPresent(value -> System.out.println(PREFIX + name + "=" + value));
                            }
                        }
                    }
                    return false;
                }
            );
            System.exit(runMain.call());
        }
    }

    /**
     * Run the launcher with a starter that builds a real application context
     * from the launcher's classpath and default properties, as the default
     * starter does, and resolve the OpenAPI view routes from it.
     */
    private static Map<String, Object> startAndResolveRoutes(Path project) {
        Map<String, Object> resolved = new java.util.HashMap<>();
        PyronautRunMain runMain = new PyronautRunMain(
            new PyprojectModelReader(),
            classLoader -> { },
            (classesDir, applicationArgs) -> {
                io.micronaut.context.ApplicationContextBuilder builder = io.micronaut.context.ApplicationContext.builder()
                    .classLoader(Thread.currentThread().getContextClassLoader())
                    .deduceEnvironment(false);
                PyronautRunMain.applyDefaultProperties(builder, applicationArgs.defaultProperties());
                try (io.micronaut.context.ApplicationContext context = builder.build()) {
                    context.getEnvironment().start();
                    for (String name : OPENAPI_ROUTE_PROPERTIES) {
                        Class<?> type = name.endsWith(".paths") ? List.class : String.class;
                        context.getProperty(name, type).ifPresent(value -> resolved.put(name, value));
                    }
                }
                return false;
            }
        );
        runMain.projectDir = project;
        assertEquals(0, runMain.call());
        return resolved;
    }

    @Test
    void failsWhenProcessedClassesDirectoryMissing() throws Exception {
        Path project = tempDir.resolve("project-missing-classes");
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Files.delete(project.resolve("__pyronaut__/classes"));
        writeMinimalPyproject(project);

        PyronautRunMain runMain = new PyronautRunMain();
        runMain.projectDir = project;

        assertEquals(8, runMain.call());
    }

    @Test
    void passesNoApplicationPackagesAndKeepsDeducingEnvironments() {
        try (ApplicationContext context = PyronautRunMain.application(
            new PyronautRunMain.ApplicationArgs(true, List.of(), false)
        ).build()) {
            assertEquals(List.of(), List.copyOf(context.getEnvironment().getPackages()));
            assertTrue(context.getEnvironment().getActiveNames().contains(Environment.TEST));
        }
    }

    @Test
    void packagedJarIgnoresWorkingDirectoryProject() throws Exception {
        String property = "pyronaut.packaged.jar";
        String previous = System.getProperty(property);
        Path workingDirectory = tempDir.resolve("external-project");
        Files.createDirectories(workingDirectory.resolve("__pyronaut__/classes/example"));
        Files.writeString(workingDirectory.resolve("__pyronaut__/classes/example/Stale.class"), "not-a-class");
        Files.writeString(workingDirectory.resolve("pom.xml"), "<project/>");
        try {
            System.setProperty(property, "true");
            PyronautRunMain.ResolvedProjectLayout layout = new PyronautRunMain().resolveProjectLayout(
                tempDir, Path.of("missing/classes"), Path.of("missing/config")
            );
            assertTrue(layout.classpathUrls().isEmpty());

            PyronautRunMain runMain = new PyronautRunMain(
                new PyprojectModelReader(),
                ignored -> { },
                (ignored, applicationArgs) -> false
            );
            runMain.projectDir = workingDirectory;
            assertEquals(0, runMain.call());
        } finally {
            restoreProperty(property, previous);
        }
    }

    @Test
    void externalLayoutAddsResolvedRuntimeAndMainResources() throws Exception {
        Path project = tempDir.resolve("external-layout");
        Path classes = Files.createDirectories(project.resolve("target/pyronaut/classes"));
        Path resources = Files.createDirectories(project.resolve("src/main/resources"));
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        ExternalProjectLayout layout = new ExternalProjectLayout(
            ExternalProjectLayout.ProjectKind.MAVEN,
            List.of(), List.of(), List.of(resources), List.of(),
            List.of(), List.of(), List.of(), List.of(), List.of()
        );
        layout.write(project);
        List<String> urls = new PyronautRunMain().resolveExternalProjectLayout(project, layout)
            .classpathUrls().stream().map(Object::toString).toList();
        assertTrue(urls.stream().anyMatch(url -> url.contains("main/resources")));
        assertTrue(urls.stream().anyMatch(url -> url.contains(classes.getFileName().toString())));
    }

    @Test
    void externalRunUsesRuntimeClasspathInsteadOfDevelopmentRuntimeClasspath() throws Exception {
        Path project = tempDir.resolve("external-runtime-only");
        Files.createDirectories(project.resolve("target/pyronaut/classes"));
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        Path runtime = Files.createFile(project.resolve("runtime.jar"));
        Path development = Files.createFile(project.resolve("development-control-panel.jar"));
        ExternalProjectLayout layout = new ExternalProjectLayout(
            ExternalProjectLayout.ProjectKind.MAVEN,
            List.of(), List.of(), List.of(), List.of(),
            List.of(), List.of(runtime), List.of(development), List.of(), List.of()
        );
        layout.write(project);
        List<String> urls = new PyronautRunMain().resolveExternalProjectLayout(project, layout)
            .classpathUrls().stream().map(Object::toString).toList();
        assertTrue(urls.stream().anyMatch(url -> url.contains("runtime.jar")));
        assertTrue(urls.stream().noneMatch(url -> url.contains("development-control-panel.jar")));
    }

    @Test
    void acceptsDebugVmFlag() {
        assertDoesNotThrow(() -> new picocli.CommandLine(new PyronautRunMain()).execute("--debug-vm", "--help"));
    }

    @Test
    void initializesApplicationLoggingDefaultsWhenPythonMainIsAbsent() throws Exception {
        Path project = tempDir.resolve("project-without-python-main");
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        writeMinimalPyproject(project);

        String previousLoggerConfig = System.getProperty("logger.config");
        String previousLogbackConfigurationFile = System.getProperty("logback.configurationFile");
        System.clearProperty("logger.config");
        System.clearProperty("logback.configurationFile");
        AtomicInteger loggingInitializations = new AtomicInteger();
        AtomicReference<String> loggerConfigDuringStart = new AtomicReference<>();
        try {
            PyronautRunMain runMain = new PyronautRunMain(
                new PyprojectModelReader(),
                classLoader -> { },
                (loadedClass, appArgs) -> {
                    loggerConfigDuringStart.set(System.getProperty("logger.config"));
                    return false;
                },
                loggingInitializations::incrementAndGet
            );
            runMain.projectDir = project;

            assertEquals(0, runMain.call());
            assertEquals(1, loggingInitializations.get());
            assertNull(loggerConfigDuringStart.get());
            assertFalse(System.getProperties().containsKey("logger.config"));
        } finally {
            restoreProperty("logger.config", previousLoggerConfig);
            restoreProperty("logback.configurationFile", previousLogbackConfigurationFile);
        }
    }

    @Test
    void leavesApplicationLoggingToPythonMainWhenPresent() throws Exception {
        Path project = tempDir.resolve("project-with-python-main");
        Path classes = project.resolve("__pyronaut__/classes");
        Files.createDirectories(classes.resolve("META-INF/GRAALPY-VFS/micronaut-application/src"));
        Files.writeString(
            classes.resolve("META-INF/GRAALPY-VFS/micronaut-application/src/main.py"),
            "from logback.config import dictConfig\n",
            StandardCharsets.UTF_8
        );
        writeMinimalPyproject(project);

        String previousLoggerConfig = System.getProperty("logger.config");
        String previousLogbackConfigurationFile = System.getProperty("logback.configurationFile");
        System.clearProperty("logger.config");
        System.clearProperty("logback.configurationFile");
        AtomicInteger loggingInitializations = new AtomicInteger();
        AtomicReference<String> loggerConfigDuringStart = new AtomicReference<>();
        try {
            PyronautRunMain runMain = new PyronautRunMain(
                new PyprojectModelReader(),
                classLoader -> { },
                (loadedClass, appArgs) -> {
                    loggerConfigDuringStart.set(System.getProperty("logger.config"));
                    return false;
                },
                loggingInitializations::incrementAndGet
            );
            runMain.projectDir = project;

            assertEquals(0, runMain.call());
            assertEquals(1, loggingInitializations.get());
            assertNull(loggerConfigDuringStart.get());
            assertFalse(System.getProperties().containsKey("logger.config"));
        } finally {
            restoreProperty("logger.config", previousLoggerConfig);
            restoreProperty("logback.configurationFile", previousLogbackConfigurationFile);
        }
    }

    @Test
    void resolveProjectLayoutUsesResolvedRuntimeDependencies() throws Exception {
        Path project = tempDir.resolve("project-layout");
        Path pyronautDir = project.resolve("__pyronaut__");
        Path classesDir = pyronautDir.resolve("classes");
        Path configDir = project.resolve("config");
        Path runtimeJar = project.resolve("runtime.jar");
        Files.createDirectories(classesDir);
        Files.createDirectories(configDir);
        Files.writeString(runtimeJar, "", StandardCharsets.UTF_8);
        Files.createDirectories(pyronautDir);
        Files.writeString(
            pyronautDir.resolve("resolved-runtime-dependencies"),
            project.relativize(runtimeJar) + "\n",
            StandardCharsets.UTF_8
        );

        PyronautRunMain.ResolvedProjectLayout layout = new PyronautRunMain().resolveProjectLayout(project, Path.of("__pyronaut__/classes"), Path.of("config"));
        List<String> urls = layout.classpathUrls().stream().map(URL::toString).toList();
        assertEquals(classesDir.toAbsolutePath().normalize(), layout.processedClassesRoot());
        assertTrue(urls.stream().anyMatch(url -> url.contains(runtimeJar.getFileName().toString())));
        assertTrue(urls.stream().anyMatch(url -> url.contains("__pyronaut__/classes/")));
        assertTrue(urls.stream().anyMatch(url -> url.contains("config/")) || urls.stream().anyMatch(url -> url.endsWith("/config")));
    }

    @Test
    void resolveProjectLayoutNeverUsesDevelopmentDependenciesForRun() throws Exception {
        Path project = tempDir.resolve("project-production-layout");
        Path pyronautDir = project.resolve("__pyronaut__");
        Files.createDirectories(pyronautDir.resolve("classes"));
        Files.createDirectories(project.resolve("config"));
        Path runtimeJar = Files.createFile(tempDir.resolve("production-runtime.jar"));
        Path developmentJar = Files.createFile(tempDir.resolve("production-development-control-panel.jar"));
        Files.writeString(pyronautDir.resolve("resolved-runtime-dependencies"), runtimeJar + "\n", StandardCharsets.UTF_8);
        Files.writeString(pyronautDir.resolve("resolved-development-runtime-dependencies"), developmentJar + "\n", StandardCharsets.UTF_8);

        String previous = System.getProperty("micronaut.environments");
        try {
            System.clearProperty("micronaut.environments");
            List<String> urls = new PyronautRunMain().resolveProjectLayout(project, Path.of("__pyronaut__/classes"), Path.of("config"))
                .classpathUrls().stream().map(URL::toString).toList();
            assertTrue(urls.stream().anyMatch(url -> url.contains(runtimeJar.getFileName().toString())));
            assertFalse(urls.stream().anyMatch(url -> url.contains(developmentJar.getFileName().toString())));
        } finally {
            restoreProperty("micronaut.environments", previous);
        }
    }

    @Test
    void nativeRuntimeUsesApplicationUrlClassLoaderWhenJavaClassPathIsSupplied() throws Exception {
        String previousNativeImageCode = System.getProperty("org.graalvm.nativeimage.imagecode");
        String previousClasspath = System.getProperty("java.class.path");
        try {
            System.setProperty("org.graalvm.nativeimage.imagecode", "runtime");
            System.setProperty("java.class.path", tempDir.toString());
            PyronautRunMain.ResolvedProjectLayout layout = new PyronautRunMain.ResolvedProjectLayout(tempDir, List.of());

            assertTrue(layout.applicationClassLoader() instanceof java.net.URLClassLoader);
            assertEquals(ClassLoader.getSystemClassLoader(), layout.applicationClassLoader().getParent());
        } finally {
            restoreProperty("org.graalvm.nativeimage.imagecode", previousNativeImageCode);
            restoreProperty("java.class.path", previousClasspath);
        }
    }

    @Test
    void usesConfiguredResourcesDirectoryWhenConfigDirNotOverridden() throws Exception {
        Path project = tempDir.resolve("project-custom-config");
        Path classes = project.resolve("__pyronaut__/classes");
        Files.createDirectories(classes);
        Files.createDirectories(project.resolve("app-config"));
        Files.createDirectories(project.resolve("views"));
        Files.createDirectories(project.resolve("assets"));
        Files.writeString(
            project.resolve("pyproject.toml"),
            """
                [project]
                name = "demo"
                version = "1.0.0"

                [tool.pyronaut]
                repositories = ["mavenCentral"]

                [tool.pyronaut.dependencies]
                runtime = []
                build = []
                test = []

                [tool.pyronaut.sources]
                resources = "app-config"
                additional-resources = ["views", "assets"]
                """,
            StandardCharsets.UTF_8
        );

        AtomicReference<java.net.URLClassLoader> applicationClassLoader = new AtomicReference<>();
        PyronautRunMain runMain = new PyronautRunMain(
            new PyprojectModelReader(),
            classLoader -> applicationClassLoader.set((java.net.URLClassLoader) classLoader),
            (loadedClass, appArgs) -> false
        );
        runMain.projectDir = project;

        assertEquals(0, runMain.call());
        assertTrue(
            java.util.Arrays.stream(applicationClassLoader.get().getURLs())
                .anyMatch(url -> url.toString().contains("app-config"))
        );
        assertTrue(
            java.util.Arrays.stream(applicationClassLoader.get().getURLs())
                .anyMatch(url -> url.toString().contains("views"))
        );
        assertTrue(
            java.util.Arrays.stream(applicationClassLoader.get().getURLs())
                .anyMatch(url -> url.toString().contains("assets"))
        );
    }

    @Test
    void addsTheResourceDirectoriesAPackagedApplicationListsToTheClassPath() throws Exception {
        // a staged wheel or image: no pyproject.toml, its resource roots listed where staging put them
        Path project = tempDir.resolve("packaged-resources");
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Files.createDirectories(project.resolve("src/main/resources"));
        Files.createDirectories(project.resolve("external-resources/1-shared"));
        Files.writeString(
            project.resolve("__pyronaut__/" + PyronautRunMain.PACKAGED_RESOURCE_DIRECTORIES),
            "src/main/resources\nexternal-resources/1-shared\n\nmissing\n",
            StandardCharsets.UTF_8
        );

        AtomicReference<java.net.URLClassLoader> applicationClassLoader = new AtomicReference<>();
        PyronautRunMain runMain = new PyronautRunMain(
            new PyprojectModelReader(),
            classLoader -> applicationClassLoader.set((java.net.URLClassLoader) classLoader),
            (loadedClass, appArgs) -> false
        );
        runMain.projectDir = project;

        assertEquals(0, runMain.call());
        List<String> urls = java.util.Arrays.stream(applicationClassLoader.get().getURLs()).map(java.net.URL::toString).toList();
        int main = indexOfEnding(urls, "src/main/resources/");
        int shared = indexOfEnding(urls, "external-resources/1-shared/");
        assertTrue(main >= 0 && shared > main, urls.toString());
        assertTrue(urls.stream().noneMatch(url -> url.endsWith("missing/")), urls.toString());
    }

    @Test
    void aPackagedApplicationResolvesAResourceInTwoListedDirectoriesFromTheFirst() throws Exception {
        Path project = tempDir.resolve("packaged-order");
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Files.createDirectories(project.resolve("primary"));
        Files.createDirectories(project.resolve("config"));
        Files.writeString(project.resolve("primary/application.properties"), "from=primary\n", StandardCharsets.UTF_8);
        Files.writeString(project.resolve("config/application.properties"), "from=config\n", StandardCharsets.UTF_8);
        Files.writeString(
            project.resolve("__pyronaut__/" + PyronautRunMain.PACKAGED_RESOURCE_DIRECTORIES),
            "primary\nconfig\n",
            StandardCharsets.UTF_8
        );

        assertEquals("from=primary", firstApplicationProperties(project));
        // a configuration directory named on the command line still comes first
        assertEquals("from=config", firstApplicationProperties(project, "--config-dir", "config"));
    }

    private String firstApplicationProperties(Path project, String... arguments) throws Exception {
        AtomicReference<java.net.URLClassLoader> applicationClassLoader = new AtomicReference<>();
        PyronautRunMain runMain = new PyronautRunMain(
            new PyprojectModelReader(),
            classLoader -> applicationClassLoader.set((java.net.URLClassLoader) classLoader),
            (loadedClass, appArgs) -> false
        );
        List<String> command = new java.util.ArrayList<>(List.of("--project-dir", project.toString()));
        command.addAll(List.of(arguments));
        assertEquals(0, new picocli.CommandLine(runMain).execute(command.toArray(String[]::new)));
        // the launcher closes its class loader as the run ends: resolve the resource over the same class path
        try (var loader = new java.net.URLClassLoader(applicationClassLoader.get().getURLs(), null);
             var stream = loader.getResourceAsStream("application.properties")) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    private static int indexOfEnding(List<String> urls, String suffix) {
        for (int i = 0; i < urls.size(); i++) {
            if (urls.get(i).endsWith(suffix)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void passesConfiguredBannerSettingToApplicationStarter() throws Exception {
        Path project = tempDir.resolve("project-no-banner");
        Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Files.writeString(
            project.resolve("pyproject.toml"),
            """
                [project]
                name = "demo"
                version = "1.0.0"

                [tool.pyronaut]
                repositories = ["mavenCentral"]

                [tool.pyronaut.run]
                banner-enabled = false

                [tool.pyronaut.dependencies]
                runtime = []
                build = []
                test = []
                """,
            StandardCharsets.UTF_8
        );

        AtomicReference<Boolean> bannerEnabled = new AtomicReference<>();
        PyronautRunMain runMain = new PyronautRunMain(
            new PyprojectModelReader(),
            classLoader -> { },
            (loadedClass, applicationArgs) -> {
                bannerEnabled.set(applicationArgs.bannerEnabled());
                return false;
            }
        );
        runMain.projectDir = project;

        assertEquals(0, runMain.call());
        assertEquals(false, bannerEnabled.get());
    }

    @Test
    void runsExternalMavenProjectWithoutProjectTomlFromItsBuildOutput() throws Exception {
        Path project = tempDir.resolve("external-maven-run");
        Path classes = Files.createDirectories(project.resolve("target/pyronaut/classes"));
        Path resources = Files.createDirectories(project.resolve("src/main/resources"));
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        new ExternalProjectLayout(
            ExternalProjectLayout.ProjectKind.MAVEN,
            List.of(), List.of(), List.of(resources), List.of(),
            List.of(), List.of(), List.of(), List.of(), List.of()
        ).write(project);

        StartedApplication started = runAndCapture(project);

        assertEquals(classes.toAbsolutePath().normalize(), started.classesDir());
        // Without project.toml there is no model, so the banner keeps its default.
        assertEquals(Boolean.TRUE, started.bannerEnabled());
        assertTrue(started.classpath().stream().anyMatch(url -> url.contains("src/main/resources")));
    }

    @Test
    void runsExternalGradleProjectWithProjectTomlSettings() throws Exception {
        Path project = tempDir.resolve("external-gradle-run");
        Path classes = Files.createDirectories(project.resolve("build/pyronaut/classes"));
        Files.writeString(project.resolve("build.gradle.kts"), "");
        Files.writeString(
            project.resolve("project.toml"),
            """
                [project]
                name = "demo"
                version = "1.0.0"

                [tool.pyronaut]
                repositories = ["mavenCentral"]

                [tool.pyronaut.run]
                banner-enabled = false

                [tool.pyronaut.dependencies]
                runtime = []
                build = []
                test = []
                """,
            StandardCharsets.UTF_8
        );
        new ExternalProjectLayout(
            ExternalProjectLayout.ProjectKind.GRADLE,
            List.of(), List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), List.of(), List.of()
        ).write(project);

        StartedApplication started = runAndCapture(project);

        assertEquals(classes.toAbsolutePath().normalize(), started.classesDir());
        assertEquals(Boolean.FALSE, started.bannerEnabled());
    }

    @Test
    void runsPackagedWheelLayoutWithoutPyprojectFromCompiledOutputAndConfigDir() throws Exception {
        Path project = tempDir.resolve("wheel-layout-run");
        Path classes = Files.createDirectories(project.resolve("__pyronaut__/classes"));
        Path config = Files.createDirectories(project.resolve("config"));

        StartedApplication started = runAndCapture(project);

        assertEquals(classes.toAbsolutePath().normalize(), started.classesDir());
        assertEquals(Boolean.TRUE, started.bannerEnabled());
        String configUrl = config.toUri().toURL().toString();
        assertTrue(started.classpath().contains(configUrl), started.classpath().toString());
    }

    @Test
    void micronautBuilderCarriesArgumentsAndDefaultPropertiesBelowApplicationConfiguration() {
        PyronautRunMain.ApplicationArgs applicationArgs = new PyronautRunMain.ApplicationArgs(
            Boolean.FALSE,
            List.of("--demo.from-args=cli"),
            false,
            Map.of("demo.default-only", "default", "demo.from-args", "default")
        );
        io.micronaut.runtime.Micronaut micronaut = PyronautRunMain.buildMicronaut(applicationArgs);
        micronaut.deduceEnvironment(false);
        try (io.micronaut.context.ApplicationContext context = micronaut.build()) {
            context.getEnvironment().start();
            assertEquals("default", context.getProperty("demo.default-only", String.class).orElse(null));
            assertEquals("cli", context.getProperty("demo.from-args", String.class).orElse(null));
        }
    }

    private record StartedApplication(Path classesDir, Boolean bannerEnabled, List<String> classpath) {
    }

    private static StartedApplication runAndCapture(Path project) {
        AtomicReference<StartedApplication> started = new AtomicReference<>();
        AtomicReference<List<String>> classpath = new AtomicReference<>(List.of());
        PyronautRunMain runMain = new PyronautRunMain(
            new PyprojectModelReader(),
            classLoader -> {
                if (classLoader instanceof java.net.URLClassLoader urlClassLoader) {
                    classpath.set(java.util.Arrays.stream(urlClassLoader.getURLs()).map(URL::toString).toList());
                }
            },
            (classesDir, applicationArgs) -> {
                started.set(new StartedApplication(classesDir, applicationArgs.bannerEnabled(), classpath.get()));
                return false;
            }
        );
        runMain.projectDir = project;
        assertEquals(0, runMain.call());
        return started.get();
    }

    private static void writeMinimalPyproject(Path project) throws Exception {
        Files.createDirectories(project);
        Files.writeString(
            project.resolve("pyproject.toml"),
            """
                [project]
                name = "demo"
                version = "1.0.0"

                [tool.pyronaut]
                repositories = ["mavenCentral"]

                [tool.pyronaut.dependencies]
                runtime = []
                build = []
                test = []
                """,
            StandardCharsets.UTF_8
        );
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void aSubclassOverridingTheOldHookStillLeavesEntriesOffTheClassPath() throws Exception {
        Path manifest = tempDir.resolve("runtime.manifest");
        Files.writeString(manifest, "kept.jar\nskipped.jar\n");
        PyronautRunMain legacy = new PyronautRunMain() {
            @Override
            protected boolean includeClasspathEntry(String name) {
                return name.startsWith("skipped");
            }
        };
        java.util.LinkedHashSet<java.net.URL> urls = new java.util.LinkedHashSet<>();
        legacy.addManifestEntries(urls, tempDir, manifest);
        assertEquals(List.of(tempDir.resolve("kept.jar").toAbsolutePath().normalize().toUri().toURL()), List.copyOf(urls));
    }
}
