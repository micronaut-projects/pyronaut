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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Where the npm packages of a project are installed. A project by itself has them in its {@code node_modules}. A
 * package of a workspace has them where its package manager put them: most in the {@code node_modules} of the
 * workspace, and in its own those of which the workspace has another version.
 *
 * <p>What reads the packages, the compiler and the tool that writes their modules for the run time, reads one
 * directory. Where a project has two, they are joined in a third that the command keeps: a link to each package,
 * that of the project's own directory before that of the workspace, as Node.js finds it.</p>
 */
final class NodeModules {

    // A name, or a scope and a name, neither of which starts with a dot or holds a separator or a drive's colon
    private static final Pattern PACKAGE_NAME = Pattern.compile("(@[^/\\\\:.][^/\\\\:]*/)?[^/\\\\:.@][^/\\\\:]*");

    private static final String DIRECTORY = "node_modules";
    private static final Map<Path, String> JOINED = new ConcurrentHashMap<>();

    private NodeModules() {
    }

    /**
     * @param project the directory of a project
     * @return the root of the workspace the project is a package of, or null: the nearest directory above it that
     *     names its packages, as npm and Yarn do in {@code package.json} and pnpm in {@code pnpm-workspace.yaml}
     */
    static Path workspace(Path project) {
        for (Path above = project.getParent(); above != null; above = above.getParent()) {
            if (Files.isRegularFile(above.resolve("pnpm-workspace.yaml"))) {
                return above;
            }
            Path description = above.resolve(Project.FILE_NAME);
            if (Files.isRegularFile(description)) {
                try {
                    if (Json.parse(Files.readString(description)) instanceof Map<?, ?> described && described.containsKey("workspaces")) {
                        return above;
                    }
                } catch (IOException | IllegalArgumentException _) {
                    // a file that cannot be read names no workspace
                }
            }
        }
        return null;
    }

    /**
     * @param project the directory of a project
     * @return the directories its packages are installed in, the nearest first: its own, and those above it as far
     *     as the root of its workspace
     */
    static List<Path> installations(Path project) {
        List<Path> roots = new ArrayList<>();
        Path workspace = workspace(project);
        for (Path at = project; at != null; at = at.getParent()) {
            if (Files.isDirectory(at.resolve(DIRECTORY))) {
                roots.add(at.resolve(DIRECTORY));
            }
            if (workspace == null || at.equals(workspace)) {
                break;
            }
        }
        return roots;
    }

