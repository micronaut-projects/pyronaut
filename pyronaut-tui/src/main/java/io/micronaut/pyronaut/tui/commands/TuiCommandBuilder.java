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
package io.micronaut.pyronaut.tui.commands;

import io.micronaut.pyronaut.config.model.PyprojectModel;
import io.micronaut.pyronaut.config.model.PyprojectModelReader;
import io.micronaut.python.cli.ui.Mode;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Builds foreground, managed JVM, native-dev, and direct-source command lines for {@link PyronautDelegatingTuiCommand}.
 */
final class TuiCommandBuilder {

    private static final String RUNTIME_DEPENDENCIES = "__pyronaut__/resolved-runtime-dependencies";
    private static final String DEVELOPMENT_RUNTIME_DEPENDENCIES = "__pyronaut__/resolved-development-runtime-dependencies";
    private static final String BUILD_DEPENDENCIES = "__pyronaut__/resolved-build-dependencies";
    private static final String TEST_DEPENDENCIES = "__pyronaut__/resolved-test-dependencies";
    private static final String CLASSES_DIR = "__pyronaut__/classes";
    private static final String TEST_CLASSES_DIR = "__pyronaut__/test-classes";
    private static final String RUN_MAIN_CLASS = "io.micronaut.pyronaut.run.PyronautRunMain";
    private static final String TEST_MAIN_CLASS = "io.micronaut.pyronaut.test.PyronautTestMain";
    private static final String CONTROL_PANEL_ENABLED_PROPERTY = "micronaut.control-panel.enabled";
    private static final String CONTROL_PANEL_PATH_PROPERTY = "micronaut.control-panel.path";
    private static final String CONTROL_PANEL_SECURITY_ACCESS_PROPERTY = "micronaut.control-panel.security.access";
    private static final String CONTROL_PANEL_ENABLED_ENV = "PYRONAUT_CONTROL_PANEL_ENABLED";
    private static final String DEFAULT_CONTROL_PANEL_PATH = "/control-panel";
    private static final String MICRONAUT_ENVIRONMENTS_PROPERTY = "micronaut.environments";
    private static final String MICRONAUT_ENVIRONMENTS_ENV = "MICRONAUT_ENVIRONMENTS";
    private static final String DEVELOPMENT_ENVIRONMENT = "dev";
    private static final String PROJECT_DIR_OPTION = "--project-dir";
    private static final String RUNTIME_SCOPE = "runtime";
    private static final List<String> DELEGATE_JVM_FLAGS = List.of(
        "--sun-misc-unsafe-memory-access=allow",
        "--enable-native-access=ALL-UNNAMED"
    );
    private static final List<String> DEV_MANAGEMENT_JVM_FLAGS = List.of(
        "-Dendpoints.all.enabled=true",
        "-Dendpoints.all.sensitive=false",
        "-Dendpoints.loggers.write-sensitive=false"
    );

    private TuiCommandBuilder() {
    }

    static List<String> buildDirectSourceCommand(Mode mode,
                                                Path reports,
                                                Path directDevExecutable,
                                                String javaHome,
                                                String toolchainType,
                                                ControlPanelSettings controlPanel,
                                                List<String> directArgs) {
        List<String> command = new ArrayList<>();
        command.add(directDevExecutable.toString());
        // Native pyronaut-dev does not populate java.home like a regular JVM
        // launcher. The direct CLI supplies this property so the in-process
        // javac compiler can locate the JDK modules; the TUI must do the same.
        if (javaHome != null && !javaHome.isBlank()) {
            command.add("-Djava.home=" + javaHome);
        }
        if (toolchainType != null && !toolchainType.isBlank()) {
            command.add("-Dpyronaut.dev.toolchain.type=" + toolchainType);
        }
        command.add("-Dpyronaut.dev.direct.command=" + (mode == Mode.RUN ? "dev" : "test"));
        if (directArgs.stream().noneMatch(value -> value.startsWith("-Dmicronaut.environments="))) {
            command.add("-Dmicronaut.environments=" + (mode == Mode.RUN ? "dev" : "test"));
        }
        if (mode == Mode.RUN) {
            command.addAll(controlPanelJvmArgs(controlPanel));
        }
        if (mode == Mode.TEST) {
            command.add("test");
        }
        command.addAll(directArgsWithReports(mode, reports, directArgs));
        return command;
    }

