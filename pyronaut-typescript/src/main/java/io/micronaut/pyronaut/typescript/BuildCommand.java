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
import io.micronaut.pyronaut.jarbuild.FatJarPackager;
import io.micronaut.pyronaut.jarbuild.FatJarRequest;
import io.micronaut.pyronaut.nativemetadata.NativeLogback;
import io.micronaut.pyronaut.nativemetadata.NativeResources;
import io.micronaut.pyronaut.nativemetadata.ReachabilityMetadata;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Handles {@code build} ({@code fat-jar}, {@code library}, {@code docker-jvm}, {@code native}) and {@code run}
 * commands.
 */
final class BuildCommand {

    static final String LIBRARY_FORMAT = TypeScriptProject.LIBRARY.value();
    static final String DOCKER_JVM_FORMAT = ProjectModel.PackagingFormat.DOCKER_JVM.value();
    static final String NATIVE_FORMAT = TypeScriptProject.NATIVE.value();
    private static final String JAR_TOOL = "io.micronaut.pyronaut.jarbuild.PyronautJarBuildMain";
    // the files the command wrote outside what it keeps for the project, a path relative to the project on each line
    private static final String OUTPUTS_FILE = "outputs.txt";
    // how large a configuration of Logback that is read for a native executable can be, and how many it includes
    private static final int MAX_LOGBACK_CONFIGURATION_BYTES = 1024 * 1024;
    private static final int MAX_LOGBACK_CONFIGURATIONS = 1024;
    private static final String DOCKERFILE = "Dockerfile";
    private static final String BUILD = "build";
    private static final String RUNTIME = "runtime";

    private BuildCommand() {
    }

    /**
     * Removes what the command wrote: what it keeps for the project, and of {@code dist} the files a build wrote
     * there. Another script of the project may write to {@code dist} as well, and what it wrote is left.
     *
     * @param project the project
     * @throws IOException if a file cannot be removed
     */
    static void clean(Project project) throws IOException {
        Path dist = project.directory().resolve("dist").toAbsolutePath().normalize();
        Path outputs = project.state().resolve(OUTPUTS_FILE);
        if (Files.isRegularFile(outputs) && Files.isDirectory(dist, LinkOption.NOFOLLOW_LINKS)) {
            Path realDist = dist.toRealPath();
            boolean inProject = realDist.startsWith(project.directory().toRealPath());
            for (String line : Files.readAllLines(outputs, StandardCharsets.UTF_8)) {
                Path file = dist.getParent().resolve(line).normalize();
                if (inProject && !line.isBlank() && isRecordedOutput(file, dist, realDist)) {
                    Files.delete(file);
                }
            }
        }
        JvmCommand.deleteRecursively(project.state());
        if (Files.isDirectory(dist, LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> left = Files.list(dist)) {
                if (left.findAny().isEmpty()) {
                    Files.delete(dist);
                }
            }
        }
    }

