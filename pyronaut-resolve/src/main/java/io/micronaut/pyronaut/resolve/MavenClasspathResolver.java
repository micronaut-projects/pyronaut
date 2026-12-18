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
package io.micronaut.pyronaut.resolve;

import io.micronaut.pyronaut.config.model.ControlPanelFeature;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.PyronautHome;
import io.micronaut.pyronaut.config.model.PyronautManagedVersions;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.collection.CollectResult;
import org.eclipse.aether.collection.DependencyCollectionException;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.graph.DependencyVisitor;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.util.artifact.JavaScopes;
import org.eclipse.aether.util.filter.DependencyFilterUtils;
import org.eclipse.aether.util.version.GenericVersionScheme;
import org.eclipse.aether.version.InvalidVersionSpecificationException;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Resolves classpaths using Apache Maven Resolver.
 */
@SuppressWarnings({"checkstyle:InnerTypeLast", "checkstyle:NeedBraces"})
public final class MavenClasspathResolver {
    private static final String POM_EXTENSION = "pom";
    private static final String MICRONAUT_PROBLEM_JSON_MODULE = "io.micronaut.problem:micronaut-problem-json";

    private final RepositorySystem repositorySystem;
    private final ProxyConfigurationLoader proxyConfigurationLoader;
    private final Function<String, String> envReader;
    private final Supplier<String> pyronautVersionProvider;
    private final AetherSessionFactory sessionFactory;
    private final BomResolver bomResolver;
    private final TestResourcesScopePlanner testResourcesPlanner;
    private final EditorArtifactResolver editorArtifactResolver;
    private GuestLanguage language = GuestLanguage.PYTHON;
    private boolean everyPlatform;
    private boolean editorArtifacts = true;
    private DependencyLock lock = DependencyLock.off();
    private MavenRepositoryConfiguration configurationOverride;

    /**
     * Creates a resolver with default system settings and a dedicated {@link RepositorySystem}.
     */
    public MavenClasspathResolver() {
        this(AetherSessionFactory.newRepositorySystem(), new ProxyConfigurationLoader(), System::getenv, MavenClasspathResolver::resolvePyronautVersion);
    }

    /**
     * Creates a resolver using the given proxy loader.
     *
     * @param proxyConfigurationLoader proxy settings loader
     */
    public MavenClasspathResolver(ProxyConfigurationLoader proxyConfigurationLoader) {
        this(AetherSessionFactory.newRepositorySystem(), proxyConfigurationLoader, System::getenv, MavenClasspathResolver::resolvePyronautVersion);
    }

    public MavenClasspathResolver(ProxyConfigurationLoader proxyConfigurationLoader,
                                  Function<String, String> envReader) {
        this(AetherSessionFactory.newRepositorySystem(), proxyConfigurationLoader, envReader, MavenClasspathResolver::resolvePyronautVersion);
    }

    public MavenClasspathResolver(ProxyConfigurationLoader proxyConfigurationLoader,
                                  Function<String, String> envReader,
                                  Supplier<String> pyronautVersionProvider) {
        this(AetherSessionFactory.newRepositorySystem(), proxyConfigurationLoader, envReader, pyronautVersionProvider);
    }

    public MavenClasspathResolver(RepositorySystem repositorySystem, ProxyConfigurationLoader proxyConfigurationLoader) {
        this(repositorySystem, proxyConfigurationLoader, System::getenv, MavenClasspathResolver::resolvePyronautVersion);
    }

    MavenClasspathResolver(RepositorySystem repositorySystem,
                           ProxyConfigurationLoader proxyConfigurationLoader,
                           Function<String, String> envReader) {
        this(repositorySystem, proxyConfigurationLoader, envReader, MavenClasspathResolver::resolvePyronautVersion);
    }

