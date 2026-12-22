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
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * {@code micronaut add}: adds a feature of Micronaut Launch to a project that Launch created. A feature is what
 * Launch says it is, its artifacts, its configuration and its files, and nothing is said of it here.
 *
 * <p>Launch has no project to add to: it writes projects. So it is asked for two, one with the features the project
 * was created with and one with the new feature as well, and what the second has that the first has not is added to
 * the project: the artifacts and the npm packages to its {@code package.json}, the keys to its configuration, the
 * lines to a file that only grew, and the files that are new. Nothing a developer wrote is taken away or changed: a
 * key or a file that is there already stays as it is, and what could not be added is said.</p>
 *
 * <p>The features a project was created with are those its {@code micronaut-cli.yml} lists, the file Launch writes
 * for its own command to read.</p>
 */
final class AddCommand {

    static final String FEATURES_FILE = "micronaut-cli.yml";

    /**
     * What is added to a project that was created with no tests, in place of a feature: what Launch writes for the
     * tests of a project with the same features.
     */
    static final String TESTS = "tests";

    private static final String PREFIX = "micronaut: ";
    private static final String BEFORE = "before";
    private static final String AFTER = "after";
    private static final String LAUNCH_LOG = "launch.log";

    private static final String USAGE = """
        Usage: micronaut add <feature>[,<feature>...] [--dry-run]

          Adds features of Micronaut Launch to the project: their artifacts and npm packages to
          package.json, their configuration to the configuration of the application, and their files.
          What the project has already is left as it is. `micronaut create --list-features` lists
          the features there are.

          `micronaut add tests` gives a project that was created with --minimal its tests: the
          scripts, Vitest, and what its features need for testing.

          --dry-run             Says what would be added, and changes nothing
          --project-dir <dir>   The project, the working directory by default
        """;
    // to the end of its line and not past it: the line break stays where the list is written again
    private static final Pattern FEATURES = Pattern.compile("(?m)^features:\\s*\\[([^\\]]*)][ \\t]*$");

    private AddCommand() {
    }

    /**
     * @param args what follows {@code add} on the command line
     * @return the exit status
     */
    static int run(List<String> args) throws IOException, InterruptedException {
        Arguments arguments;
        try {
            arguments = Arguments.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.print(USAGE);
            return 2;
        }
        if (arguments.help()) {
            System.out.print(USAGE);
            return 0;
        }
        Path root = arguments.directory().toAbsolutePath().normalize();
        Project project;
        List<String> current;
        try {
            project = Project.load(root);
            current = listedFeatures(root);
        } catch (IllegalArgumentException e) {
            System.err.println(PREFIX + e.getMessage());
            return 8;
        }
        List<String> features = new ArrayList<>(arguments.features());
        if (features.remove(TESTS)) {
            return addTests(root, project, current, features, arguments.dryRun());
        }
        List<String> added = features.stream().filter(feature -> !current.contains(feature)).distinct().toList();
        features.stream().filter(current::contains).forEach(feature -> System.out.println("the project has " + feature + " already"));
        if (added.isEmpty()) {
            return 0;
        }
        String invalid = features.stream().filter(feature -> !isFeatureName(feature)).findFirst().orElse(null);
        if (invalid != null) {
            System.err.println(PREFIX + "invalid feature name: " + invalid);
            return 2;
        }
        String launch = System.getenv(CreateCommand.LAUNCH);
        if (launch == null || launch.isBlank()) {
            return noLaunch();
        }
        return add(launch, Path.of(""), root, safeProjectLaunchName(project.name()), current, added, arguments.dryRun());
    }

    // `micronaut add tests`: what Launch writes for the tests of a project with the same features
    private static int addTests(Path root, Project project, List<String> current, List<String> features, boolean dryRun) throws IOException, InterruptedException {
        if (!features.isEmpty()) {
            System.err.println(PREFIX + "`" + TESTS + "` is added by itself, and the features after it: " + String.join(", ", features));
            return 2;
        }
        if (!current.contains(CreateCommand.MINIMAL)) {
            System.out.println("the project has its tests already: only one that was created with --minimal has none");
            return 0;
        }
        String launch = System.getenv(CreateCommand.LAUNCH);
        boolean withoutLaunch = launch == null || launch.isBlank();
        // a project the command created with --minimal by itself is given the tests the command writes by itself
        if (withoutLaunch && !current.equals(List.of(CreateCommand.MINIMAL))) {
            return noLaunch();
        }
        return addTests(withoutLaunch ? null : launch, Path.of(""), root, safeProjectLaunchName(project.name()), current, dryRun);
    }

