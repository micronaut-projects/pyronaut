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
import java.util.Map;

/**
 * Immutable model of a project, as its project file describes it: the {@code pyproject.toml} of a Python project,
 * the {@code package.json} of a TypeScript project. {@link ProjectFile} says where a kind of file has what.
 *
 * <p>The records here are the settings every project has. Those of the language a project is written in are an
 * object of that language, which {@link Settings#language(Class)} has.</p>
 *
 * @param project project table
 * @param buildSystem build-system table
 * @param settings the settings of the tool
 */
public record ProjectModel(Project project,
                             BuildSystem buildSystem,
                             Settings settings) {
    private static final String JVM_MODE = "jvm";
    private static final String NATIVE_MODE = "native";

    /**
     * Project table.
     *
     * @param name project name
     * @param version project version
     * @param dynamic dynamic project fields
     */
    public record Project(String name,
                          String version,
                          List<String> dynamic) {
        public Project {
            dynamic = dynamic == null ? List.of() : List.copyOf(dynamic);
        }
    }

    /**
     * Build-system table.
     *
     * @param requires build requirements
     * @param buildBackend build backend value
     */
    public record BuildSystem(List<String> requires,
                              String buildBackend) {
        public BuildSystem {
            requires = requires == null ? List.of() : List.copyOf(requires);
        }
    }

    /**
     * The settings of the tool: the {@code [tool.pyronaut]} table of a {@code pyproject.toml}.
     *
     * @param coreVersion Micronaut Core BOM version
     * @param platformVersion Micronaut Platform BOM version
     * @param repositories configured repositories
     * @param packaging packaging defaults
     * @param dependencies dependency scopes
     * @param run runtime execution settings
     * @param controlPanel control panel settings
     * @param build build defaults/settings
     * @param test test execution settings
     * @param sources project source/resource directory settings
     * @param toolchain toolchain resolution settings
     * @param validation validation settings
     * @param testResources test resources settings
     * @param controlPanelConfigured whether the control-panel section was explicitly configured
     * @param language the settings of the language of the project, an object the language made of them: see
     *     {@link #language(Class)}
     */
    public record Settings(String coreVersion,
                           String platformVersion,
                           List<String> repositories,
                           Packaging packaging,
                           Dependencies dependencies,
                           Run run,
                           ControlPanel controlPanel,
                           Build build,
                           Test test,
                           Sources sources,
                           Toolchain toolchain,
                           Validation validation,
                           TestResources testResources,
                           boolean controlPanelConfigured,
                           Object language) {
        public Settings {
            repositories = repositories == null ? List.of() : List.copyOf(repositories);
            packaging = packaging == null ? new Packaging(null) : packaging;
            if (build != null && !packaging.format().legacyMode().equals(build.mode())) {
                build = new Build(
                    packaging.format().legacyMode(),
                    build.nativeBase(),
                    build.metadata(),
                    build.docker(),
                    build.nativeImageArgs()
                );
            }
        }

        /**
         * The settings of the language of the project.
         *
         * @param type the class of the settings of a language
         * @param <S> the type of them
         * @return the settings of that language
         * @throws IllegalStateException where the project is one of another language
         */
        public <S> S language(Class<S> type) {
            if (!type.isInstance(language)) {
                throw new IllegalStateException("The project has no " + type.getSimpleName() + ": it is not one of that language");
            }
            return type.cast(language);
        }
    }

    /**
     * tool.pyronaut.packaging table.
     *
     * @param format default packaging format
     */
    public record Packaging(PackagingFormat format) {
        public Packaging {
            // the format of a model that was not read from a file, which has the default its language gives
            format = format == null ? PackagingFormat.FAT_JAR : format;
        }
    }

    /**
     * A production packaging format. The formats the projects of every language can have are the constants here.
     * A language declares the formats only its projects have, as Python does its wheels, and names them in the
     * {@link ProjectFile} of its projects, which says what formats a file may give: {@link ProjectFile#formats()}.
     *
     * @param value      the value a project file gives
     * @param legacyMode the legacy JVM/native build mode represented by this format
     */
    public record PackagingFormat(String value, String legacyMode) {
        public static final PackagingFormat FAT_JAR = new PackagingFormat("fat-jar", JVM_MODE);
        public static final PackagingFormat DOCKER_JVM = new PackagingFormat("docker-jvm", JVM_MODE);
        public static final PackagingFormat DOCKER_NATIVE = new PackagingFormat("docker-native", NATIVE_MODE);
        public static final PackagingFormat DOCKER_CREMA = new PackagingFormat("docker-crema", NATIVE_MODE);

        /**
         * The formats the projects of every language can have, in the order they are listed.
         */
        public static final List<PackagingFormat> SHARED = List.of(FAT_JAR, DOCKER_JVM, DOCKER_NATIVE, DOCKER_CREMA);

        public PackagingFormat {
            if (value == null || value.isBlank() || legacyMode == null) {
                throw new IllegalArgumentException("A packaging format has a value and a build mode");
            }
        }
    }

    /**
     * tool.pyronaut.test table.
     *
     * @param mode test execution mode (for example jvm or native)
     * @param verbose whether application logs and test framework output stream to the console instead of the report
     * @param continuous how continuous testing runs the tests again on the JVM toolchain, restart or process
     * @param reportPath the path the live HTML report of continuous testing is served at, null for the default
     */
    public record Test(String mode, Boolean verbose, String continuous, String reportPath) {
        /**
         * The path the live HTML report is served at by default.
         */
        public static final String DEFAULT_REPORT_PATH = "/tests/";

        /**
         * A table that gives the mode alone.
         *
         * @param mode test execution mode
         */
        public Test(String mode) {
            this(mode, null, null, null);
        }

        /**
         * @return whether test execution streams application logs and test
         * framework output to the console instead of the report
         */
        public boolean verboseEnabled() {
            return Boolean.TRUE.equals(verbose);
        }

        /**
         * @return the path the live HTML report of continuous testing is served at
         */
        public String reportPathOrDefault() {
            return reportPath == null || reportPath.isBlank() ? DEFAULT_REPORT_PATH : reportPath.strip();
        }
    }

    /**
     * tool.pyronaut.run table.
     *
     * @param bannerEnabled whether the Micronaut banner is printed when running the application
     */
    public record Run(Boolean bannerEnabled) {
    }

    /**
     * tool.pyronaut.control-panel table.
     *
     * @param enabled whether development control panel support is enabled
     * @param path URL path where the control panel is served
     * @param productionEnabled whether control panel support is included in production runtime artifacts
     */
    public record ControlPanel(Boolean enabled,
                               String path,
                               Boolean productionEnabled) {
    }

    /**
     * tool.pyronaut.sources table.
     *
     * @param java Java application sources directory
     * @param javaTest Java test sources directory
     * @param resources application resources directory
     * @param testResources test resources directory
     * @param additionalResources additional application resources directories
     * @param additionalTestResources additional test resources directories
     */
    public record Sources(String java,
                          String javaTest,
                          String resources,
                          String testResources,
                          List<String> additionalResources,
                          List<String> additionalTestResources) {
        public Sources {
            additionalResources = additionalResources == null ? List.of() : List.copyOf(additionalResources);
            additionalTestResources = additionalTestResources == null ? List.of() : List.copyOf(additionalTestResources);
        }

        /**
         * The directories without additional ones.
         *
         * @param java Java application sources directory
         * @param javaTest Java test sources directory
         * @param resources application resources directory
         * @param testResources test resources directory
         */
        public Sources(String java, String javaTest, String resources, String testResources) {
            this(java, javaTest, resources, testResources, List.of(), List.of());
        }
    }

    /**
     * tool.pyronaut.toolchain table.
     *
     * @param distribution desired GraalVM distribution/channel (for example ce, ee, or dev)
     * @param type CLI execution toolchain (jvm or native)
     * @param version desired GraalVM version string
     * @param javaVersion minimum required Java major version
     * @param releaseTag release tag used to resolve dev builds
     * @param downloadUrl explicit archive URL override
     */
    public record Toolchain(String distribution,
                            String type,
                            String version,
                            Integer javaVersion,
                            String releaseTag,
                            String downloadUrl) {
    }

    /**
     * tool.pyronaut.dependencies table.
     *
     * @param runtime runtime dependencies
     * @param developmentRuntime development runtime dependencies
     * @param build build dependencies
     * @param test test dependencies
     * @param boms user-declared Maven BOMs
     * @param exclusions global transitive exclusions
     * @param artifactExclusions per-direct-dependency transitive exclusions
     */
    public record Dependencies(List<String> runtime,
                               List<String> developmentRuntime,
                               List<String> build,
                               List<String> test,
                               List<String> boms,
                               List<String> exclusions,
                               Map<String, List<String>> artifactExclusions) {
        public Dependencies {
            runtime = runtime == null ? List.of() : List.copyOf(runtime);
            developmentRuntime = developmentRuntime == null ? List.of() : List.copyOf(developmentRuntime);
            build = build == null ? List.of() : List.copyOf(build);
            test = test == null ? List.of() : List.copyOf(test);
            boms = boms == null ? List.of() : List.copyOf(boms);
            exclusions = exclusions == null ? List.of() : List.copyOf(exclusions);
            if (artifactExclusions == null || artifactExclusions.isEmpty()) {
                artifactExclusions = Map.of();
            } else {
                var normalized = new java.util.LinkedHashMap<String, List<String>>();
                artifactExclusions.forEach((key, value) -> normalized.put(key, value == null ? List.of() : List.copyOf(value)));
                // in the order the file gives them, as Map.copyOf would not keep it from one run to the next: the
                // text of the model is what a command compares a run with the one before by
                artifactExclusions = java.util.Collections.unmodifiableMap(normalized);
            }
        }

        public Dependencies(List<String> runtime, List<String> developmentRuntime, List<String> build, List<String> test) {
            this(runtime, developmentRuntime, build, test, List.of(), List.of(), Map.of());
        }
    }

    /**
     * tool.pyronaut.build table.
     *
     * @param mode legacy default build mode, derived from {@link Packaging#format()}
     * @param nativeBase local reusable native runtime image path or URL
     * @param metadata native image metadata settings
     * @param docker container image build settings
     * @param nativeImageArgs extra native-image arguments for every native build of the project
     */
    public record Build(String mode,
                        String nativeBase,
                        Metadata metadata,
                        Docker docker,
                        List<String> nativeImageArgs) {
        public Build {
            nativeImageArgs = nativeImageArgs == null ? List.of() : List.copyOf(nativeImageArgs);
        }

        public Build(String mode, String nativeBase, Metadata metadata, Docker docker) {
            this(mode, nativeBase, metadata, docker, List.of());
        }

        public Build(String mode, Metadata metadata, Docker docker) {
            this(mode, null, metadata, docker);
        }

        /**
         * @return the legacy JVM/native build mode
         * @deprecated Use {@link Settings#packaging()} and {@link Packaging#format()}.
         */
        @Deprecated(forRemoval = true)
        @Override
        public String mode() {
            return mode;
        }
    }

    /**
     * tool.pyronaut.build.metadata table.
     *
     * @param enabled whether metadata lookup is enabled
     * @param version metadata repository version override
     * @param repositoryUrl explicit metadata repository URL override
     * @param excludedModules modules excluded from metadata resolution
     */
    public record Metadata(Boolean enabled,
                           String version,
                           String repositoryUrl,
                           List<String> excludedModules) {
        public Metadata {
            excludedModules = excludedModules == null ? List.of() : List.copyOf(excludedModules);
        }
    }

    /**
     * tool.pyronaut.build.docker table.
     *
     * @param imageName image name/tag repository prefix
     * @param dockerfile custom Dockerfile for JVM container builds
     * @param dockerfileNative custom Dockerfile for native container builds
     * @param jvmBaseImage JVM runtime base image
     * @param nativeBuilderImage native builder image
     * @param nativeBaseImage native runtime base image for non-static builds
     * @param staticNativeBuilderImage native builder image for static builds
     * @param staticNativeBaseImage native runtime base image for static builds
     * @param baseImage reusable Pyronaut native runtime image
     */
    public record Docker(String imageName,
                         String dockerfile,
                         String dockerfileNative,
                         String jvmBaseImage,
                         String nativeBuilderImage,
                         String nativeBaseImage,
                         String staticNativeBuilderImage,
                         String staticNativeBaseImage,
                         String baseImage) {
        public Docker(String imageName,
                      String dockerfile,
                      String dockerfileNative,
                      String jvmBaseImage,
                      String nativeBuilderImage,
                      String nativeBaseImage,
                      String staticNativeBuilderImage,
                      String staticNativeBaseImage) {
            this(imageName, dockerfile, dockerfileNative, jvmBaseImage, nativeBuilderImage, nativeBaseImage,
                staticNativeBuilderImage, staticNativeBaseImage, null);
        }
    }

    /**
     * tool.pyronaut.validation table.
     *
     * @param enabled whether validation is enabled globally
     * @param failOnNotPresent fail when expected config/classpath entries are missing
     * @param deduceEnvironments infer environments from runtime context
     * @param validateDependencyInjection enable dependency-injection validation
     * @param dependencyInjectionValidationStrategy dependency-injection validation strategy
     * @param format report format (json/html/both)
     * @param suppressions warning/error suppression patterns
     * @param suppressInjectErrors dependency-injection error suppressions
     * @param projectBaseDir project base directory for path normalization
     * @param resourcesDirs default resources directories for validation
     * @param run run scenario validation settings
     * @param test test scenario validation settings
     * @param production production scenario validation settings
     */
    public record Validation(Boolean enabled,
                             Boolean failOnNotPresent,
                             Boolean deduceEnvironments,
                             Boolean validateDependencyInjection,
                             String dependencyInjectionValidationStrategy,
                             String format,
                             List<String> suppressions,
                             List<String> suppressInjectErrors,
                             String projectBaseDir,
                             List<String> resourcesDirs,
                             ValidationScenario run,
                             ValidationScenario test,
                             ValidationScenario production) {
        public Validation {
            suppressions = suppressions == null ? List.of() : List.copyOf(suppressions);
            suppressInjectErrors = suppressInjectErrors == null ? List.of() : List.copyOf(suppressInjectErrors);
            resourcesDirs = resourcesDirs == null ? List.of() : List.copyOf(resourcesDirs);
        }
    }

    /**
     * Validation scenario table (run/test/production).
     *
     * @param enabled whether this scenario is enabled
     * @param environments environments applied for this scenario
     * @param includeDefaultEnvironment include Micronaut default environment
     * @param overrideClasspath use explicit classpath instead of inferred classpath
     * @param classpath explicit scenario classpath
     * @param additionalClasspath additional classpath entries appended after base classpath
     * @param resourcesDirs scenario resources directories
     * @param outputDir scenario-specific output directory override
     */
    public record ValidationScenario(Boolean enabled,
                                     List<String> environments,
                                     Boolean includeDefaultEnvironment,
                                     Boolean overrideClasspath,
                                     List<String> classpath,
                                     List<String> additionalClasspath,
                                     List<String> resourcesDirs,
                                     String outputDir) {
        public ValidationScenario {
            environments = environments == null ? List.of() : List.copyOf(environments);
            classpath = classpath == null ? List.of() : List.copyOf(classpath);
            additionalClasspath = additionalClasspath == null ? List.of() : List.copyOf(additionalClasspath);
            resourcesDirs = resourcesDirs == null ? List.of() : List.copyOf(resourcesDirs);
        }
    }

    /**
     * tool.pyronaut.testResources table.
     *
     * @param configured whether the testResources table is explicitly present in pyproject.toml
     * @param enabled whether standalone test resources server support is enabled
     * @param version requested test-resources tooling version
     * @param explicitPort explicit server port (otherwise ephemeral)
     * @param inferClasspath infer launcher classpath from runtime
     * @param additionalModules additional test resources modules
     * @param clientTimeout client timeout in seconds
     * @param sharedServer use shared server settings path under user home
     * @param sharedServerNamespace namespace suffix for shared server settings directory
     * @param logsDir directory for test resources server logs
     * @param serverIdleTimeoutMinutes idle timeout before server self-shutdown
     * @param serverSystemProperties JVM system properties passed to server process
     * @param serverEnvironment environment variables passed to server process
     * @param debugServer enable server debug mode
     * @param javaExecutable explicit Java executable for server process
     * @param startupOptimization startup optimization mode (none/auto/leyden/cds)
     * @param leydenJvmArgs Leyden JVM args used for best-effort startup optimization
     */
    public record TestResources(boolean configured,
                                Boolean enabled,
                                String version,
                                Integer explicitPort,
                                Boolean inferClasspath,
                                List<String> additionalModules,
                                Integer clientTimeout,
                                Boolean sharedServer,
                                String sharedServerNamespace,
                                String logsDir,
                                Integer serverIdleTimeoutMinutes,
                                Map<String, String> serverSystemProperties,
                                Map<String, String> serverEnvironment,
                                Boolean debugServer,
                                String javaExecutable,
                                String startupOptimization,
                                List<String> leydenJvmArgs) {
        public TestResources {
            additionalModules = additionalModules == null ? List.of() : List.copyOf(additionalModules);
            serverSystemProperties = ordered(serverSystemProperties);
            serverEnvironment = ordered(serverEnvironment);
            leydenJvmArgs = leydenJvmArgs == null ? List.of() : List.copyOf(leydenJvmArgs);
        }

        // An unmodifiable copy in the order it was given, the order of the file, where Map.copyOf would not keep it
        // from one run to the next: the text of the model is what a command compares a run with the one before by
        private static Map<String, String> ordered(Map<String, String> values) {
            return values == null || values.isEmpty() ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(values));
        }
    }
}
