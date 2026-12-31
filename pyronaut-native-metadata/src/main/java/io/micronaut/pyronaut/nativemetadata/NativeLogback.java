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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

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

    // possessive: a name is split at its dots alone, and nothing is given back to try another split
    private static final Pattern FQCN = Pattern.compile("[A-Za-z_$][\\w$]*+(?:\\.[A-Za-z_$][\\w$]*+)++");
    private static final Pattern PLACEHOLDER_DEFAULT = Pattern.compile("\\$\\{[^:}]+:-([^}]+)}");
    // a variable with a default that has no other variable in it
    private static final Pattern VARIABLE_DEFAULT = Pattern.compile("\\$\\{[^:${}]++:-([^${}]*+)}");
    private static final Pattern CLASS_ATTR = Pattern.compile("\\b(?:class|converterClass)\\s*=\\s*([\"'])([^\"']+)\\1");
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    // the drive of a path on Windows, which makes it absolute or relative to another directory than the application's
    private static final Pattern DRIVE = Pattern.compile("[A-Za-z]:");
    private static final Pattern INCLUDE = Pattern.compile("<include\\b[^>]*?\\b(resource|file)\\s*=\\s*([\"'])([^\"']+)\\2");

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
     * @param configuration a configuration of Logback, as the bytes of its file: the XML reader tells its encoding
     *                      by them, as Logback's does
     * @return what it names
     */
    public static Configuration read(byte[] configuration) {
        Set<String> classes = new TreeSet<>();
        Set<Include> included = new LinkedHashSet<>();
        try {
            XMLStreamReader reader = secureXmlFactory().createXMLStreamReader(new ByteArrayInputStream(configuration));
            while (reader.hasNext()) {
                if (reader.next() != XMLStreamConstants.START_ELEMENT) {
                    continue;
                }
                collectClassAttribute(reader.getAttributeValue(null, "class"), classes);
                collectClassAttribute(reader.getAttributeValue(null, "converterClass"), classes);
                if ("include".equals(reader.getLocalName())) {
                    addInclude(false, reader.getAttributeValue(null, "resource"), included);
                    addInclude(true, reader.getAttributeValue(null, "file"), included);
                }
            }
        } catch (XMLStreamException _) {
            // what is no XML is read as Logback's own text, as far as it goes
            classes.clear();
            included.clear();
            readText(new String(configuration, StandardCharsets.UTF_8), classes, included);
        }
        return new Configuration(classes, included);
    }

    private static void readText(String configuration, Set<String> classes, Set<Include> included) {
        String text = COMMENT.matcher(configuration).replaceAll("");
        Matcher named = CLASS_ATTR.matcher(text);
        while (named.find()) {
            collectClassAttribute(named.group(2), classes);
        }
        Matcher includes = INCLUDE.matcher(text);
        while (includes.find()) {
            addInclude(includes.group(1).equals("file"), includes.group(3), included);
        }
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

    // A path with the defaults of its variables, which is what Logback looks for where none of them is set. What a
    // variable is set to as the application runs is not known here.
    private static String withDefaults(String path) {
        String named = path;
        for (Matcher variable = VARIABLE_DEFAULT.matcher(named); variable.find(); variable = VARIABLE_DEFAULT.matcher(named)) {
            named = named.substring(0, variable.start()) + variable.group(1) + named.substring(variable.end());
        }
        return named;
    }

    private static void addInclude(boolean file, String path, Set<Include> included) {
        if (path != null && !path.isBlank()) {
            String named = withDefaults(path);
            String normalized = file ? normalizeProjectRelativeIncludeFile(named) : normalizeRelativeResource(named);
            if (normalized != null) {
                included.add(new Include(file, normalized));
            }
        }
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

    private static XMLInputFactory secureXmlFactory() {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return factory;
    }

    private static void collectClassAttribute(String raw, Set<String> classes) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String candidate = raw.strip();
        if (FQCN.matcher(candidate).matches()) {
            classes.add(candidate);
            return;
        }
        Matcher fallback = PLACEHOLDER_DEFAULT.matcher(candidate);
        if (fallback.matches()) {
            String defaulted = fallback.group(1).strip();
            if (FQCN.matcher(defaulted).matches()) {
                classes.add(defaulted);
            }
        }
    }

    private static String normalizeRelativeResource(String resource) {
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
    private static String normalizeProjectRelativeIncludeFile(String file) {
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
     * @param includes what it includes, a path that has a variable by the default of the variable
     */
    public record Configuration(Set<String> classes, Set<Include> includes) {
    }
}
