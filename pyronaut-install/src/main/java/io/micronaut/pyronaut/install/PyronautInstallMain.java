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
package io.micronaut.pyronaut.install;

import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.ProjectModelReader;
import io.micronaut.pyronaut.config.model.ExternalProjectLayout;
import io.micronaut.pyronaut.config.model.python.PythonSettings;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.config.terminal.Terminal;
import io.micronaut.pyronaut.logback.PyronautLauncherLogging;
import io.micronaut.pyronaut.resolve.ChecksumWarningFilter;
import io.micronaut.pyronaut.resolve.DependencyLock;
import io.micronaut.pyronaut.resolve.DependencyProgressListener;
import io.micronaut.pyronaut.resolve.InstallScope;
import io.micronaut.pyronaut.resolve.MavenArtifactVerification;
import io.micronaut.pyronaut.resolve.MavenClasspathResolver;
import io.micronaut.pyronaut.resolve.MicronautApplicationJsonSchemaBundler;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;

import org.eclipse.aether.collection.DependencyCollectionException;
import org.eclipse.aether.resolution.DependencyResolutionException;

/**
 * Entry point for {@code pyronaut-install}.
 */
@SuppressWarnings({"checkstyle:InnerTypeLast", "checkstyle:MissingSwitchDefault", "checkstyle:LeftCurly"})
@CommandLine.Command(name = "pyronaut-install", mixinStandardHelpOptions = true, description = "Resolve and cache project dependencies")
public final class PyronautInstallMain implements Callable<Integer> {
    private static final String DEFAULT_PYRONAUT_DIR = "__pyronaut__";
    private static final String BUNDLED_PYTEST_ARTIFACT_PREFIX = "micronaut-pyronaut-pytest-";

    static {
        if (System.getProperty("org.slf4j.simpleLogger.defaultLogLevel") == null) {
            System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
        }
    }

    @CommandLine.Option(names = "--project-dir", defaultValue = ".", description = "Project root for descriptors, sources, and generated files")
    Path projectDir = Path.of(".");

    @CommandLine.Option(names = {"--local-repository", "--local-repo"}, description = "Local Maven repository directory for resolved dependency artifacts")
    Path localRepository;

    @CommandLine.Option(names = "--scope", description = "Scope to resolve: build|runtime|development-runtime|test|test-resources-server|all")
    String scope;

    @CommandLine.Option(names = "--dependencies", description = "Render dependency output instead of install-focused progress")
    boolean dependencies;

    @CommandLine.Option(names = "--progress", defaultValue = "auto", description = "Progress output mode: auto|on|off")
    String progress = "auto";

    @CommandLine.Option(names = "--color", defaultValue = "auto", description = "Color output mode: auto|always|never")
    String color = "auto";

    @CommandLine.Option(names = "--refresh", description = "Force dependency re-resolution and manifest rewrite without clearing the selected local repository")
    boolean refresh;

    @CommandLine.Option(names = "--no-cache", description = "Bypass manifest cache reads and rewrite manifests")
    boolean noCache;

    @CommandLine.Option(names = "--offline", description = "Use offline mode for repository access")
    boolean offline;

    @CommandLine.Option(names = "--lock-file", description = "Dependency lock file (default: pyronaut.lock in the project directory, or $PYRONAUT_LOCK_FILE)")
    Path lockFile;

    @CommandLine.Option(names = "--locked", description = "Require every resolved Maven artifact to be listed in the lock file with a matching checksum (also $PYRONAUT_LOCKED)")
    boolean locked;

    @CommandLine.Option(names = "--lock-repository", description = "Resolve only from this directory of locked artifacts in Maven repository layout; implies --locked (also $PYRONAUT_LOCK_REPOSITORY)")
    Path lockRepository;

    @CommandLine.Option(names = "--write-lock", hidden = true, description = "Record every resolved Maven artifact into the lock file")
    boolean writeLock;

    @CommandLine.Option(names = "--no-ide-support", hidden = true, description = "Resolve direct sources without generating IDE support files")
    boolean noIdeSupport;

    @CommandLine.Option(names = "--resolve-tools-only", hidden = true, description = "Resolve SDK launcher classpaths without installing a project")
    boolean resolveToolsOnly;

    @CommandLine.Option(names = "--native-classpaths-dir", hidden = true, description = "Directory containing portable native launcher classpath descriptors")
    Path nativeClasspathsDir;

