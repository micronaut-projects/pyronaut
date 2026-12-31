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

import org.graalvm.reachability.DirectoryConfiguration;
import org.graalvm.reachability.GraalVMReachabilityMetadataRepository;
import org.graalvm.reachability.internal.FileSystemRepository;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * The metadata that the <a href="https://github.com/oracle/graalvm-reachability-metadata">GraalVM reachability
 * metadata repository</a> has for the libraries of an application, and what {@code native-image} is told of it.
 *
 * <p>A native executable of a Micronaut application is not built from its class path alone. The build plugins of
 * GraalVM for Gradle and Maven add, for each library the repository knows, a directory of configuration, and for a
 * library whose own configuration the repository says it replaces they leave that configuration out. Netty is
 * one: its jars ask for all of Netty to be initialized as the image is built, which stores its loggers in the image
 * and fails the build where the logging library is initialized as the application runs. What builds an executable
 * without those plugins selects the same here, and leaves out what those plugins do: the configuration of each
 * library whose metadata replaces it, by module ({@link Selection#exclusions}) or, as the native build of Pyronaut
 * does, by the version of each jar an image has ({@link #overridingArtifacts}).</p>
 */
public final class ReachabilityMetadata {

    /** The group and the name of the artifact the repository is published as. */
    public static final String MODULE = "org.graalvm.buildtools:graalvm-reachability-metadata";
    private static final long MAX_EXTRACTED_BYTES = 256L * 1024 * 1024;
    private static final int MAX_EXTRACTED_ENTRIES = 50_000;
    private static final int COPY_BUFFER_SIZE = 8192;
    private static final String SCHEMAS = "schemas";

    // Metadata the repository tested against Netty 4.2.x, keyed by module. See pinnedVersion.
    private static final Map<String, String> NETTY_4_2_METADATA_VERSIONS = Map.of(
        "io.netty:netty-common", "4.1.115.Final",
        "io.netty:netty-transport", "4.1.115.Final",
        "io.netty:netty-transport-classes-epoll", "4.1.99.Final",
        "io.netty:netty-resolver-dns-classes-macos", "4.1.74.Final"
    );

    private ReachabilityMetadata() {
    }

    /**
     * @param version a version of the repository
     * @return the Maven coordinates of the archive of that version, as {@code group:artifact:extension:classifier:version}
     */
    public static String coordinates(String version) {
        return MODULE + ":zip:repository:" + version;
    }

    /**
     * Extracts the archive of a repository. The directory is there whole or not at all: the archive is extracted
     * beside it, and moved into its place.
     *
     * @param archive   the archive, as a stream
     * @param extracted the directory to extract it into, which is replaced
     * @throws IOException if the archive cannot be read or the directory cannot be written
     */
    public static void extract(InputStream archive, Path extracted) throws IOException {
        Path normalizedExtracted = extracted.toAbsolutePath().normalize();
        Path parentDir = normalizedExtracted.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }
        Path temporary = Files.createTempDirectory(
            parentDir != null ? parentDir : Path.of(".").toAbsolutePath().normalize(),
            normalizedExtracted.getFileName() + ".extracting-"
        );
        Path normalizedTemp = temporary.toAbsolutePath().normalize();
        try {
            extractEntries(archive, normalizedTemp);
            moveReplacing(normalizedTemp, normalizedExtracted);
        } finally {
            deleteRecursively(normalizedTemp);
        }
    }

    // Writes the entries of an archive into a directory, but for those whose path leads out of it
    private static void extractEntries(InputStream archive, Path directory) throws IOException {
        long totalBytes = 0;
        int totalEntries = 0;
        byte[] buffer = new byte[COPY_BUFFER_SIZE];
        try (ZipInputStream zip = new ZipInputStream(archive)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++totalEntries > MAX_EXTRACTED_ENTRIES) {
                    throw new IOException("Reachability metadata archive exceeds maximum entry count of " + MAX_EXTRACTED_ENTRIES);
                }
                Path target = target(directory, entry.getName());
                if (target == null) {
                    continue;
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Path targetParent = target.getParent();
                    if (targetParent != null) {
                        Files.createDirectories(targetParent);
                    }
                    totalBytes = copyBoundedEntry(zip, target, buffer, totalBytes);
                }
            }
        }
    }

    /**
     * @param directory the directory an archive is extracted into
     * @param name      the name of an entry of the archive
     * @return where the entry is extracted to, or null for an entry whose path is empty or leads out of the directory
     */
    static Path target(Path directory, String name) {
        String normalized = name.replace('\\', '/');
        if (normalized.isEmpty() || normalized.startsWith("/") || normalized.contains("../") || normalized.equals("..")) {
            return null;
        }
        Path target = directory.resolve(normalized).normalize();
        return target.startsWith(directory) ? target : null;
    }

    private static long copyBoundedEntry(ZipInputStream zip, Path target, byte[] buffer, long totalSoFar) throws IOException {
        long total = totalSoFar;
        try (var out = Files.newOutputStream(target)) {
            int read = zip.read(buffer);
            while (read >= 0) {
                total += read;
                if (total > MAX_EXTRACTED_BYTES) {
                    throw new IOException("Reachability metadata archive exceeds maximum uncompressed size of " + MAX_EXTRACTED_BYTES + " bytes");
                }
                out.write(buffer, 0, read);
                read = zip.read(buffer);
            }
        }
        return total;
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        Path backup = null;
        if (Files.exists(target)) {
            backup = Files.createTempDirectory(
                target.getParent(), target.getFileName() + ".backup-"
            );
            deleteRecursively(backup);
            Files.move(target, backup, StandardCopyOption.REPLACE_EXISTING);
        }
        boolean moved = false;
        try {
            try {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (backup != null) {
                if (moved) {
                    deleteRecursively(backup);
                } else if (!Files.exists(target)) {
                    Files.move(backup, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /**
     * @param extracted the directory an archive of the repository was extracted into
     * @return the directory of the repository in it: the one that has the schemas
     * @throws IOException if the directory cannot be read
     */
    public static Path repositoryRoot(Path extracted) throws IOException {
        if (Files.isDirectory(extracted.resolve(SCHEMAS))) {
            return extracted;
        }
        try (var children = Files.list(extracted)) {
            Path topLevel = children
                .filter(Files::isDirectory)
                .filter(path -> Files.isDirectory(path.resolve(SCHEMAS)))
                .findFirst()
                .orElse(null);
            if (topLevel != null) {
                return topLevel;
            }
        }
        try (var stream = Files.walk(extracted, 6)) {
            List<Path> candidates = stream
                .filter(Files::isDirectory)
                .filter(path -> Files.isDirectory(path.resolve(SCHEMAS)))
                .sorted(Comparator.comparingInt(Path::getNameCount))
                .toList();
            if (!candidates.isEmpty()) {
                return candidates.getFirst();
            }
        }
        throw new IllegalStateException("Reachability metadata repository is missing schemas directory: " + extracted);
    }

    /**
     * Selects the metadata of the libraries of an application. A version of a library the repository has not
     * tested has the metadata of the latest version it has.
     *
     * @param extracted the directory an archive of the repository was extracted into
     * @param artifacts the libraries, each as {@code group:artifact:version}
     * @return the directories of configuration, and the modules they are of
     * @throws IOException if the repository cannot be read
     */
    public static Selection select(Path extracted, Collection<String> artifacts) throws IOException {
        Path repositoryRoot = repositoryRoot(extracted);
        GraalVMReachabilityMetadataRepository repository = new FileSystemRepository(repositoryRoot);
        Set<DirectoryConfiguration> found = repository.findConfigurationsFor(query -> {
            artifacts.forEach(gav -> {
                String configVersion = configVersion(repository, repositoryRoot, gav);
                if (configVersion == null) {
                    query.forArtifacts(gav);
                } else {
                    query.forArtifact(artifact -> {
                        artifact.gav(gav);
                        artifact.forceConfigVersion(configVersion);
                    });
                }
            });
            query.useLatestConfigWhenVersionIsUntested();
        });
        Set<Path> selected = new LinkedHashSet<>();
        Set<String> modules = new LinkedHashSet<>();
        Set<String> replaced = new LinkedHashSet<>();
        for (DirectoryConfiguration configuration : found) {
            Path directory = configuration.getDirectory().toAbsolutePath().normalize();
            selected.add(directory);
            String module = module(repositoryRoot, directory);
            if (module != null && !module.isBlank()) {
                modules.add(module);
                if (configuration.isOverride()) {
                    replaced.add(module);
                }
            }
        }
        return new Selection(List.copyOf(selected), Set.copyOf(modules), Set.copyOf(replaced));
    }

    // The version of the metadata of a library the repository has tested no version of it with, or null
    private static String configVersion(GraalVMReachabilityMetadataRepository repository, Path repositoryRoot, String gav) {
        boolean hasTestedMatch = !repository.findConfigurationsFor(testedQuery -> testedQuery.forArtifacts(gav)).isEmpty();
        return hasTestedMatch ? null : pinnedVersion(repositoryRoot, gav);
    }

    /**
     * The artifacts of the class path of an image whose own version selects metadata that replaces the configuration
     * their jar has, as the build plugins of GraalVM decide it: an entry marked to override, and only one whose
     * directory {@code native-image} is given. A version of a module that the class path does not have selects
     * nothing, and metadata that adds to the configuration of a jar keeps it, as it keeps the options of the
     * Oracle JDBC driver.
     *
     * @param extracted the directory an archive of the repository was extracted into
     * @param selection what was selected for the libraries of the application
     * @param classpath the class path of the image
     * @param artifact  gives the artifact of an entry of the class path as {@code group:artifact:version}, or
     *                  {@code null} for one that is no artifact
     * @return the artifacts, each as {@code group:artifact:version}
     * @throws IOException if the repository cannot be read
     */
    public static Set<String> overridingArtifacts(Path extracted, Selection selection, List<Path> classpath,
                                                  Function<Path, String> artifact) throws IOException {
        Path repositoryRoot = repositoryRoot(extracted);
        GraalVMReachabilityMetadataRepository repository = new FileSystemRepository(repositoryRoot);
        Set<String> seen = new LinkedHashSet<>();
        Set<String> overriding = new LinkedHashSet<>();
        for (Path entry : classpath) {
            String gav = artifact.apply(entry);
            if (gav == null || !selection.modules().contains(gav.substring(0, gav.lastIndexOf(':'))) || !seen.add(gav)) {
                continue;
            }
            String configVersion = configVersion(repository, repositoryRoot, gav);
            Set<DirectoryConfiguration> found = repository.findConfigurationsFor(query -> {
                if (configVersion == null) {
                    query.forArtifacts(gav);
                } else {
                    query.forArtifact(forced -> {
                        forced.gav(gav);
                        forced.forceConfigVersion(configVersion);
                    });
                }
                query.useLatestConfigWhenVersionIsUntested();
            });
            if (found.stream().anyMatch(configuration -> configuration.isOverride()
                && selection.directories().contains(configuration.getDirectory().toAbsolutePath().normalize()))) {
                overriding.add(gav);
            }
        }
        return Set.copyOf(overriding);
    }

    /**
     * The options that leave out the configuration a jar has of its own, for each jar of a class path that is of
     * one of the modules, or artifacts, named.
     *
     * @param modules   the modules whose jars have their configuration left out, each as {@code group:artifact}, or
     *                  the artifacts, each as {@code group:artifact:version}
     * @param classpath the class path of the application
     * @param module    gives the module, or the artifact, of an entry of the class path as {@code modules} names
     *                  them, or {@code null} for one that is no artifact
     * @return the options of {@code native-image}
     */
    public static List<String> exclusions(Set<String> modules, List<Path> classpath, Function<Path, String> module) {
        List<String> options = new ArrayList<>();
        for (Path entry : classpath) {
            String named = module.apply(entry);
            if (named == null || !modules.contains(named) || !hasBundledConfiguration(entry)) {
                continue;
            }
            options.add("--exclude-config");
            options.add(".*\\Q" + entry.toAbsolutePath().normalize().getFileName() + "\\E.*");
            options.add("^/META-INF/native-image/.*");
        }
        return options;
    }

    /**
     * The metadata version to use for a Netty 4.2 module the repository has not tested yet.
     *
     * <p>The repository matches a library against each entry's tested versions and otherwise falls
     * back to the entry marked latest. For {@code netty-common} and {@code netty-transport} that is
     * the 5.0.0 alpha metadata, which has none of the 4.2 line's reflection entries (the shaded
     * JCTools queue fields, for example), so a Netty release newer than the repository fails at run
     * time. Temporary until the repository lists the release, tracked by
     * <a href="https://github.com/micronaut-projects/pyronaut/issues/252">pyronaut#252</a>; see
     * <a href="https://github.com/oracle/graalvm-reachability-metadata">graalvm-reachability-metadata</a>.
     */
    private static String pinnedVersion(Path repositoryRoot, String gav) {
        int versionSeparator = gav.lastIndexOf(':');
        String module = gav.substring(0, versionSeparator);
        String configVersion = NETTY_4_2_METADATA_VERSIONS.get(module);
        if (configVersion == null || !gav.startsWith("4.2.", versionSeparator + 1)) {
            return null;
        }
        Path moduleDirectory = Path.of(module.replace(':', '/'));
        for (Path candidate : List.of(repositoryRoot, repositoryRoot.resolve("metadata"))) {
            if (Files.isDirectory(candidate.resolve(moduleDirectory).resolve(configVersion))) {
                return configVersion;
            }
        }
        return null;
    }

    private static String module(Path repositoryRoot, Path metadataDirectory) {
        try {
            Path relative = repositoryRoot.relativize(metadataDirectory.toAbsolutePath().normalize());
            int groupIndex = 0;
            if (relative.getNameCount() >= 4 && "metadata".equals(relative.getName(0).toString())) {
                groupIndex = 1;
            }
            if (relative.getNameCount() < groupIndex + 3) {
                return null;
            }
            return relative.getName(groupIndex) + ":" + relative.getName(groupIndex + 1);
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private static boolean hasBundledConfiguration(Path entry) {
        if (entry == null || !Files.isRegularFile(entry) || !entry.getFileName().toString().endsWith(".jar")) {
            return false;
        }
        // ZipFile reads only the central directory; streaming the jar would inflate every entry
        try (ZipFile zip = new ZipFile(entry.toFile())) {
            return zip.stream().anyMatch(zipEntry -> !zipEntry.isDirectory() && zipEntry.getName().startsWith("META-INF/native-image/"));
        } catch (IOException _) {
            // Native-image will report unreadable classpath entries itself.
        }
        return false;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * What was selected of the repository for an application.
     *
     * @param directories the directories of configuration: one may be absent, where the repository has an entry
     *                    for a library only to say that it replaces the configuration of the library
     * @param modules     the modules they are of, each as {@code group:artifact}
     * @param replaced    those of the modules whose own configuration the repository says it replaces
     */
    public record Selection(List<Path> directories, Set<String> modules, Set<String> replaced) {

        /** Nothing: what an application that turns the repository off has. */
        public static final Selection NONE = new Selection(List.of(), Set.of(), Set.of());

        /**
         * The options that leave out the configuration a jar has of its own, for each jar of the class path whose
         * configuration the repository says it replaces, as the build plugins of GraalVM leave it out. The
         * configuration of every other library stays: that of Micronaut is what has an image of it build.
         *
         * @param classpath the class path of the application
         * @param module    gives the module of an entry of the class path as {@code group:artifact}, or
         *                  {@code null} for one that is no artifact
         * @return the options of {@code native-image}
         */
        public List<String> exclusions(List<Path> classpath, Function<Path, String> module) {
            return ReachabilityMetadata.exclusions(replaced, classpath, module);
        }

        /**
         * @param first directories of configuration the application has beside those of the repository, which
         *              are named before them
         * @return the option that names the directories of configuration there are, or nothing where there is none
         */
        public List<String> configuration(List<Path> first) {
            List<String> present = new ArrayList<>();
            first.forEach(directory -> present.add(directory.toString()));
            directories.stream().filter(Files::isDirectory).forEach(directory -> present.add(directory.toString()));
            return present.isEmpty() ? List.of() : List.of("-H:ConfigurationFileDirectories=" + String.join(",", present));
        }
    }
}
