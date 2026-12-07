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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code micronaut upgrade}: brings the Micronaut Core and the platform a project names up to those of the command
 * that runs. A project is created for the command that created it, and keeps the versions it was created with when
 * a newer command is installed: the command then compiles for one Micronaut and the application runs on another.
 * After {@code npm install --save-dev @micronaut-projects/cli@latest}, this names the Micronaut of the new command.
 *
 * <p>A version is only ever raised. A project that names a newer Micronaut than the command, as one that tries a
 * snapshot does, is left as it is, and so is the rest of the file: only the two versions are rewritten, where they
 * are written as text.</p>
 */
final class UpgradeCommand {

    private static final String USAGE = """
        Usage: micronaut upgrade [--dry-run] [--project-dir <dir>]

          Names the Micronaut Core and the platform of this command in package.json, where the
          project names older ones. Install the newer command first:
          npm install --save-dev @micronaut-projects/cli@latest. Then run npm install, which resolves the
          Java dependencies again.

          --dry-run   Says what would change, and writes nothing
        """;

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
            } else if (argument.equals("--project-dir")) {
                if (i + 1 >= args.size()) {
                    System.err.println("micronaut upgrade: missing value for --project-dir");
                    System.err.print(USAGE);
                    return 2;
                }
                directory = Path.of(args.get(++i));
            } else {
                System.err.println("micronaut upgrade: unknown argument " + argument);
                System.err.print(USAGE);
                return 2;
            }
        }
        Path file = directory.toAbsolutePath().normalize().resolve(Project.FILE_NAME);
        if (!Files.isRegularFile(file)) {
            System.err.println("micronaut: no " + Project.FILE_NAME + " in " + file.getParent());
            return 2;
        }
        String written = Files.readString(file, StandardCharsets.UTF_8);
        Upgrade upgrade;
        try {
            upgrade = upgrade(written, CommandVersions.CORE, CommandVersions.PLATFORM);
        } catch (IllegalArgumentException e) {
            System.err.println("micronaut upgrade: " + file + ": " + e.getMessage());
            return 1;
        }
        if (upgrade.changes().isEmpty()) {
            System.out.println("[micronaut] Nothing to upgrade: the project names no older Micronaut than this command has, Core "
                + CommandVersions.CORE + " and platform " + CommandVersions.PLATFORM);
            return 0;
        }
        upgrade.changes().forEach(change -> System.out.println("[micronaut] " + change));
        String unresolvable = unresolvable(written, CommandVersions.CORE, CommandVersions.PLATFORM, System.getenv("PYRONAUT_SONATYPE_SNAPSHOTS"));
        if (unresolvable != null) {
            System.err.println("micronaut upgrade: " + unresolvable);
            return 1;
        }
        if (dryRun) {
            System.out.println("[micronaut] Nothing was written: --dry-run");
            return 0;
        }
        writeAtomic(file, upgrade.description());
        System.out.println("[micronaut] " + Project.FILE_NAME + " written. Run `npm install` to resolve the Java dependencies again.");
        return 0;
    }

    /**
     * @param json a {@code package.json}
     * @return where the object of its field "micronaut" starts and ends, or null where it has none
     */
    static int[] micronautField(String json) {
        int depth = 0;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') {
                int end = stringEnd(json, i);
                if (end < 0) {
                    return null;
                }
                if (depth == 1 && json.substring(i + 1, end).equals("micronaut")) {
                    int at = skipWhitespace(json, end + 1);
                    if (at < json.length() && json.charAt(at) == ':') {
                        at = skipWhitespace(json, at + 1);
                        if (at < json.length() && json.charAt(at) == '{') {
                            int close = objectEnd(json, at);
                            return close < 0 ? null : new int[] {at, close + 1};
                        }
                    }
                }
                i = end;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            }
        }
        return null;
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
        if (!(Json.parse(description) instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("package.json must be a JSON object");
        }
        List<String> changes = new ArrayList<>();
        String upgraded = raise(description, "core", core, "Micronaut Core", changes);
        upgraded = raise(upgraded, "platform", platform, "The platform", changes);
        return new Upgrade(upgraded, changes);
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

    private static int[] directPropertyVersionStringRange(String json, int objectStart, int objectEnd, String keyName) {
        int depth = 0;
        for (int i = objectStart; i < objectEnd; i++) {
            char c = json.charAt(i);
            if (c == '"') {
                int end = stringEnd(json, i);
                if (end < 0 || end >= objectEnd) {
                    return null;
                }
                String key = json.substring(i + 1, end);
                int at = skipWhitespace(json, end + 1);
                if (depth == 1 && key.equals(keyName) && at < objectEnd && json.charAt(at) == ':') {
                    int valueAt = skipWhitespace(json, at + 1);
                    if (valueAt < objectEnd && json.charAt(valueAt) == '"') {
                        int valEnd = stringEnd(json, valueAt);
                        if (valEnd > valueAt && valEnd < objectEnd) {
                            return new int[] {valueAt + 1, valEnd};
                        }
                    } else if (valueAt < objectEnd && json.charAt(valueAt) == '{') {
                        int subEnd = objectEnd(json, valueAt);
                        if (subEnd > valueAt && subEnd < objectEnd) {
                            return directPropertyVersionStringRange(json, valueAt, subEnd + 1, "version");
                        }
                    }
                }
                i = end;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            }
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
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * @param description a {@code package.json}
     * @param core        the version of Micronaut Core of this command
     * @param platform    the version of the platform of this command
     * @param snapshots   PYRONAUT_SONATYPE_SNAPSHOTS, which has the snapshot repository searched, or null
     * @return why the project could not resolve a snapshot this command names, or null where it could: sync searches
     *     no snapshot repository unless the project names its repositories or the environment asks for it
     */
    static String unresolvable(String description, String core, String platform, String snapshots) {
        String snapshot = core.endsWith("-SNAPSHOT") ? core : platform.endsWith("-SNAPSHOT") ? platform : null;
        if (snapshot == null || (snapshots != null && Boolean.parseBoolean(snapshots.strip()))) {
            return null;
        }
        if (Json.parse(description) instanceof Map<?, ?> root && root.get("micronaut") instanceof Map<?, ?> micronaut
            && micronaut.get("repositories") instanceof List<?> repositories && !repositories.isEmpty()) {
            return null;
        }
        return "this command is a development build that names " + snapshot + ", which is published only to a snapshot"
            + " repository the project does not name, so npm install could not resolve it. Nothing was written: install a"
            + " released /cli, or name the repositories in micronaut.repositories";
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
