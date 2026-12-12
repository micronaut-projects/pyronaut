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
package io.micronaut.pyronaut.install;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.micronaut.json.JsonMapper;
import io.micronaut.pyronaut.resolve.DependencyLock;
import io.micronaut.pyronaut.resolve.InstallScope;
import io.micronaut.pyronaut.resolve.MicronautApplicationJsonSchemaBundler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MicronautApplicationJsonSchemaBundlerRegressionTest {
    @TempDir
    Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void bundlesDirectorySchemasHandlesCyclicDefsAndPreservesRefSiblings() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        Path schemaEntry = Files.createDirectories(classesDir.resolve("META-INF/micronaut-configuration-schemas"))
            .resolve("demo.json");
        Files.writeString(schemaEntry, """
            {
              "$schema": "https://json-schema.org/draft/2020-12/schema",
              "x-micronaut": {"prefix": "demo.server"},
              "$defs": {
                "Node": {
                  "type": "object",
                  "properties": {
                    "next": {"$ref": "#/$defs/Node", "description": "Recursive link"},
                    "weight": {"type": "integer", "minimum": 1}
                  }
                }
              },
              "type": "object",
              "properties": {
                "root": {"$ref": "#/$defs/Node", "description": "Root node"}
              }
            }
            """, StandardCharsets.UTF_8);

        Path output = tempDir.resolve("out/micronaut-application.schema.json");
        MicronautApplicationJsonSchemaBundler bundler = new MicronautApplicationJsonSchemaBundler();
        MicronautApplicationJsonSchemaBundler.SchemaWriteResult generated =
            bundler.write(List.of(classesDir.toString()), output);
        assertEquals(MicronautApplicationJsonSchemaBundler.Status.GENERATED, generated.status());
        assertEquals(1, generated.mergedSchemas());

        Map<String, Object> parsed = JsonMapper.createDefault().readValue(Files.readString(output), Map.class);
        Map<String, Object> demo = (Map<String, Object>) ((Map<String, Object>) parsed.get("properties")).get("demo");
        Map<String, Object> server = (Map<String, Object>) ((Map<String, Object>) demo.get("properties")).get("server");
        Map<String, Object> root = (Map<String, Object>) ((Map<String, Object>) server.get("properties")).get("root");
        assertEquals("Root node", root.get("description"));
        assertEquals("object", root.get("type"));

        // the recursive link keeps the constraints of the node at the second level and below
        Map<String, Object> next = (Map<String, Object>) ((Map<String, Object>) root.get("properties")).get("next");
        assertEquals("#/$defs/demo.server.Node", next.get("$ref"));
        assertEquals("Recursive link", next.get("description"));
        Map<String, Object> node = (Map<String, Object>) ((Map<String, Object>) parsed.get("$defs")).get("demo.server.Node");
        Map<String, Object> nodeProperties = (Map<String, Object>) node.get("properties");
        assertEquals("object", node.get("type"));
        assertEquals(Map.of("type", "integer", "minimum", 1), nodeProperties.get("weight"));
        assertEquals("#/$defs/demo.server.Node", ((Map<String, Object>) nodeProperties.get("next")).get("$ref"));

        MicronautApplicationJsonSchemaBundler.SchemaWriteResult cached =
            bundler.write(List.of(classesDir.toString()), output);
        assertEquals(MicronautApplicationJsonSchemaBundler.Status.CACHED, cached.status());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSiblingThatConstrainsWhatTheReferencedDefinitionConstrainsKeepsBothConstraints() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        Path schemaEntry = Files.createDirectories(classesDir.resolve("META-INF/micronaut-configuration-schemas"))
            .resolve("demo.json");
        Files.writeString(schemaEntry, """
            {
              "$schema": "https://json-schema.org/draft/2020-12/schema",
              "x-micronaut": {"prefix": "demo"},
              "$defs": {
                "Port": {"type": "integer", "minimum": 5}
              },
              "type": "object",
              "properties": {
                "port": {"$ref": "#/$defs/Port", "minimum": 1, "description": "The port"},
                "other": {"$ref": "#/$defs/Port", "maximum": 9}
              }
            }
            """, StandardCharsets.UTF_8);

        Path output = tempDir.resolve("out/micronaut-application.schema.json");
        new MicronautApplicationJsonSchemaBundler().write(List.of(classesDir.toString()), output);

        Map<String, Object> parsed = JsonMapper.createDefault().readValue(Files.readString(output), Map.class);
        Map<String, Object> demo = (Map<String, Object>) ((Map<String, Object>) parsed.get("properties")).get("demo");
        Map<String, Object> properties = (Map<String, Object>) demo.get("properties");
        // both minimums hold, as they do beside the reference: the siblings stay and the definition is applied under allOf
        Map<String, Object> port = (Map<String, Object>) properties.get("port");
        assertEquals("The port", port.get("description"));
        assertEquals(1, port.get("minimum"));
        assertEquals(List.of(Map.of("type", "integer", "minimum", 5)), port.get("allOf"));
        // a sibling that constrains something else is added to the definition
        assertEquals(Map.of("type", "integer", "minimum", 5, "maximum", 9), properties.get("other"));
    }

    @Test
    void aBundledSchemaAcceptsWhatTheSchemasItWasBundledFromAccept() throws Exception {
        Path classesDir = Files.createDirectories(tempDir.resolve("classes"));
        Path schemaEntry = Files.createDirectories(classesDir.resolve("META-INF/micronaut-configuration-schemas"))
            .resolve("demo.json");
        String source = """
            {
              "$schema": "https://json-schema.org/draft/2020-12/schema",
              "x-micronaut": {"prefix": "demo"},
              "$defs": {
                "Named": {"type": "object", "properties": {"x": {}}, "minProperties": 1},
                "Closed": {"type": "object", "additionalProperties": false},
                "Port": {"type": "integer", "minimum": 5},
                "Sealed": {"type": "object", "unevaluatedProperties": false}
              },
              "type": "object",
              "properties": {
                "named": {"$ref": "#/$defs/Named", "minProperties": 0, "unevaluatedProperties": false},
                "closed": {"$ref": "#/$defs/Closed", "properties": {"y": {}}},
                "port": {"$ref": "#/$defs/Port", "minimum": 1},
                "other": {"$ref": "#/$defs/Port", "maximum": 9},
                "sealed": {"$ref": "#/$defs/Sealed", "allOf": [{"properties": {"x": {}}}]}
              }
            }
            """;
        Files.writeString(schemaEntry, source, StandardCharsets.UTF_8);
        Path output = tempDir.resolve("out/micronaut-application.schema.json");
        new MicronautApplicationJsonSchemaBundler().write(List.of(classesDir.toString()), output);

        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
        Schema sourceSchema = registry.getSchema(source);
        Schema bundledSchema = registry.getSchema(Files.readString(output));
        Map<String, Boolean> accepted = new LinkedHashMap<>();
        accepted.put("{\"named\": {\"x\": 1}}", true);
        accepted.put("{\"named\": {\"y\": 1}}", false);
        accepted.put("{\"named\": {}}", false);
        accepted.put("{\"closed\": {}}", true);
        accepted.put("{\"closed\": {\"y\": 1}}", false);
        accepted.put("{\"port\": 7}", true);
        accepted.put("{\"port\": 3}", false);
        accepted.put("{\"other\": 7}", true);
        accepted.put("{\"other\": 10}", false);
        // what the keywords beside a reference evaluate is not evaluated within the definition it refers to
        accepted.put("{\"sealed\": {}}", true);
        accepted.put("{\"sealed\": {\"x\": 1}}", false);
        accepted.forEach((value, expected) -> {
            assertEquals(expected, sourceSchema.validate(value, InputFormat.JSON).isEmpty(), "source: " + value);
            assertEquals(expected, bundledSchema.validate("{\"demo\": " + value + "}", InputFormat.JSON).isEmpty(),
                "bundled: " + value);
        });
    }

    @Test
    void resolutionCacheDoesNotBypassLockedOrUpdatingLocks() throws Exception {
        Path cache = Files.createDirectories(tempDir.resolve("cache"));
        ResolutionCache.write(cache, "abc", Map.of(InstallScope.RUNTIME, List.of("a.jar")));
        assertTrue(ResolutionCache.cacheHit(cache, "abc", List.of(InstallScope.RUNTIME), DependencyLock.off()));

        Path lockFile = tempDir.resolve(DependencyLock.FILE_NAME);
        Files.writeString(lockFile, "version = 1\n", StandardCharsets.UTF_8);
        DependencyLock locked = DependencyLock.open(lockFile, false, true, null);
        assertFalse(ResolutionCache.cacheHit(cache, "abc", List.of(InstallScope.RUNTIME), locked));
    }
}
