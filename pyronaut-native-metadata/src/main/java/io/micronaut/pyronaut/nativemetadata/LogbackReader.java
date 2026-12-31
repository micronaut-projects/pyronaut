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

import io.micronaut.pyronaut.nativemetadata.NativeLogback.Include;
import io.micronaut.pyronaut.nativemetadata.NativeLogback.Source;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Reads a configuration of Logback, and what it includes, in the two passes Logback reads them in. The first goes from
 * the start to the end: a property is defined for what comes after it, and what is included is read where it is
 * included, with the properties there are. The second makes the appenders and what they have, with the properties as
 * the first left them. Which branch of a condition Logback takes is known as the application runs alone: both are
 * read, and a property has each of the values it may have after them.
 *
 * @param <E> what fails where a configuration cannot be read
 */
final class LogbackReader<E extends Exception> {

    // possessive: a name is split at its dots alone, and nothing is given back to try another split
    private static final Pattern FQCN = Pattern.compile("[A-Za-z_$][\\w$]*+(?:\\.[A-Za-z_$][\\w$]*+)++");
    // of what is no XML: the start or the end of an element, or an attribute with its value
    private static final Pattern TOKEN = Pattern.compile("<(/?+)([A-Za-z][\\w.-]*+)|(?<![\\w.-])([A-Za-z][\\w.-]*+)\\s*+=\\s*+(?:\"([^\"]*+)\"|'([^']*+)')");
    // the attributes that are looked at
    private static final Set<String> ATTRIBUTES = Set.of("class", "converterClass", "resource", "file", "name", "value");
    private static final String IF = "if";
    private static final String THEN = "then";
    private static final String ELSE = "else";
    private static final Set<String> CONDITIONS = Set.of(IF, THEN, ELSE);
    // more than the name of a class, a path or a value of either is long, than a configuration has properties and
    // conditions in one another, and than a property has values
    private static final int MAX_TEXT = 1024;
    private static final int MAX_PROPERTIES = 1000;
    private static final int MAX_CONDITIONS = 32;
    private static final int MAX_VALUES = 16;
    // the values of a property that is not set
    private static final Set<String> NOT_SET = Collections.singleton(null);

    private final Source<E> source;
    private final Set<String> classes = new TreeSet<>();
    // the names of classes that have a variable, as they are written
    private final Set<String> variableClasses = new LinkedHashSet<>();
    // the configurations that are read now, each included by another of them
    private final Set<Include> reading = new HashSet<>();
    private boolean found;

    LogbackReader(Source<E> source) {
        this.source = source;
    }

    /**
     * @param entry the configuration Logback starts with
     * @return the classes it and what it includes name, or null where it is not there
     * @throws E if one of them cannot be read
     */
    Set<String> read(Include entry) throws E {
        Properties defined = included(entry, new Properties());
        if (!found) {
            return null;
        }
        for (String name : variableClasses) {
            collectClasses(name, defined);
        }
        return classes;
    }

    // Reads what is included: the properties after it. One that includes itself, by way of others or not, is read once.
    private Properties included(Include include, Properties defined) throws E {
        if (!reading.add(include)) {
            return defined;
        }
        try {
            byte[] configuration = source.read(include);
            if (configuration == null) {
                return defined;
            }
            found = true;
            return firstPass(configuration, defined);
        } finally {
            reading.remove(include);
        }
    }

    private Properties firstPass(byte[] configuration, Properties defined) throws E {
        Properties properties = defined;
        Deque<Condition> conditions = new ArrayDeque<>();
        // the conditions that are deeper in one another than they are told apart
        int deeper = 0;
        for (Element element : elements(configuration)) {
            if (!CONDITIONS.contains(element.name())) {
                properties = read(element, properties);
            } else if (element.name().equals(IF)) {
                if (!element.end() && (deeper > 0 || conditions.size() == MAX_CONDITIONS)) {
                    deeper++;
                } else if (!element.end()) {
                    conditions.push(new Condition(properties));
                } else if (deeper > 0) {
                    deeper--;
                } else if (!conditions.isEmpty()) {
                    properties = conditions.pop().after(properties);
                }
            } else if (deeper == 0 && !conditions.isEmpty()) {
                properties = element.end() ? conditions.peek().branchRead(element.name(), properties) : conditions.peek().before();
            }
        }
        // of what is no XML, and has conditions that do not end
        while (!conditions.isEmpty()) {
            properties = conditions.pop().after(properties);
        }
        return properties;
    }

