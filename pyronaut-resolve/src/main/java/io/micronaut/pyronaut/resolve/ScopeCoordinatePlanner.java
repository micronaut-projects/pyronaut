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
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.Exclusion;
import org.eclipse.aether.util.artifact.JavaScopes;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Plans root dependency coordinates, overrides, and exclusions for each {@link InstallScope}.
 */
final class ScopeCoordinatePlanner {
    static final String MICRONAUT_MANAGEMENT_MODULE = "io.micronaut:micronaut-management";
    static final String MICRONAUT_RUNTIME_OSX_MODULE = "io.micronaut:micronaut-runtime-osx";
    static final String MICRONAUT_DEV_MODULE = "io.micronaut:micronaut-dev";
    static final String MICRONAUT_DEV_TEST_REPORT_MODULE = "io.micronaut:micronaut-dev-test-report";
    static final String MICRONAUT_DEV_LIVERELOAD_MODULE = "io.micronaut:micronaut-dev-livereload";
    static final String MICRONAUT_CACHE_CAFFEINE_MODULE = "io.micronaut.cache:micronaut-cache-caffeine";
    static final String JUNIT_PLATFORM_LAUNCHER_MODULE = "org.junit.platform:junit-platform-launcher";
    static final String JUNIT_JUPITER_ENGINE_MODULE = "org.junit.jupiter:junit-jupiter-engine";
    private static final String TEST_RESOURCES_CONTROL_PANEL_MODULE = "io.micronaut.testresources:micronaut-test-resources-control-panel";
    private static final String NASHORN_MODULE = "org.openjdk.nashorn:nashorn-core";
    private static final Set<String> MICRONAUT_CACHE_IMPLEMENTATION_MODULES = Set.of(
        MICRONAUT_CACHE_CAFFEINE_MODULE,
        "io.micronaut.cache:micronaut-cache-ehcache",
        "io.micronaut.cache:micronaut-cache-hazelcast",
        "io.micronaut.cache:micronaut-cache-infinispan",
        "io.micronaut.cache:micronaut-cache-noop"
    );

    private ScopeCoordinatePlanner() {
    }

    static boolean samePlatforms(InstallScope scope) {
        return scope != InstallScope.DEVELOPMENT_RUNTIME || isMacOs();
    }

    static List<String> coordinatesForScope(ProjectModel model,
                                            InstallScope scope,
                                            Map<String, String> managedVersions,
                                            boolean includeDefaultDependencies,
                                            GuestLanguage language,
                                            boolean everyPlatform,
                                            TestResourcesScopePlanner testResourcesPlanner) {
        if (model.settings() == null) {
            return List.of();
        }
        if (scope == InstallScope.TEST_RESOURCES_SERVER) {
            return testResourcesPlanner.testResourcesServerCoordinates(model, managedVersions, includeDefaultDependencies);
        }
        ProjectModel.Dependencies dependencies = model.settings().dependencies();
        if (dependencies == null) {
            return List.of();
        }
        Set<String> coordinates = switch (scope) {
            case BUILD -> buildCoordinates(dependencies, managedVersions, language);
            case RUNTIME -> runtimeCoordinates(model, dependencies, managedVersions, language, testResourcesPlanner);
            case DEVELOPMENT_RUNTIME -> developmentRuntimeCoordinates(
                model, dependencies, managedVersions, language, everyPlatform, testResourcesPlanner);
            default -> testCoordinates(model, dependencies, managedVersions, language, testResourcesPlanner);
        };
        return List.copyOf(coordinates);
    }

    private static Set<String> buildCoordinates(ProjectModel.Dependencies dependencies,
                                                Map<String, String> managedVersions,
                                                GuestLanguage language) {
        LinkedHashSet<String> build = new LinkedHashSet<>();
        if (dependencies.build() != null) {
            build.addAll(dependencies.build());
        }
        for (String module : language.buildModules()) {
            addDefaultCoordinate(build, dependencies, module, managedVersions);
        }
        return build;
    }

