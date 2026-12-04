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

import io.micronaut.pyronaut.install.MicronautApplicationJsonSchemaBundler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The schema of the application's configuration, for an editor. The jars an application runs with each say what
 * they are configured with, as fragments of a JSON schema; they are bundled into one file, as Pyronaut bundles them
 * for a configuration in TOML. A configuration in JSON names its schema in a {@code $schema} entry, which an editor
 * completes and checks the file by, and which the application reads as a property nothing asks for.
 */
final class ConfigurationSchema {

    static final String ENTRY = "\"$schema\"";

    private ConfigurationSchema() {
    }

    /**
     * Writes the schema, or leaves the one that was written for the same class path.
     *
     * @param schemas   the directory of the schemas of the project
     * @param classpath the class path the application runs with
     * @return the schema, or null where no jar of the class path describes its configuration
     * @throws IOException if the schema cannot be written
     */
    static Path write(Path schemas, List<Path> classpath) throws IOException {
        Path schema = schemas.resolve(MicronautApplicationJsonSchemaBundler.SCHEMA_FILE_NAME);
        MicronautApplicationJsonSchemaBundler.SchemaWriteResult written = new MicronautApplicationJsonSchemaBundler()
            .write(classpath.stream().map(Path::toString).toList(), schema);
        return written.status() == MicronautApplicationJsonSchemaBundler.Status.NONE ? null : schema;
    }

    /**
     * Names the schema in the configuration files of a directory that are written in JSON and name none.
     *
     * @param resources a directory of resources
     * @param schema    the schema
     * @return the files that name the schema now, and did not
     * @throws IOException if a file cannot be read or written
     */
    static List<Path> name(Path resources, Path schema) throws IOException {
        List<Path> named = new ArrayList<>();
        if (!Files.isDirectory(resources)) {
            return named;
        }
        List<Path> files;
        try (Stream<Path> all = Files.list(resources)) {
            files = all.filter(file -> file.getFileName().toString().matches("application(-[^.]+)?\\.json") && Files.isRegularFile(file)).sorted().toList();
        }
        String reference = resources.toAbsolutePath().normalize().relativize(schema.toAbsolutePath().normalize()).toString().replace('\\', '/');
        for (Path file : files) {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            String with = named(text, reference);
            if (!with.equals(text)) {
                Files.writeString(file, with, StandardCharsets.UTF_8);
                named.add(file);
            }
        }
        return named;
    }

    /**
     * @param json      a configuration in JSON
     * @param reference where its schema is, from the file
     * @return the configuration with a first entry that names the schema, or as it was where its object has such
     *     an entry, or it is no object: a "$schema" anywhere else in it, as a value or the key of an object within,
     *     names no schema of the file
     */
    static String named(String json, String reference) {
        int open = json.indexOf('{');
        if (open < 0 || !json.substring(0, open).isBlank()) {
            return json;
        }
        try {
            if (!(Json.parse(json) instanceof Map<?, ?> object) || object.containsKey(ENTRY.substring(1, ENTRY.length() - 1))) {
                return json;
            }
        } catch (IllegalArgumentException e) {
            // no JSON: it is the application's to say what is wrong with it, not this
            return json;
        }
        String rest = json.substring(open + 1);
        String entry = "\n  " + ENTRY + ": \"" + reference.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        return json.substring(0, open + 1) + entry + (rest.stripLeading().startsWith("}") ? "\n" + rest.stripLeading() : "," + rest);
    }
}
