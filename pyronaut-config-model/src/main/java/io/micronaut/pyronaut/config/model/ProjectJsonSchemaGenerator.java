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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates the JSON schema of a kind of project file, with a strict subtree for the settings of the tool.
 */
public final class ProjectJsonSchemaGenerator {
    private static final String TYPE = "type";
    private static final String JSON_OBJECT = "object";
    private static final String JSON_STRING = "string";
    private static final String PROPERTIES = "properties";
    private static final String ADDITIONAL_PROPERTIES = "additionalProperties";

    /**
     * The schema of a kind of project file.
     *
     * @param file a kind of project file
     * @return the schema of the settings as that kind of file has them, in a file that is otherwise free
     */
    public String generate(ProjectFile file) {
        return generate(file, "Micronaut " + file.name() + " schema", "Schema for the Micronaut settings under '" + file.settings() + "' in " + file.name() + ".");
    }

    /**
     * The schema of a kind of project file, under a title of its own.
     *
     * @param file a kind of project file
     * @param title the title of the schema
     * @param description what the schema says it describes
     * @return the schema
     */
    public String generate(ProjectFile file, String title, String description) {
        ObjectSchema root = objectSchema(true);
        root.put("$schema", "http://json-schema.org/draft-07/schema#");
        root.put("title", title);
        root.put("description", description);

        for (ProjectConfigSpec.FieldSpec field : file.fields()) {
            // the path a setting is specified at first, and what is left of its other paths in this kind of file after it
            List<String> paths = file.paths(field);
            for (int i = 0; i < paths.size(); i++) {
                insertField(root, paths.get(i), fieldSchema(file, field, i > 0));
            }
        }
        for (ProjectConfigSpec.SectionSpec section : file.sections()) {
            for (String path : file.paths(section)) {
                markSection(root, path, section.strict());
            }
        }
        for (ProjectConfigSpec.FieldSpec field : file.fields()) {
            if (file.shorthand(field)) {
                // "platform": "5.2.4" for a section that has a version alone
                String path = file.path(field.canonicalPath());
                ensureObject(root, path.substring(0, path.lastIndexOf('.'))).put(TYPE, List.of(JSON_OBJECT, JSON_STRING));
            }
        }
        if (!file.path("project").isEmpty()) {
            ensureObject(root, file.path("project"));
        }
        if (file.has(ProjectConfigSpec.BUILD_SYSTEM_REQUIRES)) {
            // the table of a pyproject.toml that names what builds the project
            ensureObject(root, file.path("build-system"));
        }
        ObjectSchema settingsSchema = ensureObject(root, file.settings());
        if (file.strict()) {
            closeStrictContainers(settingsSchema);
        }

        return JsonWriter.write(root.values);
    }

    private static Object fieldSchema(ProjectFile file, ProjectConfigSpec.FieldSpec field, boolean alias) {
        LinkedHashMap<String, Object> schema = new LinkedHashMap<>();
        switch (field.type()) {
            case STRING -> schema.put(TYPE, JSON_STRING);
            case BOOLEAN -> schema.put(TYPE, "boolean");
            case INTEGER -> schema.put(TYPE, "integer");
            case STRING_ARRAY -> {
                schema.put(TYPE, "array");
                schema.put("items", Map.of(TYPE, JSON_STRING));
            }
            case STRING_MAP -> {
                schema.put(TYPE, JSON_OBJECT);
                schema.put(ADDITIONAL_PROPERTIES, Map.of(TYPE, JSON_STRING));
            }
            case STRING_ARRAY_MAP -> {
                schema.put(TYPE, JSON_OBJECT);
                schema.put(ADDITIONAL_PROPERTIES, Map.of(TYPE, "array", "items", Map.of(TYPE, JSON_STRING)));
            }
            default -> throw new IllegalArgumentException("Unsupported field type: " + field.type());
        }
        if (field.description() != null && !field.description().isBlank()) {
            String description = field.description();
            if (alias) {
                description = description + " Deprecated alias for '" + leafName(file.path(field.canonicalPath())) + "'.";
            }
            schema.put("description", description);
        }
        if (!field.enumValues().isEmpty()) {
            schema.put("enum", file.values(field));
        }
        if (file.isJson()) {
            // a JSON file may give a setting as null, which is read as though it were left out: its default
            schema.put(TYPE, List.of(schema.get(TYPE), "null"));
            if (schema.get("enum") instanceof List<?> values) {
                List<Object> nullable = new ArrayList<>(values);
                nullable.add(null);
                schema.put("enum", nullable);
            }
        }
        if (file.defaultValue(field) != null) {
            schema.put("default", file.defaultValue(field));
        }
        if (alias) {
            schema.put("deprecated", Boolean.TRUE);
            if (!file.isJson()) {
                schema.put("x-taplo", Map.of("hidden", Boolean.TRUE));
            }
        }
        return schema;
    }

    private static void insertField(ObjectSchema root, String path, Object leafSchema) {
        String[] segments = path.split("\\.");
        ObjectSchema current = root;
        for (int i = 0; i < segments.length - 1; i++) {
            current = current.child(segments[i]);
        }
        current.properties().putIfAbsent(segments[segments.length - 1], leafSchema);
    }

    private static void markSection(ObjectSchema root, String path, boolean strict) {
        ObjectSchema section = ensureObjectIfNotMapField(root, path);
        if (section != null) {
            section.setAdditionalProperties(strict ? Boolean.FALSE : Boolean.TRUE);
        }
    }

