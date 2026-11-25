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
package io.micronaut.pyronaut.config.model;

import io.micronaut.json.tree.JsonNode;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.FieldSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.ValueType;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.config.model.python.PythonSettings;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A language brings the file its projects are described in and the settings they have beside those every project
 * has: here a language of the test, which this module knows nothing of.
 */
class ProjectFileTest {

    private static final FieldSpec SCRIPTS = new FieldSpec(
        "tool.pyronaut.sources.scripts", ValueType.STRING, "Scripts directory.", "scripts", List.of(), List.of());
    private static final FieldSpec DIALECT = new FieldSpec(
        "tool.pyronaut.scripts.dialect", ValueType.STRING, "Dialect of the scripts.", "plain", List.of("plain", "strict"), List.of());

    // described in a project.json that has the name itself and the settings under "app", in camel case
    private static final ProjectFile FILE = ProjectFile.named("project.json")
        .project("")
        .settings("app", ProjectFile.Keys.CAMEL)
        .strict()
        .fields(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA, SCRIPTS)
        .fields(null, DIALECT)
        .defaults(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "fat-jar")
        .accepts(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "fat-jar", "docker-jvm")
        .language(values -> new Scripts(values.string(SCRIPTS), values.choice(DIALECT)))
        .beside(PythonProject.PYPROJECT)
        .build();

    private final ProjectModelReader reader = new ProjectModelReader(FILE);

    private record Scripts(String sources, String dialect) {
    }

    @Test
    void aLanguageReadsItsSettingsIntoAnObjectOfItsOwn() {
        ProjectModel model = reader.readTree(JsonNode.from(Map.of(
            "name", "shop",
            "app", Map.of(
                "sources", Map.of("scripts", "lib", "javaTest", "java-tests"),
                "scripts", Map.of("dialect", "strict"),
                "dependencies", Map.of("developmentRuntime", List.of("io.micronaut:micronaut-management"))
            )
        )));

        assertEquals("shop", model.project().name());
        assertEquals(new Scripts("lib", "strict"), model.settings().language(Scripts.class));
        assertEquals("java-tests", model.settings().sources().javaTest());
        assertEquals(List.of("io.micronaut:micronaut-management"), model.settings().dependencies().developmentRuntime());
        // and what the file leaves out is the default the language specified
        ProjectModel.Settings empty = reader.readTree(JsonNode.from(Map.of("app", Map.of()))).settings();
        assertEquals(new Scripts("scripts", "plain"), empty.language(Scripts.class));
        assertEquals(ProjectModel.PackagingFormat.FAT_JAR, empty.packaging().format());
    }

    @Test
    void theSettingsOfALanguageStandWhereItPlacedThem() {
        List<FieldSpec> fields = FILE.fields();
        assertEquals(fields.indexOf(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA) - 1, fields.indexOf(SCRIPTS));
        assertEquals(fields.size() - 1, fields.indexOf(DIALECT));
        assertEquals(ProjectConfigSpec.FIELDS.size() + 2, fields.size());
        List<FieldSpec> python = PythonProject.PYPROJECT.fields();
        assertEquals(python.indexOf(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA) - 2, python.indexOf(PythonProject.PYRONAUT_SOURCES_PYTHON));
        // only before a setting every project has
        assertThrows(IllegalArgumentException.class, () -> ProjectFile.named("x.json").fields(SCRIPTS, DIALECT).build());
    }

    @Test
    void aFileHasNoSettingOfAnotherLanguage() {
        assertTrue(FILE.has(SCRIPTS));
        assertFalse(FILE.has(PythonProject.PYRONAUT_PROCESSOR_MODE));
        assertFalse(PythonProject.PYPROJECT.has(SCRIPTS));
        assertEquals(List.of(), FILE.paths(PythonProject.PYRONAUT_SOURCES_PYTHON_TEST));
        assertEquals(List.of("app.sources.scripts"), FILE.paths(SCRIPTS));
        assertEquals("Unknown setting 'app.processor': it is a setting of the projects of another language",
            refused(Map.of("processor", Map.of("mode", "jvm"))));
        assertEquals("Unknown setting 'app.sources.pythonTest': it is a setting of the projects of another language",
            refused(Map.of("sources", Map.of("pythonTest", "tests"))));
        assertEquals("Unknown setting 'app.scripts.dialekt'",
            refused(Map.of("scripts", Map.of("dialekt", "plain"))));

        ProjectModel pyproject = new ProjectModelReader().readTree(JsonNode.from(Map.of("tool", Map.of("pyronaut", Map.of(
            "sources", Map.of("scripts", "lib", "python", "app")
        )))));
        assertEquals("app", PythonSettings.of(pyproject).sources());
        assertThrows(IllegalStateException.class, () -> pyproject.settings().language(Scripts.class));
        ProjectModel scripts = reader.readTree(JsonNode.from(Map.of("app", Map.of())));
        assertThrows(IllegalStateException.class, () -> PythonSettings.of(scripts));
        // a model that was made has the settings of no language
        ProjectModel made = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(), null, null, null, null, null, null, null, null, null, null, false, null));
        assertNull(made.settings().language());
        assertNull(PythonSettings.of(made).processor());
    }

    @Test
    void aSettingIsLimitedToWhatTheLanguageCanHave() {
        assertEquals("Invalid value for 'app.packaging.format': expected one of [fat-jar, docker-jvm]",
            refused(Map.of("packaging", Map.of("format", "wheel-jvm"))));
        assertEquals("Invalid value for 'app.scripts.dialect': expected one of [plain, strict]",
            refused(Map.of("scripts", Map.of("dialect", "loose"))));
        assertEquals(ProjectModel.PackagingFormat.DOCKER_JVM,
            reader.readTree(JsonNode.from(Map.of("app", Map.of("packaging", Map.of("format", "docker-jvm"))))).settings().packaging().format());
        assertEquals(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT.enumValues(), PythonProject.PYPROJECT.values(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT));
        // only to values the setting has
        assertThrows(IllegalArgumentException.class, () -> ProjectFile.named("x.json").accepts(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "zip"));
    }

    @Test
    void theSchemaOfAFileHasTheSettingsOfItsLanguageAlone() {
        String schema = new ProjectJsonSchemaGenerator().generate(FILE);

        assertTrue(schema.contains("\"app\""));
        assertTrue(schema.contains("\"dialect\""));
        assertTrue(schema.contains("\"enum\": [\"plain\", \"strict\"]"));
        assertTrue(schema.contains("\"enum\": [\"fat-jar\", \"docker-jvm\"]"));
        assertTrue(schema.contains("\"developmentRuntime\""));
        for (String absent : List.of("\"tool\"", "\"pyronaut\"", "\"pythonTest\"", "\"ideStubs\"", "\"processor\"", "\"build-system\"", "\"dynamic\"", "wheel", "pytest")) {
            assertFalse(schema.contains(absent), absent);
        }
        // and the schema of a pyproject.toml has nothing of it
        assertFalse(new ProjectJsonSchemaGenerator().generate().contains("dialect"));
    }

    private String refused(Map<String, Object> settings) {
        return assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of("name", "shop", "app", settings)))).getMessage();
    }
}
