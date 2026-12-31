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

import io.micronaut.json.tree.JsonNode;
import io.micronaut.pyronaut.config.model.PyprojectModel;
import io.micronaut.pyronaut.config.model.PyprojectModelReader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A TypeScript project: its {@code package.json}, and where its sources and outputs are.
 *
 * <p>What a Python project says in the {@code [tool.pyronaut]} tables of its {@code pyproject.toml}, a TypeScript
 * project says in the {@code "micronaut"} field of its {@code package.json}: the same keys, written as JSON is, in
 * camel case. The field is read into the model Pyronaut reads its tables into, so everything that takes that model
 * serves both.</p>
 *
 * @param directory       the directory of the project
 * @param name            the name of the package
 * @param version         the version of the package
 * @param npmDependencies the names of the npm packages the application needs when it runs
 * @param npmDevelopment  the names of the npm packages it needs to be built and tested
 * @param sources         the directory of the TypeScript sources of the application
 * @param tests           the directory of the test files
 * @param model           the configuration, as Pyronaut models it
 */
record Project(Path directory, String name, String version, List<String> npmDependencies, List<String> npmDevelopment, Path sources, Path tests, PyprojectModel model) {

    static final String FILE_NAME = "package.json";
    static final String FIELD = "micronaut";
    static final String MAIN_CLASS = "io.micronaut.context.typescript.TypeScriptApplication";
    // what the tool keeps of a project, beside node_modules as npm keeps what it installs
    private static final String STATE = ".micronaut";
    private static final String VERSION_KEY = "version";
    private static final String SOURCES_KEY = "sources";

    /**
     * @param directory the directory of a project
     * @return the project
     * @throws IOException if its package.json cannot be read
     */
    @SuppressWarnings("unchecked")
    static Project load(Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Path file = root.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("No " + FILE_NAME + " in " + root);
        }
        Object read;
        try {
            read = Json.parse(Files.readString(file));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(file + ": " + e.getMessage());
        }
        if (!(read instanceof Map<?, ?> packageJson)) {
            throw new IllegalArgumentException(file + " is not a JSON object");
        }
        Object field = packageJson.get(FIELD);
        if (!(field instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(file + " has no \"" + FIELD + "\" field: it names the Micronaut platform and the Java dependencies of the project");
        }
        Map<String, Object> configuration = (Map<String, Object>) tables((Map<String, Object>) field);
        String name = text(packageJson.get("name"), root.getFileName().toString());
        String version = text(packageJson.get(VERSION_KEY), "0.0.0");
        Map<String, Object> sourceDirectories = configuration.get(SOURCES_KEY) instanceof Map<?, ?> named ? new LinkedHashMap<>((Map<String, Object>) named) : new LinkedHashMap<>();
        // the two directories Pyronaut has no key for are read here, and the rest of the table by its reader
        String sources = text(sourceDirectories.remove("typescript"), "src");
        String tests = text(sourceDirectories.remove("typescript-test"), "test");
        if (configuration.containsKey(SOURCES_KEY)) {
            configuration.put(SOURCES_KEY, sourceDirectories);
        }
        // the tables of a pyproject.toml: the reader of Pyronaut maps them
        Map<String, Object> project = new LinkedHashMap<>();
        project.put("name", name.replaceAll("[^A-Za-z0-9._-]", "-"));
        project.put(VERSION_KEY, version);
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("project", project);
        tree.put("tool", Map.of("pyronaut", configuration));
        PyprojectModel model = new PyprojectModelReader().readTree(JsonNode.from(tree));
        return new Project(root, name, version, names(packageJson.get("dependencies")), names(packageJson.get("devDependencies")),
            root.resolve(sources), root.resolve(tests), model);
    }

    // The field as the tables Pyronaut reads: its keys in kebab case, and a version given as a text where Pyronaut
    // has a table with a version, as "platform": "5.2.4" for [tool.pyronaut.platform] version = "5.2.4"
    private static Object tables(Map<String, Object> field) {
        Map<String, Object> tables = new LinkedHashMap<>();
        field.forEach((key, value) -> {
            String name = kebab(key);
            if (value instanceof String version && (name.equals("platform") || name.equals("core"))) {
                tables.put(name, Map.of(VERSION_KEY, version));
            } else if (value instanceof Map<?, ?> nested && !name.equals("artifact-exclusions")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> table = (Map<String, Object>) nested;
                tables.put(name, tables(table));
            } else {
                tables.put(name, value);
            }
        });
        return tables;
    }

    private static String kebab(String key) {
        return key.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
    }

    private static String text(Object value, String otherwise) {
        return value instanceof String text && !text.isBlank() ? text : otherwise;
    }

    private static List<String> names(Object dependencies) {
        List<String> names = new ArrayList<>();
        if (dependencies instanceof Map<?, ?> named) {
            named.keySet().forEach(name -> names.add(String.valueOf(name)));
        }
        return List.copyOf(names);
    }

    Path state() {
        return directory.resolve(STATE);
    }

    Path nodeModules() {
        return directory.resolve("node_modules");
    }

    /**
     * @return the directory of the configuration and other resources of the application, where the project has one
     */
    Path resources() {
        return directory.resolve("resources");
    }

    /**
     * @param kind {@code main}, {@code test}, or what development mode compiles into
     * @return the class output of that kind
     */
    Path classes(String kind) {
        return state().resolve("classes").resolve(kind);
    }

    Path work(String kind) {
        return state().resolve("work").resolve(kind);
    }

    /**
     * @param kind {@code main} or {@code test}
     * @return where the modules of the npm packages are written for the run time to load
     */
    Path npmModules(String kind) {
        return state().resolve("npm").resolve(kind);
    }

    /**
     * @param scope the name of a scope
     * @return the file that lists the class path of the scope, a path on each line
     */
    Path classpathFile(String scope) {
        return state().resolve("resolved").resolve(scope + ".classpath");
    }

    /**
     * @return what a command that runs has to be started again for when it changes: the dependencies and the
     *     settings, and not the scripts of the file or how it is laid out
     */
    String described() {
        return String.join("\n", name, version, npmDependencies.toString(), npmDevelopment.toString(), sources.toString(), tests.toString(), String.valueOf(model));
    }

    /**
     * @return the tsc executable of the typescript package the project has installed
     */
    Path tsc() {
        String configured = System.getenv("MICRONAUT_TYPESCRIPT_TSC");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String platform = platformOf(os);
        String arch = System.getProperty("os.arch", "");
        String cpu = arch.equals("aarch64") || arch.equals("arm64") ? "arm64" : "x64";
        Path executable = nodeModules().resolve("@typescript").resolve("typescript-" + platform + "-" + cpu).resolve("lib").resolve(platform.equals("win32") ? "tsc.exe" : "tsc");
        if (!Files.isRegularFile(executable)) {
            throw new IllegalStateException("The TypeScript compiler is not installed: " + executable + " is missing. Run `npm install`; the project needs the typescript package among its devDependencies.");
        }
        return executable;
    }

    // The name of the operating system in the names of the packages of the TypeScript compiler
    private static String platformOf(String os) {
        if (os.contains("mac")) {
            return "darwin";
        }
        return os.contains("win") ? "win32" : "linux";
    }
}
