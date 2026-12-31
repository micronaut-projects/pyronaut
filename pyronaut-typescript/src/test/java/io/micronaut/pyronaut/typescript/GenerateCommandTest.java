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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GenerateCommandTest {

    private static final String HTTP_CLIENT = "io.micronaut:micronaut-http-client";
    private static final GenerateCommand.Dependencies PLAIN = new GenerateCommand.Dependencies(
        List.of("io.micronaut:micronaut-http-server-netty"), List.of("io.micronaut:micronaut-http-client"));
    private static final GenerateCommand.Dependencies WITH_DATA = new GenerateCommand.Dependencies(
        List.of("io.micronaut.data:micronaut-data-jdbc", "org.postgresql:postgresql:42.7.13", "io.micronaut.flyway:micronaut-flyway"), List.of());

    @Test
    void aNameHasItsDirectoryItsFileItsClassesAndItsPath() {
        GenerateCommand.Names names = GenerateCommand.Names.of("shop/order-lines");
        assertEquals("shop/orderLines", names.directory());
        assertEquals("order-lines", names.file());
        assertEquals("OrderLines", names.plural());
        assertEquals("OrderLine", names.singular());
        assertEquals("/shop/order-lines", names.path());
        assertEquals("order_lines", names.table());
        assertEquals("shop/orderLines/order-lines.controller.ts", names.file("controller.ts"));

        assertEquals("Category", GenerateCommand.Names.singular("Categories"));
        assertEquals("Address", GenerateCommand.Names.singular("Addresses"));
        assertEquals("Box", GenerateCommand.Names.singular("Boxes"));
        assertEquals("Stock", GenerateCommand.Names.singular("Stocks"));
        // a word that names no plural is the name of all of them, and one of them is an item
        assertEquals("StockItem", GenerateCommand.Names.singular("Stock"));
        assertEquals("GlassItem", GenerateCommand.Names.singular("Glass"));

        for (String refused : List.of("Orders", "order_lines", "../orders", "orders/", "/orders", "9lives", "orders.ts", "")) {
            assertThrows(IllegalArgumentException.class, () -> GenerateCommand.Names.of(refused), refused);
        }
    }

    @Test
    void whatIsAskedForIsAKindAndAName() {
        GenerateCommand.Request request = GenerateCommand.Request.parse(List.of("service", "orders", "--dry-run", "--project-dir", "elsewhere"));
        assertEquals("bean", request.kind());
        assertEquals("orders", request.name());
        assertTrue(request.dryRun());
        assertEquals(Path.of("elsewhere"), request.projectDirectory());
        assertTrue(GenerateCommand.Request.parse(List.of("--help")).help());
        assertEquals("What to generate, and its name", assertThrows(IllegalArgumentException.class, () -> GenerateCommand.Request.parse(List.of())).getMessage());
        assertEquals("No name for the controller", assertThrows(IllegalArgumentException.class, () -> GenerateCommand.Request.parse(List.of("controller"))).getMessage());
        assertEquals("Unknown kind: module", assertThrows(IllegalArgumentException.class, () -> GenerateCommand.Request.parse(List.of("module", "orders"))).getMessage());
        assertEquals("Unknown argument: more", assertThrows(IllegalArgumentException.class, () -> GenerateCommand.Request.parse(List.of("bean", "orders", "more"))).getMessage());
        assertEquals("Unknown argument: --force", assertThrows(IllegalArgumentException.class, () -> GenerateCommand.Request.parse(List.of("bean", "orders", "--force"))).getMessage());
    }

    @Test
    void aControllerABeanAClientAndATestAreWrittenWithTheirNames() {
        GenerateCommand.Generated controller = GenerateCommand.generate("controller", "shop/order-lines", PLAIN);
        assertEquals(List.of("shop/orderLines/order-lines.controller.ts"), List.copyOf(controller.sources().keySet()));
        assertEquals(List.of("shop/orderLines/order-lines.controller.test.ts"), List.copyOf(controller.tests().keySet()));
        String source = controller.sources().get("shop/orderLines/order-lines.controller.ts");
        assertTrue(source.contains("@Controller(\"/shop/order-lines\")\nexport class OrderLinesController {"), source);
        assertTrue(controller.tests().values().iterator().next().contains("await fetch(url + \"/shop/order-lines\")"));
        assertEquals(List.of(), controller.notes());
        assertNull(controller.migration());
        // nothing of a template is left unfilled
        controller.sources().values().forEach(text -> assertFalse(text.contains("{{"), text));
        controller.tests().values().forEach(text -> assertFalse(text.contains("{{"), text));

        GenerateCommand.Generated bean = GenerateCommand.generate("bean", "orders", PLAIN);
        assertTrue(bean.sources().get("orders/orders.service.ts").contains("@Singleton\nexport class OrdersService {"));
        assertTrue(bean.tests().get("orders/orders.service.test.ts").contains("import { OrdersService } from \"./orders.service\";"));

        GenerateCommand.Generated client = GenerateCommand.generate("client", "orders", PLAIN);
        assertTrue(client.sources().get("orders/orders.client.ts").contains("@Client(\"/orders\")\nexport class OrdersClient {"));
        assertTrue(client.tests().isEmpty());
        // the client is among what the tests have, and not among what the application runs with
        assertEquals(1, client.notes().size());
        assertTrue(client.notes().get(0).contains("runtime dependencies"), client.notes().get(0));

        GenerateCommand.Generated test = GenerateCommand.generate("test", "orders", PLAIN);
        assertTrue(test.sources().isEmpty());
        assertEquals(List.of("orders/orders.test.ts"), List.copyOf(test.tests().keySet()));

        GenerateCommand.Generated withoutClient = GenerateCommand.generate("controller", "orders", new GenerateCommand.Dependencies(List.of(), List.of()));
        assertTrue(withoutClient.notes().get(0).contains("test dependencies"), withoutClient.notes().get(0));
    }

    @Test
    void aResourceIsKeptInMemoryWhereTheProjectHasNoMicronautData() {
        GenerateCommand.Generated resource = GenerateCommand.generate("resource", "orders", PLAIN);
        assertEquals(List.of("orders/orders.ts", "orders/orders.controller.ts"), List.copyOf(resource.sources().keySet()));
        assertEquals(List.of("orders/orders.controller.test.ts"), List.copyOf(resource.tests().keySet()));
        String kept = resource.sources().get("orders/orders.ts");
        assertTrue(kept.contains("@Singleton\n@OneObject\nexport class OrderStore {"), kept);
        assertTrue(kept.contains("const entry = { id: ++this.last, name: draft.name };"), kept);
        String controller = resource.sources().get("orders/orders.controller.ts");
        assertTrue(controller.contains("import { type Order, type OrderDraft, OrderStore } from \"./orders\";"), controller);
        assertTrue(controller.contains("constructor(private readonly orders: OrderStore) {"), controller);
        assertNull(resource.migration());
        assertEquals(List.of("the project has no Micronaut Data for JDBC, so the orders are kept in memory"), resource.notes());
        resource.sources().values().forEach(text -> assertFalse(text.contains("{{"), text));
        resource.tests().values().forEach(text -> assertFalse(text.contains("{{"), text));
    }

    @Test
    void theNamesOfAResourceDoNotTakeTheNamesOfTheLocalsOfItsCode() {
        // a resource of drafts, or of ids, has a singular that is the name of a parameter of the store
        for (String name : List.of("drafts", "ids", "entries", "createds")) {
            GenerateCommand.Generated resource = GenerateCommand.generate("resource", name, PLAIN);
            String store = resource.sources().values().iterator().next();
            assertEquals(2, store.split("const entry = ", -1).length - 1, store);
            for (String declared : List.of("draft", "id", "created")) {
                assertFalse(store.contains("const " + declared + " "), store);
            }
            String test = resource.tests().values().iterator().next();
            assertEquals(1, test.split("const created = ", -1).length - 1, test);
            assertFalse(test.contains("const added = await added"), test);
        }
    }

    @Test
    void aResourceIsKeptByARepositoryWhereTheProjectHasMicronautData() {
        GenerateCommand.Generated resource = GenerateCommand.generate("resource", "order-lines", WITH_DATA);
        String kept = resource.sources().get("orderLines/order-lines.ts");
        assertNotNull(kept);
        assertTrue(kept.contains("@JdbcRepository({ dialect: Dialect.POSTGRES })\nexport abstract class OrderLineRepository {"), kept);
        assertTrue(kept.contains("@Serdeable\n@MappedEntity(\"order_lines\")\nexport class OrderLine {"), kept);
        assertTrue(resource.sources().get("orderLines/order-lines.controller.ts").contains("return this.orderLines.save(new OrderLine(null, draft.name));"));
        assertEquals("order_lines", resource.table());
        assertEquals("CREATE TABLE order_lines (\n    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,\n    name VARCHAR(255) NOT NULL\n);\n", resource.migration());
        // no HTTP client among the dependencies of this project
        assertEquals(1, resource.notes().size());
        resource.sources().values().forEach(text -> assertFalse(text.contains("{{"), text));

        GenerateCommand.Dependencies mysql = new GenerateCommand.Dependencies(List.of("io.micronaut.data:micronaut-data-jdbc", "com.mysql:mysql-connector-j"),
            List.of("io.micronaut:micronaut-http-client"));
        assertEquals("MYSQL", mysql.dialect());
        GenerateCommand.Generated withoutFlyway = GenerateCommand.generate("resource", "orders", mysql);
        assertNull(withoutFlyway.migration());
        assertEquals(List.of("the repository reads and writes the table orders, with the columns id and name: the project has no Flyway to create it with"), withoutFlyway.notes());
        GenerateCommand.Dependencies mysqlWithFlyway = new GenerateCommand.Dependencies(
            List.of("io.micronaut.data:micronaut-data-jdbc", "com.mysql:mysql-connector-j", "io.micronaut.flyway:micronaut-flyway"), List.of("io.micronaut:micronaut-http-client"));
        assertTrue(GenerateCommand.generate("resource", "orders", mysqlWithFlyway).migration().contains("id BIGINT AUTO_INCREMENT PRIMARY KEY,"));
        assertEquals("ANSI", new GenerateCommand.Dependencies(List.of("io.micronaut.data:micronaut-data-jdbc"), List.of()).dialect());
        assertNull(PLAIN.dialect());
    }

    @Test
    void theFilesAreWrittenIntoTheProjectAndNoneIsWrittenOver(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            {
              "name": "shop",
              "version": "0.1.0",
              "micronaut": {
                "core": "5.3.0",
                "platform": "5.2.4",
                "dependencies": {
                  "runtime": ["io.micronaut:micronaut-http-server-netty", "io.micronaut.data:micronaut-data-jdbc", "com.h2database:h2", "io.micronaut.flyway:micronaut-flyway"],
                  "test": ["io.micronaut:micronaut-http-client"]
                }
              }
            }
            """);
        Path migrations = Files.createDirectories(directory.resolve("resources/db/migration"));
        Files.writeString(migrations.resolve("V1__first.sql"), "");
        Files.writeString(migrations.resolve("V7__later.sql"), "");
        Files.writeString(migrations.resolve("notes.txt"), "");
        assertEquals(8, GenerateCommand.nextMigration(migrations));
        assertEquals(1, GenerateCommand.nextMigration(directory.resolve("none")));
        List<String> project = List.of("--project-dir", directory.toString());

        assertEquals(0, GenerateCommand.run(concat(List.of("resource", "orders", "--dry-run"), project)));
        assertFalse(Files.exists(directory.resolve("src")));

        assertEquals(0, GenerateCommand.run(concat(List.of("resource", "orders"), project)));
        assertTrue(Files.readString(directory.resolve("src/orders/orders.ts")).contains("Dialect.H2"));
        assertTrue(Files.isRegularFile(directory.resolve("src/orders/orders.controller.ts")));
        assertTrue(Files.isRegularFile(directory.resolve("test/orders/orders.controller.test.ts")));
        assertTrue(Files.readString(migrations.resolve("V8__create_orders.sql")).contains("CREATE TABLE orders ("));

        // a controller of the same name is the file the resource wrote: nothing is written, the test of it neither
        Files.delete(directory.resolve("test/orders/orders.controller.test.ts"));
        assertEquals(3, GenerateCommand.run(concat(List.of("controller", "orders"), project)));
        assertFalse(Files.exists(directory.resolve("test/orders/orders.controller.test.ts")));

        assertEquals(2, GenerateCommand.run(concat(List.of("resource"), project)));
        assertEquals(8, GenerateCommand.run(List.of("bean", "orders", "--project-dir", directory.resolve("none").toString())));
    }

    @Test
    void aProjectCreatedWithNoTestsIsToldHowToAddThemWhereATestIsWritten(@TempDir Path directory) throws IOException {
        Path minimal = directory.resolve("minimal");
        CreateCommand.createOfflineStarter(minimal, CreateCommand.Request.parse(List.of("minimal", "--minimal")));
        Path tested = directory.resolve("tested");
        CreateCommand.createOfflineStarter(tested, CreateCommand.Request.parse(List.of("tested")));
        Path unlisted = directory.resolve("unlisted");
        CreateCommand.createOfflineStarter(unlisted, CreateCommand.Request.parse(List.of("unlisted", "--minimal")));
        Files.delete(unlisted.resolve(AddCommand.FEATURES_FILE));
        String note = "note: the project was created with no tests: `micronaut add tests`";

        assertTrue(generated(List.of("controller", "orders", "--dry-run", "--project-dir", minimal.toString())).contains(note));
        // a client has no test written for it
        assertFalse(generated(List.of("client", "orders", "--dry-run", "--project-dir", minimal.toString())).contains(note));
        assertFalse(generated(List.of("controller", "orders", "--dry-run", "--project-dir", tested.toString())).contains(note));
        assertFalse(generated(List.of("controller", "orders", "--dry-run", "--project-dir", unlisted.toString())).contains(note));
    }

    // What the command says, where it ends well
    private static String generated(List<String> args) throws IOException {
        PrintStream original = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            assertEquals(0, GenerateCommand.run(args));
        } finally {
            System.setOut(original);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static List<String> concat(List<String> first, List<String> second) {
        return java.util.stream.Stream.concat(first.stream(), second.stream()).toList();
    }

    @Test
    void escapesReservedIdentifiersAndSupportsBigIntegerMigrations(@TempDir Path dir) throws IOException {
        GenerateCommand.Generated generated = GenerateCommand.generate("resource", "defaults", PLAIN);
        assertTrue(generated.sources().get("defaults/defaults.ts").contains("const entry ="),
            generated.sources().get("defaults/defaults.ts"));
        assertEquals("Status", GenerateCommand.Names.singular("Statuses"));
        assertEquals("Person", GenerateCommand.Names.singular("People"));

        Path migrations = Files.createDirectories(dir.resolve("migrations"));
        Files.writeString(migrations.resolve("V99999999999999999999__big.sql"), "");
        assertEquals(new java.math.BigInteger("100000000000000000000"), FlywayMigrations.nextVersion(migrations));

        Path parted = Files.createDirectories(dir.resolve("parted"));
        Files.writeString(parted.resolve("V3__customers.sql"), "");
        Files.writeString(parted.resolve("V4_2__orders.sql"), "");
        Files.writeString(Files.createDirectories(parted.resolve("later")).resolve("V4.10.1__lines.sql"), "");
        assertEquals(java.math.BigInteger.valueOf(5), FlywayMigrations.nextVersion(parted));
    }

    @Test
    void eachDatabaseHasTheColumnOfIdentityItKnows() {
        for (List<String> database : List.of(List.of("com.oracle.database.jdbc:ojdbc11", "NUMBER(19) GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY"),
            List.of("com.microsoft.sqlserver:mssql-jdbc", "BIGINT IDENTITY PRIMARY KEY"), List.of("org.mariadb.jdbc:mariadb-java-client", "BIGINT AUTO_INCREMENT PRIMARY KEY"),
            List.of("org.hsqldb:hsqldb", "BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY"))) {
            GenerateCommand.Dependencies dependencies = new GenerateCommand.Dependencies(
                List.of("io.micronaut.data:micronaut-data-jdbc", database.get(0), "io.micronaut.flyway:micronaut-flyway", HTTP_CLIENT), List.of());
            GenerateCommand.Generated generated = GenerateCommand.generate("resource", "orders", dependencies);
            assertTrue(generated.migration().contains("id " + database.get(1) + ","), generated.migration());
            assertEquals(List.of(), generated.notes());
        }
        GenerateCommand.Dependencies withClient = new GenerateCommand.Dependencies(List.of(HTTP_CLIENT), List.of());
        assertEquals(List.of(), GenerateCommand.generate("client", "orders", withClient).notes());
        assertEquals("Unknown kind: page", assertThrows(IllegalArgumentException.class, () -> GenerateCommand.generate("page", "orders", withClient)).getMessage());
        assertEquals("--project-dir takes a directory",
            assertThrows(IllegalArgumentException.class, () -> GenerateCommand.Request.parse(List.of("bean", "orders", "--project-dir"))).getMessage());
    }

    @Test
    void aVersionedMigrationIsNamedAsFlywayNamesOne() {
        assertEquals(java.math.BigInteger.valueOf(4), FlywayMigrations.majorVersion("V4__x.sql"));
        assertEquals(java.math.BigInteger.valueOf(4), FlywayMigrations.majorVersion("V4.10_1__x.sql"));
        assertEquals(java.math.BigInteger.valueOf(4), FlywayMigrations.majorVersion("V4__.sql"));
        assertEquals(java.math.BigInteger.valueOf(4), FlywayMigrations.majorVersion("V4___x.sql"));
        // a part is digits, between single separators; a repeatable migration, an undo and what is no SQL are none
        for (String name : java.util.List.of("V__x.sql", "V4.__x.sql", "V4._2__x.sql", "Vx__x.sql", "V4_sql", "V4__x.txt", "R__x.sql", "U4__x.sql", "V4.sql", "V4_.sql",
            "V1" + "2".repeat(3) + "a__x.sql")) {
            assertNull(FlywayMigrations.majorVersion(name), name);
        }
        // a part as long as there are digits, read without recursing once a part
        String many = "V1" + "_1".repeat(100_000) + "__x.sql";
        assertEquals(java.math.BigInteger.ONE, FlywayMigrations.majorVersion(many));
    }
}