    @SuppressWarnings("unchecked")
    private static ObjectSchema ensureObjectIfNotMapField(ObjectSchema root, String path) {
        String[] segments = path.split("\\.");
        ObjectSchema current = root;
        for (int i = 0; i < segments.length; i++) {
            Object existing = current.properties().get(segments[i]);
            if (i == segments.length - 1
                && existing instanceof Map<?, ?> map
                && !(map.get(ADDITIONAL_PROPERTIES) instanceof Boolean)
                && !map.containsKey(PROPERTIES)) {
                return null;
            }
            current = current.child(segments[i]);
        }
        return current;
    }

    @SuppressWarnings("unchecked")
    private static void closeStrictContainers(ObjectSchema schema) {
        schema.setAdditionalProperties(Boolean.FALSE);
        for (Object childValue : schema.properties().values()) {
            if (childValue instanceof LinkedHashMap<?, ?> childMap && childMap.containsKey(PROPERTIES)) {
                closeStrictContainers(new ObjectSchema((LinkedHashMap<String, Object>) childMap));
            }
        }
    }

    private static ObjectSchema ensureObject(ObjectSchema root, String path) {
        String[] segments = path.split("\\.");
        ObjectSchema current = root;
        for (String segment : segments) {
            current = current.child(segment);
        }
        return current;
    }

    private static ObjectSchema objectSchema(boolean additionalProperties) {
        ObjectSchema schema = new ObjectSchema();
        schema.setAdditionalProperties(Boolean.valueOf(additionalProperties));
        return schema;
    }

    private static String leafName(String path) {
        int index = path.lastIndexOf('.');
        return index >= 0 ? path.substring(index + 1) : path;
    }

    private static final class ObjectSchema {
        private final LinkedHashMap<String, Object> values;

        private ObjectSchema() {
            this.values = new LinkedHashMap<>();
            values.put(TYPE, JSON_OBJECT);
            values.put(PROPERTIES, new LinkedHashMap<String, Object>());
        }

        private ObjectSchema(LinkedHashMap<String, Object> values) {
            this.values = values;
            this.values.putIfAbsent(TYPE, JSON_OBJECT);
            this.values.putIfAbsent(PROPERTIES, new LinkedHashMap<String, Object>());
        }

        @SuppressWarnings("unchecked")
        private LinkedHashMap<String, Object> properties() {
            return (LinkedHashMap<String, Object>) values.get(PROPERTIES);
        }

        private ObjectSchema child(String name) {
            Object existing = properties().get(name);
            if (existing instanceof LinkedHashMap<?, ?> existingMap) {
                return new ObjectSchema((LinkedHashMap<String, Object>) existingMap);
            }
            ObjectSchema child = objectSchema(true);
            properties().put(name, child.values);
            return child;
        }

        private void setAdditionalProperties(Object value) {
            values.put(ADDITIONAL_PROPERTIES, value);
        }

        private void put(String key, Object value) {
            values.put(key, value);
        }
    }

    private static final class JsonWriter {
        private JsonWriter() {
        }

        static String write(Object value) {
            StringBuilder builder = new StringBuilder();
            append(builder, value, 0);
            builder.append('\n');
            return builder.toString();
        }

        @SuppressWarnings("unchecked")
        private static void append(StringBuilder builder, Object value, int indent) {
            if (value == null) {
                builder.append("null");
                return;
            }
            if (value instanceof String stringValue) {
                builder.append('"').append(escape(stringValue)).append('"');
                return;
            }
            if (value instanceof Number || value instanceof Boolean) {
                builder.append(value);
                return;
            }
            if (value instanceof Map<?, ?> map) {
                appendObject(builder, (Map<String, Object>) map, indent);
                return;
            }
            if (value instanceof List<?> list) {
                appendArray(builder, list, indent);
                return;
            }
            throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass());
        }

        private static void appendObject(StringBuilder builder, Map<String, Object> map, int indent) {
            builder.append("{\n");
            List<Map.Entry<String, Object>> entries = new ArrayList<>(map.entrySet());
            for (int i = 0; i < entries.size(); i++) {
                Map.Entry<String, Object> entry = entries.get(i);
                indent(builder, indent + 2);
                builder.append('"').append(escape(entry.getKey())).append("\": ");
                append(builder, entry.getValue(), indent + 2);
                if (i + 1 < entries.size()) {
                    builder.append(',');
                }
                builder.append('\n');
            }
            indent(builder, indent);
            builder.append('}');
        }

        private static void appendArray(StringBuilder builder, List<?> list, int indent) {
            builder.append("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    builder.append(", ");
                }
                append(builder, list.get(i), indent);
            }
            builder.append("]");
        }

        private static void indent(StringBuilder builder, int indent) {
            builder.append(" ".repeat(Math.max(0, indent)));
        }

        private static String escape(String value) {
            StringBuilder escaped = new StringBuilder(value.length());
            for (int i = 0; i < value.length(); i++) {
                char ch = value.charAt(i);
                switch (ch) {
                    case '\\' -> escaped.append("\\\\");
                    case '"' -> escaped.append("\\\"");
                    case '\b' -> escaped.append("\\b");
                    case '\f' -> escaped.append("\\f");
                    case '\n' -> escaped.append("\\n");
                    case '\r' -> escaped.append("\\r");
                    case '\t' -> escaped.append("\\t");
                    default -> {
                        if (ch < 0x20) {
                            escaped.append(String.format("\\u%04x", (int) ch));
                        } else {
                            escaped.append(ch);
                        }
                    }
                }
            }
            return escaped.toString();
        }
    }
}
