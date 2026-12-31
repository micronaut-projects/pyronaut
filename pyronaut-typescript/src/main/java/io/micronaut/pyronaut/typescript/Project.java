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
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.ProjectModelReader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A TypeScript project: its {@code package.json}, and where its sources and outputs are.
 *
 * <p>What a Python project says in the {@code [tool.pyronaut]} tables of its {@code pyproject.toml}, a TypeScript
 * project says in the {@code "micronaut"} field of its {@code package.json}: the settings every project has and those of
 * TypeScript, written as JSON is, in camel case, and none of those of Python. The reader of the project model reads the file as the kind it is, so everything that takes that
 * model serves both, and an error names a setting as the {@code package.json} has it.</p>
 *
 * @param directory       the directory of the project
 * @param name            the name of the package
 * @param version         the version of the package
 * @param npmDependencies the names of the npm packages the application needs when it runs
 * @param npmDevelopment  the names of the npm packages it needs to be built and tested
 * @param sources         the directory of the TypeScript sources of the application
 * @param tests           the directory of the test files
 * @param model           the settings of the project
 */
record Project(Path directory, String name, String version, List<String> npmDependencies, List<String> npmDevelopment, Path sources, Path tests, ProjectModel model) {

    static final String FILE_NAME = "package.json";
    static final String FIELD = "micronaut";
    static final String MAIN_CLASS = "io.micronaut.context.typescript.TypeScriptApplication";
    // what the tool keeps of a project, beside node_modules as npm keeps what it installs
    private static final String STATE = ".micronaut";

    /**
     * @param directory the directory of a project
     * @return the project
     * @throws IOException if its package.json cannot be read
     */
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
        if (!(packageJson.get(FIELD) instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(file + " has no \"" + FIELD + "\" field: it names the Micronaut platform and the Java dependencies of the project");
        }
        ProjectModel model;
        try {
            model = new ProjectModelReader(TypeScriptProject.PACKAGE_JSON).readTree(JsonNode.from(packageJson));
        } catch (ProjectModelException e) {
            throw new IllegalArgumentException(file + ": " + e.getMessage(), e);
        }
        TypeScriptProject.Settings typescript = model.settings().language(TypeScriptProject.Settings.class);
        return new Project(root, text(packageJson.get("name"), root.getFileName().toString()), text(packageJson.get("version"), "0.0.0"),
            names(packageJson.get("dependencies")), names(packageJson.get("devDependencies")),
            root.resolve(text(typescript.sources(), "src")), root.resolve(text(typescript.testSources(), "test")), model);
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
        return directory.resolve(text(model.settings().sources().resources(), "resources"));
    }

    /**
     * @return the directory of the resources of the tests, which the tests find before those of the application
     */
    Path testResources() {
        return directory.resolve(text(model.settings().sources().testResources(), "test-resources"));
    }

    /**
     * @return the directories of resources of the application that exist: its own, and those the project adds
     */
    List<Path> resourceRoots() {
        return roots(resources(), model.settings().sources().additionalResources());
    }

    /**
     * @return the directories of resources of the tests that exist
     */
    List<Path> testResourceRoots() {
        return roots(testResources(), model.settings().sources().additionalTestResources());
    }

    // a blank directory of the project is its default one, as resources() and testResources() read it, and a blank
    // one it adds is none: it would put the whole of the project on the class path
    private List<Path> roots(Path first, List<String> others) {
        List<Path> roots = new ArrayList<>();
        List<Path> named = new ArrayList<>();
        named.add(first);
        if (others != null) {
            others.stream().filter(name -> name != null && !name.isBlank()).forEach(name -> named.add(directory.resolve(name)));
        }
        for (Path name : named) {
            Path root = name.normalize();
            if (Files.isDirectory(root) && !roots.contains(root)) {
                roots.add(root);
            }
        }
        return roots;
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