    private static int noLaunch() {
        System.err.println(PREFIX + "a feature is what Micronaut Launch says it is, and no release of Launch writes a project in TypeScript yet. "
            + "Name the mn command of a build that does with " + CreateCommand.LAUNCH + ".");
        return 8;
    }

    // The features the project lists in its micronaut-cli.yml
    private static List<String> listedFeatures(Path root) throws IOException {
        Path listed = root.resolve(FEATURES_FILE);
        if (!Files.isRegularFile(listed)) {
            throw new IllegalArgumentException(root + " has no " + FEATURES_FILE + ", which lists the features Micronaut Launch created a project with: a feature is added to such a project");
        }
        List<String> current = features(Files.readString(listed, StandardCharsets.UTF_8));
        if (current == null) {
            throw new IllegalArgumentException(listed + " lists no features");
        }
        return current;
    }

    private static boolean isFeatureName(String feature) {
        return feature.matches("[A-Za-z0-9][A-Za-z0-9._-]*") && !feature.contains("..");
    }

    // Has Launch write the project without the features and with them, and adds to the project what the second has.
    // Launch runs in a directory of its own, so a path to it relative to the directory the command was run in is
    // resolved first, as create resolves it
    static int add(String named, Path workingDirectory, Path root, String name, List<String> current, List<String> added, boolean dryRun)
        throws IOException, InterruptedException {
        String launch = CreateCommand.launchPath(named, workingDirectory);
        List<String> wanted = new ArrayList<>(current);
        wanted.addAll(added);
        return add(root, name, added, dryRun, file -> true, work -> launchBoth(launch, work, name, current, wanted, added));
    }

    /**
     * Gives a project that was created with no tests what Launch writes for the tests of a project with the same
     * features, or where Launch is not named and the project was created with nothing but --minimal, the tests the
     * command writes by itself.
     *
     * @param launchCommand    the mn command of Launch, or null for none
     * @param workingDirectory the directory the command was run in, which a relative path to Launch is resolved against
     * @param root             the project
     * @param name             the name Launch writes the project by
     * @param current          the features the project lists
     * @param dryRun           whether nothing is to be written
     * @return the exit status
     */
    static int addTests(String launchCommand, Path workingDirectory, Path root, String name, List<String> current, boolean dryRun)
        throws IOException, InterruptedException {
        String launch = launchCommand == null ? null : CreateCommand.launchPath(launchCommand, workingDirectory);
        // the project Launch writes with the same features and its tests is the one that is not minimal
        List<String> wanted = new ArrayList<>(current);
        wanted.remove(CreateCommand.MINIMAL);
        List<String> named = List.of(TESTS);
        // of a project that is not minimal the tests are what package.json says of them: its other sources are an
        // example the project did not ask for, and the configuration of an editor is written by `micronaut sync`
        Predicate<String> taken = file -> file.equals(Project.FILE_NAME) || file.equals(FEATURES_FILE);
        if (launch == null) {
            return add(root, name, named, dryRun, taken, work -> offlineStarters(work, name));
        }
        return add(root, name, named, dryRun, taken, work -> launchBoth(launch, work, name, current, wanted, named));
    }

    // Writes the two projects into a directory of their own, and adds to the project what the second has
    private static int add(Path root, String name, List<String> named, boolean dryRun, Predicate<String> taken, Writer writer) throws IOException, InterruptedException {
        Path work = privateTempDirectory("micronaut-add");
        boolean preserveConflictWork = false;
        try {
            int status = writer.write(work);
            if (status != 0) {
                return status;
            }
            Path written = work.resolve(AFTER).resolve(name);
            Result result = merge(root, work.resolve(BEFORE).resolve(name), written, dryRun, taken);
            String tense = dryRun ? "would be " : "";
            result.done().forEach(line -> System.out.println(line.replace("{}", tense)));
            result.left().forEach(line -> System.out.println("not added: " + line));
            if (!result.left().isEmpty() && !dryRun) {
                preserveConflictWork = true;
                System.out.println("What Launch writes with " + String.join(", ", named) + " is in " + written);
            }
            if (!dryRun && !result.done().isEmpty()) {
                System.out.println();
                System.out.println("Next:");
                System.out.println("  npm install");
            }
            return result.left().isEmpty() ? 0 : 1;
        } finally {
            if (!preserveConflictWork) {
                deleteRecursively(work);
            }
        }
    }

