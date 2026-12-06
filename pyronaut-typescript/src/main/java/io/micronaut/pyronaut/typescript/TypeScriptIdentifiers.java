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

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * TypeScript and Java-package safe identifier naming helpers for generated code.
 */
final class TypeScriptIdentifiers {

    private static final Set<String> RESERVED_IDENTIFIERS = Set.of(
        "abstract", "any", "as", "async", "await", "bigint", "boolean", "break", "case", "catch", "class",
        "const", "continue", "debugger", "declare", "default", "delete", "do", "else", "enum", "export",
        "extends", "false", "finally", "for", "from", "function", "get", "implements", "import", "in",
        "infer", "instanceof", "interface", "is", "keyof", "let", "module", "namespace", "never", "new",
        "null", "number", "object", "of", "override", "package", "private", "protected", "public",
        "readonly", "require", "return", "satisfies", "set", "static", "string", "super", "switch",
        "symbol", "this", "throw", "true", "try", "type", "typeof", "undefined", "unique", "unknown",
        "var", "void", "while", "with", "yield"
    );

    private static final Map<String, String> IRREGULAR_SINGULARS = Map.ofEntries(
        Map.entry("People", "Person"),
        Map.entry("Children", "Child"),
        Map.entry("Men", "Man"),
        Map.entry("Women", "Woman"),
        Map.entry("Cookies", "Cookie"),
        Map.entry("Statuses", "Status"),
        Map.entry("Aliases", "Alias"),
        Map.entry("Processes", "Process"),
        Map.entry("Quizzes", "Quiz")
    );

    private TypeScriptIdentifiers() {
    }

    static String camel(String dashed, boolean capital) {
        StringBuilder text = new StringBuilder();
        for (String word : dashed.split("-")) {
            text.append(text.isEmpty() && !capital
                ? word
                : word.substring(0, 1).toUpperCase(Locale.ROOT) + word.substring(1));
        }
        return text.toString();
    }

    static String safeVariableName(String raw) {
        String lower = raw.substring(0, 1).toLowerCase(Locale.ROOT) + raw.substring(1);
        return RESERVED_IDENTIFIERS.contains(lower) ? lower + "Value" : lower;
    }

    static String singular(String plural) {
        for (Map.Entry<String, String> irregular : IRREGULAR_SINGULARS.entrySet()) {
            if (plural.equals(irregular.getKey())) {
                return irregular.getValue();
            }
            if (plural.endsWith(irregular.getKey())) {
                return plural.substring(0, plural.length() - irregular.getKey().length()) + irregular.getValue();
            }
        }
        if (plural.endsWith("ies") && plural.length() > 4) {
            return plural.substring(0, plural.length() - 3) + "y";
        }
        for (String ending : List.of("sses", "xes", "ches", "shes")) {
            if (plural.endsWith(ending)) {
                return plural.substring(0, plural.length() - 2);
            }
        }
        if (plural.endsWith("s") && !plural.endsWith("ss") && plural.length() > 2) {
            return plural.substring(0, plural.length() - 1);
        }
        return plural + "Item";
    }
}
