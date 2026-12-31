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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrontEndTest {

    @TempDir
    Path directory;

    @Test
    void theEntriesOfTheBundlesAreFoundByTheirNames() throws IOException {
        assertNull(FrontEnd.entry(directory, "server"));
        Files.writeString(directory.resolve("server.js"), "");
        Files.writeString(directory.resolve("client.ts"), "");
        assertEquals(directory.resolve("server.js"), FrontEnd.entry(directory, "server"));
        assertEquals(directory.resolve("client.ts"), FrontEnd.entry(directory, "client"));
        // a file with JSX before one without
        Files.writeString(directory.resolve("server.tsx"), "");
        assertEquals(directory.resolve("server.tsx"), FrontEnd.entry(directory, "server"));
    }

    @Test
    void theBundleOfTheServerIsAModuleThatKeepsItsNamesAndTheBrowsersIsAScript() {
        Path esbuild = Path.of("/bin/esbuild");
        Path entry = Path.of("/web/server.tsx");
        Path output = Path.of("/out/views/ssr-components.mjs");
        List<String> server = FrontEnd.bundle(esbuild, entry, output, true, false, false);
        // the paths as the platform writes them
        assertEquals(List.of(esbuild.toString(), entry.toString(), "--bundle", "--platform=browser", "--jsx=automatic",
            "--define:process.env.NODE_ENV=\"production\"", "--log-level=warning", "--outfile=" + output, "--format=esm", "--keep-names"), server);

        List<String> browser = FrontEnd.bundle(esbuild, Path.of("/web/client.tsx"), Path.of("/out/static/client.js"), false, false, false);
        assertTrue(browser.containsAll(List.of("--format=iife", "--minify")), browser.toString());
        assertFalse(browser.contains("--keep-names"));

        // in development mode it is not minified, has its source map, and is written again when a file changes
        List<String> watched = FrontEnd.bundle(esbuild, Path.of("/web/client.tsx"), Path.of("/out/static/client.js"), false, true, true);
        assertTrue(watched.containsAll(List.of("--define:process.env.NODE_ENV=\"development\"", "--sourcemap=inline", "--watch=forever")), watched.toString());
        assertFalse(watched.contains("--minify"));

        // server SSR bundles also include inline sourcemaps in development mode
        List<String> serverDev = FrontEnd.bundle(esbuild, entry, output, true, true, false);
        assertTrue(serverDev.containsAll(List.of("--format=esm", "--keep-names", "--sourcemap=inline")), serverDev.toString());
        assertFalse(serverDev.contains("--minify"));
    }

    @Test
    void aLinkToATestOfThePagesIsOneAndALinkThatLeadsToNoFileIsNone() throws IOException {
        Path web = Files.createDirectories(directory.resolve("web"));
        Path shared = Files.writeString(Files.createDirectories(directory.resolve("shared")).resolve("Shelf.test.tsx"), "text");
        Path link = web.resolve("Shelf.test.tsx");
        try {
            Files.createSymbolicLink(link, shared);
            Files.createSymbolicLink(web.resolve("Loop.test.tsx"), web.resolve("Loop.test.tsx"));
            Files.createSymbolicLink(web.resolve("Gone.test.tsx"), directory.resolve("gone"));
            Files.createSymbolicLink(web.resolve("Directory.test.tsx"), shared.getParent());
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("no symbolic links here: " + e);
        }
        assertEquals(List.of(link), FrontEnd.tests(web));

        // the front end may be a link itself, to a directory of any name: its tests are named as the project names it
        Path pages = Files.createDirectories(directory.resolve("packages/dist"));
        Files.writeString(Files.createDirectories(pages.resolve("shelf")).resolve("Shelf.test.tsx"), "text");
        Files.writeString(Files.createDirectories(pages.resolve("node_modules/x")).resolve("x.test.js"), "text");
        Path linked = Files.createSymbolicLink(directory.resolve("linked"), pages);
        List<Path> tests = FrontEnd.tests(linked);
        assertEquals(List.of(linked.resolve("shelf/Shelf.test.tsx")), tests);
        assertTrue(FrontEnd.runTests(directory.resolve("node_modules"), linked, null, List.of(linked.relativize(tests.get(0)).toString()), false)
            .contains("shelf/Shelf.test.tsx"));

        // where it leads nowhere for a moment it has none, and has them again as what it leads to is back
        Path aside = directory.resolve("aside");
        Files.move(pages, aside);
        assertEquals(List.of(), FrontEnd.tests(linked));
        Files.move(aside, pages);
        assertEquals(tests, FrontEnd.tests(linked));
    }

    @Test
    void theTestsOfThePagesAreTheTestFilesOfTheFrontEndAndRunOnNodeWithTheDomTheProjectInstalls() throws IOException {
        Path web = Files.createDirectories(directory.resolve("web/pages"));
        Path modules = Files.createDirectories(directory.resolve("node_modules"));
        assertEquals(List.of(), FrontEnd.tests(web.getParent()));
        Files.writeString(web.resolve("Shelf.test.tsx"), "");
        Files.writeString(web.getParent().resolve("api.spec.ts"), "");
        Files.writeString(web.resolve("Shelf.tsx"), "");
        // not the client the build writes, and not a package
        Files.writeString(Files.createDirectories(web.getParent().resolve("generated")).resolve("server.test.ts"), "");
        Files.writeString(Files.createDirectories(web.getParent().resolve("node_modules/x")).resolve("x.test.js"), "");
        assertEquals(List.of(web.getParent().resolve("api.spec.ts"), web.resolve("Shelf.test.tsx")), FrontEnd.tests(web.getParent()));

        // without a DOM installed the tests run without one
        Path root = web.getParent();
        assertNull(FrontEnd.environment(modules, root));
        assertEquals(List.of("node", modules.resolve("vitest/vitest.mjs").toString(), "run", "--root", root.toString()), FrontEnd.runTests(modules, root, null, List.of(), false));
        Files.createDirectories(modules.resolve("happy-dom"));
        assertEquals("happy-dom", FrontEnd.environment(modules, root));
        Files.createDirectories(modules.resolve("jsdom"));
        assertEquals("jsdom", FrontEnd.environment(modules, root));
        assertEquals(List.of("node", modules.resolve("vitest/vitest.mjs").toString(), "run", "--root", root.toString(), "--environment", "jsdom", "-t", "adds", "Shelf.test.tsx"),
            FrontEnd.runTests(modules, root, "adds", List.of("Shelf.test.tsx"), false));
        // under --watch Vitest goes on and runs them again as they change
        assertEquals(List.of("node", modules.resolve("vitest/vitest.mjs").toString(), "watch", "--root", root.toString(), "--environment", "jsdom", "Shelf.test.tsx"),
            FrontEnd.runTests(modules, root, null, List.of("Shelf.test.tsx"), true));
        // a test named as one of the page with the application asks for the application, where it is among those that run
        List<Path> tests = FrontEnd.tests(root);
        assertFalse(FrontEnd.needsApplication(root, tests, List.of()));
        Path live = Files.writeString(web.resolve("Shelf.integration.test.tsx"), "");
        tests = FrontEnd.tests(root);
        assertTrue(FrontEnd.needsApplication(root, tests, List.of()));
        assertTrue(FrontEnd.needsApplication(root, tests, List.of(live.toString())));
        assertTrue(FrontEnd.needsApplication(root, tests, List.of(web.toString())));
        assertFalse(FrontEnd.needsApplication(root, tests, List.of(web.resolve("Shelf.test.tsx").toString())));
        assertFalse(FrontEnd.needsApplication(root, tests, List.of(root.resolve("api.spec.ts").toString())));
        Files.delete(live);
        // a configuration of Vitest in the front end says the environment itself
        Files.writeString(root.resolve("vitest.config.ts"), "");
        assertNull(FrontEnd.environment(modules, root));
        // and one in CommonJS does too
        Files.delete(root.resolve("vitest.config.ts"));
        assertEquals("jsdom", FrontEnd.environment(modules, root));
        Files.writeString(root.resolve("vite.config.cjs"), "");
        assertNull(FrontEnd.environment(modules, root));
    }

    @Test
    void whatACompilationWroteIsStaleWhereItIsMissingOrASourceIsNewer() throws IOException {
        Path sources = Files.createDirectories(directory.resolve("src/shop"));
        Path source = Files.writeString(sources.resolve("orders.ts"), "");
        Path written = directory.resolve("web/generated/server.ts");
        assertTrue(FrontEnd.stale(written, directory.resolve("src")));

        Files.createDirectories(written.getParent());
        Files.writeString(written, "");
        Files.setLastModifiedTime(source, FileTime.from(Instant.parse("2026-11-27T10:00:00Z")));
        Files.setLastModifiedTime(written, FileTime.from(Instant.parse("2026-11-27T10:00:05Z")));
        assertFalse(FrontEnd.stale(written, directory.resolve("src")));

        Files.setLastModifiedTime(source, FileTime.from(Instant.parse("2026-11-27T10:00:09Z")));
        assertTrue(FrontEnd.stale(written, directory.resolve("src")));
        // a project without sources has nothing that could be newer
        assertFalse(FrontEnd.stale(written, directory.resolve("nothing")));
    }

    @Test
    void testsSkipGeneratedGitDistAndNodeModulesAndNormalizeVitestFiltersAndBin() throws IOException {
        Path web = Files.createDirectories(directory.resolve("web-filter/pages"));
        Path root = web.getParent();
        Files.writeString(Files.createDirectories(root.resolve(".git/hooks")).resolve("pre.test.ts"), "");
        Files.writeString(Files.createDirectories(root.resolve("dist")).resolve("bundle.test.js"), "");
        Files.writeString(Files.createDirectories(root.resolve("generated")).resolve("client.test.ts"), "");
        Files.writeString(Files.createDirectories(root.resolve("node_modules/pkg")).resolve("pkg.test.ts"), "");
        Path unit = Files.writeString(web.resolve("Card.test.tsx"), "");
        Path integration = Files.writeString(web.resolve("Card.integration.test.tsx"), "");

        assertEquals(List.of(integration, unit), FrontEnd.tests(root));

        Path modules = Files.createDirectories(directory.resolve("nm-bin"));
        Path vitestDir = Files.createDirectories(modules.resolve("vitest"));
        Files.writeString(vitestDir.resolve("package.json"), "{\"name\":\"vitest\",\"bin\":{\"vitest\":\"dist/cli.mjs\"}}");

        List<String> cmd = FrontEnd.runTests(modules, root, null,
            List.of("pages\\Card.integration.test.tsx", root.resolve("pages/Card.test.tsx").toString()), false);
        assertEquals(
            List.of("node", vitestDir.resolve("dist/cli.mjs").toString(), "run", "--root", root.toString(),
                "pages/Card.integration.test.tsx", "pages/Card.test.tsx"),
            cmd);
        // the front end itself asked for beside a file of it is every test, and no filter
        assertEquals(List.of("node", vitestDir.resolve("dist/cli.mjs").toString(), "run", "--root", root.toString()),
            FrontEnd.runTests(modules, root, null, List.of("pages/Card.test.tsx", root.toString()), false));

        assertTrue(FrontEnd.needsApplication(root, List.of(unit, integration), List.of("pages\\Card.integration.test.tsx")));
        assertFalse(FrontEnd.needsApplication(root, List.of(unit, integration), List.of("pages/Card.test.tsx")));
    }

    @Test
    void staleDetectsWorkedLibraryEditsAndSourceDeletions() throws IOException {
        Path appSrc = Files.createDirectories(directory.resolve("app/src"));
        Path libSrc = Files.createDirectories(directory.resolve("lib/src"));
        Path appFile = Files.writeString(appSrc.resolve("app.ts"), "a");
        Path extraFile = Files.writeString(appSrc.resolve("removed.ts"), "r");
        Path libFile = Files.writeString(libSrc.resolve("lib.ts"), "l");
        Path written = directory.resolve("app/web/generated/server.ts");
        Path stamp = directory.resolve("app/.micronaut/front-end-client.inputs");
        Files.createDirectories(written.getParent());
        Files.writeString(written, "");

        List<Path> roots = List.of(appSrc, libSrc);
        FrontEnd.recordInputs(stamp, roots);
        FileTime t1 = FileTime.from(Instant.parse("2026-11-27T10:00:00Z"));
        FileTime t2 = FileTime.from(Instant.parse("2026-11-27T10:00:05Z"));
        Files.setLastModifiedTime(appFile, t1);
        Files.setLastModifiedTime(extraFile, t1);
        Files.setLastModifiedTime(libFile, t1);
        Files.setLastModifiedTime(written, t2);
        FrontEnd.recordInputs(stamp, roots);
        assertFalse(FrontEnd.stale(written, roots, stamp));

        // worked library edit makes generated client stale even when app sources didn't change
        Files.setLastModifiedTime(libFile, FileTime.from(Instant.parse("2026-11-27T10:00:10Z")));
        assertTrue(FrontEnd.stale(written, roots, stamp));

        FrontEnd.recordInputs(stamp, roots);
        Files.setLastModifiedTime(written, FileTime.from(Instant.parse("2026-11-27T10:00:15Z")));
        assertFalse(FrontEnd.stale(written, roots, stamp));

        // deleting a source file also makes generated client stale
        Files.delete(extraFile);
        assertTrue(FrontEnd.stale(written, roots, stamp));
    }

    @Test
    void vitestRunsFromTheBinItsPackageNamesWithinThePackage() throws IOException {
        Path modules = directory.resolve("node_modules");
        Path vitest = Files.createDirectories(modules.resolve("vitest"));
        Path packageJson = vitest.resolve("package.json");
        Path web = directory.resolve("web");
        // a bin that is a path
        Files.writeString(packageJson, "{\"bin\": \"cli.mjs\"}");
        assertEquals(vitest.resolve("cli.mjs").toString(), FrontEnd.runTests(modules, web, null, List.of(), false).get(1));
        // the one bin of a package, by any name
        Files.writeString(packageJson, "{\"bin\": {\"vt\": \"bin/vt.mjs\"}}");
        assertEquals(vitest.resolve("bin/vt.mjs").toString(), FrontEnd.runTests(modules, web, null, List.of(), false).get(1));
        // else the entry Vitest has: for bins none of which is vitest, a bin that is no path, a path out of the
        // package, and metadata that is no object or no JSON
        for (String metadata : List.of("{\"bin\": {\"a\": \"a.mjs\", \"b\": \"b.mjs\"}}", "{\"bin\": {\"vitest\": 1}}", "{\"bin\": \"../evil.mjs\"}",
            "{\"bin\": \" \"}", "{}", "[]", "{ not json")) {
            Files.writeString(packageJson, metadata);
            assertEquals(vitest.resolve("vitest.mjs").toString(), FrontEnd.runTests(modules, web, null, List.of(), false).get(1), metadata);
        }
    }

    @Test
    void theFilesOfTheTestsArePassedToVitestRelativeToTheFrontEnd() {
        Path modules = directory.resolve("node_modules");
        Path web = Path.of("front");
        Path outside = directory.resolve("other/C.test.ts").toAbsolutePath();
        List<String> command = FrontEnd.runTests(modules, web, null,
            List.of("front/pages/A.test.ts", web.toAbsolutePath().resolve("B.test.ts").toString(), outside.toString(), "D.test.ts"), false);
        assertEquals(List.of("pages/A.test.ts", "B.test.ts", outside.toString().replace('\\', '/'), "D.test.ts"), command.subList(5, command.size()));
        // the directory the command runs in is every test, and no filter
        assertEquals(5, FrontEnd.runTests(modules, web, null, List.of("front/pages/A.test.ts", "."), false).size());
    }

    @Test
    void aTestIsSelectedAsVitestSelectsItByAPartOfItsPathInTheFrontEnd() throws IOException {
        Path web = directory.resolve("web");
        Path pages = Files.createDirectories(web.resolve("pages"));
        Path live = Files.writeString(pages.resolve("Cart.integration.test.tsx"), "");
        Path card = Files.writeString(pages.resolve("Card.integration.test.tsx"), "");
        Path unit = Files.writeString(pages.resolve("Card.test.tsx"), "");
        List<Path> tests = List.of(live, card, unit);
        assertTrue(FrontEnd.needsApplication(web, tests, List.of(web.toAbsolutePath().toString())));
        assertEquals(List.of(), FrontEnd.selected(web, tests, List.of(directory.resolve("elsewhere").toAbsolutePath().toString())));
        // the directory the command runs in has every test
        assertEquals(tests, FrontEnd.selected(web, tests, List.of(".")));
        // relative to the front end
        assertEquals(tests, FrontEnd.selected(web, tests, List.of("pages")));
        // a part of the path of a test, as Vitest takes it: the start of a name is every test that starts with it,
        // integration tests among them, whatever the case of its letters
        assertEquals(List.of(card, unit), FrontEnd.selected(web, tests, List.of(web.resolve("pages/Card").toAbsolutePath().toString())));
        assertTrue(FrontEnd.needsApplication(web, tests, List.of(web.resolve("pages/Card").toAbsolutePath().toString())));
        assertEquals(List.of(card, unit), FrontEnd.selected(web, tests, List.of("pages/card")));
        assertEquals(List.of(live), FrontEnd.selected(web, tests, List.of("Cart.integration")));
        // what has none is none
        assertEquals(List.of(), FrontEnd.selected(web, tests, List.of("pages/Gone.test.tsx")));
        assertFalse(FrontEnd.needsApplication(web, tests, List.of("pages/Gone.test.tsx")));
        assertFalse(FrontEnd.needsApplication(web, List.of(unit), List.of()));
    }

    @Test
    void thePagesAreCheckedWithoutWritingAnything() {
        Path tsc = directory.resolve("bin/tsc");
        Path web = directory.resolve("web");
        assertEquals(List.of(tsc.toString(), "-p", web.toString(), "--noEmit"), FrontEnd.check(tsc, web, false));
        assertEquals(List.of(tsc.toString(), "-p", web.toString(), "--noEmit", "--watch", "--preserveWatchOutput"), FrontEnd.check(tsc, web, true));
    }

    @Test
    void aTestThatIsRenamedAndRemovedAsTheTestsAreLookedForEndsNoLook() throws Exception {
        Path web = Files.createDirectories(directory.resolve("edited"));
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread editing = Thread.ofPlatform().start(() -> {
            try {
                while (!done.get()) {
                    for (int i = 0; i < 20; i++) {
                        Path page = Files.createDirectories(web.resolve("page" + i));
                        Files.move(Files.writeString(page.resolve("Shelf.tsx"), "text"), page.resolve("Shelf.test.tsx"));
                    }
                    for (int i = 0; i < 20; i++) {
                        Files.delete(web.resolve("page" + i).resolve("Shelf.test.tsx"));
                        Files.delete(web.resolve("page" + i));
                    }
                }
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        Path stamp = directory.resolve("edited.inputs");
        try {
            for (int i = 0; i < 300; i++) {
                assertTrue(FrontEnd.tests(web).size() <= 20);
                // reads each file it finds as well
                FrontEnd.recordInputs(stamp, List.of(web));
            }
        } finally {
            done.set(true);
            editing.join();
        }
        assertNull(failure.get());
    }

    @Test
    void aBundleThatIsAsItWasStaysAsItWasWritten() throws IOException {
        Path root = directory.resolve("out");
        Path output = root.resolve("static/client.js");
        Path record = directory.resolve("outputs/client.txt");
        Path staged = Files.createDirectories(directory.resolve("staged"));
        Files.writeString(staged.resolve("client.js"), "one");
        FrontEnd.replaceOutputs(root, output, staged, record);
        FileTime written = FileTime.fromMillis(1_700_000_000_000L);
        Files.setLastModifiedTime(output, written);

        // the same bundle again: a jar with it is no jar to write again
        Files.writeString(staged.resolve("client.js"), "one");
        FrontEnd.replaceOutputs(root, output, staged, record);
        assertEquals(written, Files.getLastModifiedTime(output));
        assertEquals(List.of("static/client.js"), Files.readAllLines(record));

        Files.writeString(staged.resolve("client.js"), "two");
        FrontEnd.replaceOutputs(root, output, staged, record);
        assertEquals("two", Files.readString(output));
        assertNotEquals(written, Files.getLastModifiedTime(output));
    }

    @Test
    void whatEsbuildWroteAsItWatchedGoesWithTheNextBundleAndBundlesArePublishedOneAtATime() throws Exception {
        Path root = directory.resolve("out");
        Path output = root.resolve("static/client.js");
        Path record = directory.resolve("outputs/client.txt");
        Path other = Files.writeString(Files.createDirectories(root.resolve("views")).resolve("ssr-components.mjs"), "server");
        Path staged = Files.createDirectories(directory.resolve("staged"));
        Files.writeString(staged.resolve("client.js"), "one");
        FrontEnd.replaceOutputs(root, output, staged, record);

        // esbuild, watching, wrote the stylesheet of an import since taken away beside the bundle, which no record has
        Files.writeString(root.resolve("static/client.css"), "body {}");
        Files.writeString(staged.resolve("client.js"), "two");
        FrontEnd.replaceOutputs(root, output, staged, record);
        assertFalse(Files.exists(root.resolve("static/client.css")));
        assertEquals(List.of("static/client.js"), Files.readAllLines(record));
        assertEquals("server", Files.readString(other));

        // commands that bundle at the same time, each into a staging directory of its own, publish one after the
        // other: what is there is what one of them wrote, and the record is of it
        ExecutorService commands = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> published = new ArrayList<>();
            for (int run = 0; run < 16; run++) {
                int number = run;
                published.add(commands.submit(() -> {
                    Path own = Files.createTempDirectory(directory, "staged-");
                    Files.writeString(own.resolve("client.js"), Integer.toString(number));
                    if (number % 2 == 1) {
                        Files.writeString(own.resolve("client.css"), "body {}");
                    }
                    FrontEnd.replaceOutputs(root, output, own, record);
                    return null;
                }));
            }
            for (Future<?> run : published) {
                run.get();
            }
        } finally {
            commands.shutdownNow();
        }
        boolean styled = Integer.parseInt(Files.readString(output)) % 2 == 1;
        assertEquals(styled, Files.exists(root.resolve("static/client.css")));
        assertEquals(styled ? List.of("static/client.css", "static/client.js") : List.of("static/client.js"), Files.readAllLines(record));
    }

    @Test
    void whatABundleWroteTakesThePlaceOfWhatItWroteBeforeAndWhatItNoLongerWritesGoes() throws IOException {
        Path root = directory.resolve("out");
        Path output = root.resolve("static/client.js");
        Path record = directory.resolve("outputs/client.txt");
        Path other = Files.writeString(Files.createDirectories(root.resolve("views")).resolve("ssr-components.mjs"), "server");

        // a bundle and the stylesheet of the CSS its entry imports
        Path staged = Files.createDirectories(directory.resolve("staged"));
        Files.writeString(staged.resolve("client.js"), "one");
        Files.writeString(staged.resolve("client.css"), "body {}");
        FrontEnd.replaceOutputs(root, output, staged, record);
        assertEquals("one", Files.readString(output));
        assertTrue(Files.isRegularFile(root.resolve("static/client.css")));
        assertEquals(List.of("static/client.css", "static/client.js"), Files.readAllLines(record));

        // the entry no longer imports CSS: its stylesheet goes
        Files.writeString(staged.resolve("client.js"), "two");
        FrontEnd.replaceOutputs(root, output, staged, record);
        assertEquals("two", Files.readString(output));
        assertFalse(Files.exists(root.resolve("static/client.css")));
        assertEquals(List.of("static/client.js"), Files.readAllLines(record));

        // the entry was taken away: the bundle goes, and the record of it, and another bundle stays
        FrontEnd.replaceOutputs(root, output, null, record);
        assertFalse(Files.exists(output));
        assertFalse(Files.exists(record));
        assertEquals("server", Files.readString(other));

        // without a record, the bundle that was there before goes as well
        Files.writeString(output, "old");
        FrontEnd.replaceOutputs(root, output, null, record);
        assertFalse(Files.exists(output));
    }

    @Test
    void aSourceThatIsAFileIsComparedItselfAndWhatWasWrittenWithoutARecordOfItsInputsIsStale() throws IOException {
        Path source = Files.writeString(directory.resolve("lib.ts"), "");
        Path written = Files.writeString(directory.resolve("server.ts"), "");
        Files.setLastModifiedTime(source, FileTime.from(Instant.parse("2026-11-27T10:00:00Z")));
        Files.setLastModifiedTime(written, FileTime.from(Instant.parse("2026-11-27T10:00:05Z")));
        List<Path> roots = List.of(source, directory.resolve("missing"));
        assertFalse(FrontEnd.stale(written, roots, null));
        Files.setLastModifiedTime(source, FileTime.from(Instant.parse("2026-11-27T10:00:09Z")));
        assertTrue(FrontEnd.stale(written, roots, null));

        Files.setLastModifiedTime(source, FileTime.from(Instant.parse("2026-11-27T10:00:00Z")));
        Path stamp = directory.resolve("state/front-end-client.inputs");
        assertTrue(FrontEnd.stale(written, roots, stamp));
        FrontEnd.recordInputs(stamp, roots);
        assertTrue(Files.readString(stamp).startsWith(source.toAbsolutePath().normalize().toString().replace('\\', '/') + "\t0\t"));
        assertFalse(FrontEnd.stale(written, roots, stamp));
        // a file that is added is an input the record does not have
        Files.writeString(directory.resolve("missing"), "");
        assertTrue(FrontEnd.stale(written, roots, stamp));
        // and where there is no record to write, nothing is written
        FrontEnd.recordInputs(null, roots);
    }
}
