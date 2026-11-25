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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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
    // a name something is imported by: from "name", import "name" and import("name")
    private static final Pattern IMPORTED = Pattern.compile("(?:\\bfrom\\s*|\\bimport\\s*\\(?\\s*)([\"'])([^\"'\\n]+)\\1");
    private static final Pattern SOURCE = Pattern.compile(".*\\.[cm]?[jt]sx?");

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
        if (!packageJson.containsKey(FIELD)) {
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
            root.resolve(typescript.sources()), root.resolve(typescript.testSources()), model);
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

    /**
     * The npm packages the tests need when they run: those the application needs, and of the development
     * dependencies the ones a source or a test file imports. The other development dependencies are tools, the
     * compiler and this command among them, which nothing loads into the application.
     *
     * @return the names of the packages, those of the application first
     * @throws IOException if a source cannot be read
     */
    List<String> testPackages() throws IOException {
        Set<String> packages = new LinkedHashSet<>(npmDependencies);
        Set<String> imported = new LinkedHashSet<>();
        for (Path root : new LinkedHashSet<>(List.of(sources, tests))) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(Files::isRegularFile).filter(file -> SOURCE.matcher(file.getFileName().toString()).matches()).toList()) {
                    Matcher matcher = IMPORTED.matcher(Files.readString(file));
                    while (matcher.find()) {
                        String name = packageOf(matcher.group(2));
                        if (name != null) {
                            imported.add(name);
                        }
                    }
                }
            }
        }
        for (String name : npmDevelopment) {
            if (imported.contains(name)) {
                packages.add(name);
            }
        }
        return List.copyOf(packages);
    }

    // The package a name is imported from, where it is one: not a file of the project, and not a module of the run time
    private static String packageOf(String imported) {
        if (imported.startsWith(".") || imported.startsWith("/") || imported.contains(":")) {
            return null;
        }
        String[] parts = imported.split("/");
        if (imported.startsWith("@")) {
            return parts.length < 2 ? null : parts[0] + "/" + parts[1];
        }
        return parts[0];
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
        return directory.resolve(model.settings().sources().resources());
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
     * @return the tsc executable of the typescript package the project has installed
     */
    Path tsc() {
        String configured = System.getenv("MICRONAUT_TYPESCRIPT_TSC");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String platform = os.contains("mac") ? "darwin" : os.contains("win") ? "win32" : "linux";
        String arch = System.getProperty("os.arch", "");
        String cpu = arch.equals("aarch64") || arch.equals("arm64") ? "arm64" : "x64";
        Path executable = nodeModules().resolve("@typescript").resolve("typescript-" + platform + "-" + cpu).resolve("lib").resolve(platform.equals("win32") ? "tsc.exe" : "tsc");
        if (!Files.isRegularFile(executable)) {
            throw new IllegalStateException("The TypeScript compiler is not installed: " + executable + " is missing. Run `npm install`; the project needs the typescript package among its devDependencies.");
        }
        return executable;
    }
}
