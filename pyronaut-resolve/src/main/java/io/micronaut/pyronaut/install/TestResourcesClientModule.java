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

import io.micronaut.pyronaut.config.model.PyprojectModel;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.Exclusion;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Test Resources client module, which belongs to the development and test classpaths only: the runtime of
 * {@code pyronaut run} or a packaged application has no server for it.
 */
final class TestResourcesClientModule {

    static final String GROUP_ID = "io.micronaut.testresources";
    static final String ARTIFACT_ID = "micronaut-test-resources-client";
    static final String MODULE = GROUP_ID + ":" + ARTIFACT_ID;

    private TestResourcesClientModule() {
    }

    /**
     * @param coordinate a dependency coordinate
     * @return whether it names the client, in any version
     */
    static boolean isClient(String coordinate) {
        String[] parts = coordinate.split(":");
        return parts.length >= 2 && GROUP_ID.equals(parts[0]) && ARTIFACT_ID.equals(parts[1]);
    }

    /**
     * @param model the project model
     * @return the client coordinates the project declares as runtime dependencies, as generated projects do
     */
    static List<String> declaredAtRuntime(PyprojectModel model) {
        PyprojectModel.Dependencies dependencies = model.pyronaut() == null ? null : model.pyronaut().dependencies();
        if (dependencies == null || dependencies.runtime() == null) {
            return List.of();
        }
        return dependencies.runtime().stream().filter(TestResourcesClientModule::isClient).toList();
    }

    /**
     * @param requested whether the resolution asks for the client, as a direct-source {@code dev} or {@code test} does
     * @param coordinates the coordinates of the scope
     * @param model the project model
     * @param managedVersions the managed versions
     * @param disabledByEnvironment whether the environment disables Test Resources
     * @return the coordinates, with the client where it was requested
     */
    static List<String> withClientIf(boolean requested, List<String> coordinates, PyprojectModel model,
                                     Map<String, String> managedVersions, boolean disabledByEnvironment) {
        if (!requested) {
            return coordinates;
        }
        LinkedHashSet<String> withClient = new LinkedHashSet<>(coordinates);
        addTo(withClient, model, managedVersions, disabledByEnvironment);
        return List.copyOf(withClient);
    }

    /**
     * Add the client to the coordinates of a development or test scope, unless they already hold one: the client
     * the runtime dependencies declare, which the runtime scope leaves out, or else the default client of a project
     * with Test Resources enabled.
     *
     * @param coordinates the coordinates of the scope
     * @param model the project model
     * @param managedVersions the managed versions
     * @param disabledByEnvironment whether the environment disables Test Resources
     */
    static void addTo(Set<String> coordinates, PyprojectModel model, Map<String, String> managedVersions,
                      boolean disabledByEnvironment) {
        if (coordinates.stream().anyMatch(TestResourcesClientModule::isClient)) {
            return;
        }
        List<String> declared = declaredAtRuntime(model);
        if (!declared.isEmpty()) {
            coordinates.addAll(declared);
            return;
        }
        String client = disabledByEnvironment ? null : defaultCoordinate(model, managedVersions);
        if (client != null) {
            coordinates.add(client);
        }
    }

    private static String defaultCoordinate(PyprojectModel model, Map<String, String> managedVersions) {
        if (model.pyronaut() == null || model.pyronaut().testResources() == null) {
            return null;
        }
        PyprojectModel.TestResources testResources = model.pyronaut().testResources();
        if (!Boolean.TRUE.equals(testResources.enabled())) {
            return null;
        }
        if (!testResources.configured() && !MavenClasspathResolver.supportsDefaultTestResourcesResolution(model, testResources)) {
            return null;
        }
        return MODULE + ":" + MavenClasspathResolver.defaultTestResourcesVersion(testResources, managedVersions);
    }

    /**
     * @param dependency a dependency of {@code scope}
     * @param scope the scope being resolved
     * @param withClient whether this resolution of the runtime scope asks for the client, as a direct-source
     *                   {@code dev} or {@code test} does
     * @return the dependency, excluding the client from a production runtime, where a dependency's POM may pull it in
     */
    static Dependency forScope(Dependency dependency, InstallScope scope, boolean withClient) {
        return scope == InstallScope.RUNTIME && !withClient ? excludedFrom(dependency) : dependency;
    }

    /**
     * @param dependency a dependency of the runtime scope
     * @return the dependency, excluding the client wherever its POM pulls it in
     */
    static Dependency excludedFrom(Dependency dependency) {
        List<Exclusion> exclusions = new ArrayList<>(dependency.getExclusions());
        exclusions.add(new Exclusion(GROUP_ID, ARTIFACT_ID, "*", "*"));
        return dependency.setExclusions(exclusions);
    }
}
