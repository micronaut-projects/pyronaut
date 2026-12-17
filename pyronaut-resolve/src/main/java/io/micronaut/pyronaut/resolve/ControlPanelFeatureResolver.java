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
import io.micronaut.pyronaut.config.model.PyronautManagedVersions;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.graph.DependencyVisitor;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyResult;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Resolves Micronaut Control Panel modules and validates production security requirements.
 */
final class ControlPanelFeatureResolver {
    static final String CONTROL_PANEL_MANAGEMENT_MODULE = "io.micronaut.controlpanel:micronaut-control-panel-management";
    static final String CONTROL_PANEL_UI_MODULE = "io.micronaut.controlpanel:micronaut-control-panel-ui";
    private static final String MICRONAUT_SECURITY_GROUP = "io.micronaut.security";
    private static final String MICRONAUT_SECURITY_ARTIFACT_PREFIX = "micronaut-security";
    private static final Set<String> NON_RUNTIME_SECURITY_ARTIFACTS = Set.of(
        "micronaut-security-annotations",
        "micronaut-security-bom"
    );

    private ControlPanelFeatureResolver() {
    }

    /**
     * Whether the development runtime carries the Control Panel: unless the project turns it off.
     */
    static boolean controlPanelEnabled(ProjectModel model) {
        return model.settings() == null
            || model.settings().controlPanel() == null
            || !Boolean.FALSE.equals(model.settings().controlPanel().enabled());
    }

    static boolean controlPanelProductionEnabled(ProjectModel model) {
        return model.settings() != null
            && model.settings().controlPanel() != null
            && Boolean.TRUE.equals(model.settings().controlPanel().productionEnabled());
    }

    static String controlPanelUiCoordinate() {
        return controlPanelCoordinate(CONTROL_PANEL_UI_MODULE);
    }

    static String controlPanelManagementCoordinate() {
        return controlPanelCoordinate(CONTROL_PANEL_MANAGEMENT_MODULE);
    }

    static String controlPanelCoordinate(String module) {
        String version = ScopeCoordinatePlanner.normalizedVersion(PyronautManagedVersions.micronautControlPanelVersion());
        if (version == null) {
            throw new ProjectModelException("Missing bundled Micronaut Control Panel version");
        }
        return module + ":" + version;
    }

    static List<String> controlPanelFeatureCoordinates(ProjectModel model, DependencyResult result) {
        ProjectModel.Dependencies dependencies = model.settings().dependencies();
        Set<String> declared = new LinkedHashSet<>();
        dependencies.runtime().forEach(coordinate -> declared.add(ScopeCoordinatePlanner.moduleKey(coordinate)));
        dependencies.developmentRuntime().forEach(coordinate -> declared.add(ScopeCoordinatePlanner.moduleKey(coordinate)));
        Set<String> resolved = new LinkedHashSet<>();
        Set<String> application = new LinkedHashSet<>();
        for (DependencyNode child : result.getRoot().getChildren()) {
            boolean injected = child.getArtifact() != null && isDevelopmentDefault(child.getArtifact())
                && !declared.contains(child.getArtifact().getGroupId() + ":" + child.getArtifact().getArtifactId());
            child.accept(new DependencyVisitor() {
                @Override
                public boolean visitEnter(DependencyNode node) {
                    Artifact artifact = node.getArtifact();
                    if (artifact != null) {
                        String module = artifact.getGroupId() + ":" + artifact.getArtifactId();
                        resolved.add(module);
                        if (!injected) {
                            application.add(module);
                        }
                    }
                    return true;
                }

                @Override
                public boolean visitLeave(DependencyNode node) {
                    return true;
                }
            });
        }
        return ControlPanelFeature.detectModules(application).stream()
            .filter(feature -> !resolved.contains(feature.moduleKey()))
            .map(feature -> controlPanelCoordinate(feature.moduleKey()))
            .toList();
    }

    static void validateProductionControlPanelSecurity(ProjectModel model,
                                                       InstallScope scope,
                                                       DependencyResult result) {
        if (!controlPanelProductionEnabled(model)) {
            return;
        }
        if (scope != InstallScope.RUNTIME && scope != InstallScope.DEVELOPMENT_RUNTIME && scope != InstallScope.TEST) {
            return;
        }
        boolean hasSecurity = result.getArtifactResults().stream()
            .map(ArtifactResult::getArtifact)
            .filter(Objects::nonNull)
            .anyMatch(ControlPanelFeatureResolver::isMicronautSecurityRuntimeArtifact);
        if (!hasSecurity) {
            throw new ProjectModelException(
                "tool.pyronaut.control-panel.production-enabled requires a Micronaut Security runtime dependency"
            );
        }
    }

    private static boolean isDevelopmentDefault(Artifact artifact) {
        String module = artifact.getGroupId() + ":" + artifact.getArtifactId();
        return ControlPanelFeature.GROUP.equals(artifact.getGroupId())
            || ScopeCoordinatePlanner.MICRONAUT_CACHE_CAFFEINE_MODULE.equals(module)
            || ScopeCoordinatePlanner.MICRONAUT_MANAGEMENT_MODULE.equals(module)
            || ScopeCoordinatePlanner.MICRONAUT_RUNTIME_OSX_MODULE.equals(module);
    }

    private static boolean isMicronautSecurityRuntimeArtifact(Artifact artifact) {
        String artifactId = artifact.getArtifactId();
        return MICRONAUT_SECURITY_GROUP.equals(artifact.getGroupId())
            && artifactId != null
            && artifactId.startsWith(MICRONAUT_SECURITY_ARTIFACT_PREFIX)
            && !NON_RUNTIME_SECURITY_ARTIFACTS.contains(artifactId)
            && !"pom".equalsIgnoreCase(artifact.getExtension());
    }
}
