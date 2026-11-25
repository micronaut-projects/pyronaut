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

import io.micronaut.pyronaut.config.model.ProjectConfigSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.FieldSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.ValueType;
import io.micronaut.pyronaut.config.model.ProjectFile;
import io.micronaut.pyronaut.config.model.python.PythonProject;

import java.util.List;

/**
 * What TypeScript brings to the project model: the {@code package.json} a TypeScript project is described in, and
 * the settings such a project has beside those every project has.
 */
final class TypeScriptProject {

    static final FieldSpec SOURCES = new FieldSpec(
        "tool.pyronaut.sources.typescript", ValueType.STRING, "TypeScript application sources directory.", "src", List.of(), List.of());

    static final FieldSpec TEST_SOURCES = new FieldSpec(
        "tool.pyronaut.sources.typescript-test", ValueType.STRING, "TypeScript test sources directory.", "test", List.of(), List.of());

    /**
     * The {@code package.json} of a TypeScript project: the name and the version are the package's, and the settings
     * are its {@code "micronaut"} field, in the camel case the rest of the file is written in. A key the tool does
     * not know is refused there, since nothing else reads the field. The project is packaged as the command builds
     * it, into a jar that has what it runs with.
     */
    static final ProjectFile PACKAGE_JSON = ProjectFile.named("package.json")
        .project("")
        .settings("micronaut", ProjectFile.Keys.CAMEL)
        .strict()
        .fields(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA, SOURCES, TEST_SOURCES)
        .shorthand(ProjectConfigSpec.PYRONAUT_CORE_VERSION)
        .shorthand(ProjectConfigSpec.PYRONAUT_PLATFORM_VERSION)
        .defaults(ProjectConfigSpec.PYRONAUT_SOURCES_RESOURCES, "resources")
        .defaults(ProjectConfigSpec.PYRONAUT_SOURCES_TEST_RESOURCES, "test-resources")
        .defaults(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "fat-jar")
        .accepts(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "fat-jar")
        .language(values -> new Settings(values.string(SOURCES), values.string(TEST_SOURCES)))
        // a key copied from the documentation of Pyronaut is told to be a setting of Python
        .beside(PythonProject.PYPROJECT)
        .build();

    private TypeScriptProject() {
    }

    /**
     * The settings of a project that are of TypeScript.
     *
     * @param sources     the directory of the TypeScript sources of the application
     * @param testSources the directory of the test files
     */
    record Settings(String sources, String testSources) {
    }
}
