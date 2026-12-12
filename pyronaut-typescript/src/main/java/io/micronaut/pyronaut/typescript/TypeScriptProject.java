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
package io.micronaut.pyronaut.typescript;

import io.micronaut.pyronaut.config.model.ProjectConfigSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.FieldSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.SectionSpec;
import io.micronaut.pyronaut.config.model.ProjectConfigSpec.ValueType;
import io.micronaut.pyronaut.config.model.ProjectFile;
import io.micronaut.pyronaut.config.model.ProjectModel;

import java.util.List;

/**
 * What TypeScript brings to the project model: the {@code package.json} a TypeScript project is described in, and
 * the settings such a project has beside those every project has.
 */
final class TypeScriptProject {

    static final FieldSpec SOURCES = new FieldSpec(
        "tool.pyronaut.sources.typescript", ValueType.STRING, "TypeScript application sources directory.", "src", List.of(), List.of());

    static final FieldSpec TEST_SOURCES = new FieldSpec(
        "tool.pyronaut.sources.typescript-test", ValueType.STRING, "TypeScript test sources directory.", "test", List.of(), List.of());

    static final FieldSpec JVM_OPTIONS = new FieldSpec(
        "tool.pyronaut.jvm.options", ValueType.STRING_ARRAY, "Options of the JVM the application runs with.", null, List.of(), List.of());

    /** The image a container image is built on where a project names none: one with a GraalVM JDK. */
    static final String BASE_IMAGE = "container-registry.oracle.com/graalvm/jdk:25";

    static final FieldSpec CONTAINER_BASE_IMAGE = new FieldSpec(
        "tool.pyronaut.container.base-image", ValueType.STRING, "The image a container image of the application is built on.", BASE_IMAGE, List.of(), List.of());

    static final FieldSpec CONTAINER_IMAGE = new FieldSpec(
        "tool.pyronaut.container.image", ValueType.STRING, "The name of the container image of the application, with its tag.", null, List.of(), List.of());

    static final FieldSpec WEB_DIRECTORY = new FieldSpec(
        "tool.pyronaut.web.directory", ValueType.STRING,
        "The directory of the front end: its pages, which the command bundles for the server and for the browser.", null, List.of(), List.of());

    static final FieldSpec CLIENT_DIRECTORY = new FieldSpec(
        "tool.pyronaut.client.directory", ValueType.STRING,
        "The directory of the front end that the build writes the client for the browser to, as server.ts.", null, List.of(), List.of());

    static final FieldSpec BUILD_OPTIONS = new FieldSpec(
        "tool.pyronaut.build.options", ValueType.STRING_ARRAY,
        "Options for the processors that read the sources as the application and its tests are compiled, each as key=value: [\"micronaut.typescript.loop.state.messages=false\"].", null, List.of(), List.of());

    /**
     * The format of an executable: the application as `native-image` of GraalVM builds it, for the machine it is
     * built on.
     */
    static final ProjectModel.PackagingFormat NATIVE = new ProjectModel.PackagingFormat("native", ProjectModel.PackagingFormat.DOCKER_NATIVE.legacyMode());

    /**
     * The format of a library: a jar of the classes of the project and nothing it depends on, for the applications
     * that depend on the package.
     */
    static final ProjectModel.PackagingFormat LIBRARY = new ProjectModel.PackagingFormat("library", ProjectModel.PackagingFormat.FAT_JAR.legacyMode());

