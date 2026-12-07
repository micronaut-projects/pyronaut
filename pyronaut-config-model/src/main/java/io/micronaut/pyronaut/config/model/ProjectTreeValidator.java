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

import java.math.BigInteger;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Validates parsed configuration trees against a {@link ProjectFile} schema specification.
 */
final class ProjectTreeValidator {

    // the settings whose values were always read in any case, as their readers normalize them
    private static final Set<String> ANY_CASE = Set.of("tool.pyronaut.test.mode", "tool.pyronaut.processor.mode", "tool.pyronaut.test.engine");

    private final ProjectFile kind;

    ProjectTreeValidator(ProjectFile kind) {
        this.kind = kind;
    }

    void validate(JsonNode tree) {
        if (kind.strict()) {
            refuseUnknown(tree);
        }
        validateAllFields(tree);
    }

    private void validateAllFields(JsonNode tree) {
        for (FieldSpec field : kind.fields()) {
            validateField(tree, field);
        }
    }

    private void validateField(JsonNode tree, FieldSpec field) {
        for (String path : kind.paths(field)) {
            JsonNode value = ProjectModelReader.node(tree, path);
            if (value == null || value.isNull()) {
                continue;
            }
            validateFieldValue(field, value);
            return;
        }
        if (kind.shorthand(field)) {
            String section = kind.path(field.canonicalPath());
            int dot = section.lastIndexOf('.');
            if (dot > 0) {
                JsonNode shorthandValue = ProjectModelReader.node(tree, section.substring(0, dot));
                if (shorthandValue != null && !shorthandValue.isNull() && shorthandValue.isString()) {
                    validateEnumIfApplicable(field, shorthandValue.getStringValue());
                }
            }
        }
    }

    private void validateFieldValue(FieldSpec field, JsonNode value) {
        switch (field.type()) {
            case STRING -> validateString(field, value);
            case BOOLEAN -> {
                if (!value.isBoolean()) {
                    throw invalidType(field.canonicalPath(), "boolean");
                }
            }
            case INTEGER -> validateInteger(field, value);
            case STRING_ARRAY -> validateStringArray(field, value);
            case STRING_MAP -> validateStringMap(field, value);
            case STRING_ARRAY_MAP -> validateStringArrayMap(field, value);
            default -> throw new IllegalArgumentException("Unsupported field type: " + field.type());
        }
    }

    private void validateString(FieldSpec field, JsonNode value) {
        if (!value.isString()) {
            throw invalidType(field.canonicalPath(), "string");
        }
        validateEnumIfApplicable(field, value.getStringValue());
    }

