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
import io.micronaut.pyronaut.config.model.ProjectConfigSpec;
import io.micronaut.pyronaut.config.model.ProjectJsonSchemaGenerator;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.ProjectModelReader;
import io.micronaut.pyronaut.config.model.PyronautManagedVersions;
import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.config.model.python.PythonSettings;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The settings of a TypeScript project are read from its package.json, at the paths that file has them, with those
 * TypeScript brings and none of those Python does.
 */
class TypeScriptProjectTest {

    private final ProjectModelReader reader = new ProjectModelReader(TypeScriptProject.PACKAGE_JSON);

    @Test
    void aPackageJsonHasTheSettingsInItsFieldAndInCamelCase() {
        ProjectModel model = reader.readTree(JsonNode.from(Map.of(
            "name", "@acme/shop",
            "version", "1.2.3",
            "dependencies", Map.of("zod", "^4.1.0"),
            "micronaut", Map.of(
                "core", Map.of("version", "5.3.0"),
                "platform", "5.2.4",
                "repositories", List.of("mavenCentral"),
                "dependencies", Map.of(
                    "runtime", List.of("io.micronaut:micronaut-http-server-netty"),
                    "developmentRuntime", List.of("io.micronaut:micronaut-management"),
                    "artifactExclusions", Map.of("io.micronaut:micronaut-http", List.of("org.slf4j:slf4j-api"))
                ),
                "sources", Map.of("typescript", "app", "typescriptTest", "spec", "additionalResources", List.of("more")),
                "controlPanel", Map.of("enabled", false),
                "testResources", Map.of("enabled", true, "clientTimeout", 30),
                "toolchain", Map.of("javaVersion", 25, "downloadUrl", "https://example.com/jdk.tar.gz")
            )
        )));

        assertEquals("@acme/shop", model.project().name());
        assertEquals("1.2.3", model.project().version());
        assertEquals(List.of(), model.buildSystem().requires());
        ProjectModel.Settings settings = model.settings();
        assertEquals("5.3.0", settings.coreVersion());
        assertEquals("5.2.4", settings.platformVersion());
        assertEquals(List.of("mavenCentral"), settings.repositories());
        assertEquals(List.of("io.micronaut:micronaut-http-server-netty"), settings.dependencies().runtime());
        assertEquals(List.of("io.micronaut:micronaut-management"), settings.dependencies().developmentRuntime());
        assertEquals(Map.of("io.micronaut:micronaut-http", List.of("org.slf4j:slf4j-api")), settings.dependencies().artifactExclusions());
        TypeScriptProject.Settings typescript = settings.language(TypeScriptProject.Settings.class);
        assertEquals("app", typescript.sources());
        assertEquals("spec", typescript.testSources());
        assertEquals(List.of("more"), settings.sources().additionalResources());
        assertFalse(settings.controlPanel().enabled());
        assertTrue(settings.controlPanelConfigured());
        assertTrue(settings.testResources().configured());
        assertEquals(30, settings.testResources().clientTimeout());
        assertEquals(25, settings.toolchain().javaVersion());
        assertEquals("https://example.com/jdk.tar.gz", settings.toolchain().downloadUrl());
    }

    @Test
    void whatAPackageJsonLeavesOutIsAsProjectsOfItsLanguageHaveIt() {
        ProjectModel.Settings settings = reader.readTree(JsonNode.from(Map.of("name", "shop", "micronaut", Map.of()))).settings();

        assertEquals(new TypeScriptProject.Settings("src", "test"), settings.language(TypeScriptProject.Settings.class));
        assertEquals("resources", settings.sources().resources());
        assertEquals("test-resources", settings.sources().testResources());
        assertEquals(ProjectModel.PackagingFormat.FAT_JAR, settings.packaging().format());
        assertEquals(PyronautManagedVersions.micronautPlatformVersion(), settings.platformVersion());
        assertFalse(settings.controlPanelConfigured());
        // and a pyproject.toml as it had them
        ProjectModel.Settings python = new ProjectModelReader().readTree(JsonNode.from(Map.of())).settings();
        assertEquals("config", python.sources().resources());
        assertEquals(ProjectModel.PackagingFormat.WHEEL_JVM, python.packaging().format());
    }

    @Test
    void anErrorNamesTheSettingAsTheFileHasIt() {
        assertEquals("Invalid type for 'micronaut.dependencies.developmentRuntime': expected array",
            refused(Map.of("dependencies", Map.of("developmentRuntime", "io.micronaut:micronaut-management"))));
        assertEquals("Invalid type for 'micronaut.testResources.serverEnvironment': expected object",
            refused(Map.of("testResources", Map.of("serverEnvironment", "A=b"))));
        assertEquals("Invalid type for 'micronaut.dependencies': expected object",
            refused(Map.of("dependencies", List.of("io.micronaut:micronaut-management"))));
        // the formats a file may give are those its language is packaged in
        assertEquals("Invalid value for 'micronaut.packaging.format': expected one of [fat-jar]",
            refused(Map.of("packaging", Map.of("format", "wheel-jvm"))));
        // a key Pyronaut had once is none here
        assertEquals("Unknown setting 'micronaut.build.mode'",
            refused(Map.of("build", Map.of("mode", "native"))));
        assertEquals("Unknown setting 'micronaut.dependencies.compile'",
            refused(Map.of("dependencies", Map.of("compile", List.of()))));
        // and a pyproject.toml names it as it did
        assertEquals("Invalid type for 'tool.pyronaut.dependencies.development-runtime': expected array",
            assertThrows(ProjectModelException.class, () -> new ProjectModelReader().readTree(JsonNode.from(
                Map.of("tool", Map.of("pyronaut", Map.of("dependencies", Map.of("development-runtime", "x"))))))).getMessage());
    }