    MavenClasspathResolver(RepositorySystem repositorySystem,
                           ProxyConfigurationLoader proxyConfigurationLoader,
                           Function<String, String> envReader,
                           Supplier<String> pyronautVersionProvider) {
        this.repositorySystem = repositorySystem;
        this.proxyConfigurationLoader = proxyConfigurationLoader;
        this.envReader = envReader;
        this.pyronautVersionProvider = pyronautVersionProvider;
        this.sessionFactory = new AetherSessionFactory(repositorySystem, proxyConfigurationLoader, envReader);
        this.bomResolver = new BomResolver(repositorySystem, pyronautVersionProvider);
        this.testResourcesPlanner = new TestResourcesScopePlanner(repositorySystem, envReader);
        this.editorArtifactResolver = new EditorArtifactResolver(repositorySystem);
    }

    /**
     * Creates a resolver sharing an existing {@link RepositorySystem}.
     *
     * @param repositorySystem shared Maven Resolver system
     * @return a configured resolver
     */
    static MavenClasspathResolver sharing(RepositorySystem repositorySystem) {
        return new MavenClasspathResolver(repositorySystem, new ProxyConfigurationLoader(), System::getenv, MavenClasspathResolver::resolvePyronautVersion);
    }

    /**
     * @param language the language whose modules the scopes of a project are given
     * @return this resolver
     */
    public MavenClasspathResolver language(GuestLanguage language) {
        this.language = Objects.requireNonNull(language, "language");
        return this;
    }

    /**
     * Has a scope resolve what it has on any platform for cross-platform dependency locking.
     *
     * @return a resolver view with cross-platform selection enabled
     */
    public MavenClasspathResolver everyPlatform() {
        MavenClasspathResolver copy = new MavenClasspathResolver(
            repositorySystem, proxyConfigurationLoader, envReader, pyronautVersionProvider);
        copy.language = this.language;
        copy.everyPlatform = true;
        copy.editorArtifacts = this.editorArtifacts;
        copy.lock = this.lock;
        copy.configurationOverride = this.configurationOverride;
        return copy;
    }

    /**
     * Omits companion source JAR resolution for editors.
     *
     * @return this resolver
     */
    public MavenClasspathResolver withoutEditorArtifacts() {
        this.editorArtifacts = false;
        return this;
    }

    /**
     * Binds an explicit dependency lock to this resolver instead of global process state.
     *
     * @param lock the lock instance, or {@code null} for {@link DependencyLock#off()}
     * @return this resolver
     */
    public MavenClasspathResolver withLock(DependencyLock lock) {
        this.lock = lock == null ? DependencyLock.off() : lock;
        return this;
    }

    /**
     * @return the dependency lock bound to this resolver
     */
    public DependencyLock lock() {
        return lock;
    }

    MavenClasspathResolver withConfiguration(MavenRepositoryConfiguration configuration) {
        this.configurationOverride = configuration;
        return this;
    }

    /**
     * @param scope a scope
     * @return whether what this machine resolves for the scope matches every other platform
     */
    public static boolean samePlatforms(InstallScope scope) {
        return ScopeCoordinatePlanner.samePlatforms(scope);
    }

    /**
     * Resolves the classpath entries of a scope.
     *
     * @param model               project model
     * @param scope               target scope
     * @param localRepositoryPath local Maven repository directory
     * @param offline             whether network access is disabled
     * @return resolved classpath files
     */
    public List<Path> resolveScope(ProjectModel model,
                                   InstallScope scope,
                                   Path localRepositoryPath,
                                   boolean offline) {
        return resolveScopeDetails(model, scope, localRepositoryPath, offline).classpath();
    }

