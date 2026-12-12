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
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MavenClasspathResolverScopeTest {

    private static final String RUNTIME_OSX = "io.micronaut:micronaut-runtime-osx";

    private static ProjectModel model() {
        return new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(), null,
            new ProjectModel.Dependencies(List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), Map.of()),
            null, null, null, null, null, null, null, null, false, null));
    }

    private static List<String> coordinates(InstallScope scope) {
        return new MavenClasspathResolver().coordinatesForScope(
            model(), scope, Map.of(RUNTIME_OSX, "5.2.5"));
    }

    private static boolean onMacOs() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ENGLISH).contains("mac");
    }

    @Test
    void addsTheNativeWatchServiceToTheDevelopmentRuntimeOnMacOs() {
        List<String> developmentRuntime = coordinates(InstallScope.DEVELOPMENT_RUNTIME);
        if (onMacOs()) {
            assertTrue(developmentRuntime.contains(RUNTIME_OSX + ":5.2.5"),
                "macOS falls back to a polling watch service without this: " + developmentRuntime);
        } else {
            assertFalse(developmentRuntime.stream().anyMatch(c -> c.startsWith(RUNTIME_OSX)),
                "a macOS-specific module has no business on another operating system: " + developmentRuntime);
        }
    }

    @Test
    void aLockIsGivenWhatTheDevelopmentRuntimeHasOnAnyPlatform() {
        String name = System.getProperty("os.name");
        try {
            for (String platform : List.of("Linux", "Mac OS X", "Windows 11")) {
                System.setProperty("os.name", platform);
                boolean mac = platform.startsWith("Mac");
                assertEquals(mac, MavenClasspathResolver.samePlatforms(InstallScope.DEVELOPMENT_RUNTIME), platform);
                assertTrue(MavenClasspathResolver.samePlatforms(InstallScope.RUNTIME), platform);
                assertTrue(MavenClasspathResolver.samePlatforms(InstallScope.TEST), platform);
                assertTrue(MavenClasspathResolver.samePlatforms(InstallScope.BUILD), platform);
                // what a machine of the platform runs on
                assertEquals(mac, coordinates(InstallScope.DEVELOPMENT_RUNTIME).contains(RUNTIME_OSX + ":5.2.5"), platform);
                // and what its lock lists, which is what the lock of a Mac does
                assertTrue(new MavenClasspathResolver().everyPlatform().coordinatesForScope(model(), InstallScope.DEVELOPMENT_RUNTIME, Map.of(RUNTIME_OSX, "5.2.5"))
                    .contains(RUNTIME_OSX + ":5.2.5"), platform);
                assertFalse(new MavenClasspathResolver().everyPlatform().coordinatesForScope(model(), InstallScope.RUNTIME, Map.of(RUNTIME_OSX, "5.2.5"))
                    .contains(RUNTIME_OSX + ":5.2.5"), platform);
            }
        } finally {
            System.setProperty("os.name", name);
        }
    }

    @Test
    void theClientOfTestResourcesIsWhereTheToolOfALanguagePackagesItNot() {
        ProjectModel.TestResources resources = new ProjectModel.TestResources(
            true, Boolean.TRUE, "4.3.0", null, true, List.of(), null, null, null, null,
            null, Map.of(), Map.of(), null, null, null, List.of());
        ProjectModel base = model();
        ProjectModel model = new ProjectModel(new ProjectModel.Project("demo", "1.0.0", List.of()), null, new ProjectModel.Settings(
            null, null, List.of(), null, base.settings().dependencies(),
            null, null, null, null, null, null, null, resources, false, null));
        String client = "io.micronaut.testresources:micronaut-test-resources-client:4.3.0";
        // Pyronaut has it in the runtime scope, and so in the scopes that start from it, and leaves it out of what it packages by its name
        for (InstallScope scope : List.of(InstallScope.RUNTIME, InstallScope.DEVELOPMENT_RUNTIME, InstallScope.TEST)) {
            assertTrue(new MavenClasspathResolver().coordinatesForScope(model, scope, Map.of()).contains(client), scope.cliValue());
        }
        // a tool that packages the runtime scope as it is has it where the application is worked on, and not in what it packages
        assertFalse(new MavenClasspathResolver().language(GuestLanguage.TYPESCRIPT).coordinatesForScope(model, InstallScope.RUNTIME, Map.of()).contains(client));
        for (InstallScope scope : List.of(InstallScope.DEVELOPMENT_RUNTIME, InstallScope.TEST)) {
            assertTrue(new MavenClasspathResolver().language(GuestLanguage.TYPESCRIPT).coordinatesForScope(model, scope, Map.of()).contains(client), scope.cliValue());
        }
        assertFalse(new MavenClasspathResolver().language(GuestLanguage.TYPESCRIPT).coordinatesForScope(model, InstallScope.BUILD, Map.of()).contains(client));
    }

    private static final String MICRONAUT_DEV = "io.micronaut:micronaut-dev";

    private static List<String> projectCoordinates(ProjectModel.Project project, InstallScope scope) {
        ProjectModel base = model();
        return new MavenClasspathResolver().coordinatesForScope(
            new ProjectModel(project, null, base.settings()), scope,
            Map.of(MICRONAUT_DEV, "5.3.0", MICRONAUT_DEV + "-test-report", "5.3.0", MICRONAUT_DEV + "-livereload", "5.3.0"));
    }

    @Test
    void addsTheReloadingRuntimeToTheDevelopmentRuntimeOfAProjectOnly() {
        ProjectModel.Project project = new ProjectModel.Project("demo", "1.0.0", List.of());
        assertTrue(projectCoordinates(project, InstallScope.DEVELOPMENT_RUNTIME).contains(MICRONAUT_DEV + ":5.3.0"));
        // the live test report of test mode, and the LiveReload server that serves it
        assertTrue(projectCoordinates(project, InstallScope.DEVELOPMENT_RUNTIME).contains(MICRONAUT_DEV + "-test-report:5.3.0"));
        assertTrue(projectCoordinates(project, InstallScope.DEVELOPMENT_RUNTIME).contains(MICRONAUT_DEV + "-livereload:5.3.0"));
        assertFalse(projectCoordinates(project, InstallScope.RUNTIME).stream().anyMatch(c -> c.startsWith(MICRONAUT_DEV + ":")));
        assertFalse(projectCoordinates(project, InstallScope.TEST).stream().anyMatch(c -> c.startsWith(MICRONAUT_DEV + ":")));
        // the development support resolved for an external build has no [project]
        assertFalse(projectCoordinates(null, InstallScope.DEVELOPMENT_RUNTIME).stream().anyMatch(c -> c.startsWith(MICRONAUT_DEV + ":")));
    }

    @Test
    void neverAddsTheNativeWatchServiceToTheRuntime() {
        // Development runtime is seeded from runtime, so the addition has to sit strictly after that
        // seed: an artifact built on a Mac must not carry a macOS-specific module.
        assertFalse(coordinates(InstallScope.RUNTIME).stream().anyMatch(c -> c.startsWith(RUNTIME_OSX)));
        assertFalse(coordinates(InstallScope.TEST).stream().anyMatch(c -> c.startsWith(RUNTIME_OSX)));
    }
}
