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
import io.micronaut.pyronaut.config.model.PyronautManagedVersions;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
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
    void theClientOfTestResourcesIsWhereTheApplicationIsWorkedOnAndNotWhatItRunsWith() {
        ProjectModel.TestResources resources = new ProjectModel.TestResources(
            true, Boolean.TRUE, "4.3.0", null, true, List.of(), null, null, null, null,
            null, Map.of(), Map.of(), null, null, null, List.of());
        ProjectModel base = model();
        ProjectModel model = new ProjectModel(new ProjectModel.Project("demo", "1.0.0", List.of()), null, new ProjectModel.Settings(
            null, null, List.of(), null, base.settings().dependencies(),
            null, null, null, null, null, null, null, resources, false, null));
        String client = "io.micronaut.testresources:micronaut-test-resources-client:4.3.0";
        // in every language it is where the application is worked on and tested, and not in what it runs with or is built by
        for (GuestLanguage language : List.of(GuestLanguage.PYTHON, GuestLanguage.TYPESCRIPT)) {
            MavenClasspathResolver resolver = new MavenClasspathResolver().language(language);
            for (InstallScope scope : List.of(InstallScope.DEVELOPMENT_RUNTIME, InstallScope.TEST)) {
                assertTrue(resolver.coordinatesForScope(model, scope, Map.of()).contains(client), language.name() + " " + scope.cliValue());
            }
            for (InstallScope scope : List.of(InstallScope.RUNTIME, InstallScope.BUILD)) {
                assertFalse(resolver.coordinatesForScope(model, scope, Map.of()).contains(client), language.name() + " " + scope.cliValue());
            }
        }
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

    private static final String PROBLEM_JSON = "io.micronaut.problem:micronaut-problem-json";

    private static List<String> problemJsonCoordinates(List<String> runtime, List<String> exclusions, InstallScope scope) {
        ProjectModel model = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(), null,
            new ProjectModel.Dependencies(runtime, List.of(), List.of(), List.of(), List.of(), exclusions, Map.of()),
            null, null, null, null, null, null, null, null, false, null));
        return new MavenClasspathResolver().coordinatesForScope(model, scope, Map.of(PROBLEM_JSON, "5.1.0")).stream()
            .filter(c -> c.startsWith(PROBLEM_JSON))
            .toList();
    }

    private static final String CONTEXT_PYTHON_NETTY = "io.micronaut:micronaut-context-python-netty";

    private static List<String> nettyCoordinates(List<String> runtime, List<String> exclusions, InstallScope scope) {
        return nettyCoordinates(runtime, List.of(), List.of(), exclusions, scope);
    }

    private static List<String> nettyCoordinates(List<String> runtime,
                                                 List<String> developmentRuntime,
                                                 List<String> test,
                                                 List<String> exclusions,
                                                 InstallScope scope) {
        ProjectModel model = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(), null,
            new ProjectModel.Dependencies(runtime, developmentRuntime, List.of(), test, List.of(), exclusions, Map.of()),
            null, null, null, null, null, null, null, null, false, null));
        return new MavenClasspathResolver().coordinatesForScope(model, scope, Map.of(CONTEXT_PYTHON_NETTY, "5.3.0")).stream()
            .filter(c -> c.startsWith(CONTEXT_PYTHON_NETTY + ":") || c.equals(CONTEXT_PYTHON_NETTY))
            .toList();
    }

    @Test
    void addsProblemJsonToTheRuntimeSoPyronautTestAnswersErrorsAsPyronautRunDoes() {
        // the pyronaut-test launcher brings no HTTP error handling of its own: the project's runtime does
        assertTrue(problemJsonCoordinates(List.of(), List.of(), InstallScope.RUNTIME).contains(PROBLEM_JSON + ":5.1.0"));
        assertTrue(problemJsonCoordinates(List.of(), List.of(), InstallScope.DEVELOPMENT_RUNTIME).contains(PROBLEM_JSON + ":5.1.0"));
        assertTrue(problemJsonCoordinates(List.of(), List.of(PROBLEM_JSON), InstallScope.RUNTIME).isEmpty(),
            "an exclusion keeps it off");
    }

    @Test
    void managesAtLeastTheProblemJsonPyronautIsBuiltWith() {
        String packaged = PyronautManagedVersions.micronautProblemJsonVersion();
        assertEquals("5.2.0", packaged);
        // the platform manages 5.1.0, which lacks the 422 violation status the runtime turns on
        Map<String, String> platform = new HashMap<>(Map.of(PROBLEM_JSON, "5.1.0"));
        MavenClasspathResolver.atLeastPackagedProblemJson(platform);
        assertEquals(packaged, platform.get(PROBLEM_JSON));
        Map<String, String> newer = new HashMap<>(Map.of(PROBLEM_JSON, "5.3.0"));
        MavenClasspathResolver.atLeastPackagedProblemJson(newer);
        assertEquals("5.3.0", newer.get(PROBLEM_JSON));
        Map<String, String> unmanaged = new HashMap<>();
        MavenClasspathResolver.atLeastPackagedProblemJson(unmanaged);
        assertFalse(unmanaged.containsKey(PROBLEM_JSON), "a module no BOM manages is not added");
    }

    @Test
    void addsTheNettyEventLoopToEveryRuntimeScope() {
        // Streaming from an async generator, asyncio subprocesses and TLS connections need the Netty-backed event
        // loop, whichever launcher runs the application, so the project's own classpath carries it.
        for (InstallScope scope : List.of(InstallScope.RUNTIME, InstallScope.DEVELOPMENT_RUNTIME, InstallScope.TEST)) {
            assertEquals(List.of(CONTEXT_PYTHON_NETTY + ":5.3.0"), nettyCoordinates(List.of(), List.of(), scope),
                scope.cliValue());
        }
        assertEquals(List.of(), nettyCoordinates(List.of(), List.of(), InstallScope.BUILD));
    }

    @Test
    void keepsTheProjectsOwnDeclarationOfTheNettyEventLoop() {
        for (String declared : List.of(CONTEXT_PYTHON_NETTY, CONTEXT_PYTHON_NETTY + ":5.3.1", CONTEXT_PYTHON_NETTY + ":jar:5.3.1")) {
            for (InstallScope scope : List.of(InstallScope.RUNTIME, InstallScope.DEVELOPMENT_RUNTIME, InstallScope.TEST)) {
                assertEquals(List.of(declared), nettyCoordinates(List.of(declared), List.of(), scope),
                    declared + " in " + scope.cliValue());
            }
        }
        // another artifact of the module is not its jar
        String testJar = CONTEXT_PYTHON_NETTY + ":jar:tests:5.3.1";
        assertEquals(List.of(testJar, CONTEXT_PYTHON_NETTY + ":5.3.0"),
            nettyCoordinates(List.of(testJar), List.of(), InstallScope.RUNTIME));
    }

    @Test
    void aVersionPinnedForOneScopeIsTheOnlyNettyEventLoopThere() {
        String pinned = CONTEXT_PYTHON_NETTY + ":5.3.1";
        // pinned for tests only: the tests get the pin alone, and the runtime keeps the managed version
        assertEquals(List.of(pinned), nettyCoordinates(List.of(), List.of(), List.of(pinned), List.of(), InstallScope.TEST));
        assertEquals(List.of(CONTEXT_PYTHON_NETTY + ":5.3.0"),
            nettyCoordinates(List.of(), List.of(), List.of(pinned), List.of(), InstallScope.RUNTIME));
        assertEquals(List.of(CONTEXT_PYTHON_NETTY + ":5.3.0"),
            nettyCoordinates(List.of(), List.of(), List.of(pinned), List.of(), InstallScope.DEVELOPMENT_RUNTIME));
        // pinned for development only
        assertEquals(List.of(pinned),
            nettyCoordinates(List.of(), List.of(pinned), List.of(), List.of(), InstallScope.DEVELOPMENT_RUNTIME));
        assertEquals(List.of(CONTEXT_PYTHON_NETTY + ":5.3.0"),
            nettyCoordinates(List.of(), List.of(pinned), List.of(), List.of(), InstallScope.TEST));
        // another artifact of the module declared for tests does not replace the jar
        String testJar = CONTEXT_PYTHON_NETTY + ":jar:tests:5.3.1";
        assertEquals(List.of(CONTEXT_PYTHON_NETTY + ":5.3.0", testJar),
            nettyCoordinates(List.of(), List.of(), List.of(testJar), List.of(), InstallScope.TEST));
        // the project's own runtime declaration is inherited even when a scope declares the module too
        assertEquals(List.of(CONTEXT_PYTHON_NETTY + ":5.3.2", pinned),
            nettyCoordinates(List.of(CONTEXT_PYTHON_NETTY + ":5.3.2"), List.of(), List.of(pinned), List.of(), InstallScope.TEST));
    }

    @Test
    void anExclusionKeepsTheNettyEventLoopOff() {
        for (InstallScope scope : List.of(InstallScope.RUNTIME, InstallScope.DEVELOPMENT_RUNTIME, InstallScope.TEST)) {
            assertEquals(List.of(), nettyCoordinates(List.of(), List.of(CONTEXT_PYTHON_NETTY), scope), scope.cliValue());
        }
    }

    @Test
    void neverAddsTheNativeWatchServiceToTheRuntime() {
        // Development runtime is seeded from runtime, so the addition has to sit strictly after that
        // seed: an artifact built on a Mac must not carry a macOS-specific module.
        assertFalse(coordinates(InstallScope.RUNTIME).stream().anyMatch(c -> c.startsWith(RUNTIME_OSX)));
        assertFalse(coordinates(InstallScope.TEST).stream().anyMatch(c -> c.startsWith(RUNTIME_OSX)));
    }
}