    /**
     * Resolves development-only Control Panel support for an external Maven or Gradle build.
     *
     * @param localRepositoryPath local Maven repository directory
     * @param offline             whether network access is disabled
     * @param applicationRuntime  application runtime classpath entries
     * @return Control Panel classpath files, or an empty list when disabled
     */
    public List<Path> resolveManagedDevelopmentSupport(Path localRepositoryPath,
                                                       boolean offline,
                                                       List<Path> applicationRuntime) {
        boolean enabled = "true".equalsIgnoreCase(envReader.apply("PYRONAUT_CONTROL_PANEL_ENABLED"));
        if (!enabled) {
            return List.of();
        }
        List<String> features = ControlPanelFeature.detectClasspath(applicationRuntime).stream()
            .map(feature -> ControlPanelFeatureResolver.controlPanelCoordinate(feature.moduleKey()))
            .toList();
        ProjectModel.Settings pyronaut = new ProjectModel.Settings(
            null,
            PyronautManagedVersions.micronautPlatformVersion(),
            List.of(),
            null,
            new ProjectModel.Dependencies(List.of(), features, List.of(), List.of()),
            null,
            new ProjectModel.ControlPanel(true, "/control-panel", false),
            null,
            null,
            null,
            null,
            null,
            null,
            false,
            null
        );
        return resolveScope(new ProjectModel(null, null, pyronaut), InstallScope.DEVELOPMENT_RUNTIME, localRepositoryPath, offline);
    }

    /**
     * Resolves detailed scope outputs including graph root and editor artifacts.
     *
     * @param model               project model
     * @param scope               target scope
     * @param localRepositoryPath local Maven repository directory
     * @param offline             whether network access is disabled
     * @return resolved scope details
     */
    public ResolvedScopeDetails resolveScopeDetails(ProjectModel model,
                                                    InstallScope scope,
                                                    Path localRepositoryPath,
                                                    boolean offline) {
        return resolveScopeDetails(model, scope, localRepositoryPath, offline, false);
    }

    public ResolvedScopeDetails resolveScopeDetails(ProjectModel model,
                                                    InstallScope scope,
                                                    Path localRepositoryPath,
                                                    boolean offline,
                                                    boolean forceUpdates) {
        return resolveScopeDetails(model, scope, localRepositoryPath, offline, forceUpdates, null);
    }

    public ResolvedScopeDetails resolveScopeDetails(ProjectModel model,
                                                    InstallScope scope,
                                                    Path localRepositoryPath,
                                                    boolean offline,
                                                    boolean forceUpdates,
                                                    DependencyProgressListener progressListener) {
        return resolveScopeDetails(model, scope, localRepositoryPath, offline, forceUpdates, progressListener, null);
    }

    /**
     * Resolves a scope for a project rooted at {@code projectDirectory}.
     *
     * @param model               project model
     * @param scope               target scope
     * @param localRepositoryPath local Maven repository directory
     * @param offline             whether network access is disabled
     * @param forceUpdates        whether snapshot/remote updates should be forced
     * @param progressListener    progress callback, or {@code null}
     * @param projectDirectory    project root used to resolve relative repositories, or {@code null}
     * @return resolved scope details
     */
    public ResolvedScopeDetails resolveScopeDetails(ProjectModel model,
                                                    InstallScope scope,
                                                    Path localRepositoryPath,
                                                    boolean offline,
                                                    boolean forceUpdates,
                                                    DependencyProgressListener progressListener,
                                                    Path projectDirectory) {
        return resolveScopeDetails(model, scope, localRepositoryPath, offline, forceUpdates, progressListener, projectDirectory, true, false);
    }

    /**
     * Resolves the runtime scope together with the Test Resources client, for a launch that uses Test Resources
     * but has no development runtime of its own: a direct-source {@code dev} or {@code test}. The runtime scope
     * itself never carries the client, which belongs to the development and test scopes only.
     *
     * @param model the launch model, with Test Resources enabled
     * @param localRepositoryPath the local Maven repository
     * @param progressListener the resolution progress listener, or {@code null}
     * @return the runtime classpath with the client
     */
    public ResolvedScopeDetails resolveRuntimeWithTestResourcesClientDetails(ProjectModel model,
                                                                            Path localRepositoryPath,
                                                                            DependencyProgressListener progressListener) {
        return resolveScopeDetails(model, InstallScope.RUNTIME, localRepositoryPath, false, false, progressListener, null, true, true);
    }

    public ResolvedScopeDetails resolveTestResourcesProviderDetails(ProjectModel model,
                                                                    Path localRepositoryPath,
                                                                    boolean offline,
                                                                    boolean forceUpdates) {
        return resolveTestResourcesProviderDetails(model, localRepositoryPath, offline, forceUpdates, null);
    }