    // Tests are told where to write their reports, before any arguments the -- separator hands to the test runner
    private static List<String> directArgsWithReports(Mode mode, Path reports, List<String> directArgs) {
        List<String> args = new ArrayList<>(directArgs);
        if (mode == Mode.TEST && reports != null) {
            int separator = args.indexOf("--");
            List<String> reportArgs = List.of("--report", reports.toAbsolutePath().normalize().toString());
            if (separator < 0) {
                args.addAll(0, reportArgs);
            } else {
                args.addAll(separator, reportArgs);
            }
        }
        return args;
    }

    static List<String> buildForegroundCommand(Path project,
                                               String commandName,
                                               Path executable,
                                               List<String> arguments,
                                               Path nativeDevExecutable,
                                               Set<String> nativeCommands) {
        if (nativeDevExecutable != null && nativeCommands.contains(commandName)) {
            return buildNativeDevCommand(project, commandName, arguments, Optional.empty(), nativeDevExecutable);
        }
        List<String> command = new ArrayList<>(arguments.size() + 1);
        command.add(executable.toString());
        command.addAll(arguments);
        return command;
    }

    static ManagedCommand buildManagedRunCommand(Path project,
                                                Path runExecutable,
                                                Path nativeDevExecutable,
                                                Set<String> nativeCommands,
                                                String javaHome,
                                                PyprojectModelReader modelReader,
                                                Consumer<String> logger,
                                                Optional<TuiTestResourcesMonitor.Connection> connection) throws IOException {
        if (nativeDevExecutable != null && nativeCommands.contains("run")) {
            List<String> command = new ArrayList<>(
                buildNativeDevCommand(project, "run", List.of(PROJECT_DIR_OPTION, project.toString()), connection, nativeDevExecutable)
            );
            // the Control Panel setting first, as the native launch reads its properties ahead of the command
            command.addAll(1, controlPanelJvmArgs(controlPanelSettings(project, modelReader, logger)));
            return new ManagedCommand(command, null);
        }
        int managementPort = findAvailablePort();
        String managementServerUri = "http://127.0.0.1:" + managementPort;
        List<String> jvmArgs = new ArrayList<>(DEV_MANAGEMENT_JVM_FLAGS);
        jvmArgs.add("-Dendpoints.all.port=" + managementPort);
        addDevelopmentControlPanelJvmArgs(project, modelReader, logger, jvmArgs);
        return new ManagedCommand(
            buildJavaDelegateCommand(
                javaHome,
                RUN_MAIN_CLASS,
                readRuntimeClasspathEntries(project, runExecutable),
                List.of(PROJECT_DIR_OPTION, project.toString()),
                jvmArgs,
                connection
            ),
            managementServerUri
        );
    }

    static List<String> buildManagedTestCommand(Path project,
                                                Path testExecutable,
                                                Path nativeDevExecutable,
                                                Set<String> nativeCommands,
                                                String javaHome,
                                                Optional<TuiTestResourcesMonitor.Connection> connection) throws IOException {
        if (nativeDevExecutable != null && nativeCommands.contains("test")) {
            return buildNativeDevCommand(project, "test", List.of(PROJECT_DIR_OPTION, project.toString()), connection, nativeDevExecutable);
        }
        if (isJavaLauncherDistribution(testExecutable)) {
            return buildJavaDelegateCommand(
                javaHome,
                TEST_MAIN_CLASS,
                readTestClasspathEntries(project, testExecutable),
                List.of(PROJECT_DIR_OPTION, project.toString()),
                List.of(),
                connection
            );
        }
        return List.of(testExecutable.toString(), PROJECT_DIR_OPTION, project.toString());
    }

    /**
     * The properties of a launch's Control Panel setting.
     */
    static List<String> controlPanelJvmArgs(ControlPanelSettings settings) {
        if (!settings.enabled()) {
            return List.of("-D" + CONTROL_PANEL_ENABLED_PROPERTY + "=false");
        }
        return List.of(
            "-D" + CONTROL_PANEL_ENABLED_PROPERTY + "=true",
            "-D" + CONTROL_PANEL_PATH_PROPERTY + "=" + settings.path(),
            "-D" + CONTROL_PANEL_SECURITY_ACCESS_PROPERTY + "=ANONYMOUS"
        );
    }

    /**
     * Whether the TUI's launches run the development Control Panel. They do not run the development runtime whose
     * access token guards the development pages, so the Control Panel, with anonymous access, runs only when turned
     * on: by {@code PYRONAUT_CONTROL_PANEL_ENABLED}, or else by {@code enabled = true} under
     * {@code [tool.pyronaut.control-panel]}. A configuration that cannot be read leaves it off.
     */
    static ControlPanelSettings controlPanelSettings(Path project,
                                                     PyprojectModelReader modelReader,
                                                     Consumer<String> logger) {
        return controlPanelSettings(project, modelReader, logger, System.getenv(CONTROL_PANEL_ENABLED_ENV));
    }

