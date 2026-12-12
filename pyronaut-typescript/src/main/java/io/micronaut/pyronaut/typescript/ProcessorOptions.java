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
import java.util.Optional;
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
 * line. So is only a key that javac takes as the key of an option, each of its parts a Java identifier: a key such as
 * {@code micronaut.security.basic-auth.enabled} is none, and is left to the application, which reads it itself.</p>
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
        return read(resourceRoots, false).orElseThrow();
    }

    /**
     * @param resourceRoots the directories of the resources of a project
     * @return the options, or nothing where a configuration is no JSON: a file that somebody is in the middle of
     *     editing says nothing of them yet
     * @throws IOException if the configuration cannot be read
     */
    static Optional<List<String>> whereReadable(List<Path> resourceRoots) throws IOException {
        return read(resourceRoots, true);
    }

    /**
     * @param configuration a configuration, as JSON
     * @return the options, each as {@code -Akey=value}, in the order of their keys
     */
    static List<String> of(String configuration) {
        return collectOptions(configuration).map(ProcessorOptions::toArguments).orElse(List.of());
    }

    private static Optional<List<String>> read(List<Path> resourceRoots, boolean strict) throws IOException {
        Map<String, Boolean> merged = new TreeMap<>();
        for (Path root : resourceRoots) {
            Path file = root.resolve(FILE);
            if (Files.isRegularFile(file)) {
                Optional<Map<String, Boolean>> options = collectOptions(Files.readString(file, StandardCharsets.UTF_8));
                if (options.isPresent()) {
                    options.get().forEach(merged::putIfAbsent);
                } else if (strict) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of(toArguments(merged));
    }

    // nothing where the configuration is no JSON
    private static Optional<Map<String, Boolean>> collectOptions(String configuration) {
        Object parsed;
        try {
            parsed = Json.parse(configuration);
        } catch (RuntimeException _) {
            // a file that is no JSON is reported where the application reads it
            return Optional.empty();
        }
        Map<String, Boolean> switches = new TreeMap<>();
        collect("", parsed, switches);
        return Optional.of(switches);
    }

    private static List<String> toArguments(Map<String, Boolean> switches) {
        List<String> options = new ArrayList<>(switches.size());
        switches.forEach((key, value) -> options.add("-A" + key + "=" + value));
        return options;
    }

    private static void collect(String key, Object value, Map<String, Boolean> switches) {
        if (value instanceof Boolean on) {
            if (key.startsWith(PREFIX + ".") && isOptionKey(key)) {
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

    /**
     * @param key the key of an option
     * @return whether javac takes it as the key of an option of the processors: Java identifiers joined by dots
     */
    static boolean isOptionKey(String key) {
        for (String part : key.split("\\.", -1)) {
            if (part.isEmpty() || !Character.isJavaIdentifierStart(part.codePointAt(0))
                || !part.codePoints().skip(1).allMatch(Character::isJavaIdentifierPart)) {
                return false;
            }
        }
        return true;
    }
}