    private static Set<String> runtimeCoordinates(ProjectModel model,
                                                  ProjectModel.Dependencies dependencies,
                                                  Map<String, String> managedVersions,
                                                  GuestLanguage language,
                                                  TestResourcesScopePlanner testResourcesPlanner) {
        LinkedHashSet<String> runtime = new LinkedHashSet<>();
        if (dependencies.runtime() != null) {
            // The Test Resources client only works against a server that pyronaut dev or test owns, so it belongs
            // to their scopes, not to the runtime of pyronaut run or a packaged application. Projects generated
            // with test resources declare it as a runtime dependency; it moves to those scopes.
            dependencies.runtime().stream()
                .filter(coordinate -> !TestResourcesClientModule.isClient(coordinate))
                .forEach(runtime::add);
        }
        for (String module : language.runtimeModules()) {
            addDefaultCoordinate(runtime, dependencies, module, managedVersions);
        }
        if (ControlPanelFeatureResolver.controlPanelProductionEnabled(model)) {
            addDefaultCoordinate(runtime, dependencies, MICRONAUT_MANAGEMENT_MODULE, managedVersions);
            addDefaultCacheImplementationIfMissing(runtime, managedVersions);
            runtime.add(ControlPanelFeatureResolver.controlPanelManagementCoordinate());
            runtime.add(ControlPanelFeatureResolver.controlPanelUiCoordinate());
        }
        return runtime;
    }

    // What the application runs with, and what development mode adds: its modules, management, the support of
    // macOS where the lock is of every platform or this is macOS, and the control panel unless it is turned off
    private static Set<String> developmentRuntimeCoordinates(ProjectModel model,
                                                             ProjectModel.Dependencies dependencies,
                                                             Map<String, String> managedVersions,
                                                             GuestLanguage language,
                                                             boolean everyPlatform,
                                                             TestResourcesScopePlanner testResourcesPlanner) {
        Set<String> runtime = inheritRuntime(runtimeCoordinates(model, dependencies, managedVersions, language, testResourcesPlanner),
            dependencies, dependencies.developmentRuntime());
        TestResourcesClientModule.addTo(runtime, model, testResourcesPlanner.testResourcesClientCoordinate(model, managedVersions));
        for (String module : language.developmentModules()) {
            addDefaultCoordinate(runtime, dependencies, module, managedVersions);
        }
        addDefaultCoordinate(runtime, dependencies, MICRONAUT_MANAGEMENT_MODULE, managedVersions);
        if (everyPlatform || isMacOs()) {
            addDefaultCoordinate(runtime, dependencies, MICRONAUT_RUNTIME_OSX_MODULE, managedVersions);
        }
        addDevelopmentRuntimeModule(model, runtime, dependencies, managedVersions);
        addDefaultCacheImplementationIfMissing(runtime, managedVersions);
        if (!model.settings().controlPanelConfigured() || ControlPanelFeatureResolver.controlPanelEnabled(model)) {
            runtime.add(ControlPanelFeatureResolver.controlPanelManagementCoordinate());
            runtime.add(ControlPanelFeatureResolver.controlPanelUiCoordinate());
        }
        return runtime;
    }

    private static Set<String> testCoordinates(ProjectModel model,
                                               ProjectModel.Dependencies dependencies,
                                               Map<String, String> managedVersions,
                                               GuestLanguage language,
                                               TestResourcesScopePlanner testResourcesPlanner) {
        Set<String> merged = inheritRuntime(runtimeCoordinates(model, dependencies, managedVersions, language, testResourcesPlanner),
            dependencies, dependencies.test());
        TestResourcesClientModule.addTo(merged, model, testResourcesPlanner.testResourcesClientCoordinate(model, managedVersions));
        for (String module : language.testModules()) {
            addDefaultCoordinate(merged, dependencies, module, managedVersions);
        }
        addDefaultCoordinate(merged, dependencies, JUNIT_PLATFORM_LAUNCHER_MODULE, managedVersions);
        addDefaultCoordinate(merged, dependencies, JUNIT_JUPITER_ENGINE_MODULE, managedVersions);
        return merged;
    }