    private void validateInteger(FieldSpec field, JsonNode value) {
        Number raw = value.isNumber() ? value.getNumberValue() : null;
        if (!(raw instanceof Integer || raw instanceof Long || raw instanceof BigInteger)) {
            throw invalidType(field.canonicalPath(), "integer");
        }
        BigInteger integer = raw instanceof BigInteger bigInteger
            ? bigInteger
            : BigInteger.valueOf(raw.longValue());
        if (integer.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0
            || integer.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) < 0) {
            throw new ProjectModelException("Invalid value for '" + name(field.canonicalPath()) + "': integer out of range");
        }
    }

    private void validateStringArray(FieldSpec field, JsonNode value) {
        if (!value.isArray()) {
            throw invalidType(field.canonicalPath(), "array");
        }
        for (int i = 0; i < value.size(); i++) {
            JsonNode element = value.get(i);
            if (element == null || !element.isString()) {
                throw new ProjectModelException(
                    "Invalid type for '" + name(field.canonicalPath()) + "[" + i + "]': expected string");
            }
        }
    }

    private void validateStringMap(FieldSpec field, JsonNode value) {
        if (!value.isObject()) {
            throw invalidType(field.canonicalPath(), kind.table());
        }
        for (Map.Entry<String, JsonNode> entry : value.entries()) {
            JsonNode entryValue = entry.getValue();
            if (entryValue == null || !entryValue.isString()) {
                throw new ProjectModelException(
                    "Invalid type for '" + name(field.canonicalPath()) + "." + entry.getKey() + "': expected string");
            }
        }
    }

    private void validateStringArrayMap(FieldSpec field, JsonNode value) {
        if (!value.isObject()) {
            throw invalidType(field.canonicalPath(), kind.table());
        }
        for (Map.Entry<String, JsonNode> entry : value.entries()) {
            validateStringArrayEntry(field, entry.getKey(), entry.getValue());
        }
    }

    private void validateStringArrayEntry(FieldSpec field, String key, JsonNode array) {
        if (array == null || !array.isArray()) {
            throw new ProjectModelException(
                "Invalid type for '" + name(field.canonicalPath()) + "." + key + "': expected array");
        }
        for (JsonNode item : array.values()) {
            if (item == null || !item.isString()) {
                throw new ProjectModelException(
                    "Invalid type for '" + name(field.canonicalPath()) + "." + key + "': expected string array");
            }
        }
    }

    private void validateEnumIfApplicable(FieldSpec field, String raw) {
        if (field.enumValues().isEmpty() || raw == null || raw.isBlank()) {
            return;
        }
        String normalized = raw.trim();
        if (kind.values(field).contains(normalized)) {
            return;
        }
        if (ANY_CASE.contains(field.canonicalPath())
            && kind.values(field).stream().anyMatch(value -> value.equalsIgnoreCase(normalized))) {
            return;
        }
        throw new ProjectModelException(
            "Invalid value for '" + name(field.canonicalPath()) + "': expected one of " + kind.values(field));
    }

    private void refuseUnknown(JsonNode tree) {
        JsonNode settings = ProjectModelReader.node(tree, kind.settings());
        if (settings == null || settings.isNull()) {
            return;
        }
        if (!settings.isObject()) {
            throw new ProjectModelException("Invalid type for '" + kind.settings() + "': expected " + kind.table());
        }
        Set<String> fields = new HashSet<>();
        Set<String> sections = new HashSet<>();
        Set<String> shorthands = new HashSet<>();
        for (FieldSpec field : kind.fields()) {
            for (String path : kind.paths(field)) {
                addPath(path, kind.shorthand(field), fields, sections, shorthands);
            }
        }
        refuseUnknown(settings, kind.settings(), fields, sections, shorthands);
    }

    // a field's path, the sections it is in and, where a string may stand for its section, that section
    private static void addPath(String path,
                                boolean shorthand,
                                Set<String> fields,
                                Set<String> sections,
                                Set<String> shorthands) {
        fields.add(path);
        for (int dot = path.lastIndexOf('.'); dot > 0; dot = path.lastIndexOf('.', dot - 1)) {
            sections.add(path.substring(0, dot));
        }
        int lastDot = path.lastIndexOf('.');
        if (shorthand && lastDot > 0) {
            shorthands.add(path.substring(0, lastDot));
        }
    }

    private void refuseUnknown(JsonNode table,
                               String path,
                               Set<String> fields,
                               Set<String> sections,
                               Set<String> shorthands) {
        for (Map.Entry<String, JsonNode> entry : table.entries()) {
            String at = path + "." + entry.getKey();
            // a key is one name: a key "a.b" is no section a with a setting b, which the readers would not find
            if (entry.getKey().indexOf('.') >= 0) {
                throw new ProjectModelException("Unknown setting '" + at + "': a key names one setting or section, and nests by an object");
            }
            if (!fields.contains(at)) {
                if (!sections.contains(at)) {
                    throw new ProjectModelException(
                        "Unknown setting '" + at + "'" + known(path, entry.getKey(), fields, sections));
                }
                refuseUnknownInSection(entry.getValue(), at, fields, sections, shorthands);
            }
        }
    }

    private void refuseUnknownInSection(JsonNode value,
                                        String at,
                                        Set<String> fields,
                                        Set<String> sections,
                                        Set<String> shorthands) {
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isObject()) {
            refuseUnknown(value, at, fields, sections, shorthands);
        } else if (!(value.isString() && shorthands.contains(at))) {
            throw new ProjectModelException(
                "Invalid type for '" + at + "': expected " + (shorthands.contains(at) ? "string or " : "") + kind.table());
        }
    }

    private String known(String path, String key, Set<String> fields, Set<String> sections) {
        String respelled = path + "." + ProjectFile.Keys.CAMEL.of(key.replace('_', '-'));
        if (fields.contains(respelled) || sections.contains(respelled)) {
            return ": it is written '" + respelled + "'";
        }
        if (kind.leftOut(path + "." + key)) {
            return ": a project that is described in " + kind.name() + " does not have it";
        }
        return kind.elsewhere(path + "." + key) ? ": it is a setting of the projects of another language" : "";
    }

    private ProjectModelException invalidType(String key, String expected) {
        return new ProjectModelException("Invalid type for '" + name(key) + "': expected " + expected);
    }

    private String name(String specified) {
        return kind.path(specified);
    }
}
