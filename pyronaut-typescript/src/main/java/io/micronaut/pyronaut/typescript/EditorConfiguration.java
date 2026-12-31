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

import io.micronaut.pyronaut.config.model.ProjectJsonSchemaGenerator;
import io.micronaut.pyronaut.resolve.MicronautApplicationJsonSchemaBundler;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Generates {@code tsconfig.json} files and JSON schemas for editors and tests.
 */
final class EditorConfiguration {

    private EditorConfiguration() {
    }

    static void write(Project project, List<Path> runtimeClasspath) throws IOException {
        Path file = project.directory().resolve("tsconfig.json");
        Path generated = project.work("main").resolve("tsconfig.editor.json");
        String extended = "./" + project.directory().relativize(generated).toString().replace(File.separatorChar, '/');
        if (!Files.exists(file) && Files.isRegularFile(generated)) {
            JvmCommand.write(file, "{\n  \"extends\": " + Json.quote(extended) + "\n}\n");
        } else if (Files.isRegularFile(file) && Files.isRegularFile(generated) && !Files.readString(file).contains(generated.getFileName().toString())) {
            System.err.println("[micronaut] tsconfig.json does not extend " + extended
                + ": an editor finds the declarations of the Java API once it has \"extends\": \"" + extended + "\"");
        }
        Path tests = project.tests().resolve("tsconfig.json");
        Path testing = project.work("test").resolve("tsconfig.editor.json");
        if (Files.isDirectory(project.tests()) && Files.isRegularFile(testing)) {
            String configuration = testConfiguration(project.tests(), project.sources(), testing);
            writeTestConfiguration(tests, configuration, writtenLast(project, tests));
        }
        Path schema = project.state().resolve("schemas").resolve("package.schema.json");
        String described = new ProjectJsonSchemaGenerator().generate(TypeScriptProject.PACKAGE_JSON);
        if (!Files.isRegularFile(schema) || !Files.readString(schema).equals(described)) {
            JvmCommand.write(schema, described);
        }
        Path configuration = ConfigurationSchema.write(schema.getParent(), runtimeClasspath);
        List<Path> roots = new ArrayList<>(project.resourceRoots());
        roots.addAll(project.testResourceRoots());
        for (Path root : roots) {
            if (configuration != null) {
                for (Path named : ConfigurationSchema.name(root, configuration)) {
                    System.err.println("[micronaut] " + shown(project.directory(), named)
                        + " names the schema of its configuration now, for an editor");
                }
            } else {
                // no jar describes the configuration any more, and the schema that was written is gone
                Path removed = schema.getParent().resolve(MicronautApplicationJsonSchemaBundler.SCHEMA_FILE_NAME);
                for (Path unnamed : ConfigurationSchema.unname(root, removed)) {
                    System.err.println("[micronaut] " + shown(project.directory(), unnamed)
                        + " names no schema of its configuration now: no dependency describes it");
                }
            }
        }
    }

    /**
     * @param directory the directory of the project
     * @param file      a file
     * @return the file as it is said: relative to the project, or as it is where it cannot be, as on another drive
     */
    static String shown(Path directory, Path file) {
        try {
            return directory.relativize(file).toString();
        } catch (IllegalArgumentException e) {
            return file.toAbsolutePath().toString();
        }
    }

    static String testConfiguration(Path tests, Path sources, Path generated) {
        String application = relative(tests, sources);
        String extended = relative(tests, generated);
        String declarations = relative(tests, generated.resolveSibling(".micronaut").resolve("types"));
        // a directory may be named with a quote, a backslash or a control character, which JSON escapes
        return "{\n  \"extends\": " + Json.quote(extended) + ",\n  \"compilerOptions\": {\n    \"rootDirs\": [\".\", " + Json.quote(application)
            + "]\n  },\n  \"include\": [\".\", " + Json.quote(application) + ", " + Json.quote(declarations) + "]\n}\n";
    }

    /**
     * Writes the tsconfig.json of the tests where there is none, and again where it is still what was written last, as
     * where the sources of the application are elsewhere now. One that says anything else is the project's own.
     *
     * @param file          the tsconfig.json
     * @param configuration what it is to say
     * @param written       what was written last, which is kept beside the state of the project
     * @throws IOException if one of them cannot be read or written
     */
    static void writeTestConfiguration(Path file, String configuration, Path written) throws IOException {
        if (Files.exists(file)) {
            String there = Files.isRegularFile(file) ? configurationIn(file) : null;
            if (!configuration.equals(there)) {
                if (there == null || !Files.isRegularFile(written) || !there.equals(configurationIn(written))) {
                    return;
                }
                JvmCommand.write(file, configuration);
            }
        } else {
            JvmCommand.write(file, configuration);
        }
        if (!Files.isRegularFile(written) || !configuration.equals(configurationIn(written))) {
            JvmCommand.write(written, configuration);
        }
    }

    /**
     * @param project the project
     * @param file    a file this command writes
     * @return where what was written there last is kept: another file has another place, as the configuration of tests
     *     that are in another directory now, which may have one of their own
     */
    static Path writtenLast(Project project, Path file) {
        return project.state().resolve("editor").resolve(JvmCommand.digest(relative(project.directory(), file)).substring(0, 16) + ".json");
    }

    // What a configuration says, whichever way its lines end, as git may write them, and in whatever encoding it is
    private static String configurationIn(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    // A path as a configuration in a directory names it: relative to it, or whole where it cannot be, as on another drive
    private static String relative(Path from, Path to) {
        Path target = to.toAbsolutePath().normalize();
        Path relative;
        try {
            relative = from.toAbsolutePath().normalize().relativize(target);
        } catch (IllegalArgumentException _) {
            return target.toString().replace(File.separatorChar, '/');
        }
        String path = relative.toString().replace(File.separatorChar, '/');
        return path.startsWith(".") ? path : "./" + path;
    }
}
