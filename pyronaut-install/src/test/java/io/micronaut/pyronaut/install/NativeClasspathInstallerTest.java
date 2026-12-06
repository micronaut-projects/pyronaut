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
package io.micronaut.pyronaut.install;

import io.micronaut.pyronaut.resolve.DependencyProgressListener;
import io.micronaut.pyronaut.resolve.MavenClasspathResolver;
import io.micronaut.pyronaut.resolve.ProxyConfigurationLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class NativeClasspathInstallerTest {
    @Test
    void resolvesTimestampedSnapshotDescriptorsToNormalizedLocalArtifacts(@TempDir Path tempDir) throws Exception {
        Path repository = tempDir.resolve("repository");
        Path published = writeArtifact(repository, "com.example", "library", "1.0-SNAPSHOT", "jar", "tests", "snapshot");
        String snapshotFileName = "library-1.0-20261029.120000-1-tests.jar";
        Files.move(published, published.resolveSibling(snapshotFileName));
        Files.writeString(published.resolveSibling("maven-metadata.xml"), """
            <metadata>
              <groupId>com.example</groupId><artifactId>library</artifactId><version>1.0-SNAPSHOT</version>
              <versioning>
                <snapshot><timestamp>20261029.120000</timestamp><buildNumber>1</buildNumber></snapshot>
                <lastUpdated>20261029120000</lastUpdated>
                <snapshotVersions><snapshotVersion>
                  <extension>jar</extension><classifier>tests</classifier>
                  <value>1.0-20261029.120000-1</value><updated>20261029120000</updated>
                </snapshotVersion></snapshotVersions>
              </versioning>
            </metadata>
            """);
        Path descriptors = Files.createDirectories(tempDir.resolve("descriptors"));
        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            Files.writeString(descriptors.resolve(image + ".tsv"), descriptor(
                "com.example", "library", "1.0-SNAPSHOT", "jar", "tests", snapshotFileName
            ) + "\n");
        }

        Path localRepository = tempDir.resolve("local");
        new NativeClasspathInstaller(new MavenClasspathResolver()).install(
            ToolClasspathInstaller.defaultModel(List.of(repository.toUri().toString())),
            descriptors, localRepository, false, false, null
        );

        Path artifact = localRepository.resolve("com/example/library/1.0-SNAPSHOT/library-1.0-SNAPSHOT-tests.jar");
        assertEquals("snapshot", Files.readString(artifact));
        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            assertEquals(List.of(artifact.toAbsolutePath().normalize().toString()),
                Files.readAllLines(descriptors.resolve("resolved").resolve(image + ".txt")));
        }
    }

    @Test
    void usesTheWheelBundledCoreInsteadOfTheRepositorySnapshot(@TempDir Path tempDir) throws Exception {
        // The repository serves another build of the core snapshot the wheel bundles for its tools.
        Path repository = tempDir.resolve("repository");
        writeArtifact(repository, "io.micronaut", "micronaut-inject", "5.3.0-SNAPSHOT", "jar", "", "repository build");
        Path library = writeArtifact(repository, "com.example", "library", "1.0", "jar", "", "library");
        Path tools = tempDir.resolve("tools");
        Files.createDirectories(tools.resolve("pyronaut-run/bin"));
        Files.writeString(tools.resolve("tool-runtime.properties"), "sdk.version=1.0\n");
        Files.writeString(tools.resolve("pyronaut-run/bin/pyronaut-tool-classpath.tsv"),
            "bundled\tmicronaut-inject-5.3.0-SNAPSHOT.jar\n");
        Path wheelCore = Files.createDirectories(tools.resolve("shared/lib")).resolve("micronaut-inject-5.3.0-SNAPSHOT.jar");
        Files.writeString(wheelCore, "wheel build");
        Path descriptors = Files.createDirectories(tempDir.resolve("descriptors"));
        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            Files.write(descriptors.resolve(image + ".tsv"), List.of(
                descriptor("io.micronaut", "micronaut-inject", "5.3.0-SNAPSHOT", "jar", "", "micronaut-inject-5.3.0-SNAPSHOT.jar"),
                descriptor("com.example", "library", "1.0", "jar", "", "library-1.0.jar")
            ));
        }

        Path localRepository = tempDir.resolve("local");
        new NativeClasspathInstaller(new MavenClasspathResolver(), ToolClasspathInstaller.packagedBundledArtifacts(tools)).install(
            ToolClasspathInstaller.defaultModel(List.of(repository.toUri().toString())),
            descriptors, localRepository, false, false, null
        );

        Path resolvedLibrary = localRepository.resolve("com/example/library/1.0/library-1.0.jar");
        assertEquals(Files.readString(library), Files.readString(resolvedLibrary));
        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            List<String> classpath = Files.readAllLines(descriptors.resolve("resolved").resolve(image + ".txt"));
            assertEquals(List.of(wheelCore.toAbsolutePath().normalize().toString(),
                resolvedLibrary.toAbsolutePath().normalize().toString()), classpath);
            assertEquals(-1L, Files.mismatch(wheelCore, Path.of(classpath.get(0))));
        }
        assertTrue(Files.notExists(localRepository.resolve("io/micronaut/micronaut-inject")));
    }

    @Test
    void rejectsAMissingBundledArtifact(@TempDir Path tempDir) throws Exception {
        Path descriptors = Files.createDirectories(tempDir.resolve("descriptors"));
        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            Files.writeString(descriptors.resolve(image + ".tsv"), descriptor(
                "io.micronaut", "micronaut-inject", "5.3.0-SNAPSHOT", "jar", "", "micronaut-inject-5.3.0-SNAPSHOT.jar"
            ) + "\n");
        }
        Path missing = tempDir.resolve("tools/shared/lib/micronaut-inject-5.3.0-SNAPSHOT.jar");

        IOException failure = assertThrows(IOException.class, () -> new NativeClasspathInstaller(
            new MavenClasspathResolver(), Map.of("micronaut-inject-5.3.0-SNAPSHOT.jar", missing)
        ).install(ToolClasspathInstaller.defaultModel(List.of()), descriptors, tempDir.resolve("local"), true, false, null));
        assertTrue(failure.getMessage().contains("Missing bundled native launcher artifact"), failure.getMessage());
    }

    @Test
    void rejectsUnrelatedSnapshotFilenamesAndUnsafeClassifiers(@TempDir Path tempDir) throws Exception {
        Path descriptors = Files.createDirectories(tempDir.resolve("descriptors"));
        for (String[] entry : List.of(
            new String[]{"1.0", "", "library-1.0-20261029.120000-1.jar"},
            new String[]{"1.0-SNAPSHOT", "", "other-1.0-20261029.120000-1.jar"},
            new String[]{"1.0-SNAPSHOT", "", "library-2.0-20261029.120000-1.jar"},
            new String[]{"1.0-SNAPSHOT", "tests", "library-1.0-20261029.120000-1.jar"},
            new String[]{"1.0-SNAPSHOT", "", "../library-1.0-20261029.120000-1.jar"},
            new String[]{"1.0-SNAPSHOT", "..\\tests", "library-1.0-SNAPSHOT-..\\tests.jar"}
        )) {
            for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
                Files.writeString(descriptors.resolve(image + ".tsv"),
                    descriptor("com.example", "library", entry[0], "jar", entry[1], entry[2]) + "\n");
            }
            assertThrows(IOException.class, () -> new NativeClasspathInstaller(new MavenClasspathResolver()).install(
                ToolClasspathInstaller.defaultModel(List.of()), descriptors, tempDir.resolve("repository"), true, false, null
            ));
        }
        assertTrue(Files.notExists(descriptors.resolve("resolved")));
    }

    @Test
    void resolvesAllNativeDescriptorsAndPreservesOrder(@TempDir Path tempDir) throws Exception {
        Path repository = tempDir.resolve("repository");
        Path first = writeArtifact(repository, "com.example", "first", "1.0", "jar", "", "first");
        Path second = writeArtifact(repository, "com.example", "second", "2.0", "jar", "tests", "second");
        Path descriptors = tempDir.resolve("descriptors");
        Files.createDirectories(descriptors);
        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            Files.write(descriptors.resolve(image + ".tsv"), List.of(
                descriptor("com.example", "second", "2.0", "jar", "tests", second.getFileName().toString()),
                descriptor("com.example", "first", "1.0", "jar", "", first.getFileName().toString()),
                descriptor("com.example", "first", "1.0", "jar", "", first.getFileName().toString())
            ));
        }

        List<String> progressEvents = new ArrayList<>();
        DependencyProgressListener progressListener = new DependencyProgressListener() {
            @Override public void artifactPlanned(String name) { progressEvents.add("planned:" + name); }
            @Override public void reset() { progressEvents.add("reset"); }
            @Override public void begin() { progressEvents.add("begin"); }
            @Override public void artifactStarted(String name) { progressEvents.add("started:" + name); }
            @Override public void artifactTransferFinished(String name) { progressEvents.add("transferred:" + name); }
            @Override public void artifactCompleted(String name) { progressEvents.add("completed:" + name); }
            @Override public void artifactFailed(String name) { progressEvents.add("failed:" + name); }
        };

        new NativeClasspathInstaller(new MavenClasspathResolver()).install(
            ToolClasspathInstaller.defaultModel(List.of()),
            descriptors,
            repository,
            true,
            false,
            progressListener
        );

        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            assertEquals(
                List.of(second.toAbsolutePath().normalize().toString(), first.toAbsolutePath().normalize().toString(),
                    first.toAbsolutePath().normalize().toString()),
                Files.readAllLines(descriptors.resolve("resolved").resolve(image + ".txt"))
            );
        }
        assertTrue(progressEvents.contains("reset"));
        assertTrue(progressEvents.contains("begin"));
        assertTrue(progressEvents.stream().anyMatch(event -> event.startsWith("planned:com.example:second:jar:tests:2.0")));
    }

    @Test
    void rejectsHostPathsAndDoesNotPublishOutputs(@TempDir Path tempDir) throws Exception {
        Path descriptors = tempDir.resolve("descriptors");
        Files.createDirectories(descriptors);
        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            Files.writeString(descriptors.resolve(image + ".tsv"), "/Users/builder/.gradle/cache/example.jar\n");
        }

        assertThrows(Exception.class, () -> new NativeClasspathInstaller(new MavenClasspathResolver()).install(
            ToolClasspathInstaller.defaultModel(List.of()),
            descriptors,
            tempDir.resolve("repository"),
            true,
            false,
            null
        ));
        assertTrue(Files.notExists(descriptors.resolve("resolved")));
    }

    @Test
    void nativeResolutionUsesPyronautProxySettingsAndPreservesExistingOutputsOnFailure(@TempDir Path tempDir) throws Exception {
        Path descriptors = tempDir.resolve("descriptors");
        Files.createDirectories(descriptors);
        for (String image : NativeClasspathInstaller.IMAGE_NAMES) {
            Files.writeString(descriptors.resolve(image + ".tsv"),
                descriptor("com.example", "missing", "1.0", "jar", "", "missing-1.0.jar") + "\n");
        }
        Path resolved = descriptors.resolve(NativeClasspathInstaller.RESOLVED_DIRECTORY);
        Files.createDirectories(resolved);
        Path existing = resolved.resolve("pyronaut-dev.txt");
        Files.writeString(existing, "existing\n");
        Path pyronautSettings = tempDir.resolve("settings.toml");
        Files.writeString(pyronautSettings, "[proxy]\nhost=\"pyronaut-proxy\"\nport=8080\n");
        MavenClasspathResolver resolver = new MavenClasspathResolver(new ProxyConfigurationLoader(
            Map.of(), pyronautSettings, tempDir.resolve("missing-maven-settings.xml")
        ));

        Exception failure = assertThrows(Exception.class, () -> new NativeClasspathInstaller(resolver).install(
            ToolClasspathInstaller.defaultModel(),
            descriptors,
            tempDir.resolve("repository"),
            true,
            false,
            null
        ));

        assertTrue(failure.getMessage().contains("proxy ~/.pyronaut/settings.toml -> http://pyronaut-proxy:8080"));
        assertEquals(List.of("existing"), Files.readAllLines(existing));
    }

    private static String descriptor(String group,
                                     String artifact,
                                     String version,
                                     String extension,
                                     String classifier,
                                     String fileName) {
        return String.join("\t", "maven", group, artifact, version, extension, classifier, fileName);
    }

    private static Path writeArtifact(Path repository,
                                      String group,
                                      String artifact,
                                      String version,
                                      String extension,
                                      String classifier,
                                      String contents) throws Exception {
        Path directory = repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version);
        Files.createDirectories(directory);
        String classifierSuffix = classifier.isEmpty() ? "" : "-" + classifier;
        Path file = directory.resolve(artifact + "-" + version + classifierSuffix + "." + extension);
        Files.writeString(file, contents);
        return file;
    }
}