    // A file of dist itself, as the line names it and once the links of its directories are followed: dist is a
    // directory of the project and not a link
    private static boolean isRecordedOutput(Path file, Path dist, Path realDist) throws IOException {
        if (!file.startsWith(dist) || file.equals(dist) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Path parent = file.getParent();
        return parent != null && parent.toRealPath().startsWith(realDist);
    }

    /**
     * Notes a file the command writes outside what it keeps for the project, which {@code clean} removes.
     *
     * @param project the project
     * @param file    the file
     * @throws IOException if the note cannot be written
     */
    static void recordOutput(Project project, Path file) throws IOException {
        String line = project.directory().toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize()).toString().replace(File.separatorChar, '/');
        Path outputs = project.state().resolve(OUTPUTS_FILE);
        List<String> recorded = Files.isRegularFile(outputs) ? Files.readAllLines(outputs, StandardCharsets.UTF_8) : List.of();
        if (!recorded.contains(line)) {
            Files.createDirectories(outputs.getParent());
            Files.writeString(outputs, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    static int build(Project project, Libraries libraries, CliOptions options, JvmCommand jvm) throws IOException, InterruptedException {
        int status = DependencySync.sync(project, libraries, options, jvm, false, false);
        if (status != 0) {
            return status;
        }
        List<Path> runtime = DependencySync.classpath(project, libraries, RUNTIME);
        status = compileAll(project, libraries, jvm, runtime);
        if (status != 0) {
            return status;
        }
        long started = System.nanoTime();
        String format = options.format() == null ? project.format() : options.format();
        checkFormat(project, format);
        if (format.equals(NATIVE_FORMAT)) {
            return nativeExecutable(project, libraries, options, jvm);
        }
        Path jar = project.directory().resolve("dist").resolve(project.jarName());
        List<Path> resources = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("main"))) {
            resources.add(project.npmModules("main"));
        }
        resources.addAll(resourceRoots(project, runtime));
        List<Path> packagedRoots = new ArrayList<>(resources);
        packagedRoots.add(project.classes("main"));
        Path packaged = project.classpathFile(RUNTIME);
        if (!libraries.isEmpty()) {
            packaged = project.classpathFile("runtime-packaged");
            JvmCommand.write(packaged, String.join("\n", runtime.stream().map(Path::toString).toList()) + "\n");
        }
        Path stamp = project.state().resolve("dist").resolve(project.jarName() + ".sha256");
        String inputs = buildFingerprint(format, jar, project, libraries, packagedRoots, packaged);
        if (Files.isRegularFile(jar) && Files.isRegularFile(stamp) && Files.readString(stamp).equals(inputs)) {
            jvm.timed("jar (as written before)", started);
            System.out.println(project.directory().relativize(jar));
            return format.equals(DOCKER_JVM_FORMAT) ? containerImage(project, jvm, jar, Packaging.containerTool()) : 0;
        }
        if (project.library()) {
            List<Path> roots = new ArrayList<>();
            roots.add(project.classes("main"));
            roots.addAll(resources);
            LibraryJar.write(jar, roots, project.name(), project.version());
        } else {
            status = packageApplication(project, jvm, jar, resources, runtime, packaged);
            if (status != 0) {
                return status;
            }
        }
        JvmCommand.write(stamp, inputs);
        // noted once the jar is written: a build that failed before leaves a file of that name alone at clean
        recordOutput(project, jar);
        jvm.timed("jar written", started);
        System.out.println(project.directory().relativize(jar));
        return format.equals(DOCKER_JVM_FORMAT) ? containerImage(project, jvm, jar, Packaging.containerTool()) : 0;
    }

    // A library is built as one, and only a library
    private static void checkFormat(Project project, String format) {
        if (format.equals(LIBRARY_FORMAT) != project.library()) {
            throw new IllegalArgumentException(project.library() ? "The project is a library, which is built as one: a jar of its own classes"
                : "A library says so in its " + Project.FILE_NAME + ", for what depends on it: \"packaging\": { \"format\": \"library\" } in the \"" + Project.FIELD + "\" field");
        }
    }

    // The jar of an application: its classes, its resources and what it runs with, the class path written to packaged
    private static int packageApplication(Project project, JvmCommand jvm, Path jar, List<Path> resources, List<Path> runtime, Path packaged)
        throws IOException, InterruptedException {
        Path packager = packagerLibraries();
        if (packager == null) {
            new FatJarPackager().packageApplication(FatJarRequest.builder(jar, project.classes("main"), Project.MAIN_CLASS)
                .resourceDirectories(resources)
                .classpath(runtime)
                .applicationName(project.name())
                .applicationVersion(project.version())
                .build());
            return 0;
        }
        // The packager copies its launcher from the jar it is loaded from, which a native executable is not: it
        // runs in a JVM, from the jars beside the executable. A build needs the JDK in any case.
        List<Path> jars;
        try (Stream<Path> files = Files.list(packager)) {
            jars = files.filter(file -> file.toString().endsWith(".jar")).sorted().toList();
        }
        List<String> command = jvm.java(project, jars);
        // Each value with its option, as one argument: the packager reads an argument that starts with @ as
        // the name of a file of arguments, and the name of an npm package may start so.
        command.addAll(List.of(JAR_TOOL, "--output=" + jar, "--classes-dir=" + project.classes("main"),
            "--classpath-file=" + packaged, "--name=" + project.name(), "--version=" + project.version(), "--main-class=" + Project.MAIN_CLASS));
        for (Path directory : resources) {
            command.add("--resource-dir=" + directory);
        }
        return jvm.execute(project, command);
    }

    static int runApplication(Project project, Libraries libraries, CliOptions options, JvmCommand jvm) throws IOException, InterruptedException {
        int status = DependencySync.sync(project, libraries, options, jvm, false, false);
        if (status != 0) {
            return status;
        }
        List<Path> runtime = DependencySync.classpath(project, libraries, RUNTIME);
        status = compileAll(project, libraries, jvm, runtime);
        if (status != 0) {
            return status;
        }
        List<Path> classpath = new ArrayList<>(applicationRoots(project, runtime));
        classpath.addAll(runtime);
        classpath.addAll(DependencySync.inspector(project, options, classpath));
        List<String> command = jvm.java(project, classpath);
        command.addAll(JvmCommand.applicationOptions(project, options));
        command.add(Project.MAIN_CLASS);
        command.addAll(options.applicationArguments());
        if (System.getenv("MICRONAUT_TRACE") != null) {
            System.err.println("[micronaut] " + TestResourcesSession.redactSensitiveArgs(command));
        }
        ProcessBuilder builder = jvm.process(project, command).inheritIO();
        JvmCommand.applyDotEnv(builder.environment(), project.directory());
        return ManagedProcess.start(builder, "micronaut-child").waitFor();
    }

    // What build and run do once the project is resolved: its sources compiled, its npm packages and its front end built
    private static int compileAll(Project project, Libraries libraries, JvmCommand jvm, List<Path> runtime) throws IOException, InterruptedException {
        int status = TypeScriptCompiler.compile(project, libraries, jvm, "main", project.sources(), runtime, true);
        if (status == 0) {
            status = NpmModuleBuilder.build(project, libraries, jvm, "main", project.npmDependencies(), project.npmDependencies());
        }
        if (status == 0) {
            status = FrontEndRunner.prepare(project, libraries, jvm, true, false, false).status();
        }
        return status;
    }

    // The directories of the application on its class path, with the bundles of the front end of development mode
    // and the tests, or of a build
    static List<Path> applicationRoots(Project project, boolean development) throws IOException {
        return applicationRoots(project, List.of(), development);
    }

    static List<Path> applicationRoots(Project project, List<Path> runtimeClasspath) throws IOException {
        return applicationRoots(project, runtimeClasspath, false);
    }

    private static List<Path> applicationRoots(Project project, List<Path> runtimeClasspath, boolean development) throws IOException {
        List<Path> roots = new ArrayList<>();
        roots.add(project.classes("main"));
        if (Files.isDirectory(project.npmModules("main"))) {
            roots.add(project.npmModules("main"));
        }
        roots.addAll(resourceRoots(project, runtimeClasspath, development));
        return roots;
    }

    static List<Path> resourceRoots(Project project, List<Path> runtimeClasspath) throws IOException {
        return resourceRoots(project, runtimeClasspath, false);
    }

    private static List<Path> resourceRoots(Project project, List<Path> runtimeClasspath, boolean development) throws IOException {
        List<Path> roots = new ArrayList<>();
        Path bundles = project.webOutput(development);
        if (project.web() != null && Files.isDirectory(bundles)) {
            // the bundles of the front end, which the command wrote: those of a build, or those of the tests. They
            // come first, as the first resource of a name is the one the application loads: a file of the project's
            // resources by the name of a bundle does not stand in for the bundle the command just wrote.
            roots.add(bundles);
        }
        roots.addAll(project.resourceRoots());
        boolean configured = roots.stream().anyMatch(root -> Files.isRegularFile(root.resolve("logback.xml")) || Files.isRegularFile(root.resolve("logback-test.xml")));
        boolean hasLogback = !configured && Files.isRegularFile(project.classpathFile(RUNTIME));
        if (hasLogback) {
            List<Path> runtime = runtimeClasspath.isEmpty() ? DependencySync.classpath(project, Libraries.of(project), RUNTIME) : runtimeClasspath;
            if (runtime.stream().anyMatch(entry -> entry.getFileName().toString().startsWith("logback-classic"))) {
                roots.add(defaultLogging(project));
            }
        }
        return roots;
    }

    /**
     * @param project the project
     * @return the directory of the command's configuration of Logback, written where it is not there as it is: a
     *     build that writes it again changes the time the jar is told to be written again by
     * @throws IOException if it cannot be written
     */
    static Path defaultLogging(Project project) throws IOException {
        Path defaults = project.state().resolve("defaults");
        JvmCommand.writeIfChanged(defaults.resolve("logback.xml"), Packaging.logback());
        return defaults;
    }

    /**
     * @param project the project
     * @param jar     the jar of the application
     * @return the Dockerfile beside the jar that runs it, noted as what the build writes, which clean removes
     * @throws IOException if it cannot be written
     */
    static Path dockerfile(Project project, Path jar) throws IOException {
        TypeScriptProject.Settings settings = project.typescript();
        Path dockerfile = jar.resolveSibling(DOCKERFILE);
        JvmCommand.writeIfChanged(dockerfile, Packaging.dockerfile(settings.baseImage(), jar.getFileName().toString(), settings.jvmOptions()));
        recordOutput(project, dockerfile);
        return dockerfile;
    }

    static String buildFingerprint(String format, Path jar, Project project, Libraries libraries, List<Path> packagedRoots, Path classpathFile)
        throws IOException {
        List<Path> runtime = Files.isRegularFile(classpathFile)
            ? Files.readAllLines(classpathFile).stream().filter(line -> !line.isBlank()).map(Path::of).toList()
            : List.of();
        return JvmCommand.digest(format + "\n" + jar + "\n" + project.name() + "\n" + project.version() + "\n"
            + listing(packagedRoots) + "\n" + libraries.written() + "\n"
            + classpathState(runtime) + "\n" + JvmCommand.installed());
    }

    /**
     * @param classpath the entries of a class path
     * @return what is in them as well as where they are: a linked library's directory, or a jar written again where it
     *     was, changes what is packaged without changing the class path
     * @throws IOException if an entry cannot be read
     */
    static String classpathState(List<Path> classpath) throws IOException {
        StringBuilder state = new StringBuilder();
        for (Path entry : classpath) {
            state.append(entry).append('\n');
            if (Files.isDirectory(entry)) {
                state.append(listing(List.of(entry)));
            } else if (Files.isRegularFile(entry)) {
                state.append(Files.size(entry)).append(' ').append(Files.getLastModifiedTime(entry).toMillis()).append('\n');
            } else {
                state.append("missing\n");
            }
        }
        return state.toString();
    }

    /**
     * @param project the project
     * @param jvm     what runs the tool
     * @param jar     the jar of the application
     * @param tool    the program that builds the image, docker or podman, or null where there is none
     * @return the status of the tool
     * @throws IOException          if the image cannot be prepared
     * @throws InterruptedException if the build is stopped
     */
    static int containerImage(Project project, JvmCommand jvm, Path jar, String tool) throws IOException, InterruptedException {
        long started = System.nanoTime();
        TypeScriptProject.Settings settings = project.typescript();
        Path dockerfile = dockerfile(project, jar);
        System.out.println(project.directory().relativize(dockerfile));
        if (tool == null) {
            throw new IllegalStateException("Neither docker nor podman is on the path, so no image was built. " + project.directory().relativize(dockerfile)
                + " is written: build the image from it, or name the program that does with MICRONAUT_CONTAINER_TOOL");
        }
        String image = settings.image() == null || settings.image().isBlank() ? Packaging.imageName(project.name(), project.version()) : settings.image();
        Path context = project.state().resolve("dist").resolve("image");
        JvmCommand.deleteRecursively(context);
        try {
            Files.createDirectories(context);
            Files.copy(jar, context.resolve(jar.getFileName()));
            Files.copy(dockerfile, context.resolve(DOCKERFILE));
            int status = jvm.execute(project, List.of(tool, BUILD, "--tag", image, "--file", context.resolve(DOCKERFILE).toString(), context.toString()));
            if (status == 0) {
                jvm.timed("image built", started);
                System.out.println(image);
            }
            return status;
        } finally {
            JvmCommand.deleteRecursively(context);
        }
    }

    private static int nativeExecutable(Project project, Libraries libraries, CliOptions options, JvmCommand jvm) throws IOException, InterruptedException {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return nativeExecutable(project, libraries, options, jvm, resolveNativeImage(jvm.jdk().home().resolve("bin"), windows), windows);
    }

    /**
     * @param project     the project, compiled
     * @param libraries   the libraries of the project
     * @param options     what the command was asked
     * @param jvm         what runs native-image
     * @param nativeImage the native-image of the JDK
     * @param windows     whether the executable is one of Windows
     * @return the status of native-image
     * @throws IOException          if what native-image is given cannot be written
     * @throws InterruptedException if the build is stopped
     */
    static int nativeExecutable(Project project, Libraries libraries, CliOptions options, JvmCommand jvm, Path nativeImage, boolean windows)
        throws IOException, InterruptedException {
        long started = System.nanoTime();
        if (!Files.isRegularFile(nativeImage)) {
            throw new IllegalStateException("The JDK the application is built with has no native-image: " + jvm.jdk().home()
                + ". An executable is built with a GraalVM, which JAVA_HOME names");
        }
        String name = project.jarName();
        Path executable = project.directory().resolve("dist").resolve(name.substring(0, name.length() - ".jar".length()) + (windows ? ".exe" : ""));
        Files.createDirectories(executable.getParent());
        List<Path> runtime = DependencySync.classpath(project, libraries, RUNTIME);
        List<Path> classpath = new ArrayList<>(applicationRoots(project, runtime));
        classpath.addAll(runtime);
        ReachabilityMetadata.Selection metadata = DependencySync.reachabilityMetadata(project, options, runtime);
        List<String> more = new ArrayList<>(metadata.exclusions(classpath, entry -> {
            String coordinates = DependencySync.coordinates(options, entry);
            return coordinates == null ? null : coordinates.substring(0, coordinates.lastIndexOf(':'));
        }));
        more.addAll(metadata.configuration(List.of(imageResources(project, classpath, libraryJars(libraries)))));
        jvm.timed("reachability metadata of " + metadata.modules().size() + " libraries selected", started);
        more.addAll(namedImageOptions(project, System.getenv("MICRONAUT_NATIVE_IMAGE_OPTIONS")));
        Path argsFile = project.state().resolve("native-image.args");
        int status;
        try {
            status = jvm.execute(project, Packaging.nativeImage(nativeImage, classpath, Project.MAIN_CLASS, executable, more, argsFile));
        } finally {
            Files.deleteIfExists(argsFile);
        }
        if (status == 0) {
            // noted once it is built: a build that failed before leaves a file of that name alone at clean
            recordOutput(project, executable);
            jvm.timed("executable built", started);
            System.out.println(project.directory().relativize(executable));
        }
        return status;
    }

    static Path resolveNativeImage(Path bin, boolean windows) {
        if (windows) {
            Path exe = bin.resolve("native-image.exe");
            if (Files.isRegularFile(exe)) {
                return exe;
            }
            return bin.resolve("native-image.cmd");
        }
        return bin.resolve("native-image");
    }

    private static Path imageResources(Project project, List<Path> classpath, List<Path> libraryJars) throws IOException {
        Set<String> resources = new TreeSet<>(jarResourceNames(libraryJars));
        resources.addAll(resourceFiles(classpath).keySet());
        Logged logged = logged(classpath, project.directory());
        // what a configuration includes of a jar is a resource the image needs as well: Logback reads it as it starts
        resources.addAll(logged.resources());
        Path directory = project.state().resolve("native").resolve("resources");
        JvmCommand.write(directory.resolve(NativeResources.FILE_NAME), NativeResources.configuration(resources));
        if (logged.classes().isEmpty()) {
            Files.deleteIfExists(directory.resolve(NativeLogback.FILE_NAME));
        } else {
            JvmCommand.write(directory.resolve(NativeLogback.FILE_NAME), NativeLogback.configuration(logged.classes()));
        }
        return directory;
    }

    // The resources of the directories of the class path by name, the first of a name winning as it does at run time
    private static Map<String, Path> resourceFiles(List<Path> classpath) throws IOException {
        Map<String, Path> named = new LinkedHashMap<>();
        for (Path entry : classpath) {
            if (!Files.isDirectory(entry)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(entry)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String name = entry.relativize(file).toString().replace(File.separatorChar, '/');
                    if (isImageResource(name)) {
                        named.putIfAbsent(name, file);
                    }
                }
            }
        }
        return named;
    }