    /**
     * Whether the TUI's launches run the development Control Panel, with {@code environment} as the value of
     * {@code PYRONAUT_CONTROL_PANEL_ENABLED}.
     */
    static ControlPanelSettings controlPanelSettings(Path project,
                                                     PyprojectModelReader modelReader,
                                                     Consumer<String> logger,
                                                     String environment) {
        Boolean enabled = environment == null || environment.isBlank() ? null : Boolean.valueOf(environment.strip());
        String path = DEFAULT_CONTROL_PANEL_PATH;
        if (project != null && Files.isRegularFile(project.resolve("pyproject.toml"))) {
            try {
                PyprojectModel model = modelReader.readProjectDirectory(project);
                PyprojectModel.ControlPanel panel = model.pyronaut() == null ? null : model.pyronaut().controlPanel();
                if (panel != null) {
                    enabled = enabled == null ? panel.enabled() : enabled;
                    path = panel.path();
                }
            } catch (Exception e) {
                logger.accept("[control-panel] failed reading configuration: " + e.getMessage());
                return ControlPanelSettings.disabled();
            }
        }
        return Boolean.TRUE.equals(enabled) ? new ControlPanelSettings(true, path) : ControlPanelSettings.disabled();
    }

    static String resolveJavaExecutable(String configuredJavaHome) {
        return resolveJavaExecutable(configuredJavaHome, isWindows());
    }

    static String resolveJavaExecutable(String configuredJavaHome, boolean windows) {
        String exeName = windows ? "java.exe" : "java";
        String candidateHome = configuredJavaHome != null && !configuredJavaHome.isBlank()
            ? configuredJavaHome
            : System.getenv("JAVA_HOME");
        if (candidateHome == null || candidateHome.isBlank()) {
            candidateHome = System.getProperty("java.home");
        }
        if (candidateHome != null && !candidateHome.isBlank()) {
            Path javaBin = Path.of(candidateHome).resolve("bin").resolve(exeName);
            // a java the JVM may not run, as one without the permission to execute it, is passed over for the one on PATH
            if (Files.isRegularFile(javaBin) && Files.isExecutable(javaBin)) {
                return javaBin.toAbsolutePath().normalize().toString();
            }
        }
        return exeName;
    }

    private static List<String> buildNativeDevCommand(Path project,
                                                       String commandName,
                                                       List<String> arguments,
                                                       Optional<TuiTestResourcesMonitor.Connection> connection,
                                                       Path nativeDevExecutable) {
        if (nativeDevExecutable == null) {
            throw new IllegalStateException("Missing pyronaut-dev native executable for " + commandName);
        }
        List<String> command = new ArrayList<>();
        command.add(nativeDevExecutable.toString());
        if ("run".equals(commandName) || "test".equals(commandName)) {
            command.add("-Djava.class.path=" + String.join(File.pathSeparator,
                nativeApplicationClasspathEntries(project, commandName, nativeDevExecutable)));
            // the Test Resources client serves the server a test session owns; run never loads it
            String testResourcesClientClasspath = "test".equals(commandName) ? nativeTestResourcesClientClasspath(project) : "";
            if (!testResourcesClientClasspath.isBlank()) {
                command.add("-Dpyronaut.dev.test.resources.client.classpath=" + testResourcesClientClasspath);
            }
            connection.ifPresent(value -> value.appendJvmArgs(command));
        }
        command.add(commandName);
        command.addAll(arguments);
        return command;
    }

    private static List<String> buildJavaDelegateCommand(String javaHome,
                                                        String mainClass,
                                                        List<String> classpathEntries,
                                                        List<String> arguments,
                                                        List<String> extraJvmArgs,
                                                        Optional<TuiTestResourcesMonitor.Connection> connection) {
        List<String> command = new ArrayList<>();
        command.add(resolveJavaExecutable(javaHome));
        command.addAll(DELEGATE_JVM_FLAGS);
        command.addAll(extraJvmArgs);
        connection.ifPresent(value -> value.appendJvmArgs(command));
        command.add("-cp");
        command.add(String.join(File.pathSeparator, classpathEntries));
        command.add(mainClass);
        command.addAll(arguments);
        return command;
    }

