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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * {@code micronaut generate}: writes the sources a developer would otherwise copy from another class, a controller,
 * a bean, a client, a test, or a whole resource with what keeps it, each with a test that passes as it is written.
 *
 * <p>What is written follows the project: the sources go where the project has its sources and the tests where it
 * has its tests, and a resource is kept by a repository of Micronaut Data where the project has Micronaut Data, with
 * a migration where it has Flyway, and by a map in memory where it has not. A file that is there already is never
 * written over: the command then writes nothing at all and says which file it found.</p>
 */
final class GenerateCommand {

    private static final String USAGE = """
        Usage: micronaut generate <kind> <name> [--dry-run]

          controller <name>   A controller with a route, and a test that calls it over HTTP
          bean <name>         A singleton, and a test that asks the application for it
          client <name>       A declarative HTTP client, whose methods the framework implements
          test <name>         A test file
          resource <name>     Data, what keeps it, a controller with the routes that list, read, add,
                              change and remove it, and a test of them. A repository of Micronaut Data
                              where the project has Micronaut Data, and a map in memory where it has not

          <name> is written in lower case with dashes, as order-lines, and may have directories before
          it, as shop/order-lines. The sources go to a directory of that name among the sources of the
          project, and the tests to the same directory among its tests.

          --dry-run             Says what would be written, and writes nothing
          --project-dir <dir>   The project, the working directory by default
        """;
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9]*(?:-[a-z0-9]+)*");
    private static final Pattern MIGRATION = Pattern.compile("V(\\d+)__.*\\.sql");
    private static final String HTTP_CLIENT = "io.micronaut:micronaut-http-client";

    private static final String CONTROLLER = """
        import { Controller, Get } from "java:io.micronaut.http.annotation";

        @Controller("{{path}}")
        export class {{Plural}}Controller {
            @Get("/")
            index(): { message: string } {
                return { message: "{{words}}" };
            }
        }
        """;

    private static final String CONTROLLER_TEST = """
        import { beforeAll, describe, expect, it } from "vitest";
        import { inject } from "micronaut/test";
        import { EmbeddedServer } from "java:io.micronaut.runtime.server";

        // The test runs inside the application and calls it over HTTP, as a client would
        let url: string;

        beforeAll(() => {
            url = String(inject(EmbeddedServer).getURL());
        });

        describe("{{Plural}}Controller", () => {
            it("answers GET {{path}}", async () => {
                const response = await fetch(url + "{{path}}");

                expect(response.status).toBe(200);
                expect(await response.json()).toEqual({ message: "{{words}}" });
            });
        });
        """;

    private static final String BEAN = """
        import { Singleton } from "java:jakarta.inject";

        @Singleton
        export class {{Plural}}Service {
            describe(): string {
                return "{{words}}";
            }
        }
        """;

    private static final String BEAN_TEST = """
        import { describe, expect, it } from "vitest";
        import { inject } from "micronaut/test";
        import { {{Plural}}Service } from "./{{file}}.service";

        // The test runs inside the application: it asks it for the bean
        describe("{{Plural}}Service", () => {
            it("is a bean of the application", () => {
                expect(inject({{Plural}}Service).describe()).toBe("{{words}}");
            });
        });
        """;

    private static final String CLIENT = """
        import { Get } from "java:io.micronaut.http.annotation";
        import { Client } from "java:io.micronaut.http.client.annotation";
        import { provided } from "micronaut";

        /**
         * A client of the routes below {{path}}. The framework implements each method from its annotation: a method
         * returns a promise of what the server answers. The address is a path of this application, the URL of another,
         * or the id of a service that the configuration has under micronaut.http.services.
         */
        @Client("{{path}}")
        export class {{Plural}}Client {
            @Get("/")
            index(): Promise<{ message: string }> {
                return provided();
            }
        }
        """;

    private static final String TEST = """
        import { describe, expect, it } from "vitest";
        import { inject } from "micronaut/test";
        import { ApplicationContext } from "java:io.micronaut.context";

        // The test runs inside the application: inject() answers a bean of it
        describe("{{words}}", () => {
            it("runs in the application", () => {
                expect(inject(ApplicationContext).isRunning()).toBe(true);
            });
        });
        """;

    private static final String MEMORY_RESOURCE = """
        import { OneObject } from "java:io.micronaut.context.typescript";
        import { Singleton } from "java:jakarta.inject";
        import type { int } from "micronaut";

        /** One of the {{words}}, as it is kept. */
        export interface {{Singular}} {
            id: int;
            name: string;
        }

        /** What a client sends to add one of the {{words}}, or to change one. */
        export interface {{Singular}}Draft {
            name: string;
        }

        /** The {{words}}, kept in memory by one object: a bean otherwise has an object on every event loop. */
        @Singleton
        @OneObject
        export class {{Singular}}Store {
            private readonly kept = new Map<int, {{Singular}}>();
            private last: int = 0;

            list(): {{Singular}}[] {
                return [...this.kept.values()];
            }

            find(id: int): {{Singular}} | null {
                return this.kept.get(id) ?? null;
            }

            add(draft: {{Singular}}Draft): {{Singular}} {
                const {{singular}} = { id: ++this.last, name: draft.name };
                this.kept.set({{singular}}.id, {{singular}});
                return {{singular}};
            }

            change(id: int, draft: {{Singular}}Draft): {{Singular}} | null {
                if (!this.kept.has(id)) {
                    return null;
                }
                const {{singular}} = { id, name: draft.name };
                this.kept.set(id, {{singular}});
                return {{singular}};
            }

            remove(id: int): boolean {
                return this.kept.delete(id);
            }
        }
        """;

    private static final String MEMORY_RESOURCE_CONTROLLER = """
        import { HttpStatus } from "java:io.micronaut.http";
        import { Body, Controller, Delete, Get, PathVariable, Post, Put, Status } from "java:io.micronaut.http.annotation";
        import type { int } from "micronaut";
        import { type {{Singular}}, type {{Singular}}Draft, {{Singular}}Store } from "./{{file}}";

        @Controller("{{path}}")
        export class {{Singular}}Controller {
            constructor(private readonly {{plural}}: {{Singular}}Store) {
            }

            @Get("/")
            list(): {{Singular}}[] {
                return this.{{plural}}.list();
            }

            /** Answers 404 where there is none of the id. */
            @Get("/{id}")
            find(@PathVariable id: int): {{Singular}} | null {
                return this.{{plural}}.find(id);
            }

            @Post("/")
            @Status(HttpStatus.CREATED)
            add(@Body draft: {{Singular}}Draft): {{Singular}} {
                return this.{{plural}}.add(draft);
            }

            @Put("/{id}")
            change(@PathVariable id: int, @Body draft: {{Singular}}Draft): {{Singular}} | null {
                return this.{{plural}}.change(id, draft);
            }

            @Delete("/{id}")
            @Status(HttpStatus.NO_CONTENT)
            remove(@PathVariable id: int): void {
                this.{{plural}}.remove(id);
            }
        }
        """;

    private static final String DATA_RESOURCE = """
        import { GeneratedValue, Id, MappedEntity } from "java:io.micronaut.data.annotation";
        import { JdbcRepository } from "java:io.micronaut.data.jdbc.annotation";
        import { Dialect } from "java:io.micronaut.data.model.query.builder.sql";
        import { CrudRepository } from "java:io.micronaut.data.repository";
        import { Serdeable } from "java:io.micronaut.serde.annotation";
        import type { long } from "micronaut";

        /** One of the {{words}}: a row of the table {{table}}. */
        @Serdeable
        @MappedEntity("{{table}}")
        export class {{Singular}} {
            constructor(@Id @GeneratedValue public id: long | null, public name: string) {
            }
        }

        /** What a client sends to add one of the {{words}}, or to change one. */
        export interface {{Singular}}Draft {
            name: string;
        }

        // The methods every repository has: save, update, findById, findAll, existsById, deleteById, count
        export interface {{Singular}}Repository extends CrudRepository<{{Singular}}, long> {
        }

        /** Micronaut Data implements the methods, each from its name. */
        @JdbcRepository({ dialect: Dialect.{{DIALECT}} })
        export abstract class {{Singular}}Repository {
            abstract findByName(name: string): Promise<{{Singular}} | null>;
        }
        """;

    private static final String DATA_RESOURCE_CONTROLLER = """
        import { HttpStatus } from "java:io.micronaut.http";
        import { Body, Controller, Delete, Get, PathVariable, Post, Put, Status } from "java:io.micronaut.http.annotation";
        import type { long } from "micronaut";
        import { {{Singular}}, type {{Singular}}Draft, {{Singular}}Repository } from "./{{file}}";

        @Controller("{{path}}")
        export class {{Singular}}Controller {
            constructor(private readonly {{plural}}: {{Singular}}Repository) {
            }

            @Get("/")
            async list(): Promise<{{Singular}}[]> {
                return [...await this.{{plural}}.findAll()];
            }

            /** Answers 404 where there is none of the id. */
            @Get("/{id}")
            async find(@PathVariable id: long): Promise<{{Singular}} | null> {
                return (await this.{{plural}}.findById(id)).orElse(null);
            }

            @Post("/")
            @Status(HttpStatus.CREATED)
            add(@Body draft: {{Singular}}Draft): Promise<{{Singular}}> {
                return this.{{plural}}.save(new {{Singular}}(null, draft.name));
            }

            @Put("/{id}")
            async change(@PathVariable id: long, @Body draft: {{Singular}}Draft): Promise<{{Singular}} | null> {
                if (!await this.{{plural}}.existsById(id)) {
                    return null;
                }
                return this.{{plural}}.update(new {{Singular}}(id, draft.name));
            }

            @Delete("/{id}")
            @Status(HttpStatus.NO_CONTENT)
            remove(@PathVariable id: long): Promise<void> {
                return this.{{plural}}.deleteById(id);
            }
        }
        """;

    // The names are written without quotes, as Micronaut Data writes them for a database that folds a name to upper
    // case; the table has the name of all of what it keeps, which is seldom a word of SQL as that of one is.
    private static final String MIGRATION_SQL = """
        CREATE TABLE {{table}} (
            id {{IDENTITY}},
            name VARCHAR(255) NOT NULL
        );
        """;

    private static final String RESOURCE_TEST = """
        import { beforeAll, describe, expect, it } from "vitest";
        import { inject } from "micronaut/test";
        import { EmbeddedServer } from "java:io.micronaut.runtime.server";

        // The test runs inside the application and calls it over HTTP, as a client would
        let url: string;

        function send(method: string, path: string, body?: unknown): Promise<Response> {
            return fetch(url + path, { method, headers: { "content-type": "application/json" }, body: body === undefined ? undefined : JSON.stringify(body) });
        }

        beforeAll(() => {
            url = String(inject(EmbeddedServer).getURL());
        });

        describe("the {{words}}", () => {
            it("are added, read, changed, listed and removed", async () => {
                const added = await send("POST", "{{path}}", { name: "first" });
                expect(added.status).toBe(201);
                const {{singular}} = await added.json();
                expect({{singular}}).toEqual({ id: {{singular}}.id, name: "first" });

                expect(await (await send("GET", "{{path}}/" + {{singular}}.id)).json()).toEqual({{singular}});

                const changed = await send("PUT", "{{path}}/" + {{singular}}.id, { name: "second" });
                expect(await changed.json()).toEqual({ id: {{singular}}.id, name: "second" });
                expect(await (await send("GET", "{{path}}")).json()).toContainEqual({ id: {{singular}}.id, name: "second" });

                expect((await send("DELETE", "{{path}}/" + {{singular}}.id)).status).toBe(204);
                expect((await send("GET", "{{path}}/" + {{singular}}.id)).status).toBe(404);
            });
        });
        """;

    private GenerateCommand() {
    }

    /**
     * @param args what follows {@code generate} on the command line
     * @return the exit status
     */
    static int run(List<String> args) throws IOException {
        Request request;
        try {
            request = Request.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.print(USAGE);
            return 2;
        }
        if (request.help()) {
            System.out.print(USAGE);
            return 0;
        }
        Project project;
        try {
            project = Project.load(request.projectDirectory());
        } catch (IllegalArgumentException e) {
            System.err.println("micronaut: " + e.getMessage());
            return 8;
        }
        Generated generated = generate(request.kind(), request.name(), Dependencies.of(project));
        Map<Path, String> files = new LinkedHashMap<>();
        generated.sources().forEach((path, text) -> files.put(project.sources().resolve(path), text));
        generated.tests().forEach((path, text) -> files.put(project.tests().resolve(path), text));
        if (generated.migration() != null) {
            Path migrations = project.resources().resolve("db").resolve("migration");
            files.put(migrations.resolve("V" + nextMigration(migrations) + "__create_" + generated.table() + ".sql"), generated.migration());
        }
        List<Path> there = files.keySet().stream().filter(Files::exists).toList();
        if (!there.isEmpty()) {
            there.forEach(file -> System.err.println("micronaut: " + project.directory().relativize(file) + " is there already"));
            System.err.println("micronaut: nothing was written");
            return 3;
        }
        for (Map.Entry<Path, String> file : files.entrySet()) {
            if (!request.dryRun()) {
                Files.createDirectories(file.getKey().getParent());
                Files.writeString(file.getKey(), file.getValue(), StandardCharsets.UTF_8);
            }
            System.out.println((request.dryRun() ? "would create " : "created ") + project.directory().relativize(file.getKey()));
        }
        generated.notes().forEach(note -> System.out.println("note: " + note));
        if (!generated.tests().isEmpty() && withoutTests(project)) {
            System.out.println("note: the project was created with no tests: `micronaut add " + AddCommand.TESTS + "` adds the scripts that run them, Vitest, and what "
                + "its features need for testing");
        }
        return 0;
    }

    // Whether the project is one Launch wrote with no tests, as its list of features says
    private static boolean withoutTests(Project project) throws IOException {
        Path listed = project.directory().resolve(AddCommand.FEATURES_FILE);
        if (!Files.isRegularFile(listed)) {
            return false;
        }
        List<String> features = AddCommand.features(Files.readString(listed, StandardCharsets.UTF_8));
        return features != null && features.contains(CreateCommand.MINIMAL);
    }

    // The number of the next migration: one more than the highest a file of the directory has
    static int nextMigration(Path migrations) throws IOException {
        int highest = 0;
        if (Files.isDirectory(migrations)) {
            try (Stream<Path> files = Files.list(migrations)) {
                for (Path file : files.toList()) {
                    Matcher numbered = MIGRATION.matcher(file.getFileName().toString());
                    if (numbered.matches()) {
                        highest = Math.max(highest, Integer.parseInt(numbered.group(1)));
                    }
                }
            }
        }
        return highest + 1;
    }

    /**
     * @param kind         what to write: {@code controller}, {@code bean}, {@code client}, {@code test} or
     *                     {@code resource}
     * @param name         the name, with its directories
     * @param dependencies what the project has of Java
     * @return the files, by their path below the sources and below the tests of a project
     */
    static Generated generate(String kind, String name, Dependencies dependencies) {
        Names names = Names.of(name);
        Map<String, String> sources = new LinkedHashMap<>();
        Map<String, String> tests = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();
        String migration = null;
        switch (kind) {
            case "controller" -> {
                sources.put(names.file("controller.ts"), names.fill(CONTROLLER));
                tests.put(names.file("controller.test.ts"), names.fill(CONTROLLER_TEST));
                if (!dependencies.has(HTTP_CLIENT)) {
                    notes.add("the test calls the application with fetch, which needs an HTTP client: add \"" + HTTP_CLIENT + "\" to the test dependencies of the "
                        + "\"micronaut\" field of package.json");
                }
            }
            case "bean" -> {
                sources.put(names.file("service.ts"), names.fill(BEAN));
                tests.put(names.file("service.test.ts"), names.fill(BEAN_TEST));
            }
            case "client" -> {
                sources.put(names.file("client.ts"), names.fill(CLIENT));
                if (!dependencies.runtime(HTTP_CLIENT)) {
                    notes.add("a declarative client needs the HTTP client when the application runs: add \"" + HTTP_CLIENT + "\" to the runtime dependencies of the "
                        + "\"micronaut\" field of package.json");
                }
            }
            case "test" -> tests.put(names.file("test.ts"), names.fill(TEST));
            case "resource" -> {
                String dialect = dependencies.dialect();
                if (dialect != null) {
                    sources.put(names.file("ts"), names.fill(DATA_RESOURCE).replace("{{DIALECT}}", dialect));
                    sources.put(names.file("controller.ts"), names.fill(DATA_RESOURCE_CONTROLLER));
                    if (dependencies.has("micronaut-flyway")) {
                        migration = names.fill(MIGRATION_SQL).replace("{{IDENTITY}}", switch (dialect) {
                            case "MYSQL" -> "BIGINT AUTO_INCREMENT PRIMARY KEY";
                            case "SQL_SERVER" -> "BIGINT IDENTITY PRIMARY KEY";
                            case "ORACLE" -> "NUMBER(19) GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY";
                            default -> "BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY";
                        });
                    } else {
                        notes.add("the repository reads and writes the table " + names.table() + ", with the columns id and name: the project has no Flyway to create it with");
                    }
                } else {
                    sources.put(names.file("ts"), names.fill(MEMORY_RESOURCE));
                    sources.put(names.file("controller.ts"), names.fill(MEMORY_RESOURCE_CONTROLLER));
                    notes.add("the project has no Micronaut Data for JDBC, so the " + names.plainPlural() + " are kept in memory");
                }
                tests.put(names.file("controller.test.ts"), names.fill(RESOURCE_TEST));
                if (!dependencies.has(HTTP_CLIENT)) {
                    notes.add("the test calls the application with fetch, which needs an HTTP client: add \"" + HTTP_CLIENT + "\" to the test dependencies of the "
                        + "\"micronaut\" field of package.json");
                }
            }
            default -> throw new IllegalArgumentException("Unknown kind: " + kind);
        }
        return new Generated(sources, tests, migration, names.table(), List.copyOf(notes));
    }

    /**
     * What was generated.
     *
     * @param sources   the sources, by their path below the directory of the sources
     * @param tests     the test files, by their path below the directory of the tests
     * @param migration the SQL of a migration that creates the table of a resource, or null
     * @param table     the name of that table
     * @param notes     what the developer has to do beside
     */
    record Generated(Map<String, String> sources, Map<String, String> tests, String migration, String table, List<String> notes) {
    }

    /**
     * The forms of a name: {@code shop/order-lines} is the directory {@code shop/orderLines}, the file
     * {@code order-lines}, the classes {@code OrderLines…} and {@code OrderLine}, and the path
     * {@code /shop/order-lines}.
     *
     * @param directory the directory of the files, below the sources and below the tests
     * @param file      what the name of each file starts with
     * @param plural    the name as a class
     * @param singular  the name of one of what the name names, as a class
     * @param path      the path of the routes
     */
    record Names(String directory, String file, String plural, String singular, String path) {

        static Names of(String name) {
            String[] parts = name.split("/", -1);
            StringBuilder directory = new StringBuilder();
            for (String part : parts) {
                if (!NAME.matcher(part).matches()) {
                    throw new IllegalArgumentException("A name is written in lower case with dashes, as order-lines, with directories before it or none: " + name);
                }
                // a directory is a package of Java, which takes no dash
                directory.append(directory.isEmpty() ? "" : "/").append(camel(part, false));
            }
            String last = parts[parts.length - 1];
            String plural = camel(last, true);
            return new Names(directory.toString(), last, plural, singular(plural), "/" + name);
        }

        private static String camel(String dashed, boolean capital) {
            StringBuilder text = new StringBuilder();
            for (String word : dashed.split("-")) {
                text.append(text.isEmpty() && !capital ? word : word.substring(0, 1).toUpperCase(Locale.ROOT) + word.substring(1));
            }
            return text.toString();
        }

        // One of what a plural names, as far as the ending of the word tells
        static String singular(String plural) {
            if (plural.endsWith("ies") && plural.length() > 4) {
                return plural.substring(0, plural.length() - 3) + "y";
            }
            for (String ending : List.of("sses", "xes", "ches", "shes")) {
                if (plural.endsWith(ending)) {
                    return plural.substring(0, plural.length() - 2);
                }
            }
            if (plural.endsWith("s") && !plural.endsWith("ss") && plural.length() > 2) {
                return plural.substring(0, plural.length() - 1);
            }
            return plural + "Item";
        }

        String file(String ending) {
            return directory + "/" + file + "." + ending;
        }

        // the name of the table: that of all of what it keeps, with an underscore between its words
        String table() {
            return file.replace('-', '_');
        }

        String plainPlural() {
            return file.replace('-', ' ');
        }

        String fill(String template) {
            String variable = singular.substring(0, 1).toLowerCase(Locale.ROOT) + singular.substring(1);
            String variables = plural.substring(0, 1).toLowerCase(Locale.ROOT) + plural.substring(1);
            return template.replace("{{Plural}}", plural).replace("{{Singular}}", singular).replace("{{singular}}", variable).replace("{{plural}}", variables)
                .replace("{{file}}", file).replace("{{path}}", path).replace("{{table}}", table()).replace("{{words}}", plainPlural());
        }
    }

    /**
     * What a project has of Java, by the scope it names it for.
     *
     * @param runtime what the application runs with
     * @param other   what it is built and tested with
     */
    record Dependencies(List<String> runtime, List<String> other) {

        static Dependencies of(Project project) throws IOException {
            List<String> runtime = new ArrayList<>();
            List<String> other = new ArrayList<>();
            Object described = Json.parse(Files.readString(project.directory().resolve(Project.FILE_NAME), StandardCharsets.UTF_8));
            if (described instanceof Map<?, ?> file && file.get("micronaut") instanceof Map<?, ?> field && field.get("dependencies") instanceof Map<?, ?> scopes) {
                scopes.forEach((scope, artifacts) -> {
                    if (artifacts instanceof List<?> listed) {
                        listed.forEach(artifact -> ("runtime".equals(scope) ? runtime : other).add(String.valueOf(artifact)));
                    }
                });
            }
            return new Dependencies(List.copyOf(runtime), List.copyOf(other));
        }

        boolean runtime(String artifact) {
            return runtime.stream().anyMatch(named -> named.contains(artifact));
        }

        boolean has(String artifact) {
            return runtime(artifact) || other.stream().anyMatch(named -> named.contains(artifact));
        }

        // The dialect of the database the project has a driver for, where it has Micronaut Data for JDBC
        String dialect() {
            if (!runtime("micronaut-data-jdbc")) {
                return null;
            }
            if (runtime("org.postgresql:postgresql")) {
                return "POSTGRES";
            }
            if (runtime("mysql-connector") || runtime("mariadb-java-client")) {
                return "MYSQL";
            }
            if (runtime("com.h2database:h2")) {
                return "H2";
            }
            if (runtime("ojdbc")) {
                return "ORACLE";
            }
            if (runtime("mssql-jdbc")) {
                return "SQL_SERVER";
            }
            return "ANSI";
        }
    }

    /**
     * What was asked for.
     *
     * @param kind             what to write
     * @param name             its name
     * @param dryRun           whether nothing is to be written
     * @param projectDirectory the directory of the project
     * @param help             whether the usage is asked for
     */
    record Request(String kind, String name, boolean dryRun, Path projectDirectory, boolean help) {

        private static final Map<String, String> KINDS = Map.of("controller", "controller", "bean", "bean", "service", "bean", "client", "client", "test", "test",
            "resource", "resource");

        static Request parse(List<String> args) {
            List<String> words = new ArrayList<>();
            boolean dryRun = false;
            boolean help = false;
            Path directory = Path.of("");
            for (int i = 0; i < args.size(); i++) {
                String argument = args.get(i);
                switch (argument) {
                    case "--dry-run" -> dryRun = true;
                    case "-h", "--help" -> help = true;
                    case "--project-dir" -> {
                        if (i + 1 >= args.size()) {
                            throw new IllegalArgumentException("--project-dir takes a directory");
                        }
                        directory = Path.of(args.get(++i));
                    }
                    default -> {
                        if (argument.startsWith("-")) {
                            throw new IllegalArgumentException("Unknown argument: " + argument);
                        }
                        words.add(argument);
                    }
                }
            }
            if (help) {
                return new Request("", "", dryRun, directory, true);
            }
            if (words.size() != 2) {
                throw new IllegalArgumentException(words.isEmpty() ? "What to generate, and its name" : words.size() == 1 ? "No name for the " + words.get(0)
                    : "Unknown argument: " + words.get(2));
            }
            String kind = KINDS.get(words.get(0));
            if (kind == null) {
                throw new IllegalArgumentException("Unknown kind: " + words.get(0));
            }
            Names.of(words.get(1));
            return new Request(kind, words.get(1), dryRun, directory, false);
        }
    }
}
