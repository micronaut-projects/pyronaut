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

import io.micronaut.pyronaut.resolve.InstallScope;
import io.micronaut.pyronaut.resolve.ProjectDependencies;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the command takes a resolution of the dependencies to still stand by.
 */
class MicronautMainTest {

    @TempDir
    Path directory;

    @Test
    void whatIsPackagedChangesWithALinkedLibraryEditedInPlace() throws IOException {
        Path classes = Files.createDirectories(directory.resolve("library/classes"));
        Path resource = Files.writeString(classes.resolve("logback.xml"), "<configuration/>");
        String before = BuildCommand.classpathState(List.of(classes));

        Files.writeString(resource, "<configuration debug=\"true\"/>");
        Files.setLastModifiedTime(resource, java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(resource).toMillis() + 2000));

        assertNotEquals(before, BuildCommand.classpathState(List.of(classes)));
    }

    @Test
    void aJarWrittenAgainWhereItWasChangesTheStateOfTheJars() throws IOException {
        Path jar = directory.resolve("repository/io/micronaut/micronaut-typescript-compile/1.0.0-SNAPSHOT/compile.jar");
        Files.createDirectories(jar.getParent());
        Files.write(jar, new byte[] {1, 2, 3});
        Path classpath = Files.writeString(directory.resolve("build.classpath"), jar + "\n");
        String before = NpmModuleBuilder.jarsState(classpath);

        Files.write(jar, new byte[] {1, 2, 3, 4});
        Files.setLastModifiedTime(jar, FileTime.fromMillis(Files.getLastModifiedTime(jar).toMillis() + 2000));

        assertNotEquals(before, NpmModuleBuilder.jarsState(classpath));
        assertEquals(NpmModuleBuilder.jarsState(classpath), NpmModuleBuilder.jarsState(classpath));
    }

    @Test
    void aTestFileThatIsAddedChangesTheStateOfTheSources() throws IOException {
        Path tests = Files.createDirectories(directory.resolve("watched/test"));
        Files.writeString(tests.resolve("first.test.ts"), "import { expect } from 'vitest';\n");
        long before = DevAndTestRunner.sourcesState(java.util.Set.of(tests));

        Files.writeString(tests.resolve("second.test.ts"), "import dayjs from 'dayjs';\n");

        assertNotEquals(before, DevAndTestRunner.sourcesState(java.util.Set.of(tests)));

        // an edit of a file older than another, whose time is ahead of the clock, is a change as well
        Path ahead = tests.resolve("second.test.ts");
        Files.setLastModifiedTime(ahead, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 86_400_000L));
        Path first = tests.resolve("first.test.ts");
        Files.setLastModifiedTime(first, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 60_000L));
        long edited = DevAndTestRunner.sourcesState(java.util.Set.of(tests));
        Files.writeString(first, "import { expect } from 'vitest';\nimport kit from 'test-kit';\n");
        assertNotEquals(edited, DevAndTestRunner.sourcesState(java.util.Set.of(tests)));
        assertEquals(DevAndTestRunner.sourcesState(java.util.Set.of(tests)), DevAndTestRunner.sourcesState(java.util.Set.of(tests)));
    }

    @Test
    void aCompilationThatFailedOfItselfReportedNoErrorOfTheSources() {
        assertTrue(TypeScriptCompiler.sourceErrorsOnly(List.of("src/app/books.ts(3,5): error TS2304: Cannot find name 'shelf'.")));
        assertTrue(TypeScriptCompiler.sourceErrorsOnly(List.of("error: The bean has no constructor")));
        assertTrue(TypeScriptCompiler.sourceErrorsOnly(List.of("app/books.ts:3: The decorator is not allowed here")));
        // the compile tool names a source by its absolute path, with a drive on Windows
        for (String file : List.of("C:\\work\\src\\books.ts", "c:/my work/src/books.ts", "/home/my work/src/books.ts", "src/shelf:old/books.ts", "/work/12:30/books.ts", "/work/Chapter 1: Introduction/books.ts")) {
            assertTrue(TypeScriptCompiler.sourceErrorsOnly(List.of(file + "(3,5): TS2304: Cannot find name 'shelf'.")), file);
            assertTrue(TypeScriptCompiler.sourceErrorsOnly(List.of(file + ":3: The decorator is not allowed here")), file);
        }
        assertFalse(TypeScriptCompiler.sourceErrorsOnly(List.of("Note: C:\\work\\src\\books.ts(3,5): looked at")));
        assertFalse(TypeScriptCompiler.sourceErrorsOnly(List.of("Note: src/books.ts:3: looked at")));
        assertFalse(TypeScriptCompiler.sourceErrorsOnly(List.of("warning: src/books.ts:3: looked at")));
        assertFalse(TypeScriptCompiler.sourceErrorsOnly(List.of("    at app.Books.read(Books.java:3)")));
        assertFalse(TypeScriptCompiler.sourceErrorsOnly(List.of()));
        assertFalse(TypeScriptCompiler.sourceErrorsOnly(List.of("Exception in thread \"main\" java.lang.IllegalStateException: no compiler service",
            "src/app/books.ts(3,5): error TS2304: Cannot find name 'shelf'.")));
        assertFalse(TypeScriptCompiler.sourceErrorsOnly(List.of("Error: Could not find or load main class io.micronaut.typescript.tool.TypeScriptCompile")));

        // a failure of the tool after as many errors of the sources as are kept is kept still
        List<String> said = new java.util.ArrayList<>();
        for (int i = 0; i < TypeScriptCompiler.MAX_HEARD_LINES + 5; i++) {
            TypeScriptCompiler.hear(said, "src/app/books.ts(" + i + ",5): error TS2304: Cannot find name 'shelf'.");
        }
        TypeScriptCompiler.hear(said, "Exception in thread \"main\" java.lang.OutOfMemoryError: Java heap space");
        TypeScriptCompiler.hear(said, "src/app/books.ts(1,1): error TS2304: Cannot find name 'late'.");
        assertEquals(TypeScriptCompiler.MAX_HEARD_LINES + 1, said.size());
        assertFalse(TypeScriptCompiler.sourceErrorsOnly(said));
    }

    @Test
    void whatAResolutionChangedInTheLockIsTold() {
        Map<InstallScope, List<Path>> none = Map.of();
        assertEquals(Optional.empty(), MicronautMain.lockChanged(new ProjectDependencies.Resolved(none, List.of(), List.of(), List.of()), true));
        assertEquals(Optional.of("micronaut.lock written: 2 artifacts"),
            MicronautMain.lockChanged(new ProjectDependencies.Resolved(none, List.of("a:a:jar:1", "a:a:pom:1"), List.of(), List.of()), false));
        assertEquals(Optional.of("micronaut.lock updated: 1 artifact added"),
            MicronautMain.lockChanged(new ProjectDependencies.Resolved(none, List.of("a:a:jar:1"), List.of(), List.of()), true));
        assertEquals(Optional.of("micronaut.lock updated: 2 artifacts added, 1 artifact removed, 1 snapshot published again"),
            MicronautMain.lockChanged(new ProjectDependencies.Resolved(none, List.of("a:a:jar:1", "a:a:pom:1"), List.of("b:b:jar:1"), List.of("c:c:jar:1-SNAPSHOT")), true));
    }

    @Test
    void anOptionThatWritesTheLockAnewIsNotOneThatLeavesIt() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"sync", "--update", "--locked"}))
            .getMessage().contains("name one of them"));
        assertTrue(MicronautMain.Options.parse(new String[] {"sync", "--update"}).update());
        assertTrue(MicronautMain.Options.parse(new String[] {"sync", "--locked"}).locked());
    }

    @Test
    void aWarningIsOfThePackageItNamesFirst() {
        assertEquals("zod", MicronautMain.warned("warning: zod: /node_modules/zod/index.js imports modules of Node.js the run time does not have (fs)"));
        assertEquals("@acme/kit", MicronautMain.warned("warning: @acme/kit: /node_modules/@acme/kit/a.js imports modules"));
        // a package whose name another starts with is another package
        assertNotEquals(MicronautMain.warned("warning: zod-core: x"), MicronautMain.warned("warning: zod: x"));

        // Of a package that needs modules of Node.js the command says the line of the package, and the lines of its
        // files to whoever traces it; of a package the project did not ask for, as Vitest, neither
        java.util.Set<String> heard = java.util.Set.of("hashes");
        String needs = "needs: hashes: needs modules of Node.js the run time does not have (crypto) in 1 file. What of the package uses them fails.";
        String file = "warning: hashes: /node_modules/hashes/index.js requires modules of Node.js the run time does not have (crypto): the file fails when it runs";
        assertEquals("[micronaut] The npm package hashes needs modules of Node.js the run time does not have (crypto) in 1 file. What of the package uses them fails.",
            MicronautMain.said(needs, heard, false));
        assertEquals(null, MicronautMain.said(file, heard, false));
        assertEquals(file, MicronautMain.said(file, heard, true));
        assertEquals(null, MicronautMain.said(needs.replace("hashes", "vitest"), heard, true));
        assertEquals(null, MicronautMain.said(file.replace("hashes", "vitest"), heard, true));
        // what the tool says of anything else is said as it is
        String other = "warning: hashes: /node_modules/hashes/a.js requires the ECMAScript module ./b.mjs inside a block";
        assertEquals(other, MicronautMain.said(other, heard, false));
        assertEquals("Left out x", MicronautMain.said("Left out x", heard, false));
        assertEquals("no package", MicronautMain.warned("warning: no package"));
    }

    @Test
    void theSourcesOfTheTestsAreWrittenAsAPropertiesFileIsRead() throws IOException {
        String key = "shop.b\u00fccher_test";
        String value = "test/shop/b\u00fccher: one = two.test.ts";
        Path file = directory.resolve("sources.properties");
        Files.writeString(file, TestSources.property(key, true) + "=" + TestSources.property(value, false) + "\n"
            + TestSources.property("a b:c=d#e!f", true) + "=" + TestSources.property(" led by a space \\ and a backslash", false) + "\n", java.nio.charset.StandardCharsets.ISO_8859_1);
        java.util.Properties read = new java.util.Properties();
        try (java.io.InputStream in = Files.newInputStream(file)) {
            read.load(in);
        }
        assertEquals(value, read.getProperty(key));
        assertEquals(" led by a space \\ and a backslash", read.getProperty("a b:c=d#e!f"));
        assertEquals(2, read.size());
    }

    @Test
    void aFileIsWrittenWholeAndTheCommandIsToldFromAnotherBuildOfIt() throws IOException {
        Path file = directory.resolve("state/resolved/runtime.classpath");
        MicronautMain.write(file, "one\n");
        MicronautMain.write(file, "two\n");
        assertEquals("two\n", Files.readString(file));
        try (java.util.stream.Stream<Path> left = Files.list(file.getParent())) {
            assertEquals(List.of(file), left.toList());
        }
        assertTrue(MicronautMain.installed().lines().count() > 0);
        assertEquals(MicronautMain.installed(), MicronautMain.installed());
    }

    @Test
    void theArtifactsOfAResolutionAreToldByTheirSizeAndTime() throws IOException {
        Path first = Files.writeString(directory.resolve("first.jar"), "one");
        Path second = Files.writeString(directory.resolve("second.jar"), "two");
        Path runtime = Files.write(directory.resolve("runtime.classpath"), List.of(first.toString(), second.toString()));
        Path test = Files.write(directory.resolve("test.classpath"), List.of(first.toString(), second.toString(), ""));
        List<Path> lists = List.of(runtime, test);

        String resolved = MicronautMain.artifacts(lists);
        assertEquals(resolved, MicronautMain.artifacts(lists));
        // an artifact that two scopes list is told once
        assertEquals(2, resolved.lines().count());

        // one that was replaced
        Files.writeString(second, "another");
        String replaced = MicronautMain.artifacts(lists);
        assertNotEquals(resolved, replaced);
        // and one that is gone
        Files.delete(first);
        String deleted = MicronautMain.artifacts(lists);
        assertNotEquals(replaced, deleted);
        assertTrue(deleted.contains(first + " missing"), deleted);
    }

    @Test
    void theLauncherOfDevelopmentModeHasWhatTheProjectNamesForItsBuild() {
        Path repository = directory.resolve("repository");
        Path core = repository.resolve("io/micronaut/micronaut-core/5.3.0/micronaut-core-5.3.0.jar");
        Path older = repository.resolve("io/micronaut/micronaut-core/5.2.0/micronaut-core-5.2.0.jar");
        Path processor = repository.resolve("io/micronaut/data/micronaut-data-processor/5.2.4/micronaut-data-processor-5.2.4.jar");
        Path modules = directory.resolve("npm/main");

        // the visitors of a compilation are those of the class path the launcher has: what the application runs with
        // comes first, and an artifact that is there in another version is not there twice
        assertEquals(List.of(modules, core, processor), MicronautMain.withBuildScope(List.of(modules, core), List.of(older, processor, modules)));
        assertEquals(List.of(core), MicronautMain.withBuildScope(List.of(core), List.of()));
        // and one with a classifier of its own is another artifact, in the same version or another, as a snapshot too
        Path example = repository.resolve("com/example/example/1.0/example-1.0.jar");
        Path exampleProcessor = repository.resolve("com/example/example/1.0/example-1.0-processor.jar");
        Path snapshot = repository.resolve("com/example/tool/1.1-SNAPSHOT/tool-1.1-20261209.101500-3.jar");
        Path snapshotProcessor = repository.resolve("com/example/tool/1.1-SNAPSHOT/tool-1.1-20261209.101500-3-processor.jar");
        Path olderSnapshot = repository.resolve("com/example/tool/1.0-SNAPSHOT/tool-1.0-SNAPSHOT.jar");
        assertEquals(List.of(example, snapshot, exampleProcessor, snapshotProcessor),
            MicronautMain.withBuildScope(List.of(example, snapshot), List.of(exampleProcessor, example, olderSnapshot, snapshotProcessor)));
    }

    @Test
    void theSourcesOnAnotherDriveThanTheTestsAreNamedWhole() throws IOException {
        // a path of another file system has another root, as one of another drive of Windows has
        try (FileSystem other = FileSystems.newFileSystem(directory.resolve("other.zip"), Map.of("create", "true"))) {
            Path project = directory.resolve("shop");
            String configuration = MicronautMain.testConfiguration(project.resolve("test"), other.getPath("/work/src"),
                project.resolve(".micronaut/work/test/tsconfig.editor.json"));
            Object read = Json.parse(configuration);
            assertEquals(List.of(".", "/work/src", "../.micronaut/work/test/.micronaut/types"), ((Map<?, ?>) read).get("include"));
            assertEquals(List.of(".", "/work/src"), ((Map<?, ?>) ((Map<?, ?>) read).get("compilerOptions")).get("rootDirs"));

            // the tests of such a project may have a configuration of their own, which stays
            Path own = Files.writeString(Files.createDirectories(project.resolve("test")).resolve("tsconfig.json"), "{ \"include\": [\"fixtures\"] }");
            Path written = project.resolve(".micronaut/editor/test-tsconfig.json");
            EditorConfiguration.writeTestConfiguration(own, configuration, written);
            assertEquals("{ \"include\": [\"fixtures\"] }", Files.readString(own));
            assertFalse(Files.exists(written));
            Files.delete(own);
            EditorConfiguration.writeTestConfiguration(own, configuration, written);
            assertEquals(configuration, Files.readString(own));
        }
    }

    @Test
    void theTestsHaveAConfigurationOfTheirOwnForAnEditor() {
        Path project = directory.resolve("shop");
        // an editor takes the tsconfig.json nearest to a file: that of the tests names what the tests are compiled
        // against, and the sources of the application themselves
        assertEquals("""
            {
              "extends": "../.micronaut/work/test/tsconfig.editor.json",
              "compilerOptions": {
                "rootDirs": [".", "../src"]
              },
              "include": [".", "../src", "../.micronaut/work/test/.micronaut/types"]
            }
            """, MicronautMain.testConfiguration(project.resolve("test"), project.resolve("src"), project.resolve(".micronaut/work/test/tsconfig.editor.json")));
        // a directory named as every file system allows is named as it is, in JSON
        String sources = "src of the shop's 'café'";
        Object read = Json.parse(MicronautMain.testConfiguration(project.resolve("test"), project.resolve(sources),
            project.resolve(".micronaut/work/test/tsconfig.editor.json")));
        assertEquals(List.of(".", "../" + sources), ((Map<?, ?>) ((Map<?, ?>) read).get("compilerOptions")).get("rootDirs"));
        assertEquals(List.of(".", "../" + sources, "../.micronaut/work/test/.micronaut/types"), ((Map<?, ?>) read).get("include"));
        assertEquals("../.micronaut/work/test/tsconfig.editor.json", ((Map<?, ?>) read).get("extends"));
        // and what JSON escapes, which a directory on Linux or macOS may be named with but one on Windows may not, is
        // escaped: the configuration is JSON still
        for (String named : List.of("src \"quoted\"", "back\\slash", "tab\t", "line\nbreak", "bell\u0007")) {
            assertEquals(named, Json.parse(Json.quote(named)), named);
        }
    }

    @Test
    void theTestsAreWatchedByTheOptionPyronautHasForIt() {
        for (String option : List.of("--watch", "-w", "-t")) {
            assertTrue(MicronautMain.Options.parse(new String[] {"test", option}).watch(), option);
        }
        assertFalse(MicronautMain.Options.parse(new String[] {"test"}).watch());
    }

    @Test
    void cliOptionsHandleHelpWithFlagsPreSubcommandProjectDirInspectBoundsAndShellQuotes() throws IOException {
        assertEquals("help", CliOptions.parse(new String[] {"test", "--coverage", "--name", "foo", "--help"}).command());
        assertEquals("help", CliOptions.parse(new String[] {"dev", "--all", "-h"}).command());

        assertEquals(List.of("info", "--project-dir", "/tmp/app"),
            CliOptions.normalizeSubcommand(new String[] {"--project-dir", "/tmp/app", "info"}));
        assertEquals(List.of("upgrade", "--dry-run", "--project-dir", "/tmp/app"),
            CliOptions.normalizeSubcommand(new String[] {"--project-dir=/tmp/app", "upgrade", "--dry-run"}));
        assertThrows(IllegalArgumentException.class, () -> CliOptions.normalizeSubcommand(new String[] {"--project-dir"}));

        assertEquals(65535, CliOptions.parse(new String[] {"dev", "--inspect-brk=65535"}).inspect());
        assertThrows(IllegalArgumentException.class, () -> CliOptions.parse(new String[] {"dev", "--inspect=0"}));
        assertThrows(IllegalArgumentException.class, () -> CliOptions.parse(new String[] {"dev", "--inspect=70000"}));

        assertEquals(List.of("-Dmsg=hello world", "-Dalt=single quoted", "-Xmx1g"),
            CliOptions.splitShellArgs("-Dmsg=\"hello world\" -Dalt='single quoted' -Xmx1g"));
        // a backslash before an ordinary character is one, as in a path of Windows
        assertEquals(List.of("-Dconfig=C:\\work\\app", "-Dname=a b", "-Dq=\"", "-Dslash=\\"),
            CliOptions.splitShellArgs("-Dconfig=C:\\work\\app -Dname=a\\ b -Dq=\\\" -Dslash=\\\\"));

        // create takes --project-dir as the directory the project is created in, after the name or before it
        assertEquals(List.of("create", "shop", "--project-dir", "/tmp/apps"),
            CliOptions.normalizeSubcommand(new String[] {"--project-dir", "/tmp/apps", "create", "shop"}));
        assertEquals(List.of("create", "--minimal", "shop", "--project-dir", "/tmp/apps"),
            CliOptions.normalizeSubcommand(new String[] {"--project-dir=/tmp/apps", "create", "--minimal", "shop"}));
        CreateCommand.Request created = CreateCommand.Request.parse(List.of("--minimal", "shop", "--project-dir", directory.resolve("apps").toString()));
        assertEquals("shop", created.name());
        assertEquals(directory.resolve("apps/shop").toAbsolutePath().normalize(), created.directory());
        assertEquals(Path.of("shop").toAbsolutePath().normalize(), CreateCommand.Request.parse(List.of("shop")).directory());
    }

    @Test
    void hardensDotEnvArgfileNativeImageWinExeFileRepoUriAndCacheFingerprints() throws IOException {
        Files.writeString(directory.resolve(".env"), """
            APP_NAME=shop
            JAVA_TOOL_OPTIONS=-javaagent:evil.jar
            _JAVA_OPTIONS=-Xmx1m
            JDK_JAVA_OPTIONS=-ea
            LD_PRELOAD=/tmp/lib.so
            DYLD_INSERT_LIBRARIES=/tmp/lib.dylib
            """);
        java.util.Map<String, String> env = new java.util.LinkedHashMap<>();
        JvmCommand.applyDotEnv(env, directory);
        assertEquals(java.util.Map.of("APP_NAME", "shop"), env);

        assertEquals(directory.resolve("repo").normalize(), DependencySync.resolveRepositoryPath(directory, "file:./repo"));
        assertThrows(IllegalArgumentException.class, () -> DependencySync.metadataVersion(
            new io.micronaut.pyronaut.config.model.ProjectModel.Metadata(true, "../escape", null, List.of())));

        // JvmCommand writes @argfile with quoted arguments so Windows CLI limits are avoided
        Path argsFile = directory.resolve("compile.args");
        io.micronaut.pyronaut.toolchain.Jdk fixtureJdk = new io.micronaut.pyronaut.toolchain.Jdk(directory, "25", "25");
        JvmCommand jvm = new JvmCommand(true, false, fixtureJdk);
        List<String> argCmd = jvm.javaWithArgsFile(List.of(directory.resolve("a.jar")),
            List.of("-Dslf4j.internal.verbosity=ERROR", "--classpath", directory.resolve("b c.jar").toString()), argsFile);
        // bin/java.exe on Windows
        assertEquals(List.of(fixtureJdk.java().toString(), "--enable-native-access=ALL-UNNAMED",
            "--sun-misc-unsafe-memory-access=allow", "@" + argsFile), argCmd);
        String argsText = Files.readString(argsFile);
        assertTrue(argsText.contains("-cp\n\""), argsText);
        assertTrue(argsText.contains("b c.jar"), argsText);

        Path winBin = Files.createDirectories(directory.resolve("graal/bin"));
        Files.writeString(winBin.resolve("native-image.cmd"), "");
        Files.writeString(winBin.resolve("native-image.exe"), "");
        assertEquals(winBin.resolve("native-image.exe"), BuildCommand.resolveNativeImage(winBin, true));

        // Build fingerprint changes when runtime JAR changes
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"app\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.6\" } }");
        Files.createDirectories(directory.resolve("src"));
        Files.createDirectories(directory.resolve("test"));
        Files.createDirectories(directory.resolve(".micronaut/resolved"));
        Files.writeString(directory.resolve(".micronaut/resolved/build.classpath"), "");
        Project project = Project.load(directory);
        Libraries libs = Libraries.of(project);

        // NpmModuleBuilder fingerprints worked local symlinks by contents while treating .pnpm store links stably
        Path pnpmTarget = Files.createDirectories(directory.resolve("node_modules/.pnpm/zod@1.0/node_modules/zod"));
        Files.writeString(pnpmTarget.resolve("package.json"), "{ \"name\": \"zod\", \"version\": \"1.0.0\" }");
        Files.createSymbolicLink(directory.resolve("node_modules/zod"), pnpmTarget);
        Path workedTarget = Files.createDirectories(directory.resolve("worked-pkg"));
        Path workedIndex = Files.writeString(workedTarget.resolve("index.js"), "v1");
        Files.writeString(workedTarget.resolve("package.json"), "{ \"name\": \"worked-pkg\", \"version\": \"1.0.0\" }");
        Files.createSymbolicLink(directory.resolve("node_modules/worked-pkg"), workedTarget);
        String npm1 = NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg"));
        assertEquals(npm1, NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg")));
        Files.writeString(workedIndex, "v2-updated");
        assertNotEquals(npm1, NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg")));
        // what a worked package exports from its dist is part of it
        Path built = Files.writeString(Files.createDirectories(workedTarget.resolve("dist")).resolve("index.js"), "built v1");
        String npm2 = NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg"));
        Files.writeString(built, "built v2, rebuilt");
        assertNotEquals(npm2, NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg")));
        // a file of it that is a link, by where it leads: another file of the same size and time is a change
        Path first = Files.writeString(directory.resolve("first.js"), "same");
        Path second = Files.writeString(directory.resolve("second.js"), "same");
        Files.setLastModifiedTime(second, Files.getLastModifiedTime(first));
        Path linked = Files.createSymbolicLink(workedTarget.resolve("linked.js"), first);
        String npm4 = NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg"));
        assertEquals(npm4, NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg")));
        Files.delete(linked);
        Files.createSymbolicLink(linked, second);
        assertNotEquals(npm4, NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg")));
        // and what is installed in its own node_modules, by what the package manager wrote there
        Path ownModules = Files.createDirectories(workedTarget.resolve("node_modules"));
        String npm5 = NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg"));
        Files.writeString(ownModules.resolve(".package-lock.json"), "{}");
        assertNotEquals(npm5, NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg")));
        // a node_modules of it that is a link, by where it leads, though no package manager wrote in either
        Files.delete(ownModules.resolve(".package-lock.json"));
        Files.delete(ownModules);
        Path modulesA = Files.createDirectories(directory.resolve("modules-a"));
        Path modulesB = Files.createDirectories(directory.resolve("modules-b"));
        Files.createSymbolicLink(ownModules, modulesA);
        String npm6 = NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg"));
        Files.delete(ownModules);
        Files.createSymbolicLink(ownModules, modulesB);
        assertNotEquals(npm6, NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg")));
        // a link that leads nowhere, by where it was to lead
        Path dangling = Files.createSymbolicLink(workedTarget.resolve("gone.js"), directory.resolve("gone-1.js"));
        String npm7 = NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg"));
        Files.delete(dangling);
        Files.createSymbolicLink(dangling, directory.resolve("gone-2.js"));
        assertNotEquals(npm7, NpmModuleBuilder.installedPackages(project, List.of("zod", "worked-pkg")));
        Files.delete(dangling);
        // what the package manager wrote is read in each node_modules it installed in, not in the joined one
        Path libraryModules = Files.createDirectories(directory.resolve("library/node_modules"));
        Path joined = Files.createDirectories(directory.resolve(".micronaut/npm/main-node_modules"));
        List<Path> roots = List.of(directory.resolve("node_modules"), libraryModules);
        String npm3 = NpmModuleBuilder.installedPackages(project, joined, roots, List.of("zod"));
        Files.writeString(libraryModules.resolve(".package-lock.json"), "{}");
        assertNotEquals(npm3, NpmModuleBuilder.installedPackages(project, joined, roots, List.of("zod")));

        Path jarDep = Files.writeString(directory.resolve("dep.jar"), "v1");
        Path runtimeList = Files.writeString(directory.resolve("rt.classpath"), jarDep + "\n");
        String fp1 = BuildCommand.buildFingerprint("fat-jar", directory.resolve("dist/app.jar"), project, libs, List.of(), runtimeList);
        Files.writeString(jarDep, "v2-modified");
        String fp2 = BuildCommand.buildFingerprint("fat-jar", directory.resolve("dist/app.jar"), project, libs, List.of(), runtimeList);
        assertNotEquals(fp1, fp2);
        // a class of a linked library written again in place changes neither the size nor the time of its directory
        Path libraryClasses = Files.createDirectories(directory.resolve("linked/classes/demo"));
        Path compiled = Files.writeString(libraryClasses.resolve("Greeter.class"), "v1");
        Files.writeString(runtimeList, jarDep + "\n" + libraryClasses.getParent() + "\n");
        String fp3 = BuildCommand.buildFingerprint("fat-jar", directory.resolve("dist/app.jar"), project, libs, List.of(), runtimeList);
        Files.writeString(compiled, "v2");
        Files.setLastModifiedTime(compiled, java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(compiled).toMillis() + 2000));
        assertNotEquals(fp3, BuildCommand.buildFingerprint("fat-jar", directory.resolve("dist/app.jar"), project, libs, List.of(), runtimeList));

        // Pattern selection supports wildcards and .tsx/.mts/.cts test extensions
        Files.writeString(directory.resolve("test/view.test.tsx"), "");
        assertEquals(List.of("*service*", "view_test"), MicronautMain.testPatterns(project, List.of("*service*", "test/view.test.tsx")));
    }
    @Test
    void aPackageALibraryHasInstalledForItselfIsReadFromItsNodeModules() throws IOException {
        Path own = directory.resolve("app/node_modules");
        installed(own, "zod", "4.1.0");
        Path library = directory.resolve("library");
        installed(library.resolve("node_modules"), "dayjs", "1.11.13");
        Path other = directory.resolve("other");
        installed(other.resolve("node_modules"), "zod", "4.1.0");

        assertEquals(List.of(own, library.resolve("node_modules")),
            NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("zod", "^4.0.0", "dayjs", "^1.11.0"))).roots());
        // a library whose packages npm put beside the application's adds nothing
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(other, ranges("zod", "^4.1.0"))).roots());
    }

    @Test
    void aPackageTheApplicationHasInAVersionOutOfTheRangeOfALibraryIsRefusedWithBoth() throws IOException {
        Path own = directory.resolve("app/node_modules");
        installed(own, "zod", "4.0.0");
        Path library = directory.resolve("library");
        installed(library.resolve("node_modules"), "zod", "4.5.1");

        // the same major version, and yet the library compiled against what 4.5 added
        IllegalStateException refused = assertThrows(IllegalStateException.class,
            () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("zod", "^4.5.0"))));
        assertTrue(refused.getMessage().contains("zod is 4.0.0 in " + own.resolve("zod")), refused.getMessage());
        assertTrue(refused.getMessage().contains("library in " + library + " depends on it in ^4.5.0"), refused.getMessage());
        assertTrue(refused.getMessage().contains("4.5.1 in " + library.resolve("node_modules/zod")), refused.getMessage());

        // a version in the range of the library is the one it is given
        installed(own, "zod", "4.6.0");
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("zod", "^4.5.0"))).roots());
        // and one the library has no copy of its own of is held to its range all the same
        Path bare = Files.createDirectories(directory.resolve("bare"));
        assertThrows(IllegalStateException.class, () -> NpmModuleBuilder.npmRoots(own, Map.of(bare, ranges("zod", "^3.0.0"))));
    }

    @Test
    void aPackageTwoLibrariesHaveInVersionsTheOtherDoesNotAcceptIsRefused() throws IOException {
        // the application has no copy: the first library's is the one both are given
        Path own = Files.createDirectories(directory.resolve("app/node_modules"));
        Path first = directory.resolve("first");
        installed(first.resolve("node_modules"), "zod", "3.24.2");
        Path second = directory.resolve("second");
        installed(second.resolve("node_modules"), "zod", "4.1.0");
        Map<Path, Map<String, String>> libraries = new LinkedHashMap<>();
        libraries.put(first, ranges("zod", "^3.24.0"));
        libraries.put(second, ranges("zod", "^4.0.0"));

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> NpmModuleBuilder.npmRoots(own, libraries));
        assertTrue(refused.getMessage().contains("zod is 3.24.2 in " + first.resolve("node_modules/zod")), refused.getMessage());
        assertTrue(refused.getMessage().contains("library in " + second + " depends on it in ^4.0.0"), refused.getMessage());

        // a version of the first that the second accepts is the one both are given
        libraries.put(second, ranges("zod", "^3.20.0 || ^4.0.0"));
        assertEquals(List.of(own, first.resolve("node_modules")), NpmModuleBuilder.npmRoots(own, libraries).roots());
    }

    @Test
    void aPackageWhoseRangeCannotBeReadIsToBeTheVersionNpmInstalledForTheLibrary() throws IOException {
        Path own = directory.resolve("app/node_modules");
        installed(own, "zod", "4.1.0");
        Path library = directory.resolve("library");
        installed(library.resolve("node_modules"), "zod", "4.1.1");

        for (String range : new String[] {"latest", "file:../zod", "npm:zod@^4.0.0"}) {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("zod", range))), range);
            assertTrue(refused.getMessage().contains("4.1.0 in " + own.resolve("zod")), refused.getMessage());
            assertTrue(refused.getMessage().contains("4.1.1 in " + library.resolve("node_modules/zod")), refused.getMessage());
        }
        installed(library.resolve("node_modules"), "zod", "4.1.0");
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("zod", "latest"))).roots());
    }

    @Test
    void aPackageNpmPutAtTheRootOfTheWorkspaceOfALinkedLibraryIsReadFromThere() throws IOException {
        Path own = Files.createDirectories(directory.resolve("app/node_modules"));
        // a library of a workspace of its own, to which the application is linked: npm hoisted its packages
        Path workspace = directory.resolve("workspace");
        Path library = Files.createDirectories(workspace.resolve("packages/library"));
        installed(workspace.resolve("node_modules"), "dayjs", "1.11.13");

        assertEquals(List.of(own, workspace.resolve("node_modules")),
            NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("dayjs", "^1.11.0"))).roots());
        // and the hoisted copy is the one held against the application's
        installed(own, "dayjs", "1.10.0");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
            () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("dayjs", "^1.11.0"))));
        assertTrue(refused.getMessage().contains("1.11.13 in " + workspace.resolve("node_modules/dayjs")), refused.getMessage());
    }

    @Test
    void aScopedPackageNpmPutAtTheRootOfTheWorkspaceOfALinkedLibraryIsJoinedUnderItsScope() throws IOException {
        Path own = Files.createDirectories(directory.resolve("app/node_modules"));
        Path workspace = directory.resolve("workspace");
        Path library = Files.createDirectories(workspace.resolve("packages/library"));
        installed(workspace.resolve("node_modules"), "@acme/codec", "1.2.0");

        NpmModuleBuilder.NpmRoots found = NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("@acme/codec", "^1.0.0")));
        // the node_modules it was found in, not the directory of its scope
        assertEquals(List.of(own, workspace.resolve("node_modules")), found.roots());
        assertEquals(Map.of("@acme/codec", workspace.resolve("node_modules/@acme/codec")), found.selected());
        Path joined = directory.resolve("joined");
        NodeModules.join(joined, found.roots(), found.selected());
        assertTrue(Files.isDirectory(joined.resolve("@acme/codec")));
        assertFalse(Files.exists(joined.resolve("codec")));
    }

    @Test
    void aPackageOfALinkedLibraryIsItsOwnCopyAndNotOneThatIsBesideAnotherPackageItDependsOn() throws IOException {
        Path own = Files.createDirectories(directory.resolve("app/node_modules"));
        // npm hoisted dayjs to the root of the library's workspace, beside a zod 3 of another package of it, and
        // installed the zod 4 of the library in its own node_modules
        Path workspace = directory.resolve("workspace");
        Path library = workspace.resolve("packages/library");
        installed(workspace.resolve("node_modules"), "dayjs", "1.11.13");
        installed(workspace.resolve("node_modules"), "zod", "3.24.2");
        installed(library.resolve("node_modules"), "zod", "4.1.0");

        for (String[] order : new String[][] {{"dayjs", "^1.11.0", "zod", "^4.0.0"}, {"zod", "^4.0.0", "dayjs", "^1.11.0"}}) {
            NpmModuleBuilder.NpmRoots found = NpmModuleBuilder.npmRoots(own, Map.of(library, ranges(order)));
            assertEquals(library.resolve("node_modules/zod"), found.selected().get("zod"), String.join(" ", order));
            assertEquals(workspace.resolve("node_modules/dayjs"), found.selected().get("dayjs"), String.join(" ", order));
            Path joined = directory.resolve("joined-" + order[0]);
            NodeModules.join(joined, found.roots(), found.selected());
            assertTrue(Files.readString(joined.resolve("zod/package.json")).contains("4.1.0"), String.join(" ", order));
        }
    }

    @Test
    void aPackageTheApplicationAndALibraryInstallFromTheSameFileIsTheSamePackage() throws IOException {
        // npm installs a file dependency under the name it is declared as, with the name its description gives it
        Path own = directory.resolve("app/node_modules");
        installedAs(own, "codec", "codec-core", "1.0.0");
        Path library = directory.resolve("library");
        installedAs(library.resolve("node_modules"), "codec", "codec-core", "1.0.0");

        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "file:../codec-core-1.0.0.tgz"))).roots());
        // npm reads the name of an archive alone as a file too
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))).roots());
        // one from another file is another package
        installedAs(library.resolve("node_modules"), "codec", "codec-other", "1.0.0");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
            () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "file:../codec-other-1.0.0.tgz"))));
        assertTrue(refused.getMessage().contains("codec is codec-core in " + own.resolve("codec")), refused.getMessage());
    }

    @Test
    void twoArchivesThatGiveTheSameNameAndVersionAndHoldOtherFilesAreTwoPackages() throws IOException {
        Path own = directory.resolve("app/node_modules");
        installedAs(own, "codec", "codec-core", "1.0.0");
        Files.writeString(own.resolve("codec/index.js"), "export const codec = 'application';");
        Path library = directory.resolve("library");
        installedAs(library.resolve("node_modules"), "codec", "codec-core", "1.0.0");
        Files.writeString(library.resolve("node_modules/codec/index.js"), "export const codec = 'library';");

        for (String range : List.of("file:../codec-core-1.0.0.tgz", "codec-core-1.0.0.tgz")) {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", range))), range);
            assertTrue(refused.getMessage().contains("hold other files"), refused.getMessage());
        }
        // the same files are the same package
        Files.writeString(library.resolve("node_modules/codec/index.js"), "export const codec = 'application';");
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))).roots());
    }

    @Test
    void twoCopiesFromASourceAreOnePackageOnlyWhereAllTheyHoldIsTheSame() throws IOException {
        // an archive can bring code anywhere in the copy: in a package it bundles, in what that one loads from the
        // top of the copy or from further down, under a dist, under a scope; and what npm installed beside it cannot
        // be told from that, so all a copy holds is held to
        Path own = directory.resolve("app/node_modules");
        Path library = directory.resolve("library");
        Path theirs = library.resolve("node_modules/codec");
        List<String> places = List.of("index.js", "node_modules/inner/index.js", "node_modules/leaf/index.js",
            "node_modules/inner/node_modules/middle/index.js", "node_modules/inner/dist/node_modules/helper/index.js",
            "node_modules/@acme/deep/index.js", "dist/node_modules/helper/index.js");
        for (Path copy : List.of(own.resolve("codec"), theirs)) {
            Files.createDirectories(copy);
            Files.writeString(copy.resolve("package.json"), "{ \"name\": \"codec-core\", \"version\": \"1.0.0\", \"bundledDependencies\": [\"inner\"] }");
            for (String place : places) {
                Files.createDirectories(copy.resolve(place).getParent());
                Files.writeString(copy.resolve(place), "export const value = 'the same';");
            }
        }
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))).roots());
        for (String place : places) {
            Files.writeString(theirs.resolve(place), "export const value = 'the library\u2019s';");
            for (String range : List.of("file:../codec-core-1.0.0.tgz", "codec-core-1.0.0.tgz")) {
                IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", range))), place + " " + range);
                assertTrue(refused.getMessage().contains("hold other files"), refused.getMessage());
            }
            Files.writeString(theirs.resolve(place), "export const value = 'the same';");
        }
        // a package one copy has and the other has not is another copy too
        installed(theirs.resolve("node_modules"), "installed-for-it", "1.0.0");
        assertThrows(IllegalStateException.class, () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))));
    }

    @Test
    void twoCopiesWithLinksAreOnePackageOnlyWhereTheLinksLeadToTheSameCode() throws IOException {
        // npm links a dependency installed from a directory: two copies that hold the same files load other code
        // where their links lead to other code
        Path own = directory.resolve("app/node_modules");
        Path library = directory.resolve("library");
        Path theirs = library.resolve("node_modules/codec");
        Path applicationHelper = Files.createDirectories(directory.resolve("helpers/application"));
        Path libraryHelper = Files.createDirectories(directory.resolve("helpers/library"));
        Files.writeString(applicationHelper.resolve("index.js"), "export const helper = 'application';");
        Files.writeString(libraryHelper.resolve("index.js"), "export const helper = 'library';");
        for (Path copy : List.of(own.resolve("codec"), theirs)) {
            Files.createDirectories(copy.resolve("node_modules"));
            Files.writeString(copy.resolve("package.json"), "{ \"name\": \"codec-core\", \"version\": \"1.0.0\" }");
            Files.writeString(copy.resolve("index.js"), "export * from 'helper';");
        }
        Files.createSymbolicLink(own.resolve("codec/node_modules/helper"), applicationHelper);
        Path link = Files.createSymbolicLink(theirs.resolve("node_modules/helper"), libraryHelper);
        for (String range : List.of("file:../codec-core-1.0.0.tgz", "codec-core-1.0.0.tgz")) {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", range))), range);
            assertTrue(refused.getMessage().contains("hold other files"), refused.getMessage());
        }
        // links to two directories that hold the same files are the same package
        Files.writeString(libraryHelper.resolve("index.js"), "export const helper = 'application';");
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))).roots());
        // and so are links to one directory
        Files.writeString(libraryHelper.resolve("index.js"), "export const helper = 'library';");
        Files.delete(link);
        Files.createSymbolicLink(link, applicationHelper);
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))).roots());
        // a link that leads nowhere is read as other code
        Files.delete(link);
        Files.createSymbolicLink(link, directory.resolve("helpers/removed"));
        assertThrows(IllegalStateException.class, () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))));
    }

    @Test
    void twoLinkedCopiesAreOnePackageOnlyWhereWhatTheyDependOnIsTheSameCode() throws IOException {
        // a linked directory requires what it depends on from the node_modules above it, here its workspace's: two
        // that hold the same files load other code where their workspaces hold another flavor
        Path own = directory.resolve("app/node_modules");
        Path library = directory.resolve("library");
        Path theirs = library.resolve("node_modules/codec");
        Map<String, Path> flavors = new LinkedHashMap<>();
        for (String workspace : List.of("application", "library")) {
            Path helper = Files.createDirectories(directory.resolve(workspace + "-workspace/packages/helper"));
            Files.writeString(helper.resolve("package.json"), "{ \"name\": \"helper\", \"dependencies\": { \"flavor\": \"^1.0.0\" } }");
            Files.writeString(helper.resolve("index.js"), "module.exports = require('flavor');");
            Path flavor = Files.createDirectories(directory.resolve(workspace + "-workspace/node_modules/flavor"));
            Files.writeString(flavor.resolve("package.json"), "{ \"name\": \"flavor\", \"version\": \"1.0.0\" }");
            Files.writeString(flavor.resolve("index.js"), "module.exports = '" + workspace + "';");
            flavors.put(workspace, flavor);
        }
        for (Path copy : List.of(own.resolve("codec"), theirs)) {
            Files.createDirectories(copy.resolve("node_modules"));
            Files.writeString(copy.resolve("package.json"), "{ \"name\": \"codec-core\", \"version\": \"1.0.0\" }");
            Files.writeString(copy.resolve("index.js"), "module.exports = require('helper');");
        }
        Files.createSymbolicLink(own.resolve("codec/node_modules/helper"), directory.resolve("application-workspace/packages/helper"));
        Files.createSymbolicLink(theirs.resolve("node_modules/helper"), directory.resolve("library-workspace/packages/helper"));
        IllegalStateException refused = assertThrows(IllegalStateException.class,
            () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))));
        assertTrue(refused.getMessage().contains("hold other files"), refused.getMessage());

        // the same flavor in both workspaces is the same package
        Files.writeString(flavors.get("library").resolve("index.js"), "module.exports = 'application';");
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))).roots());

        // and a flavor only one workspace has is other code
        Files.delete(flavors.get("library").resolve("index.js"));
        Files.delete(flavors.get("library").resolve("package.json"));
        Files.delete(flavors.get("library"));
        assertThrows(IllegalStateException.class, () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))));
    }

    @Test
    void twoCopiesAreOnePackageOnlyWhereWhatNpmHoistedBesideThemIsTheSameCode() throws IOException {
        // npm hoists what a copy depends on into the node_modules it is in: two copies that hold the same files load
        // other code where what is beside them differs
        Path own = directory.resolve("app/node_modules");
        Path library = directory.resolve("library");
        for (Path nodeModules : List.of(own, library.resolve("node_modules"))) {
            Path copy = Files.createDirectories(nodeModules.resolve("codec"));
            Files.writeString(copy.resolve("package.json"), "{ \"name\": \"codec-core\", \"version\": \"1.0.0\", \"dependencies\": { \"helper\": \"^1.0.0\" } }");
            Files.writeString(copy.resolve("index.js"), "module.exports = require('helper');");
            Path helper = Files.createDirectories(nodeModules.resolve("helper"));
            Files.writeString(helper.resolve("package.json"), "{ \"name\": \"helper\", \"version\": \"1.0.0\" }");
            Files.writeString(helper.resolve("index.js"), "module.exports = '" + nodeModules + "';");
        }
        assertThrows(IllegalStateException.class, () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))));

        Files.writeString(library.resolve("node_modules/helper/index.js"), "module.exports = '" + own + "';");
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "codec-core-1.0.0.tgz"))).roots());
    }

    @Test
    void aNameNoPackageIsInstalledUnderIsLeftOut() throws IOException {
        Path own = Files.createDirectories(directory.resolve("app/node_modules"));
        Path library = directory.resolve("library");
        installed(library.resolve("node_modules"), "zod", "4.1.0");
        // a directory a name of a library's description would lead to from its node_modules
        installed(directory, "outside", "1.0.0");
        for (String name : List.of("../../outside", "..", "@scope/../../../outside", "C:outside")) {
            NpmModuleBuilder.NpmRoots found = NpmModuleBuilder.npmRoots(own, Map.of(library, ranges(name, "^1.0.0")));
            assertEquals(List.of(own), found.roots(), name);
            assertTrue(found.selected().isEmpty(), name);
        }
    }

    @Test
    void aPackageTheApplicationAndALibraryInstallAsAliasesOfOtherPackagesIsRefused() throws IOException {
        Path own = directory.resolve("app/node_modules");
        installedAs(own, "codec", "codec-a", "1.0.0");
        Path library = directory.resolve("library");
        installedAs(library.resolve("node_modules"), "codec", "codec-b", "1.0.0");

        IllegalStateException refused = assertThrows(IllegalStateException.class,
            () -> NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "npm:codec-b@1.0.0"))));
        assertTrue(refused.getMessage().contains("codec is codec-a in " + own.resolve("codec")), refused.getMessage());
        assertTrue(refused.getMessage().contains("codec-b in " + library.resolve("node_modules/codec")), refused.getMessage());
        // and a library with no copy of its own that names another package than the application's
        Path bare = Files.createDirectories(directory.resolve("bare"));
        assertThrows(IllegalStateException.class, () -> NpmModuleBuilder.npmRoots(own, Map.of(bare, ranges("codec", "npm:codec-b@1.0.0"))));
        assertThrows(IllegalStateException.class, () -> NpmModuleBuilder.npmRoots(own, Map.of(bare, ranges("codec", "^1.0.0"))));

        // the same package under the same alias is shared
        installedAs(library.resolve("node_modules"), "codec", "codec-a", "1.0.0");
        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("codec", "npm:codec-a@1.0.0"))).roots());
    }

    @Test
    void aCaretRangeWithAnEqualsSignAcceptsTheApplicationsLaterVersion() throws IOException {
        Path own = directory.resolve("app/node_modules");
        installed(own, "zod", "1.4.0");
        Path library = directory.resolve("library");
        installed(library.resolve("node_modules"), "zod", "1.3.0");

        assertEquals(List.of(own), NpmModuleBuilder.npmRoots(own, Map.of(library, ranges("zod", "^=1.2.3"))).roots());
    }

    @Test
    void theRangeOfEachPackageIsReadFromTheDependenciesOfTheLibrary() throws IOException {
        Path file = Files.writeString(directory.resolve("package.json"), "{ \"dependencies\": { \"zod\": \"^4.5.0\", \"dayjs\": 1 } }");

        Map<String, String> ranges = NpmModuleBuilder.npmRanges(file, List.of("zod", "dayjs", "left-pad"));
        assertEquals("^4.5.0", ranges.get("zod"));
        assertNull(ranges.get("dayjs"));
        assertNull(ranges.get("left-pad"));
        assertEquals(List.of("zod", "dayjs", "left-pad"), List.copyOf(ranges.keySet()));
    }

    // The ranges a library names, by package
    private static Map<String, String> ranges(String... named) {
        Map<String, String> ranges = new LinkedHashMap<>();
        for (int i = 0; i < named.length; i += 2) {
            ranges.put(named[i], named[i + 1]);
        }
        return ranges;
    }

    // Writes a package as npm installs an alias of another: under the alias, with the other's description
    private static void installedAs(Path nodeModules, String alias, String name, String version) throws IOException {
        Files.createDirectories(nodeModules.resolve(alias));
        Files.writeString(nodeModules.resolve(alias).resolve("package.json"), "{ \"name\": \"" + name + "\", \"version\": \"" + version + "\" }");
    }

    // Writes a package as npm installs one
    private static void installed(Path nodeModules, String name, String version) throws IOException {
        Files.createDirectories(nodeModules.resolve(name));
        Files.writeString(nodeModules.resolve(name).resolve("package.json"), "{ \"name\": \"" + name + "\", \"version\": \"" + version + "\" }");
    }

    @Test
    void aPackageInstalledAgainOnlyForWhatANamedPackageDependsOnChangesWhatIsInstalled() throws IOException {
        // a project of a workspace: its packages and those of the workspace, joined
        Path workspace = directory.resolve("workspace/node_modules");
        Path own = directory.resolve("workspace/app/node_modules");
        Files.createDirectories(own.resolve("zod"));
        Files.writeString(own.resolve("zod/package.json"), "{ \"name\": \"zod\", \"version\": \"4.1.0\" }");
        Files.createDirectories(workspace.resolve("zod-core"));
        Path lock = Files.writeString(workspace.resolve(".package-lock.json"), "{ \"zod-core\": \"1.0.0\" }");
        Path joined = directory.resolve("joined");
        NodeModules.join(joined, List.of(own, workspace));
        List<Path> installations = List.of(own, workspace);
        String before = NpmModuleBuilder.installedPackages(joined, installations, List.of("zod"));

        // npm installed another version of what zod depends on, and nothing of zod itself
        Files.writeString(lock, "{ \"zod-core\": \"1.0.1\" }");
        Files.setLastModifiedTime(lock, java.nio.file.attribute.FileTime.fromMillis(Files.getLastModifiedTime(lock).toMillis() + 2000));
        assertNotEquals(before, NpmModuleBuilder.installedPackages(joined, installations, List.of("zod")));
    }

    @Test
    void theResourcesOfALibraryInstalledFromNpmAreInTheImage() throws IOException {
        Path jar = directory.resolve("node_modules/@acme/kit/dist/kit-1.0.0.jar");
        Files.createDirectories(jar.getParent());
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            for (String name : List.of("META-INF/MANIFEST.MF", "acme/Kit.class", "acme/messages.properties", "META-INF/native-image/acme/reflect-config.json")) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write(1);
                zip.closeEntry();
            }
        }

        assertEquals(java.util.Set.of("acme/messages.properties"), BuildCommand.jarResourceNames(List.of(jar)));
    }

    @Test
    void theModulesThatWorkedAreKeptWhereTheNewOnesCannotBeMovedInPlace() throws IOException {
        Path output = Files.createDirectories(directory.resolve("npm/main"));
        Files.writeString(output.resolve("zod.js"), "worked");
        Path missing = directory.resolve("npm/main.new.1");

        assertThrows(IOException.class, () -> NpmModuleBuilder.swapDirectories(output, missing, directory.resolve("npm/main.old.1")));
        assertEquals("worked", Files.readString(output.resolve("zod.js")));
    }

    @Test
    void aDirectoryOfTestsIsSelectedByTheNamesItsTestsHave() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"app\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.6\" } }");
        Path feature = Files.createDirectories(directory.resolve("test/my-feature"));
        Files.writeString(feature.resolve("orders.test.ts"), "");
        Project project = Project.load(directory);

        assertEquals("my_feature.orders_test", TestSources.testClass(project.tests(), feature.resolve("orders.test.ts")));
        assertEquals(List.of("my_feature.*"), MicronautMain.testPatterns(project, List.of("test/my-feature")));
    }
    @Test
    void theOutputIsKeptForTheOptionsTheCompilerIsToldOfNotForAnEditSinceTheyWereRead(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"notes\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Path configuration = Files.createDirectories(directory.resolve("resources")).resolve("application.json");
        Files.writeString(configuration, "{\"micronaut\": {\"security\": {\"enabled\": false}}}");
        Project project = Project.load(directory);
        List<String> read = ProcessorOptions.of(project.resourceRoots());
        Path state = Files.createDirectories(project.state().resolve("classes").resolve("dev-typescript-work"));
        TypeScriptCompiler.forgetOutputOfOtherOptions(project, "dev", List.of(state), read);
        Files.writeString(Files.createDirectories(state).resolve("state"), "compiled");

        // edited after the options were read for the compiler: the output stays for the options it was told of
        Files.writeString(configuration, "{\"micronaut\": {\"security\": {\"enabled\": true}}}");
        TypeScriptCompiler.forgetOutputOfOtherOptions(project, "dev", List.of(state), read);
        assertTrue(Files.isRegularFile(state.resolve("state")));
        List<String> now = ProcessorOptions.of(project.resourceRoots());
        assertNotEquals(read, now, "the edit switches other options on");
        // and the compiler is told of those that were read, which the output was kept for
        List<String> told = project.sourceOptions(true, read);
        assertTrue(told.containsAll(read));
        assertFalse(told.containsAll(now), told.toString());
    }

    @Test
    void outputCompiledWithOtherSecurityOptionsIsCompiledAnew(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"notes\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Path configuration = Files.createDirectories(directory.resolve("resources")).resolve("application.json");
        Files.writeString(configuration, "{\"micronaut\": {\"security\": {\"enabled\": false}}}");
        Project project = Project.load(directory);
        Path classes = project.classes("dev");
        Path state = classes.resolveSibling("dev-typescript-work");
        List<Path> outputs = List.of(classes, state);

        Files.createDirectories(classes);
        Files.writeString(Files.createDirectories(state).resolve("state"), "compiled");
        // the first time there is no saying what the output was compiled with
        TypeScriptCompiler.forgetOutputOfOtherOptions(project, "dev", outputs);
        assertFalse(Files.exists(classes));
        assertFalse(Files.exists(state));

        Files.writeString(Files.createDirectories(state).resolve("state"), "compiled");
        TypeScriptCompiler.forgetOutputOfOtherOptions(project, "dev", outputs);
        assertTrue(Files.isRegularFile(state.resolve("state")), "the same options keep what was compiled");
        // a setting that javac takes as no option, and that no processor is told of, changes nothing
        Files.writeString(configuration, "{\"micronaut\": {\"security\": {\"enabled\": false, \"basic-auth\": {\"enabled\": true}}}}");
        TypeScriptCompiler.forgetOutputOfOtherOptions(project, "dev", outputs);
        assertTrue(Files.isRegularFile(state.resolve("state")));

        Files.writeString(configuration, "{\"micronaut\": {\"security\": {\"enabled\": true}}}");
        TypeScriptCompiler.forgetOutputOfOtherOptions(project, "dev", outputs);
        assertFalse(Files.exists(state), "security switched on is compiled anew");
    }
    @Test
    void theClassesOfLogbackAreThoseOfWhatItsConfigurationIncludesFromAJarAndFromTheProject(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), """
            <configuration>
                <include resource="logging/appenders.xml"/>
                <include file="logging/local.xml"/>
                <include file="../outside.xml"/>
            </configuration>
            """);
        // a file the project has outside the class path, in UTF-16
        Files.write(Files.createDirectories(project.resolve("logging")).resolve("local.xml"), """
            <?xml version="1.0" encoding="UTF-16"?>
            <included><appender name="LOCAL" class="com.example.LocalAppender"/></included>
            """.getBytes(StandardCharsets.UTF_16));
        Files.writeString(directory.resolve("outside.xml"), "<included><appender name=\"OUT\" class=\"com.example.Outside\"/></included>");
        // a resource of a jar, which includes another of its own
        Path jar = directory.resolve("logging.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("logging/appenders.xml"));
            zip.write("<included><include resource=\"logging/encoders.xml\"/><appender name=\"A\" class=\"com.example.JarAppender\"/></included>".getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("logging/encoders.xml"));
            zip.write("<included><encoder class=\"ch.qos.logback.classic.encoder.JsonEncoder\"/></included>".getBytes(StandardCharsets.UTF_8));
        }

        BuildCommand.Logged logged = BuildCommand.logged(List.of(resources, jar), project);
        assertEquals(Set.of("com.example.LocalAppender", "com.example.JarAppender", "ch.qos.logback.classic.encoder.JsonEncoder"),
            logged.classes());
        // the jar has no metadata of its own: what is included of it, at any depth, is a resource of the image
        assertEquals(Set.of("logback.xml", "logging/appenders.xml", "logging/encoders.xml"), logged.resources());
    }

    @Test
    void aFileOfLogbackThatALinkOfTheProjectLeadsOutOfItToIsNotRead(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), "<configuration><include file=\"logging/linked.xml\"/></configuration>");
        Path outside = Files.writeString(directory.resolve("outside.xml"), "<included><appender name=\"OUT\" class=\"com.example.Outside\"/></included>");
        try {
            Files.createSymbolicLink(Files.createDirectories(project.resolve("logging")).resolve("linked.xml"), outside);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }

        assertEquals(Set.of(), BuildCommand.logged(List.of(resources), project).classes());
    }

    @Test
    void aResourceOfLogbackThatIsALinkIsReadWhereItLeadsToAFileOfTheProject(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), "<configuration><include resource=\"shared.xml\"/><include resource=\"linked.xml\"/></configuration>");
        Path shared = Files.writeString(project.resolve("shared.xml"), "<included><appender name=\"IN\" class=\"com.example.Shared\"/></included>");
        Path outside = Files.writeString(directory.resolve("outside.xml"), "<included><appender name=\"OUT\" class=\"com.example.Outside\"/></included>");
        try {
            Files.createSymbolicLink(resources.resolve("shared.xml"), shared);
            Files.createSymbolicLink(resources.resolve("linked.xml"), outside);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }

        BuildCommand.Logged logged = BuildCommand.logged(List.of(resources), project);
        assertEquals(Set.of("com.example.Shared"), logged.classes());
        assertEquals(Set.of("logback.xml", "shared.xml"), logged.resources());
    }

    @Test
    void aResourceOfLogbackWithAVariableIsTheOneOfItsDefault(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), "<configuration><include optional=\"true\" resource=\"${LOG_CONFIG:-logging/default.xml}\"/><appender name=\"A\" class=\"com.example.Appender\"/></configuration>");
        assertEquals(Set.of("com.example.Appender"), BuildCommand.logged(List.of(resources), project).classes());

        // Logback looks for the default where the variable is not set
        Path jar = directory.resolve("library.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("logging/default.xml"));
            zip.write("<included><appender name=\"J\" class=\"com.example.JarAppender\"/></included>".getBytes(StandardCharsets.UTF_8));
        }
        BuildCommand.Logged logged = BuildCommand.logged(List.of(resources, jar), project);
        assertEquals(Set.of("com.example.Appender", "com.example.JarAppender"), logged.classes());
        assertEquals(Set.of("logback.xml", "logging/default.xml"), logged.resources());

        // no system has a file with this character in its name
        assertEquals(Optional.empty(), BuildCommand.fileBelow(resources, "logging\0default.xml"));
        assertEquals(Optional.of(resources.resolve("logback.xml")), BuildCommand.fileBelow(resources, "./logback.xml"));
    }

    @Test
    void aPropertyOfLogbackIsKnownToWhatIsIncludedAfterItInAnyFile(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Path logging = Files.createDirectories(resources.resolve("logging"));
        Files.writeString(resources.resolve("logback.xml"), """
            <configuration>
                <property name="CFG" value="logging/custom.xml"/>
                <include resource="logging/properties.xml"/>
                <include resource="${CFG:-logging/default.xml}"/>
                <include resource="${LATER:-logging/default.xml}"/>
            </configuration>
            """);
        Files.writeString(logging.resolve("properties.xml"), "<included><property name=\"LATER\" value=\"logging/later.xml\"/></included>");
        for (String name : List.of("custom", "default", "later", "nested")) {
            Files.writeString(logging.resolve(name + ".xml"), "<included><appender name=\"A\" class=\"com.example." + name + ".Appender\"/>"
                + (name.equals("custom") ? "<include resource=\"${LATER}\"/><property name=\"LATER\" value=\"logging/nested.xml\"/>" : "") + "</included>");
        }

        BuildCommand.Logged logged = BuildCommand.logged(List.of(resources), project);
        assertEquals(Set.of("com.example.custom.Appender", "com.example.later.Appender", "com.example.nested.Appender"), logged.classes());
        assertEquals(Set.of("logback.xml", "logging/properties.xml", "logging/custom.xml", "logging/later.xml", "logging/nested.xml"), logged.resources());
    }

    @Test
    void whatIsIncludedOfAConditionOrAgainWithOtherPropertiesIsInTheImage(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), """
            <configuration>
                <if condition='isDefined("PRODUCTION")'>
                    <then><property name="CFG" value="prod"/></then>
                    <else><property name="CFG" value="dev"/></else>
                </if>
                <include resource="common.xml"/>
                <property name="CFG" value="audit"/>
                <include resource="common.xml"/>
            </configuration>
            """);
        Files.writeString(resources.resolve("common.xml"), "<included><include resource=\"${CFG}.xml\"/></included>");
        for (String name : List.of("prod", "dev", "audit")) {
            Files.writeString(resources.resolve(name + ".xml"), "<included><appender name=\"A\" class=\"com.example." + name + ".Appender\"/></included>");
        }

        BuildCommand.Logged logged = BuildCommand.logged(List.of(resources), project);
        assertEquals(Set.of("com.example.prod.Appender", "com.example.dev.Appender", "com.example.audit.Appender"), logged.classes());
        assertEquals(Set.of("logback.xml", "common.xml", "prod.xml", "dev.xml", "audit.xml"), logged.resources());
    }

    @Test
    void aResourceNamedAsAConfigurationOfLogbackIsReadOnlyWhereLogbackReadsIt(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), "<configuration><appender name=\"A\" class=\"com.example.Appender\"/></configuration>");
        // a fixture no configuration includes, larger than a configuration can be
        Files.write(Files.createDirectories(resources.resolve("fixtures")).resolve("logback-export.xml"), new byte[2 * 1024 * 1024]);

        BuildCommand.Logged logged = BuildCommand.logged(List.of(resources), project);

        assertEquals(Set.of("com.example.Appender"), logged.classes());
        assertEquals(Set.of("logback.xml"), logged.resources());
    }

    @Test
    void aResourceOfADirectoryIsFoundAsItsClassLoaderFindsIt(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        // an include that names the resource with ./, which the class loader of the directory finds
        Files.writeString(resources.resolve("logback.xml"), "<configuration><include resource=\"./logging/appenders.xml\"/></configuration>");
        Files.writeString(Files.createDirectories(resources.resolve("logging")).resolve("appenders.xml"),
            "<included><appender name=\"A\" class=\"com.example.DotAppender\"/></included>");

        assertEquals(Set.of("com.example.DotAppender"), BuildCommand.logged(List.of(resources), project).classes());

        // a directory below another of the class path is an entry of its own: a jar before it comes first, as it
        // does for the class loader
        Path other = Files.createDirectories(directory.resolve("other"));
        Path nested = Files.createDirectories(other.resolve("extra"));
        Files.writeString(nested.resolve("logback.xml"), "<configuration><appender name=\"N\" class=\"com.example.Nested\"/></configuration>");
        Path jar = directory.resolve("library.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("logback.xml"));
            zip.write("<configuration><appender name=\"J\" class=\"com.example.FromJar\"/></configuration>".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(Set.of("com.example.FromJar"), BuildCommand.logged(List.of(other, jar, nested), project).classes());
    }

    @Test
    void theConfigurationOfLogbackForTestsThatAJarAloneHasIsReadBesideTheProjectsOwn(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), "<configuration><appender name=\"A\" class=\"com.example.Appender\"/></configuration>");
        // the class path's only logback-test.xml, which Logback reads before logback.xml
        Path jar = directory.resolve("library.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("logback-test.xml"));
            zip.write("<configuration><encoder class=\"com.example.LibraryEncoder\"/></configuration>".getBytes(StandardCharsets.UTF_8));
        }

        BuildCommand.Logged logged = BuildCommand.logged(List.of(resources, jar), project);

        assertEquals(Set.of("com.example.Appender", "com.example.LibraryEncoder"), logged.classes());
        assertEquals(Set.of("logback.xml", "logback-test.xml"), logged.resources());
    }

    @Test
    void aConfigurationOfLogbackThatLogbackDoesNotStartWithDoesNotStopTheBuildWhereItCannotBeRead(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        // Logback starts with logback-test.xml, and logback.xml is larger than a configuration can be
        Files.writeString(resources.resolve("logback-test.xml"), "<configuration><appender name=\"A\" class=\"com.example.TestAppender\"/></configuration>");
        Files.write(resources.resolve("logback.xml"), new byte[2 * 1024 * 1024]);

        BuildCommand.Logged logged = BuildCommand.logged(List.of(resources), project);

        assertEquals(Set.of("com.example.TestAppender"), logged.classes());
        assertEquals(Set.of("logback-test.xml"), logged.resources());

        // and one it includes, that cannot be read either, is left out with it
        Files.writeString(resources.resolve("logback.xml"), "<configuration><include file=\"large.xml\"/><appender name=\"B\" class=\"com.example.Unread\"/></configuration>");
        Files.write(project.resolve("large.xml"), new byte[2 * 1024 * 1024]);
        assertEquals(Set.of("com.example.TestAppender"), BuildCommand.logged(List.of(resources), project).classes());

        // where Logback starts with it, a configuration that cannot be read stops the build
        Files.delete(resources.resolve("logback-test.xml"));
        assertThrows(IOException.class, () -> BuildCommand.logged(List.of(resources), project));
        // and so does one that may include more than is read
        Files.writeString(resources.resolve("logback.xml"), "<configuration>" + IntStream.range(0, 7)
            .mapToObj(i -> "<if condition=\"c\"><then><property name=\"P" + i + "\" value=\"a\"/></then></if>").collect(Collectors.joining())
            + "<include resource=\"${P0}${P1}${P2}${P3}${P4}${P5}${P6}.xml\"/></configuration>");
        assertThrows(IllegalStateException.class, () -> BuildCommand.logged(List.of(resources), project));
        Files.writeString(resources.resolve("logback-test.xml"), "<configuration/>");
        assertEquals(Set.of("logback-test.xml"), BuildCommand.logged(List.of(resources), project).resources());
    }

    @Test
    void aConfigurationOfLogbackIsTheFirstOfItsNameOnTheClassPathAndWhatIsNoneIsPassedBy(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        // a directory without the configuration, a file that is no jar, and a jar with a directory of its name
        Path empty = Files.createDirectories(directory.resolve("empty"));
        Path notes = Files.writeString(directory.resolve("notes.txt"), "no jar");
        Path folders = directory.resolve("folders.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(folders))) {
            zip.putNextEntry(new ZipEntry("logback.xml/"));
        }
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), """
            <configuration>
                <include file="logging/missing.xml"/>
                <include file="logging"/>
                <include resource="logging/missing.xml"/>
                <appender name="A" class="com.example.First"/>
            </configuration>
            """);
        Files.createDirectories(project.resolve("logging"));
        // a later one of the same name is not read
        Path later = Files.createDirectories(directory.resolve("later"));
        Files.writeString(later.resolve("logback.xml"), "<configuration><appender name=\"B\" class=\"com.example.Later\"/></configuration>");

        BuildCommand.Logged logged = BuildCommand.logged(List.of(empty, notes, folders, resources, later), project);

        assertEquals(Set.of("com.example.First"), logged.classes());
        assertEquals(Set.of("logback.xml"), logged.resources());
        assertEquals(new BuildCommand.Logged(Set.of(), Set.of()), BuildCommand.logged(List.of(empty), project));
    }

    @Test
    void aConfigurationOfLogbackLargerThanAConfigurationCanBeIsRefusedInADirectoryAsWell(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), "<configuration><include file=\"large.xml\"/></configuration>");
        Files.write(project.resolve("large.xml"), new byte[2 * 1024 * 1024]);

        IOException refused = assertThrows(IOException.class, () -> BuildCommand.logged(List.of(resources), project));
        assertTrue(refused.getMessage().contains("large.xml"), refused.getMessage());
    }

    @Test
    void aConfigurationOfLogbackLargerThanAConfigurationCanBeIsRefused(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path resources = Files.createDirectories(project.resolve("resources"));
        Files.writeString(resources.resolve("logback.xml"), "<configuration><include resource=\"logging/large.xml\"/></configuration>");
        Path jar = directory.resolve("large.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("logging/large.xml"));
            zip.write(new byte[2 * 1024 * 1024]);
        }

        IOException refused = assertThrows(IOException.class, () -> BuildCommand.logged(List.of(resources, jar), project));
        assertTrue(refused.getMessage().contains("logging/large.xml"), refused.getMessage());
    }

    @Test
    void theLayoutACommandMovedAsideIsPutBackWhereItEndedBeforeItsNewOneWasInPlace(@TempDir Path directory) throws IOException {
        Path output = directory.resolve("npm-modules-main");
        // ended between the two renames: the whole layout is the one moved aside, and the new one is not whole
        Files.writeString(Files.createDirectories(output.resolveSibling("npm-modules-main.old.41")).resolve("module.js"), "whole");
        Files.writeString(Files.createDirectories(output.resolveSibling("npm-modules-main.new.41")).resolve("module.js"), "partial");

        NpmModuleBuilder.recoverInterruptedSwap(output);

        assertEquals("whole", Files.readString(output.resolve("module.js")));
        assertFalse(Files.exists(output.resolveSibling("npm-modules-main.old.41")));
        assertFalse(Files.exists(output.resolveSibling("npm-modules-main.new.41")));

        // a rebuild that then fails leaves what is in place, and a layout in place is kept over one moved aside
        Files.createDirectories(output.resolveSibling("npm-modules-main.old.42"));
        NpmModuleBuilder.recoverInterruptedSwap(output);
        assertEquals("whole", Files.readString(output.resolve("module.js")));
        assertFalse(Files.exists(output.resolveSibling("npm-modules-main.old.42")));
    }

    @Test
    void aRunOfTheTestsHasADirectoryOfItsOwnForTheApplicationOfThePages() throws IOException {
        Path tests = directory.resolve("test");
        // that of a command that ended goes; that of one that runs, as another run of the tests, stays
        Path ended = Files.createDirectories(tests.resolve("pages-application-" + Long.MAX_VALUE));
        long other = ProcessHandle.current().parent().map(ProcessHandle::pid).orElseThrow();
        Path running = Files.createDirectories(tests.resolve("pages-application-" + other));
        Files.writeString(running.resolve("application.address"), "http://localhost:1");
        Path own = FrontEndRunner.pageApplicationDirectory(tests);
        assertEquals(tests.resolve("pages-application-" + ProcessHandle.current().pid()), own);
        assertFalse(Files.exists(ended));
        assertEquals("http://localhost:1", Files.readString(running.resolve("application.address")));
        // and what this command's own wrote before is gone
        Files.writeString(own.resolve("application.address"), "http://localhost:2");
        assertEquals(own, FrontEndRunner.pageApplicationDirectory(tests));
        assertFalse(Files.exists(own.resolve("application.address")));
    }

    @Test
    void twoRunsThatStartTogetherBothRemoveTheDirectoryOfAnEndedCommand() throws Exception {
        Path tests = directory.resolve("test");
        for (int round = 0; round < 20; round++) {
            // a command that ended left a directory with what it logged: both runs find it and remove it
            Path ended = Files.createDirectories(tests.resolve("pages-application-" + Long.MAX_VALUE));
            for (int file = 0; file < 50; file++) {
                Files.writeString(Files.createDirectories(ended.resolve("logs-" + file % 5)).resolve(file + ".log"), "logged");
            }
            java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<Path> run = () -> {
                together.await();
                return FrontEndRunner.pageApplicationDirectory(tests);
            };
            java.util.concurrent.ExecutorService runs = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                List<java.util.concurrent.Future<Path>> started = runs.invokeAll(List.of(run, run));
                for (java.util.concurrent.Future<Path> one : started) {
                    assertTrue(Files.isDirectory(one.get()), "round " + round);
                }
            } finally {
                runs.shutdownNow();
            }
            assertFalse(Files.exists(ended), "round " + round);
        }
    }

    @Test
    void vitestThatFailsAsTheApplicationsTestsPassFailsTheRun() throws Exception {
        // Vitest failed, and the launcher ended well, both within one wait for the launcher: the step never saw it
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ManagedProcess failed = ManagedProcess.start(new ProcessBuilder(java, "-XX:NoSuchOptionAtAll").redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD), "page-tests");
        FrontEndRunner.PageTests run = FrontEndRunner.PageTests.running(failed, null, () -> { });
        failed.waitFor();
        assertEquals(1, DevAndTestRunner.withPageTests(0, 0, run));
        // the status of the tests of the application stands where they failed
        assertEquals(3, DevAndTestRunner.withPageTests(3, 0, run));
        run.stop();
        // and with Vitest stopped by the command, or passed, the run passed
        assertEquals(0, DevAndTestRunner.withPageTests(0, 0, run));
        ManagedProcess passed = ManagedProcess.start(new ProcessBuilder(java, "-version").redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD), "page-tests");
        FrontEndRunner.PageTests quiet = FrontEndRunner.PageTests.running(passed, null, () -> { });
        passed.waitFor();
        assertEquals(0, DevAndTestRunner.withPageTests(0, 0, quiet));
        // the tests of the pages that ran before the application's failed
        assertEquals(2, DevAndTestRunner.withPageTests(0, 2, FrontEndRunner.PageTests.done(2)));
        quiet.stop();
    }

    @Test
    void vitestThatFailsWhileTheTestsAreWatchedEndsTheRunWithItsStatus() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        int[] polled = {0};
        DevAndTestRunner.Step tests = () -> {
            polled[0]++;
            return null;
        };
        // Vitest could not load its configuration, after it started
        ManagedProcess failed = ManagedProcess.start(new ProcessBuilder(java, "-XX:NoSuchOptionAtAll").redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD), "page-tests");
        FrontEndRunner.PageTests run = FrontEndRunner.PageTests.running(failed, null, () -> { });
        failed.waitFor();
        assertEquals(1, DevAndTestRunner.whilePagesTested(run, () -> false, tests).run());
        assertEquals(0, polled[0]);
        // stopped by the command, it is no end of the run
        run.stop();
        assertNull(DevAndTestRunner.whilePagesTested(run, () -> false, tests).run());
        assertEquals(1, polled[0]);

        // nor where it ended without a failure: the tests of the application go on
        ManagedProcess passed = ManagedProcess.start(new ProcessBuilder(java, "-version").redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD), "page-tests");
        FrontEndRunner.PageTests quiet = FrontEndRunner.PageTests.running(passed, null, () -> { });
        passed.waitFor();
        assertNull(DevAndTestRunner.whilePagesTested(quiet, () -> false, tests).run());
        assertEquals(2, polled[0]);
        quiet.stop();
    }

    @Test
    void aWorkedPackageThatCannotBeReadWholeFailsTheFingerprintOfThePackages(@TempDir Path directory) throws IOException {
        Path worked = Files.createDirectories(directory.resolve("worked-pkg"));
        Path closed = Files.createDirectories(worked.resolve("closed"));
        Assumptions.assumeTrue(Files.getFileAttributeView(closed, PosixFileAttributeView.class) != null, "no POSIX permissions here");
        Path modules = Files.createDirectories(directory.resolve("node_modules"));
        Files.createSymbolicLink(modules.resolve("worked-pkg"), worked);
        // a fingerprint would be of less than the package
        Files.setPosixFilePermissions(closed, Set.of());
        try {
            // whoever may read everything, as root in a container, reads it whatever its permissions say
            Assumptions.assumeFalse(Files.isReadable(closed), "a directory without permissions can be read here");
            assertThrows(IOException.class, () -> NpmModuleBuilder.installedPackages(modules, List.of(modules), List.of("worked-pkg")));
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void whatAWorkedPackageDependsOnThatIsWorkedOnToo(@TempDir Path temporary) throws IOException {
        Path directory = temporary.toRealPath();
        Files.writeString(directory.resolve("package.json"), "{ \"private\": true, \"workspaces\": [\"packages/*\"] }");
        Path modules = Files.createDirectories(directory.resolve("node_modules"));
        Path worked = workedPackage(directory, "worked-pkg", "\"hoisted\": \"*\", \"zod\": \"^4\", \"adapter\": \"^1\"");
        Path helper = workedPackage(directory, "helper", "\"worked-pkg\": \"*\"");
        Path scoped = workedPackage(directory, "scoped", "");
        Path hoisted = workedPackage(directory, "hoisted", "");
        Path adapted = workedPackage(directory, "adapted", "");
        try {
            Files.createSymbolicLink(modules.resolve("worked-pkg"), worked);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }
        // in the node_modules of the package, by itself and in a scope, and in that of the workspace
        Path own = Files.createDirectories(worked.resolve("node_modules/@acme"));
        Files.createSymbolicLink(own.getParent().resolve("helper"), helper);
        Files.createSymbolicLink(own.resolve("scoped"), scoped);
        Files.createSymbolicLink(modules.resolve("hoisted"), hoisted);
        // a package of the workspace that an installed one depends on
        Files.writeString(Files.createDirectories(modules.resolve("adapter")).resolve("package.json"), "{ \"name\": \"adapter\", \"dependencies\": { \"adapted\": \"*\" } }");
        Files.createSymbolicLink(modules.resolve("adapted"), adapted);
        // an installed package is told by what the package manager wrote, and a link that leads nowhere is none
        Path zod = Files.writeString(Files.createDirectories(modules.resolve("zod")).resolve("index.js"), "zod");
        Files.createSymbolicLink(own.getParent().resolve("gone"), directory.resolve("gone"));

        // the installed one can be one the project names itself
        String adapter = NpmModuleBuilder.installedPackages(modules, List.of(modules), List.of("adapter"));
        Files.writeString(adapted.resolve("index.js"), "edited before it is looked at");
        assertNotEquals(adapter, NpmModuleBuilder.installedPackages(modules, List.of(modules), List.of("adapter")));

        for (Path edited : List.of(helper, scoped, hoisted, adapted)) {
            String before = NpmModuleBuilder.installedPackages(modules, List.of(modules), List.of("worked-pkg"));
            assertEquals(before, NpmModuleBuilder.installedPackages(modules, List.of(modules), List.of("worked-pkg")));
            Files.writeString(edited.resolve("index.js"), "edited since it was bundled");
            assertNotEquals(before, NpmModuleBuilder.installedPackages(modules, List.of(modules), List.of("worked-pkg")), edited.toString());
        }
        String before = NpmModuleBuilder.installedPackages(modules, List.of(modules), List.of("worked-pkg"));
        Files.writeString(zod, "edited in place");
        assertEquals(before, NpmModuleBuilder.installedPackages(modules, List.of(modules), List.of("worked-pkg")));
    }

    private static Path workedPackage(Path workspace, String name, String dependencies) throws IOException {
        Path at = Files.createDirectories(workspace.resolve("packages").resolve(name));
        Files.writeString(at.resolve("package.json"), "{ \"name\": \"" + name + "\", \"dependencies\": { " + dependencies + " } }");
        Files.writeString(at.resolve("index.js"), "export {};");
        return at;
    }

    @Test
    void theTestsOfThePagesStartAgainWithTheApplicationWhereOneThatCallsItIsAdded(@TempDir Path directory) throws Exception {
        Path web = Files.createDirectories(directory.resolve("web"));
        Files.writeString(web.resolve("Shelf.test.tsx"), "");
        // a process that runs until it is stopped, as Vitest does as it watches: its input stays open
        Path waiting = Files.writeString(directory.resolve("Waiting.java"), "class Waiting { public static void main(String[] args) throws Exception { System.in.read(); } }");
        ProcessBuilder watching = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), waiting.toString());
        FrontEndRunner.PageTests run = FrontEndRunner.PageTests.running(ManagedProcess.start(watching, "page-tests"), null, () -> { });
        FrontEndRunner.PageTests other = FrontEndRunner.PageTests.running(ManagedProcess.start(watching, "page-tests"), null, () -> { });
        FrontEndRunner.PageTests called = FrontEndRunner.PageTests.running(ManagedProcess.start(watching, "page-tests"), ManagedProcess.start(watching, "page-application"), () -> { });
        try {
            assertFalse(DevAndTestRunner.pagesStartAgain(run, web, List.of()));
            assertNull(DevAndTestRunner.whilePagesTested(run, () -> DevAndTestRunner.pagesStartAgain(run, web, List.of()), () -> null).run());

            Files.writeString(web.resolve("Shelf.integration.test.tsx"), "");
            assertTrue(DevAndTestRunner.pagesStartAgain(run, web, List.of()));
            assertEquals(DevAndTestRunner.RESTART, DevAndTestRunner.whilePagesTested(run, () -> DevAndTestRunner.pagesStartAgain(run, web, List.of()), () -> null).run());
            // so do they with the first test of a page, where there was none as they started
            FrontEndRunner.PageTests none = FrontEndRunner.PageTests.done(0);
            Path empty = Files.createDirectories(directory.resolve("empty"));
            DevAndTestRunner.Step watched = DevAndTestRunner.whilePagesTested(none, () -> DevAndTestRunner.pagesStartAgain(none, empty, List.of()), () -> null);
            assertNull(watched.run());
            Files.writeString(empty.resolve("Shelf.tsx"), "");
            assertNull(watched.run());
            Files.writeString(empty.resolve("Shelf.test.tsx"), "");
            assertEquals(DevAndTestRunner.RESTART, watched.run());
            // not where it is none of the tests that were asked for, nor where the application runs already
            assertFalse(DevAndTestRunner.pagesStartAgain(run, web, List.of(web.resolve("Shelf.test.tsx").toString())));
            assertFalse(DevAndTestRunner.pagesStartAgain(called, web, List.of()));

            // the tests of the pages by themselves: they are ended, and start again
            assertEquals(DevAndTestRunner.RESTART, DevAndTestRunner.watchedPages(other, () -> DevAndTestRunner.pagesStartAgain(other, web, List.of())));
            assertFalse(other.runs());
            assertEquals(1, DevAndTestRunner.watchedPages(FrontEndRunner.PageTests.done(1), () -> true));
        } finally {
            run.stop();
            other.stop();
            called.stop();
        }
    }
}
