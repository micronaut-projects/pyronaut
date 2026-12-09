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

import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.testresources.buildtools.MavenDependency;
import io.micronaut.testresources.buildtools.ModuleIdentifier;
import io.micronaut.testresources.buildtools.TestResourcesClasspath;
import io.micronaut.testresources.buildtools.VersionInfo;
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
import org.eclipse.aether.util.artifact.JavaScopes;
import org.eclipse.aether.util.filter.DependencyFilterUtils;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;
import org.eclipse.aether.util.graph.visitor.FilteringDependencyVisitor;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Computes Micronaut Test Resources client and server classpath coordinates.
 */
final class TestResourcesScopePlanner {
    private static final String TEST_RESOURCES_CLIENT_MODULE = "io.micronaut.testresources:micronaut-test-resources-client";
    private static final String TEST_RESOURCES_GROUP = "io.micronaut.testresources";
    private static final Set<String> EXTRA_FORBIDDEN_SERVER_MODULES = Set.of(
        "io.micronaut.testresources:micronaut-test-resources-build-tools",
        TEST_RESOURCES_CLIENT_MODULE
    );

    private final RepositorySystem repositorySystem;
    private final Function<String, String> envReader;

    TestResourcesScopePlanner(RepositorySystem repositorySystem, Function<String, String> envReader) {
        this.repositorySystem = repositorySystem;
        this.envReader = envReader;
    }

    boolean isTestResourcesDisabledViaEnvironment() {
        String value = envReader.apply("PYRONAUT_TEST_RESOURCES_DISABLED");
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("1")
            || normalized.equals("true")
            || normalized.equals("yes")
            || normalized.equals("on");
    }

    boolean resolvesTestResourcesServer(ProjectModel model) {
        if (isTestResourcesDisabledViaEnvironment()
            || model.settings() == null
            || model.settings().testResources() == null) {
            return false;
        }
        ProjectModel.TestResources testResources = model.settings().testResources();
        return Boolean.TRUE.equals(testResources.enabled())
            && (testResources.configured() || supportsDefaultTestResourcesResolution(model, testResources));
    }

    String testResourcesClientCoordinate(ProjectModel model, Map<String, String> managedVersions) {
        if (isTestResourcesDisabledViaEnvironment()
            || model.settings() == null
            || model.settings().testResources() == null) {
            return null;
        }
        ProjectModel.TestResources testResources = model.settings().testResources();
        if (!Boolean.TRUE.equals(testResources.enabled())) {
            return null;
        }
        if (!testResources.configured() && !supportsDefaultTestResourcesResolution(model, testResources)) {
            return null;
        }
        return TEST_RESOURCES_CLIENT_MODULE + ":" + defaultTestResourcesVersion(testResources, managedVersions);
    }

    List<String> testResourcesServerCoordinates(ProjectModel model,
                                                Map<String, String> managedVersions,
                                                boolean includeDefaultDependencies) {
        return testResourcesServerCoordinates(
            model,
            managedVersions,
            includeDefaultDependencies,
            appDependenciesForServerInference(model)
        );
    }

    List<String> resolveTestResourcesServerCoordinates(ProjectModel model,
                                                       List<RemoteRepository> repositories,
                                                       List<Dependency> managedDependencies,
                                                       Map<String, String> managedVersions,
                                                       Map<String, String> versionOverrides,
                                                       boolean includeDefaultDependencies,
                                                       CloseableSession session) throws DependencyCollectionException {
        List<MavenDependency> appDependencies = List.of();
        if (resolvesTestResourcesServer(model)
            && !Boolean.FALSE.equals(model.settings().testResources().inferClasspath())) {
            appDependencies = appDependenciesForServerInference(
                model,
                repositories,
                managedDependencies,
                managedVersions,
                versionOverrides,
                session
            );
        }
        return testResourcesServerCoordinates(model, managedVersions, includeDefaultDependencies, appDependencies);
    }

    private List<String> testResourcesServerCoordinates(ProjectModel model,
                                                        Map<String, String> managedVersions,
                                                        boolean includeDefaultDependencies,
                                                        List<MavenDependency> appDependencies) {
        if (!resolvesTestResourcesServer(model)) {
            return List.of();
        }
        ProjectModel.TestResources testResources = model.settings().testResources();
        String version = defaultTestResourcesVersion(testResources, managedVersions);
        LinkedHashSet<String> resolvedCoordinates = new LinkedHashSet<>();
        if (includeDefaultDependencies) {
            resolvedCoordinates.addAll(defaultServerCoordinates(version));
        }
        LinkedHashSet<MavenDependency> coordinates = new LinkedHashSet<>(
            inferredServerDependencies(testResources, version, appDependencies));

        coordinates.addAll(additionalTestResourcesModules(testResources, version, managedVersions));

        // the build tools name the fat server: the server of the version takes its place
        String serverModule = InstallScope.testResourcesServerModule(version);
        coordinates.stream()
            .map(dependency -> InstallScope.isTestResourcesServerModule(dependency.getGroup() + ":" + dependency.getArtifact())
                ? new MavenDependency(TEST_RESOURCES_GROUP, serverModule.substring(serverModule.indexOf(':') + 1), dependency.getVersion())
                : dependency)
            .filter(TestResourcesScopePlanner::isDependencyAllowedOnServerClasspath)
            .map(TestResourcesScopePlanner::coordinate)
            .forEach(resolvedCoordinates::add);
        return List.copyOf(resolvedCoordinates);
    }

