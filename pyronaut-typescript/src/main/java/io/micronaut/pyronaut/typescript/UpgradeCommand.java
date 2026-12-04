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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
    // "core": "5.3.0", or "core": { "version": "5.3.0" }
    private static final Pattern CORE = Pattern.compile("(\"core\"\\s*:\\s*(?:\\{\\s*\"version\"\\s*:\\s*)?\")([^\"]*)(\")");
    private static final Pattern PLATFORM = Pattern.compile("(\"platform\"\\s*:\\s*(?:\\{\\s*\"version\"\\s*:\\s*)?\")([^\"]*)(\")");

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
            } else if (argument.equals("--project-dir") && i + 1 < args.size()) {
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
        Upgrade upgrade = upgrade(written, CommandVersions.CORE, CommandVersions.PLATFORM);
        if (upgrade.changes().isEmpty()) {
            System.out.println("[micronaut] Nothing to upgrade: the project names no older Micronaut than this command has, Core "
                + CommandVersions.CORE + " and platform " + CommandVersions.PLATFORM);
            return 0;
        }
        upgrade.changes().forEach(change -> System.out.println("[micronaut] " + change));
        if (dryRun) {
            System.out.println("[micronaut] Nothing was written: --dry-run");
            return 0;
        }
        Files.writeString(file, upgrade.description(), StandardCharsets.UTF_8);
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
                if (depth == 1 && json.substring(i + 1, end).equals("micronaut")) {
                    int at = end + 1;
                    while (at < json.length() && Character.isWhitespace(json.charAt(at))) {
                        at++;
                    }
                    if (at < json.length() && json.charAt(at) == ':') {
                        at++;
                        while (at < json.length() && Character.isWhitespace(json.charAt(at))) {
                            at++;
                        }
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

    // the index of the quote that ends the string that starts at the quote at start
    private static int stringEnd(String json, int start) {
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i;
            }
        }
        return json.length() - 1;
    }

    // the index of the brace that closes the object that opens at the brace at open, or -1
    private static int objectEnd(String json, int open) {
        int depth = 0;
        for (int i = open; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') {
                i = stringEnd(json, i);
            } else if (c == '{' || c == '[') {
                depth++;
            } else if ((c == '}' || c == ']') && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * @param description a {@code package.json}
     * @param core        the version of Micronaut Core of this command
     * @param platform    the version of the platform of this command
     * @return the file with those versions where it named older ones, and what changed
     */
    static Upgrade upgrade(String description, String core, String platform) {
        List<String> changes = new ArrayList<>();
        String upgraded = raise(description, CORE, core, "Micronaut Core", changes);
        upgraded = raise(upgraded, PLATFORM, platform, "The platform", changes);
        return new Upgrade(upgraded, changes);
    }

    private static String raise(String description, Pattern named, String version, String what, List<String> changes) {
        // within the "micronaut" field alone: another field of the file may have a "core" or a "platform"
        int[] field = micronautField(description);
        if (field == null) {
            return description;
        }
        Matcher written = named.matcher(description).region(field[0], field[1]);
        if (!written.find() || !CreateCommand.older(written.group(2), version)) {
            return description;
        }
        changes.add(what + ": " + written.group(2) + " to " + version);
        return description.substring(0, written.start(2)) + version + description.substring(written.end(2));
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
