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
package io.micronaut.pyronaut.dev;

import io.micronaut.dev.compile.CompilationRequest;
import io.micronaut.dev.compile.CompilationResult;
import io.micronaut.dev.compile.SourceCompiler;
import io.micronaut.dev.compile.SourceKind;
import io.micronaut.dev.manifest.DevManifest;
import io.micronaut.pyronaut.config.model.NativeProvidedJarResolver;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.PyronautHome;
import io.micronaut.pyronaut.config.model.python.PythonSettings;
import io.micronaut.python.processing.PythonAnnotationProcessor;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The files the launchers of the development runtime share: the project's paths, the classpath
 * manifests {@code pyronaut install} writes, and what {@code pyronaut process} leaves that the
 * development runtime takes over. It depends on neither the run nor the test launcher, so that
 * each of them loads without the other.
 */
final class DevReloadFiles {

    static final String PYRONAUT_DIR = "__pyronaut__";
    static final String DEV_DIR = "micronaut-dev";
    static final String BUILD_DEPENDENCIES_MANIFEST = "resolved-build-dependencies";
    static final String PROCESSOR_OPTIONS = "resolved-processor-options";
    /**
     * The jars of the compiler APIs of a native launcher, which the CLI names, as for a direct source launch.
     */
    static final String COMPILER_CLASSPATH_PROPERTY = "pyronaut.dev.compiler.class.path";
    /**
     * The compiler option that sets whether the Python compiler writes a bytecode cache for every module.
     */
    static final String PYTHON_BYTECODE_OPTION = "-A" + PythonAnnotationProcessor.BYTECODE_OPTION + "=";
    /**
     * The compiler option that sets whether the OpenAPI visitor writes an AsciiDoc file.
     */
    static final String OPENAPI_ADOC_OPTION = "-Amicronaut.openapi.adoc.enabled=";

    private DevReloadFiles() {
    }

    /**
     * The compiler options of the Python compilation, with the Python bytecode setting of the project, which
     * {@code pyronaut process} compiles with: the development runtime compiles the project again in process, and
     * writes the same resources and file list only with the same setting, so that the first edit of a session changes
     * the edited module alone, which the runtime patches in place.
     *
     * @param options The processor options recorded by {@code pyronaut process}
     * @param model The project
     * @return The options, with the bytecode setting unless they hold one already
     */
    static List<String> withPythonBytecode(List<String> options, ProjectModel model) {
        // as pyronaut process decides it
        return withPythonBytecode(options, Boolean.TRUE.equals(PythonSettings.of(model).bytecodeEnabled()));
    }

    /**
     * The compiler options of the Python compilation, with a Python bytecode setting.
     *
     * @param options The processor options
     * @param enabled Whether every module gets a bytecode cache
     * @return The options, with the setting unless they hold one already
     */
    static List<String> withPythonBytecode(List<String> options, boolean enabled) {
        if (options.stream().anyMatch(option -> option.startsWith(PYTHON_BYTECODE_OPTION))) {
            return options;
        }
        List<String> withBytecode = new ArrayList<>(options);
        withBytecode.add(PYTHON_BYTECODE_OPTION + enabled);
        return List.copyOf(withBytecode);
    }

