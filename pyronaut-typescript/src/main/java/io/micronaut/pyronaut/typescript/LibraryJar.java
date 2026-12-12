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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

/**
 * Writes the jar of a library: the classes of the project and its resources, and nothing of what it depends on. An
 * application that depends on the library has the jar on its class path, and resolves the artifacts the library
 * names with its own.
 *
 * <p>The entries are written in deterministic global UTF-8 path order and with a fixed timestamp, so identical inputs
 * produce byte-for-byte identical jars. Directory entries precede files, and {@code META-INF/services/*} files across
 * multiple roots are merged rather than overwriting each other.</p>
 */
final class LibraryJar {

    private static final FileTime WRITTEN = FileTime.fromMillis(315_532_800_000L);
    private static final String SERVICES_PREFIX = "META-INF/services/";
    private static final String MANIFEST = "META-INF/MANIFEST.MF";

    private LibraryJar() {
    }

    /**
     * @param jar     the jar to write
     * @param roots   the directories whose files it has, a file of an earlier one before the same of a later one
     * @param name    the name of the library
     * @param version its version
     * @throws IOException if a file cannot be read or the jar cannot be written
     */
    static void write(Path jar, List<Path> roots, String name, String version) throws IOException {
        String safeName = requireManifestValue(name, "Implementation-Title");
        String safeVersion = requireManifestValue(version, "Implementation-Version");
        Files.createDirectories(jar.getParent());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_TITLE, safeName);
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, safeVersion);

        Map<String, byte[]> entries = entries(roots);
        Path staged = Files.createTempFile(jar.getParent(), jar.getFileName().toString(), ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(staged); JarOutputStream written = new JarOutputStream(out)) {
                Set<String> directories = new LinkedHashSet<>();
                ensureParentDirectories(MANIFEST, directories, written);
                JarEntry described = new JarEntry(MANIFEST);
                described.setLastModifiedTime(WRITTEN);
                written.putNextEntry(described);
                manifest.write(written);
                written.closeEntry();

                for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                    ensureParentDirectories(entry.getKey(), directories, written);
                    JarEntry added = new JarEntry(entry.getKey());
                    added.setLastModifiedTime(WRITTEN);
                    written.putNextEntry(added);
                    written.write(entry.getValue());
                    written.closeEntry();
                }
            }
            Files.move(staged, jar, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    // The entries of the jar by their path, in order: a file of an earlier root before the same of a later one, and
    // the providers of a service of every root in one file
    private static Map<String, byte[]> entries(List<Path> roots) throws IOException {
        Map<String, byte[]> entries = new TreeMap<>();
        Map<String, Set<String>> services = new TreeMap<>();
        for (Path rawRoot : roots) {
            Path root = rawRoot.toAbsolutePath().normalize();
            if (Files.isDirectory(root)) {
                addRoot(root, entries, services);
            }
        }
        services.forEach((servicePath, providers) -> {
            String joined = String.join("\n", providers) + (providers.isEmpty() ? "" : "\n");
            entries.put(servicePath, joined.getBytes(StandardCharsets.UTF_8));
        });
        return entries;
    }

    private static void addRoot(Path root, Map<String, byte[]> entries, Map<String, Set<String>> services) throws IOException {
        List<Path> files;
        try (Stream<Path> walked = Files.walk(root)) {
            files = walked.filter(Files::isRegularFile).sorted().toList();
        }
        for (Path file : files) {
            String entry = normalizeEntryPath(root.relativize(file).toString());
            if (entry.startsWith(SERVICES_PREFIX) && entry.length() > SERVICES_PREFIX.length()) {
                addProviders(file, services.computeIfAbsent(entry, ignored -> new LinkedHashSet<>()));
            } else if (!entry.isEmpty() && !MANIFEST.equals(entry)) {
                entries.putIfAbsent(entry, Files.readAllBytes(file));
            }
        }
    }

    // The providers a file of META-INF/services names: a line each, but for empty lines and comments
    private static void addProviders(Path file, Set<String> providers) throws IOException {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                providers.add(trimmed);
            }
        }
    }

    private static String normalizeEntryPath(String raw) {
        String normalized = Path.of(raw).normalize().toString().replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.equals("..") || normalized.startsWith("../") || normalized.contains("/../")) {
            throw new IllegalArgumentException("Invalid JAR entry path: " + raw);
        }
        return normalized;
    }

    private static String requireManifestValue(String value, String header) {
        if (value == null) {
            return "";
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                throw new IllegalArgumentException("Invalid control character in JAR manifest " + header);
            }
        }
        return value;
    }

    private static void ensureParentDirectories(String entry, Set<String> directories, JarOutputStream written) throws IOException {
        for (int slash = entry.indexOf('/'); slash >= 0; slash = entry.indexOf('/', slash + 1)) {
            String parent = entry.substring(0, slash + 1);
            if (directories.add(parent)) {
                directory(parent, written);
            }
        }
    }

    private static void directory(String name, JarOutputStream written) throws IOException {
        JarEntry entry = new JarEntry(name);
        entry.setLastModifiedTime(WRITTEN);
        // a directory has no content to write
        written.putNextEntry(entry); // NOSONAR
        written.closeEntry(); // NOSONAR
    }
}