    @CommandLine.Option(names = "--repository", hidden = true, description = "Repository used for SDK setup resolution")
    List<String> setupRepositories = List.of();

    @CommandLine.Parameters(arity = "0..*", paramLabel = "SOURCE", description = "Direct .java/.py source files, directories, or glob patterns")
    List<String> sources = List.of();

    private final ProjectModelReader modelReader;
    private final MavenClasspathResolver resolver;
    private final PyprojectEditorSupport editorSupport;
    private final PythonEditorSupport pythonEditorSupport;
    private final ExternalBuildResolver externalBuildResolver;
    private final ToolRuntimeInstaller toolRuntimeInstaller;
    private Function<String, String> envReader = System::getenv;

    public PyronautInstallMain() {
        this(PythonProject.reader(), new MavenClasspathResolver(), new PyprojectEditorSupport(), new PythonEditorSupport(), new ExternalBuildResolver());
    }

    PyronautInstallMain(ProjectModelReader modelReader, MavenClasspathResolver resolver) {
        this(modelReader, resolver, new PyprojectEditorSupport(), new PythonEditorSupport(), new ExternalBuildResolver());
    }

    PyronautInstallMain(ProjectModelReader modelReader, MavenClasspathResolver resolver, PyprojectEditorSupport editorSupport) {
        this(modelReader, resolver, editorSupport, new PythonEditorSupport(), new ExternalBuildResolver());
    }

    PyronautInstallMain(ProjectModelReader modelReader,
                        MavenClasspathResolver resolver,
                        PyprojectEditorSupport editorSupport,
                        PythonEditorSupport pythonEditorSupport) {
        this(modelReader, resolver, editorSupport, pythonEditorSupport, new ExternalBuildResolver());
    }

    PyronautInstallMain(ProjectModelReader modelReader,
                        MavenClasspathResolver resolver,
                        PyprojectEditorSupport editorSupport,
                        PythonEditorSupport pythonEditorSupport,
                        ExternalBuildResolver externalBuildResolver) {
        this(modelReader, resolver, editorSupport, pythonEditorSupport, externalBuildResolver,
            new ToolClasspathInstaller(resolver)::install);
    }

    PyronautInstallMain(ProjectModelReader modelReader,
                        MavenClasspathResolver resolver,
                        PyprojectEditorSupport editorSupport,
                        PythonEditorSupport pythonEditorSupport,
                        ExternalBuildResolver externalBuildResolver,
                        ToolRuntimeInstaller toolRuntimeInstaller) {
        this.modelReader = modelReader;
        this.resolver = resolver;
        this.editorSupport = editorSupport;
        this.pythonEditorSupport = pythonEditorSupport;
        this.externalBuildResolver = externalBuildResolver;
        this.toolRuntimeInstaller = toolRuntimeInstaller;
    }

    @Override
    public Integer call() {
        try (ChecksumWarningFilter ignored = ChecksumWarningFilter.install()) {
            initializeJavaHomeIfMissing(() -> System.getenv("JAVA_HOME"));
            Path root = projectDir.toAbsolutePath().normalize();
            Path pyproject = root.resolve(PythonProject.FILE_NAME);
            DependencyLock lock = openLock(root);
            resolver.withLock(lock);
            try {
                int exitCode = install(root, pyproject, lock);
                if (exitCode == InstallExitCode.SUCCESS.code()) {
                    lock.write();
                }
                return exitCode;
            } finally {
                resolver.withLock(DependencyLock.off());
            }
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return InstallExitCode.CONFIG_ERROR.code();
        } catch (ProjectModelException e) {
            System.err.println(e.getMessage());
            if (e.getCause() instanceof org.eclipse.aether.resolution.DependencyResolutionException
                || e.getCause() instanceof org.eclipse.aether.collection.DependencyCollectionException
                || e.getCause() instanceof org.eclipse.aether.resolution.ArtifactResolutionException) {
                return InstallExitCode.RESOLUTION_ERROR.code();
            }
            return InstallExitCode.CONFIG_ERROR.code();
        } catch (IOException e) {
            System.err.println("I/O error during installation: " + e.getMessage());
            return InstallExitCode.INTERNAL_ERROR.code();
        } catch (Exception e) {
            System.err.println("Unexpected install failure: " + e.getMessage());
            return InstallExitCode.INTERNAL_ERROR.code();
        }
    }

