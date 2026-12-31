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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The libraries of Micronaut among the npm packages of a project, and where the packages of a project of a
 * workspace are installed.
 */
class LibrariesTest {

    @TempDir
    Path directory;

    private Path project(Path at, String name, String format, String dependencies, String artifacts) throws IOException {
        Files.createDirectories(at);
        Files.writeString(at.resolve("package.json"), """
            {
              "name": "%s",
              "version": "1.0.0",
              "dependencies": { %s },
              "micronaut": {
                "core": "5.3.0",
                "platform": "5.2.4",
                %s
                "dependencies": { "runtime": [%s] }
              }
            }
            """.formatted(name, dependencies, format == null ? "" : "\"packaging\": { \"format\": \"" + format + "\" },", artifacts));
        return at.toRealPath();
    }

    @Test
    void aPackageIsALibraryOnlyWhereItsDescriptionSaysSo() throws IOException {
        Path app = project(directory.resolve("app"), "app", null,
            "\"plain\": \"1.0.0\", \"broken\": \"1.0.0\", \"undescribed\": \"1.0.0\", \"../outside\": \"1.0.0\", \"\": \"1.0.0\"", "");
        Path modules = app.resolve("node_modules");
        Files.createDirectories(modules.resolve("plain"));
        Files.writeString(modules.resolve("plain/package.json"), "{ \"name\": \"plain\" }");
        // what is no library may describe itself as it likes
        Files.createDirectories(modules.resolve("broken"));
        Files.writeString(modules.resolve("broken/package.json"), "{ \"name\": ");
        Files.createDirectories(modules.resolve("undescribed"));
        assertTrue(Libraries.of(Project.load(app)).isEmpty());

        // what says it is one and cannot be read is no library to leave out
        Files.writeString(modules.resolve("broken/package.json"), "{ \"name\": \"broken\", \"micronaut\": ");
        assertThrows(IllegalArgumentException.class, () -> Libraries.of(Project.load(app)));

        // nor is an application
        project(modules.resolve("broken"), "broken", null, "", "");
        assertTrue(assertThrows(IllegalStateException.class, () -> Libraries.of(Project.load(app))).getMessage().startsWith("broken, which app depends on, is an application"));
    }

    @Test
    void thePackagesOfAWorkspaceAreLinkedAgainWhereNpmInstalledSince() throws IOException {
        Path one = Files.createDirectories(directory.resolve("one/node_modules"));
        Path two = Files.createDirectories(directory.resolve("two/node_modules"));
        String before = NodeModules.installed(List.of(one, two));
        assertEquals(before, NodeModules.installed(List.of(one, two)));
        // npm writes .package-lock.json on every install, as one that adds a package to a scope
        Files.writeString(two.resolve(".package-lock.json"), "{}");
        Files.setLastModifiedTime(two.resolve(".package-lock.json"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 60_000));
        assertNotEquals(before, NodeModules.installed(List.of(one, two)));
    }