    // Has Launch write the project with the features it has, and then with the ones added as well
    private static int launchBoth(String launch, Path work, String name, List<String> current, List<String> wanted, List<String> added)
        throws IOException, InterruptedException {
        int status = launch(launch, work.resolve(BEFORE), name, current, List.of());
        return status == 0 ? launch(launch, work.resolve(AFTER), name, wanted, added) : status;
    }

    // The project the command writes by itself with --minimal, and without it
    private static int offlineStarters(Path work, String name) throws IOException {
        CreateCommand.createOfflineStarter(work.resolve(BEFORE).resolve(name), CreateCommand.Request.parse(List.of(name, "--minimal")));
        CreateCommand.createOfflineStarter(work.resolve(AFTER).resolve(name), CreateCommand.Request.parse(List.of(name)));
        return 0;
    }

    private static String safeProjectLaunchName(String rawName) {
        String plain = rawName.substring(rawName.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]+", "-");
        if (plain.isBlank() || plain.contains("..") || !plain.matches("[A-Za-z0-9].*")) {
            return "app";
        }
        return plain;
    }

    private static int launch(String launch, Path directory, String name, List<String> features, List<String> added) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        List<String> arguments = new ArrayList<>(List.of(name));
        arguments.addAll(CreateCommand.TYPESCRIPT);
        if (!features.isEmpty()) {
            arguments.add("--features");
            arguments.add(String.join(",", features));
        }
        List<String> command = CreateCommand.launchCommand(launch, arguments, CreateCommand.isWindows());
        Path output = directory.resolve(LAUNCH_LOG);
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        // a Launch that stalls is ended, and one that is interrupted is gone before its directory is removed
        if (!CreateCommand.awaitExit(process, CreateCommand.LAUNCH_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            System.err.print(Files.readString(output));
            System.err.println(PREFIX + "Micronaut Launch timed out after " + CreateCommand.LAUNCH_TIMEOUT_MINUTES + " minutes");
            return 1;
        }
        int status = process.exitValue();
        if (status != 0 || !Files.isRegularFile(directory.resolve(name).resolve(Project.FILE_NAME))) {
            System.err.print(Files.readString(output));
            System.err.println(PREFIX + (added.isEmpty() ? "Micronaut Launch wrote no project with the features the project lists in " + FEATURES_FILE + ": " + String.join(", ", features)
                : "Micronaut Launch wrote no project with " + String.join(", ", added) + " added"));
            return status == 0 ? 1 : status;
        }
        return 0;
    }

    /**
     * @param cli the text of a {@code micronaut-cli.yml}
     * @return the features it lists, or null if it lists none
     */
    static List<String> features(String cli) {
        Matcher listed = FEATURES.matcher(cli);
        if (!listed.find()) {
            return null;
        }
        return Arrays.stream(listed.group(1).split(",")).map(String::strip).filter(feature -> !feature.isEmpty()).toList();
    }

    /**
     * Adds to a project what one project of Launch has and another has not.
     *
     * @param project the project
     * @param before  what Launch writes with the features the project has
     * @param after   what Launch writes with the new features as well
     * @param dryRun  whether nothing is to be written
     * @return what was added, and what could not be
     */
    static Result merge(Path project, Path before, Path after, boolean dryRun) throws IOException {
        return merge(project, before, after, dryRun, file -> true);
    }