    /**
     * The runtime coordinates a scope that extends the runtime starts from, followed by the scope's own
     * declarations. A default the runtime adds is left out when the scope declares the same module's jar,
     * so that a version pinned only for that scope is the only coordinate of the module there, as it would
     * be in the runtime. What the project declares for the runtime itself is always kept.
     */
    private static Set<String> inheritRuntime(Set<String> runtime,
                                              ProjectModel.Dependencies dependencies,
                                              List<String> scopeDeclared) {
        Set<String> declared = scopeDeclared == null ? new LinkedHashSet<>() : new LinkedHashSet<>(scopeDeclared);
        List<String> runtimeDeclared = dependencies.runtime() == null ? List.of() : dependencies.runtime();
        Set<String> inherited = new LinkedHashSet<>();
        for (String coordinate : runtime) {
            boolean runtimeDefault = !runtimeDeclared.contains(coordinate);
            if (runtimeDefault && declaresJar(Set.of(coordinate), moduleKey(coordinate)) && declaresJar(declared, moduleKey(coordinate))) {
                continue;
            }
            inherited.add(coordinate);
        }
        inherited.addAll(declared);
        return inherited;
    }

    static Dependency toDependency(ProjectModel model,
                                   InstallScope scope,
                                   String coordinate,
                                   Map<String, String> managedVersions,
                                   Map<String, String> versionOverrides) {
        String effectiveCoordinate = overrideCoordinate(coordinate, versionOverrides);
        String[] parts = effectiveCoordinate.split(":");
        List<Exclusion> exclusions = exclusions(model, scope, coordinate, managedVersions);
        if (parts.length == 4 || parts.length == 5) {
            return new Dependency(new DefaultArtifact(effectiveCoordinate), JavaScopes.RUNTIME, false, exclusions);
        }
        if (parts.length == 3) {
            return new Dependency(new DefaultArtifact(parts[0], parts[1], "jar", parts[2]), JavaScopes.RUNTIME, false, exclusions);
        }
        if (parts.length == 2) {
            String managedVersion = managedVersions.get(parts[0] + ":" + parts[1]);
            if (managedVersion == null || managedVersion.isBlank()) {
                throw new ProjectModelException(
                    "No managed version is available for dependency '" + coordinate
                        + "'. Configure a Micronaut platform or BOM that manages it."
                );
            }
            return new Dependency(new DefaultArtifact(parts[0], parts[1], "jar", managedVersion), JavaScopes.RUNTIME, false, exclusions);
        }
        throw new ProjectModelException("Invalid dependency coordinate: '" + coordinate
            + "'. Expected group:artifact[:version], group:artifact:extension:version"
            + " or group:artifact:extension:classifier:version");
    }