    /**
     * @param classpath the class path of the image
     * @param directory the directory of the project
     * @return what the configurations of Logback need of the image
     * @throws IOException if the configuration Logback starts with, or one it includes, cannot be read, or is larger
     *     than a configuration can be
     */
    static Logged logged(List<Path> classpath, Path directory) throws IOException {
        // what Logback reads as it starts, of a directory or a jar, and what that includes: another resource named as
        // a configuration is is no configuration unless one includes it. Logback starts with the first of the entry
        // configurations the class path has; another is read beside it for what it needs only where it can be, and
        // one that cannot be read does not stop the build of an application that never reads it.
        Set<String> logged = new TreeSet<>();
        Set<String> resources = new TreeSet<>();
        Set<NativeLogback.Include> read = new HashSet<>();
        boolean started = false;
        for (String name : NativeLogback.entryConfigurations()) {
            NativeLogback.Include entry = new NativeLogback.Include(false, name);
            if (!started) {
                started = readLogback(entry, classpath, directory, logged, resources, read);
                continue;
            }
            Set<String> otherLogged = new TreeSet<>();
            Set<String> otherResources = new TreeSet<>();
            Set<NativeLogback.Include> otherRead = new HashSet<>(read);
            try {
                readLogback(entry, classpath, directory, otherLogged, otherResources, otherRead);
            } catch (IOException _) {
                continue;
            }
            logged.addAll(otherLogged);
            resources.addAll(otherResources);
            read.addAll(otherRead);
        }
        return new Logged(logged, resources);
    }

