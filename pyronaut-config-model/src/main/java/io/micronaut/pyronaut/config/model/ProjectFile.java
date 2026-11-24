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
package io.micronaut.pyronaut.config.model;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The kind of file a project is described in: what the file is called, where it has the name and the version of the
 * project, where the settings of the tool, and how it writes their keys.
 *
 * <p>The settings are specified once, in {@link PyprojectConfigSpec}, at the paths they have in a
 * {@code pyproject.toml}: {@code tool.pyronaut.dependencies.development-runtime}. A file of another kind has the same
 * setting at the path {@link #path(String)} gives, which is the one its reader looks at, its errors name and its
 * schema describes: {@code micronaut.dependencies.developmentRuntime} in a {@code package.json}. A setting that is
 * of one language is no setting of the file of another, and {@link #path(String)} has none for it.</p>
 */
public final class ProjectFile {

    /**
     * The {@code pyproject.toml} of a Python project.
     */
    public static final ProjectFile PYPROJECT = new ProjectFile("pyproject.toml", "project", "tool.pyronaut", Keys.KEBAB,
        false, PyprojectConfigSpec.TYPESCRIPT, List.of(), Map.of());

    /**
     * The {@code project.toml} beside the build of a Java project that has Python sources.
     */
    public static final ProjectFile PROJECT_TOML = new ProjectFile("project.toml", "project", "tool.pyronaut", Keys.KEBAB,
        false, PyprojectConfigSpec.TYPESCRIPT, List.of(), Map.of());

    /**
     * The {@code package.json} of a TypeScript project: the name and the version are the package's, and the settings
     * are its {@code "micronaut"} field, in the camel case the rest of the file is written in. A key the tool does
     * not know is refused there, since nothing else reads the field.
     */
    public static final ProjectFile PACKAGE_JSON = new ProjectFile("package.json", "", "micronaut", Keys.CAMEL,
        true, concat(PyprojectConfigSpec.PYTHON, List.of("project.dynamic", "build-system")),
        List.of("tool.pyronaut.core.version", "tool.pyronaut.platform.version"),
        Map.of(
            "tool.pyronaut.sources.resources", "resources",
            "tool.pyronaut.sources.test-resources", "test-resources",
            "tool.pyronaut.packaging.format", "fat-jar"
        ));

    private static final String PROJECT = "project";
    private static final String SETTINGS = "tool.pyronaut";

    private final String name;
    private final String project;
    private final String settings;
    private final Keys keys;
    private final boolean strict;
    private final List<String> absent;
    private final List<String> shorthand;
    private final Map<String, Object> defaults;

    @SuppressWarnings("checkstyle:ParameterNumber")
    private ProjectFile(String name, String project, String settings, Keys keys, boolean strict, List<String> absent,
                        List<String> shorthand, Map<String, Object> defaults) {
        this.name = name;
        this.project = project;
        this.settings = settings;
        this.keys = keys;
        this.strict = strict;
        this.absent = List.copyOf(absent);
        this.shorthand = List.copyOf(shorthand);
        this.defaults = Map.copyOf(defaults);
    }

    /**
     * How a file writes the keys of the settings.
     */
    public enum Keys {
        /**
         * As the specification has them: {@code development-runtime}.
         */
        KEBAB,
        /**
         * In camel case: {@code developmentRuntime}.
         */
        CAMEL;

        String of(String path) {
            if (this == KEBAB || path.indexOf('-') < 0) {
                return path;
            }
            StringBuilder written = new StringBuilder(path.length());
            boolean upper = false;
            for (int i = 0; i < path.length(); i++) {
                char c = path.charAt(i);
                if (c == '-') {
                    upper = true;
                } else {
                    written.append(upper ? Character.toUpperCase(c) : c);
                    upper = false;
                }
            }
            return written.toString();
        }
    }

    /**
     * The name of the file.
     *
     * @return what the file is called
     */
    public String name() {
        return name;
    }

    /**
     * Where the file has the settings.
     *
     * @return the path of the settings of the tool in the file
     */
    public String settings() {
        return settings;
    }

    /**
     * Whether the file is read strictly.
     *
     * @return whether a key of the settings that the specification does not have is an error of the file
     */
    public boolean strict() {
        return strict;
    }

    /**
     * The word of the file's format for a section.
     *
     * @return what the file calls a value that has keys
     */
    public String table() {
        return name.toLowerCase(Locale.ROOT).endsWith(".json") ? "object" : "table";
    }

    /**
     * Where this file has a setting.
     *
     * @param specified the path of a setting or of a section in the specification
     * @return its path in this file, or {@code null} where this file has no such setting
     */
    public String path(String specified) {
        for (String prefix : absent) {
            if (within(specified, prefix)) {
                return null;
            }
        }
        return located(specified);
    }

    /**
     * Where this file may have a setting.
     *
     * @param field a setting
     * @return the paths this file may have it at, the one it is specified at first and the older spellings a file
     *     that is not strict still reads after it, and none where this file has no such setting
     */
    public List<String> paths(PyprojectConfigSpec.FieldSpec field) {
        return paths(field.canonicalPath(), field.allPaths());
    }

    /**
     * Where this file may have a section.
     *
     * @param section a section of settings
     * @return the paths this file may have it at, and none where this file has no such section
     */
    public List<String> paths(PyprojectConfigSpec.SectionSpec section) {
        return paths(section.canonicalPath(), section.allPaths());
    }

    private List<String> paths(String specified, List<String> all) {
        if (path(specified) == null) {
            return List.of();
        }
        if (strict) {
            // a file nothing was written in before has no older spelling of a key
            return List.of(located(specified));
        }
        return all.stream().map(this::located).distinct().toList();
    }

    /**
     * Whether a version may stand for its section.
     *
     * @param specified the path of a setting whose last key is {@code version}
     * @return whether this file may give the version in place of the section, as {@code "platform": "5.2.4"}
     */
    public boolean shorthand(String specified) {
        return shorthand.contains(specified);
    }

    /**
     * The default of a setting in this file.
     *
     * @param field a setting
     * @return what it is where this file does not give it, which may differ by the layout projects of the file's
     *     language have
     */
    public Object defaultValue(PyprojectConfigSpec.FieldSpec field) {
        Object here = defaults.get(field.canonicalPath());
        return here != null ? here : field.defaultValue();
    }

    // The path of a setting here, whether or not this file has it
    String located(String specified) {
        if (within(specified, SETTINGS)) {
            return join(settings, keys.of(specified.substring(Math.min(specified.length(), SETTINGS.length() + 1))));
        }
        if (within(specified, PROJECT)) {
            return join(project, specified.substring(Math.min(specified.length(), PROJECT.length() + 1)));
        }
        return specified;
    }

    private static boolean within(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix) && path.charAt(prefix.length()) == '.';
    }

    private static String join(String table, String rest) {
        if (table.isEmpty()) {
            return rest;
        }
        return rest.isEmpty() ? table : table + "." + rest;
    }

    private static List<String> concat(List<String> first, List<String> second) {
        return java.util.stream.Stream.concat(first.stream(), second.stream()).toList();
    }

    @Override
    public String toString() {
        return name;
    }
}
