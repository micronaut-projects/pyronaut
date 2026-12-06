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
package io.micronaut.pyronaut.nativemetadata;

import java.util.Collection;
import java.util.Iterator;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The resources of an application that a native executable is told of. An image has a resource of its class path
 * only where its configuration names it: the build plugins of GraalVM find the resources of a project and write
 * that configuration, and what builds an executable without them writes it here.
 */
public final class NativeResources {

    /** The name of the file of the configuration, in a directory {@code native-image} is given. */
    public static final String FILE_NAME = "resource-config.json";

    private NativeResources() {
    }

    /**
     * @param resources the names of the resources, each as the class path has it
     * @return the configuration that includes each of them by its name, as the content of a
     *     {@code resource-config.json} file
     */
    public static String configuration(Collection<String> resources) {
        StringBuilder builder = new StringBuilder();
        builder.append("{\n");
        builder.append("  \"resources\": {\n");
        builder.append("    \"includes\": [\n");
        for (Iterator<String> each = resources.iterator(); each.hasNext();) {
            String normalized = each.next().replace('\\', '/');
            builder.append("      {\n");
            builder.append("        \"pattern\": \"");
            builder.append(escapeJson(Pattern.quote(normalized)));
            builder.append("\"\n");
            builder.append("      }");
            if (each.hasNext()) {
                builder.append(',');
            }
            builder.append('\n');
        }
        builder.append("    ],\n");
        builder.append("    \"excludes\": []\n");
        builder.append("  },\n");
        builder.append("  \"bundles\": []\n");
        builder.append("}\n");
        return builder.toString();
    }

    private static String escapeJson(String value) {
        StringBuilder builder = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            switch (current) {
                case '\\' -> builder.append("\\\\");
                case '"' -> builder.append("\\\"");
                case '\b' -> builder.append("\\b");
                case '\f' -> builder.append("\\f");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (current < 0x20) {
                        builder.append(String.format(Locale.ROOT, "\\u%04x", (int) current));
                    } else {
                        builder.append(current);
                    }
                }
            }
        }
        return builder.toString();
    }
}
