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
package io.micronaut.pyronaut.resolve;

import io.micronaut.json.JsonMapper;
import io.micronaut.pyronaut.config.model.NativeProvidedJarResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The schema of the configuration of an application, bundled from the schemas of the class path it runs with.
 */
class MicronautApplicationJsonSchemaBundlerTest {

    private static final String SCHEMAS = "META-INF/micronaut-configuration-schemas/";

    @TempDir
    Path directory;

    private final MicronautApplicationJsonSchemaBundler bundler = new MicronautApplicationJsonSchemaBundler();

    @Test
    void theSchemaIsWrittenOnceForTheSameClassPathAndNotWhereNothingDescribesTheConfiguration() throws IOException {
        Path module = module("module", "greeting.json", """
            {"x-micronaut": {"prefix": "greeting"}, "type": "object", "properties": {"word": {"type": "string"}}}
            """);
        Path schema = directory.resolve("schemas/micronaut-application.schema.json");
        Path manifest = Files.writeString(directory.resolve("runtime.classpath"), module + "\n\n" + directory.resolve("missing.jar") + "\n");

        assertEquals(MicronautApplicationJsonSchemaBundler.SchemaWriteResult.none(), bundler.writeFromManifest(directory.resolve("none.classpath"), schema));
        MicronautApplicationJsonSchemaBundler.SchemaWriteResult written = bundler.writeFromManifest(manifest, schema);
        assertEquals(MicronautApplicationJsonSchemaBundler.Status.GENERATED, written.status());
        assertEquals(1, written.mergedSchemas());
        assertTrue(written.available());
        assertEquals(Map.of("type", "string"), property(read(schema), "greeting", "word"));
        assertEquals(MicronautApplicationJsonSchemaBundler.Status.CACHED, bundler.writeFromManifest(manifest, schema).status());

        // a class path whose schemas describe no prefix has none, and says so the next time without reading them
        Path unnamed = module("unnamed", "other.json", "{\"x-micronaut\": {\"prefix\": \" \"}}");
        Path other = module("other", "other.json", "{\"x-micronaut\": \"other\"}");
        Path noJson = module("text", "other.txt", "{}");
        List<String> classpath = List.of(unnamed.toString(), other.toString(), noJson.toString());
        assertFalse(bundler.write(classpath, schema, null).available());
        assertFalse(Files.exists(schema));
        assertEquals(MicronautApplicationJsonSchemaBundler.Status.NONE, bundler.write(classpath, schema).status());
    }

    @Test
    void schemasOfOnePrefixAreMergedAndAPrefixIsAPathOfObjects() throws IOException {
        Path first = jar("first.jar", "first.json", """
            {
              "x-micronaut": {"prefix": "app"},
              "properties": {"name": {"type": "string", "enum": ["a"]}, "limits": {"additionalProperties": {"type": "integer"}}},
              "required": ["name"]
            }
            """);
        Path second = jar("second.jar", "second.json", """
            {
              "x-micronaut": {"prefix": "app"},
              "description": "The application",
              "properties": {"name": {"enum": ["b"]}, "port": {"type": "integer"}, "limits": {"additionalProperties": {"minimum": 0}}},
              "required": ["port"]
            }
            """);
        Path nested = jar("nested.jar", "nested.json", """
            {"x-micronaut": {"prefix": "app.server.ssl"}, "properties": {"enabled": {"type": "boolean"}}}
            """);
        // a file named as a jar that is none describes nothing
        Path notAJar = Files.writeString(directory.resolve("broken.jar"), "not a zip");
        Path schema = directory.resolve("schema.json");

        MicronautApplicationJsonSchemaBundler.SchemaWriteResult written = bundler.write(
            List.of(first.toString(), second.toString(), nested.toString(), notAJar.toString(), " "), schema);
        assertEquals(3, written.mergedSchemas());

        Map<?, ?> bundled = read(schema);
        Map<?, ?> app = map(map(bundled.get("properties")).get("app"));
        assertEquals("The application", app.get("description"));
        assertEquals(List.of("name", "port"), app.get("required"));
        assertEquals(List.of("a", "b"), property(bundled, "app", "name").get("enum"));
        assertEquals("string", property(bundled, "app", "name").get("type"));
        assertEquals(Map.of("type", "integer"), property(bundled, "app", "port"));
        assertEquals(Map.of("type", "integer", "minimum", 0), map(property(bundled, "app", "limits").get("additionalProperties")));
        Map<?, ?> server = property(bundled, "app", "server");
        assertEquals("object", server.get("type"));
        assertEquals(Map.of("type", "boolean"), map(map(map(map(server.get("properties")).get("ssl")).get("properties")).get("enabled")));
        assertFalse(bundled.containsKey("$defs"));
    }

    @Test
    void aSchemaUnderThePrefixOfAnotherIsAddedToItsProperties() throws IOException {
        Path parent = module("a-parent", "parent.json", "{\"x-micronaut\": {\"prefix\": \"app\"}, \"description\": \"no properties\"}");
        Path child = module("b-child", "child.json", "{\"x-micronaut\": {\"prefix\": \"app.child\"}, \"type\": \"string\"}");
        Path schema = directory.resolve("schema.json");

        bundler.write(List.of(parent.toString(), child.toString()), schema);
        Map<?, ?> app = map(map(read(schema).get("properties")).get("app"));
        assertEquals("object", app.get("type"));
        assertEquals("string", map(map(app.get("properties")).get("child")).get("type"));
    }

