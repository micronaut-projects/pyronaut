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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The front end of a project: the pages a browser shows, which are sources of their own in a directory the project
 * names, as {@code "web": { "directory": "web" }}. The command bundles them after it compiled the server, since a
 * page imports the client the build of the server writes from its routes.
 *
 * <p>Two files of the directory are the entries of the two bundles, by their names: {@code server}, what Micronaut
 * Views renders on the server, written to {@value #SERVER_BUNDLE}, and {@code client}, what the browser loads,
 * written to {@value #BROWSER_BUNDLE}. Both are resources of the application. A directory with a
 * {@code tsconfig.json} is checked by the compiler of the project first. The bundler is esbuild, which the project
 * installs: its executable is run as it is, without Node.js.</p>
 *
 * <p>A test file of the directory is a test of a page. It runs on Node.js, with the Vitest the project installs
 * and a DOM that is emulated, and not in the application as the tests of the server do: {@code micronaut test}
 * runs both. A test file named {@code *.integration.test.*} is one whose page calls the application itself: the
 * command starts the application for those, in its test environment and with its test resources, and tells the
 * tests its address in the environment variable {@value #APPLICATION_URL}.</p>
 */
final class FrontEnd {

    /** Where the bundle the server renders is written, among the resources: where Micronaut Views looks for it. */
    static final String SERVER_BUNDLE = "views/ssr-components.mjs";

    /** Where the bundle of the browser is written, among the resources. */
    static final String BROWSER_BUNDLE = "static/client.js";

    /** The name of the file the build of the server writes its client to, in the directory the project names. */
    static final String CLIENT = "server.ts";

    /** The environment variable that tells a test of a page where the application is, where the command started it. */
    static final String APPLICATION_URL = "MICRONAUT_APPLICATION_URL";

    private static final List<String> EXTENSIONS = List.of(".tsx", ".ts", ".jsx", ".js");

    private static final Pattern INTEGRATION_TEST_FILE = Pattern.compile(".+\\.integration\\.(test|spec)\\.[cm]?[jt]sx?");

    private static final Pattern TEST_FILE = Pattern.compile(".+\\.(test|spec)\\.[cm]?[jt]sx?");

    private FrontEnd() {
    }

    /**
     * @param web  the directory of the front end
     * @param name the name of an entry, without its extension: {@code server} or {@code client}
     * @return the file of the entry, or null where the front end has none of the name
     */
    static Path entry(Path web, String name) {
        for (String extension : EXTENSIONS) {
            Path file = web.resolve(name + extension);
            if (Files.isRegularFile(file)) {
                return file;
            }
        }
        return null;
    }

    /**
     * @param esbuild     the executable of esbuild
     * @param entry       the file a bundle starts from
     * @param output      the file the bundle is written to
     * @param server      whether the bundle is the one the server renders, and not the browser's
     * @param development whether the bundle is for development mode: not minified, and with its source map
     * @param watch       whether esbuild goes on and writes the bundle again when a file of it changes
     * @return the command line that writes the bundle
     */
    static List<String> bundle(Path esbuild, Path entry, Path output, boolean server, boolean development, boolean watch) {
        List<String> command = new ArrayList<>(List.of(esbuild.toString(), entry.toString(), "--bundle", "--platform=browser", "--jsx=automatic",
            "--define:process.env.NODE_ENV=\"" + (development ? "development" : "production") + "\"", "--log-level=warning", "--outfile=" + output));
        if (server) {
            // a module, whose exports are the views by the names of their components
            command.addAll(List.of("--format=esm", "--keep-names"));
        } else {
            command.add("--format=iife");
            command.add(development ? "--sourcemap=inline" : "--minify");
        }
        if (watch) {
            // forever: the command ends it, and not the end of an input it does not have
            command.add("--watch=forever");
        }
        return command;
    }

    /**
     * @param web the directory of the front end
     * @return its test files, by the names Vitest goes by, in the order of their paths; none of the client the build
     *     writes and none of an installed package
     * @throws IOException if the directory cannot be read
     */
    static List<Path> tests(Path web) throws IOException {
        try (Stream<Path> files = Files.walk(web)) {
            return files.filter(Files::isRegularFile)
                .filter(file -> {
                    String relative = web.relativize(file).toString().replace('\\', '/');
                    return !relative.startsWith("generated/") && !relative.contains("node_modules/") && TEST_FILE.matcher(file.getFileName().toString()).matches();
                })
                .sorted()
                .toList();
        }
    }

    /**
     * @param tests    the test files of a front end
     * @param selected the files and directories that were asked for, or none for every test
     * @return whether a test that runs is one whose page calls the application, by its name
     */
    static boolean needsApplication(List<Path> tests, List<String> selected) {
        return tests.stream()
            .filter(test -> selected.isEmpty() || selected.stream().anyMatch(asked -> test.startsWith(Path.of(asked))))
            .anyMatch(test -> INTEGRATION_TEST_FILE.matcher(test.getFileName().toString()).matches());
    }

    /**
     * @param nodeModules the directory of the npm packages of the project
     * @param web         the directory of the front end
     * @return the DOM the tests of the pages run with: none where the front end has a configuration of Vitest, which
     *     says it; else the one the project installs, jsdom before happy-dom; else null, for a test without a DOM
     */
    static String environment(Path nodeModules, Path web) {
        for (String extension : List.of(".ts", ".mts", ".cts", ".js", ".mjs", ".cjs")) {
            if (Files.isRegularFile(web.resolve("vitest.config" + extension)) || Files.isRegularFile(web.resolve("vite.config" + extension))) {
                return null;
            }
        }
        for (String dom : List.of("jsdom", "happy-dom")) {
            if (Files.isDirectory(nodeModules.resolve(dom))) {
                return dom;
            }
        }
        return null;
    }

    /**
     * @param nodeModules the directory of the npm packages of the project
     * @param web         the directory of the front end
     * @param name        a regular expression the names of the tests to run match, or null for all
     * @param files       the test files to run, or none for all
     * @return the command line that runs the tests of the pages once, on Node.js
     */
    static List<String> runTests(Path nodeModules, Path web, String name, List<String> files) {
        List<String> command = new ArrayList<>(List.of("node", nodeModules.resolve("vitest").resolve("vitest.mjs").toString(), "run", "--root", web.toString()));
        String environment = environment(nodeModules, web);
        if (environment != null) {
            command.addAll(List.of("--environment", environment));
        }
        if (name != null) {
            command.addAll(List.of("-t", name));
        }
        command.addAll(files);
        return command;
    }

    /**
     * @param written a file a compilation of the sources writes
     * @param sources the directory of the sources
     * @return whether the file is missing, or older than a source: what it says may no longer be what they say
     * @throws IOException if the sources cannot be read
     */
    static boolean stale(Path written, Path sources) throws IOException {
        if (!Files.isRegularFile(written)) {
            return true;
        }
        if (!Files.isDirectory(sources)) {
            return false;
        }
        FileTime time = Files.getLastModifiedTime(written);
        try (Stream<Path> files = Files.walk(sources)) {
            return files.filter(Files::isRegularFile).anyMatch(file -> {
                try {
                    return Files.getLastModifiedTime(file).compareTo(time) > 0;
                } catch (IOException e) {
                    return true;
                }
            });
        }
    }
}
