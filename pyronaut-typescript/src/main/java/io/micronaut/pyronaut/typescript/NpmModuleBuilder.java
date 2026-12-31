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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileSystemLoopException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Bundles runtime-loadable JavaScript modules from {@code node_modules} into {@code .micronaut/npm/<kind>}, with
 * workspace/pnpm-aware caching and safe directory swapping.
 */
final class NpmModuleBuilder {

    private static final String NPM_TOOL = "io.micronaut.typescript.tool.NpmPackages";
    private static final String NODE_MODULES = "node_modules";
    // what a package worked on beside the project has that is not its JavaScript; its dist is what it exports
    private static final Set<String> IGNORED_DIRS = Set.of(NODE_MODULES, ".git");
    // what a package manager writes in each node_modules it installs in
    private static final List<String> INSTALL_MARKERS = List.of(".package-lock.json", ".yarn-integrity", ".modules.yaml");

    private NpmModuleBuilder() {
    }

    static int build(Project project, Libraries libraries, JvmCommand jvm, String kind, List<String> named, List<String> told)
        throws IOException, InterruptedException {
        long started = System.nanoTime();
        Path output = project.npmModules(kind);
        Path stamp = project.state().resolve("npm").resolve(kind + ".sha256");
        // Another command of the project, development mode beside a build, writes the same modules: one at a time,
        // and what one removes as well
        Files.createDirectories(stamp.getParent());
        try (FileChannel channel = FileChannel.open(stamp.resolveSibling(kind + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var _ = channel.lock()) {
            recoverInterruptedSwap(output);
            // a library of Micronaut is no package whose JavaScript is read here: its modules are among its classes
            Set<String> libraryNames = libraries.names();
            Set<String> wanted = new LinkedHashSet<>(named.stream().filter(name -> !libraryNames.contains(name)).toList());
            // and what the libraries depend on, which the application runs with as it runs with them, wherever npm
            // installed it: beside the application's packages, or in a library's own node_modules
            NpmRoots found = npmRoots(project, libraries);
            List<Path> roots = found.roots();
            Path root = npmRoot(project, kind, found);
            libraries.npmDependencies().stream()
                .filter(name -> NodeModules.isPackageName(name) && Files.isDirectory(root.resolve(name)))
                .forEach(wanted::add);
            List<String> packages = List.copyOf(wanted);
            if (packages.isEmpty() || !Files.isDirectory(root)) {
                JvmCommand.deleteRecursively(output);
                return 0;
            }
            // what npm wrote where it installed: a joined node_modules has links to packages and none of that
            List<Path> installations = new ArrayList<>(NodeModules.installations(project.directory()));
            roots.stream().skip(1).filter(installation -> !installations.contains(installation)).forEach(installations::add);
            return build(project, libraries, jvm, root, installations, packages, told, output, stamp, started);
        }
    }

    /**
     * Tidies what a command that ended before it was done left beside the modules, which no command is at work on
     * while the lock is held: a layout it had not written whole, and the one it had moved aside to put the new one
     * in its place. Where it ended between the two renames, the one it moved aside is the only whole layout, and is
     * put back. A command of an earlier version named them {@code .new-<pid>} and {@code .old-<pid>}.
     *
     * @param output the directory of the modules
     * @throws IOException if what was left cannot be moved or removed
     */
    static void recoverInterruptedSwap(Path output) throws IOException {
        Path parent = output.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return;
        }
        String name = output.getFileName().toString();
        List<Path> replaced = new ArrayList<>();
        try (Stream<Path> siblings = Files.list(parent)) {
            for (Path sibling : siblings.toList()) {
                String file = sibling.getFileName().toString();
                if (isSwapPart(file, name, "new")) {
                    JvmCommand.deleteRecursively(sibling);
                } else if (isSwapPart(file, name, "old")) {
                    replaced.add(sibling);
                }
            }
        }
        if (!Files.exists(output) && !replaced.isEmpty()) {
            Path latest = latest(replaced);
            Files.move(latest, output);
            replaced.remove(latest);
        }
        for (Path left : replaced) {
            JvmCommand.deleteRecursively(left);
        }
    }

    // whether a file beside the modules is a layout of a swap, as this version (name.part.) and an earlier one
    // (name.part-) named it
    private static boolean isSwapPart(String file, String name, String part) {
        return file.startsWith(name + "." + part + ".") || file.startsWith(name + "." + part + "-");
    }

    // the one of the paths modified last
    private static Path latest(List<Path> paths) throws IOException {
        Path latest = paths.getFirst();
        for (Path candidate : paths) {
            if (Files.getLastModifiedTime(candidate).compareTo(Files.getLastModifiedTime(latest)) > 0) {
                latest = candidate;
            }
        }
        return latest;
    }

    // The node_modules npm installed packages in: the project's, and that of each library that has a package npm
    // installed for it alone and not beside the project's
    private static NpmRoots npmRoots(Project project, Libraries libraries) {
        Map<Path, Map<String, String>> declared = new LinkedHashMap<>();
        for (Libraries.Library library : libraries.all()) {
            Path directory = library.project().directory();
            declared.put(directory, npmRanges(directory.resolve(Project.FILE_NAME), library.project().npmDependencies()));
        }
        return npmRoots(project.nodeModules(), declared);
    }

    /**
     * @param file     the package.json of a project
     * @param packages the npm packages the project depends on
     * @return the range of versions the file names for each package, null for one it names none for
     */
    static Map<String, String> npmRanges(Path file, List<String> packages) {
        Map<?, ?> dependencies = Map.of();
        try {
            if (Json.parse(Files.readString(file)) instanceof Map<?, ?> described && described.get("dependencies") instanceof Map<?, ?> named) {
                dependencies = named;
            }
        } catch (IOException | IllegalArgumentException _) {
            // no range is known: each package is then to be the version npm installed for the project
        }
        Map<String, String> ranges = new LinkedHashMap<>();
        for (String name : packages) {
            ranges.put(name, dependencies.get(name) instanceof String range ? range : null);
        }
        return ranges;
    }

    // The node_modules the modules are read from: the project's, or those roots joined with the copies chosen for
    // the libraries, as Node.js would find a package from the library that depends on it
    private static Path npmRoot(Project project, String kind, NpmRoots found) throws IOException {
        if (found.roots().size() == 1) {
            return found.roots().get(0);
        }
        Path joined = project.state().resolve("npm").resolve(kind + "-node_modules");
        NodeModules.join(joined, found.roots(), found.selected());
        return joined;
    }

    /**
     * @param own       the node_modules of the project
     * @param libraries the directory of each library, with the npm packages it depends on and the range of versions
     *                  it names for each, null where it names none
     * @return the node_modules to read packages from: the project's, and, for a package of a library which none before
     *     it has, the node_modules Node.js finds it in from the library: its own, or that of a directory above it
     * @throws IllegalStateException where the copy of a package a library is given is not one it accepts: the
     *     application runs with one copy of each package, that of the first of the node_modules that has it
     */
    static NpmRoots npmRoots(Path own, Map<Path, Map<String, String>> libraries) {
        List<Path> roots = new ArrayList<>(List.of(own));
        Map<String, Path> selected = new LinkedHashMap<>();
        libraries.forEach((directory, packages) -> packages.forEach((name, range) ->
            selectPackage(own, directory, name, range, roots, selected)));
        return new NpmRoots(List.copyOf(roots), Collections.unmodifiableMap(selected));
    }

    // One package a library depends on: the copy the application runs with is its own, or the one a library before
    // this one that depends on the package was given. What else a node_modules a library's package was found in
    // holds is none: it is not what Node.js finds from this library.
    private static void selectPackage(Path own, Path library, String name, String range, List<Path> roots,
                                      Map<String, Path> selected) {
        if (!NodeModules.isPackageName(name)) {
            // npm installs no package under it, and the name is not to lead out of a node_modules
            return;
        }
        Path given = Files.isDirectory(own.resolve(name)) ? own.resolve(name) : selected.get(name);
        Installed installed = installedFor(library, name);
        if (given != null) {
            checkCompatible(name, range, library, given, installed == null ? null : installed.copy());
        } else if (installed != null) {
            selected.put(name, installed.copy());
            if (!roots.contains(installed.nodeModules())) {
                roots.add(installed.nodeModules());
            }
        }
    }

    // The copy of a package that Node.js finds from a library: in the node_modules of its directory or of the
    // nearest directory above it that has one, as where a workspace the library is in has npm put it at its root
    private static Installed installedFor(Path library, String name) {
        for (Path directory = library.toAbsolutePath(); directory != null; directory = directory.getParent()) {
            if (directory.getFileName() != null && directory.getFileName().toString().equals(NODE_MODULES)) {
                continue;
            }
            Path nodeModules = directory.resolve(NODE_MODULES);
            Path installed = nodeModules.resolve(name);
            if (Files.isDirectory(installed)) {
                return new Installed(nodeModules, installed);
            }
        }
        return null;
    }

    // A package a library depends on of which an earlier node_modules has a copy, the application's or that of a
    // library before it: the copy is the one the library gets at run time, and it is given it only where the copy
    // is in the range the library names, or, where that cannot be told, is the version npm installed for the library
    private static void checkCompatible(String name, String range, Path library, Path selected, Path own) {
        if (sameCopy(selected, own)) {
            return;
        }
        checkSamePackage(name, range, library, selected, own);
        String version = packageVersion(selected);
        Optional<Boolean> accepted = NpmRange.parse(range).flatMap(parsed -> parsed.includes(version));
        if (accepted.isPresent()) {
            if (Boolean.FALSE.equals(accepted.get())) {
                throw new IllegalStateException("The npm package " + name + " is " + version + " in " + selected + ", and the library in " + library
                    + " depends on it in " + range + (own != null ? ", for which npm installed " + packageVersion(own) + " in " + own : "")
                    + ". The application runs with one copy of each package, and that one is not in the range of the library: install a version"
                    + " of " + name + " that the application and its libraries all accept");
            }
        } else {
            String theirs = own != null ? packageVersion(own) : null;
            if (own != null && (version == null || !version.equals(theirs))) {
                throw new IllegalStateException("The npm package " + name + " is installed twice: " + version + " in " + selected + ", and " + theirs
                    + " in " + own + " for the library in " + library + ", which depends on it as " + described(range)
                    + ". The application runs with one copy of each package, and where the range of the library does not tell whether it accepts"
                    + " the version it is given, that is the version npm installed for it: install the same version of " + name + " for both");
            }
        }
        checkSameContents(name, range, library, selected, own);
    }

    // A package installed from a file, a link, a repository or an address: two archives, or two of any source, can
    // give the same name and version and hold other code, so the copy a library is given is to hold the files of the
    // one npm installed for it
    private static void checkSameContents(String name, String range, Path library, Path selected, Path own) {
        if (fromSource(range) && own != null && !sameContents(selected, own)) {
            throw new IllegalStateException("The npm package " + name + " is installed twice: from " + selected + ", and from " + own
                + " for the library in " + library + ", which depends on it as " + range + ". The two copies hold other files, or find other code for"
                + " what they depend on, though they may give the same name and version. The application runs with one copy of each package: install " + name
                + " from the same source for the application and its libraries");
        }
    }

    // Whether the copy a library is given is the one npm installed for it
    private static boolean sameCopy(Path selected, Path own) {
        try {
            return own != null && Files.isSameFile(selected, own);
        } catch (IOException _) {
            // read as two copies
            return false;
        }
    }

    // A package named for another, as npm:other@1.0.0 installs other under the name, is that other package: the copy
    // a library is given is to be the package it names, and the one npm installed for it
    private static void checkSamePackage(String name, String range, Path library, Path selected, Path own) {
        String given = packageName(selected);
        String theirName = own != null ? packageName(own) : null;
        // a package installed from a file, a link, a repository or an address has the name its own description gives
        // it, not the one it is installed under: it is held to the copy npm installed for the library alone
        String expected = fromSource(range) ? theirName : aliased(range).orElse(name);
        if (given != null && expected != null && (!given.equals(expected) || theirName != null && !given.equals(theirName))) {
            throw new IllegalStateException("The npm package " + name + " is " + given + " in " + selected + ", and the library in " + library
                + " depends on it as " + described(range) + (theirName != null ? ", for which npm installed " + theirName + " in " + own : "")
                + ". The application runs with one copy of each package, and that one is another package than the library's: install " + name
                + " as the same package for the application and its libraries");
        }
    }

    // Whether a dependency is installed from a file, a link, a repository or an address rather than from the registry:
    // npm reads a name of an archive alone, as codec-core-1.0.0.tgz, as a file too
    private static boolean fromSource(String range) {
        if (range == null || range.startsWith("npm:")) {
            return false;
        }
        String lower = range.strip().toLowerCase(Locale.ROOT);
        return range.contains(":") || range.contains("/") || lower.endsWith(".tgz") || lower.endsWith(".tar.gz") || lower.endsWith(".tar");
    }

    // Whether two copies of a package hold the same files, byte for byte, all that is in a node_modules of theirs
    // among them: two archives can give the same name and version and hold other code, anywhere in them. A link in a
    // copy, such as the one npm makes for a linked dependency, is held to what it leads to: two links that lead to
    // other code are other copies, though all the files of the copies themselves are the same. So are two copies
    // whose dependencies Node finds in other places that hold other code: a copy requires what it depends on from the
    // node_modules above where it is, where npm hoists it, and a linked one from those above where it leads, such as
    // its own workspace's, not from where it is linked
    private static boolean sameContents(Path selected, Path own) {
        try {
            Path realSelected = selected.toRealPath();
            Path realOwn = own.toRealPath();
            Set<List<Path>> compared = new HashSet<>();
            return sameTree(realSelected, realOwn, compared) && sameDependencies(realSelected, realOwn, compared, new HashSet<>());
        } catch (IOException _) {
            // read as copies that differ, a link that leads nowhere among them
            return false;
        }
    }

    private static boolean sameTree(Path selectedRoot, Path ownRoot, Set<List<Path>> compared) throws IOException {
        if (selectedRoot.equals(ownRoot) || !compared.add(List.of(selectedRoot, ownRoot))) {
            // one directory, or two that a link led back to, which the comparison under way holds to already
            return true;
        }
        List<Path> entries = packageEntries(selectedRoot);
        if (!entries.equals(packageEntries(ownRoot))) {
            return false;
        }
        for (Path entry : entries) {
            Path selected = selectedRoot.resolve(entry);
            Path own = ownRoot.resolve(entry);
            boolean link = Files.isSymbolicLink(selected);
            if (link != Files.isSymbolicLink(own)) {
                return false;
            }
            if (link ? !sameLinked(selected.toRealPath(), own.toRealPath(), compared) : Files.mismatch(selected, own) != -1) {
                return false;
            }
        }
        return true;
    }

    // Whether two links lead to the same code: to one file or directory, or to two that hold the same and find the
    // same code for what they depend on
    private static boolean sameLinked(Path selected, Path own, Set<List<Path>> compared) throws IOException {
        if (Files.isDirectory(selected) && Files.isDirectory(own)) {
            return sameTree(selected, own, compared) && sameDependencies(selected, own, compared, new HashSet<>());
        }
        return Files.isRegularFile(selected) && Files.isRegularFile(own) && (selected.equals(own) || Files.mismatch(selected, own) == -1);
    }

    // Whether two directories that hold the same files find the same code for each package their description depends
    // on, where Node looks for it: in the node_modules of the directory and of each directory above it. One that only
    // one of them finds, or two that hold other code or depend on other code in turn, make them other copies
    private static boolean sameDependencies(Path selected, Path own, Set<List<Path>> compared,
                                            Set<List<Path>> resolved) throws IOException {
        if (selected.equals(own) || !resolved.add(List.of(selected, own))) {
            return true;
        }
        for (String dependency : declaredDependencies(selected)) {
            Path selectedDependency = requiredFrom(selected, dependency);
            Path ownDependency = requiredFrom(own, dependency);
            if (selectedDependency == null || ownDependency == null) {
                if (selectedDependency != ownDependency) {
                    return false;
                }
                continue;
            }
            if (!sameTree(selectedDependency, ownDependency, compared)
                || !sameDependencies(selectedDependency, ownDependency, compared, resolved)) {
                return false;
            }
        }
        return true;
    }

    // The packages a directory's description depends on, peers and optional ones among them
    private static Set<String> declaredDependencies(Path directory) {
        Set<String> names = new TreeSet<>();
        try {
            if (Json.parse(Files.readString(directory.resolve(Project.FILE_NAME))) instanceof Map<?, ?> described) {
                for (String field : List.of("dependencies", "optionalDependencies", "peerDependencies")) {
                    if (described.get(field) instanceof Map<?, ?> declared) {
                        declared.keySet().forEach(name -> names.add(String.valueOf(name)));
                    }
                }
            }
        } catch (IOException | IllegalArgumentException _) {
            // a directory with no description, or one that is no JSON, depends on nothing it names
        }
        return names;
    }

    // The real directory of the package Node finds for a bare require of a name from a directory, or null
    private static Path requiredFrom(Path directory, String name) throws IOException {
        Path relative = Path.of(name).normalize();
        if (relative.isAbsolute() || relative.startsWith("..")) {
            return null;
        }
        for (Path above = directory; above != null; above = above.getParent()) {
            if (above.getFileName() != null && above.getFileName().toString().equals(NODE_MODULES)) {
                continue;
            }
            Path candidate = above.resolve(NODE_MODULES).resolve(relative);
            if (Files.isDirectory(candidate)) {
                return candidate.toRealPath();
            }
        }
        return null;
    }

    // The files and links of a copy of a package, by their path in it, those of the packages in a node_modules of its
    // own among them: what npm put there from the archive cannot be told from what it installed beside it. A link is
    // not followed here: sameTree holds it to what it leads to
    private static List<Path> packageEntries(Path root) throws IOException {
        try (Stream<Path> walked = Files.walk(root)) {
            return walked.filter(path -> Files.isSymbolicLink(path) || Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                .map(root::relativize).sorted().toList();
        }
    }

    private static String described(String range) {
        return range == null ? "nothing npm reads as a range" : range;
    }

    private static String packageVersion(Path directory) {
        return manifestValue(directory, "version");
    }

    private static String packageName(Path directory) {
        return manifestValue(directory, "name");
    }

    private static String manifestValue(Path directory, String key) {
        try {
            return Json.parse(Files.readString(directory.resolve(Project.FILE_NAME))) instanceof Map<?, ?> described
                && described.get(key) instanceof String value ? value : null;
        } catch (IOException | IllegalArgumentException _) {
            return null;
        }
    }

    // The package an alias of npm installs, as npm:codec@1.0.0 and npm:@scope/codec@^1 do
    private static Optional<String> aliased(String range) {
        if (range == null || !range.startsWith("npm:")) {
            return Optional.empty();
        }
        String target = range.substring("npm:".length()).trim();
        int version = target.indexOf('@', 1);
        return Optional.of(version < 0 ? target : target.substring(0, version)).filter(found -> !found.isEmpty());
    }

    private static int build(Project project, Libraries libraries, JvmCommand jvm, Path nodeModules, List<Path> roots, List<String> packages,
                             List<String> told, Path output, Path stamp, long started) throws IOException, InterruptedException {
        String inputs = JvmCommand.digest(installedPackages(project, nodeModules, roots, packages));
        if (Files.isDirectory(output) && Files.isRegularFile(stamp) && Files.readString(stamp).equals(inputs)) {
            return 0;
        }
        String suffix = ".new." + Long.toHexString(System.nanoTime());
        Path staged = output.resolveSibling(output.getFileName() + suffix);
        Path replaced = output.resolveSibling(output.getFileName() + ".old." + Long.toHexString(System.nanoTime()));
        List<String> command = new ArrayList<>(jvm.java(project, DependencySync.classpath(project, libraries, "build")));
        command.add("-Dslf4j.internal.verbosity=ERROR");
        command.add(NPM_TOOL);
        command.add(nodeModules.toString());
        command.add(staged.toString());
        command.addAll(packages);
        Set<String> heard = project.installedFor(told);
        Process process = jvm.process(project, command).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
        Thread ending = new Thread(process::destroy, "micronaut-child");
        Runtime.getRuntime().addShutdownHook(ending);
        int status;
        boolean traced = System.getenv("MICRONAUT_TRACE") != null;
        try (BufferedReader said = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = said.readLine()) != null) {
                String shown = said(line, heard, traced);
                if (shown != null) {
                    System.err.println(shown);
                }
            }
            status = process.waitFor();
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(ending);
            } catch (IllegalStateException _) {
                // Shutdown already in progress.
            }
        }
        try {
            if (status == 0) {
                swapDirectories(output, staged, replaced);
                JvmCommand.write(stamp, inputs);
            }
        } finally {
            JvmCommand.deleteRecursively(staged);
            JvmCommand.deleteRecursively(replaced);
        }
        jvm.timed("npm packages read", started);
        return status;
    }

    static String said(String line, Set<String> heard, boolean traced) {
        if (line.startsWith("needs: ")) {
            String text = line.substring("needs: ".length());
            int end = text.indexOf(": ");
            if (end < 0 || !heard.contains(text.substring(0, end))) {
                return null;
            }
            return "[micronaut] The npm package " + text.substring(0, end) + text.substring(end + 1);
        }
        if (!line.startsWith("warning: ")) {
            return line;
        }
        if (!heard.contains(warned(line))) {
            return null;
        }
        return traced || !line.contains(" modules of Node.js the run time does not have") ? line : null;
    }

    static String warned(String line) {
        String text = line.substring("warning: ".length());
        int end = text.indexOf(": ");
        return end < 0 ? text : text.substring(0, end);
    }

    static void swapDirectories(Path output, Path staged, Path replaced) throws IOException {
        Files.createDirectories(output.getParent());
        boolean kept = false;
        if (Files.exists(output)) {
            try {
                Files.move(output, replaced);
                kept = true;
            } catch (IOException locked) {
                // Windows may hold a brief handle lock on the old output directory; delete staged cleanly and retry once.
                try {
                    Thread.sleep(150);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                JvmCommand.deleteRecursively(output);
                if (Files.exists(output)) {
                    throw locked;
                }
            }
        }
        try {
            Files.move(staged, output);
        } catch (IOException e) {
            // the modules that worked before are left in place
            if (kept && !Files.exists(output)) {
                Files.move(replaced, output);
            }
            throw e;
        }
    }

    static String installedPackages(Project project, List<String> packages) throws IOException {
        return installedPackages(project, project.nodeModules(), List.of(project.nodeModules()), packages);
    }

    static String installedPackages(Project project, Path nodeModules, List<Path> roots, List<String> packages) throws IOException {
        return installedPackages(nodeModules, roots, packages) + jarsState(project.classpathFile("build"));
    }

    /**
     * @param nodeModules   the node_modules the packages are read from, which may be one the command joined
     * @param installations the node_modules npm installed in, which nodeModules is or links to
     * @param packages      the packages named
     * @return what tells one installation of the packages from another: what the package manager wrote is read
     *     where it wrote it, in each node_modules it installed in, since a joined node_modules has the packages and
     *     none of those files
     * @throws IOException if a file cannot be read
     */
    static String installedPackages(Path nodeModules, List<Path> installations, List<String> packages) throws IOException {
        StringBuilder installed = new StringBuilder(String.join(",", packages)).append('\n');
        Set<Path> listed = new HashSet<>();
        for (String name : packages) {
            Path pkgDir = nodeModules.resolve(name);
            Path description = pkgDir.resolve("package.json");
            if (Files.isRegularFile(description)) {
                appendFileState(installed, nodeModules.relativize(description), description);
            }
            if (Files.isDirectory(pkgDir)) {
                appendWorkedPackages(installed, pkgDir, listed);
            }
        }
        for (Path root : installations) {
            for (String written : INSTALL_MARKERS) {
                Path marker = root.resolve(written);
                if (Files.isRegularFile(marker)) {
                    appendFileState(installed, marker, marker);
                }
            }
        }
        return installed.toString();
    }

    // A file by its name, its size and when it was written, a line
    private static void appendFileState(StringBuilder builder, Path named, Path file) throws IOException {
        builder.append(named).append(' ')
            .append(Files.size(file)).append(' ')
            .append(Files.getLastModifiedTime(file).toMillis()).append('\n');
    }

    // Whether a directory of a node_modules is a link that leads to one: also a junction of Windows, which npm links
    // the packages of a workspace with there, and which is no symbolic link
    private static boolean isLinked(Path pkgDir) throws IOException {
        return Files.isDirectory(pkgDir) && !pkgDir.toRealPath().equals(pkgDir.getParent().toRealPath().resolve(pkgDir.getFileName()));
    }

    // The packages that are worked on beside the project among a package and those it depends on, at any depth: what is
    // bundled of the package has their files too. Each is listed once, file by file. One a package manager installed,
    // whose real path is inside a node_modules, as in its store, is told by what the package manager wrote, and is
    // looked into for what it depends on alone: that can be a package of the workspace.
    private static void appendWorkedPackages(StringBuilder builder, Path pkgDir, Set<Path> seen) throws IOException {
        Deque<Path> packages = new ArrayDeque<>(List.of(pkgDir));
        while (!packages.isEmpty()) {
            Path real = packages.poll().toRealPath();
            if (!seen.add(real)) {
                continue;
            }
            if (isInstalled(real)) {
                packages.addAll(foundDependencies(real));
            } else {
                builder.append(real).append('\n');
                appendWorkedPackageListing(builder, real);
                packages.addAll(linkedPackages(real));
                packages.addAll(foundDependencies(real));
            }
        }
    }

    private static boolean isInstalled(Path real) {
        return Stream.iterate(real, Objects::nonNull, Path::getParent)
            .anyMatch(dir -> dir.getFileName() != null && NODE_MODULES.equals(dir.getFileName().toString()));
    }

    // The packages of a worked package's own node_modules that are links, whether it says it depends on them or not
    private static Set<Path> linkedPackages(Path root) throws IOException {
        Set<Path> linked = new TreeSet<>();
        for (Path installed : children(root.resolve(NODE_MODULES))) {
            // the packages of a scope are in a directory of their own
            for (Path candidate : installed.getFileName().toString().startsWith("@") ? children(installed) : List.of(installed)) {
                if (isLinked(candidate)) {
                    linked.add(candidate);
                }
            }
        }
        return linked;
    }

    // Where Node finds each package the description of one depends on, as in the workspace it is one of
    private static Set<Path> foundDependencies(Path root) throws IOException {
        Set<Path> dependencies = new TreeSet<>();
        for (String name : declaredDependencies(root)) {
            Path found = requiredFrom(root, name);
            if (found != null) {
                dependencies.add(found);
            }
        }
        return dependencies;
    }

    private static List<Path> children(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }

    /**
     * @param classpathFile a class path, a jar a line
     * @return the jars by what they are as well as where: a snapshot jar is written again where it was, and its size
     *     and time tell one from the other
     * @throws IOException if the class path cannot be read
     */
    static String jarsState(Path classpathFile) throws IOException {
        StringBuilder state = new StringBuilder();
        for (String entry : Files.readAllLines(classpathFile)) {
            if (entry.isBlank()) {
                continue;
            }
            Path jar = Path.of(entry.trim());
            state.append(entry.trim());
            if (Files.isRegularFile(jar)) {
                state.append(' ').append(Files.size(jar)).append(' ').append(Files.getLastModifiedTime(jar).toMillis());
            }
            state.append('\n');
        }
        return state.toString();
    }

    // A package worked on beside the project, file by file. A link in it is followed, and listed with where it leads,
    // so that a file it now leads to elsewhere is a change; and what is installed in its own node_modules is read
    // from what the package manager wrote there, as it is for the project's.
    private static void appendWorkedPackageListing(StringBuilder builder, Path root) throws IOException {
        List<String> lines = new ArrayList<>();
        Files.walkFileTree(root, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                // where a directory that is a link leads, its node_modules too, before what is in it is read or skipped
                if (Files.isSymbolicLink(dir)) {
                    lines.add(root.relativize(dir) + " -> " + dir.toRealPath());
                }
                if (!dir.equals(root) && dir.getFileName() != null && IGNORED_DIRS.contains(dir.getFileName().toString())) {
                    if (NODE_MODULES.equals(dir.getFileName().toString())) {
                        for (String written : INSTALL_MARKERS) {
                            Path marker = dir.resolve(written);
                            if (Files.isRegularFile(marker)) {
                                lines.add(root.relativize(marker) + " " + Files.size(marker) + " " + Files.getLastModifiedTime(marker).toMillis());
                            }
                        }
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile()) {
                    String link = Files.isSymbolicLink(file) ? " -> " + file.toRealPath() : "";
                    lines.add(root.relativize(file) + link + " " + attrs.size() + " " + attrs.lastModifiedTime().toMillis());
                } else if (attrs.isSymbolicLink()) {
                    // a link that leads nowhere, which the walk gives as the link itself
                    lines.add(root.relativize(file) + " -> " + Files.readSymbolicLink(file) + " (missing)");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                // a link back to a directory above it is listed as such; any other failure to read the package fails
                // the fingerprint, which is otherwise of less than the package
                if (e instanceof FileSystemLoopException) {
                    lines.add(root.relativize(file) + " -> (loop)");
                    return FileVisitResult.CONTINUE;
                }
                throw e;
            }
        });
        Collections.sort(lines);
        lines.forEach(line -> builder.append(line).append('\n'));
    }

    /**
     * @param roots    the node_modules to read packages from: the project's, then each that a package of a library
     *                 was found in, which what the packages depend on is read from
     * @param selected the copy of each package a library depends on that the project's node_modules has none of, by
     *                 its name: the one Node.js finds from the first library that depends on it
     */
    record NpmRoots(List<Path> roots, Map<String, Path> selected) {
    }

    // A copy of a package, and the node_modules it was found in, which is the directory above it only where the
    // package has no scope
    private record Installed(Path nodeModules, Path copy) {
    }
}