    public ResolvedScopeDetails resolveTestResourcesProviderDetails(ProjectModel model,
                                                                    Path localRepositoryPath,
                                                                    boolean offline,
                                                                    boolean forceUpdates,
                                                                    DependencyProgressListener progressListener) {
        return resolveScopeDetails(
            model,
            InstallScope.TEST_RESOURCES_SERVER,
            localRepositoryPath,
            offline,
            forceUpdates,
            progressListener,
            null,
            false,
            false
        );
    }

    public List<Path> resolveToolArtifacts(ProjectModel model,
                                           List<Artifact> artifacts,
                                           Path localRepositoryPath,
                                           boolean offline,
                                           boolean forceUpdates) {
        return resolveToolArtifacts(model, artifacts, localRepositoryPath, offline, forceUpdates, null);
    }

    public List<Path> resolveToolArtifacts(ProjectModel model,
                                           List<Artifact> artifacts,
                                           Path localRepositoryPath,
                                           boolean offline,
                                           boolean forceUpdates,
                                           DependencyProgressListener progressListener) {
        return resolveToolArtifacts(model, artifacts, localRepositoryPath, offline, forceUpdates, progressListener, null);
    }

    public List<Path> resolveToolArtifacts(ProjectModel model,
                                           List<Artifact> artifacts,
                                           Path localRepositoryPath,
                                           boolean offline,
                                           boolean forceUpdates,
                                           DependencyProgressListener progressListener,
                                           Path projectDirectory) {
        if (artifacts.isEmpty()) {
            return List.of();
        }
        DependencyLock activeLock = this.lock;
        MavenRepositoryConfiguration configuration = loadConfiguration();
        List<RemoteRepository> requestedRepositories = sessionFactory.repositoriesForResolution(
            model, configuration, forceUpdates, projectDirectory, snapshotRepositoryRequired(model));
        ProxyConfigurationLoader.ProxyConfiguration proxyConfiguration = sessionFactory.loadProxy();
        try (CloseableSession session = sessionFactory.newSession(
            localRepositoryPath, offline, proxyConfiguration, forceUpdates, progressListener, activeLock, configuration)) {
            List<RemoteRepository> repositories = activeLock.repositories(repositorySystem.newResolutionRepositories(session, requestedRepositories));
            List<ArtifactRequest> requests = artifacts.stream()
                .map(artifact -> new ArtifactRequest(artifact, repositories, null))
                .toList();
            if (progressListener != null) {
                progressListener.reset();
                progressListener.begin();
                artifacts.forEach(artifact -> progressListener.artifactPlanned(artifact.toString()));
            }
            List<ArtifactResult> results = repositorySystem.resolveArtifacts(session, requests);
            for (ArtifactResult result : results) {
                configuration.verification().verifyArtifact(result.getArtifact());
            }
            List<Path> resolved = results.stream()
                .map(ArtifactResult::getArtifact)
                .map(Artifact::getPath)
                .filter(Objects::nonNull)
                .map(Path::toAbsolutePath)
                .map(Path::normalize)
                .toList();
            activeLock.check();
            configuration.verification().check();
            return resolved;
        } catch (ArtifactResolutionException e) {
            if (progressListener != null) {
                e.getResults().stream()
                    .map(ArtifactResult::getRequest)
                    .map(ArtifactRequest::getArtifact)
                    .filter(Objects::nonNull)
                    .forEach(artifact -> progressListener.artifactFailed(artifact.toString()));
            }
            List<String> unresolved = e.getResults().stream()
                .filter(result -> !result.isResolved())
                .map(ArtifactResult::getRequest)
                .map(ArtifactRequest::getArtifact)
                .filter(Objects::nonNull)
                .map(Artifact::toString)
                .distinct()
                .toList();
            String mode = offline ? " in offline mode" : "";
            String details = unresolved.isEmpty() ? "" : ": " + String.join(", ", unresolved.stream().limit(8).toList());
            if (unresolved.size() > 8) {
                details += " (+" + (unresolved.size() - 8) + " more)";
            }
            if (proxyConfiguration != null) {
                details += " (proxy " + proxyConfiguration.summary() + ")";
            }
            details += activeLock.resolutionHint();
            throw new ProjectModelException("Failed to resolve required Pyronaut tool runtime artifacts" + mode + details, e);
        }
    }

