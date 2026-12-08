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
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
             FileLock ignored = channel.lock()) {
            recoverInterruptedSwap(output);
            // a library of Micronaut is no package whose JavaScript is read here: its modules are among its classes
            Set<String> libraryNames = libraries.names();
            Set<String> wanted = new LinkedHashSet<>(named.stream().filter(name -> !libraryNames.contains(name)).toList());
            // and what the libraries depend on, which the application runs with as it runs with them, wherever npm
            // installed it: beside the application's packages, or in a library's own node_modules
            List<Path> roots = npmRoots(project, libraries);
            Path root = npmRoot(project, kind, roots);
            libraries.npmDependencies().stream().filter(name -> Files.isDirectory(root.resolve(name))).forEach(wanted::add);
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
                if (file.startsWith(name + ".new.") || file.startsWith(name + ".new-")) {
                    JvmCommand.deleteRecursively(sibling);
                } else if (file.startsWith(name + ".old.") || file.startsWith(name + ".old-")) {
                    replaced.add(sibling);
                }
            }
        }
        if (!Files.exists(output) && !replaced.isEmpty()) {
            Path latest = replaced.getFirst();
            for (Path candidate : replaced) {
                if (Files.getLastModifiedTime(candidate).compareTo(Files.getLastModifiedTime(latest)) > 0) {
                    latest = candidate;
                }
            }
            Files.move(latest, output);
            replaced.remove(latest);
        }
        for (Path left : replaced) {
            JvmCommand.deleteRecursively(left);
        }
    }

    // The node_modules npm installed packages in: the project's, and that of each library that has a package npm
    // installed for it alone and not beside the project's
    private static List<Path> npmRoots(Project project, Libraries libraries) {
        Map<Path, List<String>> declared = new LinkedHashMap<>();
        for (Libraries.Library library : libraries.all()) {
            declared.put(library.project().directory(), library.project().npmDependencies());
        }
        return npmRoots(project.nodeModules(), declared);
    }

    // The node_modules the modules are read from: the project's, or those roots joined, as Node.js would find a
    // package from the library that depends on it
    private static Path npmRoot(Project project, String kind, List<Path> roots) throws IOException {
        if (roots.size() == 1) {
            return roots.get(0);
        }
        Path joined = project.state().resolve("npm").resolve(kind + "-node_modules");
        NodeModules.join(joined, roots);
        return joined;
    }

    /**
     * @param own       the node_modules of the project
     * @param libraries the directory of each library, with the npm packages it depends on
     * @return the node_modules to read packages from: the project's, and that of each library that has a package
     *     there which the project's has not
     * @throws IllegalStateException where the project and a library have versions of a package that are not
     *     compatible: the application runs with one copy of each package, and one of them would be given the other's
     */
    static List<Path> npmRoots(Path own, Map<Path, List<String>> libraries) {
        List<Path> roots = new ArrayList<>(List.of(own));
        libraries.forEach((directory, packages) -> {
            Path installed = directory.resolve(NODE_MODULES);
            for (String name : packages) {
                checkCompatible(name, own.resolve(name), installed.resolve(name));
            }
            if (packages.stream().anyMatch(name -> !Files.isDirectory(own.resolve(name)) && Files.isDirectory(installed.resolve(name)))) {
                roots.add(installed);
            }
        });
        return roots;
    }

    // A package the application has and a library has a copy of its own of: the two are one copy at run time, which
    // is the application's, and that is what the library gets only where npm would call the versions compatible
    private static void checkCompatible(String name, Path application, Path library) {
        if (!Files.isDirectory(application) || !Files.isDirectory(library)) {
            return;
        }
        try {
            if (Files.isSameFile(application, library)) {
                return;
            }
        } catch (IOException e) {
            // read below as two copies
        }
        String ours = packageVersion(application);
        String theirs = packageVersion(library);
        if (!Objects.equals(compatibility(ours), compatibility(theirs))) {
            throw new IllegalStateException("The npm package " + name + " is installed twice, in versions that are not compatible: " + ours + " in "
                + application + " for the application, and " + theirs + " in " + library + " for a library of it. The application runs with one"
                + " copy of each package: install a version that both accept");
        }
    }

    private static String packageVersion(Path directory) {
        try {
            return Json.parse(Files.readString(directory.resolve(Project.FILE_NAME))) instanceof Map<?, ?> described
                && described.get("version") instanceof String version ? version : null;
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * @param version a version of an npm package
     * @return what a version compatible with it shares with it, as a caret range of npm reads it: the major version,
     *     the minor below 1.0.0, and the whole version below 0.1.0
     */
    static String compatibility(String version) {
        if (version == null) {
            return null;
        }
        String[] parts = version.split("[.+-]", 4);
        if (parts.length < 3) {
            return version;
        }
        if (!parts[0].equals("0")) {
            return parts[0];
        }
        return parts[1].equals("0") ? version : "0." + parts[1];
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
            } catch (IllegalStateException ignored) {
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
                } catch (InterruptedException interrupted) {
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

    static String installedPackages(Project project, Libraries libraries, List<String> packages) throws IOException {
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
        for (String name : packages) {
            Path pkgDir = nodeModules.resolve(name);
            Path description = pkgDir.resolve("package.json");
            if (Files.isRegularFile(description)) {
                appendFileState(installed, nodeModules.relativize(description), description);
            }
            if (Files.isSymbolicLink(pkgDir)) {
                appendLinkedPackage(installed, pkgDir);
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

    // A package that is a link: one worked on beside the project is listed file by file, and one a package manager
    // linked from its store, whose real path is still inside a node_modules, is not
    private static void appendLinkedPackage(StringBuilder builder, Path pkgDir) throws IOException {
        Path real = pkgDir.toRealPath();
        boolean storePackage = Stream.iterate(real, Objects::nonNull, Path::getParent)
            .anyMatch(dir -> dir.getFileName() != null && NODE_MODULES.equals(dir.getFileName().toString()));
        if (!storePackage && Files.isDirectory(real)) {
            appendWorkedPackageListing(builder, real);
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

    private static void appendWorkedPackageListing(StringBuilder builder, Path root) throws IOException {
        List<String> lines = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(root) && dir.getFileName() != null && IGNORED_DIRS.contains(dir.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile()) {
                    lines.add(root.relativize(file) + " " + attrs.size() + " " + Files.getLastModifiedTime(file).toMillis());
                }
                return FileVisitResult.CONTINUE;
            }
        });
        Collections.sort(lines);
        lines.forEach(line -> builder.append(line).append('\n'));
    }
}
