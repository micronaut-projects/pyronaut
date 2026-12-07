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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Computes monotonic Flyway SQL migration version numbers without {@code int} overflow.
 */
final class FlywayMigrations {

    // A version of Flyway has parts, separated by dots or underscores: V4_2 and V4.2 come after V4 and before V5
    private static final Pattern MIGRATION = Pattern.compile("V(\\d+)(?:[._]\\d+)*__.*\\.sql");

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
                    Matcher numbered = MIGRATION.matcher(file.getFileName().toString());
                    if (numbered.matches()) {
                        BigInteger version = new BigInteger(numbered.group(1));
                        if (version.compareTo(highest) > 0) {
                            highest = version;
                        }
                    }
                }
            }
        }
        return highest.add(BigInteger.ONE);
    }
}
