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

import java.util.List;

/**
 * What a guest language adds to the dependencies of a project whatever the project declares: the modules that
 * compile its sources and the modules that run them. Everything else of dependency resolution is the same for every
 * language.
 *
 * @param name               the name of the language
 * @param buildModules       the modules added to the build scope, as {@code group:artifact}, versioned by the BOMs
 * @param runtimeModules     the modules added to the runtime scope
 * @param developmentModules the modules added to the development runtime scope beside the runtime ones
 * @param testModules        the modules added to the test scope beside the runtime ones
 */
public record GuestLanguage(String name,
                            List<String> buildModules,
                            List<String> runtimeModules,
                            List<String> developmentModules,
                            List<String> testModules) {

    /**
     * Python, as Pyronaut resolves it.
     */
    public static final GuestLanguage PYTHON = new GuestLanguage(
        "python",
        List.of(
            "io.micronaut:micronaut-inject-python",
            "io.micronaut:micronaut-context-python",
            "io.micronaut.openapi:micronaut-openapi"
        ),
        List.of(
            "io.micronaut:micronaut-context-python",
            // the Netty-backed asyncio event loop: without it streaming from an async generator, asyncio
            // subprocesses and TLS connections fail. Every launcher must see it, so it is part of the runtime
            "io.micronaut:micronaut-context-python-netty",
            "io.micronaut.toml:micronaut-toml",
            "io.micronaut.openapi:micronaut-openapi-annotations",
            // errors are application/problem+json, with the violations of invalid input, under pyronaut test as
            // under pyronaut run, whose launcher bundles it (#527)
            "io.micronaut.problem:micronaut-problem-json"
        ),
        List.of(),
        List.of()
    );

    /**
     * TypeScript: the compile tool with its processors, the run time, the launcher of development mode, and what
     * runs the test files written against Vitest.
     */
    public static final GuestLanguage TYPESCRIPT = typescript();

    private static final String INJECT_TYPESCRIPT = "io.micronaut:micronaut-inject-typescript";
    private static final String SERDE_JACKSON = "io.micronaut.serde:micronaut-serde-jackson";

    public GuestLanguage {
        buildModules = List.copyOf(buildModules);
        runtimeModules = List.copyOf(runtimeModules);
        developmentModules = List.copyOf(developmentModules);
        testModules = List.copyOf(testModules);
    }

    private static GuestLanguage typescript() {
        return new GuestLanguage(
            "typescript",
            List.of(
                INJECT_TYPESCRIPT,
                "io.micronaut:micronaut-context-typescript",
                // the compile tool talks to the TypeScript compiler in JSON, and takes whichever mapper it finds
                SERDE_JACKSON
            ),
            List.of(
                "io.micronaut:micronaut-context-typescript"
            ),
            List.of(
                "io.micronaut:micronaut-dev",
                INJECT_TYPESCRIPT,
                SERDE_JACKSON
            ),
            List.of(
                "io.micronaut:micronaut-context-typescript-vitest",
                // a test file is a test of JUnit that Micronaut Test starts the application for
                "io.micronaut.test:micronaut-test-junit5",
                // the tests run in the launcher of development mode, in its test mode, which compiles them itself
                "io.micronaut:micronaut-dev",
                // test mode writes a page of the results, which its LiveReload server serves while the tests are watched
                "io.micronaut:micronaut-dev-test-report",
                "io.micronaut:micronaut-dev-livereload",
                INJECT_TYPESCRIPT,
                SERDE_JACKSON
            )
        );
    }
}
