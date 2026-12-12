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
package io.micronaut.pyronaut.nativemetadata;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReachabilityMetadataTest {

    @TempDir
    Path directory;

    @Test
    void theRepositoryIsAnArtifactWithAClassifier() {
        assertEquals("org.graalvm.buildtools:graalvm-reachability-metadata:zip:repository:1.1.14", ReachabilityMetadata.coordinates("1.1.14"));
    }

    @Test
    void theMetadataOfTheLibrariesOfAnApplicationIsSelectedByTheirVersions() throws IOException {
        Path extracted = extracted();

        ReachabilityMetadata.Selection selection = ReachabilityMetadata.select(extracted,
            List.of("ch.qos.logback:logback-classic:1.5.37", "io.netty:netty-common:4.2.20.Final", "io.netty:netty-buffer:4.2.20.Final", "org.example:unknown:1.0"));

        Path repository = extracted.resolve("repository").toAbsolutePath().normalize();
        List<String> directories = selection.directories().stream().map(path -> repository.relativize(path).toString().replace('\\', '/')).sorted().toList();
        // a version that was tested has its metadata, one that was not has the latest, and a release of Netty 4.2
        // has what was written for the line and not what is latest, which is of Netty 5
        assertEquals(List.of("ch.qos.logback/logback-classic/1.5.7", "io.netty/netty-buffer/4.1.80.Final", "io.netty/netty-common/4.1.115.Final"), directories);
        assertEquals(Set.of("ch.qos.logback:logback-classic", "io.netty:netty-common", "io.netty:netty-buffer"), selection.modules());
        // the entries of Netty say that they replace what the jars of Netty bring, and that of Logback does not
        assertEquals(Set.of("io.netty:netty-common", "io.netty:netty-buffer"), selection.replaced());
        // an entry that only says so has no directory, and native-image is not given one that is not there
        List<String> configuration = selection.configuration(List.of());
        assertEquals(1, configuration.size());
        assertTrue(configuration.getFirst().startsWith("-H:ConfigurationFileDirectories="), configuration.toString());
        assertEquals(1, configuration.getFirst().chars().filter(character -> character == ',').count());
        assertFalse(configuration.getFirst().contains("netty-buffer"), configuration.toString());
        // what the application has of its own is named first, and is all there is where the repository is off
        assertTrue(selection.configuration(List.of(Path.of("/app/native"))).getFirst().startsWith("-H:ConfigurationFileDirectories=/app/native,"));
        assertEquals(List.of("-H:ConfigurationFileDirectories=/app/native"), ReachabilityMetadata.Selection.NONE.configuration(List.of(Path.of("/app/native"))));
        assertEquals(List.of(), ReachabilityMetadata.Selection.NONE.configuration(List.of()));
    }

    @Test
    void theConfigurationAJarBringsIsLeftOutWhereTheRepositoryHasTheMetadataOfItsModule() throws IOException {
        Path netty = jar("netty-common-4.2.20.Final.jar", "META-INF/native-image/io.netty/netty-common/native-image.properties");
        Path buffer = jar("netty-buffer-4.2.20.Final.jar", "io/netty/buffer/ByteBuf.class");
        Path inject = jar("micronaut-inject-5.3.0.jar", "META-INF/native-image/io.micronaut/micronaut-inject/native-image.properties");
        Path classes = Files.createDirectories(directory.resolve("classes"));
        Map<Path, String> modules = new LinkedHashMap<>();
        modules.put(netty, "io.netty:netty-common");
        modules.put(buffer, "io.netty:netty-buffer");
        modules.put(inject, "io.micronaut:micronaut-inject");
        ReachabilityMetadata.Selection selection = new ReachabilityMetadata.Selection(List.of(),
            Set.of("io.netty:netty-common", "io.netty:netty-buffer", "io.micronaut:micronaut-inject"), Set.of("io.netty:netty-common", "io.netty:netty-buffer"));

        // the jar of Netty that asks for Netty to be initialized as the image is built: not one that has no
        // configuration, not the classes of the project, and not a jar of Micronaut, whose configuration the
        // repository adds to and does not replace
        List<String> netties = List.of("--exclude-config", ".*\\Qnetty-common-4.2.20.Final.jar\\E.*", "^/META-INF/native-image/.*");
        assertEquals(netties, selection.exclusions(List.of(classes, netty, buffer, inject), modules::get));
        assertEquals(List.of(), ReachabilityMetadata.Selection.NONE.exclusions(List.of(netty), modules::get));
        // what the native build of Pyronaut leaves out: the configuration of every library that was selected
        List<String> every = new java.util.ArrayList<>(netties);
        every.addAll(List.of("--exclude-config", ".*\\Qmicronaut-inject-5.3.0.jar\\E.*", "^/META-INF/native-image/.*"));
        assertEquals(every, ReachabilityMetadata.exclusions(selection.modules(), List.of(classes, netty, buffer, inject), modules::get));
    }

    @Test
    void anArchiveIsExtractedWholeAndNothingOfItOutsideItsDirectory() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("schemas/"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("index.json"));
            zip.write("[]".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("../outside.json"));
            zip.write("[]".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Path extracted = directory.resolve("kept").resolve("metadata");
        Files.createDirectories(extracted);
        Files.writeString(extracted.resolve("stale.json"), "[]");

        ReachabilityMetadata.extract(new ByteArrayInputStream(bytes.toByteArray()), extracted);

        assertTrue(Files.isRegularFile(extracted.resolve("index.json")));
        assertFalse(Files.exists(extracted.resolve("stale.json")));
        assertFalse(Files.exists(directory.resolve("kept").resolve("outside.json")));
        assertEquals(extracted, ReachabilityMetadata.repositoryRoot(extracted));
    }

    @Test
    void theResourcesOfAnApplicationAreIncludedByTheirNames() {
        String configuration = NativeResources.configuration(List.of("application.json", "public/a \"b\".txt"));
        // a name is a pattern that matches itself, and is written as JSON
        assertTrue(configuration.contains("\"pattern\": \"\\\\Qapplication.json\\\\E\""), configuration);
        assertTrue(configuration.contains("\\\\Qpublic/a \\\"b\\\".txt\\\\E"), configuration);
        assertTrue(NativeResources.configuration(List.of()).contains("\"includes\": [\n    ]"));
        // a name with backslashes for separators matches by the whole of its path with forward slashes: the \E of b\Ec.txt
        // is a separator and a name, not the end of the quoted pattern
        String separated = NativeResources.configuration(List.of("a\\b\\Ec.txt"));
        assertTrue(separated.contains("\"pattern\": \"\\\\Qa/b/Ec.txt\\\\E\"\n"), separated);
    }

    @Test
    void aNameWithControlCharactersIsWrittenAsJson() {
        String configuration = NativeResources.configuration(List.of("a\b\f\n\r\t\u0001.txt"));
        assertTrue(configuration.contains("a\\b\\f\\n\\r\\t\\u0001.txt"), configuration);
        assertTrue(NativeResources.configuration(List.of("one", "two")).contains("},\n      {"));
    }

    @Test
    void anEntryWhosePathLeadsOutOfTheDirectoryIsNotExtracted() {
        Path root = directory.resolve("root");
        assertEquals(root.resolve("schemas/a.json"), ReachabilityMetadata.target(root, "schemas\\a.json"));
        for (String name : List.of("", "/etc/passwd", "a/../../b", "..")) {
            assertNull(ReachabilityMetadata.target(root, name), name);
        }
    }

    @Test
    void aRepositoryIsFoundBelowTheDirectoryItWasExtractedTo() throws IOException {
        Path deep = Files.createDirectories(directory.resolve("deep/one/two/repository/schemas"));
        assertEquals(deep.getParent(), ReachabilityMetadata.repositoryRoot(directory.resolve("deep")));
        Path top = Files.createDirectories(directory.resolve("top/repository/schemas"));
        assertEquals(top.getParent(), ReachabilityMetadata.repositoryRoot(directory.resolve("top")));
        Path none = Files.createDirectories(directory.resolve("none/repository"));
        assertThrows(IllegalStateException.class, () -> ReachabilityMetadata.repositoryRoot(none.getParent()));
    }

    @Test
    void aReleaseOfNetty42HasTheMetadataOfTheLineWhereTheRepositoryHasIt() throws IOException {
        Path extracted = extracted();
        Path repository = extracted.resolve("repository").toAbsolutePath().normalize();
        // a release of another line, and a module that the line names no metadata for, have what is latest
        ReachabilityMetadata.Selection selection = ReachabilityMetadata.select(extracted, List.of("io.netty:netty-common:5.0.0.Alpha2", "io.netty:netty-buffer:4.2.20.Final"));
        assertEquals(List.of("io.netty/netty-buffer/4.1.80.Final", "io.netty/netty-common/5.0.0.Alpha2"),
            selection.directories().stream().map(path -> repository.relativize(path).toString().replace('\\', '/')).sorted().toList());
        // the metadata the line names and the repository does not have: what is latest
        deleteTree(repository.resolve("io.netty/netty-common/4.1.115.Final"));
        ReachabilityMetadata.Selection without = ReachabilityMetadata.select(extracted, List.of("io.netty:netty-common:4.2.20.Final"));
        assertEquals(List.of("io.netty/netty-common/5.0.0.Alpha2"),
            without.directories().stream().map(path -> repository.relativize(path).toString().replace('\\', '/')).toList());
    }

    @Test
    void anArchiveOfTooManyEntriesIsNotExtractedAndWhatWasThereStays() throws IOException {
        Path extracted = Files.createDirectories(directory.resolve("metadata"));
        Files.writeString(extracted.resolve("kept.json"), "[]");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            // entries that are not extracted count as well: none of them is written
            for (int i = 0; i <= 50_000; i++) {
                zip.putNextEntry(new ZipEntry("../" + i));
                zip.closeEntry();
            }
        }

        IOException failure = assertThrows(IOException.class, () -> ReachabilityMetadata.extract(new ByteArrayInputStream(bytes.toByteArray()), extracted));
        assertTrue(failure.getMessage().contains("maximum entry count of 50000"), failure.getMessage());
        assertTrue(Files.isRegularFile(extracted.resolve("kept.json")));
        try (var left = Files.list(directory)) {
            assertEquals(List.of(extracted), left.toList());
        }
    }

    @Test
    void aJarThatCannotBeReadHasNoConfigurationToLeaveOut() throws IOException {
        Path broken = Files.writeString(directory.resolve("broken.jar"), "not a jar");
        Path classes = Files.createDirectories(directory.resolve("classes.jar"));
        assertEquals(List.of(), ReachabilityMetadata.exclusions(Set.of("a:b"), List.of(broken, classes, directory.resolve("gone.jar")), entry -> "a:b"));
    }

    private static void deleteTree(Path root) throws IOException {
        try (var walked = Files.walk(root)) {
            for (Path path : walked.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    // a repository as an archive of it has it: below a directory, which is found by the schemas it has
    private Path extracted() throws IOException {
        Path repository = directory.resolve("extracted").resolve("repository");
        Path schemas = Files.createDirectories(repository.resolve("schemas"));
        // the schemas the library asks a repository for, by their major versions
        Files.writeString(schemas.resolve("library-and-framework-list-schema-v1.0.0.json"), "{}\n");
        Files.writeString(schemas.resolve("metadata-library-index-schema-v2.0.0.json"), "{}\n");
        Files.writeString(repository.resolve("index.json"), """
            [
              { "module": "ch.qos.logback:logback-classic", "directory": "ch.qos.logback/logback-classic" },
              { "module": "io.netty:netty-common", "directory": "io.netty/netty-common" },
              { "module": "io.netty:netty-buffer", "directory": "io.netty/netty-buffer" }
            ]
            """);
        module(repository, "ch.qos.logback", "logback-classic", """
            [
              { "latest": true, "module": "ch.qos.logback:logback-classic", "metadata-version": "1.6.2", "tested-versions": ["1.6.2"] },
              { "module": "ch.qos.logback:logback-classic", "metadata-version": "1.5.7", "tested-versions": ["1.5.7", "1.5.37"] }
            ]
            """, "1.6.2", "1.5.7");
        module(repository, "io.netty", "netty-common", """
            [
              { "latest": true, "module": "io.netty:netty-common", "metadata-version": "5.0.0.Alpha2", "tested-versions": ["5.0.0.Alpha2"] },
              { "override": true, "module": "io.netty:netty-common", "metadata-version": "4.1.115.Final", "tested-versions": ["4.1.115.Final"] }
            ]
            """, "5.0.0.Alpha2", "4.1.115.Final");
        module(repository, "io.netty", "netty-buffer", """
            [
              { "latest": true, "override": true, "module": "io.netty:netty-buffer", "metadata-version": "4.1.80.Final", "tested-versions": ["4.1.80.Final"] }
            ]
            """);
        return directory.resolve("extracted");
    }

    private static void module(Path repository, String group, String artifact, String index, String... versions) throws IOException {
        Path module = Files.createDirectories(repository.resolve(group).resolve(artifact));
        Files.writeString(module.resolve("index.json"), index);
        for (String version : versions) {
            Files.createDirectories(module.resolve(version));
            Files.writeString(module.resolve(version).resolve("reachability-metadata.json"), "{}");
        }
    }

    private Path jar(String name, String entry) throws IOException {
        Path jar = directory.resolve(name);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry(entry));
            out.write(new byte[0]);
            out.closeEntry();
        }
        return jar;
    }
}