    private static void link(Path nodeModules, String name, Path target) throws IOException {
        Path link = nodeModules.resolve(name);
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, target);
    }

    @Test
    void aProjectByItselfHasItsOwnPackagesAndOneOfAWorkspaceThoseOfTheWorkspace() throws IOException {
        Path alone = project(directory.resolve("alone"), "alone", null, "", "");
        assertNull(NodeModules.workspace(alone));
        assertEquals(alone.resolve("node_modules"), Project.load(alone).nodeModules());
        // a directory above that happens to have packages is none of a workspace
        Files.createDirectories(directory.resolve("node_modules/zod"));
        assertEquals(alone.resolve("node_modules"), Project.load(alone).nodeModules());

        Path root = Files.createDirectories(directory.resolve("workspace")).toRealPath();
        Files.writeString(root.resolve("package.json"), "{ \"private\": true, \"workspaces\": [\"services/*\"] }");
        Path service = project(root.resolve("services/orders"), "orders", null, "", "");
        assertEquals(root, NodeModules.workspace(service));
        Files.createDirectories(root.resolve("node_modules/zod"));
        Files.createDirectories(root.resolve("node_modules/@scope/tool"));
        Files.createDirectories(root.resolve("node_modules/.bin"));
        assertEquals(root.resolve("node_modules"), Project.load(service).nodeModules());

        // the service has a version of its own of one package: the two directories are joined, its own first
        Files.createDirectories(service.resolve("node_modules/zod"));
        Files.writeString(service.resolve("node_modules/zod/own.txt"), "");
        Files.createDirectories(service.resolve("node_modules/@scope/other"));
        Path joined = Project.load(service).nodeModules();
        assertEquals(service.resolve(".micronaut/node_modules"), joined);
        assertTrue(Files.isRegularFile(joined.resolve("zod/own.txt")));
        assertTrue(Files.isSameFile(joined.resolve("@scope/tool"), root.resolve("node_modules/@scope/tool")));
        assertTrue(Files.isSameFile(joined.resolve("@scope/other"), service.resolve("node_modules/@scope/other")));
        assertFalse(Files.exists(joined.resolve(".bin")));

        // a package that is gone is no longer linked, and one that is installed elsewhere is linked there
        Files.delete(service.resolve("node_modules/zod/own.txt"));
        Files.delete(service.resolve("node_modules/zod"));
        Files.delete(root.resolve("node_modules/@scope/tool"));
        NodeModules.join(joined, NodeModules.installations(service));
        assertTrue(Files.isSameFile(joined.resolve("zod"), root.resolve("node_modules/zod")));
        assertFalse(Files.exists(joined.resolve("@scope/tool")));

        // pnpm names its workspace in a file of its own
        Path pnpm = Files.createDirectories(directory.resolve("pnpm")).toRealPath();
        Files.writeString(pnpm.resolve("pnpm-workspace.yaml"), "packages:\n  - 'services/*'\n");
        assertEquals(pnpm, NodeModules.workspace(project(pnpm.resolve("services/orders"), "orders", null, "", "")));
    }

    @Test
    void aLibraryIsAPackageThatSaysSoAndBringsItsClassesAndItsArtifacts() throws IOException {
        Path root = Files.createDirectories(directory.resolve("workspace")).toRealPath();
        Files.writeString(root.resolve("package.json"), "{ \"private\": true, \"workspaces\": [\"packages/*\", \"services/*\"] }");
        Path base = project(root.resolve("packages/base"), "@acme/base", "library", "", "\"io.micronaut:micronaut-management\", \"org.postgresql:postgresql:42.7.13\"");
        Path shared = project(root.resolve("packages/shared"), "@acme/shared", "library", "\"@acme/base\": \"*\", \"lodash\": \"^4\"", "\"io.micronaut.validation:micronaut-validation\"");
        Path service = project(root.resolve("services/orders"), "orders", null, "\"@acme/shared\": \"*\", \"zod\": \"^4\", \"published\": \"1.0.0\"",
            "\"io.micronaut:micronaut-http-server-netty\", \"org.postgresql:postgresql:42.7.9\"");
        Path nodeModules = Files.createDirectories(root.resolve("node_modules"));
        link(nodeModules, "@acme/base", base);
        link(nodeModules, "@acme/shared", shared);
        // a package that is none of Micronaut, and a library that was installed from a registry, with its jar
        Files.createDirectories(nodeModules.resolve("zod"));
        Files.writeString(nodeModules.resolve("zod/package.json"), "{ \"name\": \"zod\" }");
        Path published = project(nodeModules.resolve("published"), "published", "library", "", "\"io.micronaut:micronaut-management:5.0.0\"");
        Files.createDirectories(published.resolve("dist"));
        Files.writeString(published.resolve("dist/published-1.0.0.jar"), "");
        Files.createDirectories(base.resolve("resources"));

        Project project = Project.load(service);
        Libraries libraries = Libraries.of(project);

        // one a library depends on before that library
        assertEquals(List.of("@acme/base", "@acme/shared", "published"), libraries.all().stream().map(Libraries.Library::name).toList());
        assertEquals(Set.of("@acme/base", "@acme/shared", "published"), libraries.names());
        // what a library depends on that is no library is read for the application, as what it names itself
        assertEquals(List.of("lodash"), libraries.npmDependencies());
        assertEquals(List.of(true, true, false), libraries.all().stream().map(Libraries.Library::worked).toList());
        assertEquals(List.of(base.resolve(".micronaut/classes/main"), base.resolve("resources"), shared.resolve(".micronaut/classes/main"), published.resolve("dist/published-1.0.0.jar")),
            libraries.classpath());
        // the artifacts of the libraries after those of the project, and of one that both name the project's
        assertEquals(List.of("io.micronaut:micronaut-http-server-netty", "org.postgresql:postgresql:42.7.9", "io.micronaut:micronaut-management",
            "io.micronaut.validation:micronaut-validation"), libraries.merged(project.model()).settings().dependencies().runtime());
        assertEquals(project.model().settings().platformVersion(), libraries.merged(project.model()).settings().platformVersion());
        assertTrue(libraries.described().contains("@acme/shared"));
        // the sources of the libraries that are worked on are what a change is told by
        String before = libraries.written();
        Files.createDirectories(shared.resolve("src"));
        Files.writeString(shared.resolve("src/audit.ts"), "export const one = 1;\n");
        assertFalse(before.equals(libraries.written()));
        // of one that was installed, where it is alone
        assertTrue(libraries.written().contains(service + ": published -> " + published));
        assertTrue(libraries.written().contains(shared.resolve("package.json").toString()));
        assertFalse(libraries.written().contains(published.resolve("package.json").toString()));

        // a library compiles with the name other projects import it by
        List<String> options = new ArrayList<>(Project.load(shared).sourceOptions(true));
        assertEquals(List.of("--node-modules", nodeModules.toString(), "--tests-in", shared.resolve("test").toString(), "--name", "@acme/shared"), options);
        assertFalse(project.sourceOptions(true).contains("--name"));

        // a project without libraries is as it was
        Project alone = Project.load(base);
        assertTrue(Libraries.of(alone).isEmpty());
        assertSame(alone.model(), Libraries.of(alone).merged(alone.model()));
    }

    @Test
    void aLibraryThatChangesUnderARunningLauncherIsReadAgain() throws IOException {
        Path shared = project(directory.resolve("shared"), "shared", "library", "", "");
        Path service = project(directory.resolve("orders"), "orders", null, "\"shared\": \"*\"", "");
        link(service.resolve("node_modules"), "shared", shared);
        MicronautMain main = MicronautMain.load(MicronautMain.Options.parse(new String[] {"dev", "--project-dir", service.toString()}));
        assertEquals(List.of(), main.libraries().all().get(0).project().model().settings().dependencies().runtime());

        // the library is compiled against what it depends on now, not what it did as the launcher started
        project(shared, "shared", "library", "", "\"io.micronaut.validation:micronaut-validation\"");
        assertNotNull(main.readLibrariesAgain());
        assertEquals(List.of("io.micronaut.validation:micronaut-validation"), main.libraries().all().get(0).project().model().settings().dependencies().runtime());

        // in the middle of an edit: the libraries stay as they were read
        Files.writeString(shared.resolve("package.json"), "{ \"name\": \"shared\", \"micronaut\": ");
        assertNull(main.readLibrariesAgain());
        assertEquals(List.of("shared"), main.libraries().all().stream().map(Libraries.Library::name).toList());

        // nor is it no library any more where its file is empty or gone for a moment, as an editor writes it
        String known = main.libraries().written();
        Files.writeString(shared.resolve("package.json"), "");
        assertNull(main.readLibrariesAgain());
        Files.delete(shared.resolve("package.json"));
        assertNull(main.readLibrariesAgain());
        assertEquals(List.of("shared"), main.libraries().all().stream().map(Libraries.Library::name).toList());
        assertNotEquals(known, main.libraries().written());

        // it is watched still, and read once it is written
        String gone = main.libraries().written();
        project(shared, "shared", "library", "", "\"io.micronaut.cache:micronaut-cache-caffeine\"");
        assertNotEquals(gone, main.libraries().written());
        assertNotNull(main.readLibrariesAgain());
        assertEquals(List.of("io.micronaut.cache:micronaut-cache-caffeine"), main.libraries().all().get(0).project().model().settings().dependencies().runtime());

        // one that is moved is waited for until its package is linked to where it is now, which is watched from then on
        Path moved = Files.createDirectories(directory.resolve("libraries")).resolve("shared");
        String there = main.libraries().written();
        Path was = shared.toRealPath();
        Files.move(shared, moved);
        assertNotEquals(there, main.libraries().written());
        assertNull(main.readLibrariesAgain());
        assertEquals(was, main.libraries().all().get(0).project().directory());
        Path linked = service.resolve("node_modules/shared");
        Files.delete(linked);
        link(service.resolve("node_modules"), "shared", moved);
        String watched = main.readLibrariesAgain();
        assertEquals(moved.toRealPath(), main.libraries().all().get(0).project().directory());
        assertEquals(watched, main.libraries().written());
        Files.writeString(Files.createDirectories(moved.resolve("src")).resolve("audit.ts"), "export const audit = 1;");
        assertNotEquals(watched, main.libraries().written());

        // and so is a copy it is linked to while the one before it stays where it was
        String before = main.libraries().written();
        Path copied = project(directory.resolve("copy"), "shared", "library", "", "");
        Files.delete(linked);
        link(service.resolve("node_modules"), "shared", copied);
        assertNotEquals(before, main.libraries().written());
        assertNotNull(main.readLibrariesAgain());
        assertEquals(copied.toRealPath(), main.libraries().all().get(0).project().directory());

        // one that says it is no library, in a file written whole, is none
        Files.writeString(copied.resolve("package.json"), "{ \"name\": \"shared\" }");
        assertNotNull(main.readLibrariesAgain());
        assertTrue(main.libraries().isEmpty());
    }

    @Test
    void whatIsNoLibraryIsRefusedWithWhatToDo() throws IOException {
        Path application = project(directory.resolve("billing"), "billing", null, "", "");
        Path service = project(directory.resolve("orders"), "orders", null, "\"billing\": \"*\", \"unbuilt\": \"1.0.0\"", "");
        link(service.resolve("node_modules"), "billing", application);
        assertEquals("billing, which orders depends on, is an application: a library says \"packaging\": { \"format\": \"library\" } in the \"micronaut\" field of its package.json",
            assertThrows(IllegalStateException.class, () -> Libraries.of(Project.load(service))).getMessage());

        Files.delete(service.resolve("node_modules/billing"));
        project(service.resolve("node_modules/unbuilt"), "unbuilt", "library", "", "");
        assertEquals("The package unbuilt is a library of Micronaut and has no dist/unbuilt-1.0.0.jar: it is published with the jar that `micronaut build` writes",
            assertThrows(IllegalStateException.class, () -> Libraries.of(Project.load(service))).getMessage());

        // two libraries that depend on each other
        Path one = project(directory.resolve("one"), "one", "library", "\"two\": \"*\"", "");
        Path two = project(directory.resolve("two"), "two", "library", "\"one\": \"*\"", "");
        link(one.resolve("node_modules"), "two", two);
        link(two.resolve("node_modules"), "one", one);
        assertEquals("The library one depends on itself, by way of two",
            assertThrows(IllegalStateException.class, () -> Libraries.of(Project.load(one))).getMessage());
    }

    @Test
    void aKnownLibraryIsNotLostNorReplacedByAnotherCopyWhileItsFileIsWritten() throws IOException {
        Path shared = project(directory.resolve("shared"), "shared", "library", "", "");
        Path service = project(directory.resolve("orders"), "orders", null, "\"shared\": \"*\"", "");
        link(service.resolve("node_modules"), "shared", shared);
        // another copy of the package, as published, further up
        Path copy = project(directory.resolve("node_modules/shared"), "shared", "library", "", "");
        Files.writeString(Files.createDirectories(copy.resolve("dist")).resolve("shared-1.0.0.jar"), "jar");
        Project project = Project.load(service);
        Libraries libraries = Libraries.of(project);
        assertEquals(shared.toRealPath(), libraries.all().get(0).project().directory());

        Path description = shared.resolve("package.json");
        String written = Files.readString(description);
        for (String unwritten : List.of("", "[]", "null", "{ \"name\": ")) {
            Files.writeString(description, unwritten);
            assertThrows(IOException.class, () -> libraries.again(project), unwritten);
        }
        Files.delete(description);
        String without = libraries.written();
        assertThrows(IOException.class, () -> libraries.again(project));
        Files.writeString(description, written);
        assertNotEquals(without, libraries.written());
        assertEquals(shared.toRealPath(), libraries.again(project).all().get(0).project().directory());

        // nor while it is moved and its link leads nowhere
        Path moved = directory.resolve("moved");
        Files.move(shared, moved);
        assertThrows(IOException.class, () -> libraries.again(project));
        Files.move(moved, shared);

        // a package that is uninstalled is the copy further up, until it is installed again
        Path link = service.resolve("node_modules/shared");
        Files.delete(link);
        Libraries above = libraries.again(project);
        assertEquals(copy.toRealPath(), above.all().get(0).project().directory());
        String before = above.written();
        link(service.resolve("node_modules"), "shared", shared);
        assertNotEquals(before, above.written());
        assertEquals(shared.toRealPath(), above.again(project).all().get(0).project().directory());
    }

    @Test
    void aLibraryIsLookedForFromEachProjectThatDependsOnIt() throws IOException {
        Path shared = project(directory.resolve("shared"), "shared", "library", "", "");
        Path one = project(directory.resolve("one"), "one", "library", "\"shared\": \"*\"", "");
        Path two = project(directory.resolve("two"), "two", "library", "\"shared\": \"*\"", "");
        Path service = project(directory.resolve("orders"), "orders", null, "\"one\": \"*\", \"two\": \"*\"", "");
        link(directory.resolve("node_modules"), "shared", shared);
        link(service.resolve("node_modules"), "one", one);
        link(service.resolve("node_modules"), "two", two);
        Project project = Project.load(service);
        Libraries libraries = Libraries.of(project);
        // it is compiled once
        assertEquals(List.of("shared", "one", "two"), libraries.all().stream().map(Libraries.Library::name).toList());

        // npm installs another copy for the second of them, and changes no package.json
        String before = libraries.written();
        assertEquals(before, libraries.written());
        Path nearer = project(directory.resolve("nearer"), "shared", "library", "", "");
        link(two.resolve("node_modules"), "shared", nearer);
        assertNotEquals(before, libraries.written());
        assertEquals(List.of(shared.toRealPath(), one.toRealPath(), nearer.toRealPath(), two.toRealPath()),
            libraries.again(project).all().stream().map(library -> library.project().directory()).toList());
    }

    @Test
    void aLibraryUnderTwoNamesIsOneWithBoth() throws IOException {
        Path shared = project(directory.resolve("shared"), "shared", "library", "\"zod\": \"*\"", "");
        Path service = project(directory.resolve("orders"), "orders", null, "\"shared\": \"*\", \"common\": \"npm:shared@*\", \"zod\": \"*\"", "");
        link(service.resolve("node_modules"), "shared", shared);
        link(service.resolve("node_modules"), "common", shared);
        Libraries libraries = Libraries.of(Project.load(service));
        assertEquals(1, libraries.all().size());
        // neither is an npm package whose JavaScript is packaged
        assertEquals(Set.of("shared", "common"), libraries.names());
        assertEquals(Set.of("zod"), Set.copyOf(libraries.npmDependencies()));
    }

    @Test
    void theLibrariesStayWhatTheyAreWhileNpmChangesThePackagesOfAWorkspace() throws IOException {
        Path root = Files.createDirectories(directory.resolve("workspace")).toRealPath();
        Files.writeString(root.resolve("package.json"), "{ \"private\": true, \"workspaces\": [\"packages/*\", \"services/*\"] }");
        Path shared = project(root.resolve("packages/shared"), "@acme/shared", "library", "", "");
        Path service = project(root.resolve("services/orders"), "orders", null, "\"@acme/shared\": \"*\"", "");
        link(root.resolve("node_modules"), "@acme/shared", shared);
        Files.createDirectories(service.resolve("node_modules/zod"));
        Project project = Project.load(service);
        Libraries libraries = Libraries.of(project);
        String before = libraries.written();
        assertEquals(service.resolve(".micronaut/node_modules"), project.nodeModules());

        // the packages cannot be joined for a moment, here since a file is in the place of the directory above theirs
        Path aside = directory.resolve("aside");
        Files.move(project.state(), aside);
        Files.writeString(project.state(), "");
        assertThrows(UncheckedIOException.class, project::nodeModules);
        assertEquals(before, libraries.written());
        assertThrows(IOException.class, () -> libraries.again(project));

        Files.delete(project.state());
        assertEquals(before, libraries.written());
        assertEquals(List.of("@acme/shared"), libraries.again(project).all().stream().map(Libraries.Library::name).toList());
    }

    @Test
    void theJarOfALibraryHasItsClassesAndIsTheSameEachTime() throws IOException {
        Path classes = Files.createDirectories(directory.resolve("classes/shared"));
        Files.writeString(classes.resolve("Audit.class"), "classes");
        Path resources = Files.createDirectories(directory.resolve("resources/shared"));
        Files.writeString(resources.resolve("Audit.class"), "resources");
        Files.writeString(resources.resolve("audit.txt"), "text");
        List<Path> roots = List.of(directory.resolve("classes"), directory.resolve("resources"), directory.resolve("none"));

        Path first = directory.resolve("dist/first.jar");
        LibraryJar.write(first, roots, "@acme/shared", "1.0.0");
        Path second = directory.resolve("dist/second.jar");
        LibraryJar.write(second, roots, "@acme/shared", "1.0.0");

        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));
        try (JarFile jar = new JarFile(first.toFile())) {
            // a directory has an entry: the class path is asked for the directory the beans of a library are listed in
            assertEquals(List.of("META-INF/", "META-INF/MANIFEST.MF", "shared/", "shared/Audit.class", "shared/audit.txt"), jar.stream().map(entry -> entry.getName()).toList());
            assertEquals("@acme/shared", jar.getManifest().getMainAttributes().getValue("Implementation-Title"));
            // of a file two directories have, that of the first
            assertEquals("classes", new String(jar.getInputStream(jar.getEntry("shared/Audit.class")).readAllBytes()));
        }
    }

    @Test
    void libraryJarMergesServicesAcrossRootsAndRejectsControlCharacters(@TempDir Path tempDir) throws IOException {
        Path firstRoot = Files.createDirectories(tempDir.resolve("r1/META-INF/services"));
        Files.writeString(firstRoot.resolve("example.Service"), "# comment\nexample.One\n");
        Path secondRoot = Files.createDirectories(tempDir.resolve("r2/META-INF/services"));
        Files.writeString(secondRoot.resolve("example.Service"), "example.One\nexample.Two\n");

        Path out = tempDir.resolve("merged.jar");
        LibraryJar.write(out, List.of(tempDir.resolve("r1"), tempDir.resolve("r2")), "lib", "1.0");
        try (JarFile jar = new JarFile(out.toFile())) {
            String merged = new String(jar.getInputStream(jar.getEntry("META-INF/services/example.Service")).readAllBytes(), StandardCharsets.UTF_8);
            assertEquals("example.One\nexample.Two\n", merged);
        }
        assertThrows(IllegalArgumentException.class, () -> LibraryJar.write(out, List.of(), "bad\nname", "1.0"));
    }

    @Test
    void hoistedLibraryAndLibraryBomsExclusionsRepositoriesAreMerged(@TempDir Path tempDir) throws IOException {
        Path ws = Files.createDirectories(tempDir.resolve("ws")).toRealPath();
        Files.writeString(ws.resolve("package.json"), "{ \"private\": true, \"workspaces\": [\"app\", \"lib-a\"] }");
        Files.createDirectories(ws.resolve("node_modules/lib-b/dist"));
        Files.writeString(ws.resolve("node_modules/lib-b/dist/lib-b-1.0.0.jar"), "");
        Files.writeString(ws.resolve("node_modules/lib-b/package.json"), """
            {
              "name": "lib-b",
              "version": "1.0.0",
              "micronaut": {
                "packaging": { "format": "library" },
                "repositories": ["https://repo.example.com"],
                "dependencies": {
                  "boms": ["com.example:lib-bom:1.0.0"],
                  "exclusions": ["commons-logging:commons-logging"],
                  "artifactExclusions": { "io.micronaut:micronaut-http": ["org.slf4j:slf4j-api"] },
                  "runtime": ["com.example:dep:1.0.0"]
                }
              }
            }
            """);
        Path libA = Files.createDirectories(ws.resolve("lib-a"));
        Files.writeString(libA.resolve("package.json"), """
            {
              "name": "lib-a",
              "version": "1.0.0",
              "dependencies": { "lib-b": "1.0.0" },
              "micronaut": {
                "packaging": { "format": "library" },
                "repositories": ["maven-repo", "mavenCentral"],
                "dependencies": { "runtime": [] }
              }
            }
            """);
        link(ws.resolve("node_modules"), "lib-a", libA);
        Path app = Files.createDirectories(ws.resolve("app"));
        Files.writeString(app.resolve("package.json"), """
            {
              "name": "app",
              "version": "1.0.0",
              "dependencies": { "lib-a": "*" },
              "micronaut": {
                "platform": "5.2.6",
                "dependencies": { "runtime": [] }
              }
            }
            """);
        Project loaded = Project.load(app);
        Libraries libs = Libraries.of(loaded);
        assertEquals(List.of("lib-b", "lib-a"), libs.all().stream().map(Libraries.Library::name).toList());
        var merged = libs.merged(loaded.model()).settings();
        assertTrue(merged.repositories().contains("https://repo.example.com"));
        // a repository beside the library is found from the application's directory as well
        assertTrue(merged.repositories().contains(libA.resolve("maven-repo").toString()), merged.repositories().toString());
        assertTrue(merged.repositories().contains("mavenCentral"));
        assertEquals(ws.resolve("lib-a/maven-repo").toString(), Libraries.declaredFrom(app, "../lib-a/maven-repo"));
        assertEquals("file:repo", Libraries.declaredFrom(app, "file:repo"));
        assertTrue(merged.dependencies().boms().contains("com.example:lib-bom:1.0.0"));
        assertTrue(merged.dependencies().exclusions().contains("commons-logging:commons-logging"));
        assertEquals(List.of("org.slf4j:slf4j-api"), merged.dependencies().artifactExclusions().get("io.micronaut:micronaut-http"));
    }

    @Test
    void aClassifiedJarIsAnotherArtifactThanTheJarOfItsModule() {
        List<String> runtime = new ArrayList<>(List.of("io.netty:netty-transport-native-epoll:4.2.0"));
        Libraries.addIfModuleAbsent(runtime, "io.netty:netty-transport-native-epoll:jar:linux-x86_64:4.2.0");
        Libraries.addIfModuleAbsent(runtime, "io.netty:netty-transport-native-epoll:4.1.0");
        Libraries.addIfModuleAbsent(runtime, "io.netty:netty-transport-native-epoll:jar:linux-x86_64:4.1.0");
        Libraries.addIfModuleAbsent(runtime, "io.netty:netty-transport-native-epoll:pom:4.2.0");
        assertEquals(List.of("io.netty:netty-transport-native-epoll:4.2.0",
            "io.netty:netty-transport-native-epoll:jar:linux-x86_64:4.2.0",
            "io.netty:netty-transport-native-epoll:pom:4.2.0"), runtime);
        assertEquals(Libraries.identity("a:b"), Libraries.identity("a:b:jar:1"));
    }
}
