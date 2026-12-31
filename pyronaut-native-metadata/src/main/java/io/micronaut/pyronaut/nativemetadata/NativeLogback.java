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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    // of what is no XML: the start of an element, or an attribute with its value
    private static final Pattern TOKEN = Pattern.compile("<([A-Za-z][\\w.-]*+)|(?<![\\w.-])([A-Za-z][\\w.-]*+)\\s*+=\\s*+(?:\"([^\"]*+)\"|'([^']*+)')");
    // the attributes that are looked at
    private static final Set<String> ATTRIBUTES = Set.of("class", "converterClass", "resource", "file", "name", "value");
    private static final Set<String> PROPERTY_ELEMENTS = Set.of("property", "variable", "substitutionProperty");
    // more than the name of a class, a path or a value of either is long, and than a configuration has properties
    private static final int MAX_TEXT = 4096;
    private static final int MAX_PROPERTIES = 1000;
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
     * @param configuration a configuration of Logback, as the bytes of its file: the XML reader tells its encoding
     *                      by them, as Logback's does
     * @return what it names, by itself: the properties of what it includes are not known
     */
    public static Configuration read(byte[] configuration) {
        Set<Include> included = new LinkedHashSet<>();
        Set<String> classes = NativeLogback.<RuntimeException>read(configuration, new HashMap<>(), included::add);
        return new Configuration(classes, included);
    }

    /**
     * Reads a configuration as Logback does, from its start to its end: a property is defined from where it is, for
     * what comes after it, and what is included is read where it is included, with the properties there are, and may
     * define others.
     *
     * @param configuration a configuration of Logback, as the bytes of its file
     * @param properties    the properties defined before it, which those it defines are added to
     * @param inclusion     what reads a configuration this one includes
     * @param <E>           what fails where one cannot be read
     * @return the classes it names itself in a {@code class} or {@code converterClass} attribute. A variable stands
     *     for the property of its name, or else for its default.
     * @throws E if a configuration this one includes cannot be read
     */
    public static <E extends Exception> Set<String> read(byte[] configuration, Map<String, String> properties, Inclusion<E> inclusion) throws E {
        Set<String> classes = new TreeSet<>();
        for (Element element : elements(configuration)) {
            collectClass(substituted(element.attribute("class"), properties), classes);
            collectClass(substituted(element.attribute("converterClass"), properties), classes);
            if (PROPERTY_ELEMENTS.contains(element.name())) {
                define(element, properties);
            } else if (element.name().equals("include")) {
                include(false, substituted(element.attribute("resource"), properties), inclusion);
                include(true, substituted(element.attribute("file"), properties), inclusion);
            }
        }
        return classes;
    }

    // A property that is written out. One that is read from a file or a resource is not known here.
    private static void define(Element element, Map<String, String> properties) {
        String name = element.attribute("name");
        String value = element.attribute("value");
        if (name == null || value == null) {
            return;
        }
        String defined = substituted(value, properties);
        if (defined == null) {
            properties.remove(name.strip());
        } else if (properties.size() < MAX_PROPERTIES || properties.containsKey(name.strip())) {
            properties.put(name.strip(), defined.strip());
        }
    }

    // The elements of a configuration that have an attribute that is looked at, in their order
    private static List<Element> elements(byte[] configuration) {
        List<Element> elements = new ArrayList<>();
        try {
            XMLStreamReader reader = secureXmlFactory().createXMLStreamReader(new ByteArrayInputStream(configuration));
            while (reader.hasNext()) {
                if (reader.next() != XMLStreamConstants.START_ELEMENT) {
                    continue;
                }
                Map<String, String> attributes = new HashMap<>();
                for (int i = 0; i < reader.getAttributeCount(); i++) {
                    if (ATTRIBUTES.contains(reader.getAttributeLocalName(i))) {
                        attributes.put(reader.getAttributeLocalName(i), reader.getAttributeValue(i));
                    }
                }
                if (!attributes.isEmpty()) {
                    elements.add(new Element(reader.getLocalName(), attributes));
                }
            }
            return elements;
        } catch (XMLStreamException _) {
            // what is no XML is read as Logback's own text, as far as it goes
            return elementsOfText(new String(configuration, StandardCharsets.UTF_8));
        }
    }

    private static List<Element> elementsOfText(String configuration) {
        List<Element> elements = new ArrayList<>();
        Element element = null;
        Matcher token = TOKEN.matcher(uncommented(configuration));
        while (token.find()) {
            if (token.group(1) != null) {
                element = new Element(token.group(1), new HashMap<>());
            } else if (element != null && ATTRIBUTES.contains(token.group(2))) {
                if (element.attributes().isEmpty()) {
                    elements.add(element);
                }
                element.attributes().putIfAbsent(token.group(2), token.group(3) != null ? token.group(3) : token.group(4));
            }
        }
        return elements;
    }

    private static String uncommented(String text) {
        StringBuilder kept = new StringBuilder(text.length());
        int from = 0;
        for (int start = text.indexOf("<!--"); start >= 0; start = text.indexOf("<!--", from)) {
            int end = text.indexOf("-->", start + 4);
            if (end < 0) {
                break;
            }
            kept.append(text, from, start);
            from = end + 3;
        }
        return kept.append(text, from, text.length()).toString();
    }

    /**
     * Replaces the variables of a text, as Logback does: by the property of the name, or else by the default the
     * variable has. What a variable is set to as the application runs is not known here. One with neither stays as it
     * is written, and a value is not looked into again: its own variables were replaced as it was defined.
     *
     * @param text       a text, or null
     * @param properties the properties
     * @return the text without those variables, or null where there is none, or where it is longer, before or after,
     *     than a name or a path can be
     */
    static String substituted(String text, Map<String, String> properties) {
        if (text == null || text.length() > MAX_TEXT) {
            return null;
        }
        StringBuilder written = new StringBuilder(text.length());
        // where each variable starts that has not ended yet
        Deque<Integer> starts = new ArrayDeque<>();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '$' && i + 1 < text.length() && text.charAt(i + 1) == '{') {
                starts.push(written.length());
                written.append("${");
                i++;
            } else if (c == '}' && !starts.isEmpty()) {
                int start = starts.pop();
                String variable = written.substring(start + 2);
                int separator = variable.indexOf(":-");
                String value = properties.get(separator < 0 ? variable : variable.substring(0, separator));
                if (value == null && separator >= 0) {
                    value = variable.substring(separator + 2);
                }
                if (value == null) {
                    written.append(c);
                } else {
                    written.setLength(start);
                    written.append(value);
                }
            } else {
                written.append(c);
            }
            if (written.length() > MAX_TEXT) {
                return null;
            }
        }
        return written.toString();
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

    private static <E extends Exception> void include(boolean file, String path, Inclusion<E> inclusion) throws E {
        if (path != null && !path.isBlank()) {
            String normalized = file ? normalizeProjectRelativeIncludeFile(path) : normalizeRelativeResource(path);
            if (normalized != null) {
                inclusion.include(new Include(file, normalized));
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

    private static void collectClass(String name, Set<String> classes) {
        if (name != null && FQCN.matcher(name.strip()).matches()) {
            classes.add(name.strip());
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

    // An element of a configuration, with those of its attributes that are looked at
    private record Element(String name, Map<String, String> attributes) {
        String attribute(String attribute) {
            return attributes.get(attribute);
        }
    }

    /**
     * What reads a configuration that another includes.
     *
     * @param <E> what fails where it cannot be read
     */
    @FunctionalInterface
    public interface Inclusion<E extends Exception> {
        /**
         * @param include what is included
         * @throws E if it cannot be read
         */
        void include(Include include) throws E;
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
