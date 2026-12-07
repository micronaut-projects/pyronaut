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
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactDescriptorException;
import org.eclipse.aether.resolution.ArtifactDescriptorRequest;
import org.eclipse.aether.resolution.ArtifactDescriptorResult;
import org.eclipse.aether.util.artifact.JavaScopes;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Resolves managed dependencies from Micronaut Core, Micronaut Platform, Test Resources, Pyronaut, and user BOMs.
 */
final class BomResolver {
    static final String PYRONAUT_GROUP = "io.micronaut.pyronaut";
    static final String PYRONAUT_BOM_ARTIFACT = "micronaut-pyronaut-bom";

    private final RepositorySystem repositorySystem;
    private final Supplier<String> pyronautVersionProvider;

    BomResolver(RepositorySystem repositorySystem, Supplier<String> pyronautVersionProvider) {
        this.repositorySystem = repositorySystem;
        this.pyronautVersionProvider = pyronautVersionProvider;
    }

    List<Dependency> managedDependencies(ProjectModel model,
                                         List<RemoteRepository> repositories,
                                         CloseableSession session,
                                         boolean testResourcesDisabled) {
        if (model.settings() == null) {
            return List.of();
        }
        String coreVersion = ScopeCoordinatePlanner.normalizedVersion(model.settings().coreVersion());
        String platformVersion = ScopeCoordinatePlanner.normalizedVersion(model.settings().platformVersion());
        ProjectModel.TestResources testResources = model.settings().testResources();
        String testResourcesVersion = !testResourcesDisabled
            && testResources != null && Boolean.TRUE.equals(testResources.enabled())
            ? ScopeCoordinatePlanner.normalizedVersion(testResources.version())
            : null;
        ProjectModel.Dependencies configured = model.settings().dependencies();
        if (coreVersion == null && platformVersion == null && testResourcesVersion == null
            && (configured == null || configured.boms() == null || configured.boms().isEmpty())) {
            return List.of();
        }
        if (platformVersion == null) {
            // a model that names only the core version takes the platform of the same version
            platformVersion = coreVersion;
        }
        Map<String, Dependency> managed = new LinkedHashMap<>();
        LinkedHashSet<String> visitedBoms = new LinkedHashSet<>();
        if (configured != null && configured.boms() != null) {
            for (String bom : configured.boms()) {
                String[] parts = ScopeCoordinatePlanner.splitCoordinate(bom, 3, "BOM");
                addManagedDependenciesFromBom(
                    new DefaultArtifact(parts[0], parts[1], "", "pom", parts[2]),
                    repositories, session, visitedBoms, managed
                );
            }
        }
        if (testResourcesVersion != null) {
            addManagedDependenciesFromBom(
                new DefaultArtifact("io.micronaut.testresources", "micronaut-test-resources-bom", "", "pom", testResourcesVersion),
                repositories, session, visitedBoms, managed
            );
        }
        if (coreVersion != null) {
            addManagedDependenciesFromBom(
                new DefaultArtifact("io.micronaut", "micronaut-core-bom", "", "pom", coreVersion),
                repositories,
                session,
                visitedBoms,
                managed
            );
        }
        if (platformVersion != null) {
            addManagedDependenciesFromBom(
                new DefaultArtifact("io.micronaut.platform", "micronaut-platform", "", "pom", platformVersion),
                repositories, session, visitedBoms, managed
            );
        }
        if (requiresPyronautManagedDependencies(model)) {
            String toolVersion = ScopeCoordinatePlanner.normalizedVersion(pyronautVersionProvider.get());
            if (toolVersion == null) {
                throw new ProjectModelException(
                    "Versionless Pyronaut dependencies require the running Pyronaut tool version, but it is unavailable"
                );
            }
            try {
                addManagedDependenciesFromBom(
                    new DefaultArtifact(PYRONAUT_GROUP, PYRONAUT_BOM_ARTIFACT, "", "pom", toolVersion),
                    repositories,
                    session,
                    visitedBoms,
                    managed
                );
            } catch (ProjectModelException ignored) {
                // Every Pyronaut module is published with the tool version.
            }
            addFallbackPyronautManagedDependencies(model, toolVersion, managed);
        }
        return List.copyOf(managed.values());
    }

    static boolean requiresPyronautManagedDependencies(ProjectModel model) {
        if (model.settings() == null || model.settings().dependencies() == null) {
            return false;
        }
        ProjectModel.Dependencies dependencies = model.settings().dependencies();
        return containsVersionlessPyronautDependency(dependencies.runtime())
            || containsVersionlessPyronautDependency(dependencies.developmentRuntime())
            || containsVersionlessPyronautDependency(dependencies.build())
            || containsVersionlessPyronautDependency(dependencies.test());
    }

