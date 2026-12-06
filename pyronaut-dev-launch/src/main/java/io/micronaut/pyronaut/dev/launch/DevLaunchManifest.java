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
package io.micronaut.pyronaut.dev.launch;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Writes what the development runtime of {@code micronaut-dev} is told of a project: its manifest, a properties file
 * with every key below {@code micronaut.dev.}, and beside it the argument files that hold its class paths and
 * compiler options, a line for each entry.
 *
 * <p>The launcher of each guest language writes one for development mode and one for test mode. What differs
 * between languages is the names: the language of the sources, the main class, the test runner. The shape is the
 * same, and so are the directory the runtime keeps its generations in and the marker of a relaunch, which are
 * beside the manifest.</p>
 */
public final class DevLaunchManifest {

    private static final String PREFIX = "micronaut.dev.";
    private static final String TEST = "test.";

    private final Path directory;
    private final Properties properties = new Properties();
    private final Map<String, List<String>> argumentFiles = new LinkedHashMap<>();

    private DevLaunchManifest(Path directory, Path projectDirectory) {
        this.directory = directory;
        set("project-dir", projectDirectory.toString());
        // beside the manifest and not below build/, which is the directory of a build tool
        set("generations", directory.resolve("generations").toString());
    }

    /**
     * @param directory        where the manifest, its argument files and the state of the runtime are kept
     * @param projectDirectory the directory of the project
     * @return a manifest to fill in
     */
    public static DevLaunchManifest in(Path directory, Path projectDirectory) {
        return new DevLaunchManifest(directory.toAbsolutePath().normalize(), projectDirectory.toAbsolutePath().normalize());
    }

    /**
     * Sets an entry.
     *
     * @param key   the key, without {@code micronaut.dev.}
     * @param value its value
     * @return this manifest
     */
    public DevLaunchManifest set(String key, String value) {
        properties.setProperty(PREFIX + key, value);
        return this;
    }

    /**
     * Switches to test mode.
     *
     * @return this manifest
     */
    public DevLaunchManifest testMode() {
        return set("mode", "test");
    }

    /**
     * Keeps lines in an argument file beside the manifest.
     *
     * @param fileName the name of the file
     * @param lines    its lines
     * @return what an entry names the file by
     */
    public String argumentFile(String fileName, List<String> lines) {
        validateFileName(fileName);
        for (String line : lines) {
            if (line == null || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0 || line.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Argument file line contains disallowed control characters");
            }
        }
        argumentFiles.put(fileName, List.copyOf(lines));
        return "@" + fileName;
    }

    /**
     * Sets an entry that is a class path, kept in an argument file.
     *
     * @param key      the key, as {@code compile-classpath}, {@code processor-path} or {@code test.compile-classpath}
     * @param fileName the name of the argument file
     * @param entries  the entries
     * @return this manifest
     */
    public DevLaunchManifest classpath(String key, String fileName, List<Path> entries) {
        return set(key, argumentFile(fileName, entries.stream().map(Path::toString).toList()));
    }

    /**
     * Names the directories that are loaded again with each generation.
     *
     * @param directories the class outputs, and the resources that are no configuration
     * @return this manifest
     */
    public DevLaunchManifest reloadable(List<Path> directories) {
        return classpath("reloadable", "reloadable.argfile", directories);
    }

    /**
     * Names the sources of a language of the application, where the directory is there.
     *
     * @param language  the language, as the runtime names it: {@code java}, {@code python}, {@code typescript}
     * @param directory the directory of the sources
     * @param output    the class output they compile into
     * @param options   the options of the compiler, or what names their argument file; null for none
     * @return this manifest
     */
    public DevLaunchManifest sources(String language, Path directory, Path output, String options) {
        return sources("", language, directory, output, options);
    }

    /**
     * Names the sources of a language of the tests, where the directory is there.
     *
     * @param language  the language
     * @param directory the directory of the test sources
     * @param output    the class output they compile into
     * @param options   the options of the compiler, or what names their argument file; null for none
     * @return this manifest
     */
    public DevLaunchManifest testSources(String language, Path directory, Path output, String options) {
        return sources(TEST, language, directory, output, options);
    }

    private DevLaunchManifest sources(String scope, String language, Path directory, Path output, String options) {
        if (Files.isDirectory(directory)) {
            String key = scope + "sources." + language;
            classpath(key, key.replace('.', '-') + ".argfile", List.of(directory));
            set(scope + "compile." + language + ".output", output.toString());
            if (options != null) {
                set(scope + "compile." + language + ".options", options);
            }
        }
        return this;
    }

    /**
     * Names directories under a key, those that are there; without any, the entry is left out.
     *
     * @param key         the key, as {@code resources.config} or {@code test.resources.config}
     * @param directories the directories
     * @return this manifest
     */
    public DevLaunchManifest roots(String key, List<Path> directories) {
        List<Path> existing = new ArrayList<>();
        for (Path root : directories) {
            if (Files.isDirectory(root)) {
                existing.add(root);
            }
        }
        if (!existing.isEmpty()) {
            classpath(key, key.replace('.', '-') + ".argfile", existing);
        }
        return this;
    }

    /**
     * Writes the manifest and its argument files, and clears the marker of a relaunch: the process that reads the
     * manifest starts anew.
     *
     * @param fileName the name of the manifest, as {@code dev.properties}
     * @param comment  what the file says of who wrote it
     * @return the manifest file
     * @throws IOException if a file cannot be written
     */
    public Path write(String fileName, String comment) throws IOException {
        validateFileName(fileName);
        Files.createDirectories(directory);
        for (Map.Entry<String, List<String>> file : argumentFiles.entrySet()) {
            Path target = resolveSafe(file.getKey());
            Path temp = Files.createTempFile(directory, "." + file.getKey() + ".", ".tmp");
            try {
                Files.write(temp, file.getValue(), StandardCharsets.UTF_8);
                moveReplacing(temp, target);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        RelaunchMarker.clear(directory);
        Path manifest = resolveSafe(fileName);
        Path tempManifest = Files.createTempFile(directory, "." + fileName + ".", ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(tempManifest)) {
                properties.store(out, comment);
            }
            moveReplacing(tempManifest, manifest);
        } finally {
            Files.deleteIfExists(tempManifest);
        }
        return manifest;
    }

    private void validateFileName(String fileName) {
        if (fileName == null || fileName.isBlank()
            || fileName.contains("/") || fileName.contains("\\")
            || fileName.contains("..") || fileName.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid manifest file name: " + fileName);
        }
        resolveSafe(fileName);
    }

    private Path resolveSafe(String fileName) {
        Path resolved = directory.resolve(fileName).normalize();
        if (!directory.equals(resolved.getParent())) {
            throw new IllegalArgumentException("File name escapes manifest directory: " + fileName);
        }
        return resolved;
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * @return the directory of the manifest
     */
    public Path directory() {
        return directory;
    }
}