    // A configuration of Logback and what it includes, at any depth, of what is not read yet: whether the
    // configuration itself is there to read
    private static boolean readLogback(NativeLogback.Include entry, List<Path> classpath, Path directory,
                                       Set<String> logged, Set<String> resources, Set<NativeLogback.Include> read) throws IOException {
        Deque<NativeLogback.Include> configurations = new ArrayDeque<>(List.of(entry));
        boolean found = false;
        while (!configurations.isEmpty()) {
            NativeLogback.Include include = configurations.poll();
            if (!read.add(include)) {
                continue;
            }
            if (read.size() > MAX_LOGBACK_CONFIGURATIONS) {
                throw new IOException("The configurations of Logback include more than " + MAX_LOGBACK_CONFIGURATIONS + " others");
            }
            Optional<byte[]> configuration = include.file() ? includedFile(directory, include.path()) : resource(classpath, directory, include.path());
            if (configuration.isPresent()) {
                found |= include == entry;
                if (!include.file()) {
                    resources.add(include.path());
                }
                NativeLogback.Configuration names = NativeLogback.read(configuration.get());
                logged.addAll(names.classes());
                configurations.addAll(names.includes());
            }
        }
        return found;
    }

    /**
     * @param project     the project
     * @param environment the options the environment names, or null
     * @return the options of {@code native-image} the developer names: those of the project, each an argument as it is
     *     written there, and then those of the environment, which are for one build and have the last word
     */
    static List<String> namedImageOptions(Project project, String environment) {
        List<String> named = new ArrayList<>(project.model().settings().build().nativeImageArgs());
        named.addAll(CliOptions.splitShellArgs(environment));
        return named;
    }