    /**
     * Resolves an installed npm package across the project's {@code node_modules} hierarchy without mutating
     * {@code .micronaut/node_modules}.
     *
     * @param project     the project directory
     * @param packageName the npm package name (e.g. {@code vitest} or {@code @scope/pkg})
     * @return the resolved package directory if found, or {@code null}
     */
    static Path resolvePackage(Path project, String packageName) {
        if (packageName == null || packageName.isBlank() || packageName.contains("\\") || packageName.contains("..")) {
            return null;
        }
        Path candidateRelative = Path.of(packageName);
        if (candidateRelative.isAbsolute()) {
            return null;
        }
        for (Path root : installations(project)) {
            Path normalizedRoot = root.normalize();
            Path candidate = normalizedRoot.resolve(candidateRelative).normalize();
            if (candidate.startsWith(normalizedRoot) && Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * @param project the directory of a project
     * @param state   the directory the command keeps what it writes for the project in
     * @return the one directory that has the packages of the project
     */
    static synchronized Path of(Path project, Path state) {
        List<Path> roots = installations(project);
        if (roots.size() <= 1) {
            return roots.isEmpty() ? project.resolve(DIRECTORY) : roots.get(0);
        }
        Path joined = state.resolve(DIRECTORY);
        // again where npm installed since: development mode restarts in the same process when package.json changes
        String installed = installed(roots);
        // and where the joined directory is gone, as after a clean of what the command keeps
        if (!installed.equals(JOINED.get(joined)) || !Files.isDirectory(joined)) {
            try {
                join(joined, roots);
            } catch (IOException e) {
                throw new UncheckedIOException("The packages of " + roots + " cannot be linked in " + joined, e);
            }
            JOINED.put(joined, installed);
        }
        return joined;
    }

    // What tells that npm installed in the roots: the time each directory, lockfile markers (.package-lock.json,
    // .modules.yaml, .yarn-integrity), and @scope subdirectories were last written
    static String installed(List<Path> roots) {
        StringBuilder state = new StringBuilder();
        for (Path root : roots) {
            state.append(root).append('@').append(modified(root))
                .append('/').append(modified(root.resolve(".package-lock.json")))
                .append('/').append(modified(root.resolve(".modules.yaml")))
                .append('/').append(modified(root.resolve(".yarn-integrity")));
            try (Stream<Path> entries = Files.isDirectory(root) ? Files.list(root) : Stream.empty()) {
                entries.filter(entry -> entry.getFileName().toString().startsWith("@"))
                    .sorted()
                    .forEach(scopeDir -> state.append('/').append(scopeDir.getFileName()).append('@').append(modified(scopeDir)));
            } catch (IOException _) {
                // a directory that cannot be listed adds nothing to the state
            }
            state.append('\n');
        }
        return state.toString();
    }

    private static long modified(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException _) {
            return -1;
        }
    }

    // Links each package of the roots in the directory, the first root that has a package before the others, and
    // takes away what is linked there and is no package of them any more
    static void join(Path joined, List<Path> roots) throws IOException {
        join(joined, roots, Map.of());
    }

    // As above, with the copies of packages that are chosen: they come after the packages of the first root, and
    // before those of the others
    static void join(Path joined, List<Path> roots, Map<String, Path> chosen) throws IOException {
        Map<String, Path> packages = packages(roots.subList(0, Math.min(1, roots.size())));
        for (Map.Entry<String, Path> copy : chosen.entrySet()) {
            if (!isPackageName(copy.getKey())) {
                throw new IllegalArgumentException("No npm package is installed under the name " + copy.getKey());
            }
            packages.putIfAbsent(copy.getKey(), copy.getValue());
        }
        packages(roots.subList(Math.min(1, roots.size()), roots.size())).forEach(packages::putIfAbsent);
        Files.createDirectories(joined);
        // what is there and is not wanted: a link to another place, and the link of a package that is gone
        for (Path entry : list(joined)) {
            String name = entry.getFileName().toString();
            if (isScope(name) && !Files.isSymbolicLink(entry)) {
                for (Path scoped : list(entry)) {
                    removeUnless(scoped, packages.get(name + "/" + scoped.getFileName()));
                }
            } else {
                removeUnless(entry, packages.get(name));
            }
        }
        for (Map.Entry<String, Path> named : packages.entrySet()) {
            link(joined.resolve(named.getKey()), named.getValue());
        }
    }

    // The packages of the roots by their name, of the first root that has a package
    private static Map<String, Path> packages(List<Path> roots) throws IOException {
        Map<String, Path> packages = new LinkedHashMap<>();
        for (Path root : roots) {
            for (Path entry : list(root)) {
                String name = entry.getFileName().toString();
                if (isScope(name)) {
                    for (Path scoped : list(entry)) {
                        packages.putIfAbsent(name + "/" + scoped.getFileName(), scoped);
                    }
                } else if (!name.startsWith(".")) {
                    packages.putIfAbsent(name, entry);
                }
            }
        }
        return packages;
    }

    /**
     * @param name a name a package is depended on by
     * @return whether npm could install a package under it: a name, or a scope and a name, that is a directory in a
     *     node_modules and leads nowhere else
     */
    static boolean isPackageName(String name) {
        return name != null && PACKAGE_NAME.matcher(name).matches();
    }

    private static boolean isScope(String name) {
        return name.startsWith("@");
    }

    // Links a package where nothing is linked yet
    private static void link(Path link, Path linked) throws IOException {
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS) || !Files.exists(linked)) {
            return;
        }
        Path target = resolveTargetRealPath(linked);
        if (target != null) {
            Files.createDirectories(link.getParent());
            createDirectoryLink(link, target);
        }
    }

    private static Path resolveTargetRealPath(Path candidate) {
        try {
            return candidate.toRealPath();
        } catch (IOException _) {
            return null;
        }
    }

    private static void createDirectoryLink(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                throw e;
            }
            // the command processor reads its command line for itself, and a path is passed to it as it is written
            // only where it has nothing the processor gives a meaning to
            if (!isPlainWindowsPath(link.toString()) || !isPlainWindowsPath(target.toString())) {
                throw new IOException("A directory junction is made only for paths of letters, digits, spaces and \\ / : . _ - @ + ~: "
                    + link + " to " + target, e);
            }
            Process process = new ProcessBuilder(windowsCommandProcessor(), "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true)
                .start();
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    throw new IOException("Failed creating Windows directory junction from " + link + " to " + target, e);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted creating Windows directory junction from " + link + " to " + target, interrupted);
            }
        }
    }

    /**
     * @param path a path
     * @return whether the command processor of Windows reads it as it is written: it has no character that the
     *     processor expands, quotes, redirects or runs another command by
     */
    static boolean isPlainWindowsPath(String path) {
        if (path.isEmpty()) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (!Character.isLetterOrDigit(c) && "\\/:._- @+~".indexOf(c) < 0) {
                return false;
            }
        }
        return true;
    }

    private static void removeUnless(Path link, Path wanted) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(link, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            boolean dangling = !Files.exists(link);
            if (wanted == null || dangling || !Files.exists(wanted) || !Files.isSameFile(link, wanted)) {
                Files.deleteIfExists(link);
            }
        } else {
            try (Stream<Path> walked = Files.walk(link)) {
                for (Path path : walked.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private static List<Path> list(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.sorted().toList();
        }
    }

    // The command processor of Windows where Windows installs it, before one that the PATH may name elsewhere
    private static String windowsCommandProcessor() {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot != null && !systemRoot.isBlank()) {
            Path installed = Path.of(systemRoot, "System32", "cmd.exe");
            if (Files.isExecutable(installed)) {
                return installed.toString();
            }
        }
        return "cmd.exe";
    }
}
