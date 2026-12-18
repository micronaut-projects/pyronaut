package io.micronaut.pyronaut.install;

import io.micronaut.pyronaut.resolve.DependencyLock;
import io.micronaut.pyronaut.resolve.DependencyProgressListener;
import io.micronaut.pyronaut.resolve.MavenClasspathResolver;
import io.micronaut.pyronaut.resolve.ProxyConfigurationLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

final class ToolClasspathInstallerTest {

    @Test
    void aJunctionIsMadeOnlyForPathsThatCmdReadsAsWritten() {
        assertTrue(ToolClasspathInstaller.isPlainWindowsPath("C:\\Users\\me\\.pyronaut\\tools\\dev\\1.0.0-SNAPSHOT"));
        assertTrue(ToolClasspathInstaller.isPlainWindowsPath("C:/Program Files/pyronaut/current"));
        for (String path : new String[] {"C:\\a&b", "C:\\a|b", "C:\\a\"b", "C:\\%PATH%", "C:\\a^b", "C:\\a<b", "C:\\a>b", "C:\\a!b", "C:\\a(b)", ""}) {
            assertFalse(ToolClasspathInstaller.isPlainWindowsPath(path), path);
        }
    }

    @Test
    void aFailedSwapKeepsThePreviousLayout(@TempDir Path tempDir) throws Exception {
        Path current = Files.createDirectories(tempDir.resolve("current"));
        Files.writeString(current.resolve("layout.txt"), "previous");

        assertThrows(java.io.IOException.class,
            () -> ToolClasspathInstaller.replaceDirectory(tempDir.resolve("missing-replacement"), current));

        assertEquals("previous", Files.readString(current.resolve("layout.txt")));
        try (var children = Files.list(tempDir)) {
            assertEquals(List.of(current), children.toList());
        }
    }
    @Test
    void materializesBundledMavenAndControlPanelArtifactsOffline(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        Path localRepository = tempDir.resolve("repository");
        byte[] external = {1, 2, 3};
        byte[] controlPanel = {4, 5, 6};
        byte[] classified = {7, 8, 9};
        writeArtifact(localRepository, "com.example", "external", "1.0", external);
        writeArtifact(localRepository, "com.example", "control-panel", "2.0", controlPanel);
        writeArtifact(localRepository, "com.example", "classified", "3.0", "tests", classified);

        Path descriptor = writeTool(packagedTools, "pyronaut-run", List.of(
            "bundled\tmicronaut-pyronaut-run-1.0.jar",
            "maven\tcom.example\texternal\t1.0\tjar\t\texternal-1.0.jar",
            "maven\tcom.example\tclassified\t3.0\tjar\ttests\tclassified-3.0-tests.jar",
            "control-panel\tcom.example\tcontrol-panel\t2.0\tjar\t\tcontrol-panel-2.0.jar"
        ));
        Path cacheBase = tempDir.resolve("cache");
        ToolClasspathInstaller installer = new ToolClasspathInstaller(new MavenClasspathResolver(), packagedTools, cacheBase);

        Path current = installer.install(null, localRepository, true, false);

        assertTrue(Files.isRegularFile(current.resolve("tools/pyronaut-run/bin/pyronaut-run")));
        assertArrayEquals(external, Files.readAllBytes(current.resolve("tools/shared/lib/external-1.0.jar")));
        assertArrayEquals(classified, Files.readAllBytes(current.resolve("tools/shared/lib/classified-3.0-tests.jar")));
        assertArrayEquals(controlPanel,
            Files.readAllBytes(current.resolve("tools/pyronaut-dev/lib/control-panel/control-panel-2.0.jar")));
        assertEquals(Files.readAllLines(descriptor), Files.readAllLines(
            current.resolve("tools/pyronaut-run/bin/" + ToolClasspathInstaller.DESCRIPTOR_FILE)));
        Properties metadata = new Properties();
        try (var input = Files.newInputStream(current.resolve("tool-runtime.properties"))) {
            metadata.load(input);
        }
        assertEquals("1.2.3", metadata.getProperty("sdk.version"));
        assertEquals(64, metadata.getProperty("descriptor.sha256").length());
        assertEquals(localRepository.toAbsolutePath().normalize().toString(), metadata.getProperty("local.repository"));
    }

