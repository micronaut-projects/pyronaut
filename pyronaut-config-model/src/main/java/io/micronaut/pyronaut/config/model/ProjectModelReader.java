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

import io.micronaut.json.tree.JsonNode;
import io.micronaut.toml.Parser;
import io.micronaut.toml.TomlStreamReadException;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reader that validates and maps a project file into {@link ProjectModel}: a {@code pyproject.toml}, or the file of
 * another kind, which has the same settings at the paths {@link ProjectFile} gives.
 */
public final class ProjectModelReader {
    public static final String FILE_NAME = "pyproject.toml";

    private final ProjectFile kind;

    /**
     * A reader of {@code pyproject.toml}.
     */
    public ProjectModelReader() {
        this(ProjectFile.PYPROJECT);
    }

    /**
     * A reader of the project file of another kind.
     *
     * @param kind the kind of file the trees handed to {@link #readTree(JsonNode)} were read from
     */
    public ProjectModelReader(ProjectFile kind) {
        this.kind = kind;
    }

    public ProjectModel readProjectDirectory(Path projectDirectory) {
        return readFile(projectDirectory.resolve(FILE_NAME));
    }

    public ProjectModel readFile(Path file) {
        validateFileName(file);
        return read(file, "pyproject.toml");
    }

    /**
     * Reads the shared Pyronaut configuration from an external Java project's project.toml.
     *
     * @param file project.toml file
     * @return parsed project model
     */
    public ProjectModel readProjectToml(Path file) {
        if (!"project.toml".equals(file.getFileName().toString())) {
            throw new ProjectModelException("Invalid config filename '" + file.getFileName() + "'. Expected 'project.toml'");
        }
        return new ProjectModelReader(ProjectFile.PROJECT_TOML).read(file, "project.toml");
    }

    /**
     * Maps the tree of a project file of the kind this reader was made for, whatever parsed it: a
     * {@code package.json} has the settings a {@code pyproject.toml} has, in its own format, under its own name and
     * with its own spelling of the keys, and an error names a setting as that file has it.
     *
     * @param tree the whole file
     * @return the project model
     */
    public ProjectModel readTree(JsonNode tree) {
        if (kind.strict()) {
            refuseUnknown(tree);
        }
        return map(tree);
    }

    private ProjectModel read(Path file, String descriptorName) {
        if (!Files.exists(file)) {
            throw new ProjectModelException("Missing required file '" + descriptorName + "' at: " + file);
        }
        String contents;
        try {
            contents = Files.readString(file);
        } catch (IOException e) {
            throw new ProjectModelException("Failed reading " + descriptorName + ": " + file, e);
        }
        JsonNode parsed;
        try {
            parsed = Parser.parse(contents);
        } catch (TomlStreamReadException e) {
            throw new ProjectModelException("Invalid TOML in " + file + ": " + e.getMessage(), e);
        } catch (IOException e) {
            throw new ProjectModelException("Failed reading " + descriptorName + ": " + file, e);
        }
        return map(parsed);
    }

    private static void validateFileName(Path file) {
        if (!FILE_NAME.equals(file.getFileName().toString())) {
            throw new ProjectModelException("Invalid config filename '" + file.getFileName() + "'. Expected 'pyproject.toml'");
        }
    }

