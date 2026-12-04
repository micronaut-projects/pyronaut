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

import io.micronaut.pyronaut.config.model.NativeProvidedJarResolver;
import io.micronaut.pyronaut.config.model.PyronautHome;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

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

    private DevReloadFiles() {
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
}