    @Test
    void referencesAreInlinedAndARecursiveDefinitionIsKeptOnceUnderANameOfItsOwn() throws IOException {
        String recursive = """
            {
              "x-micronaut": {"prefix": "tree"},
              "$defs": {"Node": {"type": "object", "properties": {"children": {"type": "array", "items": {"$ref": "#/$defs/Node"}}}},
                        "Flag": true},
              "properties": {"root": {"$ref": "#/$defs/Node"}, "flag": {"$ref": "#/$defs/Flag"}, "missing": {"$ref": "#/$defs/Missing"},
                             "choice": {"$ref": "#/$defs/Node", "properties": {"x": {}}, "allOf": [{"required": ["x"]}]},
                             "external": {"$ref": "https://example.com/schema.json"}}
            }
            """;
        Path first = module("first", "tree.json", recursive);
        Path second = module("second", "tree.json", recursive);
        Path schema = directory.resolve("schema.json");

        bundler.write(List.of(first.toString(), second.toString()), schema);
        Map<?, ?> bundled = read(schema);
        Map<?, ?> definitions = map(bundled.get("$defs"));
        // the same name in two schemas is two definitions
        assertEquals(List.of("tree.Node", "tree.Node-2"), List.copyOf(definitions.keySet()));
        Map<?, ?> root = property(bundled, "tree", "root");
        Map<?, ?> items = map(map(map(root.get("properties")).get("children")).get("items"));
        assertEquals("#/$defs/tree.Node", items.get("$ref"));
        assertEquals(true, value(bundled, "tree", "flag"));
        assertNull(value(bundled, "tree", "missing"));
        // keywords that read what the definition evaluated keep it under allOf, beside the reference's own
        Map<?, ?> choice = property(bundled, "tree", "choice");
        assertEquals(List.of(Map.of("required", List.of("x"))), ((List<?>) choice.get("allOf")).subList(1, 2));
        assertEquals(Map.of("x", Map.of()), choice.get("properties"));
        assertEquals(Map.of("$ref", "https://example.com/schema.json"), property(bundled, "tree", "external"));
    }

    @Test
    void anOptionOfTheAnnotationProcessorsIsAProperty() throws IOException {
        Path module = module("module", "micronaut.json", """
            {"x-micronaut": {"prefix": "micronaut"}, "properties": {"openapi": {"type": "object"}}}
            """);
        Path schema = directory.resolve("schema.json");

        MicronautApplicationJsonSchemaBundler.SchemaWriteResult written = bundler.write(List.of(module.toString()), schema,
            List.of("micronaut.openapi.views.spec", "micronaut.openapi.enabled", "micronaut.openapi.enabled", "other"));
        assertEquals(1, written.mergedSchemas());
        Map<?, ?> bundled = read(schema);
        Map<?, ?> openapi = property(bundled, "micronaut", "openapi");
        assertEquals("object", openapi.get("type"));
        Map<?, ?> views = map(map(openapi.get("properties")).get("views"));
        assertTrue(map(views.get("properties")).containsKey("spec"));
        assertTrue(map(openapi.get("properties")).containsKey("enabled"));
        assertTrue(map(bundled.get("properties")).containsKey("other"));

        // options alone describe a configuration
        Path options = directory.resolve("options.json");
        assertEquals(MicronautApplicationJsonSchemaBundler.Status.GENERATED, bundler.write(List.of(), options, List.of("a.b")).status());
        assertEquals(0, bundler.write(List.of(), options, List.of("a.c")).mergedSchemas());
    }

    @Test
    void theJarsBesideANativeLauncherAreReadForTheirSchemas() throws IOException {
        Path provided = jar("micronaut-greeting-1.0.0.jar", "greeting.json", """
            {"x-micronaut": {"prefix": "greeting"}, "properties": {"word": {"type": "string"}}}
            """);
        Path broken = Files.writeString(directory.resolve("micronaut-broken-1.0.0.jar"), "not a zip");
        Path schema = directory.resolve("schema.json");
        String artifacts = System.getProperty(NativeProvidedJarResolver.ARTIFACTS_PROPERTY);
        String jars = System.getProperty(NativeProvidedJarResolver.JARS_PROPERTY);
        try {
            System.setProperty(NativeProvidedJarResolver.ARTIFACTS_PROPERTY, "io.micronaut:micronaut-greeting,io.micronaut:micronaut-broken");
            System.setProperty(NativeProvidedJarResolver.JARS_PROPERTY, String.join(File.pathSeparator, provided.toString(), broken.toString()));
            assertEquals(1, bundler.write(List.of(), schema).mergedSchemas());
            assertEquals(Map.of("type", "string"), property(read(schema), "greeting", "word"));
            // and once where the class path has it as well
            assertEquals(1, bundler.write(List.of(provided.toString()), schema).mergedSchemas());
        } finally {
            restore(NativeProvidedJarResolver.ARTIFACTS_PROPERTY, artifacts);
            restore(NativeProvidedJarResolver.JARS_PROPERTY, jars);
        }
    }

    private static void restore(String property, String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }

    private Path module(String name, String file, String schema) throws IOException {
        Path module = Files.createDirectories(directory.resolve(name).resolve(SCHEMAS));
        Files.writeString(module.resolve(file), schema);
        return directory.resolve(name);
    }

    private Path jar(String name, String file, String schema) throws IOException {
        Path jar = directory.resolve(name);
        try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(SCHEMAS + file));
            zip.write(schema.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return jar;
    }

    private static Map<?, ?> read(Path schema) throws IOException {
        return JsonMapper.createDefault().readValue(Files.readString(schema), Map.class);
    }

    private static Map<?, ?> map(Object value) {
        return (Map<?, ?>) value;
    }

    // The schema of a property: the path of names under the properties of each
    private static Map<?, ?> property(Map<?, ?> schema, String... names) {
        return map(value(schema, names));
    }

    private static Object value(Map<?, ?> schema, String... names) {
        Object property = schema;
        for (String name : Arrays.asList(names)) {
            property = map(map(property).get("properties")).get(name);
        }
        return property;
    }
}