    private static boolean containsVersionlessPyronautDependency(List<String> coordinates) {
        if (coordinates == null || coordinates.isEmpty()) {
            return false;
        }
        for (String coordinate : coordinates) {
            if (coordinate == null) {
                continue;
            }
            String trimmed = coordinate.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split(":");
            if (parts.length == 2 && PYRONAUT_GROUP.equals(parts[0])) {
                return true;
            }
        }
        return false;
    }

    private static void addFallbackPyronautManagedDependencies(ProjectModel model,
                                                               String toolVersion,
                                                               Map<String, Dependency> managedDependencies) {
        ProjectModel.Dependencies dependencies = model.settings().dependencies();
        List<List<String>> scopes = List.of(
            dependencies.runtime(),
            dependencies.developmentRuntime(),
            dependencies.build(),
            dependencies.test()
        );
        for (List<String> coordinates : scopes) {
            for (String coordinate : coordinates) {
                if (coordinate == null) {
                    continue;
                }
                String[] parts = coordinate.trim().split(":");
                if (parts.length != 2 || !PYRONAUT_GROUP.equals(parts[0])) {
                    continue;
                }
                Artifact artifact = new DefaultArtifact(PYRONAUT_GROUP, parts[1], "jar", toolVersion);
                managedDependencies.putIfAbsent(
                    managedDependencyKey(artifact),
                    new Dependency(artifact, JavaScopes.RUNTIME, false, List.of())
                );
            }
        }
    }

    private void addManagedDependenciesFromBom(Artifact bomArtifact,
                                               List<RemoteRepository> repositories,
                                               CloseableSession session,
                                               LinkedHashSet<String> visitedBoms,
                                               Map<String, Dependency> managedDependencies) {
        String bomKey = bomArtifact.getGroupId() + ":" + bomArtifact.getArtifactId() + ":" + bomArtifact.getVersion();
        if (ScopeCoordinatePlanner.normalizedVersion(bomArtifact.getVersion()) == null) {
            throw new ProjectModelException("Cannot read managed dependency BOM "
                + bomArtifact.getGroupId() + ":" + bomArtifact.getArtifactId() + ": version is missing");
        }
        if (!visitedBoms.add(bomKey)) {
            return;
        }

        ArtifactDescriptorRequest request = new ArtifactDescriptorRequest();
        request.setArtifact(bomArtifact);
        request.setRepositories(repositories);
        ArtifactDescriptorResult result;
        try {
            result = repositorySystem.readArtifactDescriptor(session, request);
        } catch (ArtifactDescriptorException | RuntimeException e) {
            Throwable reason = e.getCause() == null ? e : e.getCause();
            throw new ProjectModelException("Failed to read managed dependency BOM: " + bomArtifact
                + ": " + reason.getMessage(), e);
        }
        for (Dependency dependency : result.getManagedDependencies()) {
            Artifact artifact = dependency.getArtifact();
            if (artifact == null) {
                continue;
            }
            if ("pom".equals(artifact.getExtension()) && "import".equals(dependency.getScope())) {
                addManagedDependenciesFromBom(artifact, repositories, session, visitedBoms, managedDependencies);
                continue;
            }
            managedDependencies.putIfAbsent(managedDependencyKey(artifact), dependency);
            if (ScopeCoordinatePlanner.normalizedVersion(artifact.getVersion()) == null) {
                continue;
            }
            if ("pom".equals(artifact.getExtension())) {
                addManagedDependenciesFromBom(artifact, repositories, session, visitedBoms, managedDependencies);
            } else if (artifact.getArtifactId().endsWith("-bom")) {
                addManagedDependenciesFromOptionalBom(
                    new DefaultArtifact(artifact.getGroupId(), artifact.getArtifactId(), "", "pom", artifact.getVersion()),
                    repositories,
                    session,
                    visitedBoms,
                    managedDependencies
                );
            }
        }
    }

    private void addManagedDependenciesFromOptionalBom(Artifact bomArtifact,
                                                       List<RemoteRepository> repositories,
                                                       CloseableSession session,
                                                       LinkedHashSet<String> visitedBoms,
                                                       Map<String, Dependency> managedDependencies) {
        try {
            addManagedDependenciesFromBom(bomArtifact, repositories, session, visitedBoms, managedDependencies);
        } catch (ProjectModelException ignored) {
            // Some managed artifacts use a *-bom name without being published as a Maven BOM.
        }
    }

    private static String managedDependencyKey(Artifact artifact) {
        String classifier = artifact.getClassifier() == null ? "" : artifact.getClassifier();
        return artifact.getGroupId() + ":" + artifact.getArtifactId() + ":" + artifact.getExtension() + ":" + classifier;
    }
}