    static String normalizedVersion(String version) {
        if (version == null) {
            return null;
        }
        String trimmed = version.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static String moduleKey(String coordinate) {
        String[] parts = coordinate.split(":");
        if (parts.length < 2) {
            return coordinate;
        }
        return parts[0] + ":" + parts[1];
    }

    static String[] splitCoordinate(String value, int expected, String kind) {
        if (value == null) {
            throw new ProjectModelException("Invalid " + kind + " coordinate: 'null'");
        }
        String[] parts = value.trim().split(":");
        if (parts.length != expected || Arrays.stream(parts).anyMatch(String::isBlank)) {
            throw new ProjectModelException("Invalid " + kind + " coordinate: '" + value + "'. Expected group:artifact"
                + (expected == 3 ? ":version" : ""));
        }
        return parts;
    }

    private static String overrideCoordinate(String coordinate, Map<String, String> versionOverrides) {
        if (versionOverrides.isEmpty()) {
            return coordinate;
        }
        String override = versionOverrides.get(moduleKey(coordinate));
        if (override == null || override.isBlank()) {
            return coordinate;
        }
        String[] parts = coordinate.split(":");
        if (parts.length == 3 || parts.length == 4 || parts.length == 5) {
            parts[parts.length - 1] = override;
            return String.join(":", parts);
        }
        return coordinate;
    }

    private static List<Exclusion> exclusions(ProjectModel model, InstallScope scope, String coordinate, Map<String, String> managedVersions) {
        String module = moduleKey(coordinate);
        LinkedHashSet<String> values = new LinkedHashSet<>();
        if (scope == InstallScope.TEST_RESOURCES_SERVER && TEST_RESOURCES_CONTROL_PANEL_MODULE.equals(module)) {
            values.add(NASHORN_MODULE);
        }
        if (scope == InstallScope.TEST_RESOURCES_SERVER && TestResourcesScopePlanner.thinServerSelected(model, managedVersions)) {
            // a module that depends on the fat server would bring it in beside the thin one, under another artifact
            values.add(InstallScope.BUNDLED_TEST_RESOURCES_SERVER_MODULE);
        }
        if (model.settings() == null || model.settings().dependencies() == null) {
            return values.stream().map(value -> {
                String[] parts = splitCoordinate(value, 2, "exclusion");
                return new Exclusion(parts[0], parts[1], "*", "*");
            }).toList();
        }
        ProjectModel.Dependencies dependencies = model.settings().dependencies();
        if (dependencies.exclusions() != null) {
            values.addAll(dependencies.exclusions());
        }
        if (dependencies.artifactExclusions() != null) {
            values.addAll(dependencies.artifactExclusions().getOrDefault(module, List.of()));
        }
        if (values.isEmpty()) {
            return List.of();
        }
        return values.stream().map(value -> {
            String[] parts = splitCoordinate(value, 2, "exclusion");
            return new Exclusion(parts[0], parts[1], "*", "*");
        }).toList();
    }

    private static boolean isMacOs() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    private static void addDevelopmentRuntimeModule(ProjectModel model,
                                                    Set<String> coordinates,
                                                    ProjectModel.Dependencies dependencies,
                                                    Map<String, String> managedVersions) {
        if (model.project() != null) {
            addDefaultCoordinate(coordinates, dependencies, MICRONAUT_DEV_MODULE, managedVersions);
            addDefaultCoordinate(coordinates, dependencies, MICRONAUT_DEV_TEST_REPORT_MODULE, managedVersions);
            addDefaultCoordinate(coordinates, dependencies, MICRONAUT_DEV_LIVERELOAD_MODULE, managedVersions);
        }
    }

    /**
     * Adds a default module unless the project excludes it globally, so that an
     * exclusion keeps the module off the classpath rather than only removing it
     * as a transitive dependency.
     */
    private static void addDefaultCoordinate(Set<String> coordinates,
                                             ProjectModel.Dependencies dependencies,
                                             String module,
                                             Map<String, String> managedVersions) {
        if (dependencies.exclusions() != null && dependencies.exclusions().contains(module)) {
            return;
        }
        addDefaultCoordinate(coordinates, module, managedVersions);
    }

    /**
     * Adds a default module at its managed version, unless the coordinates already
     * declare the module's jar: the project's own declaration, with or without a
     * version, then stays the only one, rather than a second coordinate of the same
     * module that the resolver has to reconcile with it.
     */
    private static void addDefaultCoordinate(Set<String> coordinates, String module, Map<String, String> managedVersions) {
        if (declaresJar(coordinates, module)) {
            return;
        }
        String version = normalizedVersion(managedVersions.get(module));
        if (version != null) {
            coordinates.add(module + ":" + version);
        }
    }

    // group:artifact[:version] and group:artifact:jar:version name the module's jar; a
    // classifier or another extension names a different artifact of the module.
    private static boolean declaresJar(Set<String> coordinates, String module) {
        for (String coordinate : coordinates) {
            String[] parts = coordinate.split(":");
            boolean jar = parts.length <= 3 || (parts.length == 4 && "jar".equals(parts[2]));
            if (jar && module.equals(moduleKey(coordinate))) {
                return true;
            }
        }
        return false;
    }

    private static void addDefaultCacheImplementationIfMissing(Set<String> coordinates, Map<String, String> managedVersions) {
        boolean hasCache = coordinates.stream()
            .map(ScopeCoordinatePlanner::moduleKey)
            .anyMatch(MICRONAUT_CACHE_IMPLEMENTATION_MODULES::contains);
        if (!hasCache) {
            addDefaultCoordinate(coordinates, MICRONAUT_CACHE_CAFFEINE_MODULE, managedVersions);
        }
    }
}
