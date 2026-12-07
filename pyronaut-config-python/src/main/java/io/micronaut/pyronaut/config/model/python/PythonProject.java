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
package io.micronaut.pyronaut.config.model.python;

import io.micronaut.pyronaut.config.model.ProjectConfigSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.FieldSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.SectionSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.ValueType;
import io.micronaut.pyronaut.config.model.ProjectFile;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.ProjectModelReader;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * What Python brings to the project model: the files a Python project is described in, the settings such a project
 * has beside those every project has, and how they are read into {@link PythonSettings}.
 */
@SuppressWarnings("checkstyle:DeclarationOrder")
public final class PythonProject {

    private static final String JVM_MODE = "jvm";
    private static final String NATIVE_MODE = "native";

    public static final FieldSpec PYRONAUT_BUILD_PYTHON_BYTECODE_ENABLED = bool(
        "tool.pyronaut.build.python-bytecode.enabled",
        "Whether generated Python resources should include GraalPy bytecode caches.",
        true
    );
    public static final FieldSpec PYRONAUT_PROCESSOR_MODE = enumString(
        "tool.pyronaut.processor.mode",
        "Processor execution mode.",
        JVM_MODE,
        List.of(JVM_MODE, NATIVE_MODE)
    );
    public static final FieldSpec PYRONAUT_PROCESSOR_INCREMENTAL = bool(
        "tool.pyronaut.processor.incremental",
        "Whether processor output should be compiled incrementally.",
        false
    );
    public static final FieldSpec PYRONAUT_PROCESSOR_PYTHON_INCREMENTAL_MODE = enumString(
        "tool.pyronaut.processor.python-incremental-mode",
        "How incremental compilation handles dynamic or unresolved Python relationships.",
        "conservative",
        List.of("conservative", "optimistic")
    );
    public static final FieldSpec PYRONAUT_PROCESSOR_DAEMON = bool(
        "tool.pyronaut.processor.daemon",
        "Whether processor invocations should use a persistent compiler daemon.",
        false
    );
    public static final SectionSpec PYRONAUT_PROCESSOR_TYPE_CHECK_SECTION = section(
        "tool.pyronaut.processor.type-check",
        true
    );
    public static final FieldSpec PYRONAUT_PROCESSOR_TYPE_CHECK_MODE = enumString(
        "tool.pyronaut.processor.type-check.mode",
        "How Python sources are checked against the Java types they use: off, warn (problems are reported as warnings) or error (problems fail the build).",
        "off",
        List.of("off", "warn", "error")
    );
    public static final SectionSpec PYRONAUT_PROCESSOR_STATIC_COMPILATION_SECTION = section(
        "tool.pyronaut.processor.static-compilation",
        true
    );
    public static final FieldSpec PYRONAUT_PROCESSOR_STATIC_COMPILATION_MODE = enumString(
        "tool.pyronaut.processor.static-compilation.mode",
        "Which Python method bodies are compiled to Java: off, annotated (the scopes carrying CompileStatic) or all (every eligible method).",
        "off",
        List.of("off", "annotated", "all")
    );
    public static final FieldSpec PYRONAUT_PROCESSOR_STATIC_COMPILATION_REPORT = string(
        "tool.pyronaut.processor.static-compilation.report",
        "Directory the static compilation report (decisions.jsonl and summary.txt, one sub-directory per pass) is written to, relative to the project.",
        "__pyronaut__/reports/static-compilation",
        List.of(),
        List.of()
    );
    public static final FieldSpec PYRONAUT_PROCESSOR_STATIC_COMPILATION_STRICT = bool(
        "tool.pyronaut.processor.static-compilation.strict",
        "Whether an explicit CompileStatic that cannot be honoured fails the build instead of warning.",
        false
    );
    public static final FieldSpec PYRONAUT_TEST_ENGINE = enumString(
        "tool.pyronaut.test.engine",
        "Test engine selection.",
        "both",
        List.of("junit", "pytest", "both")
    );
    public static final FieldSpec PYRONAUT_SOURCES_PYTHON = string(
        "tool.pyronaut.sources.python",
        "Python application sources directory.",
        "src",
        List.of(),
        List.of()
    );
    public static final FieldSpec PYRONAUT_SOURCES_PYTHON_TEST = string(
        "tool.pyronaut.sources.python-test",
        "Python test sources directory.",
        "tests",
        List.of(),
        List.of("tool.pyronaut.sources.pythonTest")
    );
    public static final FieldSpec PYRONAUT_PYTHON_MANAGE_DEPENDENCIES = bool(
        "tool.pyronaut.python.manage-dependencies",
        "Whether pyronaut install creates .venv and installs the project's Python dependencies into it "
            + "(with uv sync for uv projects, pip otherwise). Set to false when another tool manages .venv; "
            + "it must still be a GraalPy virtual environment.",
        true,
        List.of(),
        List.of("tool.pyronaut.python.manageDependencies")
    );
    public static final SectionSpec PYRONAUT_IDE_STUBS_SECTION = section(
        "tool.pyronaut.ide-stubs",
        true,
        "tool.pyronaut.ideStubs"
    );
    public static final FieldSpec PYRONAUT_IDE_STUBS_ENABLED = bool(
        "tool.pyronaut.ide-stubs.enabled",
        "Whether best-effort Python IDE stub generation is enabled during install.",
        Boolean.TRUE,
        List.of(),
        List.of("tool.pyronaut.ideStubs.enabled")
    );
    public static final FieldSpec PYRONAUT_IDE_STUBS_IDE = enumString(
        "tool.pyronaut.ide-stubs.ide",
        "IDE to configure for generated Python IDE stubs.",
        "vscode",
        List.of("vscode", "pycharm"),
        List.of("tool.pyronaut.ideStubs.ide")
    );
    public static final FieldSpec PYRONAUT_IDE_STUBS_PACKAGES = stringArray(
        "tool.pyronaut.ide-stubs.packages",
        "Java package roots to process for Python IDE stub generation.",
        List.of("io.micronaut", "jakarta"),
        List.of(),
        List.of("tool.pyronaut.ideStubs.packages")
    );
    public static final FieldSpec PYRONAUT_IDE_STUBS_EXCLUDE_PATTERNS = stringArray(
        "tool.pyronaut.ide-stubs.exclude-patterns",
        "Fully qualified Java type-name wildcard patterns excluded from Python IDE stub generation.",
        List.of("*ModuleInfo"),
        List.of(),
        List.of("tool.pyronaut.ideStubs.excludePatterns")
    );
    public static final FieldSpec PYRONAUT_IDE_STUBS_DESTINATION_DIR = string(
        "tool.pyronaut.ide-stubs.destination-dir",
        "Destination directory for generated Python IDE stubs.",
        "__pyronaut__/ide-stubs",
        List.of(),
        List.of("tool.pyronaut.ideStubs.destinationDir")
    );

