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
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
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
     * @param tsc   the executable of the compiler of the project
     * @param web   the directory of the front end, which has a {@code tsconfig.json}
     * @param watch whether the compiler goes on and checks the pages again as they change, until it is ended
     * @return the command line that checks the pages: it writes nothing, whatever the configuration says, so that no
     *     JavaScript is written beside a page or a test of one
     */
    static List<String> check(Path tsc, Path web, boolean watch) {
        List<String> command = new ArrayList<>(List.of(tsc.toString(), "-p", web.toString(), "--noEmit"));
        if (watch) {
            command.addAll(List.of("--watch", "--preserveWatchOutput"));
        }
        return command;
    }

    /**
     * Puts what esbuild wrote of a bundle in the place of what it wrote of it before: the bundle, and what its entry
     * imports that it writes beside it, as the stylesheet of the CSS it imports. A file that was written before and is
     * not now, as the stylesheet of an entry that no longer imports CSS, is no part of the application any more; and
     * the directory of the bundle is the bundle's own, so a file in it that is not written now goes as well, as one
     * that esbuild wrote there as it watched the pages, which no record has. Another command that publishes the same
     * bundle at the same time waits for this one, so that each record is of the files there are.
     *
     * @param root   the directory of the bundles, among the resources of the application
     * @param output the file of the bundle, in the root
     * @param staged the directory esbuild wrote the bundle into, in the place of the directory of the file, or null
     *               where the bundle has no entry any more
     * @param record the file the paths that were written are noted in, relative to the root
     * @throws IOException if a file cannot be moved, removed or noted
     */
    static synchronized void replaceOutputs(Path root, Path output, Path staged, Path record) throws IOException {
        Files.createDirectories(record.toAbsolutePath().getParent());
        Path lock = record.resolveSibling(record.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock _ = channel.lock()) {
            publish(root, output, staged, record);
        }
    }

    private static void publish(Path root, Path output, Path staged, Path record) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path directory = normalizedRoot.relativize(output.toAbsolutePath().normalize()).getParent();
        Set<String> written = new TreeSet<>();
        if (staged != null && Files.isDirectory(staged)) {
            List<Path> files;
            try (Stream<Path> walk = Files.walk(staged)) {
                files = walk.filter(Files::isRegularFile).toList();
            }
            for (Path file : files) {
                Path relative = staged.relativize(file);
                Path target = normalizedRoot.resolve(directory == null ? relative : directory.resolve(relative)).normalize();
                Files.createDirectories(target.getParent());
                // a file that is as it was stays, with the time it was written: what is packaged goes by that
                if (!Files.isRegularFile(target) || Files.mismatch(file, target) != -1) {
                    Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
                }
                written.add(normalizedRoot.relativize(target).toString().replace('\\', '/'));
            }
        }
        Set<String> before = new TreeSet<>();
        if (Files.isRegularFile(record)) {
            Files.readAllLines(record, StandardCharsets.UTF_8).stream().filter(line -> !line.isBlank()).forEach(before::add);
        }
        // the bundle itself goes where no record of it was kept
        before.add(normalizedRoot.relativize(output.toAbsolutePath().normalize()).toString().replace('\\', '/'));
        // and what else is in the directory of the bundle, which no other bundle writes into
        Path own = directory == null ? null : normalizedRoot.resolve(directory);
        if (own != null && Files.isDirectory(own)) {
            try (Stream<Path> walk = Files.walk(own)) {
                walk.filter(Files::isRegularFile).forEach(file -> before.add(normalizedRoot.relativize(file).toString().replace('\\', '/')));
            }
        }
        for (String path : before) {
            Path file = normalizedRoot.resolve(path).normalize();
            if (!written.contains(path) && file.startsWith(normalizedRoot) && !file.equals(normalizedRoot)) {
                Files.deleteIfExists(file);
            }
        }
        if (written.isEmpty()) {
            Files.deleteIfExists(record);
        } else {
            Files.createDirectories(record.getParent());
            Files.write(record, written, StandardCharsets.UTF_8);
        }
    }

    /**
     * @param web the directory of the front end
     * @return its test files, by the names Vitest goes by, in the order of their paths; none of the client the build
     *     writes and none of an installed package
     * @throws IOException if the directory cannot be read
     */
    static List<Path> tests(Path web) throws IOException {
        List<Path> found = new ArrayList<>();
        walkSources(web, file -> {
            if (TEST_FILE.matcher(file.getFileName().toString()).matches()) {
                found.add(file);
            }
            return true;
        });
        Collections.sort(found);
        return found;
    }

    /**
     * @param web      the directory of the front end
     * @param tests    the test files of a front end
     * @param selected the files and directories that were asked for, or none for every test
     * @return whether a test that runs is one whose page calls the application, by its name
     */
    static boolean needsApplication(Path web, List<Path> tests, List<String> selected) {
        return selected(web, tests, selected).stream()
            .anyMatch(test -> INTEGRATION_TEST_FILE.matcher(test.getFileName().toString()).matches());
    }

    /**
     * The tests that run of those asked for, by the rule Vitest selects its test files by: a file is among them where
     * an absolute filter is a start of its path, or where another is a part of its path in the front end, whatever
     * the case of its letters.
     *
     * @param web      the directory of the front end
     * @param tests    the test files of a front end
     * @param selected the files and directories that were asked for, or none for every test
     * @return the tests that run, in their order
     */
    static List<Path> selected(Path web, List<Path> tests, List<String> selected) {
        List<String> filters = filters(web, selected);
        if (filters.isEmpty()) {
            return tests;
        }
        Path normalizedWeb = web.toAbsolutePath().normalize();
        return tests.stream().filter(test -> {
            Path absolute = test.toAbsolutePath().normalize();
            String path = absolute.toString().replace('\\', '/');
            String relative = (absolute.startsWith(normalizedWeb) ? normalizedWeb.relativize(absolute).toString() : path).replace('\\', '/').toLowerCase(Locale.ROOT);
            return filters.stream().anyMatch(filter -> Path.of(filter).isAbsolute()
                ? path.startsWith(filter)
                : relative.contains(filter.toLowerCase(Locale.ROOT)));
        }).toList();
    }

    // The filters Vitest is given for what was asked for: none where the front end itself was asked for, which is
    // every test of it
    private static List<String> filters(Path web, List<String> selected) {
        List<String> filters = new ArrayList<>();
        for (String file : selected) {
            String filter = normalizeFilter(web, file);
            if (filter.isEmpty()) {
                return List.of();
            }
            filters.add(filter);
        }
        return filters;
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
     * @param watch       whether Vitest goes on and runs the tests again as their files change, until it is ended
     * @return the command line that runs the tests of the pages on Node.js
     */
    static List<String> runTests(Path nodeModules, Path web, String name, List<String> files, boolean watch) {
        List<String> command = new ArrayList<>(List.of("node", vitestBin(nodeModules).toString(), watch ? "watch" : "run", "--root", web.toString()));
        String environment = environment(nodeModules, web);
        if (environment != null) {
            command.addAll(List.of("--environment", environment));
        }
        if (name != null) {
            command.addAll(List.of("-t", name));
        }
        command.addAll(filters(web, files));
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

    // A file or a directory that was asked for as Vitest filters by it: relative to the front end where it is in it
    private static String normalizeFilter(Path web, String file) {
        Path rawWeb = web.normalize();
        Path normalizedWeb = web.toAbsolutePath().normalize();
        Path candidate = Path.of(file.replace('\\', '/')).normalize();
        Path absolute = candidate.toAbsolutePath().normalize();
        Path filter;
        if (!candidate.isAbsolute() && candidate.startsWith(rawWeb)) {
            filter = rawWeb.relativize(candidate);
        } else if (absolute.startsWith(normalizedWeb)) {
            filter = normalizedWeb.relativize(absolute);
        } else {
            filter = candidate;
        }
        return filter.toString().replace('\\', '/');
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
     * @param stamp       optional recorded input listing from the last compilation, used to detect deleted inputs
     * @return whether the file is missing, an input was added, removed, or modified since {@code stamp}, or a source
     *     is newer than {@code written}
     * @throws IOException if the sources cannot be read
     */
    static boolean stale(Path written, List<Path> sourceRoots, Path stamp) throws IOException {
        if (!Files.isRegularFile(written) || inputsChanged(stamp, sourceRoots)) {
            return true;
        }
        FileTime time = Files.getLastModifiedTime(written);
        for (Path root : sourceRoots) {
            if (newerThan(root, time)) {
                return true;
            }
        }
        return false;
    }

    // Whether the inputs are not those a compilation recorded: a file was added, taken away or written since
    private static boolean inputsChanged(Path stamp, List<Path> sourceRoots) throws IOException {
        return stamp != null && (!Files.isRegularFile(stamp) || !Files.readString(stamp, StandardCharsets.UTF_8).equals(snapshot(sourceRoots)));
    }

    // Whether a file of a root of the sources, or the root where it is a file, was written after the time
    private static boolean newerThan(Path root, FileTime time) throws IOException {
        if (Files.isRegularFile(root)) {
            return Files.getLastModifiedTime(root).compareTo(time) > 0;
        }
        if (!Files.isDirectory(root)) {
            return false;
        }
        boolean[] newer = {false};
        walkSources(root, file -> {
            newer[0] = Files.getLastModifiedTime(file).compareTo(time) > 0;
            return !newer[0];
        });
        return newer[0];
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
            if (Files.isRegularFile(root)) {
                entries.add(entryLine(root));
            } else if (Files.isDirectory(root)) {
                walkSources(root, file -> entries.add(entryLine(file)));
            }
        }
        Collections.sort(entries);
        return entries.isEmpty() ? "" : String.join("\n", entries) + "\n";
    }

    // Visits the regular files below a directory, and the links to one, but for those of the directories that are no
    // sources of it: the client the build writes, the installed packages, what git keeps and what a bundler wrote. The
    // directory may be a link itself, and its files are named by it: it has none while it leads nowhere. The visit
    // ends where the visitor returns false, and goes on where a file is removed as it is visited, as an editor may.
    private static void walkSources(Path root, SourceVisitor visitor) throws IOException {
        Path start;
        try {
            start = Files.isSymbolicLink(root) ? root.toRealPath() : root;
        } catch (NoSuchFileException _) {
            return;
        }
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(start) && dir.getFileName() != null && SKIPPED_DIRECTORIES.contains(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                BasicFileAttributes leadsTo = attrs.isSymbolicLink() ? SourceFiles.target(file) : attrs;
                try {
                    if (leadsTo != null && leadsTo.isRegularFile() && !visitor.visit(root.resolve(start.relativize(file)))) {
                        return FileVisitResult.TERMINATE;
                    }
                } catch (NoSuchFileException e) {
                    return SourceFiles.whereGone(e);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                return SourceFiles.whereGone(failure);
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                return failure == null ? FileVisitResult.CONTINUE : SourceFiles.whereGone(failure);
            }
        });
    }

    private static String entryLine(Path file) throws IOException {
        return file.toAbsolutePath().normalize().toString().replace('\\', '/') + '\t'
            + Files.size(file) + '\t' + Files.getLastModifiedTime(file).toMillis();
    }

    /**
     * What is done with a file of the sources.
     */
    @FunctionalInterface
    private interface SourceVisitor {
        /**
         * @param file a regular file of the sources
         * @return whether the visit goes on
         * @throws IOException if the file cannot be read
         */
        boolean visit(Path file) throws IOException;
    }
}
