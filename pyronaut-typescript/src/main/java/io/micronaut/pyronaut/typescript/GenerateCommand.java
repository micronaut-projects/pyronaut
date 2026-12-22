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

import io.micronaut.pyronaut.config.model.ProjectModel;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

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
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9]*+(?:-[a-z0-9]++)*+");
    private static final String HTTP_CLIENT = "io.micronaut:micronaut-http-client";
    private static final String CONTROLLER = "controller";
    private static final String BEAN = "bean";
    private static final String CLIENT = "client";
    private static final String TEST = "test";
    private static final String RESOURCE = "resource";
    private static final String CONTROLLER_FILE = "controller.ts";
    private static final String CONTROLLER_TEST_FILE = "controller.test.ts";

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
            files.put(migrations.resolve("V" + FlywayMigrations.nextVersion(migrations) + "__create_" + generated.table() + ".sql"), generated.migration());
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
        BigInteger next = FlywayMigrations.nextVersion(migrations);
        return next.intValueExact();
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
            case CONTROLLER -> {
                sources.put(names.file(CONTROLLER_FILE), names.fill(GenerateTemplates.CONTROLLER));
                tests.put(names.file(CONTROLLER_TEST_FILE), names.fill(GenerateTemplates.CONTROLLER_TEST));
                noteTestClient(dependencies, notes);
            }
            case BEAN -> {
                sources.put(names.file("service.ts"), names.fill(GenerateTemplates.BEAN));
                tests.put(names.file("service.test.ts"), names.fill(GenerateTemplates.BEAN_TEST));
            }
            case CLIENT -> {
                sources.put(names.file("client.ts"), names.fill(GenerateTemplates.CLIENT));
                if (!dependencies.runtime(HTTP_CLIENT)) {
                    notes.add("a declarative client needs the HTTP client when the application runs: " + addition("runtime"));
                }
            }
            case TEST -> tests.put(names.file("test.ts"), names.fill(GenerateTemplates.TEST));
            case RESOURCE -> {
                migration = resource(names, dependencies, sources, notes);
                tests.put(names.file(CONTROLLER_TEST_FILE), names.fill(GenerateTemplates.RESOURCE_TEST));
                noteTestClient(dependencies, notes);
            }
            default -> throw new IllegalArgumentException("Unknown kind: " + kind);
        }
        return new Generated(sources, tests, migration, names.table(), List.copyOf(notes));
    }

    // The sources of a resource, kept by Micronaut Data where the project has it; the migration that creates its table, or null
    private static String resource(Names names, Dependencies dependencies, Map<String, String> sources, List<String> notes) {
        String dialect = dependencies.dialect();
        if (dialect == null) {
            sources.put(names.file("ts"), names.fill(GenerateTemplates.MEMORY_RESOURCE));
            sources.put(names.file(CONTROLLER_FILE), names.fill(GenerateTemplates.MEMORY_RESOURCE_CONTROLLER));
            notes.add("the project has no Micronaut Data for JDBC, so the " + names.plainPlural() + " are kept in memory");
            return null;
        }
        sources.put(names.file("ts"), names.fill(GenerateTemplates.DATA_RESOURCE).replace("{{DIALECT}}", dialect));
        sources.put(names.file(CONTROLLER_FILE), names.fill(GenerateTemplates.DATA_RESOURCE_CONTROLLER));
        if (!dependencies.has("micronaut-flyway")) {
            notes.add("the repository reads and writes the table " + names.table() + ", with the columns id and name: the project has no Flyway to create it with");
            return null;
        }
        return names.fill(GenerateTemplates.MIGRATION_SQL).replace("{{IDENTITY}}", switch (dialect) {
            case "MYSQL" -> "BIGINT AUTO_INCREMENT PRIMARY KEY";
            case "SQL_SERVER" -> "BIGINT IDENTITY PRIMARY KEY";
            case "ORACLE" -> "NUMBER(19) GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY";
            default -> "BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY";
        });
    }

    // A test that calls the application over HTTP needs the HTTP client
    private static void noteTestClient(Dependencies dependencies, List<String> notes) {
        if (!dependencies.has(HTTP_CLIENT)) {
            notes.add("the test calls the application with fetch, which needs an HTTP client: " + addition("test"));
        }
    }

    private static String addition(String scope) {
        return "add \"" + HTTP_CLIENT + "\" to the " + scope + " dependencies of the \"micronaut\" field of package.json";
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
     * {@code order-lines}, the classes {@code OrderLines...} and {@code OrderLine}, and the path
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
                directory.append(directory.isEmpty() ? "" : "/").append(TypeScriptIdentifiers.camel(part, false));
            }
            String last = parts[parts.length - 1];
            String plural = TypeScriptIdentifiers.camel(last, true);
            return new Names(directory.toString(), last, plural, TypeScriptIdentifiers.singular(plural), "/" + name);
        }

        // One of what a plural names, as far as the ending of the word tells
        static String singular(String plural) {
            return TypeScriptIdentifiers.singular(plural);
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
            String variable = TypeScriptIdentifiers.safeVariableName(singular);
            String variables = TypeScriptIdentifiers.safeVariableName(plural);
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
            ProjectModel effectiveModel = Libraries.of(project).merged(project.model());
            ProjectModel.Dependencies deps = effectiveModel.settings().dependencies();
            List<String> runtime = deps.runtime() == null ? List.of() : List.copyOf(deps.runtime());
            List<String> other = new ArrayList<>();
            if (deps.developmentRuntime() != null) {
                other.addAll(deps.developmentRuntime());
            }
            if (deps.build() != null) {
                other.addAll(deps.build());
            }
            if (deps.test() != null) {
                other.addAll(deps.test());
            }
            return new Dependencies(runtime, List.copyOf(other));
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

        private static final Map<String, String> KINDS = Map.of(CONTROLLER, CONTROLLER, BEAN, BEAN, "service", BEAN, CLIENT, CLIENT, TEST, TEST,
            RESOURCE, RESOURCE);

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
                throw new IllegalArgumentException(wrongWords(words));
            }
            String kind = KINDS.get(words.get(0));
            if (kind == null) {
                throw new IllegalArgumentException("Unknown kind: " + words.get(0));
            }
            Names.of(words.get(1));
            return new Request(kind, words.get(1), dryRun, directory, false);
        }

        // What is wrong with the words of a command line that has other than a kind and a name
        private static String wrongWords(List<String> words) {
            if (words.isEmpty()) {
                return "What to generate, and its name";
            }
            return words.size() == 1 ? "No name for the " + words.get(0) : "Unknown argument: " + words.get(2);
        }
    }
}