    private static void addDevelopmentControlPanelJvmArgs(Path project,
                                                          PyprojectModelReader modelReader,
                                                          Consumer<String> logger,
                                                          List<String> jvmArgs) {
        ControlPanelSettings settings = controlPanelSettings(project, modelReader, logger);
        if (!settings.enabled()) {
            return;
        }
        jvmArgs.add("-D" + CONTROL_PANEL_ENABLED_PROPERTY + "=true");
        jvmArgs.add("-D" + CONTROL_PANEL_PATH_PROPERTY + "=" + settings.path());
        jvmArgs.add("-D" + CONTROL_PANEL_SECURITY_ACCESS_PROPERTY + "=ANONYMOUS");
        jvmArgs.add("-D" + MICRONAUT_ENVIRONMENTS_PROPERTY + "=" + developmentEnvironments());
    }

    private static String developmentEnvironments() {
        String configured = TuiJsonCodec.firstNonBlank(
            System.getProperty(MICRONAUT_ENVIRONMENTS_PROPERTY),
            System.getenv(MICRONAUT_ENVIRONMENTS_ENV)
        );
        LinkedHashSet<String> environments = new LinkedHashSet<>();
        if (configured != null && !configured.isBlank()) {
            for (String environment : configured.split(",")) {
                String trimmed = environment.trim();
                if (!trimmed.isEmpty()) {
                    environments.add(trimmed);
                }
            }
        }
        environments.add(DEVELOPMENT_ENVIRONMENT);
        return String.join(",", environments);
    }

    private static int findAvailablePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static List<String> readRuntimeClasspathEntries(Path project, Path executable) throws IOException {
        LinkedHashSet<String> entries = new LinkedHashSet<>();
        entries.addAll(readManifestEntries(resolveRunRuntimeManifest(project), RUNTIME_SCOPE));
        Path classesDir = project.resolve(CLASSES_DIR).toAbsolutePath().normalize();
        if (!Files.isDirectory(classesDir)) {
            throw new IllegalStateException("Missing processed classes directory: " + classesDir + ". Run pyronaut process first.");
        }
        entries.add(classesDir.toString());
        addExecutableLibEntries(executable, entries);
        return List.copyOf(entries);
    }

    private static List<String> nativeApplicationClasspathEntries(Path project,
                                                                 String commandName,
                                                                 Path nativeDevExecutable) {
        try {
            LinkedHashSet<String> entries = new LinkedHashSet<>();
            if ("run".equals(commandName)) {
                entries.addAll(readManifestEntries(resolveRunRuntimeManifest(project), RUNTIME_SCOPE));
                Path classesDir = project.resolve(CLASSES_DIR).toAbsolutePath().normalize();
                if (!Files.isDirectory(classesDir)) {
                    throw new IllegalStateException("Missing processed classes directory: " + classesDir + ". Run pyronaut process first.");
                }
                entries.add(classesDir.toString());
            } else if ("test".equals(commandName)) {
                entries.addAll(readManifestEntries(project.resolve(TEST_DEPENDENCIES), "test"));
                Path runtimeManifest = project.resolve(RUNTIME_DEPENDENCIES);
                if (Files.exists(runtimeManifest)) {
                    entries.addAll(readManifestEntries(runtimeManifest, RUNTIME_SCOPE));
                }
                Path buildManifest = project.resolve(BUILD_DEPENDENCIES);
                if (Files.exists(buildManifest)) {
                    entries.addAll(readManifestEntries(buildManifest, "build"));
                }
                Path testClassesDir = project.resolve(TEST_CLASSES_DIR).toAbsolutePath().normalize();
                Path classesDir = project.resolve(CLASSES_DIR).toAbsolutePath().normalize();
                if (Files.isDirectory(testClassesDir)) {
                    entries.add(testClassesDir.toString());
                } else if (Files.isDirectory(classesDir)) {
                    entries.add(classesDir.toString());
                } else {
                    throw new IllegalStateException("Missing processed classes directory: " + classesDir + ". Run pyronaut process first.");
                }
            }
            return filterNativeLauncherProvidedEntries(entries, nativeDevExecutable);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to build native " + commandName + " classpath: " + e.getMessage(), e);
        }
    }