    private DependencyLock openLock(Path root) throws IOException {
        Path file = lockFile;
        if (file == null) {
            String configured = envReader.apply(DependencyLock.LOCK_FILE_ENV);
            file = configured == null || configured.isBlank() ? root.resolve(DependencyLock.FILE_NAME) : Path.of(configured);
        }
        // `pyronaut lock` records a new lock, so a locked mode inherited from
        // the environment does not apply to it; explicit options still conflict.
        Path repository = lockRepository;
        if (repository == null && !writeLock) {
            String configured = envReader.apply(DependencyLock.LOCK_REPOSITORY_ENV);
            repository = configured == null || configured.isBlank() ? null : Path.of(configured);
        }
        boolean lockedMode = locked || (!writeLock && truthy(envReader.apply(DependencyLock.LOCKED_ENV)));
        return DependencyLock.open(
            file.isAbsolute() ? file : root.resolve(file),
            writeLock,
            lockedMode,
            repository == null || repository.isAbsolute() ? repository : root.resolve(repository)
        );
    }

    private static boolean truthy(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("1") || normalized.equals("true") || normalized.equals("yes") || normalized.equals("on");
    }

    void setEnvReader(Function<String, String> envReader) {
        this.envReader = envReader;
    }

    private int install(Path root, Path pyproject, DependencyLock lock) throws Exception {
        if (resolveToolsOnly) {
            return installSdkTools(root);
        }
        if (nativeClasspathsDir != null) {
            throw new IllegalArgumentException("--native-classpaths-dir requires --resolve-tools-only");
        }
        if (!sources.isEmpty()) {
            return installDirectSources(root, pyproject, lock);
        }
        if (ExternalProjectLayout.isExternal(root)) {
            return installExternalProject(root, lock);
        }
        return installPyprojectProject(root, pyproject, lock);
    }

    private int installSdkTools(Path root) throws IOException {
        ProjectModel setupModel = setupRepositories.isEmpty()
            ? ToolClasspathInstaller.defaultModel()
            : ToolClasspathInstaller.defaultModel(setupRepositories);
        try (InstallProgressReporter progressReporter = InstallProgressReporter.create(progress, color)) {
            installToolClasspaths(root, setupModel, progressReporter);
            if (nativeClasspathsDir != null) {
                installNativeClasspaths(root, setupModel, progressReporter);
            }
        }
        return InstallExitCode.SUCCESS.code();
    }

    private void installNativeClasspaths(Path root,
                                         ProjectModel setupModel,
                                         InstallProgressReporter progressReporter) throws IOException {
        Path descriptors = nativeClasspathsDir.isAbsolute()
            ? nativeClasspathsDir
            : root.resolve(nativeClasspathsDir);
        InstallScope progressScope = InstallScope.BUILD;
        progressReporter.startScope(progressScope);
        try {
            new NativeClasspathInstaller(resolver, ToolClasspathInstaller.packagedBundledArtifacts()).install(
                setupModel,
                descriptors.toAbsolutePath().normalize(),
                resolveLocalRepository(root),
                offline,
                refresh || noCache,
                progressListener(progressReporter, progressScope)
            );
            progressReporter.finishScope(progressScope);
        } catch (RuntimeException | IOException e) {
            progressReporter.failScope(progressScope);
            throw e;
        }
    }

    private int installDirectSources(Path root, Path pyproject, DependencyLock lock) throws Exception {
        if (lock.mode() == DependencyLock.Mode.RECORD) {
            throw new IllegalArgumentException("pyronaut lock requires a pyproject.toml project");
        }
        if (Files.exists(pyproject) || ExternalProjectLayout.isExternal(root)) {
            throw new IllegalArgumentException(
                "Direct source arguments cannot be combined with pyproject.toml, Maven, or Gradle project configuration"
            );
        }
        Path localRepo = resolveLocalRepository(root);
        try (InstallProgressReporter progressReporter = InstallProgressReporter.create(progress, color)) {
            // the resolver of the invocation, which holds its dependency lock
            new DirectSourceInstaller(resolver).install(
                root,
                sources,
                localRepo,
                offline,
                refresh || noCache,
                !noIdeSupport,
                progressReporter
            );
        }
        installToolClasspaths(root, null);
        return InstallExitCode.SUCCESS.code();
    }

