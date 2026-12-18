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

import io.micronaut.json.tree.JsonNode;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.FieldSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.ValueType;
import io.micronaut.pyronaut.config.model.ProjectFile;
import io.micronaut.pyronaut.config.model.ProjectJsonSchemaGenerator;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.ProjectModelReader;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What Python brings to the project model, beside a language of the test that brings a file of its own.
 */
class PythonProjectTest {

    private static final FieldSpec SCRIPTS = new FieldSpec(
        "tool.pyronaut.sources.scripts", ValueType.STRING, "Scripts directory.", "scripts", List.of(), List.of());

    // a file that is read strictly and names Python's beside it
    private static final ProjectFile FILE = ProjectFile.named("project.json")
        .project("")
        .settings("app", ProjectFile.Keys.CAMEL)
        .strict()
        .fields(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA, SCRIPTS)
        .language(values -> new Scripts(values.string(SCRIPTS)))
        .beside(PythonProject.PYPROJECT)
        .build();

    private record Scripts(String sources) {
    }

    @Test
    void thePythonSettingsStandWhereTheyDid() {
        List<FieldSpec> fields = PythonProject.PYPROJECT.fields();
        assertEquals(fields.indexOf(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA) - 2, fields.indexOf(PythonProject.PYRONAUT_SOURCES_PYTHON));
        assertEquals(fields.indexOf(ProjectConfigSpec.PYRONAUT_TEST_MODE) + 1, fields.indexOf(PythonProject.PYRONAUT_TEST_ENGINE));
        assertEquals(2, fields.indexOf(ProjectConfigSpec.PROJECT_DYNAMIC));
        assertEquals(PythonProject.PYPROJECT.fields(), PythonProject.PROJECT_TOML.fields());
        assertEquals("pyproject.toml", PythonProject.PYPROJECT.name());
        assertEquals(List.of("tool.pyronaut.sources.python-test", "tool.pyronaut.sources.pythonTest"),
            PythonProject.PYPROJECT.paths(PythonProject.PYRONAUT_SOURCES_PYTHON_TEST));
        // a Python project is packaged in the formats every language has and as a wheel, which no other is
        assertEquals(List.of("fat-jar", "wheel-jvm", "wheel-native", "wheel-crema", "docker-jvm", "docker-native", "docker-crema"),
            PythonProject.PYPROJECT.values(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT));
        assertEquals(List.of(ProjectModel.PackagingFormat.FAT_JAR, PythonProject.WHEEL_JVM, PythonProject.WHEEL_NATIVE, PythonProject.WHEEL_CREMA,
            ProjectModel.PackagingFormat.DOCKER_JVM, ProjectModel.PackagingFormat.DOCKER_NATIVE, ProjectModel.PackagingFormat.DOCKER_CREMA), PythonProject.PYPROJECT.formats());
        assertEquals("wheel-jvm", PythonProject.PYPROJECT.defaultValue(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT));
        assertEquals(PythonProject.PYPROJECT.formats(), PythonProject.PROJECT_TOML.formats());
        assertFalse(ProjectModel.PackagingFormat.SHARED.stream().anyMatch(format -> format.value().startsWith("wheel")));
    }

    @Test
    void aPyprojectHasNoSettingOfAnotherLanguageAndKeepsWhatItDoesNotKnow() {
        ProjectModel model = PythonProject.reader().readTree(JsonNode.from(Map.of("tool", Map.of("pyronaut", Map.of(
            "sources", Map.of("scripts", "lib", "python", "app"),
            "not-a-setting", true
        )))));

        assertEquals("app", PythonSettings.of(model).sources());
        assertEquals("config", model.settings().sources().resources());
        assertEquals(PythonProject.WHEEL_JVM, model.settings().packaging().format());
        assertFalse(PythonProject.PYPROJECT.has(SCRIPTS));
        assertThrows(IllegalStateException.class, () -> model.settings().language(Scripts.class));
        assertEquals("Invalid type for 'tool.pyronaut.dependencies.development-runtime': expected array",
            assertThrows(ProjectModelException.class, () -> PythonProject.reader().readTree(JsonNode.from(
                Map.of("tool", Map.of("pyronaut", Map.of("dependencies", Map.of("development-runtime", "x"))))))).getMessage());
    }

    @Test
    void theFileOfAnotherLanguageHasNoSettingOfPython() {
        ProjectModelReader reader = new ProjectModelReader(FILE);
        assertFalse(FILE.has(PythonProject.PYRONAUT_PROCESSOR_MODE));
        assertFalse(FILE.has(ProjectConfigSpec.BUILD_SYSTEM_REQUIRES));
        assertEquals(List.of(), FILE.paths(PythonProject.PYRONAUT_SOURCES_PYTHON_TEST));
        // where Python's file is named beside it, a key of Python is told to be one
        assertEquals("Unknown setting 'app.processor': it is a setting of the projects of another language",
            assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of("app", Map.of("processor", Map.of("mode", "jvm")))))).getMessage());
        assertEquals("Unknown setting 'app.sources.pythonTest': it is a setting of the projects of another language",
            assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of("app", Map.of("sources", Map.of("pythonTest", "tests")))))).getMessage());

        ProjectModel scripts = reader.readTree(JsonNode.from(Map.of("app", Map.of())));
        assertThrows(IllegalStateException.class, () -> PythonSettings.of(scripts));
        String schema = new ProjectJsonSchemaGenerator().generate(FILE);
        for (String absent : List.of("\"pythonTest\"", "\"ideStubs\"", "\"processor\"", "\"build-system\"", "pytest")) {
            assertFalse(schema.contains(absent), absent);
        }
        assertFalse(PyprojectSchema.generate(new ProjectJsonSchemaGenerator()).contains("scripts"));
    }

    @Test
    void aModelThatWasMadeHasPythonSettingsThatAreAllNull() {
        ProjectModel made = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(), null, null, null, null, null, null, null, null, null, null, false, null));
        assertNull(PythonSettings.of(made).processor());
        assertNull(PythonSettings.of(made).sources());
        assertTrue(PythonSettings.DEFAULT.ideStubs().enabled());
    }

    @Test
    void invalidIdeStubsChoiceAndInvalidManageDependenciesAreRejected() {
        assertThrows(ProjectModelException.class, () -> PythonProject.reader().readTree(JsonNode.from(Map.of(
            "tool", Map.of("pyronaut", Map.of("ide-stubs", Map.of("ide", "eclipse")))))));
        assertThrows(ProjectModelException.class, () -> PythonProject.reader().readTree(JsonNode.from(Map.of(
            "tool", Map.of("pyronaut", Map.of("python", Map.of("manage-dependencies", "yes")))))));
    }
}
