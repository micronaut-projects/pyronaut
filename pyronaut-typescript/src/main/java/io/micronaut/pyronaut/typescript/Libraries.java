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

import io.micronaut.pyronaut.config.model.ProjectModel;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The libraries of Micronaut among the npm packages a project depends on: a package whose {@code package.json} has
 * a {@code "micronaut"} field that says it is packaged as a library. Such a package brings beans, which the build of
 * the library wrote the Java classes of, and the Java artifacts those beans need.
 *
 * <p>A library comes in one of two ways. It is a project beside this one, which npm linked into
 * {@code node_modules}: a package of the same workspace, or one named by a {@code file:} address. The command then
 * compiles it before it compiles the project, and the project is compiled and run against its classes. Or it was
 * installed from a registry, and has the jar that {@code micronaut build} wrote for it in its {@code dist}
 * directory.</p>
 *
 * <p>Either way the Java artifacts the library names for its run time are resolved with those of the project, in one
 * resolution, and the package is none whose JavaScript is read from {@code node_modules}: the modules of a library
 * are among its classes.</p>
 */
final class Libraries {

    private static final String NODE_MODULES = "node_modules";

    private final List<Library> libraries;

    private Libraries(List<Library> libraries) {
        this.libraries = List.copyOf(libraries);
    }

    /**
     * @param project a project
     * @return its libraries, and theirs: each once, and one a library depends on before that library
     * @throws IOException if the description of a package cannot be read
     */
    static Libraries of(Project project) throws IOException {
        return read(project, Map.of());
    }

    /**
     * Reads the libraries of a project again that runs with these, after one of them changed.
     *
     * @param project the project
     * @return its libraries as they are now
     * @throws IOException if one of them cannot be read: also where the description of one the project had, and still
     *     depends on, is missing or no JSON, as it is for a moment while an editor writes it. A package that was never
     *     known as a library may be described so, and is none.
     */
    Libraries again(Project project) throws IOException {
        Map<String, Set<Path>> known = new LinkedHashMap<>();
        for (Library library : libraries) {
            library.places().forEach(place -> known.computeIfAbsent(place.name(), name -> new LinkedHashSet<>()).add(place.installed()));
        }
        return read(project, known);
    }

    private static Libraries read(Project project, Map<String, Set<Path>> known) throws IOException {
        Map<Path, Library> found = new LinkedHashMap<>();
        find(project, found, new LinkedHashSet<>(List.of(project.directory().toRealPath())), known);
        return new Libraries(new ArrayList<>(found.values()));
    }

    private static void find(Project project, Map<Path, Library> found, Set<Path> within, Map<String, Set<Path>> known) throws IOException {
        for (String name : project.npmDependencies()) {
            Path installed = isSafePackageName(name) ? resolvePackage(project, name, known.getOrDefault(name, Set.of())) : null;
            if (installed == null && known.containsKey(name)) {
                throw unwritten(name);
            }
            if (installed == null || !describesLibrary(installed, known.containsKey(name) ? name : null)) {
                continue;
            }
            Path real = installed.toRealPath();
            Place place = new Place(name, project, installed, real);
            if (found.containsKey(real)) {
                found.get(real).places().add(place);
                continue;
            }
            if (within.contains(real)) {
                throw new IllegalStateException("The library " + name + " depends on itself, by way of " + project.name());
            }
            Project library = loadLibrary(project, name, real);
            // a package that npm linked is a project that is worked on; one it copied is as it was published
            boolean worked = Stream.iterate(real, Objects::nonNull, Path::getParent)
                .noneMatch(path -> path.getFileName() != null && path.getFileName().toString().equals(NODE_MODULES));
            Path jar = worked ? null : publishedJar(name, library, real);
            Set<Path> inner = new LinkedHashSet<>(within);
            inner.add(real);
            find(library, found, inner, known);
            found.put(real, new Library(name, library, new ArrayList<>(List.of(place)), worked, jar));
        }
    }