    /**
     * A wheel that runs on the JVM: what a Python project is packaged as where its file names no format.
     */
    public static final ProjectModel.PackagingFormat WHEEL_JVM = new ProjectModel.PackagingFormat("wheel-jvm", JVM_MODE);

    /**
     * A wheel with a native executable.
     */
    public static final ProjectModel.PackagingFormat WHEEL_NATIVE = new ProjectModel.PackagingFormat("wheel-native", NATIVE_MODE);

    /**
     * A wheel that runs on a reusable native runtime.
     */
    public static final ProjectModel.PackagingFormat WHEEL_CREMA = new ProjectModel.PackagingFormat("wheel-crema", NATIVE_MODE);

    /**
     * What the file of a Python project is called.
     */
    public static final String FILE_NAME = "pyproject.toml";

    /**
     * The {@code pyproject.toml} of a Python project.
     */
    public static final ProjectFile PYPROJECT = file(FILE_NAME);

    /**
     * The {@code project.toml} beside the build of a Java project that has Python sources.
     */
    public static final ProjectFile PROJECT_TOML = file("project.toml");

    private PythonProject() {
    }

    /**
     * A reader of {@code pyproject.toml}.
     *
     * @return what reads the file of a Python project into the project model
     */
    public static ProjectModelReader reader() {
        return new ProjectModelReader(PYPROJECT);
    }

