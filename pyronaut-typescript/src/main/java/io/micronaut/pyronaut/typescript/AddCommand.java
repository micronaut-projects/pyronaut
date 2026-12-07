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
        List<String> features = new ArrayList<>();
        boolean dryRun = false;
        Path directory = Path.of("");
        for (int i = 0; i < args.size(); i++) {
            String argument = args.get(i);
            if (argument.equals("-h") || argument.equals("--help")) {
                System.out.print(USAGE);
                return 0;
            } else if (argument.equals("--dry-run")) {
                dryRun = true;
            } else if (argument.equals("--project-dir") && i + 1 < args.size()) {
                directory = Path.of(args.get(++i));
            } else if (argument.startsWith("-")) {
                System.err.println("Unknown argument: " + argument);
                System.err.print(USAGE);
                return 2;
            } else {
                Arrays.stream(argument.split(",")).map(String::strip).filter(feature -> !feature.isEmpty()).forEach(features::add);
            }
        }
        if (features.isEmpty()) {
            System.err.println("No feature to add");
            System.err.print(USAGE);
            return 2;
        }
        Path root = directory.toAbsolutePath().normalize();
        Project project;
        try {
            project = Project.load(root);
        } catch (IllegalArgumentException e) {
            System.err.println("micronaut: " + e.getMessage());
            return 8;
        }
        Path listed = root.resolve(FEATURES_FILE);
        if (!Files.isRegularFile(listed)) {
            System.err.println("micronaut: " + root + " has no " + FEATURES_FILE + ", which lists the features Micronaut Launch created a project with: a feature is added to such a project");
            return 8;
        }
        String cli = Files.readString(listed, StandardCharsets.UTF_8);
        List<String> current = features(cli);
        if (current == null) {
            System.err.println("micronaut: " + listed + " lists no features");
            return 8;
        }
        boolean tests = features.remove(TESTS);
        if (tests && !features.isEmpty()) {
            System.err.println("micronaut: `" + TESTS + "` is added by itself, and the features after it: " + String.join(", ", features));
            return 2;
        }
        if (tests && !current.contains(CreateCommand.MINIMAL)) {
            System.out.println("the project has its tests already: only one that was created with --minimal has none");
            return 0;
        }
        List<String> added = features.stream().filter(feature -> !current.contains(feature)).distinct().toList();
        features.stream().filter(current::contains).forEach(feature -> System.out.println("the project has " + feature + " already"));
        if (added.isEmpty() && !tests) {
            return 0;
        }
        for (String feature : features) {
            if (!feature.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || feature.contains("..")) {
                System.err.println("micronaut: invalid feature name: " + feature);
                return 2;
            }
        }
        String launch = System.getenv(CreateCommand.LAUNCH);
        // a project the command created with --minimal by itself is given the tests the command writes by itself
        boolean offline = (launch == null || launch.isBlank()) && tests && current.equals(List.of(CreateCommand.MINIMAL));
        if (!offline && (launch == null || launch.isBlank())) {
            System.err.println("micronaut: a feature is what Micronaut Launch says it is, and no release of Launch writes a project in TypeScript yet. "
                + "Name the mn command of a build that does with " + CreateCommand.LAUNCH + ".");
            return 8;
        }
        String name = safeProjectLaunchName(project.name());
        Path work = privateTempDirectory("micronaut-add");
        boolean preserveConflictWork = false;
        try {
            List<String> wanted = new ArrayList<>(current);
            wanted.addAll(added);
            List<String> named = added;
            if (tests) {
                // the project Launch writes with the same features and its tests is the one that is not minimal
                wanted.remove(CreateCommand.MINIMAL);
                named = List.of(TESTS);
            }
            int status;
            if (offline) {
                CreateCommand.createOfflineStarter(work.resolve("before").resolve(name), CreateCommand.Request.parse(List.of(name, "--minimal")));
                CreateCommand.createOfflineStarter(work.resolve("after").resolve(name), CreateCommand.Request.parse(List.of(name)));
                status = 0;
            } else {
                status = launch(launch, work.resolve("before"), name, current, List.of());
                if (status == 0) {
                    status = launch(launch, work.resolve("after"), name, wanted, named);
                }
            }
            if (status != 0) {
                return status;
            }
            // of a project that is not minimal the tests are what package.json says of them: its other sources are an
            // example the project did not ask for, and the configuration of an editor is written by `micronaut sync`
            Result result = merge(root, work.resolve("before").resolve(name), work.resolve("after").resolve(name), dryRun,
                tests ? file -> file.equals(Project.FILE_NAME) || file.equals(FEATURES_FILE) : file -> true);
            String tense = dryRun ? "would be " : "";
            result.done().forEach(line -> System.out.println(line.replace("{}", tense)));
            result.left().forEach(line -> System.out.println("not added: " + line));
            if (!result.left().isEmpty() && !dryRun) {
                preserveConflictWork = true;
                System.out.println("What Launch writes with " + String.join(", ", named) + " is in " + work.resolve("after").resolve(name));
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

    private static String safeProjectLaunchName(String rawName) {
        String plain = rawName.substring(rawName.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]+", "-");
        if (plain.isBlank() || plain.contains("..") || !plain.matches("[A-Za-z0-9].*")) {
            return "app";
        }
        return plain;
    }

    private static int launch(String launch, Path directory, String name, List<String> features, List<String> added) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        List<String> command = new ArrayList<>(List.of(launch, "create-app", name, "--lang", "typescript", "--build", "npm", "--test", "vitest"));
        if (!features.isEmpty()) {
            command.add("--features");
            command.add(String.join(",", features));
        }
        Path output = directory.resolve("launch.log");
        int status = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start().waitFor();
        if (status != 0 || !Files.isRegularFile(directory.resolve(name).resolve(Project.FILE_NAME))) {
            System.err.print(Files.readString(output));
            System.err.println(added.isEmpty() ? "micronaut: Micronaut Launch wrote no project with the features the project lists in " + FEATURES_FILE + ": " + String.join(", ", features)
                : "micronaut: Micronaut Launch wrote no project with " + String.join(", ", added) + " added");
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
        List<String> done = new ArrayList<>();
        List<String> left = new ArrayList<>();
        Map<Path, byte[]> stagedWrites = new LinkedHashMap<>();
        List<Path> files;
        try (Stream<Path> walked = Files.walk(after)) {
            // a link is not followed: what is written is what Launch wrote, in the project
            files = walked.filter(file -> Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)).map(after::relativize)
                .sorted(Comparator.comparing(Path::toString)).toList();
        }
        for (Path file : files) {
            String name = file.toString().replace('\\', '/');
            if (name.equals("launch.log") || !taken.test(name)) {
                continue;
            }
            Path target = project.resolve(file);
            if (!writableInProject(project, target)) {
                left.add(name + " is not a file of the project that can be written: a link is on its path");
                continue;
            }
            byte[] wantedBytes = Files.readAllBytes(after.resolve(file));
            byte[] wasBytes = Files.isRegularFile(before.resolve(file), LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(before.resolve(file)) : null;
            byte[] hasBytes = Files.isRegularFile(target) ? Files.readAllBytes(target) : null;

            if (Arrays.equals(wantedBytes, wasBytes) || Arrays.equals(wantedBytes, hasBytes)) {
                continue;
            }
            if (wasBytes == null) {
                if (hasBytes == null) {
                    stagedWrites.put(target, wantedBytes);
                    done.add(name + ": {}created");
                } else if (!Arrays.equals(hasBytes, wantedBytes)) {
                    left.add(name + " is there already");
                }
                continue;
            }
            if (hasBytes == null) {
                // a file the project has done away with: what Launch adds to it is not missed
                continue;
            }
            if (Arrays.equals(hasBytes, wasBytes)) {
                stagedWrites.put(target, wantedBytes);
                done.add(name + ": {}brought up to what Launch writes");
                continue;
            }
            if (!isUtf8Text(wantedBytes) || !isUtf8Text(wasBytes) || !isUtf8Text(hasBytes)) {
                left.add(name + " differs from what Launch wrote, and what Launch writes for it changed");
                continue;
            }
            String wanted = normalizeLineEndings(new String(wantedBytes, StandardCharsets.UTF_8));
            String was = normalizeLineEndings(new String(wasBytes, StandardCharsets.UTF_8));
            String has = normalizeLineEndings(new String(hasBytes, StandardCharsets.UTF_8));
            if (wanted.equals(was) || wanted.equals(has)) {
                continue;
            }
            String written = null;
            if (name.endsWith(".json")) {
                written = mergedJson(name, has, was, wanted, done, left);
            } else if (name.equals(FEATURES_FILE)) {
                Matcher listed = FEATURES.matcher(has);
                List<String> features = features(wanted);
                if (listed.find() && features != null && !features.equals(features(has))) {
                    written = has.substring(0, listed.start()) + "features: [" + String.join(", ", features) + "]" + has.substring(listed.end());
                    done.add(name + ": the features {}listed");
                }
            } else if (has.equals(was)) {
                written = wanted;
                done.add(name + ": {}brought up to what Launch writes");
            } else if (wanted.startsWith(was)) {
                // the file only grew: what it grew by is added, unless it was added before
                String grown = wanted.substring(was.length());
                if (!has.contains(grown.strip())) {
                    written = (has.endsWith("\n") ? has : has + "\n") + grown;
                    done.add(name + ": {}added to");
                }
            } else {
                left.add(name + " differs from what Launch wrote, and what Launch writes for it changed");
            }
            if (written != null && !written.equals(has)) {
                stagedWrites.put(target, written.getBytes(StandardCharsets.UTF_8));
            }
        }
        // The list of features is written last, and only once every other file is: a project the features are not
        // all added to does not list them, and adding them again does what was left
        Path cliTarget = project.resolve(FEATURES_FILE);
        byte[] cliBytes = stagedWrites.remove(cliTarget);
        if (cliBytes != null && !left.isEmpty()) {
            done.removeIf(line -> line.startsWith(FEATURES_FILE + ":"));
        }
        if (!dryRun) {
            for (Map.Entry<Path, byte[]> entry : stagedWrites.entrySet()) {
                Path target = entry.getKey();
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                Files.write(target, entry.getValue());
            }
            if (cliBytes != null && left.isEmpty()) {
                if (cliTarget.getParent() != null) {
                    Files.createDirectories(cliTarget.getParent());
                }
                Files.write(cliTarget, cliBytes);
            }
        }
        return new Result(List.copyOf(done), List.copyOf(left));
    }

    /**
     * @param project the project
     * @param target  a file of it that is to be written
     * @return whether the file and every directory on its way are in the project and none is a link, so that what is
     *     written stays in the project
     */
    static boolean writableInProject(Path project, Path target) throws IOException {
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
        } catch (java.nio.charset.CharacterCodingException e) {
            return false;
        }
    }

    // A file of JSON with what the second of two has and the first has not; null if the file is no JSON object
    private static String mergedJson(String name, String has, String was, String wanted, List<String> done, List<String> left) {
        Object target;
        Object first;
        Object second;
        try {
            target = Json.parse(has);
            first = Json.parse(was);
            second = Json.parse(wanted);
        } catch (IllegalArgumentException e) {
            left.add(name + " is not JSON");
            return null;
        }
        if (!(target instanceof Map<?, ?> into) || !(first instanceof Map<?, ?> from) || !(second instanceof Map<?, ?> to)) {
            left.add(name + " is no JSON object");
            return null;
        }
        Map<String, Object> merged = copy(into);
        int before = done.size();
        merge(merged, from, to, "", name, done, left);
        return done.size() == before ? null : Json.write(merged);
    }

    /**
     * Adds to an object what a second object has and a first has not: a member that is new, an element of an array
     * that is new, and a value that changed where the object still has the value of the first.
     *
     * @param into  the object that is added to
     * @param first what was written before
     * @param after what is written now
     * @param path  where the objects are, with a dot after it or empty
     * @param file  the name of the file, which a line of the result starts with
     * @param done  receives what was added
     * @param left  receives what could not be
     */
    static void merge(Map<String, Object> into, Map<?, ?> first, Map<?, ?> after, String path, String file, List<String> done, List<String> left) {
        for (Map.Entry<?, ?> member : after.entrySet()) {
            String key = String.valueOf(member.getKey());
            Object wanted = member.getValue();
            Object was = first.get(key);
            Object has = into.get(key);
            if (wanted == null || wanted.equals(was)) {
                continue;
            }
            if (has == null) {
                into.put(key, wanted instanceof Map<?, ?> object ? copy(object) : wanted instanceof List<?> array ? new ArrayList<>(array) : wanted);
                done.add(file + ": " + path + key + " {}added");
            } else if (wanted instanceof Map<?, ?> wantedObject && has instanceof Map<?, ?> hasObject) {
                Map<String, Object> inner = copy(hasObject);
                merge(inner, was instanceof Map<?, ?> wasObject ? wasObject : Map.of(), wantedObject, path + key + ".", file, done, left);
                into.put(key, inner);
            } else if (wanted instanceof List<?> wantedArray && has instanceof List<?> hasArray) {
                List<Object> elements = new ArrayList<>(hasArray);
                Set<Object> known = new LinkedHashSet<>(was instanceof List<?> wasArray ? wasArray : List.of());
                boolean sorted = isSorted(elements);
                for (Object element : wantedArray) {
                    if (!known.contains(element) && !elements.contains(element)) {
                        elements.add(element);
                        done.add(file + ": " + element + " {}added to " + path + key);
                    }
                }
                if (sorted) {
                    elements.sort(Comparator.comparing(String::valueOf));
                }
                into.put(key, elements);
            } else if (has.equals(was)) {
                into.put(key, wanted);
                done.add(file + ": " + path + key + " {}set to " + wanted);
            } else if (!has.equals(wanted)) {
                left.add(file + ": " + path + key + " is " + has + ", and Launch writes " + wanted);
            }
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

    /**
     * What a merge did.
     *
     * @param done what was added, a line each, with {@code {}} where "would be " goes if nothing was written
     * @param left what could not be added
     */
    record Result(List<String> done, List<String> left) {
    }
}
