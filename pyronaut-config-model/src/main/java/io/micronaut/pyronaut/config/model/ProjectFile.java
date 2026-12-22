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

import io.micronaut.pyronaut.config.model.ProjectConfigSpec.FieldSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.SectionSpec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The kind of file a project is described in, which the language of the project brings: what the file is called,
 * where it has the name and the version of the project, where the settings of the tool and how it writes their keys,
 * and the settings the language adds to those every project has.
 *
 * <p>The settings every project has are specified once, in {@link ProjectConfigSpec}, at the paths they have in a
 * {@code pyproject.toml}: {@code tool.pyronaut.dependencies.development-runtime}. A file of another kind has the same
 * setting at the path {@link #path(String)} gives, which is the one its reader looks at, its errors name and its
 * schema describes: {@code micronaut.dependencies.developmentRuntime} in a {@code package.json}.</p>
 *
 * <p>The settings of a language are specified the same way by the language, which says where among the others they
 * stand, and reads them into an object of its own: {@link ProjectModel.Settings#language(Class)} has it. The file of
 * another language has none of them: they are not read from it, its schema has none, and where it is read strictly
 * they are refused.</p>
 */
public final class ProjectFile {

    // where the specification of every project puts the name and version, and the settings of the tool
    private static final String SPECIFIED_PROJECT = "project";
    private static final String SPECIFIED_SETTINGS = "tool.pyronaut";

    private final String name;
    private final String project;
    private final String settings;
    private final Keys keys;
    private final boolean strict;
    private final List<FieldSpec> fields;
    private final List<SectionSpec> sections;
    private final List<FieldSpec> left;
    private final Set<String> specified;
    private final Set<String> shorthand;
    private final Map<String, Object> defaults;
    private final Map<String, List<String>> accepted;
    private final List<ProjectModel.PackagingFormat> formats;
    private final Function<Values, ?> language;
    private final List<ProjectFile> others;

    private ProjectFile(Builder builder) {
        this.name = builder.name;
        this.project = builder.project;
        this.settings = builder.settings;
        this.keys = builder.keys;
        this.strict = builder.strict;
        List<FieldSpec> every = placed(ProjectConfigSpec.FIELDS, builder.fields, FieldSpec::canonicalPath);
        this.fields = every.stream().filter(field -> !builder.leftOut(field.canonicalPath())).toList();
        this.left = every.stream().filter(field -> builder.leftOut(field.canonicalPath())).toList();
        this.sections = placed(ProjectConfigSpec.STRICT_SECTIONS, builder.sections, SectionSpec::canonicalPath).stream()
            .filter(section -> !builder.leftOut(section.canonicalPath())).toList();
        Set<String> paths = new HashSet<>();
        fields.forEach(field -> paths.add(field.canonicalPath()));
        sections.forEach(section -> paths.add(section.canonicalPath()));
        this.specified = Set.copyOf(paths);
        this.shorthand = Set.copyOf(builder.shorthand);
        this.defaults = Map.copyOf(builder.defaults);
        this.accepted = Map.copyOf(builder.accepted);
        List<String> packaged = accepted.get(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT.canonicalPath());
        this.formats = builder.formats().stream().filter(format -> packaged == null || packaged.contains(format.value())).toList();
        Object packaging = defaultValue(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT);
        if (formats.stream().noneMatch(format -> format.value().equals(packaging))) {
            throw new IllegalArgumentException("The packaging format of " + name + " where it gives none, " + packaging + ", is not one it may give: "
                + formats.stream().map(ProjectModel.PackagingFormat::value).toList());
        }
        this.language = builder.language;
        this.others = List.copyOf(builder.others);
    }

    /**
     * Starts the description of a kind of project file.
     *
     * @param name what the file is called
     * @return what describes it, as a {@code pyproject.toml} is laid out until it is told otherwise
     */
    public static Builder named(String name) {
        return new Builder(name);
    }

    // The settings every project has, with those of the language before the ones they were placed before
    private static <T> List<T> placed(List<T> shared, Map<String, List<T>> added, Function<T, String> path) {
        List<T> all = new ArrayList<>(shared.size() + added.size());
        Set<String> anchors = new HashSet<>(added.keySet());
        for (T one : shared) {
            List<T> before = added.get(path.apply(one));
            if (before != null) {
                all.addAll(before);
                anchors.remove(path.apply(one));
            }
            all.add(one);
        }
        all.addAll(added.getOrDefault("", List.of()));
        anchors.remove("");
        if (!anchors.isEmpty()) {
            throw new IllegalArgumentException("Not settings every project has: " + anchors);
        }
        return List.copyOf(all);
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
     * @return whether a key of the settings that no setting of the file has is an error of the file
     */
    public boolean strict() {
        return strict;
    }

    /**
     * Whether this kind of file is written in JSON.
     *
     * @return whether the file name ends with {@code .json}
     */
    public boolean isJson() {
        return name.toLowerCase(Locale.ROOT).endsWith(".json");
    }

    /**
     * The word of the file's format for a section.
     *
     * @return what the file calls a value that has keys
     */
    public String table() {
        return isJson() ? "object" : "table";
    }

    /**
     * The settings of the file.
     *
     * @return those every project has and those of the language of the file, in the order they are listed in
     */
    public List<FieldSpec> fields() {
        return fields;
    }

    /**
     * The sections of the settings of the file.
     *
     * @return those every project has and those of the language of the file
     */
    public List<SectionSpec> sections() {
        return sections;
    }

    /**
     * Where this file has what the specification has at a path.
     *
     * @param specified a path of the specification, of a setting or of a section
     * @return the path in this file
     */
    public String path(String specified) {
        if (within(specified, SPECIFIED_SETTINGS)) {
            return join(settings, keys.of(specified.substring(Math.min(specified.length(), SPECIFIED_SETTINGS.length() + 1))));
        }
        if (within(specified, SPECIFIED_PROJECT)) {
            return join(project, specified.substring(Math.min(specified.length(), SPECIFIED_PROJECT.length() + 1)));
        }
        return specified;
    }

    /**
     * Whether a setting is one of this file.
     *
     * @param field a setting
     * @return whether it is one every project has or one of the language of the file
     */
    public boolean has(FieldSpec field) {
        return specified.contains(field.canonicalPath());
    }

    /**
     * Where this file may have a setting.
     *
     * @param field a setting
     * @return the paths this file may have it at, the one it is specified at first and the older spellings a file
     *     that is not strict still reads after it, and none where it is no setting of this file
     */
    public List<String> paths(FieldSpec field) {
        return paths(field.canonicalPath(), field.allPaths());
    }

    /**
     * Where this file may have a section.
     *
     * @param section a section of settings
     * @return the paths this file may have it at, and none where it is no section of this file
     */
    public List<String> paths(SectionSpec section) {
        return paths(section.canonicalPath(), section.allPaths());
    }

    private List<String> paths(String canonical, List<String> all) {
        if (!specified.contains(canonical)) {
            return List.of();
        }
        if (strict) {
            // a file nothing was written in before has no older spelling of a key
            return List.of(path(canonical));
        }
        return all.stream().map(this::path).distinct().toList();
    }

    /**
     * Whether a version may stand for its section.
     *
     * @param field a setting whose last key is {@code version}
     * @return whether this file may give the version in place of the section, as {@code "platform": "5.2.4"}
     */
    public boolean shorthand(FieldSpec field) {
        return shorthand.contains(field.canonicalPath());
    }

    /**
     * The default of a setting in this file.
     *
     * @param field a setting
     * @return what it is where this file does not give it, which may differ by the layout projects of the file's
     *     language have
     */
    public Object defaultValue(FieldSpec field) {
        Object here = defaults.get(field.canonicalPath());
        return here != null ? here : field.defaultValue();
    }

    /**
     * The values this file may give a setting.
     *
     * @param field a setting that is one of the values its specification lists
     * @return those of them the projects of the file's language can have
     */
    public List<String> values(FieldSpec field) {
        if (field.canonicalPath().equals(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT.canonicalPath())) {
            return formats.stream().map(ProjectModel.PackagingFormat::value).toList();
        }
        return accepted.getOrDefault(field.canonicalPath(), field.enumValues());
    }

    /**
     * The packaging formats this file may give: the ones every language has and the ones of the file's language,
     * less what the language does not package its projects as.
     *
     * @return the formats, in the order they are listed
     */
    public List<ProjectModel.PackagingFormat> formats() {
        return formats;
    }

    /**
     * @param value what the file gives for the packaging format
     * @return the format
     * @throws IllegalArgumentException if it is not a format this file may give
     */
    public ProjectModel.PackagingFormat format(String value) {
        for (ProjectModel.PackagingFormat format : formats) {
            if (format.value().equals(value)) {
                return format;
            }
        }
        throw new IllegalArgumentException("Unsupported packaging format: " + value);
    }

    /**
     * Reads the settings of the language of the file.
     *
     * @param values the settings of a file of this kind
     * @return the object of them, or {@code null} where the language has none
     */
    Object language(Values values) {
        return language.apply(values);
    }

    /**
     * Whether a key this file does not know is a setting every project has that the projects of this file do not:
     * one the language {@link Builder#without(String...) left out}.
     *
     * @param path the path of the key in this file
     * @return whether a setting that was left out is there
     */
    boolean leftOut(String path) {
        for (FieldSpec field : left) {
            String here = path(field.canonicalPath());
            if (here.equals(path) || here.startsWith(path + ".")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a key this file does not know is a setting of the file of another language.
     *
     * @param path the path of the key in this file
     * @return whether a file named {@link Builder#beside(ProjectFile) beside} this one has a setting there
     */
    boolean elsewhere(String path) {
        for (ProjectFile other : others) {
            for (FieldSpec field : other.fields) {
                String here = path(field.canonicalPath());
                if (!has(field) && (here.equals(path) || here.startsWith(path + "."))) {
                    return true;
                }
            }
        }
        return false;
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

    @Override
    public String toString() {
        return name;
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
     * The settings of a file as they were read, for a language to make the object of its own settings of.
     *
     * <p>A value is looked for where the file has the setting, and is the default of the setting where the file does
     * not give it; one of another type than the setting's is an error of the file.</p>
     */
    public interface Values {

        /**
         * @param field a setting that is text
         * @return its value
         */
        String string(FieldSpec field);

        /**
         * @param field a setting that is true or false
         * @return its value
         */
        Boolean bool(FieldSpec field);

        /**
         * @param field a setting that is a list of texts
         * @return its value
         */
        List<String> strings(FieldSpec field);

        /**
         * @param field a setting that is one of the values its specification lists
         * @return its value, which is refused where it is none of them
         */
        String choice(FieldSpec field);

        /**
         * @param field a setting
         * @return what the file calls it, for a message about it
         */
        String name(FieldSpec field);
    }

    /**
     * Describes a kind of project file.
     */
    public static final class Builder {
        private final String name;
        private String project = SPECIFIED_PROJECT;
        private String settings = SPECIFIED_SETTINGS;
        private Keys keys = Keys.KEBAB;
        private boolean strict;
        private final Map<String, List<FieldSpec>> fields = new LinkedHashMap<>();
        private final Map<String, List<SectionSpec>> sections = new LinkedHashMap<>();
        private final Set<String> shorthand = new HashSet<>();
        private final Map<String, Object> defaults = new HashMap<>();
        private final Map<String, List<String>> accepted = new HashMap<>();
        private final Map<String, List<ProjectModel.PackagingFormat>> formats = new LinkedHashMap<>();
        private final List<String> without = new ArrayList<>();
        private Function<Values, ?> language = values -> null;
        private final List<ProjectFile> others = new ArrayList<>();

        private Builder(String name) {
            this.name = name;
        }

        /**
         * Where the file has the name and the version of the project.
         *
         * @param table the path of what has them, which is empty where the file itself has them
         * @return this
         */
        public Builder project(String table) {
            this.project = table;
            return this;
        }

        /**
         * Where the file has the settings of the tool.
         *
         * @param path the path of what has them
         * @param written how their keys are written
         * @return this
         */
        public Builder settings(String path, Keys written) {
            this.settings = path;
            this.keys = written;
            return this;
        }

        /**
         * Has the file read strictly: a key of the settings that no setting of the file has is an error, and a
         * setting has the one spelling it is specified with. That is for a file nothing else reads the settings of
         * and nothing was written in before.
         *
         * @return this
         */
        public Builder strict() {
            this.strict = true;
            return this;
        }

        /**
         * Adds settings of the language.
         *
         * @param before the setting every project has that they stand before, where the settings are listed, or
         *     {@code null} where they stand after all of them
         * @param added the settings
         * @return this
         */
        public Builder fields(FieldSpec before, FieldSpec... added) {
            fields.computeIfAbsent(before == null ? "" : before.canonicalPath(), key -> new ArrayList<>()).addAll(List.of(added));
            return this;
        }

        /**
         * Adds sections of the settings of the language.
         *
         * @param before the path of the section every project has that they stand before, or {@code null}
         * @param added the sections
         * @return this
         */
        public Builder sections(String before, SectionSpec... added) {
            sections.computeIfAbsent(before == null ? "" : before, key -> new ArrayList<>()).addAll(List.of(added));
            return this;
        }

        /**
         * Lets a version stand for its section, as {@code "platform": "5.2.4"}.
         *
         * @param version a setting whose last key is {@code version}
         * @return this
         */
        public Builder shorthand(FieldSpec version) {
            shorthand.add(version.canonicalPath());
            return this;
        }

        /**
         * Gives a setting the default the projects of the language have for it.
         *
         * @param field a setting
         * @param value what it is where the file does not give it
         * @return this
         */
        public Builder defaults(FieldSpec field, Object value) {
            defaults.put(field.canonicalPath(), value);
            return this;
        }

        /**
         * Limits a setting to the values the projects of the language can have for it.
         *
         * @param field a setting that is one of the values its specification lists
         * @param values those of them the file may give
         * @return this
         */
        public Builder accepts(FieldSpec field, String... values) {
            boolean packaging = field.canonicalPath().equals(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT.canonicalPath());
            List<String> known = packaging ? formats().stream().map(ProjectModel.PackagingFormat::value).toList() : field.enumValues();
            if (!known.containsAll(List.of(values))) {
                throw new IllegalArgumentException("Not values of " + field.canonicalPath() + ": " + List.of(values));
            }
            accepted.put(field.canonicalPath(), List.of(values));
            return this;
        }

        /**
         * Leaves out settings every project has that nothing reads for the projects of the language: the file may
         * not give them, its schema has none of them, and where the file is read strictly one of them is refused
         * as a setting the projects of the file do not have. What reads the model finds the default of each.
         *
         * @param paths the paths the specification has the settings or their sections at
         * @return this
         */
        public Builder without(String... paths) {
            without.addAll(List.of(paths));
            return this;
        }

        private boolean leftOut(String path) {
            return without.stream().anyMatch(excluded -> path.equals(excluded) || path.startsWith(excluded + "."));
        }

        /**
         * Adds packaging formats only the projects of the language have. They are added before the formats are
         * limited with {@link #accepts}.
         *
         * @param before the format every language has that they stand before, where the formats are listed, or
         *     {@code null} where they stand after all of them
         * @param added the formats
         * @return this
         */
        public Builder formats(ProjectModel.PackagingFormat before, ProjectModel.PackagingFormat... added) {
            formats.computeIfAbsent(before == null ? "" : before.value(), key -> new ArrayList<>()).addAll(List.of(added));
            return this;
        }

        private List<ProjectModel.PackagingFormat> formats() {
            return placed(ProjectModel.PackagingFormat.SHARED, formats, ProjectModel.PackagingFormat::value);
        }

        /**
         * Says how the settings of the language are read.
         *
         * @param read makes the object {@link ProjectModel.Settings#language(Class)} has of the values of the file
         * @return this
         */
        public Builder language(Function<Values, ?> read) {
            this.language = read;
            return this;
        }

        /**
         * Names the file of another language, for an error to say of a key that is a setting there that it is one.
         *
         * @param other the kind of file projects of another language have
         * @return this
         */
        public Builder beside(ProjectFile other) {
            others.add(other);
            return this;
        }

        /**
         * @return the kind of file described
         */
        public ProjectFile build() {
            return new ProjectFile(this);
        }
    }
}
