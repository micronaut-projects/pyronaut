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

/**
 * Source, test, and migration templates emitted by {@link GenerateCommand}. Kept in bytecode rather than loose
 * classpath resources so native-image builds work without extra resource configuration.
 */
final class GenerateTemplates {

    static final String CONTROLLER = """
        import { Controller, Get } from "java:io.micronaut.http.annotation";

        @Controller("{{path}}")
        export class {{Plural}}Controller {
            @Get("/")
            index(): { message: string } {
                return { message: "{{words}}" };
            }
        }
        """;

    static final String CONTROLLER_TEST = """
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

    static final String BEAN = """
        import { Singleton } from "java:jakarta.inject";

        @Singleton
        export class {{Plural}}Service {
            describe(): string {
                return "{{words}}";
            }
        }
        """;

    static final String BEAN_TEST = """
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

    static final String CLIENT = """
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

    static final String TEST = """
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

    static final String MEMORY_RESOURCE = """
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

    static final String MEMORY_RESOURCE_CONTROLLER = """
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

    static final String DATA_RESOURCE = """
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

    static final String DATA_RESOURCE_CONTROLLER = """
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

    static final String MIGRATION_SQL = """
        CREATE TABLE {{table}} (
            id {{IDENTITY}},
            name VARCHAR(255) NOT NULL
        );
        """;

    static final String RESOURCE_TEST = """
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

    private GenerateTemplates() {
    }
}