    // A file a configuration of Logback includes, where it is one of the project's: by where it really is, so that
    // no link of the project leads out of it
    private static Optional<byte[]> includedFile(Path directory, String path) throws IOException {
        Path root = directory.toRealPath();
        Optional<Path> file = fileBelow(root, path);
        if (file.isEmpty()) {
            return Optional.empty();
        }
        Path real = file.get().toRealPath();
        if (!real.startsWith(root)) {
            return Optional.empty();
        }
        try (InputStream in = Files.newInputStream(real)) {
            return Optional.of(configuration(in, path));
        }
    }

    /**
     * @param root a directory
     * @param name a name a configuration of Logback has for a file or a resource, as it is written there
     * @return the file of that name in the directory or below it, or empty where there is none, as where no file of
     *     the system can have such a name: as one with a colon on Windows
     */
    static Optional<Path> fileBelow(Path root, String name) {
        Path file;
        try {
            file = root.resolve(name).normalize();
        } catch (InvalidPathException _) {
            return Optional.empty();
        }
        return file.startsWith(root) && Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
    }

    // A configuration of Logback, which is a small file: one larger than a configuration can be is refused rather
    // than read whole
    private static byte[] configuration(InputStream in, String name) throws IOException {
        byte[] read = in.readNBytes(MAX_LOGBACK_CONFIGURATION_BYTES + 1);
        if (read.length > MAX_LOGBACK_CONFIGURATION_BYTES) {
            throw new IOException("The configuration of Logback " + name + " is larger than " + MAX_LOGBACK_CONFIGURATION_BYTES + " bytes");
        }
        return read;
    }