    private ResolvedScopeDetails resolveScopeDetails(ProjectModel model,
                                                     InstallScope scope,
                                                     Path localRepositoryPath,
                                                     boolean offline,
                                                     boolean forceUpdates,
                                                     DependencyProgressListener progressListener,
                                                     Path projectDirectory,
                                                     boolean includeDefaultDependencies,
                                                     boolean withTestResourcesClient) {
        DependencyLock activeLock = this.lock;
        MavenRepositoryConfiguration configuration = loadConfiguration();
        List<RemoteRepository> requestedRepositories = sessionFactory.repositoriesForResolution(
            model, configuration, forceUpdates, projectDirectory, snapshotRepositoryRequired(model));
        ProxyConfigurationLoader.ProxyConfiguration proxyConfiguration = sessionFactory.loadProxy();
        try (CloseableSession session = sessionFactory.newSession(
            localRepositoryPath, offline, proxyConfiguration, forceUpdates, progressListener, activeLock, configuration)) {
            List<RemoteRepository> repositories = activeLock.repositories(repositorySystem.newResolutionRepositories(session, requestedRepositories));
            List<Dependency> managedDependencies = bomResolver.managedDependencies(
                model, repositories, session, testResourcesPlanner.isTestResourcesDisabledViaEnvironment());
            if (progressListener != null) {
                progressListener.reset();
            }
            Map<String, String> managedVersions = managedVersions(managedDependencies, configuration);
            List<String> scopeCoordinates = scope == InstallScope.TEST_RESOURCES_SERVER
                ? testResourcesPlanner.resolveTestResourcesServerCoordinates(
                    model, repositories, managedDependencies, managedVersions,
                    configuration.versionOverrides(), includeDefaultDependencies, session)
                : TestResourcesClientModule.withClientIf(withTestResourcesClient, ScopeCoordinatePlanner.coordinatesForScope(
                    model, scope, managedVersions, includeDefaultDependencies, language, everyPlatform, testResourcesPlanner),
                    model, testResourcesPlanner.testResourcesClientCoordinate(model, managedVersions));
            LinkedHashSet<String> coordinates = new LinkedHashSet<>(scopeCoordinates);
            if (coordinates.isEmpty()) {
                activeLock.check();
                configuration.verification().check();
                return new ResolvedScopeDetails(List.of(), null, List.of(), configuration.verification().verifiedArtifacts());
            }

            ScopeRequest request = new ScopeRequest(model, scope, session, new CollectRequest(), managedVersions,
                configuration.versionOverrides(), progressListener, withTestResourcesClient);
            request.collect().setRepositories(repositories);
            managedDependencies.forEach(request.collect()::addManagedDependency);
            request.addScopeDependencies(coordinates);

            CollectResult collected = collectPlanned(request);
            DependencyRequest dependencyRequest = new DependencyRequest(
                collected.getRoot(),
                DependencyFilterUtils.classpathFilter(JavaScopes.RUNTIME)
            );

            DependencyResult result = repositorySystem.resolveDependencies(session, dependencyRequest);
            if (forceUpdates && !offline && AetherSessionFactory.evictResolvedArtifacts(localRepositoryPath, result)) {
                result = repositorySystem.resolveDependencies(session, dependencyRequest);
            }
            result = withControlPanelFeatures(request, coordinates, result);
            List<Path> classpath = result.getArtifactResults().stream()
                .map(ArtifactResult::getArtifact)
                .filter(Objects::nonNull)
                .filter(artifact -> !POM_EXTENSION.equals(artifact.getExtension()))
                .map(Artifact::getPath)
                .filter(Objects::nonNull)
                .map(Path::toAbsolutePath)
                .distinct()
                .sorted(Comparator.naturalOrder())
                .toList();
            List<Artifact> editorBinaries = result.getArtifactResults().stream()
                .map(ArtifactResult::getArtifact)
                .filter(Objects::nonNull)
                .toList();
            editorBinaries.forEach(configuration.verification()::verifyArtifact);
            List<ResolvedEditorArtifact> resolvedEditorArtifacts = this.editorArtifacts
                ? editorArtifactResolver.resolveEditorArtifacts(editorBinaries, repositories, session).stream()
                    .map(entry -> new ResolvedEditorArtifact(entry.groupId(), entry.artifactId(), entry.version(), entry.binaryJar(), entry.sourceJar()))
                    .toList()
                : List.of();
            ControlPanelFeatureResolver.validateProductionControlPanelSecurity(model, scope, result);
            activeLock.check();
            configuration.verification().check();
            return new ResolvedScopeDetails(classpath, result.getRoot(), resolvedEditorArtifacts,
                configuration.verification().verifiedArtifacts());
        } catch (DependencyResolutionException | DependencyCollectionException e) {
            throw scopeResolutionFailure(e, scope, localRepositoryPath, offline, proxyConfiguration, activeLock);
        }
    }