    private static String nativeTestResourcesClientClasspath(Path project) {
        try {
            LinkedHashSet<String> entries = new LinkedHashSet<>();
            for (String manifestName : List.of(DEVELOPMENT_RUNTIME_DEPENDENCIES, TEST_DEPENDENCIES, RUNTIME_DEPENDENCIES)) {
                Path manifest = project.resolve(manifestName);
                if (Files.exists(manifest)) {
                    String scope = manifestName.replace("__pyronaut__/resolved-", "");
                    readManifestEntries(manifest, scope).stream()
                        .filter(TuiCommandBuilder::isNativeTestResourcesClientArtifact)
                        .forEach(entries::add);
                }
            }
            return String.join(File.pathSeparator, entries);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to build native test resources client classpath: " + e.getMessage(), e);
        }
    }

    private static List<String> filterNativeLauncherProvidedEntries(Set<String> entries,
                                                                    Path nativeDevExecutable) throws IOException {
        Set<String> manifestNames = nativeLauncherProvidedManifestJarNames(nativeDevExecutable);
        Set<String> launcherNames;
        Set<String> launcherArtifactIds;
        if (manifestNames.isEmpty()) {
            launcherNames = nativeLauncherProvidedLibJarNames(nativeDevExecutable);
            launcherArtifactIds = versionedJarArtifactIds(launcherNames);
        } else {
            launcherNames = manifestNames;
            launcherArtifactIds = Set.of();
        }
        return entries.stream()
            .filter(entry -> !isNativeLauncherProvidedArtifact(entry, launcherNames, launcherArtifactIds))
            .toList();
    }

    private static Set<String> nativeLauncherProvidedManifestJarNames(Path nativeDevExecutable) throws IOException {
        if (nativeDevExecutable == null) {
            return Set.of();
        }
        Path executable = nativeDevExecutable.toAbsolutePath().normalize();
        Path parent = executable.getParent();
        if (parent == null) {
            return Set.of();
        }
        Path manifest = parent.resolve("native-provided-classpath.txt");
        if (!Files.isRegularFile(manifest)) {
            for (Path ancestor = parent; ancestor != null; ancestor = ancestor.getParent()) {
                Path candidate = ancestor.resolve("generated/native-classpaths/native-provided-classpath.txt");
                if (Files.isRegularFile(candidate)) {
                    manifest = candidate;
                    break;
                }
            }
        }
        if (!Files.isRegularFile(manifest)) {
            return Set.of();
        }
        try (Stream<String> lines = Files.lines(manifest, StandardCharsets.UTF_8)) {
            return lines
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .collect(Collectors.toSet());
        }
    }