    // A resource of the class path, the first of its name winning as it does at run time: of a directory, or of a jar
    private static Optional<byte[]> resource(List<Path> classpath, Path project, String name) throws IOException {
        for (Path entry : classpath) {
            Optional<byte[]> found = Optional.empty();
            if (Files.isDirectory(entry)) {
                found = directoryResource(entry, project, name);
            } else if (Files.isRegularFile(entry) && entry.getFileName().toString().endsWith(".jar")) {
                found = jarResource(entry, name);
            }
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    // The resource of a directory of the class path, as its class loader finds it: the file of the name in the
    // directory itself, with what ./ and ../ say of it, so that ./logging/appenders.xml is logging/appenders.xml; not
    // a file of a directory below it that is another entry of the class path, nor one out of it. A link leads to a file of the
    // directory or of the project, as one to a file that is included does.
    private static Optional<byte[]> directoryResource(Path directory, Path project, String name) throws IOException {
        Optional<Path> file = fileBelow(directory.toAbsolutePath().normalize(), name);
        if (file.isEmpty()) {
            return Optional.empty();
        }
        Path real = file.get().toRealPath();
        if (!real.startsWith(directory.toRealPath()) && !real.startsWith(project.toRealPath())) {
            return Optional.empty();
        }
        try (InputStream in = Files.newInputStream(real)) {
            return Optional.of(configuration(in, name));
        }
    }

    // The resource of a jar of the class path, where it has an entry of its name
    private static Optional<byte[]> jarResource(Path jar, String name) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry found = zip.getEntry(name);
            if (found == null || found.isDirectory()) {
                return Optional.empty();
            }
            String described = name + " in " + jar.getFileName();
            if (found.getSize() > MAX_LOGBACK_CONFIGURATION_BYTES) {
                throw new IOException("The configuration of Logback " + described + " is larger than " + MAX_LOGBACK_CONFIGURATION_BYTES + " bytes");
            }
            try (InputStream in = zip.getInputStream(found)) {
                return Optional.of(configuration(in, described));
            }
        }
    }