    // The version of each module the BOMs manage, the first BOM that manages a module first, and those the
    // settings of the user override
    private static Map<String, String> managedVersions(List<Dependency> managedDependencies,
                                                       MavenRepositoryConfiguration configuration) {
        Map<String, String> managedVersions = new LinkedHashMap<>();
        for (Dependency dependency : managedDependencies) {
            Artifact artifact = dependency.getArtifact();
            if (artifact != null && artifact.getVersion() != null && !artifact.getVersion().isBlank()) {
                managedVersions.putIfAbsent(artifact.getGroupId() + ":" + artifact.getArtifactId(), artifact.getVersion());
            }
        }
        atLeastPackagedProblemJson(managedVersions);
        managedVersions.putAll(configuration.versionOverrides());
        return managedVersions;
    }

    /**
     * Raises a managed Problem JSON older than the one Pyronaut is built with (the platform's 5.1.0 lacks the 422
     * violation status) to it, so errors are answered as under {@code pyronaut run}; newer or unmanaged ones stay.
     *
     * @param managedVersions the managed versions by module, changed in place
     */
    static void atLeastPackagedProblemJson(Map<String, String> managedVersions) {
        String packaged = ScopeCoordinatePlanner.normalizedVersion(PyronautManagedVersions.micronautProblemJsonVersion());
        if (packaged == null) {
            return;
        }
        managedVersions.computeIfPresent(MICRONAUT_PROBLEM_JSON_MODULE, (module, managed) -> {
            try {
                GenericVersionScheme scheme = new GenericVersionScheme();
                return scheme.parseVersion(managed).compareTo(scheme.parseVersion(packaged)) >= 0 ? managed : packaged;
            } catch (InvalidVersionSpecificationException _) {
                return managed;
            }
        });
    }

    // Collects the dependencies of a scope, and plans what the progress shows: the Pyronaut BOM, where versionless
    // Pyronaut modules need it, and every artifact of the graph
    private CollectResult collectPlanned(ScopeRequest request) throws DependencyCollectionException {
        CollectResult collected = repositorySystem.collectDependencies(request.session(), request.collect());
        DependencyProgressListener progressListener = request.progressListener();
        if (progressListener == null) {
            return collected;
        }
        progressListener.begin();
        ProjectModel model = request.model();
        String toolVersion = model.settings() != null && BomResolver.requiresPyronautManagedDependencies(model)
            ? ScopeCoordinatePlanner.normalizedVersion(pyronautVersionProvider.get())
            : null;
        if (toolVersion != null) {
            progressListener.artifactPlanned(BomResolver.PYRONAUT_GROUP + ":" + BomResolver.PYRONAUT_BOM_ARTIFACT + ":pom:" + toolVersion);
        }
        planArtifacts(collected.getRoot(), progressListener);
        return collected;
    }

