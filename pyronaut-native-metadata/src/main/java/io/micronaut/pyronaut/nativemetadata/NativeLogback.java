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

import java.io.StringReader;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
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
    private static final Pattern CLASS_ATTR = Pattern.compile("\\b(?:class|converterClass)\\s*=\\s*([\"'])([^\"']+)\\1");
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern INCLUDE_RESOURCE = Pattern.compile("<include\\b[^>]*?\\bresource\\s*=\\s*([\"'])([^\"']+)\\1");

    private NativeLogback() {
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
     * @param configuration a configuration of Logback, as XML
     * @return the resources it includes with {@code <include resource="..."/>} or project-relative {@code file="..."}
     */
    public static Set<String> includes(String configuration) {
        Set<String> included = new LinkedHashSet<>();
        XMLInputFactory factory = secureXmlFactory();
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new StringReader(configuration));
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT && "include".equals(reader.getLocalName())) {
                    String resource = reader.getAttributeValue(null, "resource");
                    if (resource != null && !resource.isBlank()) {
                        String normalized = normalizeRelativeResource(resource);
                        if (normalized != null) {
                            included.add(normalized);
                        }
                    }
                    String file = reader.getAttributeValue(null, "file");
                    if (file != null && !file.isBlank()) {
                        String safeFile = normalizeProjectRelativeIncludeFile(file);
                        if (safeFile != null) {
                            included.add(safeFile);
                        }
                    }
                }
            }
            return included;
        } catch (XMLStreamException ignored) {
            Matcher matcher = INCLUDE_RESOURCE.matcher(COMMENT.matcher(configuration).replaceAll(""));
            while (matcher.find()) {
                String normalized = normalizeRelativeResource(matcher.group(2));
                if (normalized != null) {
                    included.add(normalized);
                }
            }
            return included;
        }
    }

    /**
     * @param configuration a configuration of Logback, as XML
     * @return the classes it names in a {@code class} or {@code converterClass} attribute, including
     *     {@code ${VAR:-defaultClass}} fallbacks
     */
    public static Set<String> classes(String configuration) {
        Set<String> classes = new TreeSet<>();
        XMLInputFactory factory = secureXmlFactory();
        try {
            XMLStreamReader reader = factory.createXMLStreamReader(new StringReader(configuration));
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    collectClassAttribute(reader.getAttributeValue(null, "class"), classes);
                    collectClassAttribute(reader.getAttributeValue(null, "converterClass"), classes);
                }
            }
            return classes;
        } catch (XMLStreamException ignored) {
            Matcher named = CLASS_ATTR.matcher(COMMENT.matcher(configuration).replaceAll(""));
            while (named.find()) {
                collectClassAttribute(named.group(2), classes);
            }
            return classes;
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

    private static String normalizeProjectRelativeIncludeFile(String file) {
        String trimmed = file.strip().replace('\\', '/');
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains("://")) {
            return null;
        }
        try {
            if (Path.of(trimmed).isAbsolute()) {
                return null;
            }
        } catch (RuntimeException e) {
            return null;
        }
        if (trimmed.equals("..") || trimmed.startsWith("../") || trimmed.contains("/../")) {
            return null;
        }
        return trimmed;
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
}
