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
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
                "controlPanel", Map.of("enabled", false)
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
    }

    @Test
    void aPackageJsonHasTheSettingsTheCommandReadsAndNoOther() {
        // what the shared model has for what the command does not do yet is refused, and is not in the schema
        for (String section : List.of("validation", "test", "run", "dev")) {
            assertEquals("Unknown setting 'micronaut." + section + "': a project that is described in package.json does not have it",
                refused(Map.of(section, Map.of())));
        }
        assertEquals("Unknown setting 'micronaut.sources.java': a project that is described in package.json does not have it",
            refused(Map.of("sources", Map.of("java", "src/main/java"))));
        assertEquals("Unknown setting 'micronaut.toolchain.downloadUrl': a project that is described in package.json does not have it",
            refused(Map.of("toolchain", Map.of("downloadUrl", "https://example.com/jdk.tar.gz"))));
        // a setting of test resources the command does not read is refused, not taken and ignored
        assertTrue(refused(Map.of("testResources", Map.of("enabled", true, "sharedServer", true))).contains("micronaut.testResources.sharedServer"),
            refused(Map.of("testResources", Map.of("enabled", true, "sharedServer", true))));
        assertFalse(TypeScriptProject.PACKAGE_JSON.has(ProjectConfigSpec.PYRONAUT_TOOLCHAIN_DOWNLOAD_URL));
        // of the toolchain, the Java version a project needs at least, which the command honours
        assertTrue(TypeScriptProject.PACKAGE_JSON.has(ProjectConfigSpec.PYRONAUT_TOOLCHAIN_JAVA_VERSION));
        assertEquals("Unknown setting 'micronaut.toolchain.version': a project that is described in package.json does not have it",
            refused(Map.of("toolchain", Map.of("version", "25"))));
        // test resources are a section of the file, off unless it turns them on: the command starts their server
        assertTrue(TypeScriptProject.PACKAGE_JSON.has(ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_ENABLED));
        assertEquals(Boolean.FALSE, settings(Map.of()).testResources().enabled());
        ProjectModel.TestResources resources = settings(Map.of("testResources", Map.of("enabled", true, "version", "4.3.0", "clientTimeout", 90))).testResources();
        assertEquals(Boolean.TRUE, resources.enabled());
        assertEquals("4.3.0", resources.version());
        assertEquals(90, resources.clientTimeout());
        assertTrue(TypeScriptProject.PACKAGE_JSON.has(ProjectConfigSpec.PYRONAUT_SOURCES_ADDITIONAL_TEST_RESOURCES));
        assertTrue(TypeScriptProject.PACKAGE_JSON.has(ProjectConfigSpec.PYRONAUT_CONTROL_PANEL_ENABLED));
        String schema = new ProjectJsonSchemaGenerator().generate(TypeScriptProject.PACKAGE_JSON);
        for (String absent : List.of("downloadUrl", "validation", "\"docker\"", "restartExcludes", "bannerEnabled", "javaTest")) {
            assertFalse(schema.contains(absent), absent);
        }
        // the options of the JVM and the container image are settings of a TypeScript project, which its command reads
        for (String present : List.of("\"jvm\"", "\"options\"", "\"container\"", "\"baseImage\"", "\"image\"")) {
            assertTrue(schema.contains(present), present);
        }
        TypeScriptProject.Settings typescript = settings(Map.of("jvm", Map.of("options", List.of("-Xmx512m", "-XX:+UseZGC")),
            "container", Map.of("baseImage", "ghcr.io/graalvm/jdk-community:25", "image", "registry.example.com/shop:1"),
            "packaging", Map.of("format", "docker-jvm"))).language(TypeScriptProject.Settings.class);
        assertEquals(List.of("-Xmx512m", "-XX:+UseZGC"), typescript.jvmOptions());
        assertEquals("ghcr.io/graalvm/jdk-community:25", typescript.baseImage());
        assertEquals("registry.example.com/shop:1", typescript.image());
        assertEquals(new TypeScriptProject.Settings("src", "test", List.of(), TypeScriptProject.BASE_IMAGE, null, null, null, List.of()), settings(Map.of()).language(TypeScriptProject.Settings.class));
        assertEquals("Unknown setting 'micronaut.jvm.memory'", refused(Map.of("jvm", Map.of("memory", "1g"))));
        // where the front end has the client for the browser written
        assertEquals("web/generated", settings(Map.of("client", Map.of("directory", "web/generated"))).language(TypeScriptProject.Settings.class).clientDirectory());
        assertTrue(schema.contains("\"client\""), "client");
        assertEquals("Unknown setting 'micronaut.client.file'", refused(Map.of("client", Map.of("file", "api.ts"))));
        // what the project says to the processors that read its sources
        assertEquals(List.of("micronaut.typescript.loop.state.messages=false"), settings(Map.of("build", Map.of("options", List.of("micronaut.typescript.loop.state.messages=false"))))
            .language(TypeScriptProject.Settings.class).buildOptions());
        // the front end, whose pages the command bundles
        assertEquals("web", settings(Map.of("web", Map.of("directory", "web"))).language(TypeScriptProject.Settings.class).webDirectory());
        assertTrue(schema.contains("\"web\""), "web");
        assertEquals("Unknown setting 'micronaut.web.bundler'", refused(Map.of("web", Map.of("bundler", "webpack"))));
        // of a build, the reachability metadata a native executable is built with, which is an artifact: an
        // address of its archive, and what Pyronaut builds its own images with, are no settings of the file
        ProjectModel.Metadata metadata = settings(Map.of("build", Map.of("metadata", Map.of("version", "1.1.18", "excludedModules", List.of("io.netty:netty-common")))))
            .build().metadata();
        assertEquals("1.1.18", metadata.version());
        assertEquals(List.of("io.netty:netty-common"), metadata.excludedModules());
        assertEquals(Boolean.FALSE, settings(Map.of("build", Map.of("metadata", Map.of("enabled", false)))).build().metadata().enabled());
        assertEquals("Unknown setting 'micronaut.build.metadata.repositoryUrl': a project that is described in package.json does not have it",
            refused(Map.of("build", Map.of("metadata", Map.of("repositoryUrl", "https://example.com/metadata.zip")))));
        assertEquals("Unknown setting 'micronaut.build.docker': a project that is described in package.json does not have it",
            refused(Map.of("build", Map.of("docker", Map.of("imageName", "shop")))));
        assertEquals("Unknown setting 'micronaut.build.nativeBase': a project that is described in package.json does not have it",
            refused(Map.of("build", Map.of("nativeBase", "default"))));
        assertTrue(schema.contains("additionalTestResources"));
        // and what is read of them is what a project has that names none of them: no test resources, whose
        // client the application would otherwise be given
        ProjectModel.Settings settings = reader.readTree(JsonNode.from(Map.of("name", "shop", "micronaut", Map.of()))).settings();
        assertFalse(settings.testResources().enabled());
        assertFalse(settings.testResources().configured());
        assertNull(settings.toolchain().downloadUrl());
    }

    @Test
    void whatAPackageJsonLeavesOutIsAsProjectsOfItsLanguageHaveIt() {
        ProjectModel.Settings settings = reader.readTree(JsonNode.from(Map.of("name", "shop", "micronaut", Map.of()))).settings();

        assertEquals(new TypeScriptProject.Settings("src", "test", List.of(), TypeScriptProject.BASE_IMAGE, null, null, null, List.of()), settings.language(TypeScriptProject.Settings.class));
        assertEquals("resources", settings.sources().resources());
        assertEquals("test-resources", settings.sources().testResources());
        assertEquals(ProjectModel.PackagingFormat.FAT_JAR, settings.packaging().format());
        assertEquals(PyronautManagedVersions.micronautPlatformVersion(), settings.platformVersion());
        assertFalse(settings.controlPanelConfigured());
    }

    @Test
    void anErrorNamesTheSettingAsTheFileHasIt() {
        assertEquals("Invalid type for 'micronaut.dependencies.developmentRuntime': expected array",
            refused(Map.of("dependencies", Map.of("developmentRuntime", "io.micronaut:micronaut-management"))));
        assertEquals("Invalid type for 'micronaut.dependencies.artifactExclusions': expected object",
            refused(Map.of("dependencies", Map.of("artifactExclusions", "io.micronaut:micronaut-http"))));
        assertEquals("Invalid type for 'micronaut.dependencies': expected object",
            refused(Map.of("dependencies", List.of("io.micronaut:micronaut-management"))));
        // the formats a file may give are those its language is packaged in
        assertEquals("Invalid value for 'micronaut.packaging.format': expected one of [fat-jar, library, docker-jvm, native]",
            refused(Map.of("packaging", Map.of("format", "wheel-jvm"))));
        // a key Pyronaut had once is none here
        assertEquals("Unknown setting 'micronaut.packaging.mode'",
            refused(Map.of("packaging", Map.of("mode", "native"))));
        assertEquals("Unknown setting 'micronaut.dependencies.compile'",
            refused(Map.of("dependencies", Map.of("compile", List.of()))));
    }

    @Test
    void aKeyThatIsNoSettingIsRefusedInAPackageJson() {
        assertEquals("Unknown setting 'micronaut.depndencies'",
            refused(Map.of("depndencies", Map.of())));
        assertEquals("Unknown setting 'micronaut.dependencies.development-runtime': it is written 'micronaut.dependencies.developmentRuntime'",
            refused(Map.of("dependencies", Map.of("development-runtime", List.of()))));
        assertEquals("Unknown setting 'micronaut.control-panel': it is written 'micronaut.controlPanel'",
            refused(Map.of("control-panel", Map.of("enabled", true))));
        // a setting of Python is a key like any other here: nothing of Python is on the class path of the command
        assertEquals("Unknown setting 'micronaut.sources.python'",
            refused(Map.of("sources", Map.of("python", "src"))));
        assertEquals("Unknown setting 'micronaut.ideStubs'",
            refused(Map.of("ideStubs", Map.of("enabled", true))));
        // a version in place of its section, where the section has nothing else
        assertEquals("Invalid type for 'micronaut.controlPanel': expected object",
            refused(Map.of("controlPanel", "on")));
        // the keys of a setting that is a map are the user's
        assertEquals("Invalid type for 'micronaut.platform': expected string or object",
            refused(Map.of("platform", 5)));
        reader.readTree(JsonNode.from(Map.of("micronaut", Map.of("dependencies", Map.of("artifactExclusions", Map.of("any-KEY_at.all:x", List.of("a:b")))))));
    }

    @Test
    void aPackageJsonHasTheSettingsWhereItsLanguagePutThem() {
        assertTrue(TypeScriptProject.PACKAGE_JSON.has(TypeScriptProject.SOURCES));
        // what a pyproject.toml has beside the settings is nothing of this file
        assertFalse(TypeScriptProject.PACKAGE_JSON.has(ProjectConfigSpec.BUILD_SYSTEM_REQUIRES));
        assertEquals("micronaut.build.docker.nativeBaseImage", TypeScriptProject.PACKAGE_JSON.path("tool.pyronaut.build.docker.native-base-image"));
        assertEquals("name", TypeScriptProject.PACKAGE_JSON.path("project.name"));
        assertEquals("micronaut", TypeScriptProject.PACKAGE_JSON.path("tool.pyronaut"));
        // a file nothing was written in before has one spelling of a key
        assertEquals(List.of("micronaut.controlPanel.productionEnabled"), TypeScriptProject.PACKAGE_JSON.paths(ProjectConfigSpec.PYRONAUT_CONTROL_PANEL_PRODUCTION_ENABLED));
        assertEquals(List.of("micronaut.sources.typescriptTest"), TypeScriptProject.PACKAGE_JSON.paths(TypeScriptProject.TEST_SOURCES));
    }

    @Test
    void theSchemaOfAPackageJsonDescribesTheFieldAndLeavesTheRestOfTheFileFree() {
        String schema = new ProjectJsonSchemaGenerator().generate(TypeScriptProject.PACKAGE_JSON);

        assertTrue(schema.contains("\"micronaut\""));
        assertTrue(schema.contains("\"developmentRuntime\""));
        assertTrue(schema.contains("\"typescriptTest\""));
        assertTrue(schema.contains("\"type\": [\"object\", \"string\"]"));
        assertTrue(schema.contains("\"default\": \"fat-jar\""));
        assertTrue(schema.contains("\"enum\": [\"fat-jar\", \"library\", \"docker-jvm\", \"native\", null]"), schema);
        assertTrue(schema.contains("\"default\": \"resources\""));
        for (String absent : List.of("\"tool\"", "\"pyronaut\"", "development-runtime", "\"pythonTest\"", "\"ideStubs\"", "\"processor\"", "\"build-system\"", "\"dynamic\"", "Deprecated alias", "pytest", "wheel")) {
            assertFalse(schema.contains(absent), absent);
        }
    }

    @Test
    void theSchemaOfAPackageJsonTakesNullForASettingAsTheReaderDoes() {
        Map<?, ?> schema = (Map<?, ?>) Json.parse(new ProjectJsonSchemaGenerator().generate(TypeScriptProject.PACKAGE_JSON));
        Map<?, ?> typescript = (Map<?, ?>) at(schema, "micronaut", "sources", "typescript");
        assertEquals(List.of("string", "null"), typescript.get("type"));
        assertEquals("src", typescript.get("default"));
        Map<?, ?> format = (Map<?, ?>) at(schema, "micronaut", "packaging", "format");
        assertTrue(((List<?>) format.get("enum")).contains(null));
        // and the reader takes null as the default
        Map<String, Object> sources = new java.util.HashMap<>();
        sources.put("typescript", null);
        TypeScriptProject.Settings settings = reader.readTree(JsonNode.from(Map.of("name", "shop", "micronaut", Map.of("sources", sources))))
            .settings().language(TypeScriptProject.Settings.class);
        assertEquals("src", settings.sources());
    }

    private static Object at(Map<?, ?> schema, String... names) {
        Object current = schema;
        for (String name : names) {
            current = ((Map<?, ?>) ((Map<?, ?>) current).get("properties")).get(name);
        }
        return current;
    }

    private ProjectModel.Settings settings(Map<String, Object> settings) {
        return reader.readTree(JsonNode.from(Map.of("name", "shop", "micronaut", settings))).settings();
    }

    private String refused(Map<String, Object> settings) {
        return assertThrows(ProjectModelException.class, () -> reader.readTree(JsonNode.from(Map.of("name", "shop", "micronaut", settings)))).getMessage();
    }
}