    /**
     * @param libraryJars the jars of the libraries installed from npm, which are among the libraries of the project
     *                    as the directories of those that are linked are
     * @return the names of the resources in those jars
     * @throws IOException if a jar cannot be read
     */
    static Set<String> jarResourceNames(List<Path> libraryJars) throws IOException {
        Set<String> resources = new TreeSet<>();
        for (Path jar : libraryJars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                zip.stream().filter(entry -> !entry.isDirectory()).map(ZipEntry::getName)
                    .filter(name -> isImageResource(name) && !name.equals(JarFile.MANIFEST_NAME)).forEach(resources::add);
            }
        }
        return resources;
    }

    private static boolean isImageResource(String name) {
        return !name.endsWith(".class") && !name.startsWith("META-INF/native-image/") && !name.startsWith("META-INF/micronaut/");
    }

    // The jars of the libraries that were installed from npm, as they were published
    private static List<Path> libraryJars(Libraries libraries) {
        List<Path> jars = new ArrayList<>();
        for (Libraries.Library library : libraries.all()) {
            if (library.jar() != null && Files.isRegularFile(library.jar())) {
                jars.add(library.jar());
            }
        }
        return jars;
    }

    private static String listing(List<Path> roots) throws IOException {
        StringBuilder text = new StringBuilder();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                    text.append(file).append(' ').append(Files.size(file)).append(' ').append(Files.getLastModifiedTime(file).toMillis()).append('\n');
                }
            }
        }
        return text.toString();
    }

    private static Path packagerLibraries() {
        if (System.getProperty("org.graalvm.nativeimage.imagecode") == null) {
            return null;
        }
        Path executable = ProcessHandle.current().info().command().map(Path::of).orElse(null);
        Path home = executable == null || executable.getParent() == null ? null : executable.getParent().getParent();
        Path libraries = home == null ? null : home.resolve("lib");
        if (libraries == null || !Files.isDirectory(libraries)) {
            throw new IllegalStateException("The jars that package an application are not installed beside the command: " + libraries);
        }
        return libraries;
    }

    /**
     * What the configurations of Logback among the resources need of an image, and what they include, by whatever
     * name, as Logback finds it: a resource on the whole class path, its jars as well, and a file relative to the
     * directory the application runs in, which is the project's.
     *
     * @param classes   the names of the classes they name, which Logback makes by reflection
     * @param resources the names of the resources of the class path they include, at any depth: an image has a
     *                  resource of a jar only where it is told of it
     */
    record Logged(Set<String> classes, Set<String> resources) {
    }

}
