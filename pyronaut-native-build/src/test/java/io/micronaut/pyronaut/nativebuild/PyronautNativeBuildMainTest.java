package io.micronaut.pyronaut.nativebuild;

import io.micronaut.pyronaut.config.model.python.PythonProject;
import io.micronaut.pyronaut.run.PyronautRunMain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PyronautNativeBuildMainTest {

    @TempDir
    Path tempDir;

    @Test
    void addsMetadataConfigurationDirectoriesWhenRepositoryContainsModuleMetadata() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["org.example:demo:1.0"]
            """);
        overwriteRuntimeManifest(project, List.of(
            "/repo/m2-repository/org/example/demo/1.0/demo-1.0.jar",
            "/repo/m2-repository/ch/qos/logback/logback-classic/1.4.9/logback-classic-1.4.9.jar"
        ));

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            createModuleMetadata(extractedRoot, "org.example", "demo", "1.0.0", Set.of("1.0"), true);
            createModuleMetadata(extractedRoot, "ch.qos.logback", "logback-classic", "1.4.9", Set.of("1.4.9"), true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        assertEquals(1, executed.size());
        List<String> nativeCommand = executed.getFirst();
        assertEquals("/tmp/native-image", nativeCommand.getFirst());
        String directories = nativeCommand.stream()
            .filter(flag -> flag.startsWith("-H:ConfigurationFileDirectories="))
            .findFirst()
            .orElseThrow();
        assertTrue(directories.contains("org.example/demo/1.0.0"));
        assertTrue(directories.contains("ch.qos.logback/logback-classic/1.4.9"));
        assertFalse(directories.contains("ch.qos.logback/logback-classic/1.4.1"));
        assertFalse(directories.contains("ch.qos.logback/logback-classic/1.2.11"));
    }

    @Test
    void usesNetty42MetadataForAnUntestedNetty42Release() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]
            """);
        overwriteRuntimeManifest(project, List.of(
            "/repo/m2-repository/io/netty/netty-common/4.2.99.Final/netty-common-4.2.99.Final.jar",
            "/repo/m2-repository/io/netty/netty-buffer/4.2.99.Final/netty-buffer-4.2.99.Final.jar"
        ));

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            createModuleMetadata(extractedRoot, "io.netty", "netty-common", "5.0.0.Alpha2", Set.of("5.0.0.Alpha2"), true);
            createModuleMetadata(extractedRoot, "io.netty", "netty-common", "4.1.115.Final", Set.of("4.1.115.Final", "4.2.17.Final"), false);
            createModuleMetadata(extractedRoot, "io.netty", "netty-buffer", "5.0.0.Alpha2", Set.of("5.0.0.Alpha2"), true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        String directories = executed.getFirst().stream()
            .filter(flag -> flag.startsWith("-H:ConfigurationFileDirectories="))
            .findFirst()
            .orElseThrow();
        assertTrue(directories.contains("io.netty/netty-common/4.1.115.Final"));
        assertFalse(directories.contains("io.netty/netty-common/5.0.0.Alpha2"));
        // Only the modules known to be affected are pinned.
        assertTrue(directories.contains("io.netty/netty-buffer/5.0.0.Alpha2"));
    }

    @Test
    void appliesTheProjectsNativeImageArgsBeforeTheCommandLineOnesAndNeverAsItsOwnOptions() throws Exception {
        // a project Dockerfile runs this builder against the staged pyproject.toml, so it reads the setting itself
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build]
            native-image-args = ["-H:Preserve=package=oracle.jdbc.*", "-Ob", "--native-image-executable=/tmp/configured-native-image", "--output", "configured-output"]

            [tool.pyronaut.build.metadata]
            enabled = false
            """);

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute(
            "--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image", "-O2"
        );

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        // the configured arguments go to native-image as they are: none of them selects this command's options
        assertEquals("/tmp/native-image", nativeCommand.getFirst());
        assertTrue(nativeCommand.contains("--native-image-executable=/tmp/configured-native-image"));
        assertTrue(nativeCommand.contains("configured-output"));
        assertFalse(Files.exists(project.resolve("configured-output")));
        int preserve = nativeCommand.indexOf("-H:Preserve=package=oracle.jdbc.*");
        int project0b = nativeCommand.indexOf("-Ob");
        int commandLine = nativeCommand.indexOf("-O2");
        assertTrue(preserve >= 0 && preserve < project0b, nativeCommand.toString());
        // the command line comes last, so it can override what the project records
        assertTrue(project0b < commandLine, nativeCommand.toString());
    }

    @Test
    void buildsNativeImageWithFixedPyronautRunMainEntryPoint() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        assertEquals(PyronautRunMain.class.getName(), nativeCommand.get(nativeCommand.size() - 2));
        int classpathIndex = nativeCommand.indexOf("-cp");
        assertTrue(classpathIndex >= 0);
        assertTrue(nativeCommand.get(classpathIndex + 1).contains(PyronautRunMain.class.getProtectionDomain().getCodeSource().getLocation().getPath()));
        assertTrue(nativeCommand.contains("-H:+RuntimeClassLoading"));
        assertTrue(nativeCommand.contains("-H:+AllowJRTFileSystem"));
    }

    @Test
    void excludesPythonOnlyRuntimeArtifactsFromJavaImages() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);
        Path pythonRuntime = createJar(project.resolve("__pyronaut__/m2-repository/io/micronaut/micronaut-context-python-5.2.3.jar"));
        Path javaRuntime = createJar(project.resolve("__pyronaut__/m2-repository/io/micronaut/micronaut-context-5.2.3.jar"));
        overwriteRuntimeManifest(project, List.of(pythonRuntime.toString(), javaRuntime.toString()));
        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        assertEquals(0, new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image"));
        String classpath = executed.getFirst().get(executed.getFirst().indexOf("-cp") + 1);
        assertTrue(classpath.contains(javaRuntime.toAbsolutePath().toString()));
        assertFalse(classpath.contains(pythonRuntime.toAbsolutePath().toString()));
    }

    @Test
    void ignoresRootClasspathEntries() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);
        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };
        String classpath = System.getProperty("java.class.path");
        try {
            System.setProperty("java.class.path", classpath + java.io.File.pathSeparator + "/");
            PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
            assertEquals(0, new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image"));
        } finally {
            System.setProperty("java.class.path", classpath);
        }
        assertEquals(1, executed.size());
    }

    @Test
    void keepsClasspathEntriesBelowDirectoriesNamedAfterPythonArtifacts() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);
        // A checkout directory may legitimately be named after a Python
        // artifact. Its entries are still ordinary Java classpath entries.
        Path checkout = Files.createDirectories(tempDir.resolve("graalpy-truffle-worktree"));
        Path applicationJar = Files.createFile(checkout.resolve("application-1.0.jar"));
        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };
        String classpath = System.getProperty("java.class.path");
        int exit;
        try {
            System.setProperty("java.class.path", classpath + java.io.File.pathSeparator + applicationJar);
            PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
            exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");
        } finally {
            System.setProperty("java.class.path", classpath);
        }

        assertEquals(0, exit);
        assertEquals(1, executed.size());
        List<String> nativeCommand = executed.getFirst();
        assertTrue(nativeCommand.get(nativeCommand.indexOf("-cp") + 1).contains(applicationJar.toString()));
    }

    @Test
    void keepsFlatRunnerClasspathEntriesWithDistinctAdjacentPoms() throws Exception {
        Path first = createJarWithPom(tempDir.resolve("flat/first-1.0.jar"), "org.example", "first", "1.0");
        Path second = createJarWithPom(tempDir.resolve("flat/second-1.0.jar"), "org.example", "second", "1.0");
        String originalClasspath = System.getProperty("java.class.path");
        var method = PyronautNativeBuildMain.class.getDeclaredMethod("pyronautRunClasspathEntries", boolean.class);
        method.setAccessible(true);

        List<?> entries;
        try {
            System.setProperty("java.class.path", String.join(
                java.io.File.pathSeparator,
                first.toString(),
                second.toString()
            ));
            entries = (List<?>) method.invoke(null, false);
        } finally {
            System.setProperty("java.class.path", originalClasspath);
        }

        assertEquals(List.of(first.toAbsolutePath().normalize(), second.toAbsolutePath().normalize()), entries);
    }

    @Test
    void ignoresNonGradlePathsWhoseParentWalkReachesRoot() throws Exception {
        var method = PyronautNativeBuildMain.class.getDeclaredMethod("isGradleVersionDirectory", Path.class);
        method.setAccessible(true);

        assertFalse((boolean) method.invoke(null, Path.of("/private/tmp/pyronaut/a")));
    }

    @Test
    void usesExplicitUserPackagesForClosedWorldImagesOnly() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);
        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        assertEquals(0, new CommandLine(command).execute(
            "--project-dir", project.toString(),
            "--user-package", "example.app",
            "--user-package", "example.app",
            "--user-package", "example.other"
        ));
        List<String> nativeCommand = executed.getFirst();
        assertEquals(1, nativeCommand.stream().filter("-H:Preserve=package=example.app.*"::equals).count());
        assertTrue(nativeCommand.contains("-H:Preserve=package=example.other.*"));

        executed.clear();
        Path runtimeJar = createJar(project.resolve("__pyronaut__/m2-repository/example/runtime.jar"));
        overwriteRuntimeManifest(project, List.of(runtimeJar.toString()));
        assertEquals(0, new CommandLine(command).execute(
            "--project-dir", project.toString(),
            "--native-base",
            "--user-package", "example.app"
        ));
        assertFalse(executed.getFirst().contains("-H:Preserve=package=example.app.*"));
    }

    @Test
    void buildsReusableCremaNativeBaseWithSbom() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);
        Path runtimeJar = createJar(project.resolve("__pyronaut__/m2-repository/example/runtime.jar"));
        overwriteRuntimeManifest(project, List.of(runtimeJar.toString()));
        Path configDir = project.resolve("config/META-INF/native-image/demo");
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("resource-config.json"), "{\"resources\":{\"includes\":[]}}");

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute(
            "--project-dir", project.toString(),
            "--native-image-executable", "/tmp/native-image",
            "--native-base"
        );

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        assertEquals("/tmp/native-image", nativeCommand.getFirst());
        assertTrue(nativeCommand.contains("-H:+RuntimeClassLoading"));
        assertTrue(nativeCommand.contains("-H:IncludeSBOM=embed,export"));
        assertFalse(nativeCommand.contains("--no-fallback"));
        assertTrue(nativeCommand.contains(PyronautRunMain.class.getName()));
        assertTrue(nativeCommand.get(nativeCommand.indexOf("-cp") + 1).contains(runtimeJar.toString()));
        assertTrue(nativeCommand.stream().anyMatch(argument -> argument.equals("-H:ConfigurationFileDirectories=" + configDir)));
    }

    @Test
    void buildsBundledBaseWithoutProjectRuntimeDependencies() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);
        Path runtimeJar = createJar(project.resolve("__pyronaut__/m2-repository/example/runtime.jar"));
        overwriteRuntimeManifest(project, List.of(runtimeJar.toString()));
        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        assertEquals(0, new CommandLine(command).execute(
            "--project-dir", project.toString(),
            "--default-native-base"
        ));
        String classpath = executed.getFirst().get(executed.getFirst().indexOf("-cp") + 1);
        assertFalse(classpath.contains(runtimeJar.toString()));
    }

    @Test
    void copiesDownloadedDefaultNativeBaseWithoutInvokingNativeImage() throws Exception {
        Path source = tempDir.resolve("pyronaut-run");
        Files.writeString(source, "prebuilt-base", java.nio.charset.StandardCharsets.UTF_8);
        source.toFile().setExecutable(true, false);
        Files.createDirectories(tempDir.resolve("resources/python"));
        Files.writeString(tempDir.resolve("resources/python/stdlib.txt"), "stdlib");
        Files.writeString(tempDir.resolve("libpython.dylib"), "library");
        Files.writeString(tempDir.resolve("ignored.txt"), "ignored");
        Path output = tempDir.resolve("output").resolve("pyronaut-run");
        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(
            PythonProject.reader(),
            invoker,
            (sourceUri, extractedRoot) -> { throw new IOException("metadata must not be downloaded"); }
        );
        int exit = new CommandLine(command).execute(
            "--project-dir", tempDir.toString(),
            "--output", output.toString(),
            "--default-native-base",
            "--default-native-base-path", source.toString()
        );

        assertEquals(0, exit);
        assertTrue(executed.isEmpty());
        assertEquals("prebuilt-base", Files.readString(output));
        assertTrue(output.toFile().canExecute());
        assertEquals("stdlib", Files.readString(output.getParent().resolve("resources/python/stdlib.txt")));
        assertEquals("library", Files.readString(output.getParent().resolve("libpython.dylib")));
        assertFalse(Files.exists(output.getParent().resolve("ignored.txt")));
    }

    @Test
    void rejectsMainClassOverride() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);

        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> 0;
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--main-class=example.Main");

        assertEquals(8, exit);
    }

    @Test
    void excludesBundledNativeImageConfigWhenExternalMetadataApplies() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["io.netty:netty-handler:4.2.10.Final", "org.example:demo:1.0"]
            """);
        Path nettyJar = createJar(
            project.resolve("__pyronaut__/m2-repository/io/netty/netty-handler/4.2.10.Final/netty-handler-4.2.10.Final.jar"),
            "META-INF/native-image/io.netty/netty-handler/native-image.properties"
        );
        overwriteRuntimeManifest(project, List.of(
            nettyJar.toString(),
            "/repo/m2-repository/org/example/demo/1.0/demo-1.0.jar"
        ));

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            // the real repository marks Netty's entries "override"
            createModuleMetadata(extractedRoot, "io.netty", "netty-handler", "4.1.80.Final", Set.of("4.2.10.Final"), true, true);
            createModuleMetadata(extractedRoot, "org.example", "demo", "1.0.0", Set.of("1.0"), true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        int excludeIndex = java.util.stream.IntStream.range(0, nativeCommand.size())
            .filter(index -> nativeCommand.get(index).startsWith(".*\\Q")
                && nativeCommand.get(index).contains("netty-handler-"))
            .findFirst()
            .orElse(-1) - 1;
        assertTrue(excludeIndex >= 0);
        assertTrue(nativeCommand.get(excludeIndex + 1).contains("netty-handler-"));
        assertEquals("^/META-INF/native-image/.*", nativeCommand.get(excludeIndex + 2));
    }

    @Test
    void keepsBundledNativeImageConfigWhenTheMetadataDoesNotOverrideIt() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["com.oracle.database.jdbc:ojdbc11:23.4.0.24.05"]
            """);
        Path driverJar = createJar(
            project.resolve("__pyronaut__/m2-repository/com/oracle/database/jdbc/ojdbc11/23.4.0.24.05/ojdbc11-23.4.0.24.05.jar"),
            "META-INF/native-image/native-image.properties"
        );
        overwriteRuntimeManifest(project, List.of(driverJar.toString()));

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            // the repository's ojdbc11 entry adds to the driver's own configuration, which registers its feature
            createModuleMetadata(extractedRoot, "com.oracle.database.jdbc", "ojdbc11", "23.26.2.0.0", Set.of("23.26.2.0.0"), true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        assertTrue(nativeCommand.stream().noneMatch(argument -> argument.contains("ojdbc11-23.4.0.24.05.jar\\E")),
            "the driver's bundled configuration is kept: " + nativeCommand);
        assertTrue(nativeCommand.stream().anyMatch(argument -> argument.startsWith("-H:ConfigurationFileDirectories=")
                && argument.contains("23.26.2.0.0")),
            "the repository's metadata still applies: " + nativeCommand);
    }

    @Test
    void decidesTheExclusionByTheMetadataOfTheResolvedJarVersion() throws Exception {
        // declared 1.0.0, resolved 2.0.0: the classpath has the 2.0.0 jar
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["org.example:driver:1.0.0"]
            """);
        Path driverJar = createJar(
            project.resolve("__pyronaut__/m2-repository/org/example/driver/2.0.0/driver-2.0.0.jar"),
            "META-INF/native-image/native-image.properties"
        );
        overwriteRuntimeManifest(project, List.of(driverJar.toString()));

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            // the declared version's metadata overrides; the resolved version's adds to the jar's own configuration
            createModuleMetadata(extractedRoot, "org.example", "driver", "1.0.0", Set.of("1.0.0"), false, true);
            createModuleMetadata(extractedRoot, "org.example", "driver", "2.0.0", Set.of("2.0.0"), true, false);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        assertTrue(nativeCommand.stream().noneMatch(argument -> argument.contains("driver-2.0.0.jar\\E")),
            "the 2.0.0 jar's bundled configuration is kept: " + nativeCommand);
        assertTrue(nativeCommand.stream().anyMatch(argument -> argument.startsWith("-H:ConfigurationFileDirectories=")
                && argument.contains("2.0.0")),
            "the 2.0.0 metadata applies: " + nativeCommand);
    }

    @Test
    void keepsTheLauncherJarsConfigurationWhenItsOverridingMetadataIsNotApplied() throws Exception {
        // the launcher's own netty-handler, a version the application does not declare
        Path launcherJar = Path.of(Class.forName("io.netty.handler.ssl.SslHandler").getProtectionDomain()
            .getCodeSource().getLocation().toURI());
        String launcherVersion = launcherJar.getFileName().toString()
            .replaceFirst("^netty-handler-", "").replaceFirst("\\.jar$", "");
        assertTrue(launcherVersion.startsWith("4.2."), launcherJar.toString());
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["io.netty:netty-handler:4.2.10.Final"]
            """);
        Path applicationJar = createJar(
            project.resolve("__pyronaut__/m2-repository/io/netty/netty-handler/4.2.10.Final/netty-handler-4.2.10.Final.jar"),
            "META-INF/native-image/io.netty/netty-handler/native-image.properties"
        );
        overwriteRuntimeManifest(project, List.of(applicationJar.toString()));

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            // the application's version selects additive metadata; the launcher's, an overriding directory of its own
            createModuleMetadata(extractedRoot, "io.netty", "netty-handler", "4.2.10.Final", Set.of("4.2.10.Final"), false, false);
            createModuleMetadata(extractedRoot, "io.netty", "netty-handler", "4.2.99.Final", Set.of(launcherVersion), true, true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        String directories = nativeCommand.stream()
            .filter(argument -> argument.startsWith("-H:ConfigurationFileDirectories="))
            .findFirst()
            .orElseThrow();
        // the directories are joined with the platform's separators
        assertTrue(directories.contains(Path.of("netty-handler", "4.2.10.Final").toString())
                && !directories.contains(Path.of("netty-handler", "4.2.99.Final").toString()),
            "only the application's version's metadata is given to native-image: " + directories);
        assertTrue(nativeCommand.stream().noneMatch(argument -> argument.startsWith(".*\\Q") && argument.contains("netty-handler-")),
            "the launcher jar's bundled configuration is not replaced by metadata native-image is not given: " + nativeCommand);
    }

    @Test
    void replacesBundledNativeImageConfigWhenBuildingReusableNativeBase() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.dependencies]
            runtime = ["io.netty:netty-handler:4.2.10.Final"]
            """);
        Path nettyJar = createJar(
            project.resolve("__pyronaut__/m2-repository/io/netty/netty-handler/4.2.10.Final/netty-handler-4.2.10.Final.jar"),
            "META-INF/native-image/io.netty/netty-handler/native-image.properties"
        );
        overwriteRuntimeManifest(project, List.of(nettyJar.toString()));
        Path projectMetadataDir = project.resolve("config/META-INF/native-image/example/app");
        Files.createDirectories(projectMetadataDir);
        Files.writeString(projectMetadataDir.resolve("reachability-metadata.json"), "{}\n");

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            createModuleMetadata(extractedRoot, "io.netty", "netty-handler", "4.1.80.Final", Set.of("4.2.10.Final"), true, true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute(
            "--project-dir", project.toString(),
            "--native-image-executable", "/tmp/native-image",
            "--native-base"
        );

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        int excludeIndex = java.util.stream.IntStream.range(0, nativeCommand.size())
            .filter(index -> nativeCommand.get(index).startsWith(".*\\Q")
                && nativeCommand.get(index).contains("netty-handler-"))
            .findFirst()
            .orElse(-1) - 1;
        assertTrue(excludeIndex >= 0);
        assertTrue(nativeCommand.get(excludeIndex + 1).contains("netty-handler-"));
        assertEquals("^/META-INF/native-image/.*", nativeCommand.get(excludeIndex + 2));
        String directories = nativeCommand.stream()
            .filter(flag -> flag.startsWith("-H:ConfigurationFileDirectories="))
            .findFirst()
            .orElseThrow();
        assertTrue(directories.contains(Path.of("io.netty", "netty-handler", "4.1.80.Final").toString()));
        assertTrue(directories.contains(projectMetadataDir.toAbsolutePath().normalize().toString()));
    }

    @Test
    void addsProjectConfigResourcesToClasspathAndConfigurationDirectories() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["org.example:demo:1.0"]
            """);
        Path configDir = project.resolve("config");
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("application.toml"), "micronaut.application.name = \"demo\"\n");
        Files.createDirectories(configDir.resolve("nested"));
        Files.writeString(configDir.resolve("nested").resolve("extra.txt"), "hello\n");
        Path projectMetadataDir = configDir.resolve("META-INF/native-image/example/app");
        Files.createDirectories(projectMetadataDir);
        Files.writeString(projectMetadataDir.resolve("reachability-metadata.json"), "{}\n");
        Path dependencyJar = createJar(
            project.resolve("__pyronaut__/m2-repository/io/example/runtime-lib/1.0/runtime-lib-1.0.jar"),
            "META-INF/GRAALPY-VFS/micronaut-application/src/logback/__init__.py"
        );
        overwriteRuntimeManifest(project, List.of(dependencyJar.toString()));
        Path graalPyVfs = project.resolve("__pyronaut__").resolve("classes").resolve("META-INF").resolve("GRAALPY-VFS").resolve("micronaut-application");
        Files.createDirectories(graalPyVfs);
        Files.writeString(graalPyVfs.resolve("fileslist.txt"), "main.py\n");

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            createModuleMetadata(extractedRoot, "org.example", "demo", "1.0.0", Set.of("1.0"), true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        int classpathIndex = nativeCommand.indexOf("-cp");
        assertTrue(classpathIndex >= 0);
        assertTrue(nativeCommand.get(classpathIndex + 1).contains(configDir.toAbsolutePath().normalize().toString()));

        Path generatedDir = project.resolve("__pyronaut__").resolve("native-image-config");
        String resourceConfig = Files.readString(generatedDir.resolve("resource-config.json"));
        assertTrue(resourceConfig.contains("\\\\QMETA-INF/GRAALPY-VFS/micronaut-application/fileslist.txt\\\\E"));
        assertTrue(resourceConfig.contains("\\\\QMETA-INF/GRAALPY-VFS/micronaut-application/src/logback/__init__.py\\\\E"));
        assertFalse(resourceConfig.contains("\\\\Qapplication.toml\\\\E"));
        assertTrue(resourceConfig.contains("\\\\Qnested/extra.txt\\\\E"));

        String directories = nativeCommand.stream()
            .filter(flag -> flag.startsWith("-H:ConfigurationFileDirectories="))
            .findFirst()
            .orElseThrow();
        assertTrue(directories.contains(generatedDir.toAbsolutePath().normalize().toString()));
        assertTrue(directories.contains(projectMetadataDir.toAbsolutePath().normalize().toString()));
    }

    @Test
    void resolvesRelativeRuntimeManifestEntriesAgainstProjectDirectory() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["org.example:demo:1.0"]
            """);
        Path dependencyJar = createJar(
            project.resolve("__pyronaut__/m2-repository/org/example/demo/1.0/demo-1.0.jar")
        );
        overwriteRuntimeManifest(project, List.of("__pyronaut__/m2-repository/org/example/demo/1.0/demo-1.0.jar"));

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            createModuleMetadata(extractedRoot, "org.example", "demo", "1.0.0", Set.of("1.0"), true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        List<String> nativeCommand = executed.getFirst();
        int classpathIndex = nativeCommand.indexOf("-cp");
        assertTrue(classpathIndex >= 0);
        assertTrue(nativeCommand.get(classpathIndex + 1).contains(dependencyJar.toAbsolutePath().normalize().toString()));
    }

    @Test
    void skipsMetadataConfigurationWhenDisabledInPyproject() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["org.example:demo:1.0"]

            [tool.pyronaut.build.metadata]
            enabled = false
            """);

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("should not download when disabled");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(0, exit);
        assertEquals(1, executed.size());
        assertFalse(executed.getFirst().stream().anyMatch(flag -> flag.startsWith("-H:ConfigurationFileDirectories=")));
    }

    @Test
    void failsWhenMetadataDownloadFailsWithoutCache() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["org.example:demo:1.0"]
            """);

        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> 0;
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("download failed");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(8, exit);
    }

    @Test
    void verboseFlagIsForwardedToNativeImage() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["org.example:demo:1.0"]
            """);

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            createModuleMetadata(extractedRoot, "org.example", "demo", "1.0.0", Set.of("1.0"), true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute(
            "--project-dir",
            project.toString(),
            "--native-image-executable",
            "/tmp/native-image",
            "--verbose"
        );
        assertEquals(0, exit);

        assertEquals(1, executed.size());
        List<String> nativeCommand = executed.getFirst();
        assertTrue(nativeCommand.contains("--verbose"));
    }

    @Test
    void unmatchedArgsAreForwardedToNativeImage() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut]

            [tool.pyronaut.dependencies]
            runtime = ["org.example:demo:1.0"]
            """);

        List<List<String>> executed = new ArrayList<>();
        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> {
            executed.add(List.copyOf(command));
            return 0;
        };
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            createRequiredSchemas(extractedRoot);
            createModuleMetadata(extractedRoot, "org.example", "demo", "1.0.0", Set.of("1.0"), true);
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute(
            "--project-dir",
            project.toString(),
            "--native-image-executable",
            "/tmp/native-image",
            "--trace-object-instantiation=ch.qos.logback.classic.Logger",
            "--initialize-at-run-time",
            "io.netty.util.ResourceLeakDetector"
        );
        assertEquals(0, exit);

        assertEquals(1, executed.size());
        List<String> nativeCommand = executed.getFirst();
        assertTrue(nativeCommand.contains("--trace-object-instantiation=ch.qos.logback.classic.Logger"));
        assertTrue(nativeCommand.contains("--initialize-at-run-time"));
        assertTrue(nativeCommand.contains("io.netty.util.ResourceLeakDetector"));
    }

    @Test
    void reportsMalformedRepositoryUrlAsPreconditionFailure() throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            repository-url = "https://example.com/metadata with space.zip"
            """);

        var invoker = (PyronautNativeBuildMain.NativeImageInvoker) (command, workingDirectory) -> 0;
        var downloader = (PyronautNativeBuildMain.MetadataRepositoryDownloader) (source, extractedRoot) -> {
            throw new IOException("metadata must not be downloaded");
        };

        PyronautNativeBuildMain command = new PyronautNativeBuildMain(PythonProject.reader(), invoker, downloader);
        int exit = new CommandLine(command).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image");

        assertEquals(8, exit);
    }

    @Test
    void quotesArgumentFileEntriesForWhitespaceAndEscapes() {
        assertEquals("\"--no-fallback\"", PyronautNativeBuildMain.ProcessNativeImageInvoker.quoteArgumentFileEntry("--no-fallback"));
        assertEquals(
            "\"-H:Path=C:\\\\Users\\\\John Smith\\\\app\"",
            PyronautNativeBuildMain.ProcessNativeImageInvoker.quoteArgumentFileEntry("-H:Path=C:\\Users\\John Smith\\app")
        );
        assertEquals("\"say \\\"hi\\\"\"", PyronautNativeBuildMain.ProcessNativeImageInvoker.quoteArgumentFileEntry("say \"hi\""));
    }

    private Path prepareProject(String pyprojectContent) throws IOException {
        Path project = tempDir.resolve("project-" + System.nanoTime());
        Path pyronautDir = project.resolve("__pyronaut__");
        Path classesDir = pyronautDir.resolve("classes");
        Files.createDirectories(classesDir);
        Files.createDirectories(pyronautDir);
        Files.writeString(project.resolve("pyproject.toml"), pyprojectContent);
        Files.writeString(pyronautDir.resolve("resolved-runtime-dependencies"), "/tmp/runtime.jar\n");
        return project;
    }

    private static void overwriteRuntimeManifest(Path project, List<String> entries) throws IOException {
        Path manifest = project.resolve("__pyronaut__").resolve("resolved-runtime-dependencies");
        Files.writeString(manifest, String.join("\n", entries) + "\n");
    }

    private static void createRequiredSchemas(Path repositoryRoot) throws IOException {
        Path schemasDir = repositoryRoot.resolve("schemas");
        Files.createDirectories(schemasDir);
        Files.writeString(schemasDir.resolve("library-and-framework-list-schema-v1.0.0.json"), "{}\n");
        Files.writeString(schemasDir.resolve("metadata-library-index-schema-v2.0.0.json"), "{}\n");
        Files.writeString(repositoryRoot.resolve("index.json"), "[]\n");
    }

    private static void createModuleMetadata(Path repositoryRoot,
                                             String group,
                                             String artifact,
                                             String metadataVersion,
                                             Set<String> testedVersions,
                                             boolean latest) throws IOException {
        createModuleMetadata(repositoryRoot, group, artifact, metadataVersion, testedVersions, latest, false);
    }

    private static void createModuleMetadata(Path repositoryRoot,
                                             String group,
                                             String artifact,
                                             String metadataVersion,
                                             Set<String> testedVersions,
                                             boolean latest,
                                             boolean override) throws IOException {
        String module = group + ":" + artifact;
        String relativeModuleDir = group + "/" + artifact;

        Path rootIndex = repositoryRoot.resolve("index.json");
        String rootEntry = """
            {
              \"module\": \"%s\",
              \"directory\": \"%s\"
            }
            """.formatted(module, relativeModuleDir).trim();
        appendJsonArrayEntry(rootIndex, rootEntry);

        Path moduleDir = repositoryRoot.resolve(relativeModuleDir);
        Files.createDirectories(moduleDir.resolve(metadataVersion));

        String tested = testedVersions.stream()
            .sorted()
            .map(version -> "\"" + version + "\"")
            .reduce((a, b) -> a + ", " + b)
            .orElse("");
        String moduleIndexEntry = """
            {
              \"module\": \"%s\",
              \"metadata-version\": \"%s\",
              \"tested-versions\": [%s],
              \"latest\": %s,
              \"override\": %s
            }
            """.formatted(module, metadataVersion, tested, latest, override).trim();
        appendJsonArrayEntry(moduleDir.resolve("index.json"), moduleIndexEntry);

        Files.writeString(moduleDir.resolve(metadataVersion).resolve("reachability-metadata.json"), "{}\n");
    }

    private static void appendJsonArrayEntry(Path file, String jsonObject) throws IOException {
        if (!Files.exists(file)) {
            Files.writeString(file, "[\n" + jsonObject + "\n]\n");
            return;
        }
        String existing = Files.readString(file).trim();
        if (existing.equals("[]")) {
            Files.writeString(file, "[\n" + jsonObject + "\n]\n");
            return;
        }
        int closing = existing.lastIndexOf(']');
        String prefix = existing.substring(0, closing).trim();
        if (prefix.endsWith("[")) {
            Files.writeString(file, "[\n" + jsonObject + "\n]\n");
            return;
        }
        Files.writeString(file, prefix + ",\n" + jsonObject + "\n]\n");
    }

    private static Path createJar(Path jar, String... entries) throws IOException {
        Files.createDirectories(jar.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (String entry : entries) {
                zip.putNextEntry(new ZipEntry(entry));
                zip.write(new byte[0]);
                zip.closeEntry();
            }
        }
        return jar;
    }

    private static Path createJarWithPom(Path jar, String group, String artifact, String version) throws IOException {
        createJar(jar);
        Files.writeString(jar.resolveSibling(artifact + "-" + version + ".pom"), """
            <project>
              <groupId>%s</groupId>
              <artifactId>%s</artifactId>
              <version>%s</version>
            </project>
            """.formatted(group, artifact, version));
        return jar;
    }

    @Test
    void preservesUserLogbackJarsAndRejectsUnsafeMetadataUrlsAndParentInheritedPom(@TempDir Path root) throws Exception {
        Path project = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            repository-url = "http://evil.example.com/repo.zip"
            """);
        overwriteRuntimeManifest(project, List.of());
        PyronautNativeBuildMain failing = new PyronautNativeBuildMain(
            PythonProject.reader(),
            (cmd, dir) -> 0,
            (uri, dir) -> {
                throw new IOException("must not download");
            }
        );
        assertEquals(8, new CommandLine(failing).execute("--project-dir", project.toString(), "--native-image-executable", "/tmp/native-image"));

        Path disabled = prepareProject("""
            [project]
            name = "demo"

            [tool.pyronaut.build.metadata]
            enabled = false
            """);
        Path userLogback = createJarWithPomParent(
            disabled.resolve(".m2/repository/net/logstash/logback/logstash-logback-encoder/8.0/logstash-logback-encoder-8.0.jar"),
            "net.logstash.logback",
            "logstash-logback-encoder",
            "8.0"
        );
        overwriteRuntimeManifest(disabled, List.of(userLogback.toString()));
        List<List<String>> executed = new ArrayList<>();
        PyronautNativeBuildMain ok = new PyronautNativeBuildMain(
            PythonProject.reader(),
            (cmd, dir) -> {
                executed.add(List.copyOf(cmd));
                return 0;
            },
            (uri, dir) -> {
            }
        );
        assertEquals(0, new CommandLine(ok).execute("--project-dir", disabled.toString(), "--native-image-executable", "/tmp/native-image"));
        String cp = executed.getFirst().get(executed.getFirst().indexOf("-cp") + 1);
        assertTrue(cp.contains("logstash-logback-encoder-8.0.jar"), cp);
    }

    private static Path createJarWithPomParent(Path jar, String group, String artifact, String version) throws IOException {
        createJar(jar);
        Files.writeString(jar.resolveSibling(artifact + "-" + version + ".pom"), """
            <project>
              <parent>
                <groupId>%s</groupId>
                <artifactId>parent-pom</artifactId>
                <version>%s</version>
              </parent>
              <artifactId>%s</artifactId>
            </project>
            """.formatted(group, version, artifact));
        return jar;
    }
}
