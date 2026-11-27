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
import io.micronaut.pyronaut.config.model.ProjectModel;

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
     * The format of a library: a jar of the classes of the project and nothing it depends on, for the applications
     * that depend on the package.
     */
    static final ProjectModel.PackagingFormat LIBRARY = new ProjectModel.PackagingFormat("library", "jvm");

    /**
     * The {@code package.json} of a TypeScript project: the name and the version are the package's, and the settings
     * are its {@code "micronaut"} field, in the camel case the rest of the file is written in. A key the tool does
     * not know is refused there, since nothing else reads the field. The project is packaged as the command builds
     * it, into a jar that has what it runs with.
     *
     * <p>The file has the settings the command reads and no other: what the shared model has for a build of images
     * or of a native executable, for the toolchain, for validation, for the modes of the tests and of development
     * is left out until the command does something with it, and is refused where a file gives it. Test resources
     * are off unless a project turns them on: the command then starts their server for development mode and for
     * the tests, which have their client, and the jar it builds has not. The JDK is not one a project names the
     * download of: see the command.</p>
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
        .formats(ProjectModel.PackagingFormat.DOCKER_JVM, LIBRARY)
        .defaults(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "fat-jar")
        .accepts(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "fat-jar", "library")
        .without("tool.pyronaut.toolchain", "tool.pyronaut.validation", "tool.pyronaut.build",
            "tool.pyronaut.test", "tool.pyronaut.run", "tool.pyronaut.dev", "tool.pyronaut.sources.java", "tool.pyronaut.sources.java-test",
            // the settings of test resources that the command does not read: it starts a server of its own for the
            // project, with the JDK of the project, and keeps its log with its settings
            "tool.pyronaut.test-resources.shared-server", "tool.pyronaut.test-resources.shared-server-namespace",
            "tool.pyronaut.test-resources.logs-dir", "tool.pyronaut.test-resources.debug-server", "tool.pyronaut.test-resources.java-executable",
            "tool.pyronaut.test-resources.startup-optimization", "tool.pyronaut.test-resources.leyden-jvm-args")
        .defaults(ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_ENABLED, Boolean.FALSE)
        .language(values -> new Settings(values.string(SOURCES), values.string(TEST_SOURCES)))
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