    /**
     * The {@code package.json} of a TypeScript project: the name and the version are the package's, and the settings
     * are its {@code "micronaut"} field, in the camel case the rest of the file is written in. A key the tool does
     * not know is refused there, since nothing else reads the field. The project is packaged as the command builds
     * it, into a jar that has what it runs with.
     *
     * <p>The file has the settings the command reads and no other: what the shared model has for a build of images,
     * for the toolchain but the Java version a project needs, for validation, for the modes of the tests and of development is left out until the command
     * does something with it, and is refused where a file gives it. Of a build it has the reachability metadata a
     * native executable is built with: whether it is used, its version and the modules that take none of it. The
     * metadata is resolved as an artifact, so the address of an archive of it is no setting here. Test resources
     * are off unless a project turns them on: the command then starts their server for development mode and for
     * the tests, which have their client, and the jar it builds has not. The JDK is not one a project names the
     * download of: see the command.</p>
     */
    static final ProjectFile PACKAGE_JSON = ProjectFile.named("package.json")
        .project("")
        .settings("micronaut", ProjectFile.Keys.CAMEL)
        .strict()
        .fields(ProjectConfigSpec.PYRONAUT_SOURCES_JAVA, SOURCES, TEST_SOURCES)
        .sections(null, new SectionSpec("tool.pyronaut.jvm", List.of(), true), new SectionSpec("tool.pyronaut.container", List.of(), true),
            new SectionSpec("tool.pyronaut.client", List.of(), true), new SectionSpec("tool.pyronaut.web", List.of(), true))
        .fields(null, JVM_OPTIONS, CONTAINER_BASE_IMAGE, CONTAINER_IMAGE, CLIENT_DIRECTORY, WEB_DIRECTORY, BUILD_OPTIONS)
        .shorthand(ProjectConfigSpec.PYRONAUT_CORE_VERSION)
        .shorthand(ProjectConfigSpec.PYRONAUT_PLATFORM_VERSION)
        .defaults(ProjectConfigSpec.PYRONAUT_SOURCES_RESOURCES, "resources")
        .defaults(ProjectConfigSpec.PYRONAUT_SOURCES_TEST_RESOURCES, "test-resources")
        .formats(ProjectModel.PackagingFormat.DOCKER_JVM, LIBRARY)
        .formats(null, NATIVE)
        .defaults(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, ProjectModel.PackagingFormat.FAT_JAR.value())
        .accepts(ProjectConfigSpec.PYRONAUT_PACKAGING_FORMAT, ProjectModel.PackagingFormat.FAT_JAR.value(), LIBRARY.value(), ProjectModel.PackagingFormat.DOCKER_JVM.value(),
            NATIVE.value())
        // of the toolchain, the Java version the project needs at least, which the command honours; not the download
        .without("tool.pyronaut.toolchain.distribution", "tool.pyronaut.toolchain.type", "tool.pyronaut.toolchain.aot-cache",
            "tool.pyronaut.toolchain.version", "tool.pyronaut.toolchain.release-tag", "tool.pyronaut.toolchain.download-url")
        .without("tool.pyronaut.validation", "tool.pyronaut.build.native-base", "tool.pyronaut.build.docker",
            "tool.pyronaut.build.metadata.repository-url", "tool.pyronaut.test", "tool.pyronaut.run", "tool.pyronaut.dev", "tool.pyronaut.sources.java", "tool.pyronaut.sources.java-test",
            // the settings of test resources that the command does not read: it starts a server of its own for the
            // project, with the JDK of the project, and keeps its log with its settings
            "tool.pyronaut.test-resources.shared-server", "tool.pyronaut.test-resources.shared-server-namespace",
            "tool.pyronaut.test-resources.logs-dir", "tool.pyronaut.test-resources.debug-server", "tool.pyronaut.test-resources.java-executable",
            "tool.pyronaut.test-resources.startup-optimization", "tool.pyronaut.test-resources.leyden-jvm-args")
        .defaults(ProjectConfigSpec.PYRONAUT_TEST_RESOURCES_ENABLED, Boolean.FALSE)
        .language(values -> new Settings(values.string(SOURCES), values.string(TEST_SOURCES), values.strings(JVM_OPTIONS), values.string(CONTAINER_BASE_IMAGE),
            values.string(CONTAINER_IMAGE), values.string(CLIENT_DIRECTORY), values.string(WEB_DIRECTORY), values.strings(BUILD_OPTIONS)))
        .build();

    private TypeScriptProject() {
    }

    /**
     * The settings of a project that are of TypeScript.
     *
     * @param sources     the directory of the TypeScript sources of the application
     * @param testSources the directory of the test files
     * @param jvmOptions  the options of the JVM the application runs with
     * @param baseImage   the image a container image of the application is built on
     * @param image       the name of that container image, or null for the name and the version of the package
     * @param clientDirectory the directory the build writes the client for the browser to, or null for none: the
     *                    visitor that writes it is the module micronaut-http-browser-client among the build
     *                    dependencies, and without it nothing is written
     * @param webDirectory the directory of the front end, or null for none: see {@link FrontEnd}. The client is
     *                    written to its directory {@code generated} where the project names no other
     * @param buildOptions the options for the processors that read the sources, each as {@code key=value}: what a
     *                    build with Gradle or Maven passes to the Java compiler as {@code -Akey=value}
     */
    record Settings(String sources, String testSources, List<String> jvmOptions, String baseImage, String image, String clientDirectory,
                    String webDirectory, List<String> buildOptions) {
        Settings {
            jvmOptions = jvmOptions == null ? List.of() : List.copyOf(jvmOptions);
            buildOptions = buildOptions == null ? List.of() : List.copyOf(buildOptions);
            baseImage = baseImage == null || baseImage.isBlank() ? BASE_IMAGE : baseImage;
        }
    }
}
