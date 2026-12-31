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

import io.micronaut.pyronaut.resolve.MavenRepositoryConfiguration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code micronaut upgrade}: brings the Micronaut Core and the platform a project names up to those of the command
 * that runs. A project is created for the command that created it, and keeps the versions it was created with when
 * a newer command is installed: the command then compiles for one Micronaut and the application runs on another.
 * After {@code npm install --save-dev @micronaut-projects/cli@latest}, this names the Micronaut of the new command.
 *
 * <p>A version is only ever raised. A project that names a newer Micronaut than the command, as one that tries a
 * snapshot does, is left as it is, and so is the rest of the file: only the two versions are rewritten, where they
 * are written as text, and with them the TypeScript compiler the project names, since a Micronaut Core works with one
 * release of it alone.</p>
 */
final class UpgradeCommand {

    private static final String USAGE = """
        Usage: micronaut upgrade [--dry-run] [--project-dir <dir>]

          Names the Micronaut Core and the platform of this command in package.json, where the
          project names older ones, and the TypeScript compiler that Core works with. Install the
          newer command first:
          npm install --save-dev @micronaut-projects/cli@latest. Then run npm install, which resolves the
          Java dependencies again.

          --dry-run   Says what would change, and writes nothing
        """;
    private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_-][\\w.-]*+");
    private static final Pattern ARCHIVE = Pattern.compile("\\.(?:tgz|tar|tar\\.gz)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPILER_VERSION = Pattern.compile("(\"(?:typescript|@typescript/typescript-[a-z0-9]+-[a-z0-9]+)\"\\s*:\\s*\")([^\"]*)(\")");
    private static final String COMMAND = "micronaut upgrade: ";
    private static final String PROJECT_DIR = "--project-dir";
    private static final String PREFIX = "[micronaut] ";

    private UpgradeCommand() {
    }

    /**
     * @param args what follows {@code upgrade} on the command line
     * @return the exit status
     * @throws IOException if the project file cannot be read or written
     */
    static int run(List<String> args) throws IOException {
        boolean dryRun = false;
        Path directory = Path.of("");
        for (int i = 0; i < args.size(); i++) {
            String argument = args.get(i);
            if (argument.equals("-h") || argument.equals("--help")) {
                System.out.print(USAGE);
                return 0;
            } else if (argument.equals("--dry-run")) {
                dryRun = true;
            } else if (!argument.equals(PROJECT_DIR)) {
                return usageError("unknown argument " + argument);
            } else if (i + 1 >= args.size()) {
                return usageError("missing value for " + PROJECT_DIR);
            } else {
                directory = Path.of(args.get(++i));
            }
        }
        return upgradeFile(directory.toAbsolutePath().normalize().resolve(Project.FILE_NAME), dryRun);
    }

    private static int usageError(String message) {
        System.err.println(COMMAND + message);
        System.err.print(USAGE);
        return 2;
    }

    // Raises the versions the project file names, or says what it would raise
    private static int upgradeFile(Path file, boolean dryRun) throws IOException {
        return upgradeFile(file, dryRun, CommandVersions.CORE, CommandVersions.PLATFORM, snapshotRepositoryAskedFor(), MavenRepositoryConfiguration::load);
    }

    /**
     * @param file      the {@code package.json} of the project
     * @param dryRun    whether to say what would be raised and write nothing
     * @param core      the version of Core the command has
     * @param platform  the version of the platform the command has
     * @param snapshots whether the snapshot repository is asked for, as the setting or the environment says, or null
     * @param settings  the Maven settings of the user, read where the upgrade writes a snapshot
     * @return the exit status
     * @throws IOException if the project file cannot be read or written
     */
    static int upgradeFile(Path file, boolean dryRun, String core, String platform, String snapshots,
                           Supplier<MavenRepositoryConfiguration> settings) throws IOException {
        if (!Files.isRegularFile(file)) {
            System.err.println("micronaut: no " + Project.FILE_NAME + " in " + file.getParent());
            return 2;
        }
        String written = Files.readString(file, StandardCharsets.UTF_8);
        Upgrade upgrade;
        try {
            upgrade = upgrade(written, core, platform);
        } catch (IllegalArgumentException e) {
            System.err.println(COMMAND + file + ": " + e.getMessage());
            return 1;
        }
        if (upgrade.changes().isEmpty()) {
            System.out.println(PREFIX + "Nothing to upgrade: the project names no older Micronaut than this command has, Core "
                + core + " and platform " + platform);
            return 0;
        }
        upgrade.changes().forEach(change -> System.out.println(PREFIX + change));
        String unresolvable = unresolvable(written, upgrade.description(), snapshots, settings, file.getParent());
        if (unresolvable != null) {
            System.err.println(COMMAND + unresolvable);
            return 1;
        }
        if (dryRun) {
            System.out.println(PREFIX + "Nothing was written: --dry-run");
            return 0;
        }
        writeAtomic(file, upgrade.description());
        System.out.println(PREFIX + Project.FILE_NAME + " written. Run `npm install` to resolve the Java dependencies again.");
        return 0;
    }

    /**
     * @param json a {@code package.json}
     * @return where the object of its field "micronaut" starts and ends, or null where it has none
     */
    static int[] micronautField(String json) {
        int value = fieldValue(json, 0, json.length(), "micronaut");
        if (value < 0 || value >= json.length() || json.charAt(value) != '{') {
            return null;
        }
        int close = objectEnd(json, value);
        return close < 0 ? null : new int[] {value, close + 1};
    }

    // Where the value of a field of the object that opens at from starts: a field of that object itself, never one
    // of an object nested in it; -1 where it has none
    private static int fieldValue(String json, int from, int to, String keyName) {
        int depth = 0;
        for (int i = from; i < to; i++) {
            char c = json.charAt(i);
            if (c == '"') {
                int end = stringEnd(json, i);
                if (end < 0 || end >= to) {
                    return -1;
                }
                int value = depth == 1 && json.substring(i + 1, end).equals(keyName) ? valueAfter(json, end, to) : -1;
                if (value >= 0) {
                    return value;
                }
                i = end;
            } else {
                depth += nesting(c);
            }
        }
        return -1;
    }

    // Where the value starts of the key whose closing quote is at keyEnd, or -1 where no colon follows it: the
    // string is a value then
    private static int valueAfter(String json, int keyEnd, int to) {
        int at = skipWhitespace(json, keyEnd + 1);
        return at < to && json.charAt(at) == ':' ? skipWhitespace(json, at + 1) : -1;
    }

    // How much deeper a character goes into objects and arrays
    private static int nesting(char c) {
        if (c == '{' || c == '[') {
            return 1;
        }
        return c == '}' || c == ']' ? -1 : 0;
    }

    // the index of the quote that ends the string that starts at the quote at start, or -1 if unterminated
    private static int stringEnd(String json, int start) {
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i;
            }
        }
        return -1;
    }

    // the index of the brace that closes the object that opens at the brace at open, or -1
    private static int objectEnd(String json, int open) {
        int depth = 0;
        for (int i = open; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') {
                int end = stringEnd(json, i);
                if (end < 0) {
                    return -1;
                }
                i = end;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if ((c == '}' || c == ']') && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int skipWhitespace(String json, int index) {
        int at = index;
        while (at < json.length() && Character.isWhitespace(json.charAt(at))) {
            at++;
        }
        return at;
    }

    /**
     * @param description a {@code package.json}
     * @param core        the version of Micronaut Core of this command
     * @param platform    the version of the platform of this command
     * @return the file with those versions where it named older ones, and what changed
     */
    static Upgrade upgrade(String description, String core, String platform) {
        return upgrade(description, core, platform, CommandVersions.TYPESCRIPT);
    }

    /**
     * @param description a {@code package.json}
     * @param core        the version of Micronaut Core of this command
     * @param platform    the version of the platform of this command
     * @param typescript  the release of the TypeScript compiler that Core works with
     * @return the file with those versions where it named older ones, with that compiler where it names that Core, and
     *     what changed
     */
    static Upgrade upgrade(String description, String core, String platform, String typescript) {
        if (!(Json.parse(description) instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("package.json must be a JSON object");
        }
        List<String> changes = new ArrayList<>();
        String upgraded = raise(description, "core", core, "Micronaut Core", changes);
        upgraded = raise(upgraded, "platform", platform, "The platform", changes);
        if (core.equals(versionOf(micronautObject(upgraded).get("core")))) {
            upgraded = withCompiler(upgraded, typescript, changes);
        }
        return new Upgrade(upgraded, changes);
    }

    // The file with the TypeScript compiler it names, and each package of the compiler's executable, pinned to the
    // release given: a range is pinned too, since npm may have installed another release of it. What is no version
    // of the registry, as a directory, a repository or an alias, is the project's own to change.
    private static String withCompiler(String description, String typescript, List<String> changes) {
        String pinned = description;
        for (String key : List.of("dependencies", "devDependencies", "optionalDependencies")) {
            int[] dependencies = CreateCommand.objectOfKey(pinned, key);
            if (dependencies.length > 0) {
                String block = COMPILER_VERSION.matcher(pinned.substring(dependencies[0], dependencies[1])).replaceAll(found -> {
                    String current = found.group(2);
                    if (current.equals(typescript) || !ofRegistry(current)) {
                        return Matcher.quoteReplacement(found.group());
                    }
                    String change = "The TypeScript compiler: " + current + " to " + typescript;
                    if (!changes.contains(change)) {
                        changes.add(change);
                    }
                    return Matcher.quoteReplacement(found.group(1) + typescript + found.group(3));
                });
                pinned = pinned.substring(0, dependencies[0]) + block + pinned.substring(dependencies[1]);
            }
        }
        return pinned;
    }

    // Whether npm takes what a dependency names from the registry: a range of versions, or a tag such as latest, which
    // has none of the characters of a path, a URL or an alias. The name of an archive is that of a file before it is
    // either, as 7.1.0-custom.tgz, which is a version by its characters.
    private static boolean ofRegistry(String specification) {
        String named = specification.trim();
        return !ARCHIVE.matcher(named).find() && (NpmRange.parse(named).isPresent() || TAG.matcher(named).matches());
    }

    private static String raise(String description, String keyName, String version, String what, List<String> changes) {
        // Only direct children of the top-level "micronaut" object (never nested sub-objects with same key names).
        int[] field = micronautField(description);
        if (field == null) {
            return description;
        }
        int[] valueRange = directPropertyVersionStringRange(description, field[0], field[1], keyName);
        if (valueRange == null) {
            return description;
        }
        String current = description.substring(valueRange[0], valueRange[1]);
        if (!CreateCommand.older(current, version)) {
            return description;
        }
        changes.add(what + ": " + current + " to " + version);
        return description.substring(0, valueRange[0]) + version + description.substring(valueRange[1]);
    }

    // Where the version a field of the object names starts and ends: the field is the version, or an object whose
    // field "version" is
    private static int[] directPropertyVersionStringRange(String json, int objectStart, int objectEnd, String keyName) {
        int valueAt = fieldValue(json, objectStart, objectEnd, keyName);
        if (valueAt < 0 || valueAt >= objectEnd) {
            return null;
        }
        if (json.charAt(valueAt) == '"') {
            int valEnd = stringEnd(json, valueAt);
            return valEnd > valueAt && valEnd < objectEnd ? new int[] {valueAt + 1, valEnd} : null;
        }
        if (json.charAt(valueAt) == '{') {
            int subEnd = objectEnd(json, valueAt);
            return subEnd > valueAt && subEnd < objectEnd ? directPropertyVersionStringRange(json, valueAt, subEnd + 1, "version") : null;
        }
        return null;
    }

    static void writeAtomic(Path file, String content) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            // a temporary file is the owner's alone: the manifest keeps who may read it
            PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class);
            if (view != null) {
                Files.setPosixFilePermissions(temporary, view.readAttributes().permissions());
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    // Whether sync is asked to search the snapshot repository: the property sync reads first, then the environment
    private static String snapshotRepositoryAskedFor() {
        String configured = System.getProperty("pyronaut.sonatype.snapshots.enabled");
        return configured != null ? configured : System.getenv("PYRONAUT_SONATYPE_SNAPSHOTS");
    }

    /**
     * @param written   a {@code package.json}
     * @param upgraded  that file after the upgrade
     * @param snapshots whether the snapshot repository is asked for, as the setting or the environment says, or null
     * @param settings  the Maven settings of the user, read only where the upgrade writes a snapshot
     * @param projectDirectory the directory of the project, which a repository it names by a path is read from, as sync
     *     reads it, wherever the command runs
     * @return why the project could not resolve a snapshot the upgrade writes, or null where it could: sync searches
     *     no snapshot repository unless the environment asks for it, so only a repository it searches at another address
     *     than Maven Central's could hold one: one the user's settings put before the project's, one the project names,
     *     or, where it names none, one the user's settings name for every project, each at the address of the mirror
     *     that takes its place, where one does
     */
    static String unresolvable(String written, String upgraded, String snapshots, Supplier<MavenRepositoryConfiguration> settings,
                               Path projectDirectory) {
        if (snapshots != null && Boolean.parseBoolean(snapshots.strip())) {
            return null;
        }
        Map<?, ?> before = micronautObject(written);
        Map<?, ?> after = micronautObject(upgraded);
        String snapshot = null;
        for (String key : List.of("core", "platform")) {
            String version = versionOf(after.get(key));
            if (version != null && version.endsWith("-SNAPSHOT") && !version.equals(versionOf(before.get(key)))) {
                snapshot = version;
                break;
            }
        }
        if (snapshot == null) {
            return null;
        }
        MavenRepositoryConfiguration configured = settings.get();
        if (configured.searchedUrls(declared(after), projectDirectory).stream().anyMatch(url -> !isMavenCentral(url))) {
            return null;
        }
        return "this command is a development build that names " + snapshot + ", which is published only to a snapshot"
            + " repository the project does not name, so npm install could not resolve it. Nothing was written: install a"
            + " released @micronaut-projects/cli, or name the repositories in micronaut.repositories";
    }

    // Whether an address is that of Maven Central, by either of its names, which holds no snapshot
    private static boolean isMavenCentral(String url) {
        try {
            java.net.URI uri = java.net.URI.create(url);
            String host = uri.getHost();
            String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("/+$", "");
            return host != null && (host.equalsIgnoreCase("repo1.maven.org") || host.equalsIgnoreCase("repo.maven.apache.org"))
                && path.equals("/maven2");
        } catch (IllegalArgumentException _) {
            // an address that cannot be read is no Maven Central's
            return false;
        }
    }

    // A version written as a string, or as an object with a version field
    private static String versionOf(Object value) {
        if (value instanceof String version) {
            return version;
        }
        return value instanceof Map<?, ?> described && described.get("version") instanceof String version ? version : null;
    }

    // The repositories the project names, empty where it names none: a repository that is not named as a string is
    // read as one that could hold the snapshot
    private static List<String> declared(Map<?, ?> micronaut) {
        List<String> declared = new ArrayList<>();
        if (micronaut.get("repositories") instanceof List<?> named) {
            named.forEach(repository -> declared.add(repository instanceof String name ? name : String.valueOf(repository)));
        }
        return declared;
    }

    private static Map<?, ?> micronautObject(String description) {
        return Json.parse(description) instanceof Map<?, ?> root && root.get("micronaut") instanceof Map<?, ?> micronaut ? micronaut : Map.of();
    }

    /**
     * A project file after an upgrade.
     *
     * @param description the {@code package.json}
     * @param changes     what was raised, each as a line for the user; empty where nothing was
     */
    record Upgrade(String description, List<String> changes) {
    }
}