    private ProjectModel map(JsonNode parsed) {
        ProjectModel.Project project = new ProjectModel.Project(
            readString(parsed, ProjectConfigSpec.PROJECT_NAME),
            readString(parsed, ProjectConfigSpec.PROJECT_VERSION),
            readStringList(parsed, ProjectConfigSpec.PROJECT_DYNAMIC)
        );

        ProjectModel.BuildSystem buildSystem = new ProjectModel.BuildSystem(
            readStringList(parsed, ProjectConfigSpec.BUILD_SYSTEM_REQUIRES),
            readString(parsed, ProjectConfigSpec.BUILD_SYSTEM_BUILD_BACKEND)
        );
        ProjectModel.Sources sources = resolveSources(parsed);

        List<String> runtime = readStringList(parsed, ProjectConfigSpec.PYRONAUT_DEPENDENCIES_RUNTIME);
        List<String> developmentRuntime = readStringList(parsed, ProjectConfigSpec.PYRONAUT_DEPENDENCIES_DEVELOPMENT_RUNTIME);
        List<String> build = readStringList(parsed, ProjectConfigSpec.PYRONAUT_DEPENDENCIES_BUILD);
        ProjectModel.Packaging packaging = resolvePackaging(parsed);

        ProjectModel.Settings pyronaut = new ProjectModel.Settings(
            readString(parsed, ProjectConfigSpec.PYRONAUT_CORE_VERSION),
            readString(parsed, ProjectConfigSpec.PYRONAUT_PLATFORM_VERSION),
            readStringList(parsed, ProjectConfigSpec.PYRONAUT_REPOSITORIES),
            packaging,
            new ProjectModel.Dependencies(
                runtime,
                developmentRuntime,
                build,
                readStringList(parsed, ProjectConfigSpec.PYRONAUT_DEPENDENCIES_TEST),
                readStringList(parsed, ProjectConfigSpec.PYRONAUT_DEPENDENCIES_BOMS),
                readStringList(parsed, ProjectConfigSpec.PYRONAUT_DEPENDENCIES_EXCLUSIONS),
                readStringArrayMap(parsed, ProjectConfigSpec.PYRONAUT_DEPENDENCIES_ARTIFACT_EXCLUSIONS)
            ),
            new ProjectModel.Run(readBoolean(parsed, ProjectConfigSpec.PYRONAUT_RUN_BANNER_ENABLED)),
            resolveControlPanel(parsed),
            new ProjectModel.Build(
                packaging.format().legacyMode(),
                readBoolean(parsed, ProjectConfigSpec.PYRONAUT_BUILD_PYTHON_BYTECODE_ENABLED),
                readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_NATIVE_BASE),
                resolveBuildMetadata(parsed),
                resolveBuildDocker(parsed)
            ),
            new ProjectModel.Processor(
                resolveProcessorMode(parsed),
                readBoolean(parsed, ProjectConfigSpec.PYRONAUT_PROCESSOR_INCREMENTAL),
                readEnum(parsed, ProjectConfigSpec.PYRONAUT_PROCESSOR_PYTHON_INCREMENTAL_MODE),
                readBoolean(parsed, ProjectConfigSpec.PYRONAUT_PROCESSOR_DAEMON),
                new ProjectModel.TypeCheck(readEnum(parsed, ProjectConfigSpec.PYRONAUT_PROCESSOR_TYPE_CHECK_MODE)),
                resolveStaticCompilation(parsed)
            ),
            new ProjectModel.Test(resolveTestMode(parsed), resolveTestEngine(parsed), readBoolean(parsed, ProjectConfigSpec.PYRONAUT_TEST_VERBOSE),
                readEnum(parsed, ProjectConfigSpec.PYRONAUT_TEST_CONTINUOUS), readString(parsed, ProjectConfigSpec.PYRONAUT_TEST_REPORT_PATH)),
            sources,
            resolveToolchain(parsed),
            resolveIdeStubs(parsed),
            resolveValidation(parsed, sources),
            resolveTestResources(parsed),
            contains(parsed, kind.path("tool.pyronaut.control-panel")) || contains(parsed, kind.path("tool.pyronaut.controlPanel"))
        );

