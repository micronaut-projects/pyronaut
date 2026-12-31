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

import io.micronaut.pyronaut.resolve.MicronautApplicationJsonSchemaBundler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
        String reference = relativeSchemaReference(resources, schema);
        for (Path file : configurationFiles(resources)) {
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
     * Takes the entry that names the schema out of the configuration files of a directory that name it, where no jar
     * describes the configuration any more and the schema was removed. An entry that names another schema is the
     * project's, and stays.
     *
     * @param resources a directory of resources
     * @param schema    the schema that was written before
     * @return the files that name the schema no more
     * @throws IOException if a file cannot be read or written
     */
    static List<Path> unname(Path resources, Path schema) throws IOException {
        List<Path> unnamed = new ArrayList<>();
        String reference = relativeSchemaReference(resources, schema);
        for (Path file : configurationFiles(resources)) {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            String without = unnamed(text, reference);
            if (!without.equals(text)) {
                Files.writeString(file, without, StandardCharsets.UTF_8);
                unnamed.add(file);
            }
        }
        return unnamed;
    }

    /**
     * @param json      a configuration in JSON
     * @param reference where the schema was, from the file
     * @return the configuration without the entry of its object that names the schema, or as it was where its object
     *     names another schema, or none, or it is no object
     */
    static String unnamed(String json, String reference) {
        String bom = json.startsWith("\uFEFF") ? "\uFEFF" : "";
        String body = bom.isEmpty() ? json : json.substring(1);
        try {
            if (!(Json.parse(body) instanceof Map<?, ?>)) {
                return json;
            }
        } catch (IllegalArgumentException e) {
            return json;
        }
        int[] member = rootMember(body, ENTRY.substring(1, ENTRY.length() - 1), reference);
        if (member.length == 0) {
            return json;
        }
        int start = member[0];
        int end = member[1];
        Matcher following = Pattern.compile("\\s*,").matcher(body).region(end, body.length());
        if (following.lookingAt()) {
            // an entry with others after it: the comma that ends it goes with it
            end = following.end();
        } else {
            // the last entry: the comma before it goes with it, where there is one
            int before = start;
            while (before > 0 && Character.isWhitespace(body.charAt(before - 1))) {
                before--;
            }
            if (before > 0 && body.charAt(before - 1) == ',') {
                start = before - 1;
            }
        }
        return bom + body.substring(0, start) + body.substring(end);
    }

    // The offsets of a member of the top-level object with the key and the string value, as JSON reads them: from the
    // white space before its key to past the quote that ends its value; none where the object has no such member.
    // What is in a string, or in an object or an array within, is no member of it.
    private static int[] rootMember(String body, String key, String value) {
        int depth = 0;
        int afterPrevious = 0;
        int at = 0;
        while (at < body.length()) {
            char c = body.charAt(at);
            if (c == '"') {
                int close = stringEnd(body, at);
                if (close < 0) {
                    return new int[0];
                }
                int colon = skipWhitespace(body, close + 1);
                boolean isKey = depth == 1 && colon < body.length() && body.charAt(colon) == ':';
                if (isKey && key.equals(decoded(body, at, close))) {
                    int valueStart = skipWhitespace(body, colon + 1);
                    int valueEnd = valueStart < body.length() && body.charAt(valueStart) == '"' ? stringEnd(body, valueStart) : -1;
                    if (valueEnd >= 0 && value.equals(decoded(body, valueStart, valueEnd))) {
                        return new int[] {afterPrevious, valueEnd + 1};
                    }
                }
                at = close + 1;
                continue;
            }
            if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            }
            if (depth == 1 && (c == '{' || c == ',')) {
                afterPrevious = at + 1;
            }
            at++;
        }
        return new int[0];
    }

    // The string of JSON between two quotes, as JSON reads it, escapes and all; null where it is none
    private static String decoded(String text, int open, int close) {
        try {
            return Json.parse(text.substring(open, close + 1)) instanceof String string ? string : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // The offset of the quote that closes the string a quote opens, or -1 where none does
    private static int stringEnd(String text, int open) {
        int at = open + 1;
        while (at < text.length()) {
            char c = text.charAt(at);
            if (c == '"') {
                return at;
            }
            at += c == '\\' ? 2 : 1;
        }
        return -1;
    }

    private static int skipWhitespace(String text, int from) {
        int at = from;
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
            at++;
        }
        return at;
    }

    // The configuration files of a directory that are written in JSON, in the order of their names
    private static List<Path> configurationFiles(Path resources) throws IOException {
        if (!Files.isDirectory(resources)) {
            return List.of();
        }
        try (Stream<Path> all = Files.list(resources)) {
            return all.filter(file -> file.getFileName().toString().matches("application(-[^.]+)?\\.json") && Files.isRegularFile(file)).sorted().toList();
        }
    }

    static String relativeSchemaReference(Path resources, Path schema) {
        Path normalizedResources = resources.toAbsolutePath().normalize();
        Path normalizedSchema = schema.toAbsolutePath().normalize();
        try {
            return normalizedResources.relativize(normalizedSchema).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            // Different drive roots on Windows cannot be relativized
            return normalizedSchema.toUri().toString();
        }
    }

    /**
     * @param json      a configuration in JSON
     * @param reference where its schema is, from the file
     * @return the configuration with a first entry that names the schema, or as it was where its object has such
     *     an entry, or it is no object: a "$schema" anywhere else in it, as a value or the key of an object within,
     *     names no schema of the file
     */
    static String named(String json, String reference) {
        String bom = json.startsWith("\uFEFF") ? "\uFEFF" : "";
        String body = bom.isEmpty() ? json : json.substring(1);
        int open = body.indexOf('{');
        if (open < 0 || !body.substring(0, open).isBlank()) {
            return json;
        }
        try {
            if (!(Json.parse(body) instanceof Map<?, ?> object) || object.containsKey(ENTRY.substring(1, ENTRY.length() - 1))) {
                return json;
            }
        } catch (IllegalArgumentException e) {
            // no JSON: it is the application's to say what is wrong with it, not this
            return json;
        }
        String lineBreak = body.contains("\r\n") ? "\r\n" : "\n";
        String rest = body.substring(open + 1);
        String entry = lineBreak + "  " + ENTRY + ": \"" + escapeJsonString(reference) + "\"";
        return bom + body.substring(0, open + 1) + entry
            + (rest.stripLeading().startsWith("}") ? lineBreak + rest.stripLeading() : "," + rest);
    }

    private static String escapeJsonString(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
