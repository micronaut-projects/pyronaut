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
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * Computes monotonic Flyway SQL migration version numbers without {@code int} overflow.
 */
final class FlywayMigrations {

    private static final String PREFIX = "V";
    private static final String SEPARATOR = "__";
    private static final String SUFFIX = ".sql";

    private FlywayMigrations() {
    }

    /**
     * @param migrations the directory of the migrations
     * @return a whole version after that of every migration there: one more than the first part of the highest
     * @throws IOException if the directory cannot be read
     */
    static BigInteger nextVersion(Path migrations) throws IOException {
        BigInteger highest = BigInteger.ZERO;
        if (Files.isDirectory(migrations)) {
            // Flyway reads the migrations of the directories within the location too
            try (Stream<Path> files = Files.walk(migrations)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    BigInteger version = majorVersion(file.getFileName().toString());
                    if (version != null && version.compareTo(highest) > 0) {
                        highest = version;
                    }
                }
            }
        }
        return highest.add(BigInteger.ONE);
    }

    /**
     * A version of Flyway has parts, separated by dots or underscores: V4_2 and V4.2 come after V4 and before V5. The
     * name is read part by part rather than with a repeated group of a regular expression, which would recurse once a
     * part.
     *
     * @param name the name of a file
     * @return the first part of the version of a versioned migration of that name, or null if it names none
     */
    static BigInteger majorVersion(String name) {
        int separator = name.indexOf(SEPARATOR);
        if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX) || separator < 0 || separator + SEPARATOR.length() > name.length() - SUFFIX.length()) {
            return null;
        }
        String[] parts = name.substring(PREFIX.length(), separator).split("[._]", -1);
        for (String part : parts) {
            if (part.isEmpty() || !part.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return null;
            }
        }
        return new BigInteger(parts[0]);
    }
}