    @Test
    void aKeyThatIsNoSettingIsRefusedInAPackageJson() {
        assertEquals("Unknown setting 'micronaut.depndencies'",
            refused(Map.of("depndencies", Map.of())));
        assertEquals("Unknown setting 'micronaut.dependencies.development-runtime': it is written 'micronaut.dependencies.developmentRuntime'",
            refused(Map.of("dependencies", Map.of("development-runtime", List.of()))));
        assertEquals("Unknown setting 'micronaut.test-resources': it is written 'micronaut.testResources'",
            refused(Map.of("test-resources", Map.of("enabled", true))));
        assertEquals("Unknown setting 'micronaut.sources.python': it is a setting of the projects of another language",
            refused(Map.of("sources", Map.of("python", "src"))));
        assertEquals("Unknown setting 'micronaut.ideStubs': it is a setting of the projects of another language",
            refused(Map.of("ideStubs", Map.of("enabled", true))));
        // a version in place of its section, where the section has nothing else
        assertEquals("Invalid type for 'micronaut.testResources': expected object",
            refused(Map.of("testResources", "3.0.1")));
        // the keys of a setting that is a map are the user's
        assertEquals("Invalid type for 'micronaut.platform': expected string or object",
            refused(Map.of("platform", 5)));
        reader.readTree(JsonNode.from(Map.of("micronaut", Map.of("testResources", Map.of("serverEnvironment", Map.of("any-KEY_at.all", "x"))))));
    }

    @Test
    void aPyprojectHasNoSettingOfAnotherLanguageAndKeepsWhatItDoesNotKnow() {
        ProjectModel model = new ProjectModelReader().readTree(JsonNode.from(Map.of("tool", Map.of("pyronaut", Map.of(
            "sources", Map.of("typescript", "app", "python", "app"),
            "not-a-setting", true
        )))));

        assertEquals("app", PythonSettings.of(model).sources());
        // the settings of a language are those of the projects of that language alone
        assertThrows(IllegalStateException.class, () -> model.settings().language(TypeScriptProject.Settings.class));
        ProjectModel typescript = reader.readTree(JsonNode.from(Map.of("micronaut", Map.of())));
        assertThrows(IllegalStateException.class, () -> PythonSettings.of(typescript));
        assertFalse(PythonProject.PYPROJECT.has(TypeScriptProject.SOURCES));
        assertFalse(TypeScriptProject.PACKAGE_JSON.has(PythonProject.PYRONAUT_SOURCES_PYTHON_TEST));
        assertFalse(TypeScriptProject.PACKAGE_JSON.has(ProjectConfigSpec.BUILD_SYSTEM_REQUIRES));
        assertTrue(PythonProject.PYPROJECT.has(PythonProject.PYRONAUT_SOURCES_PYTHON_TEST));
        assertEquals(List.of("tool.pyronaut.sources.python-test", "tool.pyronaut.sources.pythonTest"), PythonProject.PYPROJECT.paths(PythonProject.PYRONAUT_SOURCES_PYTHON_TEST));
        assertEquals("micronaut.build.docker.nativeBaseImage", TypeScriptProject.PACKAGE_JSON.path("tool.pyronaut.build.docker.native-base-image"));
        assertEquals("name", TypeScriptProject.PACKAGE_JSON.path("project.name"));
        assertEquals("micronaut", TypeScriptProject.PACKAGE_JSON.path("tool.pyronaut"));
        // a file nothing was written in before has one spelling of a key
        assertEquals(List.of("micronaut.controlPanel.productionEnabled"), TypeScriptProject.PACKAGE_JSON.paths(ProjectConfigSpec.PYRONAUT_CONTROL_PANEL_PRODUCTION_ENABLED));
        assertEquals(List.of(), TypeScriptProject.PACKAGE_JSON.paths(PythonProject.PYRONAUT_SOURCES_PYTHON_TEST));
    }

    @Test
    void theSchemaOfAPackageJsonDescribesTheFieldAndLeavesTheRestOfTheFileFree() {
        ProjectJsonSchemaGenerator generator = new ProjectJsonSchemaGenerator();
        String schema = generator.generate(TypeScriptProject.PACKAGE_JSON);

        assertTrue(schema.contains("\"micronaut\""));
        assertTrue(schema.contains("\"developmentRuntime\""));
        assertTrue(schema.contains("\"typescriptTest\""));
        assertTrue(schema.contains("\"type\": [\"object\", \"string\"]"));
        assertTrue(schema.contains("\"default\": \"fat-jar\""));
        assertTrue(schema.contains("\"enum\": [\"fat-jar\"]"));
        assertTrue(schema.contains("\"default\": \"resources\""));
        for (String absent : List.of("\"tool\"", "\"pyronaut\"", "development-runtime", "\"pythonTest\"", "\"ideStubs\"", "\"processor\"", "\"build-system\"", "\"dynamic\"", "Deprecated alias", "pytest", "wheel")) {
            assertFalse(schema.contains(absent), absent);
        }
        // and the schema of a pyproject.toml has nothing of TypeScript
        assertFalse(generator.generate().contains("typescript"));
        assertFalse(generator.generateProject().contains("typescript"));
    }

    private String refused(Map<String, Object> settings) {
        return assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of("name", "shop", "micronaut", settings)))).getMessage();
    }
}
