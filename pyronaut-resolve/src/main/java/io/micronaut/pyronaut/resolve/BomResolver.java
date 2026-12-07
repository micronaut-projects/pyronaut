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

import java.util.ArrayList;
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
    private static final String POM = "pom";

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
        String testResourcesVersion = testResourcesVersion(model.settings().testResources(), testResourcesDisabled);
        List<String> configuredBoms = configuredBoms(model.settings().dependencies());
        if (coreVersion == null && platformVersion == null && testResourcesVersion == null && configuredBoms.isEmpty()) {
            return List.of();
        }
        Map<String, Dependency> managed = new LinkedHashMap<>();
        LinkedHashSet<String> visitedBoms = new LinkedHashSet<>();
        for (String bom : configuredBoms) {
            String[] parts = ScopeCoordinatePlanner.splitCoordinate(bom, 3, "BOM");
            addManagedDependenciesFromBom(
                new DefaultArtifact(parts[0], parts[1], "", POM, parts[2]),
                repositories, session, visitedBoms, managed
            );
        }
        // a model that names only the core version takes the platform of the same version
        String platform = platformVersion == null ? coreVersion : platformVersion;
        for (Artifact bom : micronautBoms(testResourcesVersion, coreVersion, platform)) {
            addManagedDependenciesFromBom(bom, repositories, session, visitedBoms, managed);
        }
        if (requiresPyronautManagedDependencies(model)) {
            addPyronautManagedDependencies(model, repositories, session, visitedBoms, managed);
        }
        return List.copyOf(managed.values());
    }

    // The version of Micronaut Test Resources whose BOM is imported, or null where test resources are off
    private static String testResourcesVersion(ProjectModel.TestResources testResources, boolean testResourcesDisabled) {
        if (testResourcesDisabled || testResources == null || !Boolean.TRUE.equals(testResources.enabled())) {
            return null;
        }
        return ScopeCoordinatePlanner.normalizedVersion(testResources.version());
    }

    private static List<String> configuredBoms(ProjectModel.Dependencies configured) {
        return configured == null || configured.boms() == null ? List.of() : configured.boms();
    }

    // The BOMs of Micronaut that a model with these versions imports, after the BOMs it names: those of Test
    // Resources, Core and the platform, in that order
    private static List<Artifact> micronautBoms(String testResourcesVersion, String coreVersion, String platformVersion) {
        List<Artifact> boms = new ArrayList<>(3);
        if (testResourcesVersion != null) {
            boms.add(new DefaultArtifact("io.micronaut.testresources", "micronaut-test-resources-bom", "", POM, testResourcesVersion));
        }
        if (coreVersion != null) {
            boms.add(new DefaultArtifact("io.micronaut", "micronaut-core-bom", "", POM, coreVersion));
        }
        if (platformVersion != null) {
            boms.add(new DefaultArtifact("io.micronaut.platform", "micronaut-platform", "", POM, platformVersion));
        }
        return boms;
    }

    // The versions of the Pyronaut modules a model names without one: the BOM of the running tool where it is
    // published, and the version of the tool for each module named
    private void addPyronautManagedDependencies(ProjectModel model,
                                                List<RemoteRepository> repositories,
                                                CloseableSession session,
                                                LinkedHashSet<String> visitedBoms,
                                                Map<String, Dependency> managed) {
        String toolVersion = ScopeCoordinatePlanner.normalizedVersion(pyronautVersionProvider.get());
        if (toolVersion == null) {
            throw new ProjectModelException(
                "Versionless Pyronaut dependencies require the running Pyronaut tool version, but it is unavailable"
            );
        }
        try {
            addManagedDependenciesFromBom(
                new DefaultArtifact(PYRONAUT_GROUP, PYRONAUT_BOM_ARTIFACT, "", POM, toolVersion),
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
        for (Dependency dependency : readDescriptor(bomArtifact, repositories, session).getManagedDependencies()) {
            Artifact artifact = dependency.getArtifact();
            if (artifact != null) {
                addManagedDependency(dependency, artifact, repositories, session, visitedBoms, managedDependencies);
            }
        }
    }

    private ArtifactDescriptorResult readDescriptor(Artifact bomArtifact,
                                                    List<RemoteRepository> repositories,
                                                    CloseableSession session) {
        ArtifactDescriptorRequest request = new ArtifactDescriptorRequest();
        request.setArtifact(bomArtifact);
        request.setRepositories(repositories);
        try {
            return repositorySystem.readArtifactDescriptor(session, request);
        } catch (ArtifactDescriptorException | RuntimeException e) {
            Throwable reason = e.getCause() == null ? e : e.getCause();
            throw new ProjectModelException("Failed to read managed dependency BOM: " + bomArtifact
                + ": " + reason.getMessage(), e);
        }
    }

    // One dependency a BOM manages: a BOM it imports is read in its place, and a managed BOM is read beside it
    private void addManagedDependency(Dependency dependency,
                                      Artifact artifact,
                                      List<RemoteRepository> repositories,
                                      CloseableSession session,
                                      LinkedHashSet<String> visitedBoms,
                                      Map<String, Dependency> managedDependencies) {
        boolean pom = POM.equals(artifact.getExtension());
        if (pom && "import".equals(dependency.getScope())) {
            addManagedDependenciesFromBom(artifact, repositories, session, visitedBoms, managedDependencies);
            return;
        }
        managedDependencies.putIfAbsent(managedDependencyKey(artifact), dependency);
        if (ScopeCoordinatePlanner.normalizedVersion(artifact.getVersion()) == null) {
            return;
        }
        if (pom) {
            addManagedDependenciesFromBom(artifact, repositories, session, visitedBoms, managedDependencies);
        } else if (artifact.getArtifactId().endsWith("-bom")) {
            addManagedDependenciesFromOptionalBom(
                new DefaultArtifact(artifact.getGroupId(), artifact.getArtifactId(), "", POM, artifact.getVersion()),
                repositories,
                session,
                visitedBoms,
                managedDependencies
            );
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