    /**
     * The compiler options, with the OpenAPI AsciiDoc output turned off where {@code pyronaut process} writes none. On
     * the JVM the launcher of the development runtime holds the AsciiDoc converter, and the OpenAPI visitor, which
     * finds it there, writes an AsciiDoc file that {@code pyronaut process}, whose launcher holds no converter, writes
     * only when the build dependencies hold one: the first compilation of a session added that file, a resource a
     * patch in place cannot take, and the first edit started a new generation. A native image holds the converter for
     * both.
     *
     * @param options The processor options
     * @param buildDependencies The build dependencies {@code pyronaut process} compiled with
     * @return The options, with the AsciiDoc output turned off when it differs, unless they set it already
     */
    static List<String> withOpenApiAdoc(List<String> options, List<Path> buildDependencies) {
        return withOpenApiAdoc(options, buildDependencies, "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode")));
    }

    static List<String> withOpenApiAdoc(List<String> options, List<Path> buildDependencies, boolean nativeImage) {
        if (nativeImage
            || options.stream().anyMatch(option -> option.startsWith(OPENAPI_ADOC_OPTION))
            || !holdsJarOf(buildDependencies, "micronaut-openapi")
            || holdsJarOf(buildDependencies, "micronaut-openapi-adoc")) {
            return options;
        }
        List<String> withoutAdoc = new ArrayList<>(options);
        withoutAdoc.add(OPENAPI_ADOC_OPTION + false);
        return List.copyOf(withoutAdoc);
    }

    private static boolean holdsJarOf(List<Path> paths, String artifactId) {
        for (Path path : paths) {
            Path fileName = path.getFileName();
            if (fileName != null && fileName.toString().endsWith(".jar") && isJarOf(fileName.toString(), artifactId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves a configured path against the project directory.
     *
     * @param root The project directory
     * @param configured The path as configured
     * @return The absolute path
     */
    static Path resolve(Path root, String configured) {
        Path path = Path.of(configured);
        return (path.isAbsolute() ? path : root.resolve(path)).toAbsolutePath().normalize();
    }

    /**
     * @param url A file URL of a classpath
     * @return Its path
     */
    static Path path(URL url) {
        try {
            return Path.of(url.toURI()).toAbsolutePath().normalize();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Not a file URL: " + url, e);
        }
    }

    /**
     * @param file A manifest of paths, one per line
     * @return The paths, none when the file does not exist
     */
    static List<Path> readLines(Path file) {
        return readStrings(file).stream().map(Path::of).toList();
    }

    /**
     * @param file A file of values, one per line
     * @return The values that are not blank, none when the file does not exist
     */
    static List<String> readStrings(Path file) {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    /**
     * Writes values, one per line.
     *
     * @param file The file
     * @param lines The values
     * @throws IOException if the file cannot be written
     */
    /**
     * Writes a path list of a manifest to an argument file beside it, one path per line: an inline list is split on
     * commas and the path separator, which a project directory may contain.
     *
     * @param devDir The directory of the manifest
     * @param name The argument file's name, without its extension
     * @param paths The paths
     * @return The manifest value naming the file
     * @throws IOException if the file cannot be written
     */
    static String pathList(Path devDir, String name, List<Path> paths) throws IOException {
        String file = name + ".argfile";
        writeLines(devDir.resolve(file), paths.stream().map(Path::toString).toList());
        return "@" + file;
    }

    static void writeLines(Path file, List<String> lines) throws IOException {
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    /**
     * A path without the jars of the artifacts the native image holds, as {@code pyronaut process} runs in a native
     * launch: a processor the image holds runs from the image, not from a jar loaded at runtime. Outside a native
     * launch the CLI names none, and the path is kept as it is. The CLI names them in
     * {@link NativeProvidedJarResolver#ARTIFACTS_PROPERTY}, inline or as {@code @<manifest>}.
     *
     * @param paths The path
     * @return The path without those jars
     */
    static List<Path> withoutNativeProvidedArtifacts(List<Path> paths) {
        return withoutNativeProvidedArtifacts(NativeProvidedJarResolver.providedArtifactCoordinates(), paths, localRepository());
    }

    /**
     * A compile classpath with the jars of the compiler APIs the native image was built with after it, as
     * {@code pyronaut process} compiles with them in a native launch: the image cannot hand its own classes to javac,
     * and what the processors it holds generate refers to their versions, such as sourcegen's
     * {@code @GeneratedSource}, which the project's versions may not have. The classpath's entries come first, so the
     * project's versions win where both have a class. Outside a native launch the CLI names none, and the classpath is kept as it is.
     *
     * @param classpath The compile classpath
     * @return The classpath, then the compiler jars it does not hold
     */
    static List<Path> withNativeCompilerClasspath(List<Path> classpath) {
        return withCompilerClasspath(classpath, System.getProperty(COMPILER_CLASSPATH_PROPERTY, ""));
    }

    static List<Path> withCompilerClasspath(List<Path> classpath, String compilerClasspath) {
        Set<Path> entries = new LinkedHashSet<>(classpath);
        for (String entry : compilerClasspath.split(Pattern.quote(File.pathSeparator))) {
            if (!entry.isBlank()) {
                entries.add(Path.of(entry));
            }
        }
        return List.copyOf(entries);
    }

    /**
     * Whether a jar is the one of an artifact: its name, a dash and its version, so that {@code micronaut-inject}
     * does not match {@code micronaut-inject-java}.
     */
    private static boolean isJarOf(String jarName, String artifactId) {
        int length = artifactId.length();
        return jarName.length() > length + 1 && jarName.startsWith(artifactId) && jarName.charAt(length) == '-'
            && Character.isDigit(jarName.charAt(length + 1));
    }

    static List<Path> withoutNativeProvidedArtifacts(List<String> providedArtifacts, List<Path> paths, Path repository) {
        List<Path> artifacts = providedArtifacts.stream()
            .map(String::strip)
            .map(coordinate -> coordinate.split(":", 2))
            .filter(parts -> parts.length == 2 && !parts[0].isEmpty() && !parts[1].isEmpty())
            .map(parts -> repository.resolve(parts[0].replace('.', '/')).resolve(parts[1]))
            .toList();
        if (artifacts.isEmpty()) {
            return paths;
        }
        return paths.stream()
            .filter(path -> artifacts.stream().noneMatch(artifact -> isMavenJar(path, artifact)))
            .toList();
    }

    private static Path localRepository() {
        String configured = System.getenv("PYRONAUT_LOCAL_REPOSITORY");
        if (configured == null || configured.isBlank()) {
            configured = System.getProperty("maven.repo.local");
        }
        return configured == null || configured.isBlank() ? PyronautHome.userHome().resolve(".m2/repository")
            : Path.of(configured).toAbsolutePath().normalize();
    }

    private static boolean isMavenJar(Path path, Path artifact) {
        Path normalized = path.toAbsolutePath().normalize();
        Path version = normalized.getParent();
        if (version == null || !artifact.equals(version.getParent())) {
            return false;
        }
        String name = normalized.getFileName().toString();
        return name.startsWith(artifact.getFileName() + "-") && name.endsWith(".jar");
    }

    /**
     * Makes the next {@code pyronaut process} compile the passes again, from here on written by the development
     * runtime: their source fingerprints and incremental state describe the output as the processor left it.
     *
     * @param pyronautDir The {@code __pyronaut__} directory
     * @param passes The passes, {@code main} or {@code test}
     * @throws IOException if a file cannot be deleted
     */
    static void forgetProcessorState(Path pyronautDir, String... passes) throws IOException {
        for (String pass : passes) {
            Files.deleteIfExists(pyronautDir.resolve("processor-" + pass + ".sha256"));
            deleteRecursively(pyronautDir.resolve("incremental").resolve(pass));
        }
    }

    /**
     * The compilers, each forgetting the processor's state of the passes before it compiles into the processed classes,
     * under the lock of its output the development runtime holds across a compilation: a {@code pyronaut process} that
     * ran meanwhile recorded the fingerprint of the sources it compiled, which the classes would no longer match, so
     * that it would take a later return to those sources for a cache hit. A compilation into an output of the runtime's
     * own, such as that of the tests in test mode, leaves the state alone, as no {@code pyronaut process} writes there.
     *
     * @param compilers The compilers by language
     * @param pyronautDir The {@code __pyronaut__} directory
     * @param processedOutputs The outputs {@code pyronaut process} writes
     * @param passes The passes whose output the compilers write
     * @return The compilers to use
     */
    static Map<SourceKind, SourceCompiler> forgettingProcessorState(Map<SourceKind, SourceCompiler> compilers,
                                                                    Path pyronautDir,
                                                                    Set<Path> processedOutputs,
                                                                    String... passes) {
        Map<SourceKind, SourceCompiler> forgetting = new LinkedHashMap<>();
        // a compiler handling several languages is one compiler, wrapped once
        Map<SourceCompiler, SourceCompiler> wrapped = new IdentityHashMap<>();
        Set<Path> outputs = new HashSet<>();
        for (Path output : processedOutputs) {
            outputs.add(output.toAbsolutePath().normalize());
        }
        Runnable forget = () -> forgetProcessorStateUnchecked(pyronautDir, passes);
        compilers.forEach((kind, compiler) -> forgetting.put(kind,
            wrapped.computeIfAbsent(compiler, delegate -> new ForgettingProcessorState(delegate, outputs, forget))));
        return forgetting;
    }

    /**
     * The outputs of the manifest's sources, the processed classes {@code pyronaut process} writes, apart from those
     * of the tests, which the development runtime compiles into an output of its own.
     *
     * @param manifest The development manifest
     * @return The outputs
     */
    static Set<Path> processedOutputs(DevManifest manifest) {
        Set<Path> outputs = new LinkedHashSet<>();
        Set<Path> testOutputs = new HashSet<>();
        for (SourceKind kind : SourceKind.values()) {
            // a language the manifest declares no output for falls back to its first reloadable root, which may be
            // the tests' output
            outputOf(() -> manifest.classOutput(kind), outputs);
            outputOf(() -> manifest.testClassOutput(kind), testOutputs);
        }
        outputs.removeAll(testOutputs);
        return outputs;
    }

    private static void outputOf(Supplier<Path> output, Set<Path> outputs) {
        try {
            Path path = output.get();
            if (path != null) {
                outputs.add(path);
            }
        } catch (IllegalStateException _) {
            // the manifest declares no output for the language
        }
    }

    /**
     * {@link #forgetProcessorState(Path, String...)} as the development runtime takes the outputs over, under its
     * lock of them.
     *
     * @param pyronautDir The {@code __pyronaut__} directory
     * @param passes The passes
     */
    static void forgetProcessorStateUnchecked(Path pyronautDir, String... passes) {
        try {
            forgetProcessorState(pyronautDir, passes);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot take the processed outputs over from pyronaut process", e);
        }
    }

    /**
     * Deletes a directory and what it holds, if it exists.
     *
     * @param directory The directory
     * @throws IOException if a file cannot be deleted
     */
    static void deleteRecursively(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        }
    }

    /**
     * A compiler that forgets the processor's state before each compilation into the processed classes.
     *
     * @param delegate The compiler
     * @param processedOutputs The outputs {@code pyronaut process} writes, absolute and normalized
     * @param forget What forgets it
     */
    private record ForgettingProcessorState(SourceCompiler delegate, Set<Path> processedOutputs,
                                            Runnable forget) implements SourceCompiler {

        @Override
        public Set<SourceKind> kinds() {
            return delegate.kinds();
        }

        @Override
        public Set<SourceKind> jointKinds() {
            return delegate.jointKinds();
        }

        @Override
        public boolean isAvailable() {
            return delegate.isAvailable();
        }

        @Override
        public CompilationResult compile(CompilationRequest request) {
            if (processedOutputs.contains(request.classOutput().toAbsolutePath().normalize())) {
                forget.run();
            }
            return delegate.compile(request);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
