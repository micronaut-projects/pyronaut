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
package io.micronaut.pyronaut.typescript;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The {@code AGENTS.md} of a project the command creates: what a coding agent has to know of a Micronaut application
 * written in TypeScript before it changes one. An agent that knows NestJS or Express writes what works there, and
 * here some of it compiles and is wrong: a list kept in a field of a controller, a package that needs Node.js. The
 * file says the commands of the project, where things are, and the rules that differ.
 *
 * <p>It is written once, when the project is created, and is the project's from then on: a file that is there is
 * left as it is.</p>
 */
final class AgentsFile {

    static final String NAME = "AGENTS.md";

    private static final String FULL_TEST_COMMANDS = """
        - `npm test` runs the test files under `test` and any front-end page tests (`vitest`). `npx micronaut test <file>`
          runs a subset, `--name <pattern>` filters tests, `--watch` re-runs on edits, and `--coverage` writes LCOV.\
        """;

    private static final String TEXT_TEMPLATE = """
        # Working on this project

        A Micronaut application written in TypeScript. It runs on the JVM, in GraalJS, and not on Node.js: the
        libraries are Micronaut's, and a Java type is as close as an import.

        ## Commands

        - `npm install` installs the packages and resolves the Java dependencies.
        - `npm run dev` runs the application in development mode: edits and `.env` changes live-reload.
        {{TESTS}}- `npm run build` writes a jar to `dist`. `npx micronaut build --format library` builds a library jar,
          `--format native` builds a native executable, and `--format docker-jvm` builds a container image.
        - `npx micronaut generate controller|bean|client|test|resource <name>` writes a source and its test.
        - `npx micronaut add <feature>` adds a feature of Micronaut Launch.
        - `npx micronaut info` prints environment, tool, and resolved dependency versions for bug reports.
        - `npx micronaut upgrade` raises Micronaut Core and platform versions in `package.json` to match the CLI.

        ## Where things are

        - `src` has the sources of the application and `test` its tests. A test imports a source as if it were
          beside it: `import { Orders } from "./orders"`.
        - `resources/application.json` is the configuration. Local development overrides can be placed in `.env`.
        - The `"micronaut"` field of `package.json` names the Java dependencies, as Maven coordinates, by scope.
          `micronaut.lock` lists what they resolved to.
        - `.micronaut` and `dist` are written by the command. Do not edit them.

        ## What differs from Node.js and from NestJS

        - **Java types are imported with the `java:` scheme**, and annotations are decorators:
          `import { Controller, Get } from "java:io.micronaut.http.annotation"`. Members are an object:
          `@Bulkhead({ name: "reports" })`.
        - **A bean is a class** marked `@Singleton` or `@Controller`, and is given other beans through the
          parameters of its constructor. There are no modules and no lists of providers.
        - **State is per event loop.** Every event loop has its own object of a bean and its own copy of a module,
          so a field that a method assigns, or a list it adds to, is not shared between requests. Mark the class
          `@OneObject` from `java:io.micronaut.context.typescript` where one object is meant, or the field
          `@LoopLocal` where a value for each loop is meant. The build warns of such a field: act on the warning.
        - **Framework-implemented declarations:** declarative HTTP clients (`@Client`) use a concrete `export class`,
          while Micronaut Data repositories (`@Repository`, `@JdbcRepository`) and AI services use an
          `export abstract class`; in all cases, framework-implemented methods have the body `return provided();`
          from the `micronaut` module.
        - **What waits is awaited.** A method of a repository and a blocking method of a Java bean return a promise.
          A route that blocks in another way is marked `@ExecuteOn(TaskExecutors.BLOCKING)`.
        - **A `number` is a Java `double`.** For a whole number in data or in a parameter use `int` or `long`,
          imported as types from `micronaut`.
        - **JSON is written by Micronaut Serialization.** A property that is null or empty is left out unless the
          configuration says otherwise.
        - **npm packages** that are plain JavaScript work. One that needs a module of Node.js, as `fs`, `net` or
          `http`, fails where it uses it, and the installation says which: prefer the Micronaut module for the job.{{TEST_SECTION}}
        """;

    private static final String TEST_SECTION = """


        ## Tests

        Server tests use the Vitest API and run inside the application: `inject(Type)` from `micronaut/test`
        resolves beans, and HTTP requests use `fetch` against `EmbeddedServer`. Front-end page tests
        (`web/**/*.test.*`) run on Node.js with Vitest (`*.integration.test.*` receives `MICRONAUT_APPLICATION_URL`).

        ## Before finishing

        Run `npm test` (or `npm run build` for minimal projects). Fix or answer build warnings instead of ignoring them.
        """;

    private AgentsFile() {
    }

    /**
     * @param directory the directory of a project that was created
     * @return whether the file was written: a project that has one keeps it
     * @throws IOException if the file cannot be written
     */
    static boolean write(Path directory) throws IOException {
        return write(directory, false);
    }

    /**
     * @param directory the directory of a project that was created
     * @param minimal   whether the project was created with the {@code minimal} feature (no tests)
     * @return whether the file was written: a project that has one keeps it
     * @throws IOException if the file cannot be written
     */
    static boolean write(Path directory, boolean minimal) throws IOException {
        Path file = directory.resolve(NAME);
        if (Files.exists(file)) {
            return false;
        }
        String content = TEXT_TEMPLATE
            .replace("{{TESTS}}", minimal ? "" : FULL_TEST_COMMANDS + "\n")
            .replace("{{TEST_SECTION}}", minimal ? "\n\n## Before finishing\n\nRun `npm run build`. Fix or answer build warnings instead of ignoring them.\n" : TEST_SECTION);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return true;
    }
}