    /**
     * Reads the settings of an external Java project that has Python sources from its {@code project.toml}.
     *
     * @param file the project.toml file
     * @return the project model
     */
    public static ProjectModel readProjectToml(Path file) {
        return new ProjectModelReader(PROJECT_TOML).readFile(file);
    }

    // Both files are laid out as a pyproject.toml is, and list the settings in the order Pyronaut documents them in
    private static ProjectFile file(String name) {
        return ProjectFile.named(name)
            .formats(ProjectModel.PackagingFormat.DOCKER_JVM, WHEEL_JVM, WHEEL_NATIVE, WHEEL_CREMA)
            .defaults(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, WHEEL_JVM.value())
            .fields(ProjectConfigSpec.PYRONAUT_CORE_VERSION,
                ProjectConfigSpec.PROJECT_DYNAMIC,
                ProjectConfigSpec.BUILD_SYSTEM_REQUIRES,
                ProjectConfigSpec.BUILD_SYSTEM_BUILD_BACKEND)
            .fields(ProjectConfigSpec.PYRONAUT_TEST_MODE,
                PYRONAUT_BUILD_PYTHON_BYTECODE_ENABLED,
                PYRONAUT_PROCESSOR_MODE,
                PYRONAUT_PROCESSOR_INCREMENTAL,
                PYRONAUT_PROCESSOR_PYTHON_INCREMENTAL_MODE,
                PYRONAUT_PROCESSOR_DAEMON,
                PYRONAUT_PROCESSOR_TYPE_CHECK_MODE,
                PYRONAUT_PROCESSOR_STATIC_COMPILATION_MODE,
                PYRONAUT_PROCESSOR_STATIC_COMPILATION_REPORT,
                PYRONAUT_PROCESSOR_STATIC_COMPILATION_STRICT)
            .fields(ProjectConfigSpec.PYRONAUT_TEST_VERBOSE, PYRONAUT_TEST_ENGINE)
            .fields(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA, PYRONAUT_SOURCES_PYTHON, PYRONAUT_SOURCES_PYTHON_TEST)
            .fields(ProjectConfigSpec.PYRONAUT_VALIDATION_ENABLED,
                PYRONAUT_IDE_STUBS_ENABLED,
                PYRONAUT_IDE_STUBS_IDE,
                PYRONAUT_IDE_STUBS_PACKAGES,
                PYRONAUT_IDE_STUBS_EXCLUDE_PATTERNS,
                PYRONAUT_IDE_STUBS_DESTINATION_DIR)
            .fields(ProjectConfigSpec.PYRONAUT_DEV_RELOAD, PYRONAUT_PYTHON_MANAGE_DEPENDENCIES)
            .sections("tool.pyronaut.test",
                section("tool.pyronaut.processor", true),
                PYRONAUT_PROCESSOR_TYPE_CHECK_SECTION,
                PYRONAUT_PROCESSOR_STATIC_COMPILATION_SECTION)
            .sections("tool.pyronaut.control-panel", section("tool.pyronaut.python", true))
            .sections("tool.pyronaut.build.docker", section("tool.pyronaut.build.python-bytecode", true))
            .sections("tool.pyronaut.validation", PYRONAUT_IDE_STUBS_SECTION)
            .language(PythonProject::read)
            .build();
    }