    @Test
    void recordsToolArtifactsIntoALockAlsoWhenTheLayoutIsComplete(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        Path localRepository = tempDir.resolve("repository");
        writeArtifact(localRepository, "com.example", "external", "1.0", new byte[]{1, 2, 3});
        writeTool(packagedTools, "pyronaut-run", List.of("maven\tcom.example\texternal\t1.0\tjar\t\texternal-1.0.jar"));
        MavenClasspathResolver resolver = new MavenClasspathResolver();
        ToolClasspathInstaller installer = new ToolClasspathInstaller(resolver, packagedTools, tempDir.resolve("cache"));
        installer.install(null, localRepository, true, false);

        Path lockFile = tempDir.resolve(DependencyLock.FILE_NAME);
        DependencyLock lock = DependencyLock.open(lockFile, true, false, null);
        resolver.withLock(lock);
        try {
            installer.install(null, localRepository, true, false);
            lock.write();
        } finally {
            resolver.withLock(DependencyLock.off());
        }

        List<DependencyLock.Entry> entries = DependencyLock.read(lockFile);
        assertEquals(List.of("com/example/external/1.0/external-1.0.jar"), entries.stream().map(DependencyLock.Entry::path).toList());
        assertEquals(DependencyLock.LOCAL_REPOSITORY, entries.getFirst().repository());
    }

