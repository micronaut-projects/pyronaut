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

import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The classes a configuration of Logback names, which a native executable is told of. Logback makes an appender, an
 * encoder or a layout from the name its configuration gives, by reflection, and sets what the configuration says of
 * it through its setters. An image has such a class for reflection only where it is told: the reachability metadata
 * of Logback names the ones most configurations use, and not, for one, the encoder that writes JSON. Without it the
 * appender has no encoder, and the application logs nothing.
 */
public final class NativeLogback {

    /** The name of the file of the configuration, in a directory {@code native-image} is given. */
    public static final String FILE_NAME = "reflect-config.json";

    // the drive of a path on Windows, which makes it absolute or relative to another directory than the application's
    private static final Pattern DRIVE = Pattern.compile("[A-Za-z]:");

    private NativeLogback() {
    }

    /**
     * @return the configurations Logback looks for at the root of the class path as it starts, in its order: it reads
     *     the first of them the class path has, and what that includes
     */
    public static List<String> entryConfigurations() {
        return List.of("logback-test.xml", "logback.xml");
    }

    /**
     * @param name the name of a resource, as the class path has it
     * @return whether it is a configuration Logback reads: {@code logback.xml}, {@code logback-test.xml}, or another
     *     file named so that a configuration includes
     */
    public static boolean isConfiguration(String name) {
        String file = name.substring(name.lastIndexOf('/') + 1);
        return file.startsWith("logback") && file.endsWith(".xml");
    }

    /**
     * Reads a configuration and what it includes, as Logback does: what is included is read where it is included, with
     * the properties defined before it, and may define others. What depends on a condition is read whichever way the
     * condition goes.
     *
     * @param entry  the configuration Logback starts with
     * @param source what has the configurations: it is asked for one each time it is included, which may be more often
     *               than once, but not within itself
     * @param <E>    what fails where one cannot be read
     * @return the classes they name in a {@code class} or {@code converterClass} attribute, or nothing where the entry
     *     is not there. A variable stands for the property of its name, or else for its default.
     * @throws E if a configuration cannot be read
     * @throws IllegalStateException if its properties and conditions may name more classes, or more to include, than
     *     are read
     */
    public static <E extends Exception> Optional<Set<String>> read(Include entry, Source<E> source) throws E {
        return Optional.ofNullable(new LogbackReader<>(source).read(entry));
    }

    /**
     * @param configuration a configuration of Logback, as the bytes of its file: the XML reader tells its encoding
     *                      by them, as Logback's does
     * @return what it names, by itself: the properties of what it includes are not known
     */
    public static Configuration read(byte[] configuration) {
        Set<Include> included = new LinkedHashSet<>();
        Include entry = new Include(false, "");
        Set<String> classes = NativeLogback.<RuntimeException>read(entry, include -> {
            if (include.equals(entry)) {
                return configuration;
            }
            included.add(include);
            return null;
        }).orElseThrow();
        return new Configuration(classes, included);
    }

    /**
     * @param configuration a configuration of Logback, as XML
     * @return the paths of the resources and files it includes
     */
    public static Set<String> includes(String configuration) {
        Set<String> paths = new LinkedHashSet<>();
        read(configuration.getBytes(StandardCharsets.UTF_8)).includes().forEach(include -> paths.add(include.path()));
        return paths;
    }

    /**
     * @param configuration a configuration of Logback, as XML
     * @return the classes it names in a {@code class} or {@code converterClass} attribute, including
     *     {@code ${VAR:-defaultClass}} fallbacks
     */
    public static Set<String> classes(String configuration) {
        return read(configuration.getBytes(StandardCharsets.UTF_8)).classes();
    }

    /**
     * @param classes the names of classes
     * @return the configuration that has each of them made and its public methods called by reflection, as the
     *     content of a {@code reflect-config.json} file
     */
    public static String configuration(Collection<String> classes) {
        StringBuilder builder = new StringBuilder("[\n");
        for (Iterator<String> each = classes.iterator(); each.hasNext();) {
            builder.append("  {\n    \"name\": \"").append(escapeJson(each.next())).append("\",\n")
                .append("    \"allPublicConstructors\": true,\n    \"allPublicMethods\": true\n  }")
                .append(each.hasNext() ? ",\n" : "\n");
        }
        return builder.append("]\n").toString();
    }

    /**
     * Renders the GraalVM v1 unified {@code reachability-metadata.json} reflection object for {@code classes}.
     *
     * @param classes the class names to register for reflection
     * @return the JSON content of {@code reachability-metadata.json}
     */
    public static String reachabilityMetadataConfiguration(Collection<String> classes) {
        StringBuilder builder = new StringBuilder("{\n  \"reflection\": [\n");
        for (Iterator<String> each = classes.iterator(); each.hasNext();) {
            builder.append("    {\n      \"type\": \"").append(escapeJson(each.next())).append("\",\n")
                .append("      \"allPublicConstructors\": true,\n      \"allPublicMethods\": true\n    }")
                .append(each.hasNext() ? ",\n" : "\n");
        }
        return builder.append("  ]\n}\n").toString();
    }

    static String normalizeRelativeResource(String resource) {
        String stripped = resource.strip().replace('\\', '/');
        while (stripped.startsWith("/")) {
            stripped = stripped.substring(1);
        }
        if (stripped.isEmpty() || stripped.equals("..") || stripped.startsWith("../") || stripped.contains("/../")) {
            return null;
        }
        return stripped;
    }

    // A file relative to the directory the application runs in: not an absolute one, on any system, not a URL, and
    // none that leads out of the directory or that is no path at all
    static String normalizeProjectRelativeIncludeFile(String file) {
        String trimmed = file.strip().replace('\\', '/');
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains("://") || DRIVE.matcher(trimmed).lookingAt()
            || trimmed.equals("..") || trimmed.startsWith("../") || trimmed.contains("/../") || !isPath(trimmed)) {
            return null;
        }
        return trimmed;
    }

    private static boolean isPath(String file) {
        try {
            Path.of(file);
            return true;
        } catch (InvalidPathException _) {
            return false;
        }
    }

    private static String escapeJson(String value) {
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
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    /**
     * What has the configurations of Logback.
     *
     * @param <E> what fails where one cannot be read
     */
    @FunctionalInterface
    public interface Source<E extends Exception> {
        /**
         * @param include a configuration
         * @return the bytes of its file, or null where there is none
         * @throws E if it cannot be read
         */
        byte[] read(Include include) throws E;
    }

    /**
     * What a configuration includes.
     *
     * @param file whether it is a file, which {@code <include file="..."/>} names relative to the directory the
     *             application runs in, or else a resource of the class path, which {@code <include resource="..."/>}
     *             names
     * @param path the path of the file or the name of the resource
     */
    public record Include(boolean file, String path) {
    }

    /**
     * What a configuration names.
     *
     * @param classes  the classes it names in a {@code class} or {@code converterClass} attribute, including
     *                 {@code ${VAR:-defaultClass}} fallbacks
     * @param includes what it includes, a path that has a variable by the property of its name or by its default
     */
    public record Configuration(Set<String> classes, Set<Include> includes) {
    }
}