    private int installExternalProject(Path root, DependencyLock lock) throws IOException {
        String buildName = ExternalProjectLayout.detect(root).name();
        if (lock.requiresResolution()) {
            // Maven and Gradle resolve the application dependencies
            // themselves; use their own dependency locking instead.
            throw new IllegalArgumentException(
                "Dependency locking is not supported for " + buildName
                    + " projects; use the build tool's own dependency locking and checksum verification"
            );
        }
        Path cacheDir = ExternalProjectLayout.outputDirectory(root);
        Path localRepo = resolveLocalRepository(root);
        Path hashFile = cacheDir.resolve("external-build.sha256");
        boolean showProgress = !"off".equalsIgnoreCase(progress);
        if (!refresh && !noCache && externalCacheHit(root, cacheDir, localRepo, hashFile)) {
            installToolClasspaths(root, null);
            if (showProgress) {
                System.err.println(buildName + " dependencies already configured (cache hit). Use --refresh to resolve again.");
            }
            return InstallExitCode.SUCCESS.code();
        }
        if (showProgress) {
            System.err.println("Resolving dependencies for " + buildName + " project...");
        }
        ExternalProjectLayout layout = externalBuildResolver.resolve(root, offline, localRepo);
        layout.write(root);
        editorSupport.ensureExternalWritten(root, cacheDir, layout.testResourcesEnabled());
        String hash = ResolutionCache.externalInstallHash(root, localRepo);
        editorSupport.ensureExternalApplicationSchema(cacheDir, layout.mainResources(),
            layout.runtimeClasspath().stream().map(Path::toString).toList());
        AnnotationProcessorOptionDiscovery.refresh(cacheDir,
            layout.annotationProcessorClasspath().isEmpty() ? layout.buildClasspath() : layout.annotationProcessorClasspath());
        if (layout.testResourcesEnabled()) {
            Files.write(cacheDir.resolve("resolved-test-resources-server-dependencies"),
                layout.testResourcesClasspath().stream().map(Path::toString).toList());
        } else {
            Files.deleteIfExists(cacheDir.resolve(InstallScope.TEST_RESOURCES_SERVER.manifestFile()));
        }
        Files.createDirectories(cacheDir);
        Files.writeString(hashFile, hash);
        if (showProgress) {
            System.err.println(buildName + " Dependencies Configured.");
        }
        installToolClasspaths(root, null);
        return InstallExitCode.SUCCESS.code();
    }

    /**
     * Whether the external build state written by an earlier install is
     * complete and current; refreshes the derived editor support when it is.
     */
    private boolean externalCacheHit(Path root, Path cacheDir, Path localRepo, Path hashFile) throws IOException {
        String hash = ResolutionCache.externalInstallHash(root, localRepo);
        if (!Files.exists(hashFile) || !Files.exists(ExternalProjectLayout.file(root))
            || !hash.equals(Files.readString(hashFile).trim())) {
            return false;
        }
        boolean completeCache = false;
        try {
            ExternalProjectLayout cachedLayout = ExternalProjectLayout.read(root);
            Path testResourcesManifest = cacheDir.resolve(InstallScope.TEST_RESOURCES_SERVER.manifestFile());
            completeCache = externalCacheComplete(cachedLayout, testResourcesManifest);
            if (completeCache) {
                editorSupport.ensureExternalWritten(root, cacheDir, cachedLayout.testResourcesEnabled());
                AnnotationProcessorOptionDiscovery.refresh(cacheDir,
                    cachedLayout.annotationProcessorClasspath().isEmpty() ? cachedLayout.buildClasspath() : cachedLayout.annotationProcessorClasspath());
                editorSupport.ensureExternalApplicationSchema(cacheDir, cachedLayout.mainResources(),
                    cachedLayout.runtimeClasspath().stream().map(Path::toString).toList());
            }
        } catch (Exception discoveryFailure) {
            // Option discovery is best effort; dependency installation remains usable.
        }
        return completeCache;
    }

