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

import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolves companion {@code sources} JARs alongside binary artifacts for IDE support.
 */
public final class EditorArtifactResolver {
    private final RepositorySystem repositorySystem;

    EditorArtifactResolver(RepositorySystem repositorySystem) {
        this.repositorySystem = repositorySystem;
    }

    List<ResolvedEditorArtifact> resolveEditorArtifacts(List<Artifact> artifacts,
                                                        List<RemoteRepository> repositories,
                                                        CloseableSession session) {
        List<ArtifactRequest> requests = new ArrayList<>();
        ArtifactRequest[] requestByIndex = new ArtifactRequest[artifacts.size()];
        for (int i = 0; i < artifacts.size(); i++) {
            Artifact artifact = artifacts.get(i);
            if (artifact.getPath() != null && "jar".equalsIgnoreCase(artifact.getExtension())) {
                Artifact source = new DefaultArtifact(
                    artifact.getGroupId(), artifact.getArtifactId(), "sources", artifact.getExtension(), artifact.getVersion()
                );
                ArtifactRequest request = new ArtifactRequest(source, repositories, null);
                requestByIndex[i] = request;
                requests.add(request);
            }
        }
        List<ArtifactResult> results = List.of();
        if (!requests.isEmpty()) {
            try {
                results = repositorySystem.resolveArtifacts(session, requests);
            } catch (ArtifactResolutionException e) {
                // Sources are optional; keep successful downloads when another request fails.
                results = e.getResults();
            }
        }
        Map<ArtifactRequest, Path> sourcePaths = new IdentityHashMap<>();
        for (ArtifactResult result : results) {
            if (result.isResolved()) {
                sourcePaths.put(result.getRequest(), result.getArtifact().getPath());
            }
        }
        List<ResolvedEditorArtifact> resolved = new ArrayList<>(artifacts.size());
        for (int i = 0; i < artifacts.size(); i++) {
            Artifact artifact = artifacts.get(i);
            Path binaryPath = artifact.getPath();
            Path sourcePath = sourcePaths.get(requestByIndex[i]);
            resolved.add(new ResolvedEditorArtifact(
                artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion(),
                binaryPath == null ? null : binaryPath.toAbsolutePath(),
                sourcePath == null ? null : sourcePath.toAbsolutePath()
            ));
        }
        return List.copyOf(resolved);
    }

    /**
     * A resolved binary artifact together with its optional sources JAR.
     *
     * @param groupId   Maven group ID
     * @param artifactId Maven artifact ID
     * @param version   resolved version
     * @param binaryJar path to the binary JAR
     * @param sourceJar path to the optional sources JAR, or {@code null}
     */
    public record ResolvedEditorArtifact(String groupId, String artifactId, String version, Path binaryJar, Path sourceJar) {
    }
}
