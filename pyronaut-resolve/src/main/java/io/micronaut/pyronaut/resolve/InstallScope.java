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

import java.util.Arrays;
import java.util.List;

/**
 * Supported dependency installation scopes.
 */
public enum InstallScope {
    BUILD("build", "resolved-build-dependencies"),
    RUNTIME("runtime", "resolved-runtime-dependencies"),
    DEVELOPMENT_RUNTIME("development-runtime", "resolved-development-runtime-dependencies"),
    TEST("test", "resolved-test-dependencies"),
    TEST_RESOURCES_SERVER(
        "test-resources-server",
        "resolved-test-resources-server-dependencies",
        List.of(
            "io.micronaut:micronaut-http-server",
            "io.micronaut.testresources:micronaut-test-resources-core",
            "io.micronaut.testresources:micronaut-test-resources-control-panel",
            InstallScope.TEST_RESOURCES_SERVER_MODULE,
            "io.micronaut.serde:micronaut-serde-jackson",
            "ch.qos.logback:logback-classic",
            "org.slf4j:jul-to-slf4j",
            "io.micronaut:micronaut-http-server-netty"
        )
    );

    /**
     * The test-resources server put on the server classpath: the thin jar, whose Micronaut modules are ordinary
     * dependencies, so that they line up with the rest of the classpath. Test Resources publishes it from 4.2.0.
     */
    public static final String TEST_RESOURCES_SERVER_MODULE = "io.micronaut.testresources:micronaut-test-resources-server-thin";

    /**
     * The fat test-resources server jar. It bundles a Micronaut core of its own, which shadows the core the rest of
     * the server classpath was compiled against, so it is used only for a Test Resources version without a thin jar.
     */
    public static final String BUNDLED_TEST_RESOURCES_SERVER_MODULE = "io.micronaut.testresources:micronaut-test-resources-server";

    private static final int THIN_SERVER_MAJOR = 4;
    private static final int THIN_SERVER_MINOR = 2;

    private final String cliValue;
    private final String manifestFile;
    private final List<String> defaultDependencies;

    InstallScope(String cliValue, String manifestFile) {
        this(cliValue, manifestFile, List.of());
    }

    InstallScope(String cliValue, String manifestFile, List<String> defaultDependencies) {
        this.cliValue = cliValue;
        this.manifestFile = manifestFile;
        this.defaultDependencies = List.copyOf(defaultDependencies);
    }

    /**
     * @return the CLI flag value for this scope
     */
    public String cliValue() {
        return cliValue;
    }

    /**
     * @return the resolved classpath manifest file name
     */
    public String manifestFile() {
        return manifestFile;
    }

    /**
     * Dependencies supplied by Pyronaut whenever this scope is resolved.
     *
     * @return immutable default Maven coordinates
     */
    public List<String> defaultDependencies() {
        return defaultDependencies;
    }

    /**
     * The test-resources server module of a Test Resources version.
     *
     * @param testResourcesVersion the Test Resources version, or {@code null} where a BOM gives it
     * @return the thin server, or the fat one for a version from before the thin server was published
     */
    public static String testResourcesServerModule(String testResourcesVersion) {
        return hasThinServer(testResourcesVersion) ? TEST_RESOURCES_SERVER_MODULE : BUNDLED_TEST_RESOURCES_SERVER_MODULE;
    }

    /**
     * Whether a module is a test-resources server, thin or fat.
     *
     * @param module the module as {@code group:artifact}
     * @return whether it is a test-resources server
     */
    public static boolean isTestResourcesServerModule(String module) {
        return TEST_RESOURCES_SERVER_MODULE.equals(module) || BUNDLED_TEST_RESOURCES_SERVER_MODULE.equals(module);
    }

    /**
     * The default dependencies of the test-resources server for a Test Resources version.
     *
     * @param testResourcesVersion the Test Resources version, or {@code null} where a BOM gives it
     * @return the default Maven coordinates, with the server module of that version
     */
    public static List<String> testResourcesServerDefaults(String testResourcesVersion) {
        String server = testResourcesServerModule(testResourcesVersion);
        return TEST_RESOURCES_SERVER.defaultDependencies.stream()
            .map(dependency -> isTestResourcesServerModule(dependency) ? server : dependency)
            .toList();
    }

    // A version that cannot be read is taken to be a current one.
    static boolean hasThinServer(String testResourcesVersion) {
        if (testResourcesVersion == null || testResourcesVersion.isBlank()) {
            return true;
        }
        String[] parts = testResourcesVersion.trim().split("[.-]", 3);
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return major > THIN_SERVER_MAJOR || (major == THIN_SERVER_MAJOR && minor >= THIN_SERVER_MINOR);
        } catch (NumberFormatException _) {
            return true;
        }
    }

    /**
     * Resolves an {@link InstallScope} from its CLI value.
     *
     * @param value the CLI scope name
     * @return the matching scope
     */
    public static InstallScope fromCliValue(String value) {
        return Arrays.stream(values())
            .filter(scope -> scope.cliValue.equals(value))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException(
                "Unsupported scope '" + value
                    + "'. Expected one of: build,runtime,development-runtime,test,test-resources-server"));
    }
}