    @Test
    void repairsCorruptLayoutsAndPublishesRefreshesAtomically(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        writeTool(packagedTools, "pyronaut-run", List.of("bundled\tmicronaut-pyronaut-run-1.0.jar"));
        ToolClasspathInstaller installer = new ToolClasspathInstaller(
            new MavenClasspathResolver(), packagedTools, tempDir.resolve("cache")
        );

        Path current = installer.install(null, tempDir.resolve("repository"), true, false);
        Path firstGeneration = currentGeneration(current);
        installer.install(null, tempDir.resolve("repository"), true, false);
        assertEquals(firstGeneration, currentGeneration(current));
        Files.delete(current.resolve("tools/shared/lib/micronaut-pyronaut-run-1.0.jar"));
        installer.install(null, tempDir.resolve("repository"), true, false);
        Path repairedGeneration = currentGeneration(current);
        assertEquals(firstGeneration, repairedGeneration);
        assertTrue(Files.isRegularFile(current.resolve("tools/shared/lib/micronaut-pyronaut-run-1.0.jar")));

        Path corruptTarget = tempDir.resolve("corrupt.jar");
        Files.write(corruptTarget, new byte[]{0});
        Path cachedArtifact = current.resolve("tools/shared/lib/micronaut-pyronaut-run-1.0.jar");
        Files.delete(cachedArtifact);
        Files.copy(corruptTarget, cachedArtifact);
        installer.install(null, tempDir.resolve("repository"), true, false);
        Path correctedGeneration = currentGeneration(current);
        assertEquals(repairedGeneration, correctedGeneration);
        assertArrayEquals(new byte[]{9, 8, 7}, Files.readAllBytes(cachedArtifact));

        installer.install(null, tempDir.resolve("repository"), true, true);
        assertEquals(correctedGeneration, currentGeneration(current));
        try (var entries = Files.list(tempDir.resolve("cache/1.2.3"))) {
            assertEquals(java.util.Set.of(".install.lock", "current", firstGeneration.toString()),
                entries.map(entry -> entry.getFileName().toString()).collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void updatesCurrentPointerWithJunctionWhenSymlinkIsDenied(@TempDir Path tempDir) throws Exception {
        assumeTrue(ToolClasspathInstaller.isWindows(), "Directory junctions are Windows-specific");
        Path firstLayout = Files.createDirectories(tempDir.resolve("layout-one"));
        Files.writeString(firstLayout.resolve("probe.txt"), "first layout");
        Path secondLayout = Files.createDirectories(tempDir.resolve("layout-two"));
        Files.writeString(secondLayout.resolve("probe.txt"), "second layout");
        ToolClasspathInstaller.SymbolicLinkCreator deniedSymlink = (link, target) -> {
            throw new FileSystemException(link.toString(), target.toString(), "symlink privilege unavailable");
        };
        Path current = tempDir.resolve("current");
        ToolClasspathInstaller.updateCurrentLink(tempDir, firstLayout.getFileName(), deniedSymlink);
        assertEquals("first layout", Files.readString(current.resolve("probe.txt")));
        ToolClasspathInstaller.updateCurrentLink(tempDir, secondLayout.getFileName(), deniedSymlink);

        assertTrue(Files.isDirectory(current));
        assertEquals("second layout", Files.readString(current.resolve("probe.txt")));
        assertEquals(secondLayout.toRealPath(), current.toRealPath());
        // the junction that was replaced is taken away, and not the layout it led to
        assertEquals("first layout", Files.readString(firstLayout.resolve("probe.txt")));
        // nor where the new junction leads to the same layout
        ToolClasspathInstaller.updateCurrentLink(tempDir, secondLayout.getFileName(), deniedSymlink);
        assertEquals("second layout", Files.readString(current.resolve("probe.txt")));
    }

    @Test
    void aDirectoryIsDeletedWithoutWhatALinkInItLeadsTo(@TempDir Path tempDir) throws Exception {
        Path layout = Files.createDirectories(tempDir.resolve("layout"));
        Files.writeString(layout.resolve("probe.txt"), "kept");
        Path backup = Files.createDirectories(tempDir.resolve(".current-old-1"));
        Files.writeString(backup.resolve("file.txt"), "gone");
        Path old = backup.resolve("old");
        if (ToolClasspathInstaller.isWindows()) {
            ToolClasspathInstaller.createDirectoryJunction(old, layout);
        } else {
            Files.createSymbolicLink(old, layout);
        }
        assertTrue(ToolClasspathInstaller.isLinkOrJunction(old));
        assertFalse(ToolClasspathInstaller.isLinkOrJunction(layout));

        ToolClasspathInstaller.deleteDirectory(backup);

        assertFalse(Files.exists(backup, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertEquals("kept", Files.readString(layout.resolve("probe.txt")));
    }

    @Test
    void layoutIsNamedByContentAndWrittenWithoutTimestamps(@TempDir Path tempDir) throws Exception {
        List<Path> generations = new ArrayList<>();
        List<String> metadata = new ArrayList<>();
        for (String home : List.of("a", "b")) {
            Path root = tempDir.resolve(home);
            Path packagedTools = packagedTools(root);
            Path localRepository = root.resolve("repository");
            writeArtifact(localRepository, "com.example", "external", "1.0", new byte[]{1, 2, 3});
            writeTool(packagedTools, "pyronaut-run", List.of(
                "bundled\tmicronaut-pyronaut-run-1.0.jar",
                "maven\tcom.example\texternal\t1.0\tjar\t\texternal-1.0.jar"
            ));
            ToolClasspathInstaller installer = new ToolClasspathInstaller(
                new MavenClasspathResolver(), packagedTools, root.resolve("cache")
            );

            Path current = installer.install(null, localRepository, true, false);

            generations.add(currentGeneration(current));
            Properties runtimeProperties = new Properties();
            try (var input = Files.newInputStream(current.resolve(ToolClasspathInstaller.RUNTIME_PROPERTIES_FILE))) {
                runtimeProperties.load(input);
            }
            runtimeProperties.setProperty("local.repository", "<repository>");
            Map<String, String> normalizedMetadata = new TreeMap<>();
            for (String key : runtimeProperties.stringPropertyNames()) {
                normalizedMetadata.put(key, runtimeProperties.getProperty(key));
            }
            metadata.add(normalizedMetadata.toString());
        }

        assertEquals(generations.get(0), generations.get(1));
        assertTrue(generations.get(0).toString().matches("[0-9a-f]{64}"), generations.get(0).toString());
        assertEquals(metadata.get(0), metadata.get(1));
        assertFalse(metadata.get(0).contains("#"), metadata.get(0));
    }

    @Test
    void serializesConcurrentCreation(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        writeTool(packagedTools, "pyronaut-run", List.of("bundled\tmicronaut-pyronaut-run-1.0.jar"));
        ToolClasspathInstaller installer = new ToolClasspathInstaller(
            new MavenClasspathResolver(), packagedTools, tempDir.resolve("cache")
        );
        Callable<Path> install = () -> installer.install(null, tempDir.resolve("repository"), true, false);

        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Path> results = executor.invokeAll(List.of(install, install)).stream()
                .map(future -> {
                    try {
                        return future.get();
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                })
                .toList();
            assertEquals(results.get(0), results.get(1));
            assertTrue(Files.isRegularFile(results.get(0).resolve("tools/pyronaut-run/bin/pyronaut-run")));
        }
    }

    @Test
    void reportsResolutionProgressAndReusesSnapshotLayoutOffline(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        Path localRepository = tempDir.resolve("repository");
        byte[] external = {1, 2, 3};
        byte[] classified = {4, 5, 6};
        byte[] controlPanel = {7, 8, 9};
        writeArtifact(localRepository, "com.example", "external", "1.0-SNAPSHOT", external);
        writeArtifact(localRepository, "com.example", "classified", "1.0-SNAPSHOT", "tests", classified);
        writeArtifact(localRepository, "com.example", "control-panel", "1.0-SNAPSHOT", controlPanel);
        writeTool(packagedTools, "pyronaut-run", List.of(
            "maven\tcom.example\texternal\t1.0-SNAPSHOT\tjar\t\texternal-1.0-20261029.120000-1.jar",
            "maven\tcom.example\tclassified\t1.0-SNAPSHOT\tjar\ttests\tclassified-1.0-20261029.120000-1-tests.jar",
            "control-panel\tcom.example\tcontrol-panel\t1.0-SNAPSHOT\tjar\t\tcontrol-panel-1.0-20261029.120000-1.jar"
        ));
        List<String> events = new ArrayList<>();
        DependencyProgressListener listener = new DependencyProgressListener() {
            @Override public void reset() { events.add("reset"); }
            @Override public void begin() { events.add("begin"); }
            @Override public void artifactPlanned(String name) { events.add("planned:" + name); }
            @Override public void artifactStarted(String name) { events.add("started:" + name); }
            @Override public void artifactTransferFinished(String name) { events.add("transferred:" + name); }
            @Override public void artifactCompleted(String name) { events.add("completed:" + name); }
            @Override public void artifactFailed(String name) { events.add("failed:" + name); }
        };
        ToolClasspathInstaller installer = new ToolClasspathInstaller(
            new MavenClasspathResolver(),
            packagedTools,
            tempDir.resolve("cache")
        );

        Path current = installer.install(null, localRepository, true, false, listener);

        assertTrue(events.contains("reset"));
        assertTrue(events.contains("begin"));
        assertTrue(events.stream().anyMatch(event -> event.startsWith("planned:com.example:external:jar:1.0-SNAPSHOT")));
        assertTrue(events.stream().anyMatch(event -> event.startsWith("completed:com.example:external:jar:1.0-SNAPSHOT")));
        assertArrayEquals(external, Files.readAllBytes(current.resolve("tools/shared/lib/external-1.0-20261029.120000-1.jar")));
        assertArrayEquals(classified,
            Files.readAllBytes(current.resolve("tools/shared/lib/classified-1.0-20261029.120000-1-tests.jar")));
        assertArrayEquals(controlPanel,
            Files.readAllBytes(current.resolve("tools/pyronaut-dev/lib/control-panel/control-panel-1.0-20261029.120000-1.jar")));

        events.clear();
        assertEquals(current, installer.install(null, localRepository, true, false, listener));
        assertTrue(events.isEmpty(), "A complete snapshot layout must not resolve its artifacts again");
    }

    @Test
    void toolResolutionUsesConfiguredProxyAndReportsItOnFailure(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        writeTool(packagedTools, "pyronaut-run", List.of(
            "maven\tcom.example\tmissing\t1.0\tjar\t\tmissing-1.0.jar"
        ));
        MavenClasspathResolver resolver = new MavenClasspathResolver(new ProxyConfigurationLoader(
            Map.of("HTTPS_PROXY", "http://proxy.example:3128"),
            tempDir.resolve("missing-settings.toml"),
            tempDir.resolve("missing-settings.xml")
        ));
        ToolClasspathInstaller installer = new ToolClasspathInstaller(resolver, packagedTools, tempDir.resolve("cache"));

        Exception failure = assertThrows(Exception.class,
            () -> installer.install(null, tempDir.resolve("repository"), true, false));

        assertTrue(failure.getMessage().contains("proxy environment -> http://proxy.example:3128"));
    }

    @Test
    void rejectsArtifactsWithConflictingContentsAndFilenames(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        Path localRepository = tempDir.resolve("repository");
        writeArtifact(localRepository, "com.one", "duplicate", "1.0", new byte[]{1});
        writeArtifact(localRepository, "com.two", "duplicate", "1.0", new byte[]{2});
        writeTool(packagedTools, "pyronaut-run", List.of(
            "maven\tcom.one\tduplicate\t1.0\tjar\t\tduplicate-1.0.jar",
            "maven\tcom.two\tduplicate\t1.0\tjar\t\tduplicate-1.0.jar"
        ));
        ToolClasspathInstaller installer = new ToolClasspathInstaller(
            new MavenClasspathResolver(), packagedTools, tempDir.resolve("cache")
        );

        Exception failure = assertThrows(Exception.class,
            () -> installer.install(null, localRepository, true, false));
        assertTrue(failure.getMessage().contains("Conflicting Pyronaut tool artifacts"));
    }

    @Test
    void bundledArtifactWinsWhenMavenDescriptorUsesTheSameFilename(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        Path packagedArtifact = packagedTools.resolve("shared/lib/duplicate-1.0.jar");
        byte[] contents = {1, 2, 3};
        Files.write(packagedArtifact, contents);

        Path localRepository = tempDir.resolve("repository");
        writeArtifact(localRepository, "com.example", "duplicate", "1.0", contents);
        Path mavenArtifact = localRepository.resolve("com/example/duplicate/1.0/duplicate-1.0.jar");
        writeTool(packagedTools, "pyronaut-run", List.of(
            "maven\tcom.example\tduplicate\t1.0\tjar\t\tduplicate-1.0.jar"
        ));
        writeTool(packagedTools, "pyronaut-test", List.of(
            "bundled\tduplicate-1.0.jar"
        ));

        ToolClasspathInstaller installer = new ToolClasspathInstaller(
            new MavenClasspathResolver(), packagedTools, tempDir.resolve("cache")
        );
        Path current = installer.install(null, localRepository, true, false);
        Path cachedArtifact = current.resolve("tools/shared/lib/duplicate-1.0.jar");
        Path firstGeneration = currentGeneration(current);

        assertArrayEquals(contents, Files.readAllBytes(cachedArtifact));
        if (supportsSymbolicLinks(tempDir)) {
            assertTrue(Files.isSymbolicLink(cachedArtifact));
            assertEquals(
                packagedArtifact.toAbsolutePath().normalize(),
                cachedArtifact.getParent().resolve(Files.readSymbolicLink(cachedArtifact)).normalize()
            );
            assertTrue(Files.isSameFile(packagedArtifact, cachedArtifact));
            assertFalse(Files.isSameFile(mavenArtifact, cachedArtifact));
        }

        installer.install(null, localRepository, true, false);
        assertEquals(firstGeneration, currentGeneration(current));
    }

    @Test
    void bundledArtifactWinsInCopyFallbackWhenLinksAreDenied(@TempDir Path tempDir) throws Exception {
        Path packagedTools = packagedTools(tempDir);
        Path packagedArtifact = packagedTools.resolve("shared/lib/duplicate-1.0.jar");
        byte[] contents = {1, 2, 3};
        Files.write(packagedArtifact, contents);
        java.nio.file.attribute.FileTime bundledTime =
            java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2020-01-01T00:00:00Z"));
        Files.setLastModifiedTime(packagedArtifact, bundledTime);

        Path localRepository = tempDir.resolve("repository");
        writeArtifact(localRepository, "com.example", "duplicate", "1.0", contents);
        Path mavenArtifact = localRepository.resolve("com/example/duplicate/1.0/duplicate-1.0.jar");
        Files.setLastModifiedTime(
            mavenArtifact,
            java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2022-01-01T00:00:00Z"))
        );
        writeTool(packagedTools, "pyronaut-run", List.of(
            "maven\tcom.example\tduplicate\t1.0\tjar\t\tduplicate-1.0.jar"
        ));
        writeTool(packagedTools, "pyronaut-test", List.of(
            "bundled\tduplicate-1.0.jar"
        ));

        ToolClasspathInstaller.SymbolicLinkCreator denied = (link, target) -> {
            throw new FileSystemException(link.toString(), target.toString(), "links unavailable");
        };
        Map<Path, Path> copiedSources = new java.util.LinkedHashMap<>();
        ToolClasspathInstaller.ArtifactLinker copyOnlyLinker = (source, target) -> {
            copiedSources.put(target.getFileName(), source.toAbsolutePath().normalize());
            ToolClasspathInstaller.linkOrCopy(source, target, denied, denied);
        };
        ToolClasspathInstaller installer = new ToolClasspathInstaller(
            new MavenClasspathResolver(), packagedTools, tempDir.resolve("cache"), copyOnlyLinker
        );
        Path current = installer.install(null, localRepository, true, false);
        Path cachedArtifact = current.resolve("tools/shared/lib/duplicate-1.0.jar");
        Path firstGeneration = currentGeneration(current);

        assertFalse(Files.isSymbolicLink(cachedArtifact));
        assertFalse(Files.isSameFile(packagedArtifact, cachedArtifact));
        assertFalse(Files.isSameFile(mavenArtifact, cachedArtifact));
        assertArrayEquals(contents, Files.readAllBytes(cachedArtifact));
        assertEquals(packagedArtifact.toAbsolutePath().normalize(), copiedSources.get(Path.of("duplicate-1.0.jar")));
        assertEquals(bundledTime, Files.getLastModifiedTime(cachedArtifact));

        installer.install(null, localRepository, true, false);
        assertEquals(firstGeneration, currentGeneration(current));
    }

    private static boolean supportsSymbolicLinks(Path directory) throws Exception {
        Path target = directory.resolve("symlink-probe-target.txt");
        Files.writeString(target, "probe");
        Path link = directory.resolve("symlink-probe.txt");
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (UnsupportedOperationException | java.io.IOException ignored) {
            return false;
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(target);
        }
    }

    @Test
    void contentHashSeparatesEntriesUnambiguously(@TempDir Path tempDir) throws Exception {
        // With delimiter-only framing, one file holding "x\0b\0f" encoded exactly like files "a" = "x" and "b" = "".
        Path single = Files.createDirectories(tempDir.resolve("single"));
        Files.write(single.resolve("a"), new byte[]{'x', 0, 'b', 0, 'f'});
        Path split = Files.createDirectories(tempDir.resolve("split"));
        Files.write(split.resolve("a"), new byte[]{'x'});
        Files.write(split.resolve("b"), new byte[0]);

        assertNotEquals(ToolClasspathInstaller.contentHash(single), ToolClasspathInstaller.contentHash(split));
    }

    private static Path packagedTools(Path tempDir) throws Exception {
        Path tools = tempDir.resolve("packaged-tools");
        Files.createDirectories(tools.resolve("shared/lib"));
        Files.writeString(tools.resolve(ToolClasspathInstaller.RUNTIME_PROPERTIES_FILE), "sdk.version=1.2.3\n");
        Files.write(tools.resolve("shared/lib/micronaut-pyronaut-run-1.0.jar"), new byte[]{9, 8, 7});
        return tools;
    }

    private static Path currentGeneration(Path current) throws Exception {
        return current.toRealPath().getFileName();
    }

    private static Path writeTool(Path tools, String command, List<String> descriptorLines) throws Exception {
        Path bin = tools.resolve(command).resolve("bin");
        Files.createDirectories(bin);
        Files.writeString(bin.resolve(command), "#!/bin/sh\n");
        Path descriptor = bin.resolve(ToolClasspathInstaller.DESCRIPTOR_FILE);
        Files.writeString(descriptor, String.join("\n", descriptorLines) + "\n");
        return descriptor;
    }

    private static void writeArtifact(Path repository,
                                      String group,
                                      String artifact,
                                      String version,
                                      byte[] content) throws Exception {
        writeArtifact(repository, group, artifact, version, null, content);
    }

    private static void writeArtifact(Path repository,
                                      String group,
                                      String artifact,
                                      String version,
                                      String classifier,
                                      byte[] content) throws Exception {
        Path directory = repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version);
        Files.createDirectories(directory);
        String suffix = classifier == null ? "" : "-" + classifier;
        Files.write(directory.resolve(artifact + "-" + version + suffix + ".jar"), content);
    }
}