        return new ProjectModel(project, buildSystem, pyronaut);
    }

    private ProjectModel.ControlPanel resolveControlPanel(JsonNode parsed) {
        String path = readString(parsed, ProjectConfigSpec.PYRONAUT_CONTROL_PANEL_PATH);
        if (path == null || path.isBlank() || !path.startsWith("/")) {
            throw new ProjectModelException(
                "Invalid value for '" + name(ProjectConfigSpec.PYRONAUT_CONTROL_PANEL_PATH.canonicalPath())
                    + "': expected an absolute URL path starting with '/'"
            );
        }
        return new ProjectModel.ControlPanel(
            readBoolean(parsed, ProjectConfigSpec.PYRONAUT_CONTROL_PANEL_ENABLED),
            path,
            readBoolean(parsed, ProjectConfigSpec.PYRONAUT_CONTROL_PANEL_PRODUCTION_ENABLED)
        );
    }

    private String readString(JsonNode parsed, ProjectConfigSpec.FieldSpec field) {
        for (String path : kind.paths(field)) {
            JsonNode value = node(parsed, path);
            if (value == null) {
                continue;
            }
            if (!value.isString()) {
                throw invalidType(field.canonicalPath(), "string");
            }
            return value.getStringValue();
        }
        if (kind.shorthand(field.canonicalPath())) {
            // "platform": "5.2.4" for a section that has a version alone
            String section = kind.path(field.canonicalPath());
            JsonNode value = node(parsed, section.substring(0, section.lastIndexOf('.')));
            if (value != null && value.isString()) {
                return value.getStringValue();
            }
        }
        if (kind.defaultValue(field) instanceof String defaultValue) {
            return defaultValue;
        }
        return null;
    }

    private ProjectModel.Sources resolveSources(JsonNode parsed) {
        return new ProjectModel.Sources(
            readString(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_PYTHON),
            readString(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_PYTHON_TEST),
            readString(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_JAVA),
            readString(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_JAVA_TEST),
            readString(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_RESOURCES),
            readString(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_TEST_RESOURCES),
            readStringList(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_ADDITIONAL_RESOURCES),
            readStringList(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_ADDITIONAL_TEST_RESOURCES),
            readString(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_TYPESCRIPT),
            readString(parsed, ProjectConfigSpec.PYRONAUT_SOURCES_TYPESCRIPT_TEST)
        );
    }

    private List<String> readStringList(JsonNode parsed, ProjectConfigSpec.FieldSpec field) {
        for (String path : kind.paths(field)) {
            JsonNode array = node(parsed, path);
            if (array == null) {
                continue;
            }
            if (!array.isArray()) {
                throw invalidType(field.canonicalPath(), "array");
            }
            List<String> values = new ArrayList<>(array.size());
            for (int i = 0; i < array.size(); i++) {
                JsonNode value = array.get(i);
                if (value == null || !value.isString()) {
                    throw new ProjectModelException("Invalid type for '" + name(field.canonicalPath()) + "[" + i + "]': expected string");
                }
                values.add(value.getStringValue());
            }
            return List.copyOf(values);
        }
        if (kind.defaultValue(field) instanceof List<?> defaultValues) {
            @SuppressWarnings("unchecked")
            List<String> strings = (List<String>) defaultValues;
            return strings;
        }
        return List.of();
    }

    private ProjectModelException invalidType(String key, String expected) {
        return new ProjectModelException("Invalid type for '" + name(key) + "': expected " + expected);
    }

    private ProjectModel.Packaging resolvePackaging(JsonNode parsed) {
        if (contains(parsed, kind.path("tool.pyronaut.build.base-image"))) {
            throw new ProjectModelException(
                "Unsupported configuration '" + name("tool.pyronaut.build.base-image") + "'; use '" + name("tool.pyronaut.build.native-base") + "'"
            );
        }
        if (contains(parsed, kind.path("tool.pyronaut.build.mode"))) {
            throw new ProjectModelException(
                "Unsupported configuration '" + name("tool.pyronaut.build.mode") + "'; use '" + name("tool.pyronaut.packaging.format") + "'"
            );
        }
        String value = readString(parsed, ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT);
        if (value == null) {
            value = (String) kind.defaultValue(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT);
        } else {
            value = value.trim();
            if (!ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT.enumValues().contains(value)) {
                throw new ProjectModelException(
                    "Invalid value for '" + name(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT.canonicalPath())
                        + "': expected one of " + ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT.enumValues()
                );
            }
        }
        return new ProjectModel.Packaging(ProjectModel.PackagingFormat.fromValue(value));
    }

    private ProjectModel.Metadata resolveBuildMetadata(JsonNode parsed) {
        Boolean enabled = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_BUILD_METADATA_ENABLED);
        String version = readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_METADATA_VERSION);
        String repositoryUrl = readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_METADATA_REPOSITORY_URL);
        List<String> excludedModules = readStringList(parsed, ProjectConfigSpec.PYRONAUT_BUILD_METADATA_EXCLUDED_MODULES);
        return new ProjectModel.Metadata(enabled, version, repositoryUrl, excludedModules);
    }

    private String resolveProcessorMode(JsonNode parsed) {
        String mode = readString(parsed, ProjectConfigSpec.PYRONAUT_PROCESSOR_MODE);
        if (mode == null || mode.isBlank()) {
            return (String) ProjectConfigSpec.PYRONAUT_PROCESSOR_MODE.defaultValue();
        }
        String normalized = mode.trim().toLowerCase();
        if (ProjectConfigSpec.PYRONAUT_PROCESSOR_MODE.enumValues().contains(normalized)) {
            return normalized;
        }
        throw new ProjectModelException(
            "Invalid value for '" + name(ProjectConfigSpec.PYRONAUT_PROCESSOR_MODE.canonicalPath())
                + "': expected one of " + ProjectConfigSpec.PYRONAUT_PROCESSOR_MODE.enumValues()
        );
    }

    private String resolveTestMode(JsonNode parsed) {
        String mode = readString(parsed, ProjectConfigSpec.PYRONAUT_TEST_MODE);
        if (mode == null || mode.isBlank()) {
            return (String) ProjectConfigSpec.PYRONAUT_TEST_MODE.defaultValue();
        }
        String normalized = mode.trim().toLowerCase();
        if (ProjectConfigSpec.PYRONAUT_TEST_MODE.enumValues().contains(normalized)) {
            return normalized;
        }
        throw new ProjectModelException(
            "Invalid value for '" + name(ProjectConfigSpec.PYRONAUT_TEST_MODE.canonicalPath())
                + "': expected one of " + ProjectConfigSpec.PYRONAUT_TEST_MODE.enumValues()
        );
    }

    private ProjectModel.TestEngine resolveTestEngine(JsonNode parsed) {
        String engine = readString(parsed, ProjectConfigSpec.PYRONAUT_TEST_ENGINE);
        if (engine == null || engine.isBlank()) {
            engine = (String) ProjectConfigSpec.PYRONAUT_TEST_ENGINE.defaultValue();
        }
        String normalized = engine.trim().toUpperCase(java.util.Locale.ROOT);
        try {
            return ProjectModel.TestEngine.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new ProjectModelException(
                "Invalid value for '" + name(ProjectConfigSpec.PYRONAUT_TEST_ENGINE.canonicalPath())
                    + "': expected one of " + ProjectConfigSpec.PYRONAUT_TEST_ENGINE.enumValues()
            );
        }
    }

    private ProjectModel.Toolchain resolveToolchain(JsonNode parsed) {
        return new ProjectModel.Toolchain(
            readEnum(parsed, ProjectConfigSpec.PYRONAUT_TOOLCHAIN_DISTRIBUTION),
            readEnum(parsed, ProjectConfigSpec.PYRONAUT_TOOLCHAIN_TYPE),
            readString(parsed, ProjectConfigSpec.PYRONAUT_TOOLCHAIN_VERSION),
            readInteger(parsed, ProjectConfigSpec.PYRONAUT_TOOLCHAIN_JAVA_VERSION),
            readString(parsed, ProjectConfigSpec.PYRONAUT_TOOLCHAIN_RELEASE_TAG),
            readString(parsed, ProjectConfigSpec.PYRONAUT_TOOLCHAIN_DOWNLOAD_URL)
        );
    }

    private ProjectModel.StaticCompilation resolveStaticCompilation(JsonNode parsed) {
        String report = readString(parsed, ProjectConfigSpec.PYRONAUT_PROCESSOR_STATIC_COMPILATION_REPORT);
        Boolean strict = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_PROCESSOR_STATIC_COMPILATION_STRICT);
        return new ProjectModel.StaticCompilation(
            readEnum(parsed, ProjectConfigSpec.PYRONAUT_PROCESSOR_STATIC_COMPILATION_MODE),
            report == null || report.isBlank() ? (String) ProjectConfigSpec.PYRONAUT_PROCESSOR_STATIC_COMPILATION_REPORT.defaultValue() : report,
            strict == null ? (Boolean) ProjectConfigSpec.PYRONAUT_PROCESSOR_STATIC_COMPILATION_STRICT.defaultValue() : strict
        );
    }

    private ProjectModel.Docker resolveBuildDocker(JsonNode parsed) {
        return new ProjectModel.Docker(
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_IMAGE_NAME),
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_DOCKERFILE),
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_DOCKERFILE_NATIVE),
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_JVM_BASE_IMAGE),
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_NATIVE_BUILDER_IMAGE),
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_NATIVE_BASE_IMAGE),
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_STATIC_NATIVE_BUILDER_IMAGE),
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_STATIC_NATIVE_BASE_IMAGE),
            readString(parsed, ProjectConfigSpec.PYRONAUT_BUILD_DOCKER_BASE_IMAGE)
        );
    }

    private ProjectModel.IdeStubs resolveIdeStubs(JsonNode parsed) {
        return new ProjectModel.IdeStubs(
            readBoolean(parsed, ProjectConfigSpec.PYRONAUT_IDE_STUBS_ENABLED),
            readString(parsed, ProjectConfigSpec.PYRONAUT_IDE_STUBS_IDE),
            readStringList(parsed, ProjectConfigSpec.PYRONAUT_IDE_STUBS_PACKAGES),
            readStringList(parsed, ProjectConfigSpec.PYRONAUT_IDE_STUBS_EXCLUDE_PATTERNS),
            readString(parsed, ProjectConfigSpec.PYRONAUT_IDE_STUBS_DESTINATION_DIR)
        );
    }

    private ProjectModel.Validation resolveValidation(JsonNode parsed, ProjectModel.Sources sources) {
        Boolean enabled = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_ENABLED);
        Boolean failOnNotPresent = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_FAIL_ON_NOT_PRESENT);
        Boolean deduceEnvironments = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_DEDUCE_ENVIRONMENTS);
        Boolean validateDependencyInjection = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_VALIDATE_DEPENDENCY_INJECTION);
        String diStrategy = readEnum(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_STRATEGY);
        String format = readEnum(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_FORMAT);
        List<String> suppressions = readStringList(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_SUPPRESSIONS);
        List<String> suppressInjectErrors = readStringList(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_SUPPRESS_INJECT_ERRORS);
        String projectBaseDir = readString(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_PROJECT_BASE_DIR);
        List<String> resourcesDirs = readStringList(parsed, ProjectConfigSpec.PYRONAUT_VALIDATION_RESOURCES_DIRS);

        ProjectModel.ValidationScenario run = resolveValidationScenario(
            parsed,
            ProjectConfigSpec.PYRONAUT_VALIDATION_RUN_ENABLED,
            ProjectConfigSpec.PYRONAUT_VALIDATION_RUN_ENVIRONMENTS,
            ProjectConfigSpec.PYRONAUT_VALIDATION_RUN_INCLUDE_DEFAULT_ENVIRONMENT,
            ProjectConfigSpec.PYRONAUT_VALIDATION_RUN_OVERRIDE_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_RUN_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_RUN_ADDITIONAL_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_RUN_RESOURCES_DIRS,
            ProjectConfigSpec.PYRONAUT_VALIDATION_RUN_OUTPUT_DIR,
            List.of("dev"),
            defaultMainValidationResourceDirs(sources)
        );
        ProjectModel.ValidationScenario test = resolveValidationScenario(
            parsed,
            ProjectConfigSpec.PYRONAUT_VALIDATION_TEST_ENABLED,
            ProjectConfigSpec.PYRONAUT_VALIDATION_TEST_ENVIRONMENTS,
            ProjectConfigSpec.PYRONAUT_VALIDATION_TEST_INCLUDE_DEFAULT_ENVIRONMENT,
            ProjectConfigSpec.PYRONAUT_VALIDATION_TEST_OVERRIDE_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_TEST_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_TEST_ADDITIONAL_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_TEST_RESOURCES_DIRS,
            ProjectConfigSpec.PYRONAUT_VALIDATION_TEST_OUTPUT_DIR,
            List.of("test"),
            defaultTestValidationResourceDirs(sources)
        );
        ProjectModel.ValidationScenario production = resolveValidationScenario(
            parsed,
            ProjectConfigSpec.PYRONAUT_VALIDATION_PRODUCTION_ENABLED,
            ProjectConfigSpec.PYRONAUT_VALIDATION_PRODUCTION_ENVIRONMENTS,
            ProjectConfigSpec.PYRONAUT_VALIDATION_PRODUCTION_INCLUDE_DEFAULT_ENVIRONMENT,
            ProjectConfigSpec.PYRONAUT_VALIDATION_PRODUCTION_OVERRIDE_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_PRODUCTION_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_PRODUCTION_ADDITIONAL_CLASSPATH,
            ProjectConfigSpec.PYRONAUT_VALIDATION_PRODUCTION_RESOURCES_DIRS,
            ProjectConfigSpec.PYRONAUT_VALIDATION_PRODUCTION_OUTPUT_DIR,
            List.of(),
            defaultMainValidationResourceDirs(sources)
        );

        return new ProjectModel.Validation(
            enabled,
            failOnNotPresent,
            deduceEnvironments,
            validateDependencyInjection,
            diStrategy,
            format,
            suppressions,
            suppressInjectErrors,
            projectBaseDir,
            resourcesDirs,
            run,
            test,
            production
        );
    }

    private List<String> defaultMainValidationResourceDirs(ProjectModel.Sources sources) {
        List<String> resourcesDirs = new ArrayList<>(2 + sources.additionalResources().size());
        resourcesDirs.add(sources.resources());
        resourcesDirs.addAll(sources.additionalResources());
        resourcesDirs.add("src/main/resources");
        return List.copyOf(resourcesDirs);
    }

    private List<String> defaultTestValidationResourceDirs(ProjectModel.Sources sources) {
        List<String> resourcesDirs = new ArrayList<>(3 + sources.additionalResources().size() + sources.additionalTestResources().size());
        resourcesDirs.add(sources.resources());
        resourcesDirs.addAll(sources.additionalResources());
        resourcesDirs.add("src/main/resources");
        resourcesDirs.add(sources.testResources());
        resourcesDirs.addAll(sources.additionalTestResources());
        return List.copyOf(resourcesDirs);
    }

    private ProjectModel.ValidationScenario resolveValidationScenario(
        JsonNode parsed,
        ProjectConfigSpec.FieldSpec enabledField,
        ProjectConfigSpec.FieldSpec environmentsField,
        ProjectConfigSpec.FieldSpec includeDefaultEnvironmentField,
        ProjectConfigSpec.FieldSpec overrideClasspathField,
        ProjectConfigSpec.FieldSpec classpathField,
        ProjectConfigSpec.FieldSpec additionalClasspathField,
        ProjectConfigSpec.FieldSpec resourcesDirsField,
        ProjectConfigSpec.FieldSpec outputDirField,
        List<String> defaultEnvironments,
        List<String> defaultResourcesDirs
    ) {
        Boolean enabled = readBoolean(parsed, enabledField);
        List<String> environments = readStringList(parsed, environmentsField);
        if (environments.isEmpty()) {
            environments = defaultEnvironments;
        }
        Boolean includeDefaultEnvironment = readBoolean(parsed, includeDefaultEnvironmentField);
        Boolean overrideClasspath = readBoolean(parsed, overrideClasspathField);
        List<String> classpath = readStringList(parsed, classpathField);
        List<String> additionalClasspath = readStringList(parsed, additionalClasspathField);
        List<String> resourcesDirs = readStringList(parsed, resourcesDirsField);
        if (resourcesDirs.isEmpty()) {
            resourcesDirs = defaultResourcesDirs;
        }
        String outputDir = readString(parsed, outputDirField);
        return new ProjectModel.ValidationScenario(
            enabled,
            environments,
            includeDefaultEnvironment,
            overrideClasspath,
            classpath,
            additionalClasspath,
            resourcesDirs,
            outputDir
        );
    }

    private Boolean readBoolean(JsonNode parsed, ProjectConfigSpec.FieldSpec field) {
        for (String path : kind.paths(field)) {
            JsonNode value = node(parsed, path);
            if (value == null) {
                continue;
            }
            if (!value.isBoolean()) {
                throw invalidType(field.canonicalPath(), "boolean");
            }
            return value.getBooleanValue();
        }
        return (Boolean) kind.defaultValue(field);
    }

    private String readEnum(JsonNode parsed, ProjectConfigSpec.FieldSpec field) {
        String raw = readString(parsed, field);
        if (raw == null || raw.isBlank()) {
            return (String) kind.defaultValue(field);
        }
        String normalized = raw.trim();
        if (!field.enumValues().contains(normalized)) {
            throw new ProjectModelException("Invalid value for '" + name(field.canonicalPath()) + "': expected one of " + field.enumValues());
        }
        return normalized;
    }

    private Integer readInteger(JsonNode parsed, ProjectConfigSpec.FieldSpec field) {
        for (String path : kind.paths(field)) {
            JsonNode value = node(parsed, path);
            if (value == null) {
                continue;
            }
            Number raw = value.isNumber() ? value.getNumberValue() : null;
            if (!(raw instanceof Integer || raw instanceof Long || raw instanceof BigInteger)) {
                throw invalidType(field.canonicalPath(), "integer");
            }
            BigInteger integer = raw instanceof BigInteger bigInteger
                ? bigInteger
                : BigInteger.valueOf(raw.longValue());
            if (integer.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0
                || integer.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) < 0) {
                throw new ProjectModelException("Invalid value for '" + name(field.canonicalPath()) + "': integer out of range");
            }
            return integer.intValue();
        }
        if (kind.defaultValue(field) instanceof Integer defaultValue) {
            return defaultValue;
        }
        return null;
    }

    private Map<String, String> readStringMap(JsonNode parsed, ProjectConfigSpec.FieldSpec field) {
        for (String path : kind.paths(field)) {
            JsonNode table = node(parsed, path);
            if (table == null) {
                continue;
            }
            if (!table.isObject()) {
                throw invalidType(field.canonicalPath(), kind.table());
            }
            var out = new java.util.LinkedHashMap<String, String>(table.size());
            for (Map.Entry<String, JsonNode> entry : table.entries()) {
                if (!entry.getValue().isString()) {
                    throw new ProjectModelException("Invalid type for '" + name(field.canonicalPath()) + "." + entry.getKey() + "': expected string");
                }
                out.put(entry.getKey(), entry.getValue().getStringValue());
            }
            return Map.copyOf(out);
        }
        return Map.of();
    }

    private Map<String, List<String>> readStringArrayMap(JsonNode parsed, ProjectConfigSpec.FieldSpec field) {
        JsonNode table = node(parsed, kind.path(field.canonicalPath()));
        if (table == null) {
            return Map.of();
        }
        if (!table.isObject()) {
            throw invalidType(field.canonicalPath(), kind.table());
        }
        var out = new java.util.LinkedHashMap<String, List<String>>();
        for (Map.Entry<String, JsonNode> entry : table.entries()) {
            JsonNode array = entry.getValue();
            if (!array.isArray()) {
                throw new ProjectModelException("Invalid type for '" + name(field.canonicalPath()) + "." + entry.getKey() + "': expected array");
            }
            var values = new ArrayList<String>();
            for (JsonNode value : array.values()) {
                if (!value.isString()) {
                    throw new ProjectModelException("Invalid type for '" + name(field.canonicalPath()) + "." + entry.getKey() + "': expected string array");
                }
                values.add(value.getStringValue());
            }
            out.put(entry.getKey(), List.copyOf(values));
        }
        return Map.copyOf(out);
    }

    private ProjectModel.TestResources resolveTestResources(JsonNode parsed) {
        boolean configured = hasSection(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_SECTION);
        Boolean enabled = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_ENABLED);
        String version = readString(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_VERSION);
        Integer explicitPort = readInteger(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_EXPLICIT_PORT);
        Boolean inferClasspath = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_INFER_CLASSPATH);
        List<String> additionalModules = readStringList(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_ADDITIONAL_MODULES);
        Integer clientTimeout = readInteger(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_CLIENT_TIMEOUT);
        Boolean sharedServer = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_SHARED_SERVER);
        String sharedServerNamespace = readString(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_SHARED_SERVER_NAMESPACE);
        String logsDir = readString(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_LOGS_DIR);
        Integer serverIdleTimeoutMinutes = readInteger(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_SERVER_IDLE_TIMEOUT_MINUTES);
        Map<String, String> serverSystemProperties = readStringMap(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_SERVER_SYSTEM_PROPERTIES);
        Map<String, String> serverEnvironment = readStringMap(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_SERVER_ENVIRONMENT);
        Boolean debugServer = readBoolean(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_DEBUG_SERVER);
        String javaExecutable = readString(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_JAVA_EXECUTABLE);
        String startupOptimization = readEnum(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_STARTUP_OPTIMIZATION);
        List<String> leydenJvmArgs = readStringList(parsed, ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_LEYDEN_JVM_ARGS);

        return new ProjectModel.TestResources(
            configured,
            enabled,
            version,
            explicitPort,
            inferClasspath,
            additionalModules,
            clientTimeout,
            sharedServer,
            sharedServerNamespace,
            logsDir,
            serverIdleTimeoutMinutes,
            serverSystemProperties,
            serverEnvironment,
            debugServer,
            javaExecutable,
            startupOptimization,
            leydenJvmArgs
        );
    }

    private boolean hasSection(JsonNode parsed, ProjectConfigSpec.SectionSpec section) {
        for (String path : kind.paths(section)) {
            JsonNode value = node(parsed, path);
            if (value != null) {
                if (!value.isObject()) {
                    throw invalidType(section.canonicalPath(), kind.table());
                }
                return true;
            }
        }
        return false;
    }

    private boolean contains(JsonNode parsed, String path) {
        return node(parsed, path) != null;
    }

    private JsonNode node(JsonNode parsed, String path) {
        if (path == null) {
            // no setting of this kind of file
            return null;
        }
        JsonNode current = parsed;
        for (String segment : path.split("\\.")) {
            if (current == null || !current.isObject()) {
                return null;
            }
            current = current.get(segment);
        }
        return current;
    }

    // A setting as this kind of file has it, for a message
    private String name(String specified) {
        return kind.located(specified);
    }

    // A key of the settings that no setting has is an error where nothing else reads them
    private void refuseUnknown(JsonNode tree) {
        JsonNode settings = node(tree, kind.settings());
        if (settings == null) {
            return;
        }
        if (!settings.isObject()) {
            throw new ProjectModelException("Invalid type for '" + kind.settings() + "': expected " + kind.table());
        }
        Set<String> fields = new HashSet<>();
        Set<String> sections = new HashSet<>();
        Set<String> shorthands = new HashSet<>();
        for (ProjectConfigSpec.FieldSpec field : ProjectConfigSpec.FIELDS) {
            for (String path : kind.paths(field)) {
                fields.add(path);
                for (int dot = path.lastIndexOf('.'); dot > 0; dot = path.lastIndexOf('.', dot - 1)) {
                    sections.add(path.substring(0, dot));
                }
                if (kind.shorthand(field.canonicalPath())) {
                    shorthands.add(path.substring(0, path.lastIndexOf('.')));
                }
            }
        }
        refuseUnknown(settings, kind.settings(), fields, sections, shorthands);
    }

    private void refuseUnknown(JsonNode table, String path, Set<String> fields, Set<String> sections, Set<String> shorthands) {
        for (Map.Entry<String, JsonNode> entry : table.entries()) {
            String at = path + "." + entry.getKey();
            if (fields.contains(at)) {
                continue;
            }
            JsonNode value = entry.getValue();
            if (!sections.contains(at)) {
                throw new ProjectModelException("Unknown setting '" + at + "'" + known(path, entry.getKey(), fields, sections));
            }
            if (value.isObject()) {
                refuseUnknown(value, at, fields, sections, shorthands);
            } else if (!(value.isString() && shorthands.contains(at))) {
                throw new ProjectModelException("Invalid type for '" + at + "': expected " + (shorthands.contains(at) ? "string or " : "") + kind.table());
            }
        }
    }

    // What a key that is not known may have been meant as
    private String known(String path, String key, Set<String> fields, Set<String> sections) {
        String respelled = path + "." + ProjectFile.Keys.CAMEL.of(key.replace('_', '-'));
        if (fields.contains(respelled) || sections.contains(respelled)) {
            return ": it is written '" + respelled + "'";
        }
        for (ProjectConfigSpec.FieldSpec field : ProjectConfigSpec.FIELDS) {
            if (kind.path(field.canonicalPath()) == null) {
                String elsewhere = kind.located(field.canonicalPath());
                if (elsewhere.equals(path + "." + key) || elsewhere.startsWith(path + "." + key + ".")) {
                    return ": it is a setting of the projects of another language";
                }
            }
        }
        return "";
    }
}
