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
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.SectionSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.ValueType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A language brings the file its projects are described in and the settings they have beside those every project
 * has: here two languages of the test, since this module knows none.
 */
class ProjectFileTest {

    private static final FieldSpec SCRIPTS = new FieldSpec(
        "tool.pyronaut.sources.scripts", ValueType.STRING, "Scripts directory.", "scripts", List.of(), List.of());
    private static final FieldSpec DIALECT = new FieldSpec(
        "tool.pyronaut.scripts.dialect", ValueType.STRING, "Dialect of the scripts.", "plain", List.of("plain", "strict"), List.of());

    private static final FieldSpec MACROS = new FieldSpec(
        "tool.pyronaut.sources.macros", ValueType.STRING, "Macros directory.", "macros", List.of(), List.of("tool.pyronaut.sources.macroDir"));
    private static final FieldSpec EXPANDER_EAGER = new FieldSpec(
        "tool.pyronaut.expander.eager", ValueType.BOOLEAN, "Whether macros are expanded eagerly.", false, List.of(), List.of());

    // a language whose projects are described in a macros.toml that is laid out as the specification is
    private static final ProjectFile MACROS_TOML = ProjectFile.named("macros.toml")
        .fields(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA, MACROS)
        .fields(ProjectConfigSpec.PYRONAUT_TEST_MODE, EXPANDER_EAGER)
        .sections("tool.pyronaut.test", new SectionSpec("tool.pyronaut.expander", List.of(), true))
        .language(values -> new Macros(values.string(MACROS), values.bool(EXPANDER_EAGER)))
        .build();

    // and one whose projects are described in a project.json that has the name itself and the settings under
    // "app", in camel case
    private static final ProjectFile FILE = ProjectFile.named("project.json")
        .project("")
        .settings("app", ProjectFile.Keys.CAMEL)
        .strict()
        .fields(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA, SCRIPTS)
        .fields(null, DIALECT)
        .defaults(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "fat-jar")
        .accepts(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "fat-jar", "docker-jvm")
        .language(values -> new Scripts(values.string(SCRIPTS), values.choice(DIALECT)))
        .beside(MACROS_TOML)
        .build();

    private final ProjectModelReader reader = new ProjectModelReader(FILE);

    @TempDir
    Path directory;

    private record Scripts(String sources, String dialect) {
    }

