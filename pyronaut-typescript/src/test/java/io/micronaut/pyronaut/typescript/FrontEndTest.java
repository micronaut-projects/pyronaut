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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertEquals(List.of("/bin/esbuild", "/web/server.tsx", "--bundle", "--platform=browser", "--jsx=automatic",
            "--define:process.env.NODE_ENV=\"production\"", "--log-level=warning", "--outfile=/out/views/ssr-components.mjs", "--format=esm", "--keep-names"), server);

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
        assertEquals(List.of("node", modules.resolve("vitest/vitest.mjs").toString(), "run", "--root", root.toString()), FrontEnd.runTests(modules, root, null, List.of()));
        Files.createDirectories(modules.resolve("happy-dom"));
        assertEquals("happy-dom", FrontEnd.environment(modules, root));
        Files.createDirectories(modules.resolve("jsdom"));
        assertEquals("jsdom", FrontEnd.environment(modules, root));
        assertEquals(List.of("node", modules.resolve("vitest/vitest.mjs").toString(), "run", "--root", root.toString(), "--environment", "jsdom", "-t", "adds", "Shelf.test.tsx"),
            FrontEnd.runTests(modules, root, "adds", List.of("Shelf.test.tsx")));
        // a test named as one of the page with the application asks for the application, where it is among those that run
        List<Path> tests = FrontEnd.tests(root);
        assertFalse(FrontEnd.needsApplication(tests, List.of()));
        Path live = Files.writeString(web.resolve("Shelf.integration.test.tsx"), "");
        tests = FrontEnd.tests(root);
        assertTrue(FrontEnd.needsApplication(tests, List.of()));
        assertTrue(FrontEnd.needsApplication(tests, List.of(live.toString())));
        assertTrue(FrontEnd.needsApplication(tests, List.of(web.toString())));
        assertFalse(FrontEnd.needsApplication(tests, List.of(web.resolve("Shelf.test.tsx").toString())));
        assertFalse(FrontEnd.needsApplication(tests, List.of(root.resolve("api.spec.ts").toString())));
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
            List.of("pages\\Card.integration.test.tsx", root.resolve("pages/Card.test.tsx").toString(), root.toString()));
        assertEquals(
            List.of("node", vitestDir.resolve("dist/cli.mjs").toString(), "run", "--root", root.toString(),
                "pages/Card.integration.test.tsx", "pages/Card.test.tsx"),
            cmd);

        assertTrue(FrontEnd.needsApplication(root, List.of(unit, integration), List.of("pages\\Card.integration.test.tsx")));
        assertFalse(FrontEnd.needsApplication(root, List.of(unit, integration), List.of("pages/Card.test.tsx")));
        assertTrue(FrontEnd.needsApplication(List.of(unit, integration), List.of("pages\\Card.integration.test.tsx")));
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
}
