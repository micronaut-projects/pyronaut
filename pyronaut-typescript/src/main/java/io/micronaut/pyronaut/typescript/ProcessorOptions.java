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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What the configuration of an application says that an annotation processor reads as the application is built.
 * Micronaut OpenAPI writes which operations need a token from {@code @Secured}, and does so where the configuration
 * says that Micronaut Security is on: it reads {@code application.yml} and {@code application.properties} of a Java
 * project, and knows nothing of the {@code application.json} of a project in TypeScript. So what that file switches
 * on and off under {@code micronaut.security} is given to the processors as options, which Micronaut OpenAPI reads
 * before any file.
 *
 * <p>Only a value that is true or false is passed on. A secret is no such value, and an option is on a command
 * line.</p>
 */
final class ProcessorOptions {

    private static final String FILE = "application.json";
    private static final String PREFIX = "micronaut.security";

    private ProcessorOptions() {
    }

    /**
     * @param resourceRoots the directories of the resources of a project
     * @return the options, each as {@code -Akey=value}, in the order of their keys
     * @throws IOException if the configuration cannot be read
     */
    static List<String> of(List<Path> resourceRoots) throws IOException {
        Map<String, Boolean> merged = new TreeMap<>();
        for (Path root : resourceRoots) {
            Path file = root.resolve(FILE);
            if (Files.isRegularFile(file)) {
                collectOptions(Files.readString(file, StandardCharsets.UTF_8)).forEach(merged::putIfAbsent);
            }
        }
        return toArguments(merged);
    }

    /**
     * @param configuration a configuration, as JSON
     * @return the options, each as {@code -Akey=value}, in the order of their keys
     */
    static List<String> of(String configuration) {
        return toArguments(collectOptions(configuration));
    }

    private static Map<String, Boolean> collectOptions(String configuration) {
        Object parsed;
        try {
            parsed = Json.parse(configuration);
        } catch (RuntimeException e) {
            // a file that is no JSON is reported where the application reads it
            return Map.of();
        }
        Map<String, Boolean> switches = new TreeMap<>();
        collect("", parsed, switches);
        return switches;
    }

    private static List<String> toArguments(Map<String, Boolean> switches) {
        List<String> options = new ArrayList<>(switches.size());
        switches.forEach((key, value) -> options.add("-A" + key + "=" + value));
        return options;
    }

    private static void collect(String key, Object value, Map<String, Boolean> switches) {
        if (value instanceof Boolean on) {
            if (key.startsWith(PREFIX + ".")) {
                validateOptionKey(key);
                switches.put(key, on);
            }
        } else if (value instanceof Map<?, ?> object) {
            object.forEach((name, inner) -> {
                String segment = String.valueOf(name);
                String nextKey = key.isEmpty() ? segment : key + "." + segment;
                collect(nextKey, inner, switches);
            });
        }
    }

    private static void validateOptionKey(String key) {
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '=') {
                throw new IllegalArgumentException("Invalid annotation processor option key: '" + key + "'");
            }
        }
    }
}