    private record Macros(String sources, Boolean eager) {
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
    void aProjectThatIsNoObjectIsRefusedAsAFileAndAsATree() throws IOException {
        Path file = directory.resolve("project.json");
        Files.writeString(file, "[]");
        ProjectModelException ofFile = assertThrows(ProjectModelException.class, () -> reader.readFile(file));
        assertEquals("Invalid JSON in " + file + ": expected object root", ofFile.getMessage());

        ProjectModelException ofTree = assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(List.of())));
        assertEquals("Invalid project.json: expected object root", ofTree.getMessage());
    }

    @Test
    void aFileWrittenInTomlIsReadByTheNameItsKindHas() throws IOException {
        Path file = directory.resolve("macros.toml");
        Files.writeString(file, """
            [project]
            name = "demo"

            [tool.pyronaut.sources]
            macroDir = "m"

            [tool.pyronaut.expander]
            eager = true

            [tool.pyronaut.not-a-setting]
            kept = true
            """);
        ProjectModelReader macros = new ProjectModelReader(MACROS_TOML);

        ProjectModel model = macros.readProjectDirectory(directory);
        assertEquals("demo", model.project().name());
        // an older spelling is read where the file is not strict, and a key that is no setting is passed over
        assertEquals(new Macros("m", true), model.settings().language(Macros.class));
        assertEquals(model, macros.readFile(file));

        Path other = directory.resolve("other.toml");
        Files.writeString(other, "");
        assertEquals("Invalid config filename 'other.toml'. Expected 'macros.toml'",
            assertThrows(ProjectModelException.class, () -> macros.readFile(other)).getMessage());
        assertTrue(assertThrows(ProjectModelException.class, () -> macros.readProjectDirectory(directory.resolve("none"))).getMessage()
            .startsWith("Missing required file 'macros.toml' at: "));
    }

    @Test
    void theSettingsOfALanguageStandWhereItPlacedThem() {
        List<FieldSpec> fields = FILE.fields();
        assertEquals(fields.indexOf(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA) - 1, fields.indexOf(SCRIPTS));
        assertEquals(fields.size() - 1, fields.indexOf(DIALECT));
        assertEquals(ProjectConfigSpec.FIELDS.size() + 2, fields.size());
        List<SectionSpec> sections = MACROS_TOML.sections();
        assertEquals("tool.pyronaut.expander", sections.get(sections.indexOf(ProjectConfigSpec.STRICT_SECTIONS.stream()
            .filter(section -> section.canonicalPath().equals("tool.pyronaut.test")).findFirst().orElseThrow()) - 1).canonicalPath());
        // only before a setting every project has
        assertThrows(IllegalArgumentException.class, () -> ProjectFile.named("x.json").fields(SCRIPTS, DIALECT).build());
    }

    @Test
    void aFileHasNoSettingOfAnotherLanguage() {
        assertTrue(FILE.has(SCRIPTS));
        assertFalse(FILE.has(MACROS));
        assertFalse(MACROS_TOML.has(SCRIPTS));
        assertEquals(List.of(), FILE.paths(MACROS));
        assertEquals(List.of("app.sources.scripts"), FILE.paths(SCRIPTS));
        assertEquals(List.of("tool.pyronaut.sources.macros", "tool.pyronaut.sources.macroDir"), MACROS_TOML.paths(MACROS));
        // the file named beside this one is where a key that is unknown here is looked for
        assertEquals("Unknown setting 'app.expander': it is a setting of the projects of another language",
            refused(Map.of("expander", Map.of("eager", true))));
        assertEquals("Unknown setting 'app.sources.macros': it is a setting of the projects of another language",
            refused(Map.of("sources", Map.of("macros", "m"))));
        assertEquals("Unknown setting 'app.scripts.dialekt'",
            refused(Map.of("scripts", Map.of("dialekt", "plain"))));

        ProjectModel macros = new ProjectModelReader(MACROS_TOML).readTree(JsonNode.from(Map.of("tool", Map.of("pyronaut", Map.of(
            "sources", Map.of("scripts", "lib", "macros", "m")
        )))));
        assertEquals(new Macros("m", false), macros.settings().language(Macros.class));
        assertThrows(IllegalStateException.class, () -> macros.settings().language(Scripts.class));
        // a model that was made has the settings of no language
        ProjectModel made = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of(), null, null, null, null, null, null, null, null, null, null, false, null));
        assertNull(made.settings().language());
        assertThrows(IllegalStateException.class, () -> made.settings().language(Scripts.class));
    }

    @Test
    void aSettingIsLimitedToWhatTheLanguageCanHave() {
        assertEquals("Invalid value for 'app.packaging.format': expected one of [fat-jar, docker-jvm]",
            refused(Map.of("packaging", Map.of("format", "wheel-jvm"))));
        assertEquals("Invalid value for 'app.scripts.dialect': expected one of [plain, strict]",
            refused(Map.of("scripts", Map.of("dialect", "loose"))));
        assertEquals(ProjectModel.PackagingFormat.DOCKER_JVM,
            reader.readTree(JsonNode.from(Map.of("app", Map.of("packaging", Map.of("format", "docker-jvm"))))).settings().packaging().format());
        assertEquals(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT.enumValues(), MACROS_TOML.values(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT));
        // only to values the setting has
        assertThrows(IllegalArgumentException.class, () -> ProjectFile.named("x.json").accepts(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, "zip"));
    }

    @Test
    void theSchemaOfAFileHasTheSettingsOfItsLanguageAlone() {
        ProjectJsonSchemaGenerator generator = new ProjectJsonSchemaGenerator();
        String schema = generator.generate(FILE);

        assertTrue(schema.contains("\"app\""));
        assertTrue(schema.contains("\"dialect\""));
        assertTrue(schema.contains("\"enum\": [\"plain\", \"strict\", null]"));
        assertTrue(schema.contains("\"enum\": [\"fat-jar\", \"docker-jvm\", null]"));
        assertTrue(schema.contains("\"developmentRuntime\""));
        for (String absent : List.of("\"tool\"", "\"pyronaut\"", "\"macros\"", "\"expander\"", "\"build-system\"", "\"dynamic\"", "wheel", "Deprecated alias")) {
            assertFalse(schema.contains(absent), absent);
        }
        // and the schema of the other file has nothing of this one, under the title it is given
        String macros = generator.generate(MACROS_TOML, "Macros", "The settings of a macro project.");
        assertTrue(macros.contains("\"title\": \"Macros\""));
        assertTrue(macros.contains("\"expander\""));
        assertTrue(macros.contains("Deprecated alias for 'macros'"));
        assertFalse(macros.contains("dialect"));
        assertFalse(schema.contains("x-taplo"));
    }

    @Test
    void readsJsonProjectFileDirectlyAndTreatsJsonNullsAsDefaults() throws IOException {
        Path file = directory.resolve("project.json");
        Files.writeString(file, """
            {
              "name": "shop",
              "version": null,
              "app": {
                "sources": { "scripts": null },
                "dev": { "reload": "restart", "restartExcludes": ["dist"] },
                "toolchain": { "aotCache": true }
              }
            }
            """);
        ProjectModel model = reader.readProjectDirectory(directory);
        assertEquals("shop", model.project().name());
        assertNull(model.project().version());
        assertEquals("scripts", model.settings().language(Scripts.class).sources());
        assertEquals(List.of(), model.settings().dependencies().runtime());
    }

    @Test
    void validatesAllSpecFieldsAndArtifactExclusionsAliases() {
        assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of(
            "app", Map.of("toolchain", Map.of("aotCache", "not-a-boolean"))))));
        assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of(
            "app", Map.of("dev", Map.of("restartExcludes", "not-an-array"))))));
        assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of(
            "app", Map.of("dev", Map.of("reload", "invalid"))))));
        assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of(
            "app", Map.of("controlPanel", "not-an-object")))));

        ProjectFile aliased = ProjectFile.named("aliased.toml").build();
        ProjectModel model = new ProjectModelReader(aliased).readTree(JsonNode.from(Map.of(
            "tool", Map.of("pyronaut", Map.of("dependencies", Map.of(
                "artifactExclusions", Map.of("com.example:lib", List.of("org.bad:dep"))))))));
        assertEquals(List.of("org.bad:dep"),
            model.settings().dependencies().artifactExclusions().get("com.example:lib"));
    }

    @Test
    void schemaGeneratorEscapesControlCharactersAndPreservesArtifactExclusionsSchema() {
        FieldSpec withControl = new FieldSpec(
            "tool.pyronaut.control-char", ValueType.STRING, "Desc\u0007bell", null, List.of(), List.of());
        ProjectFile file = ProjectFile.named("project.json")
            .project("")
            .settings("app", ProjectFile.Keys.CAMEL)
            .strict()
            .fields(null, withControl)
            .build();
        String schema = new ProjectJsonSchemaGenerator().generate(file);
        assertTrue(schema.contains("\\u0007"));
        int exclusionsIdx = schema.indexOf("\"artifactExclusions\"");
        assertTrue(exclusionsIdx > 0);
        String exclusionsSection = schema.substring(exclusionsIdx);
        assertTrue(exclusionsSection.contains("\"type\": \"array\""));
        assertFalse(exclusionsSection.substring(0, exclusionsSection.indexOf("\"items\"")).contains("\"additionalProperties\": true"));
    }

    private String refused(Map<String, Object> settings) {
        return assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of("name", "shop", "app", settings)))).getMessage();
    }
}
