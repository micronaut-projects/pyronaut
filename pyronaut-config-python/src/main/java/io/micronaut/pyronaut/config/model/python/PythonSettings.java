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

import io.micronaut.pyronaut.config.model.ProjectModel;

import java.util.List;

/**
 * The settings of a project that are of Python: what {@link ProjectModel.Settings#language(Class)} has for a project
 * described in a {@code pyproject.toml}, or in the {@code project.toml} of a Java project that has Python sources.
 *
 * @param sources the directory of the Python sources of the application
 * @param testSources the directory of the Python tests
 * @param processor the tool.pyronaut.processor table
 * @param testEngine the engines the tests run on
 * @param bytecodeEnabled whether the Python resources of a build include bytecode caches
 * @param ideStubs the tool.pyronaut.ide-stubs table
 */
public record PythonSettings(String sources,
                             String testSources,
                             Processor processor,
                             TestEngine testEngine,
                             Boolean bytecodeEnabled,
                             IdeStubs ideStubs) {

    /**
     * What a project has where it gives none of these settings.
     */
    public static final PythonSettings DEFAULT = new PythonSettings(
        (String) PythonProject.PYRONAUT_SOURCES_PYTHON.defaultValue(),
        (String) PythonProject.PYRONAUT_SOURCES_PYTHON_TEST.defaultValue(),
        new Processor((String) PythonProject.PYRONAUT_PROCESSOR_MODE.defaultValue()),
        TestEngine.BOTH,
        (Boolean) PythonProject.PYRONAUT_BUILD_PYTHON_BYTECODE_ENABLED.defaultValue(),
        new IdeStubs(Boolean.TRUE, "vscode", List.of("io.micronaut", "jakarta"), List.of("*ModuleInfo"), "__pyronaut__/ide-stubs")
    );

    private static final PythonSettings NONE = new PythonSettings(null, null, null, null, null, null);

    /**
     * The settings of Python of a project.
     *
     * @param model a project
     * @return its settings of Python, each of them {@code null} where the model was not read from a file
     * @throws IllegalStateException where the project is one of another language
     */
    public static PythonSettings of(ProjectModel model) {
        return of(model.settings());
    }

    /**
     * The settings of Python among the settings of a project.
     *
     * @param settings the settings of a project
     * @return its settings of Python, each of them {@code null} where the model was not read from a file
     * @throws IllegalStateException where the project is one of another language
     */
    public static PythonSettings of(ProjectModel.Settings settings) {
        // a model that was made, and not read from a file, has the settings of no language
        return settings.language() == null ? NONE : settings.language(PythonSettings.class);
    }

    /**
     * These settings with another table of the processor.
     *
     * @param changed the tool.pyronaut.processor table
     * @return the settings with it
     */
    public PythonSettings withProcessor(Processor changed) {
        return new PythonSettings(sources, testSources, changed, testEngine, bytecodeEnabled, ideStubs);
    }

    /**
     * These settings with another table of the IDE stubs.
     *
     * @param changed the tool.pyronaut.ide-stubs table
     * @return the settings with it
     */
    public PythonSettings withIdeStubs(IdeStubs changed) {
        return new PythonSettings(sources, testSources, processor, testEngine, bytecodeEnabled, changed);
    }

    /**
     * tool.pyronaut.processor table.
     *
     * @param mode processor execution mode (for example jvm or native)
     * @param incremental whether incremental compilation is enabled
     * @param pythonIncrementalMode handling of dynamic or unresolved Python relationships
     * @param daemon whether the compiler daemon is enabled
     * @param typeCheck the tool.pyronaut.processor.type-check table
     * @param staticCompilation the tool.pyronaut.processor.static-compilation table
     */
    public record Processor(String mode,
                            Boolean incremental,
                            String pythonIncrementalMode,
                            Boolean daemon,
                            TypeCheck typeCheck,
                            StaticCompilation staticCompilation) {

        /**
         * @param mode processor execution mode
         * @param incremental whether incremental compilation is enabled
         * @param pythonIncrementalMode handling of dynamic or unresolved Python relationships
         * @param daemon whether the compiler daemon is enabled
         */
        public Processor(String mode, Boolean incremental, String pythonIncrementalMode, Boolean daemon) {
            this(mode, incremental, pythonIncrementalMode, daemon, TypeCheck.DEFAULT, StaticCompilation.DEFAULT);
        }

        /**
         * @param mode processor execution mode
         */
        public Processor(String mode) {
            this(mode, Boolean.FALSE, "conservative", Boolean.FALSE);
        }

        /**
         * @param mode processor execution mode
         * @param incremental whether incremental compilation is enabled
         */
        public Processor(String mode, Boolean incremental) {
            this(mode, incremental, "conservative", Boolean.FALSE);
        }

        /**
         * @param mode processor execution mode
         * @param incremental whether incremental compilation is enabled
         * @param pythonIncrementalMode handling of dynamic or unresolved Python relationships
         */
        public Processor(String mode, Boolean incremental, String pythonIncrementalMode) {
            this(mode, incremental, pythonIncrementalMode, Boolean.FALSE);
        }
    }

    /**
     * tool.pyronaut.processor.type-check table.
     *
     * @param mode how Python sources are checked against the Java types they use: off, warn or error
     */
    public record TypeCheck(String mode) {
        /**
         * The defaults: no checking.
         */
        public static final TypeCheck DEFAULT = new TypeCheck("off");
    }

    /**
     * tool.pyronaut.processor.static-compilation table.
     *
     * @param mode which Python method bodies are compiled to Java: off, annotated or all
     * @param report the directory the report is written to, relative to the project
     * @param strict whether an explicit CompileStatic that cannot be honoured fails the build
     */
    public record StaticCompilation(String mode, String report, Boolean strict) {
        /**
         * The defaults: no compilation, the report under the project's pyronaut directory.
         */
        public static final StaticCompilation DEFAULT = new StaticCompilation("off", "__pyronaut__/reports/static-compilation", Boolean.FALSE);
    }

    /**
     * Test engines supported by Pyronaut project test execution.
     */
    public enum TestEngine {
        JUNIT,
        PYTEST,
        BOTH
    }

    /**
     * tool.pyronaut.ide-stubs table.
     *
     * @param enabled whether IDE stub generation is enabled
     * @param ide target IDE to configure for the generated stubs
     * @param packages Java packages to render into Python stubs
     * @param excludePatterns fully qualified Java type-name patterns excluded from stub generation
     * @param destinationDir destination directory for generated stubs
     */
    public record IdeStubs(Boolean enabled,
                           String ide,
                           List<String> packages,
                           List<String> excludePatterns,
                           String destinationDir) {
    }
}
