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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigurationSchemaTest {

    @Test
    void aConfigurationInJsonIsGivenAFirstEntryThatNamesItsSchema() {
        assertEquals("{\n  \"$schema\": \"../s.json\",\n  \"micronaut\": {}\n}\n", ConfigurationSchema.named("{\n  \"micronaut\": {}\n}\n", "../s.json"));
        assertEquals("{\n  \"$schema\": \"../s.json\"\n}\n", ConfigurationSchema.named("{}\n", "../s.json"));
        assertEquals("{\n  \"$schema\": \"../s.json\",\"a\":1}", ConfigurationSchema.named("{\"a\":1}", "../s.json"));
        // "$schema" as a value, or as a key of an object within, names no schema of the file
        assertEquals("{\n  \"$schema\": \"../s.json\",\"message\":\"$schema\"}", ConfigurationSchema.named("{\"message\":\"$schema\"}", "../s.json"));
        assertEquals("{\n  \"$schema\": \"../s.json\",\"a\":{\"$schema\":1}}", ConfigurationSchema.named("{\"a\":{\"$schema\":1}}", "../s.json"));
    }

    @Test
    void aConfigurationThatNamesASchemaOrIsNoObjectIsLeftAsItIs() {
        String named = "{ \"$schema\": \"./mine.json\", \"a\": 1 }";
        assertEquals(named, ConfigurationSchema.named(named, "../s.json"));
        assertEquals("[1, 2]", ConfigurationSchema.named("[1, 2]", "../s.json"));
        assertEquals("", ConfigurationSchema.named("", "../s.json"));
        assertEquals("{ not json", ConfigurationSchema.named("{ not json", "../s.json"));
    }

    @Test
    void theSchemaIsBundledFromTheJarsAndNamedInTheFilesOfTheApplication(@TempDir Path directory) throws IOException {
        Path jar = directory.resolve("module.jar");
        try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("META-INF/micronaut-configuration-schemas/greeting.json"));
            zip.write("""
                {"x-micronaut": {"prefix": "greeting"}, "type": "object", "properties": {"word": {"type": "string", "description": "What is said"}}}
                """.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Path resources = Files.createDirectories(directory.resolve("resources"));
        Files.writeString(resources.resolve("application.json"), "{\n  \"greeting\": { \"word\": \"Howdy\" }\n}\n");
        Files.writeString(resources.resolve("application-test.json"), "{}\n");
        Files.writeString(resources.resolve("other.json"), "{}\n");

        Path schema = ConfigurationSchema.write(directory.resolve(".micronaut/schemas"), List.of(jar));
        assertEquals(directory.resolve(".micronaut/schemas/micronaut-application.schema.json"), schema);
        String written = Files.readString(schema);
        assertTrue(written.contains("\"greeting\"") && written.contains("What is said"), written);

        assertEquals(List.of(resources.resolve("application-test.json"), resources.resolve("application.json")), ConfigurationSchema.name(resources, schema));
        assertTrue(Files.readString(resources.resolve("application.json")).startsWith("{\n  \"$schema\": \"../.micronaut/schemas/micronaut-application.schema.json\",\n  \"greeting\""));
        assertEquals("{}\n", Files.readString(resources.resolve("other.json")));
        // a second time there is nothing to name, and the schema is the one that was written
        assertEquals(List.of(), ConfigurationSchema.name(resources, schema));
        assertEquals(schema, ConfigurationSchema.write(directory.resolve(".micronaut/schemas"), List.of(jar)));

        // the last jar that describes the configuration is taken away: the schema goes, and the files that named it
        // name it no more, but a file that names a schema of its own
        Files.writeString(resources.resolve("application-dev.json"), "{\n  \"$schema\": \"https://example.com/own.json\"\n}\n");
        assertNull(ConfigurationSchema.write(directory.resolve(".micronaut/schemas"), List.of()));
        assertFalse(Files.exists(schema));
        assertEquals(List.of(resources.resolve("application-test.json"), resources.resolve("application.json")), ConfigurationSchema.unname(resources, schema));
        assertEquals("{\n  \"greeting\": { \"word\": \"Howdy\" }\n}\n", Files.readString(resources.resolve("application.json")));
        assertEquals("{\n}\n", Files.readString(resources.resolve("application-test.json")));
        assertEquals("{\n  \"$schema\": \"https://example.com/own.json\"\n}\n", Files.readString(resources.resolve("application-dev.json")));
        assertEquals(List.of(), ConfigurationSchema.unname(resources, schema));
    }

    @Test
    void theEntryThatNamesTheSchemaIsTakenOutWithItsComma() {
        assertEquals("{ \"a\":1}", ConfigurationSchema.unnamed("{\"$schema\": \"../s.json\", \"a\":1}", "../s.json"));
        assertEquals("{\"a\":1}", ConfigurationSchema.unnamed("{\"a\":1, \"$schema\": \"../s.json\"}", "../s.json"));
        assertEquals("\uFEFF{\r\n  \"a\": 1\r\n}\r\n", ConfigurationSchema.unnamed(ConfigurationSchema.named("\uFEFF{\r\n  \"a\": 1\r\n}\r\n", "../s.json"), "../s.json"));
        // another schema, none, or no object, is left
        assertEquals("{\"$schema\": \"other.json\"}", ConfigurationSchema.unnamed("{\"$schema\": \"other.json\"}", "../s.json"));
        assertEquals("{\"a\": {\"$schema\": \"../s.json\"}}", ConfigurationSchema.unnamed("{\"a\": {\"$schema\": \"../s.json\"}}", "../s.json"));
        assertEquals("[1]", ConfigurationSchema.unnamed("[1]", "../s.json"));
        // of two members of the file that name a schema, the one that names another stays, whichever JSON reads
        assertEquals("{\"$schema\": \"custom.json\", \"a\": 1}",
            ConfigurationSchema.unnamed("{\"$schema\": \"custom.json\", \"a\": 1, \"$schema\": \"../s.json\"}", "../s.json"));
        // a key or a value written with escapes is the one it reads as
        assertEquals("{ \"a\": 1}", ConfigurationSchema.unnamed("{\"\\u0024schema\": \"..\\/s.json\", \"a\": 1}", "../s.json"));
        // a member of an object within that names the same schema, before the one of the file, stays
        assertEquals("{\"a\": {\"$schema\": \"../s.json\"}}",
            ConfigurationSchema.unnamed("{\"a\": {\"$schema\": \"../s.json\"}, \"$schema\": \"../s.json\"}", "../s.json"));
        assertEquals("{\"a\": [{\"$schema\": \"../s.json\"}], \"b\": \"$schema\"}",
            ConfigurationSchema.unnamed("{\"a\": [{\"$schema\": \"../s.json\"}], \"$schema\": \"../s.json\", \"b\": \"$schema\"}", "../s.json"));
        assertEquals("{nope", ConfigurationSchema.unnamed("{nope", "../s.json"));
    }

    @Test
    void aFileOnAnotherDriveIsShownAsItIs() {
        // paths that cannot be relativized, as those on two drives of Windows
        Path elsewhere = Path.of("relative", "application.json");
        assertEquals(elsewhere.toAbsolutePath().toString(), EditorConfiguration.shown(Path.of("").toAbsolutePath(), elsewhere));
        Path project = Path.of("").toAbsolutePath();
        assertEquals(Path.of("resources", "application.json").toString(), EditorConfiguration.shown(project, project.resolve("resources/application.json")));
    }

    @Test
    void aClassPathThatDescribesNoConfigurationHasNoSchema(@TempDir Path directory) throws IOException {
        assertNull(ConfigurationSchema.write(directory.resolve("schemas"), List.of()));
    }

    @Test
    void preservesBomCrlfAndEscapesSchemaReference() {
        String input = "\uFEFF{\r\n  \"a\": 1\r\n}\r\n";
        String updated = ConfigurationSchema.named(input, "../s\"x.json");
        assertEquals("\uFEFF{\r\n  \"$schema\": \"../s\\\"x.json\",\r\n  \"a\": 1\r\n}\r\n", updated);
    }

    @Test
    void aReferenceIsWrittenAsAJsonString() {
        assertEquals("{\n  \"$schema\": \"a\\\\b\\b\\f\\n\\r\\t\\u0001\"\n}", ConfigurationSchema.named("{}", "a\\b\b\f\n\r\t\u0001"));
    }

    @Test
    void textBeforeTheObjectIsNoConfigurationToName(@TempDir Path directory) throws IOException {
        assertEquals("// {}", ConfigurationSchema.named("// {}", "../s.json"));
        assertEquals(List.of(), ConfigurationSchema.name(directory.resolve("resources"), directory.resolve("s.json")));
        assertEquals("../s.json", ConfigurationSchema.relativeSchemaReference(directory.resolve("resources"), directory.resolve("s.json")));
    }
}