    private static List<MavenDependency> additionalTestResourcesModules(ProjectModel.TestResources testResources,
                                                                        String version,
                                                                        Map<String, String> managedVersions) {
        List<String> additionalModules = testResources.additionalModules() == null ? List.of() : testResources.additionalModules();
        return additionalModules.stream()
            .map(additionalModule -> normalizeAdditionalModuleCoordinate(additionalModule, version, managedVersions))
            .filter(Objects::nonNull)
            .toList();
    }

    // The modules the server always has, those of Test Resources at its version where one is known
    private static List<String> defaultServerCoordinates(String version) {
        return InstallScope.testResourcesServerDefaults(version).stream()
            .map(dependency -> dependency.startsWith(TEST_RESOURCES_GROUP + ":") && version != null
                ? dependency + ":" + version
                : dependency)
            .toList();
    }

    // The modules of the server the dependencies of the application call for, unless inference is turned off
    private static List<MavenDependency> inferredServerDependencies(ProjectModel.TestResources testResources,
                                                                    String version,
                                                                    List<MavenDependency> appDependencies) {
        if (Boolean.FALSE.equals(testResources.inferClasspath())) {
            return List.of();
        }
        return version == null
            ? TestResourcesClasspath.inferTestResourcesClasspath(appDependencies)
            : TestResourcesClasspath.inferTestResourcesClasspath(appDependencies, version);
    }

    private static List<MavenDependency> appDependenciesForServerInference(ProjectModel model) {
        if (model.settings() == null || model.settings().dependencies() == null) {
            return List.of();
        }
        ProjectModel.Dependencies dependencies = model.settings().dependencies();
        LinkedHashSet<MavenDependency> appCoordinates = new LinkedHashSet<>();
        if (dependencies.runtime() != null) {
            dependencies.runtime().stream()
                .map(TestResourcesScopePlanner::toMavenDependency)
                .filter(Objects::nonNull)
                .forEach(appCoordinates::add);
        }
        if (dependencies.test() != null) {
            dependencies.test().stream()
                .map(TestResourcesScopePlanner::toMavenDependency)
                .filter(Objects::nonNull)
                .forEach(appCoordinates::add);
        }
        return List.copyOf(appCoordinates);
    }

    private List<MavenDependency> appDependenciesForServerInference(ProjectModel model,
                                                                    List<RemoteRepository> repositories,
                                                                    List<Dependency> managedDependencies,
                                                                    Map<String, String> managedVersions,
                                                                    Map<String, String> versionOverrides,
                                                                    CloseableSession session)
        throws DependencyCollectionException {
        if (model.settings() == null || model.settings().dependencies() == null) {
            return List.of();
        }
        ProjectModel.Dependencies dependencies = model.settings().dependencies();
        LinkedHashSet<MavenDependency> appCoordinates = new LinkedHashSet<>();
        CollectRequest request = new CollectRequest();
        request.setRepositories(repositories);
        managedDependencies.forEach(request::addManagedDependency);
        if (dependencies.runtime() != null) {
            dependencies.runtime().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(coordinate -> !coordinate.isEmpty())
                .map(coordinate -> ScopeCoordinatePlanner.toDependency(
                    model, InstallScope.RUNTIME, coordinate, managedVersions, versionOverrides))
                .forEach(request::addDependency);
        }
        if (dependencies.test() != null) {
            dependencies.test().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(coordinate -> !coordinate.isEmpty())
                .map(coordinate -> ScopeCoordinatePlanner.toDependency(
                    model, InstallScope.TEST, coordinate, managedVersions, versionOverrides))
                .forEach(request::addDependency);
        }
        if (request.getDependencies().isEmpty()) {
            return List.of();
        }
        CollectResult collected = repositorySystem.collectDependencies(session, request);
        collected.getRoot().accept(
            new FilteringDependencyVisitor(new DependencyVisitor() {
                @Override
                public boolean visitEnter(DependencyNode node) {
                    if (node.getData().containsKey(ConflictResolver.NODE_DATA_WINNER)) {
                        return false;
                    }
                    Artifact artifact = node.getArtifact();
                    if (artifact != null) {
                        appCoordinates.add(new MavenDependency(
                            artifact.getGroupId(),
                            artifact.getArtifactId(),
                            artifact.getVersion()
                        ));
                    }
                    return true;
                }

                @Override
                public boolean visitLeave(DependencyNode node) {
                    return true;
                }
            }, DependencyFilterUtils.classpathFilter(JavaScopes.RUNTIME)
        ));
        return List.copyOf(appCoordinates);
    }

