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

    private static final Pattern MIGRATION = Pattern.compile("V(\\d+)__.*\\.sql");

    private FlywayMigrations() {
    }

    static BigInteger nextVersion(Path migrations) throws IOException {
        BigInteger highest = BigInteger.ZERO;
        if (Files.isDirectory(migrations)) {
            try (Stream<Path> files = Files.list(migrations)) {
                for (Path file : files.toList()) {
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
