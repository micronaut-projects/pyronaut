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
package io.micronaut.pyronaut.config.model.python;

import io.micronaut.pyronaut.config.model.ProjectJsonSchemaGenerator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The JSON schemas of the files a Python project is described in, which an editor completes and checks them by.
 */
public final class PyprojectSchema {

    /**
     * What the file of the schema of a {@code pyproject.toml} is called.
     */
    public static final String FILE_NAME = "pyronaut-pyproject.schema.json";

    /**
     * What the file of the schema of a {@code project.toml} is called.
     */
    public static final String PROJECT_FILE_NAME = "pyronaut-project.schema.json";

    private PyprojectSchema() {
    }

    /**
     * The schema of a {@code pyproject.toml}.
     *
     * @param generator what generates the schema of a project file
     * @return the schema
     */
    public static String generate(ProjectJsonSchemaGenerator generator) {
        return generator.generate(PythonProject.PYPROJECT, "Pyronaut pyproject.toml schema", "Schema for Pyronaut configuration under [tool.pyronaut] in pyproject.toml.");
    }

    /**
     * The schema of the {@code project.toml} of a Java project that has Python sources.
     *
     * @param generator what generates the schema of a project file
     * @return the schema
     */
    public static String generateProject(ProjectJsonSchemaGenerator generator) {
        return generator.generate(PythonProject.PROJECT_TOML, "Pyronaut project.toml schema", "Schema for Pyronaut configuration under [tool.pyronaut] in project.toml.");
    }

    /**
     * Writes the schema of a {@code pyproject.toml}.
     *
     * @param generator what generates the schema of a project file
     * @param schemaFile the file to write
     * @return the file
     * @throws IOException if the file cannot be written
     */
    public static Path write(ProjectJsonSchemaGenerator generator, Path schemaFile) throws IOException {
        Files.createDirectories(schemaFile.getParent());
        Files.writeString(schemaFile, generate(generator), StandardCharsets.UTF_8);
        return schemaFile;
    }

    /**
     * Writes the schema of a {@code project.toml}.
     *
     * @param generator what generates the schema of a project file
     * @param schemaFile the file to write
     * @return the file
     * @throws IOException if the file cannot be written
     */
    public static Path writeProject(ProjectJsonSchemaGenerator generator, Path schemaFile) throws IOException {
        Files.createDirectories(schemaFile.getParent());
        Files.writeString(schemaFile, generateProject(generator), StandardCharsets.UTF_8);
        return schemaFile;
    }
}