    private static IOException unwritten(String name) {
        return new IOException("the " + Project.FILE_NAME + " of " + name + " is missing or not written whole");
    }

    // Whether the package installed in a directory has a "micronaut" field in its package.json. One known as a library,
    // by the name given, says so in a file that is written whole, or fails.
    private static boolean describesLibrary(Path installed, String known) throws IOException {
        String content;
        try {
            content = Files.readString(installed.resolve(Project.FILE_NAME));
        } catch (NoSuchFileException _) {
            if (known != null) {
                throw unwritten(known);
            }
            return false;
        }
        Object parsed;
        try {
            parsed = Json.parse(content);
        } catch (IllegalArgumentException e) {
            if (known != null) {
                throw unwritten(known);
            }
            // a package that is no library may describe itself as it likes
            if (!content.contains("\"" + Project.FIELD + "\"")) {
                return false;
            }
            throw e;
        }
        if (known != null && !(parsed instanceof Map<?, ?>)) {
            throw unwritten(known);
        }
        return parsed instanceof Map<?, ?> described && described.containsKey(Project.FIELD);
    }

    // The project of a library, which is to say it is packaged as one
    private static Project loadLibrary(Project project, String name, Path real) throws IOException {
        Project library = Project.load(real);
        if (!library.library()) {
            throw new IllegalStateException(name + ", which " + project.name() + " depends on, is an application: a library says \"packaging\": { \"format\": \""
                + TypeScriptProject.LIBRARY.value() + "\" } in the \"" + Project.FIELD + "\" field of its " + Project.FILE_NAME);
        }
        return library;
    }