    private int installPyprojectProject(Path root, Path pyproject, DependencyLock lock) throws IOException {
        InstallProgressReporter.ProgressMode.fromCliValue(progress);
        DependencyTreeRenderer.ColorMode.fromCliValue(color);
        List<InstallScope> scopes = selectedScopes();

        if (!Files.isRegularFile(pyproject)) {
            throw new IllegalArgumentException(
                "Missing pyproject.toml. Pass direct sources, for example: pyronaut install App.java"
            );
        }
        ProjectModel model = modelReader.readFile(pyproject);
        Path cacheDir = root.resolve(DEFAULT_PYRONAUT_DIR);
        Path localRepo = resolveLocalRepository(root);
        boolean testResourcesServerEnabled = resolver.resolvesTestResourcesServer(model);
        List<InstallScope> activeScopes = testResourcesServerEnabled
            ? scopes
            : scopes.stream().filter(installScope -> installScope != InstallScope.TEST_RESOURCES_SERVER).toList();
        if (!testResourcesServerEnabled) {
            Files.deleteIfExists(cacheDir.resolve(InstallScope.TEST_RESOURCES_SERVER.manifestFile()));
        }
        editorSupport.ensureWritten(root, cacheDir, model.settings().sources());
        String hash = ResolutionCache.installHash(pyproject, localRepo, lock.fingerprint());
        try (InstallProgressReporter progressReporter = InstallProgressReporter.create(progress, color)) {
            if (dependencies) {
                return renderDependencyTrees(root, activeScopes, progressReporter);
            }
            boolean bypassRequested = refresh || noCache;
            // Recording, updating, or strictly verifying a lock has to observe every artifact,
            // so cached manifests from earlier installs must not bypass verification.
            if (!bypassRequested && ResolutionCache.cacheHit(cacheDir, hash, activeScopes, lock)) {
                installFromCachedManifests(root, cacheDir, model, activeScopes, progressReporter);
                return InstallExitCode.SUCCESS.code();
            }
            if (bypassRequested) {
                progressReporter.cacheBypass();
            }
            ResolvedScopes resolved = resolveScopes(root, model, localRepo, activeScopes, bypassRequested, progressReporter);
            writeResolvedState(root, cacheDir, model, resolved, progressReporter);
            ResolutionCache.write(cacheDir, hash, resolved.classpaths());
            MavenArtifactVerification.writeReport(cacheDir, resolved.verifiedArtifacts());
            installToolClasspaths(root, model, progressReporter);
        }
        return InstallExitCode.SUCCESS.code();
    }

    private void installFromCachedManifests(Path root,
                                            Path cacheDir,
                                            ProjectModel model,
                                            List<InstallScope> activeScopes,
                                            InstallProgressReporter progressReporter) throws IOException {
        try {
            AnnotationProcessorOptionDiscovery.refresh(cacheDir,
                readManifestClasspath(cacheDir.resolve(InstallScope.BUILD.manifestFile())));
        } catch (Exception discoveryFailure) {
            // Option discovery is best effort; dependency installation remains usable.
        }
        progressReporter.cacheHit();
        if (activeScopes.contains(InstallScope.RUNTIME)) {
            editorSupport.ensureApplicationSchema(root, cacheDir, model.settings().sources(),
                readManifestClasspath(cacheDir.resolve(InstallScope.RUNTIME.manifestFile())).stream().map(Path::toString).toList(),
                AnnotationProcessorOptionDiscovery.readSchemaOptions(cacheDir));
        }
        emitEditorSupportBestEffort(
            progressReporter,
            () -> pythonEditorSupport.ensureWrittenFromManifests(root, cacheDir, PythonSettings.of(model).ideStubs())
        );
        installToolClasspaths(root, model, progressReporter);
    }