    private Properties read(Element element, Properties defined) throws E {
        collectClass(element.attribute("class"), defined);
        collectClass(element.attribute("converterClass"), defined);
        return switch (element.name()) {
            case "property", "variable", "substitutionProperty" -> {
                // one that is read from a file or a resource is not known here
                if (element.attribute("name") != null && element.attribute("value") != null) {
                    defined.define(element.attribute("name").strip(), substituted(element.attribute("value"), defined));
                }
                yield defined;
            }
            case "include" -> include(true, element.attribute("file"), include(false, element.attribute("resource"), defined));
            default -> defined;
        };
    }

    private Properties include(boolean file, String path, Properties defined) throws E {
        Set<Include> includes = new LinkedHashSet<>();
        for (String named : substituted(path, defined)) {
            String normalized = named.isBlank() ? null : file ? NativeLogback.normalizeProjectRelativeIncludeFile(named) : NativeLogback.normalizeRelativeResource(named);
            if (normalized != null) {
                includes.add(new Include(file, normalized));
            }
        }
        Properties after = null;
        for (Include include : includes) {
            Properties read = included(include, includes.size() == 1 ? defined : defined.copy());
            after = after == null ? read : after.or(read);
        }
        return after == null ? defined : after;
    }

    // A class is made in either pass, by what it is of: it is named with the properties there are as it is read, and
    // with those there are in the end
    private void collectClass(String name, Properties defined) {
        if (name != null) {
            collectClasses(name, defined);
            if (name.contains("${") && name.length() <= MAX_TEXT) {
                variableClasses.add(name);
            }
        }
    }

    private void collectClasses(String name, Properties defined) {
        for (String named : substituted(name, defined)) {
            if (FQCN.matcher(named.strip()).matches()) {
                classes.add(named.strip());
            }
        }
    }

