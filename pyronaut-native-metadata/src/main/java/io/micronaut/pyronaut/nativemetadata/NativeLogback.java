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
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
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

    private static final Pattern CLASS = Pattern.compile("\\bclass\\s*=\\s*([\"'])([A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)+)\\1");
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern INCLUDE = Pattern.compile("<include\\b[^>]*?\\bresource\\s*=\\s*([\"'])([^\"']+)\\1");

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
     * @return the resources it includes with {@code <include resource="..."/>}, whose classes Logback makes as
     *     well: those of an included file are any name
     */
    public static Set<String> includes(String configuration) {
        Set<String> included = new LinkedHashSet<>();
        Matcher matcher = INCLUDE.matcher(COMMENT.matcher(configuration).replaceAll(""));
        while (matcher.find()) {
            String resource = matcher.group(2).strip();
            included.add(resource.startsWith("/") ? resource.substring(1) : resource);
        }
        return included;
    }

    /**
     * @param configuration a configuration of Logback, as XML
     * @return the classes it names in a {@code class} attribute, but for a name that a property gives when the
     *     application starts, which nothing here can know
     */
    public static Set<String> classes(String configuration) {
        Set<String> classes = new TreeSet<>();
        Matcher named = CLASS.matcher(COMMENT.matcher(configuration).replaceAll(""));
        while (named.find()) {
            classes.add(named.group(2));
        }
        return classes;
    }

    /**
     * @param classes the names of classes
     * @return the configuration that has each of them made and its public methods called by reflection, as the
     *     content of a {@code reflect-config.json} file
     */
    public static String configuration(Collection<String> classes) {
        StringBuilder builder = new StringBuilder("[\n");
        for (Iterator<String> each = classes.iterator(); each.hasNext();) {
            // a name is one the pattern above took: letters, digits, dots, underscores and dollar signs
            builder.append("  {\n    \"name\": \"").append(each.next()).append("\",\n")
                .append("    \"allPublicConstructors\": true,\n    \"allPublicMethods\": true\n  }")
                .append(each.hasNext() ? ",\n" : "\n");
        }
        return builder.append("]\n").toString();
    }
}
