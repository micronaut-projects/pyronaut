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
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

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

    private static final Set<String> SKIPPED_DIRECTORIES = Set.of("node_modules", "generated", ".git", "dist");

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
            if (development) {
                command.add("--sourcemap=inline");
            }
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
        List<Path> found = new ArrayList<>();
        Files.walkFileTree(web, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(web) && dir.getFileName() != null && SKIPPED_DIRECTORIES.contains(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && TEST_FILE.matcher(file.getFileName().toString()).matches()) {
                    found.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(found);
        return found;
    }

    /**
     * @param tests    the test files of a front end
     * @param selected the files and directories that were asked for, or none for every test
     * @return whether a test that runs is one whose page calls the application, by its name
     */
    static boolean needsApplication(List<Path> tests, List<String> selected) {
        return needsApplication(null, tests, selected);
    }

    /**
     * @param web      optional front-end directory used to resolve relative filter paths
     * @param tests    the test files of a front end
     * @param selected the files and directories that were asked for, or none for every test
     * @return whether a test that runs is one whose page calls the application, by its name
     */
    static boolean needsApplication(Path web, List<Path> tests, List<String> selected) {
        Path normalizedWeb = web == null ? null : web.toAbsolutePath().normalize();
        return tests.stream()
            .filter(test -> selected.isEmpty() || selected.stream().anyMatch(asked -> matchesSelection(normalizedWeb, test, asked)))
            .anyMatch(test -> INTEGRATION_TEST_FILE.matcher(test.getFileName().toString()).matches());
    }

    private static boolean matchesSelection(Path normalizedWeb, Path test, String asked) {
        String normalizedString = asked.replace('\\', '/');
        Path askedPath = Path.of(normalizedString).normalize();
        Path testNormalized = test.normalize();
        Path testAbsolute = test.toAbsolutePath().normalize();
        if (askedPath.isAbsolute()) {
            return testAbsolute.startsWith(askedPath.normalize()) || testNormalized.startsWith(askedPath);
        }
        String rawAsked = askedPath.toString().replace('\\', '/');
        if (rawAsked.isEmpty() || rawAsked.equals(".")) {
            return true;
        }
        if (normalizedWeb != null) {
            Path resolvedFromWeb = normalizedWeb.resolve(askedPath).normalize();
            if (testAbsolute.startsWith(resolvedFromWeb)) {
                return true;
            }
        }
        if (testNormalized.startsWith(askedPath) || testAbsolute.startsWith(askedPath.toAbsolutePath().normalize())) {
            return true;
        }
        return testNormalized.endsWith(askedPath) || testAbsolute.endsWith(askedPath);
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
        List<String> command = new ArrayList<>(List.of("node", vitestBin(nodeModules).toString(), "run", "--root", web.toString()));
        String environment = environment(nodeModules, web);
        if (environment != null) {
            command.addAll(List.of("--environment", environment));
        }
        if (name != null) {
            command.addAll(List.of("-t", name));
        }
        for (String file : files) {
            String filter = normalizeFilter(web, file);
            if (!filter.isEmpty()) {
                command.add(filter);
            }
        }
        return command;
    }

    private static Path vitestBin(Path nodeModules) {
        Path vitestDir = nodeModules.resolve("vitest");
        Path fallback = vitestDir.resolve("vitest.mjs");
        Path packageJson = vitestDir.resolve("package.json");
        if (!Files.isRegularFile(packageJson)) {
            return fallback;
        }
        try {
            Object parsed = Json.parse(Files.readString(packageJson));
            if (!(parsed instanceof Map<?, ?> metadata)) {
                return fallback;
            }
            Object bin = metadata.get("bin");
            String entry = null;
            if (bin instanceof String path) {
                entry = path;
            } else if (bin instanceof Map<?, ?> bins) {
                Object value = bins.get("vitest");
                if (value == null && bins.size() == 1) {
                    value = bins.values().iterator().next();
                }
                if (value instanceof String path) {
                    entry = path;
                }
            }
            if (entry != null && !entry.isBlank()) {
                Path normalizedRoot = vitestDir.normalize();
                Path resolved = normalizedRoot.resolve(entry).normalize();
                if (resolved.startsWith(normalizedRoot)) {
                    return resolved;
                }
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // Fall back to standard vitest entrypoint on unreadable metadata.
        }
        return fallback;
    }

    private static String normalizeFilter(Path web, String file) {
        Path normalizedWeb = web.toAbsolutePath().normalize();
        Path rawWeb = web.normalize();
        Path candidate = Path.of(file.replace('\\', '/')).normalize();
        if (candidate.isAbsolute()) {
            if (candidate.startsWith(normalizedWeb)) {
                return normalizedWeb.relativize(candidate).toString().replace('\\', '/');
            }
            if (candidate.startsWith(rawWeb)) {
                return rawWeb.relativize(candidate).toString().replace('\\', '/');
            }
            return candidate.toString().replace('\\', '/');
        }
        if (candidate.startsWith(rawWeb)) {
            return rawWeb.relativize(candidate).toString().replace('\\', '/');
        }
        Path candidateAbsolute = candidate.toAbsolutePath().normalize();
        if (candidateAbsolute.startsWith(normalizedWeb)) {
            return normalizedWeb.relativize(candidateAbsolute).toString().replace('\\', '/');
        }
        String posix = candidate.toString().replace('\\', '/');
        return posix.equals(".") ? "" : posix;
    }

    /**
     * @param written a file a compilation of the sources writes
     * @param sources the directory of the sources
     * @return whether the file is missing, or older than a source: what it says may no longer be what they say
     * @throws IOException if the sources cannot be read
     */
    static boolean stale(Path written, Path sources) throws IOException {
        return stale(written, List.of(sources), null);
    }

    /**
     * @param written     a file a compilation of the sources writes
     * @param sourceRoots directories or files of the sources (including worked libraries)
     * @return whether the file is missing, or older than a source
     * @throws IOException if the sources cannot be read
     */
    static boolean stale(Path written, List<Path> sourceRoots) throws IOException {
        return stale(written, sourceRoots, null);
    }

    /**
     * @param written     a file a compilation of the sources writes
     * @param sourceRoots directories or files of the sources (including worked libraries)
     * @param stamp       optional recorded input listing from the last compilation, used to detect deleted inputs
     * @return whether the file is missing, an input was added, removed, or modified since {@code stamp}, or a source
     *     is newer than {@code written}
     * @throws IOException if the sources cannot be read
     */
    static boolean stale(Path written, List<Path> sourceRoots, Path stamp) throws IOException {
        if (!Files.isRegularFile(written)) {
            return true;
        }
        if (stamp != null) {
            if (!Files.isRegularFile(stamp) || !Files.readString(stamp, StandardCharsets.UTF_8).equals(snapshot(sourceRoots))) {
                return true;
            }
        }
        FileTime time = Files.getLastModifiedTime(written);
        for (Path root : sourceRoots) {
            if (root == null || !Files.exists(root)) {
                continue;
            }
            if (Files.isRegularFile(root)) {
                if (Files.getLastModifiedTime(root).compareTo(time) > 0) {
                    return true;
                }
                continue;
            }
            boolean[] newer = {false};
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && dir.getFileName() != null && SKIPPED_DIRECTORIES.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isRegularFile() && Files.getLastModifiedTime(file).compareTo(time) > 0) {
                        newer[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            if (newer[0]) {
                return true;
            }
        }
        return false;
    }

    /**
     * Records the current set of source inputs so subsequent {@link #stale} checks detect deleted or edited files
     * across both the project and its worked libraries.
     *
     * @param stamp       path to write the input snapshot
     * @param sourceRoots source directories and files
     * @throws IOException if the snapshot cannot be read or written
     */
    static void recordInputs(Path stamp, List<Path> sourceRoots) throws IOException {
        if (stamp == null) {
            return;
        }
        Files.createDirectories(stamp.getParent());
        Path temporary = Files.createTempFile(stamp.getParent(), stamp.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, snapshot(sourceRoots), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, stamp, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, stamp, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static boolean clientStale(Project project, Libraries libraries) throws IOException {
        return stale(project.clientDirectory().resolve(CLIENT), clientInputs(project, libraries), project.state().resolve("front-end-client.inputs"));
    }

    static void recordClientInputs(Project project, Libraries libraries) throws IOException {
        recordInputs(project.state().resolve("front-end-client.inputs"), clientInputs(project, libraries));
    }

    private static List<Path> clientInputs(Project project, Libraries libraries) {
        List<Path> inputs = new ArrayList<>();
        inputs.add(project.sources());
        for (Libraries.Library library : libraries.all()) {
            if (library.worked()) {
                inputs.add(library.project().sources());
            }
        }
        return inputs;
    }

    private static String snapshot(List<Path> sourceRoots) throws IOException {
        List<String> entries = new ArrayList<>();
        for (Path root : sourceRoots) {
            if (root == null || !Files.exists(root)) {
                continue;
            }
            if (Files.isRegularFile(root)) {
                entries.add(entryLine(root));
                continue;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && dir.getFileName() != null && SKIPPED_DIRECTORIES.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isRegularFile()) {
                        entries.add(entryLine(file));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        Collections.sort(entries);
        return entries.isEmpty() ? "" : String.join("\n", entries) + "\n";
    }

    private static String entryLine(Path file) throws IOException {
        return file.toAbsolutePath().normalize().toString().replace('\\', '/') + '\t'
            + Files.size(file) + '\t' + Files.getLastModifiedTime(file).toMillis();
    }
}
