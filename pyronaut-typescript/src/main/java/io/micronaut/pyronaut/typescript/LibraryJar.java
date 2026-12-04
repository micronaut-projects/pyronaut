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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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
 * <p>The entries are written in the order of their names and with one time, so that the same classes give the same
 * jar, byte for byte. A directory has an entry of its own, before its files: the definitions of the beans of a
 * library are found by asking the class path for the directory they are listed in, which a jar answers only for a
 * directory it has an entry of.</p>
 */
final class LibraryJar {

    private static final FileTime WRITTEN = FileTime.fromMillis(315_532_800_000L);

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
        Files.createDirectories(jar.getParent());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_TITLE, name);
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, version);
        Path staged = Files.createTempFile(jar.getParent(), jar.getFileName().toString(), ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(staged); JarOutputStream written = new JarOutputStream(out)) {
                directory("META-INF/", written);
                JarEntry described = new JarEntry("META-INF/MANIFEST.MF");
                described.setLastModifiedTime(WRITTEN);
                written.putNextEntry(described);
                manifest.write(written);
                written.closeEntry();
                Set<String> names = new LinkedHashSet<>(List.of("META-INF/", "META-INF/MANIFEST.MF"));
                for (Path root : roots) {
                    if (!Files.isDirectory(root)) {
                        continue;
                    }
                    List<Path> files;
                    try (Stream<Path> walked = Files.walk(root)) {
                        files = walked.filter(Files::isRegularFile).sorted().toList();
                    }
                    for (Path file : files) {
                        String entry = root.relativize(file).toString().replace('\\', '/');
                        for (int slash = entry.indexOf('/'); slash >= 0; slash = entry.indexOf('/', slash + 1)) {
                            String parent = entry.substring(0, slash + 1);
                            if (names.add(parent)) {
                                directory(parent, written);
                            }
                        }
                        if (names.add(entry)) {
                            JarEntry added = new JarEntry(entry);
                            added.setLastModifiedTime(WRITTEN);
                            written.putNextEntry(added);
                            Files.copy(file, written);
                            written.closeEntry();
                        }
                    }
                }
            }
            Files.move(staged, jar, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static void directory(String name, JarOutputStream written) throws IOException {
        JarEntry entry = new JarEntry(name);
        entry.setLastModifiedTime(WRITTEN);
        written.putNextEntry(entry);
        written.closeEntry();
    }
}