    // The elements of a configuration that have an attribute that is looked at, and those of a condition, in their order
    private static List<Element> elements(byte[] configuration) {
        List<Element> elements = new ArrayList<>();
        try {
            XMLStreamReader reader = secureXmlFactory().createXMLStreamReader(new ByteArrayInputStream(configuration));
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.END_ELEMENT && CONDITIONS.contains(reader.getLocalName())) {
                    elements.add(new Element(reader.getLocalName(), true, Map.of()));
                }
                if (event != XMLStreamConstants.START_ELEMENT) {
                    continue;
                }
                Map<String, String> attributes = new HashMap<>();
                for (int i = 0; i < reader.getAttributeCount(); i++) {
                    if (ATTRIBUTES.contains(reader.getAttributeLocalName(i))) {
                        attributes.put(reader.getAttributeLocalName(i), reader.getAttributeValue(i));
                    }
                }
                if (!attributes.isEmpty() || CONDITIONS.contains(reader.getLocalName())) {
                    elements.add(new Element(reader.getLocalName(), false, attributes));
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
            if (token.group(2) != null) {
                element = new Element(token.group(2), !token.group(1).isEmpty(), new HashMap<>());
                if (CONDITIONS.contains(element.name())) {
                    elements.add(element);
                }
            } else if (element != null && !element.end() && ATTRIBUTES.contains(token.group(3))) {
                if (element.attributes().isEmpty() && !CONDITIONS.contains(element.name())) {
                    elements.add(element);
                }
                element.attributes().putIfAbsent(token.group(3), token.group(4) != null ? token.group(4) : token.group(5));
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

    private static XMLInputFactory secureXmlFactory() {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return factory;
    }

    // A text with each of the values its variables may have, as far as there are not too many
    private static Set<String> substituted(String text, Properties defined) {
        Set<String> texts = new LinkedHashSet<>();
        Choices choices = new Choices(defined::values);
        int read = 0;
        do {
            String substituted = substituted(text, choices::value);
            if (substituted != null) {
                texts.add(substituted);
            }
        } while (++read < MAX_VALUES && choices.next());
        return texts;
    }

    /**
     * Replaces the variables of a text, as Logback does: by the property of the name, or else by the default the
     * variable has. What a variable is set to as the application runs is not known here. One with neither stays as it
     * is written, and a value is not looked into again: its own variables were replaced as it was defined.
     *
     * @param text   a text, or null
     * @param values the value of the property of a name, or null where it is not set
     * @return the text without those variables, or null where there is none, or where it is longer, before or after,
     *     than a name or a path can be
     */
    static String substituted(String text, UnaryOperator<String> values) {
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
                String value = values.apply(separator < 0 ? variable : variable.substring(0, separator));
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

    // An element of a configuration, or its end, with those of its attributes that are looked at
    private record Element(String name, boolean end, Map<String, String> attributes) {
        String attribute(String attribute) {
            return attributes.get(attribute);
        }
    }

    // The properties that are defined, each with the values it may have: a null among them is that it may not be set
    private static final class Properties {
        private final Map<String, Set<String>> defined;

        Properties() {
            this(new HashMap<>());
        }

        private Properties(Map<String, Set<String>> defined) {
            this.defined = defined;
        }

        Set<String> values(String name) {
            return defined.getOrDefault(name, NOT_SET);
        }

        void define(String name, Set<String> values) {
            if (values.isEmpty()) {
                defined.remove(name);
            } else if (defined.size() < MAX_PROPERTIES || defined.containsKey(name)) {
                Set<String> stripped = new LinkedHashSet<>();
                values.forEach(value -> stripped.add(value.strip()));
                defined.put(name, stripped);
            }
        }

        // a set of values is never changed: what defines a property gives it another
        Properties copy() {
            return new Properties(new HashMap<>(defined));
        }

        // these properties or the others
        Properties or(Properties others) {
            if (others == this) {
                return this;
            }
            Set<String> names = new HashSet<>(defined.keySet());
            names.addAll(others.defined.keySet());
            Map<String, Set<String>> either = new HashMap<>();
            for (String name : names) {
                Set<String> values = values(name);
                Set<String> other = others.values(name);
                if (!values.equals(other)) {
                    Set<String> both = new LinkedHashSet<>(values);
                    other.stream().filter(value -> !both.contains(value)).limit(Math.max(0, MAX_VALUES - both.size())).forEach(both::add);
                    values = both;
                }
                either.put(name, values);
            }
            return new Properties(either);
        }
    }

    // A condition, with the properties there are before it
    private static final class Condition {
        private final Properties before;
        private final Set<String> branches = new HashSet<>();
        private Properties after;

        Condition(Properties before) {
            this.before = before;
        }

        Properties before() {
            return before.copy();
        }

        // the properties what follows a branch is read with, which are those there were before it
        Properties branchRead(String branch, Properties properties) {
            branches.add(branch);
            after = after == null ? properties : after.or(properties);
            return before();
        }

        // the properties after the condition, where neither branch is taken if it has no "else"
        Properties after(Properties last) {
            if (after == null) {
                return last;
            }
            return branches.containsAll(Set.of(THEN, ELSE)) ? after : last.or(after);
        }
    }

    // The values the variables of a text have, one after another where one may have more: a variable has one value in
    // all of the text
    private static final class Choices {
        private final Function<String, Set<String>> values;
        private final List<Choice> made = new ArrayList<>();

        Choices(Function<String, Set<String>> values) {
            this.values = values;
        }

        String value(String name) {
            for (Choice choice : made) {
                if (choice.name.equals(name)) {
                    return choice.values.get(choice.index);
                }
            }
            Set<String> possible = values.apply(name);
            if (possible.size() > 1) {
                made.add(new Choice(name, new ArrayList<>(possible)));
            }
            return possible.iterator().next();
        }

        // whether there is another value to read the text with
        boolean next() {
            while (!made.isEmpty() && made.getLast().index + 1 == made.getLast().values.size()) {
                made.removeLast();
            }
            if (made.isEmpty()) {
                return false;
            }
            made.getLast().index++;
            return true;
        }
    }

    private static final class Choice {
        private final String name;
        private final List<String> values;
        private int index;

        Choice(String name, List<String> values) {
            this.name = name;
            this.values = values;
        }
    }
}