    // The development runtime of a project with the control panel resolves the modules of the panels its
    // dependencies call for as well, once it is known what they are
    private DependencyResult withControlPanelFeatures(ScopeRequest request,
                                                      Set<String> coordinates,
                                                      DependencyResult result) throws DependencyCollectionException,
        DependencyResolutionException {
        List<String> featureCoordinates = request.scope() == InstallScope.DEVELOPMENT_RUNTIME
            && coordinates.contains(ControlPanelFeatureResolver.controlPanelUiCoordinate())
            ? ControlPanelFeatureResolver.controlPanelFeatureCoordinates(request.model(), result)
            : List.of();
        if (featureCoordinates.isEmpty()) {
            return result;
        }
        request.addDependencies(featureCoordinates);
        CollectResult collected = repositorySystem.collectDependencies(request.session(), request.collect());
        if (request.progressListener() != null) {
            planArtifacts(collected.getRoot(), request.progressListener());
        }
        DependencyRequest dependencyRequest = new DependencyRequest(
            collected.getRoot(),
            DependencyFilterUtils.classpathFilter(JavaScopes.RUNTIME)
        );
        return repositorySystem.resolveDependencies(request.session(), dependencyRequest);
    }

    private static ProjectModelException scopeResolutionFailure(Exception e,
                                                                InstallScope scope,
                                                                Path localRepositoryPath,
                                                                boolean offline,
                                                                ProxyConfigurationLoader.ProxyConfiguration proxyConfiguration,
                                                                DependencyLock activeLock) {
        String message = "Dependency resolution failed for scope '" + scope.cliValue() + "': " + e.getMessage()
            + AetherSessionFactory.missingDescriptorDetails(e, localRepositoryPath, offline);
        if (proxyConfiguration != null) {
            message = message + " (proxy " + proxyConfiguration.summary() + ")";
        }
        message = message + activeLock.resolutionHint();
        return new ProjectModelException(message, e);
    }

    private static void planArtifacts(DependencyNode root, DependencyProgressListener progressListener) {
        root.accept(new DependencyVisitor() {
            @Override
            public boolean visitEnter(DependencyNode node) {
                if (node.getArtifact() != null) {
                    progressListener.artifactPlanned(node.getArtifact().toString());
                }
                return true;
            }

            @Override
            public boolean visitLeave(DependencyNode node) {
                return true;
            }
        });
    }

    private MavenRepositoryConfiguration loadConfiguration() {
        return configurationOverride != null ? configurationOverride : MavenRepositoryConfiguration.load();
    }

    /**
     * Returns whether this resolver invokes Test Resources server dependencies for the model.
     *
     * @param model project model
     * @return {@code true} if Test Resources server dependencies should be resolved
     */
    public boolean resolvesTestResourcesServer(ProjectModel model) {
        return testResourcesPlanner.resolvesTestResourcesServer(model);
    }

    /**
     * @return whether Test Resources are disabled via {@code PYRONAUT_TEST_RESOURCES_DISABLED}
     */
    public boolean isTestResourcesDisabledViaEnvironment() {
        return testResourcesPlanner.isTestResourcesDisabledViaEnvironment();
    }

    List<String> coordinatesForScope(ProjectModel model, InstallScope scope, Map<String, String> managedVersions) {
        return ScopeCoordinatePlanner.coordinatesForScope(
            model, scope, managedVersions, true, language, everyPlatform, testResourcesPlanner);
    }

    public static List<RemoteRepository> toRepositories(List<String> configuredRepositories, boolean forceUpdates) {
        return AetherSessionFactory.toRepositories(configuredRepositories, forceUpdates, null, false);
    }

    static List<RemoteRepository> toRepositories(List<String> configuredRepositories,
                                                 boolean forceUpdates,
                                                 Path projectDirectory) {
        return AetherSessionFactory.toRepositories(configuredRepositories, forceUpdates, projectDirectory, false);
    }

