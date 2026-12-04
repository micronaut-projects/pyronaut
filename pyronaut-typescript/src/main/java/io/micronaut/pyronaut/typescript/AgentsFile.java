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

    private static final String TEXT = """
        # Working on this project

        A Micronaut application written in TypeScript. It runs on the JVM, in GraalJS, and not on Node.js: the
        libraries are Micronaut's, and a Java type is as close as an import.

        ## Commands

        - `npm install` installs the packages and resolves the Java dependencies.
        - `npm run dev` runs the application in development mode: an edit is compiled and served.
        - `npm test` runs the test files under `test`. `npx micronaut test <file or directory>` runs some of them,
          `--name <pattern>` the tests of that name, `--watch` after each edit.
        - `npm run build` writes a jar to `dist`. `npx micronaut build --format native` builds an executable, and
          `--format docker-jvm` a container image.
        - `npx micronaut generate controller|bean|client|test|resource <name>` writes a source and its test.
        - `npx micronaut add <feature>` adds a feature of Micronaut Launch.
        - `npx micronaut info` says the versions of everything, for a report of a fault.
        - `npx micronaut upgrade` names the Micronaut of a newer command in `package.json`.

        ## Where things are

        - `src` has the sources of the application and `test` its tests. A test imports a source as if it were
          beside it: `import { Orders } from "./orders"`.
        - `resources/application.json` is the configuration.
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
        - **A method the framework implements**, of a declarative HTTP client, a repository or an AI service, is
          written in an abstract class with the body `return provided();`, from the `micronaut` module.
        - **What waits is awaited.** A method of a repository and a blocking method of a Java bean return a promise.
          A route that blocks in another way is marked `@ExecuteOn(TaskExecutors.BLOCKING)`.
        - **A `number` is a Java `double`.** For a whole number in data or in a parameter use `int` or `long`,
          imported as types from `micronaut`.
        - **JSON is written by Micronaut Serialization.** A property that is null or empty is left out unless the
          configuration says otherwise.
        - **npm packages** that are plain JavaScript work. One that needs a module of Node.js, as `fs`, `net` or
          `http`, fails where it uses it, and the installation says which: prefer the Micronaut module for the job.

        ## Tests

        Tests are written with the API of Vitest and run inside the application. `inject(Type)` from
        `micronaut/test` gives a test a bean, and the application is called over HTTP with `fetch` at the address
        of its `EmbeddedServer`.

        ## Before finishing

        Run `npm test`. A warning of the build is something to fix or to answer, not to silence.
        """;

    private AgentsFile() {
    }

    /**
     * @param directory the directory of a project that was created
     * @return whether the file was written: a project that has one keeps it
     * @throws IOException if the file cannot be written
     */
    static boolean write(Path directory) throws IOException {
        Path file = directory.resolve(NAME);
        if (Files.exists(file)) {
            return false;
        }
        Files.writeString(file, TEXT, StandardCharsets.UTF_8);
        return true;
    }
}