    private static MavenDependency normalizeAdditionalModuleCoordinate(String value,
                                                                       String testResourcesVersion,
                                                                       Map<String, String> managedVersions) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.contains(":")) {
            String[] parts = trimmed.split(":");
            if (parts.length == 2) {
                String version = TEST_RESOURCES_GROUP.equals(parts[0])
                    ? testResourcesVersion
                    : ScopeCoordinatePlanner.normalizedVersion(managedVersions.get(parts[0] + ":" + parts[1]));
                return new MavenDependency(parts[0], parts[1], version);
            }
            if (parts.length == 3) {
                return new MavenDependency(parts[0], parts[1], parts[2]);
            }
            throw new ProjectModelException("Invalid dependency coordinate: '" + trimmed + "'. Expected group:artifact[:version]");
        }

        String artifactId = trimmed.startsWith("micronaut-test-resources-")
            ? trimmed
            : "micronaut-test-resources-" + trimmed;
        return new MavenDependency(TEST_RESOURCES_GROUP, artifactId, testResourcesVersion);
    }

    private static boolean supportsDefaultTestResourcesResolution(ProjectModel model,
                                                                  ProjectModel.TestResources testResources) {
        if (testResources.version() != null && !testResources.version().isBlank()) {
            return true;
        }
        if (model.settings() == null
            || (model.settings().coreVersion() == null && model.settings().platformVersion() == null)) {
            return false;
        }
        return ScopeCoordinatePlanner.normalizedVersion(model.settings().coreVersion()) != null
            || ScopeCoordinatePlanner.normalizedVersion(model.settings().platformVersion()) != null;
    }

    // Whether the server of the Test Resources version is the thin one
    static boolean thinServerSelected(ProjectModel model, Map<String, String> managedVersions) {
        ProjectModel.TestResources testResources = model.settings() == null ? null : model.settings().testResources();
        return testResources != null && InstallScope.TEST_RESOURCES_SERVER_MODULE.equals(
            InstallScope.testResourcesServerModule(defaultTestResourcesVersion(testResources, managedVersions)));
    }

    private static String defaultTestResourcesVersion(ProjectModel.TestResources testResources,
                                                      Map<String, String> managedVersions) {
        String configured = ScopeCoordinatePlanner.normalizedVersion(testResources.version());
        if (configured != null) {
            return configured;
        }
        for (String server : List.of(InstallScope.TEST_RESOURCES_SERVER_MODULE, InstallScope.BUNDLED_TEST_RESOURCES_SERVER_MODULE)) {
            String managedServer = ScopeCoordinatePlanner.normalizedVersion(managedVersions.get(server));
            if (managedServer != null) {
                return managedServer;
            }
        }
        String managedClient = ScopeCoordinatePlanner.normalizedVersion(managedVersions.get(TEST_RESOURCES_CLIENT_MODULE));
        if (managedClient != null) {
            return managedClient;
        }
        return ScopeCoordinatePlanner.normalizedVersion(VersionInfo.getVersion());
    }

    private static boolean isDependencyAllowedOnServerClasspath(MavenDependency dependency) {
        if (EXTRA_FORBIDDEN_SERVER_MODULES.contains(dependency.getGroup() + ":" + dependency.getArtifact())) {
            return false;
        }
        return TestResourcesClasspath.isDependencyAllowedOnServerClasspath(
            new ModuleIdentifier(dependency.getGroup(), dependency.getArtifact())
        );
    }

    private static String coordinate(MavenDependency dependency) {
        if (dependency.getVersion() == null || dependency.getVersion().isBlank()) {
            return dependency.getGroup() + ":" + dependency.getArtifact();
        }
        return dependency.getGroup() + ":" + dependency.getArtifact() + ":" + dependency.getVersion();
    }

    private static MavenDependency toMavenDependency(String coordinate) {
        if (coordinate == null) {
            return null;
        }
        String trimmed = coordinate.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String[] parts = trimmed.split(":");
        if (parts.length == 2) {
            return new MavenDependency(parts[0], parts[1], null);
        }
        if (parts.length == 3) {
            return new MavenDependency(parts[0], parts[1], parts[2]);
        }
        if (parts.length == 4 || parts.length == 5) {
            return new MavenDependency(parts[0], parts[1], parts[parts.length - 1]);
        }
        throw new ProjectModelException("Invalid dependency coordinate: '" + coordinate
            + "'. Expected group:artifact[:version], group:artifact:extension:version"
            + " or group:artifact:extension:classifier:version");
    }
}
