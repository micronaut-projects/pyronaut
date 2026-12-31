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
package io.micronaut.pyronaut.toolchain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * A JDK, by what its {@code release} file says: no process is started to ask it.
 *
 * @param home           its home directory
 * @param javaVersion    its Java version, as {@code 25.0.4}
 * @param graalVmVersion its GraalVM version, or null where it is no GraalVM
 */
public record Jdk(Path home, String javaVersion, String graalVmVersion) {

    private static final String RELEASE = "release";

    /**
     * Reads a JDK from its home directory, or from a directory that holds it as an archive does: below a directory
     * of its name, and on macOS below {@code Contents/Home}.
     *
     * @param directory the directory
     * @return the JDK, or null where the directory is none
     */
    public static Jdk read(Path directory) {
        Path home = home(directory);
        if (home == null) {
            return null;
        }
        String java = null;
        String graalVm = null;
        try {
            for (String line : Files.readAllLines(home.resolve(RELEASE))) {
                if (line.startsWith("JAVA_VERSION=")) {
                    java = unquoted(line);
                } else if (line.startsWith("GRAALVM_VERSION=")) {
                    graalVm = unquoted(line);
                }
            }
        } catch (IOException _) {
            return null;
        }
        if (graalVm != null && graalVm.isBlank()) {
            graalVm = null;
        }
        return java == null || java.isBlank() ? null : new Jdk(home.toAbsolutePath().normalize(), java, graalVm);
    }

    private static Path home(Path directory) {
        String javaExecutable = javaExecutableName();
        for (Path candidate : List.of(directory, directory.resolve("Contents").resolve("Home"))) {
            if (Files.isRegularFile(candidate.resolve(RELEASE)) && Files.isRegularFile(candidate.resolve("bin").resolve(javaExecutable))) {
                return candidate;
            }
        }
        if (!Files.isDirectory(directory)) {
            return null;
        }
        try (Stream<Path> entries = Files.list(directory)) {
            for (Path entry : entries.filter(Files::isDirectory).sorted().toList()) {
                for (Path candidate : List.of(entry, entry.resolve("Contents").resolve("Home"))) {
                    if (Files.isRegularFile(candidate.resolve(RELEASE)) && Files.isRegularFile(candidate.resolve("bin").resolve(javaExecutable))) {
                        return candidate;
                    }
                }
            }
        } catch (IOException _) {
            return null;
        }
        return null;
    }

    private static String javaExecutableName() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java";
    }

    private static String unquoted(String line) {
        String value = line.substring(line.indexOf('=') + 1).strip();
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"") ? value.substring(1, value.length() - 1) : value;
    }

    /**
     * @return its major Java version
     */
    public int major() {
        String first = javaVersion.split("[.+_-]")[0];
        try {
            return Integer.parseInt(first);
        } catch (NumberFormatException _) {
            return 0;
        }
    }

    /**
     * @param javaVersion a Java version
     * @return whether this is a GraalVM for that version or a later one
     */
    public boolean serves(int javaVersion) {
        return graalVmVersion != null && !graalVmVersion.isBlank() && major() >= javaVersion;
    }

    /**
     * @return its {@code java} executable
     */
    public Path java() {
        return home.resolve("bin").resolve(javaExecutableName());
    }

    /**
     * @return what a message calls it
     */
    public String describe() {
        return graalVmVersion == null ? "Java " + javaVersion + ", no GraalVM" : "GraalVM " + graalVmVersion + " for Java " + javaVersion;
    }
}