    // The jar a library that is not worked on was published with
    private static Path publishedJar(String name, Project library, Path real) {
        Path jar = real.resolve("dist").resolve(library.jarName());
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("The package " + name + " is a library of Micronaut and has no " + real.relativize(jar)
                + ": it is published with the jar that `micronaut build` writes");
        }
        return jar;
    }

    private static boolean isSafePackageName(String name) {
        if (name == null || name.isBlank() || name.contains("\\") || name.contains("..")) {
            return false;
        }
        return !Path.of(name).isAbsolute();
    }

    // Node-style upward node_modules resolution supporting hoisted transitive libraries without mutating .pnpm. The
    // places given are those a library of the name was found at: one of them that is there without a description, as
    // while it is written, fails, and is not passed by for another copy of the package further up.
    private static Path resolvePackage(Project project, String name, Set<Path> known) throws IOException {
        Path directRoot;
        try {
            directRoot = project.nodeModules().toAbsolutePath().normalize();
        } catch (UncheckedIOException e) {
            // the packages of a workspace are joined in one directory, which fails while npm changes them
            throw new IOException(e.getMessage(), e);
        }
        Path direct = directRoot.resolve(name).normalize();
        if (direct.startsWith(directRoot) && Files.isRegularFile(direct.resolve(Project.FILE_NAME))) {
            return direct;
        }
        checkWritten(name, direct, known);
        for (Path dir = project.directory().toAbsolutePath().normalize(); dir != null; dir = dir.getParent()) {
            Path modules = dir.resolve(NODE_MODULES);
            Path candidate = modules.resolve(name).normalize();
            if (candidate.startsWith(modules) && Files.isRegularFile(candidate.resolve(Project.FILE_NAME))) {
                return candidate;
            }
            checkWritten(name, candidate, known);
        }
        return null;
    }

    private static void checkWritten(String name, Path candidate, Set<Path> known) throws IOException {
        // a link that leads nowhere is there
        if (known.contains(candidate) && Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw unwritten(name);
        }
    }

    boolean isEmpty() {
        return libraries.isEmpty();
    }

    /**
     * @return the libraries, one a library depends on before that library
     */
    List<Library> all() {
        return libraries;
    }

    /**
     * @return the names of the packages that are libraries, with each name one is depended on by
     */
    Set<String> names() {
        Set<String> names = new LinkedHashSet<>();
        libraries.forEach(library -> library.places().forEach(place -> names.add(place.name())));
        return names;
    }

    /**
     * @return the npm packages the libraries depend on and that are no libraries themselves: their JavaScript is
     *     read for the application, as that of the packages it names itself, since a library brings only its own
     *     modules among its classes
     */
    List<String> npmDependencies() {
        Set<String> names = names();
        Set<String> packages = new LinkedHashSet<>();
        for (Library library : libraries) {
            library.project().npmDependencies().stream().filter(name -> !names.contains(name)).forEach(packages::add);
        }
        return List.copyOf(packages);
    }

    /**
     * @return what the libraries add to a class path: the classes and the resources of those that are worked on,
     *     and the jars of the others
     */
    List<Path> classpath() {
        List<Path> entries = new ArrayList<>();
        for (Library library : libraries) {
            if (library.worked()) {
                entries.add(library.project().classes("main"));
                entries.addAll(library.project().resourceRoots());
            } else {
                entries.add(library.jar());
            }
        }
        return entries;
    }

    /**
     * @param model the settings of a project
     * @return those settings with the Java artifacts the libraries run with added to those of the project, so that
     *     one resolution finds a version of each
     */
    ProjectModel merged(ProjectModel model) {
        if (libraries.isEmpty()) {
            return model;
        }
        ProjectModel.Settings settings = model.settings();
        ProjectModel.Dependencies own = settings.dependencies();
        List<String> runtime = new ArrayList<>(own.runtime());
        List<String> boms = new ArrayList<>(orEmpty(own.boms()));
        Set<String> exclusions = new LinkedHashSet<>(orEmpty(own.exclusions()));
        Map<String, Set<String>> artifactExclusions = new LinkedHashMap<>();
        if (own.artifactExclusions() != null) {
            own.artifactExclusions().forEach((k, v) -> artifactExclusions.put(k, new LinkedHashSet<>(v)));
        }
        Set<String> repositories = new LinkedHashSet<>(orEmpty(settings.repositories()));
        for (Library library : libraries) {
            ProjectModel.Settings libSettings = library.project().model().settings();
            // a repository the library names by a path is one beside the library, wherever the application is
            orEmpty(libSettings.repositories()).forEach(repository -> repositories.add(declaredFrom(library.project().directory(), repository)));
            ProjectModel.Dependencies libDeps = libSettings.dependencies();
            libDeps.runtime().forEach(artifact -> addIfModuleAbsent(runtime, artifact));
            orEmpty(libDeps.boms()).forEach(bom -> addIfModuleAbsent(boms, bom));
            exclusions.addAll(orEmpty(libDeps.exclusions()));
            if (libDeps.artifactExclusions() != null) {
                libDeps.artifactExclusions().forEach((k, v) ->
                    artifactExclusions.computeIfAbsent(k, ignored -> new LinkedHashSet<>()).addAll(v));
            }
        }
        Map<String, List<String>> mergedArtifactExclusions = new LinkedHashMap<>();
        artifactExclusions.forEach((k, v) -> mergedArtifactExclusions.put(k, List.copyOf(v)));
        ProjectModel.Dependencies dependencies = new ProjectModel.Dependencies(
            runtime, own.developmentRuntime(), own.build(), own.test(),
            boms, List.copyOf(exclusions), mergedArtifactExclusions
        );
        return new ProjectModel(model.project(), model.buildSystem(), new ProjectModel.Settings(
            settings.coreVersion(), settings.platformVersion(), List.copyOf(repositories),
            settings.packaging(), dependencies, settings.run(), settings.controlPanel(), settings.build(),
            settings.test(), settings.sources(), settings.toolchain(), settings.validation(),
            settings.testResources(), settings.controlPanelConfigured(), settings.language()));
    }

    private static List<String> orEmpty(List<String> list) {
        return list == null ? List.of() : list;
    }

    /**
     * @param directory  the directory of the project that names the repository
     * @param repository a repository as a project names it
     * @return the repository as the project means it from any other directory: a relative path is resolved against
     *     the project's directory, and anything else is as it is
     */
    static String declaredFrom(Path directory, String repository) {
        String value = repository == null ? "" : repository.trim();
        String lower = value.toLowerCase(Locale.ROOT);
        if (value.isEmpty() || value.contains("://") || lower.startsWith("file:") || lower.equals("mavencentral") || lower.equals("mavenlocal")) {
            return repository;
        }
        Path path = Path.of(value);
        return path.isAbsolute() ? repository : directory.resolve(path).toAbsolutePath().normalize().toString();
    }

    // An artifact the target has not got already, whatever its version: the project's own version comes first, and a
    // library's after it
    static void addIfModuleAbsent(List<String> target, String coordinate) {
        String identity = identity(coordinate);
        if (target.stream().noneMatch(has -> identity(has).equals(identity))) {
            target.add(coordinate);
        }
    }

    /**
     * @param coordinate group:artifact[:version], group:artifact:extension:version or
     *                   group:artifact:extension:classifier:version
     * @return what tells one artifact from another apart from its version: the group, the artifact, the extension
     *     and the classifier, so that a classified jar is another artifact than the jar of the same module
     */
    static String identity(String coordinate) {
        String[] parts = coordinate.split(":", -1);
        return switch (parts.length) {
            case 2, 3 -> parts[0] + ":" + parts[1] + ":jar:";
            case 4 -> parts[0] + ":" + parts[1] + ":" + parts[2] + ":";
            case 5 -> parts[0] + ":" + parts[1] + ":" + parts[2] + ":" + parts[3];
            default -> coordinate;
        };
    }

    /**
     * @return what a resolution of the project depends on beside the project itself: what each library says of
     *     itself
     */
    String described() {
        StringBuilder text = new StringBuilder();
        libraries.forEach(library -> text.append(library.name()).append('\n').append(library.worked()).append('\n').append(library.project().described()).append('\n'));
        return text.toString();
    }

    /**
     * @return what tells that a source or a resource of a library that is worked on changed: the files there are,
     *     each with when it was written, and the directory the package of each library is in
     * @throws IOException if a directory cannot be read
     */
    String written() throws IOException {
        StringBuilder text = new StringBuilder();
        for (Library library : libraries) {
            for (Place place : library.places()) {
                text.append(place.dependant().directory()).append(": ").append(place.name()).append(" -> ").append(leadsTo(place)).append('\n');
            }
            if (!library.worked()) {
                continue;
            }
            List<Path> roots = new ArrayList<>(library.project().resourceRoots());
            roots.add(library.project().sources());
            roots.add(library.project().directory().resolve(Project.FILE_NAME));
            for (Path root : roots) {
                SourceFiles.state(root).forEach(file -> text.append(file).append('\n'));
            }
        }
        return text.toString();
    }

    // Where a package of a library is now: npm may install it nearer to what depends on it, or link it elsewhere. Where
    // that cannot be told, as while npm installs, it is where it was: it is looked for again at the next look.
    private static String leadsTo(Place place) {
        try {
            Path installed = resolvePackage(place.dependant(), place.name(), Set.of(place.installed()));
            return installed == null ? "nowhere" : installed.toRealPath().toString();
        } catch (IOException _) {
            return place.real().toString();
        }
    }

    /**
     * A library.
     *
     * @param name      the name the project depends on it by
     * @param project   the library, as a project
     * @param places    where it was found, once for each project that depends on it
     * @param worked    whether it is a project beside the one that depends on it, which is compiled with it
     * @param jar       the jar it was published with, where it is not worked on
     */
    record Library(String name, Project project, List<Place> places, boolean worked, Path jar) {
    }

    /**
     * Where a library was found for a project that depends on it.
     *
     * @param name      the name the project depends on it by
     * @param dependant the project
     * @param installed the directory of its package in a node_modules, which is a link where it is worked on
     * @param real      the directory that is
     */
    record Place(String name, Project dependant, Path installed, Path real) {
    }
}
