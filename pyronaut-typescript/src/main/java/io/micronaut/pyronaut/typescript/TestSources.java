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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The source file of each test file's class, which the listener of the test runs reads to tell an editor which file
 * a test is in: a test file is a class to JUnit, named after the file, in the package its directory is.
 */
final class TestSources {

    private TestSources() {
    }

    // The source file of the class the build writes for each test file, as lines of a properties file: the class is
    // named after the file, in the package its directory is
    static void write(Path file, Project project) throws IOException {
        String text = String.join("\n", lines(project)) + "\n";
        if (!Files.isRegularFile(file) || !Files.readString(file, StandardCharsets.ISO_8859_1).equals(text)) {
            Files.createDirectories(file.getParent());
            Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
            try {
                Files.writeString(temporary, text, StandardCharsets.ISO_8859_1);
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    /**
     * @param text a key or a value of a properties file
     * @param key  whether it is a key
     * @return it as such a file has it, which is read in ISO 8859-1: what is not ASCII by its number, and what
     *     would end a key or start a comment behind a backslash
     */
    static String property(String text, boolean key) {
        StringBuilder written = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' || key && (c == ' ' || c == ':' || c == '=' || c == '#' || c == '!') || !key && i == 0 && c == ' ') {
                written.append('\\').append(c);
            } else if (c < 0x20 || c > 0x7e) {
                written.append(String.format("\\u%04x", (int) c));
            } else {
                written.append(c);
            }
        }
        return written.toString();
    }

    private static List<String> lines(Project project) throws IOException {
        List<String> lines = new ArrayList<>();
        if (!Files.isDirectory(project.tests())) {
            return lines;
        }
        try (Stream<Path> files = Files.walk(project.tests())) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".test.ts") && !name.endsWith(".spec.ts")) {
                    continue;
                }
                lines.add(property(testClass(project.tests(), file), true) + "=" + property(project.directory().relativize(file).toString().replace(File.separatorChar, '/'), false));
            }
        }
        return lines;
    }

    /**
     * @param tests the directory of the tests
     * @param file  a test file in it
     * @return the name of the class the build writes for the file: that of the file, in the package its directory is
     */
    static String testClass(Path tests, Path file) {
        Path directory = tests.relativize(file).getParent();
        StringBuilder type = new StringBuilder(directory == null ? "" : directory.toString().replace(File.separatorChar, '.') + ".");
        String name = file.getFileName().toString();
        String base = name.substring(0, name.length() - ".ts".length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            type.append(i == 0 ? Character.isJavaIdentifierStart(c) ? c : '_' : Character.isJavaIdentifierPart(c) ? c : '_');
        }
        return type.toString();
    }
}