    private static PythonSettings read(ProjectFile.Values values) {
        String report = values.string(PYRONAUT_PROCESSOR_STATIC_COMPILATION_REPORT);
        Boolean strict = values.bool(PYRONAUT_PROCESSOR_STATIC_COMPILATION_STRICT);
        return new PythonSettings(
            values.string(PYRONAUT_SOURCES_PYTHON),
            values.string(PYRONAUT_SOURCES_PYTHON_TEST),
            new PythonSettings.Processor(
                processorMode(values),
                values.bool(PYRONAUT_PROCESSOR_INCREMENTAL),
                values.choice(PYRONAUT_PROCESSOR_PYTHON_INCREMENTAL_MODE),
                values.bool(PYRONAUT_PROCESSOR_DAEMON),
                new PythonSettings.TypeCheck(values.choice(PYRONAUT_PROCESSOR_TYPE_CHECK_MODE)),
                new PythonSettings.StaticCompilation(
                    values.choice(PYRONAUT_PROCESSOR_STATIC_COMPILATION_MODE),
                    report == null || report.isBlank() ? (String) PYRONAUT_PROCESSOR_STATIC_COMPILATION_REPORT.defaultValue() : report,
                    strict == null ? (Boolean) PYRONAUT_PROCESSOR_STATIC_COMPILATION_STRICT.defaultValue() : strict
                )
            ),
            testEngine(values),
            values.bool(PYRONAUT_BUILD_PYTHON_BYTECODE_ENABLED),
            new PythonSettings.IdeStubs(
                values.bool(PYRONAUT_IDE_STUBS_ENABLED),
                values.choice(PYRONAUT_IDE_STUBS_IDE),
                values.strings(PYRONAUT_IDE_STUBS_PACKAGES),
                values.strings(PYRONAUT_IDE_STUBS_EXCLUDE_PATTERNS),
                values.string(PYRONAUT_IDE_STUBS_DESTINATION_DIR)
            )
        );
    }

    private static String processorMode(ProjectFile.Values values) {
        String mode = values.string(PYRONAUT_PROCESSOR_MODE);
        if (mode == null || mode.isBlank()) {
            return (String) PYRONAUT_PROCESSOR_MODE.defaultValue();
        }
        String normalized = mode.trim().toLowerCase(Locale.ROOT);
        if (PYRONAUT_PROCESSOR_MODE.enumValues().contains(normalized)) {
            return normalized;
        }
        throw new ProjectModelException(
            "Invalid value for '" + values.name(PYRONAUT_PROCESSOR_MODE)
                + "': expected one of " + PYRONAUT_PROCESSOR_MODE.enumValues()
        );
    }

    private static PythonSettings.TestEngine testEngine(ProjectFile.Values values) {
        String engine = values.string(PYRONAUT_TEST_ENGINE);
        if (engine == null || engine.isBlank()) {
            engine = (String) PYRONAUT_TEST_ENGINE.defaultValue();
        }
        String normalized = engine.trim().toUpperCase(Locale.ROOT);
        try {
            return PythonSettings.TestEngine.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new ProjectModelException(
                "Invalid value for '" + values.name(PYRONAUT_TEST_ENGINE)
                    + "': expected one of " + PYRONAUT_TEST_ENGINE.enumValues()
            );
        }
    }

    private static FieldSpec string(String path, String description, Object defaultValue, List<String> values, List<String> aliases) {
        return new FieldSpec(path, ValueType.STRING, description, defaultValue, values, aliases);
    }

    private static FieldSpec stringArray(String path, String description, Object defaultValue, List<String> values, List<String> aliases) {
        return new FieldSpec(path, ValueType.STRING_ARRAY, description, defaultValue, values, aliases);
    }

    private static FieldSpec bool(String path, String description, Object defaultValue) {
        return new FieldSpec(path, ValueType.BOOLEAN, description, defaultValue, List.of(), List.of());
    }

    private static FieldSpec bool(String path, String description, Object defaultValue, List<String> values, List<String> aliases) {
        return new FieldSpec(path, ValueType.BOOLEAN, description, defaultValue, values, aliases);
    }

    private static FieldSpec enumString(String path, String description, Object defaultValue, List<String> values) {
        return new FieldSpec(path, ValueType.STRING, description, defaultValue, values, List.of());
    }

    private static FieldSpec enumString(String path, String description, Object defaultValue, List<String> values, List<String> aliases) {
        return new FieldSpec(path, ValueType.STRING, description, defaultValue, values, aliases);
    }

    private static SectionSpec section(String path, boolean strict, String... aliases) {
        return new SectionSpec(path, List.of(aliases), strict);
    }
}