    /**
     * Adds to a project what one project of Launch has and another has not, of some of its files.
     *
     * @param project the project
     * @param before  what Launch writes with the features the project has
     * @param after   what Launch writes with the new features as well
     * @param dryRun  whether nothing is to be written
     * @param taken   which files are added to, each by its path in the project with forward slashes
     * @return what was added, and what could not be
     */
    static Result merge(Path project, Path before, Path after, boolean dryRun, Predicate<String> taken) throws IOException {
        List<Path> files;
        try (Stream<Path> walked = Files.walk(after)) {
            // a link is not followed: what is written is what Launch wrote, in the project
            files = walked.filter(file -> Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)).map(after::relativize)
                .sorted(Comparator.comparing(Path::toString)).toList();
        }
        FileMerge merge = new FileMerge(project, before, after, taken);
        for (Path file : files) {
            merge.add(file);
        }
        return merge.finish(dryRun);
    }

    /**
     * @param project the project
     * @param target  a file of it that is to be written
     * @return whether the file and every directory on its way are in the project and none is a link, so that what is
     *     written stays in the project
     */
    static boolean writableInProject(Path project, Path target) {
        Path root = project.toAbsolutePath().normalize();
        Path file = target.toAbsolutePath().normalize();
        if (!file.startsWith(root) || file.equals(root)) {
            return false;
        }
        for (Path path = file; !path.equals(root); path = path.getParent()) {
            if (Files.isSymbolicLink(path)) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeLineEndings(String text) {
        return text.replace("\r\n", "\n");
    }

    private static boolean isUtf8Text(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return false;
            }
        }
        try {
            var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            decoder.decode(java.nio.ByteBuffer.wrap(bytes));
            return true;
        } catch (java.nio.charset.CharacterCodingException _) {
            return false;
        }
    }

    private static boolean isSorted(List<Object> elements) {
        if (elements.isEmpty()) {
            return false;
        }
        for (int i = 1; i < elements.size(); i++) {
            if (String.valueOf(elements.get(i - 1)).compareTo(String.valueOf(elements.get(i))) > 0) {
                return false;
            }
        }
        return elements.stream().allMatch(String.class::isInstance);
    }

    private static Map<String, Object> copy(Map<?, ?> object) {
        Map<String, Object> copy = new LinkedHashMap<>();
        object.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    private static void deleteRecursively(Path directory) throws IOException {
        try (Stream<Path> walked = Files.walk(directory)) {
            for (Path path : walked.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    // A directory of the temporary directory that only the user can read and write. Where files have no POSIX
    // permissions, as on Windows, the temporary directory is the user's own.
    static Path privateTempDirectory(String prefix) throws IOException {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return Files.createTempDirectory(prefix, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        return Files.createTempDirectory(prefix); // NOSONAR the temporary directory of a Windows user is the user's
    }

    // Writes the project of Launch before the features and the one after them into a directory
    @FunctionalInterface
    private interface Writer {
        int write(Path work) throws IOException, InterruptedException;
    }

    /**
     * What a merge did.
     *
     * @param done what was added, a line each, with {@code {}} where "would be " goes if nothing was written
     * @param left what could not be added
     */
    record Result(List<String> done, List<String> left) {
    }

    /**
     * What is asked for on the command line.
     *
     * @param features  the features to add
     * @param dryRun    whether nothing is to be written
     * @param directory the directory of the project
     * @param help      whether the usage is asked for
     */
    private record Arguments(List<String> features, boolean dryRun, Path directory, boolean help) {

        // throws IllegalArgumentException for an argument that is not known, and where no feature is named
        static Arguments parse(List<String> args) {
            List<String> features = new ArrayList<>();
            boolean dryRun = false;
            Path directory = Path.of("");
            for (int i = 0; i < args.size(); i++) {
                String argument = args.get(i);
                if (argument.equals("-h") || argument.equals("--help")) {
                    return new Arguments(List.of(), false, directory, true);
                } else if (argument.equals("--dry-run")) {
                    dryRun = true;
                } else if (argument.equals("--project-dir") && i + 1 < args.size()) {
                    directory = Path.of(args.get(++i));
                } else if (argument.startsWith("-")) {
                    throw new IllegalArgumentException("Unknown argument: " + argument);
                } else {
                    Arrays.stream(argument.split(",")).map(String::strip).filter(feature -> !feature.isEmpty()).forEach(features::add);
                }
            }
            if (features.isEmpty()) {
                throw new IllegalArgumentException("No feature to add");
            }
            return new Arguments(features, dryRun, directory, false);
        }
    }

    /**
     * The files of one project of Launch added to a project, a file at a time, and written once every file is.
     */
    private static final class FileMerge {

        private static final String BROUGHT_UP = ": {}brought up to what Launch writes";
        private static final String CHANGED = " differs from what Launch wrote, and what Launch writes for it changed";

        private final Path project;
        private final Path before;
        private final Path after;
        private final Predicate<String> taken;
        private final List<String> done = new ArrayList<>();
        private final List<String> left = new ArrayList<>();
        private final Map<Path, byte[]> stagedWrites = new LinkedHashMap<>();

        FileMerge(Path project, Path before, Path after, Predicate<String> taken) {
            this.project = project;
            this.before = before;
            this.after = after;
            this.taken = taken;
        }

        // Stages what the project is to have of a file of the second project of Launch, by its path in it
        void add(Path file) throws IOException {
            String name = file.toString().replace('\\', '/');
            if (name.equals(LAUNCH_LOG) || !taken.test(name)) {
                return;
            }
            Path target = project.resolve(file);
            if (!writableInProject(project, target)) {
                left.add(name + " is not a file of the project that can be written: a link is on its path");
                return;
            }
            byte[] wantedBytes = Files.readAllBytes(after.resolve(file));
            byte[] wasBytes = Files.isRegularFile(before.resolve(file), LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(before.resolve(file)) : null;
            byte[] hasBytes = Files.isRegularFile(target) ? Files.readAllBytes(target) : null;
            if (Arrays.equals(wantedBytes, wasBytes) || Arrays.equals(wantedBytes, hasBytes)) {
                return;
            }
            if (wasBytes == null) {
                created(name, target, wantedBytes, hasBytes);
                return;
            }
            if (hasBytes == null) {
                // a file the project has done away with: what Launch adds to it is not missed
                return;
            }
            if (Arrays.equals(hasBytes, wasBytes)) {
                stagedWrites.put(target, wantedBytes);
                done.add(name + BROUGHT_UP);
            } else if (!isUtf8Text(wantedBytes) || !isUtf8Text(wasBytes) || !isUtf8Text(hasBytes)) {
                left.add(name + CHANGED);
            } else {
                addText(name, target, text(wantedBytes), text(wasBytes), text(hasBytes));
            }
        }

        // A file that is new: the project has one of its own where it has the file at all, as it differs
        private void created(String name, Path target, byte[] wanted, byte[] has) {
            if (has == null) {
                stagedWrites.put(target, wanted);
                done.add(name + ": {}created");
            } else {
                left.add(name + " is there already");
            }
        }

        // Stages a file of text that the project changed and Launch changed as well, as far as it can be added to
        private void addText(String name, Path target, String wanted, String was, String has) {
            if (wanted.equals(was) || wanted.equals(has)) {
                return;
            }
            String written = null;
            if (name.endsWith(".json")) {
                written = mergedJson(name, has, was, wanted);
            } else if (name.equals(FEATURES_FILE)) {
                written = listed(name, has, wanted);
            } else if (has.equals(was)) {
                written = wanted;
                done.add(name + BROUGHT_UP);
            } else if (wanted.startsWith(was)) {
                written = grown(name, has, wanted.substring(was.length()));
            } else {
                left.add(name + CHANGED);
            }
            if (written != null && !written.equals(has)) {
                stagedWrites.put(target, written.getBytes(StandardCharsets.UTF_8));
            }
        }

        // The list of features of a micronaut-cli.yml written as Launch writes it, or null if it stays as it is
        private String listed(String name, String has, String wanted) {
            Matcher listed = FEATURES.matcher(has);
            List<String> features = features(wanted);
            if (listed.find() && features != null && !features.equals(features(has))) {
                done.add(name + ": the features {}listed");
                return has.substring(0, listed.start()) + "features: [" + String.join(", ", features) + "]" + has.substring(listed.end());
            }
            return null;
        }

        // The file only grew: what it grew by is added, unless it was added before
        private String grown(String name, String has, String grown) {
            if (has.contains(grown.strip())) {
                return null;
            }
            done.add(name + ": {}added to");
            return (has.endsWith("\n") ? has : has + "\n") + grown;
        }

        // A file of JSON with what the second of two has and the first has not; null if the file is no JSON object
        private String mergedJson(String name, String has, String was, String wanted) {
            Object target;
            Object first;
            Object second;
            try {
                target = Json.parse(has);
                first = Json.parse(was);
                second = Json.parse(wanted);
            } catch (IllegalArgumentException _) {
                left.add(name + " is not JSON");
                return null;
            }
            if (!(target instanceof Map<?, ?> into) || !(first instanceof Map<?, ?> from) || !(second instanceof Map<?, ?> to)) {
                left.add(name + " is no JSON object");
                return null;
            }
            Map<String, Object> merged = copy(into);
            int doneBefore = done.size();
            new JsonMerge(name, done, left).merge(merged, from, to, "");
            return done.size() == doneBefore ? null : Json.write(merged);
        }

        // Writes what was staged, the list of features last and only if every file was added
        Result finish(boolean dryRun) throws IOException {
            // The list of features is written last, and only once every other file is: a project the features are not
            // all added to does not list them, and adding them again does what was left
            Path cliTarget = project.resolve(FEATURES_FILE);
            byte[] cliBytes = stagedWrites.remove(cliTarget);
            if (cliBytes != null && !left.isEmpty()) {
                done.removeIf(line -> line.startsWith(FEATURES_FILE + ":"));
            }
            if (!dryRun) {
                for (Map.Entry<Path, byte[]> entry : stagedWrites.entrySet()) {
                    write(entry.getKey(), entry.getValue());
                }
                if (cliBytes != null && left.isEmpty()) {
                    write(cliTarget, cliBytes);
                }
            }
            return new Result(List.copyOf(done), List.copyOf(left));
        }

        private static void write(Path target, byte[] bytes) throws IOException {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.write(target, bytes);
        }

        private static String text(byte[] bytes) {
            return normalizeLineEndings(new String(bytes, StandardCharsets.UTF_8));
        }
    }

    /**
     * Adds to an object of JSON what a second has and a first has not: a member that is new, an element of an array
     * that is new, and a value that changed where the object still has the value of the first.
     *
     * @param file the name of the file, which a line of the result starts with
     * @param done receives what was added
     * @param left receives what could not be
     */
    private record JsonMerge(String file, List<String> done, List<String> left) {

        void merge(Map<String, Object> into, Map<?, ?> first, Map<?, ?> after, String path) {
            for (Map.Entry<?, ?> member : after.entrySet()) {
                String key = String.valueOf(member.getKey());
                Object wanted = member.getValue();
                Object was = first.get(key);
                if (wanted != null && !wanted.equals(was)) {
                    member(into, key, wanted, was, path);
                }
            }
        }

        // Adds a member whose value changed, or that is new
        private void member(Map<String, Object> into, String key, Object wanted, Object was, String path) {
            Object has = into.get(key);
            if (has == null) {
                into.put(key, copyOf(wanted));
                done.add(file + ": " + path + key + " {}added");
            } else if (wanted instanceof Map<?, ?> wantedObject && has instanceof Map<?, ?> hasObject) {
                Map<String, Object> inner = copy(hasObject);
                merge(inner, was instanceof Map<?, ?> wasObject ? wasObject : Map.of(), wantedObject, path + key + ".");
                into.put(key, inner);
            } else if (wanted instanceof List<?> wantedArray && has instanceof List<?> hasArray) {
                into.put(key, elements(hasArray, was instanceof List<?> wasArray ? wasArray : List.of(), wantedArray, path + key));
            } else if (has.equals(was)) {
                into.put(key, wanted);
                done.add(file + ": " + path + key + " {}set to " + wanted);
            } else if (!has.equals(wanted)) {
                left.add(file + ": " + path + key + " is " + has + ", and Launch writes " + wanted);
            }
        }

        // The elements an array has, with those that are new, in order if the array was in order
        private List<Object> elements(List<?> has, List<?> was, List<?> wanted, String path) {
            List<Object> elements = new ArrayList<>(has);
            Set<Object> known = new LinkedHashSet<>(was);
            boolean sorted = isSorted(elements);
            for (Object element : wanted) {
                if (!known.contains(element) && !elements.contains(element)) {
                    elements.add(element);
                    done.add(file + ": " + element + " {}added to " + path);
                }
            }
            if (sorted) {
                elements.sort(Comparator.comparing(String::valueOf));
            }
            return elements;
        }

        private static Object copyOf(Object value) {
            if (value instanceof Map<?, ?> object) {
                return copy(object);
            }
            return value instanceof List<?> array ? new ArrayList<>(array) : value;
        }
    }
}