    /**
     * Resolves the selected scopes in parallel. Every scope is awaited before
     * the first failure is rethrown, with the others suppressed on it.
     */
    private ResolvedScopes resolveScopes(Path root,
                                         ProjectModel model,
                                         Path localRepo,
                                         List<InstallScope> activeScopes,
                                         boolean bypassRequested,
                                         InstallProgressReporter progressReporter) {
        Map<InstallScope, List<String>> resolved = new EnumMap<>(InstallScope.class);
        Map<InstallScope, List<MavenClasspathResolver.ResolvedEditorArtifact>> resolvedEditorArtifacts = new EnumMap<>(InstallScope.class);
        List<MavenArtifactVerification.VerifiedArtifact> verifiedArtifacts = new ArrayList<>();
        Map<InstallScope, Future<MavenClasspathResolver.ResolvedScopeDetails>> futures = new EnumMap<>(InstallScope.class);
        List<Future<MavenClasspathResolver.ResolvedScopeDetails>> elsewhere = new ArrayList<>();
        for (InstallScope installScope : activeScopes) {
            progressReporter.startScope(installScope);
        }
        RuntimeException firstFailure = null;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            boolean recordAllPlatforms = resolver.lock().mode() == DependencyLock.Mode.RECORD;
            for (InstallScope installScope : activeScopes) {
                futures.put(installScope, executor.submit(() -> resolver.resolveScopeDetails(
                    model,
                    installScope,
                    localRepo,
                    offline,
                    bypassRequested,
                    progressListener(progressReporter, installScope),
                    root
                )));
                if (recordAllPlatforms && !MavenClasspathResolver.samePlatforms(installScope)) {
                    MavenClasspathResolver every = resolver.everyPlatform();
                    elsewhere.add(executor.submit(() -> every.resolveScopeDetails(
                        model,
                        installScope,
                        localRepo,
                        offline,
                        bypassRequested,
                        null,
                        root
                    )));
                }
            }
            for (InstallScope installScope : activeScopes) {
                MavenClasspathResolver.ResolvedScopeDetails details;
                try {
                    details = futures.get(installScope).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Dependency resolution was interrupted", e);
                } catch (ExecutionException e) {
                    progressReporter.failScope(installScope);
                    firstFailure = withSuppressed(firstFailure, resolutionFailure(e));
                    continue;
                }
                List<String> classpath = manifestClasspath(installScope, details.classpath());
                progressReporter.finishScope(installScope, classpath.size());
                resolved.put(installScope, classpath);
                resolvedEditorArtifacts.put(installScope, details.editorArtifacts());
                verifiedArtifacts.addAll(details.verifiedArtifacts());
            }
            firstFailure = awaitEveryPlatform(elsewhere, firstFailure);
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
        return new ResolvedScopes(resolved, resolvedEditorArtifacts, verifiedArtifacts);
    }

    // Waits for the resolutions of the scopes for every platform, which only record the lock: a failure is added to
    // the first one
    static RuntimeException awaitEveryPlatform(List<Future<MavenClasspathResolver.ResolvedScopeDetails>> elsewhere,
                                               RuntimeException firstFailure) {
        RuntimeException failure = firstFailure;
        for (Future<MavenClasspathResolver.ResolvedScopeDetails> extra : elsewhere) {
            try {
                extra.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Dependency resolution was interrupted", e);
            } catch (ExecutionException e) {
                failure = withSuppressed(failure, resolutionFailure(e));
            }
        }
        return failure;
    }

    private static RuntimeException resolutionFailure(ExecutionException e) {
        return e.getCause() instanceof RuntimeException runtime
            ? runtime
            : new IllegalStateException("Dependency resolution failed", e.getCause());
    }

    private static RuntimeException withSuppressed(RuntimeException first, RuntimeException failure) {
        if (first == null) {
            return failure;
        }
        first.addSuppressed(failure);
        return first;
    }

    private void writeResolvedState(Path root,
                                    Path cacheDir,
                                    ProjectModel model,
                                    ResolvedScopes resolved,
                                    InstallProgressReporter progressReporter) throws IOException {
        Map<InstallScope, List<String>> classpaths = resolved.classpaths();
        AnnotationProcessorOptionDiscovery.refresh(cacheDir,
            classpaths.getOrDefault(InstallScope.BUILD, List.of()).stream().map(Path::of).toList());
        if (classpaths.containsKey(InstallScope.RUNTIME)) {
            progressReporter.generatingApplicationSchema();
            var schemaResult = editorSupport.ensureApplicationSchema(root, cacheDir, model.settings().sources(),
                classpaths.get(InstallScope.RUNTIME), AnnotationProcessorOptionDiscovery.readSchemaOptions(cacheDir));
            if (schemaResult.status() == MicronautApplicationJsonSchemaBundler.Status.GENERATED) {
                progressReporter.generatedApplicationSchema(schemaResult.mergedSchemas());
            } else {
                progressReporter.endTask("Generating application schema");
            }
        }
        emitEditorSupportBestEffort(
            progressReporter,
            () -> pythonEditorSupport.ensureWrittenFromResolvedArtifacts(
                root,
                cacheDir,
                PythonSettings.of(model).ideStubs(),
                resolved.editorArtifacts().getOrDefault(InstallScope.RUNTIME, List.of()),
                resolved.editorArtifacts().getOrDefault(InstallScope.TEST, List.of())
            )
        );
    }

    private record ResolvedScopes(Map<InstallScope, List<String>> classpaths,
                                  Map<InstallScope, List<MavenClasspathResolver.ResolvedEditorArtifact>> editorArtifacts,
                                  List<MavenArtifactVerification.VerifiedArtifact> verifiedArtifacts) {
    }