    /**
     * Resolves the local Maven repository directory.
     *
     * @return local Maven repository path
     */
    public static Path resolveLocalMavenRepository() {
        String configuredLocalRepo = System.getProperty("maven.repo.local");
        if (configuredLocalRepo != null && !configuredLocalRepo.isBlank()) {
            return Path.of(configuredLocalRepo).toAbsolutePath().normalize();
        }
        return PyronautHome.userHome().resolve(".m2").resolve("repository");
    }

    private boolean snapshotRepositoryRequired(ProjectModel model) {
        if (model == null || model.settings() == null) {
            return false;
        }
        String coreVersion = ScopeCoordinatePlanner.normalizedVersion(model.settings().coreVersion());
        if (coreVersion != null && coreVersion.endsWith("-SNAPSHOT")) {
            return true;
        }
        String pyronautVersion = BomResolver.requiresPyronautManagedDependencies(model)
            ? ScopeCoordinatePlanner.normalizedVersion(pyronautVersionProvider.get())
            : null;
        return pyronautVersion != null && pyronautVersion.endsWith("-SNAPSHOT");
    }

    private static String resolvePyronautVersion() {
        String configuredVersion = System.getProperty("pyronaut.version");
        if (configuredVersion != null && !configuredVersion.isBlank()) {
            return configuredVersion;
        }
        Package pkg = MavenClasspathResolver.class.getPackage();
        return pkg == null ? null : pkg.getImplementationVersion();
    }

    /**
     * Resolved scope details including classpath, dependency tree root, editor artifacts, and verification metadata.
     *
     * @param classpath         resolved classpath JARs
     * @param root              dependency graph root
     * @param editorArtifacts   optional companion source JARs
     * @param verifiedArtifacts artifacts verified against user settings
     */
    public record ResolvedScopeDetails(List<Path> classpath,
                                       DependencyNode root,
                                       List<ResolvedEditorArtifact> editorArtifacts,
                                       List<MavenArtifactVerification.VerifiedArtifact> verifiedArtifacts) {
        public ResolvedScopeDetails(List<Path> classpath, DependencyNode root, List<ResolvedEditorArtifact> editorArtifacts) {
            this(classpath, root, editorArtifacts, List.of());
        }
    }

    /**
     * A resolved binary artifact together with its optional sources JAR.
     *
     * @param groupId    Maven group ID
     * @param artifactId Maven artifact ID
     * @param version    resolved version
     * @param binaryJar  path to the binary JAR
     * @param sourceJar  path to the optional sources JAR, or {@code null}
     */
    public record ResolvedEditorArtifact(String groupId, String artifactId, String version, Path binaryJar, Path sourceJar) {
    }

    /**
     * The request of the dependencies of a scope, and what a coordinate of the scope is turned into a dependency with.
     *
     * @param model            the project model
     * @param scope            the scope
     * @param session          the session the scope is resolved in
     * @param collect          the request the dependencies are collected with
     * @param managedVersions  the managed version of each module
     * @param versionOverrides the versions the settings of the user override
     * @param progressListener what shows the progress, or null
     * @param withTestResourcesClient whether a resolution of the runtime asks for the Test Resources client
     */
    private record ScopeRequest(ProjectModel model,
                                InstallScope scope,
                                CloseableSession session,
                                CollectRequest collect,
                                Map<String, String> managedVersions,
                                Map<String, String> versionOverrides,
                                DependencyProgressListener progressListener,
                                boolean withTestResourcesClient) {

        void addDependencies(Collection<String> coordinates) {
            for (String coordinate : coordinates) {
                collect.addDependency(
                    ScopeCoordinatePlanner.toDependency(model, scope, coordinate, managedVersions, versionOverrides));
            }
        }

        // the dependencies of the scope itself: a production runtime's exclude the Test Resources client
        void addScopeDependencies(Collection<String> coordinates) {
            for (String coordinate : coordinates) {
                collect.addDependency(TestResourcesClientModule.forScope(
                    ScopeCoordinatePlanner.toDependency(model, scope, coordinate, managedVersions, versionOverrides),
                    scope, withTestResourcesClient));
            }
        }
    }
}