    private static Set<String> nativeLauncherProvidedLibJarNames(Path nativeDevExecutable) throws IOException {
        if (nativeDevExecutable == null) {
            return Set.of();
        }
        Path executable = nativeDevExecutable.toAbsolutePath().normalize();
        Path parent = executable.getParent();
        if (parent == null || parent.getParent() == null) {
            return Set.of();
        }
        Path grandParent = parent.getParent();
        List<Path> candidates = grandParent.getParent() == null
            ? List.of(grandParent.resolve("lib"))
            : List.of(grandParent.resolve("lib"), grandParent.getParent().resolve("lib"));
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                try (Stream<Path> stream = Files.list(candidate)) {
                    return stream
                        .filter(path -> path.getFileName().toString().endsWith(".jar"))
                        .map(path -> path.getFileName().toString())
                        .collect(Collectors.toSet());
                }
            }
        }
        return Set.of();
    }

    private static Set<String> versionedJarArtifactIds(Set<String> fileNames) {
        return fileNames.stream()
            .map(TuiCommandBuilder::versionedJarArtifactId)
            .flatMap(Optional::stream)
            .collect(Collectors.toSet());
    }

    private static boolean isNativeLauncherProvidedArtifact(String entry,
                                                            Set<String> launcherNames,
                                                            Set<String> launcherArtifactIds) {
        String fileName = Path.of(entry).getFileName().toString();
        if (isNativeTestResourcesClientArtifact(fileName) || launcherNames.contains(fileName)) {
            return true;
        }
        return versionedJarArtifactId(fileName).map(launcherArtifactIds::contains).orElse(false);
    }

    private static Optional<String> versionedJarArtifactId(String fileName) {
        if (!fileName.endsWith(".jar")) {
            return Optional.empty();
        }
        String baseName = fileName.substring(0, fileName.length() - ".jar".length());
        for (int i = 0; i < baseName.length() - 1; i++) {
            if (baseName.charAt(i) == '-' && Character.isDigit(baseName.charAt(i + 1))) {
                return Optional.of(baseName.substring(0, i));
            }
        }
        return Optional.empty();
    }

    private static boolean isNativeTestResourcesClientArtifact(String entry) {
        String fileName = Path.of(entry).getFileName().toString();
        return fileName.startsWith("micronaut-test-resources-client-")
            || fileName.startsWith("micronaut-test-resources-core-")
            || fileName.startsWith("micronaut-test-resources-codec-");
    }

    private static List<String> readTestClasspathEntries(Path project, Path executable) throws IOException {
        LinkedHashSet<String> entries = new LinkedHashSet<>();
        entries.addAll(readManifestEntries(project.resolve(TEST_DEPENDENCIES), "test"));
        Path runtimeManifest = project.resolve(RUNTIME_DEPENDENCIES);
        if (Files.exists(runtimeManifest)) {
            entries.addAll(readManifestEntries(runtimeManifest, RUNTIME_SCOPE));
        }
        Path buildManifest = project.resolve(BUILD_DEPENDENCIES);
        if (Files.exists(buildManifest)) {
            entries.addAll(readManifestEntries(buildManifest, "build"));
        }
        Path testClassesDir = project.resolve(TEST_CLASSES_DIR).toAbsolutePath().normalize();
        Path classesDir = project.resolve(CLASSES_DIR).toAbsolutePath().normalize();
        if (Files.isDirectory(testClassesDir)) {
            entries.add(testClassesDir.toString());
        } else if (Files.isDirectory(classesDir)) {
            entries.add(classesDir.toString());
        } else {
            throw new IllegalStateException("Missing processed classes directory: " + classesDir + ". Run pyronaut process first.");
        }
        addExecutableLibEntries(executable, entries);
        return List.copyOf(entries);
    }

    private static List<String> readManifestEntries(Path manifestPath, String scope) throws IOException {
        if (!Files.exists(manifestPath)) {
            throw new IllegalStateException("Missing " + scope + " scope cache: " + manifestPath + ". Run pyronaut install first.");
        }
        List<String> entries = new ArrayList<>();
        for (String line : Files.readAllLines(manifestPath, StandardCharsets.UTF_8)) {
            String value = line == null ? "" : line.trim();
            if (!value.isEmpty()) {
                entries.add(Path.of(value).toAbsolutePath().normalize().toString());
            }
        }
        return entries;
    }

    private static Path resolveRunRuntimeManifest(Path project) {
        Path developmentManifest = project.resolve(DEVELOPMENT_RUNTIME_DEPENDENCIES);
        return Files.exists(developmentManifest) ? developmentManifest : project.resolve(RUNTIME_DEPENDENCIES);
    }

    private static void addExecutableLibEntries(Path executable, LinkedHashSet<String> entries) throws IOException {
        Path normalized = executable.toAbsolutePath().normalize();
        Path toolDir = normalized.getParent().getParent();
        Path classpathManifest = toolDir.resolve("bin").resolve("pyronaut-classpath.txt");
        Path sharedLibDir = toolDir.getParent().resolve("shared").resolve("lib");
        if (Files.isRegularFile(classpathManifest) && Files.isDirectory(sharedLibDir)) {
            int resolvedBefore = entries.size();
            for (String line : Files.readAllLines(classpathManifest, StandardCharsets.UTF_8)) {
                String name = line.trim();
                if (!name.isEmpty()) {
                    Path jar = sharedLibDir.resolve(name);
                    if (Files.isRegularFile(jar)) {
                        entries.add(jar.toAbsolutePath().normalize().toString());
                    }
                }
            }
            if (entries.size() > resolvedBefore) {
                return;
            }
        }
        Path libDir = toolDir.resolve("lib");
        if (Files.isDirectory(libDir)) {
            try (Stream<Path> stream = Files.list(libDir)) {
                stream
                    .filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .map(path -> path.toAbsolutePath().normalize().toString())
                    .forEach(entries::add);
            }
            return;
        }
        throw new IllegalStateException("Missing delegate library directory: " + libDir
            + " (or shared wheel library directory: " + sharedLibDir + ")");
    }

    private static boolean isJavaLauncherDistribution(Path executable) {
        Path normalized = executable.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent == null || !"bin".equals(parent.getFileName().toString())) {
            return false;
        }
        Path grandParent = parent.getParent();
        return grandParent != null && Files.isDirectory(grandParent.resolve("lib"));
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    record ManagedCommand(List<String> command, String managementServerUri) {
    }

    record ControlPanelSettings(boolean enabled, String path) {
        static ControlPanelSettings disabled() {
            return new ControlPanelSettings(false, DEFAULT_CONTROL_PANEL_PATH);
        }
    }
}