    private void installToolClasspaths(Path root, ProjectModel model) throws IOException {
        try (InstallProgressReporter progressReporter = InstallProgressReporter.create(progress, color)) {
            installToolClasspaths(root, model, progressReporter);
        }
    }

    private void installToolClasspaths(Path root,
                                       ProjectModel model,
                                       InstallProgressReporter progressReporter) throws IOException {
        InstallScope progressScope = InstallScope.DEVELOPMENT_RUNTIME;
        progressReporter.startScope(progressScope);
        try {
            Path installed = toolRuntimeInstaller.install(
                model,
                resolveLocalRepository(root),
                offline,
                refresh || noCache,
                progressListener(progressReporter, progressScope)
            );
            progressReporter.finishScope(progressScope);
            if (installed != null && !"off".equalsIgnoreCase(progress)) {
                progressReporter.toolRuntimeReady(installed);
            }
        } catch (RuntimeException | IOException e) {
            progressReporter.failScope(progressScope);
            throw e;
        }
    }

    @FunctionalInterface
    interface ToolRuntimeInstaller {
        Path install(ProjectModel model,
                     Path localRepository,
                     boolean offline,
                     boolean refresh,
                     DependencyProgressListener progressListener) throws IOException;
    }

    static boolean externalCacheComplete(ExternalProjectLayout layout, Path testResourcesManifest) throws IOException {
        if (layout.testResourcesEnabled()) {
            return Files.isRegularFile(testResourcesManifest);
        }
        Files.deleteIfExists(testResourcesManifest);
        return true;
    }

    private static DependencyProgressListener progressListener(InstallProgressReporter reporter, InstallScope scope) {
        return reporter.listener(scope);
    }

    private static List<String> manifestClasspath(InstallScope installScope, List<Path> resolvedClasspath) {
        return resolvedClasspath.stream()
            .filter(path -> includeInManifest(installScope, path))
            .map(path -> path.toAbsolutePath().toString())
            .toList();
    }

    private static List<Path> readManifestClasspath(Path manifest) throws IOException {
        if (!Files.isRegularFile(manifest)) {
            return List.of();
        }
        return Files.readAllLines(manifest, java.nio.charset.StandardCharsets.UTF_8).stream()
            .filter(line -> !line.isBlank())
            .map(Path::of)
            .toList();
    }

    private static boolean includeInManifest(InstallScope installScope, Path artifact) {
        if (installScope != InstallScope.TEST || artifact == null || artifact.getFileName() == null) {
            return true;
        }
        return !artifact.getFileName().toString().startsWith(BUNDLED_PYTEST_ARTIFACT_PREFIX);
    }

    private List<InstallScope> selectedScopes() {
        if (scope == null || scope.isBlank()) {
            if (dependencies) {
                return List.of(InstallScope.RUNTIME);
            }
            return List.of(
                InstallScope.BUILD,
                InstallScope.RUNTIME,
                InstallScope.DEVELOPMENT_RUNTIME,
                InstallScope.TEST,
                InstallScope.TEST_RESOURCES_SERVER
            );
        }
        if ("all".equals(scope)) {
            return Arrays.asList(InstallScope.values());
        }
        return List.of(InstallScope.fromCliValue(scope));
    }

    private int renderDependencyTrees(Path root,
                                      List<InstallScope> scopes,
                                      InstallProgressReporter progressReporter) throws IOException {
        Path pyproject = root.resolve(PythonProject.FILE_NAME);
        ProjectModel model = modelReader.readFile(pyproject);
        Path localRepo = resolveLocalRepository(root);
        DependencyTreeRenderer renderer = DependencyTreeRenderer.create(color);
        boolean resolutionFailure = false;
        Map<InstallScope, Future<MavenClasspathResolver.ResolvedScopeDetails>> futures = new EnumMap<>(InstallScope.class);
        Map<InstallScope, RuntimeException> failures = new EnumMap<>(InstallScope.class);
        for (InstallScope installScope : scopes) {
            progressReporter.startScope(installScope);
        }
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (InstallScope installScope : scopes) {
                futures.put(installScope, executor.submit(() -> resolver.resolveScopeDetails(
                    model,
                    installScope,
                    localRepo,
                    offline,
                    refresh || noCache,
                    progressListener(progressReporter, installScope),
                    root
                )));
            }
            for (InstallScope installScope : scopes) {
                awaitScope(installScope, futures.get(installScope), failures, progressReporter);
            }
        }
        for (InstallScope installScope : scopes) {
            RuntimeException failure = failures.get(installScope);
            if (failure == null) {
                renderer.renderScope(installScope, futures.get(installScope).resultNow().root());
            } else {
                renderResolutionFailure(renderer, installScope, failure);
                resolutionFailure = true;
            }
        }
        return resolutionFailure ? InstallExitCode.RESOLUTION_ERROR.code() : InstallExitCode.SUCCESS.code();
    }

    // Waits for the resolution of a scope, and notes its failure where it failed
    private static void awaitScope(InstallScope installScope,
                                   Future<MavenClasspathResolver.ResolvedScopeDetails> future,
                                   Map<InstallScope, RuntimeException> failures,
                                   InstallProgressReporter progressReporter) {
        try {
            MavenClasspathResolver.ResolvedScopeDetails details = future.get();
            progressReporter.finishScope(installScope, details.classpath().size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dependency resolution was interrupted", e);
        } catch (ExecutionException e) {
            RuntimeException failure = e.getCause() instanceof RuntimeException runtime
                ? runtime
                : new IllegalStateException("Dependency resolution failed", e.getCause());
            failures.put(installScope, failure);
            progressReporter.failScope(installScope);
        }
    }

    // Renders a scope that could not be resolved, and throws any other failure
    private static void renderResolutionFailure(DependencyTreeRenderer renderer,
                                                InstallScope installScope,
                                                RuntimeException failure) {
        if (failure instanceof ProjectModelException e
            && e.getCause() instanceof DependencyResolutionException dependencyResolutionException) {
            renderer.renderResolutionError(
                installScope,
                DependencyTreeRenderer.ResolutionFailure.fromException(e.getMessage(), dependencyResolutionException)
            );
        } else if (failure instanceof ProjectModelException e
            && e.getCause() instanceof DependencyCollectionException dependencyCollectionException) {
            renderer.renderResolutionError(
                installScope,
                DependencyTreeRenderer.ResolutionFailure.fromException(e.getMessage(), dependencyCollectionException)
            );
        } else {
            throw failure;
        }
    }

    private Path resolveLocalRepository(Path root) {
        Path repository = localRepository == null ? MavenClasspathResolver.resolveLocalMavenRepository() : localRepository;
        if (repository.toString().isBlank()) {
            throw new IllegalArgumentException("Invalid value for --local-repository. Value cannot be empty");
        }
        Path resolved = repository.isAbsolute() ? repository : root.resolve(repository);
        return resolved.toAbsolutePath().normalize();
    }

    public static void main(String[] args) {
        Terminal.notifyLaunched();
        PyronautLauncherLogging.initialize();
        int exitCode = new CommandLine(new PyronautInstallMain()).execute(args);
        System.exit(exitCode);
    }

    static void initializeJavaHomeIfMissing(Supplier<String> javaHomeSupplier) {
        String currentJavaHome = System.getProperty("java.home");
        if (currentJavaHome != null && !currentJavaHome.isBlank()) {
            return;
        }
        String javaHome = javaHomeSupplier.get();
        if (javaHome != null && !javaHome.isBlank()) {
            System.setProperty("java.home", javaHome);
        }
    }

    private static void emitEditorSupport(InstallProgressReporter progressReporter,
                                          PythonEditorSupport.EditorSupportResult result) {
        if (result == null) {
            progressReporter.endTask("Generating Python editor stubs");
            return;
        }
        switch (result.status()) {
            case GENERATED -> progressReporter.generatedEditorStubs(result.packageCount(), result.symbolCount());
            case CACHED -> progressReporter.cachedEditorStubs();
            case NONE -> progressReporter.endTask("Generating Python editor stubs");
        }
        if (result.warningCount() > 0) {
            progressReporter.editorStubsWarnings(result.warningCount(), result.warningReport());
        }
    }

    private static void emitEditorSupportBestEffort(InstallProgressReporter progressReporter,
                                                    EditorSupportAction action) {
        progressReporter.generatingEditorStubs();
        try {
            emitEditorSupport(progressReporter, action.execute());
        } catch (Exception e) {
            progressReporter.warn("Python editor stub generation failed: " + e.getMessage());
        }
    }

    @FunctionalInterface
    private interface EditorSupportAction {
        PythonEditorSupport.EditorSupportResult execute() throws Exception;
    }

}
