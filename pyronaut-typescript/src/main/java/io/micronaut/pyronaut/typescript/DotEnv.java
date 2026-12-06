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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code .env} file of a project: the environment variables the application is given where it is developed
 * and tested, as the tools of Node.js give them. A variable that is set already is left as it is, so the file says
 * what a machine does not. Micronaut reads the environment as configuration: {@code DATASOURCES_DEFAULT_URL} is
 * {@code datasources.default.url}.
 *
 * <p>The file is read as dotenv reads one: a line is {@code NAME=value}, with {@code export} before it or not. A
 * value in double quotes may span lines and has {@code \n}, {@code \r}, {@code \t}, {@code \"} and {@code \\}
 * for what they stand for; one in single quotes is taken as it is written; one with no quotes ends at a
 * {@code #} that follows a space, and has no spaces around it. A line that is empty, or a comment, says nothing.</p>
 */
final class DotEnv {

    static final String FILE_NAME = ".env";

    private DotEnv() {
    }

    /**
     * @param directory the directory of a project
     * @return the variables of its {@code .env} file, in the order it has them, and none where it has no such file
     * @throws IOException if the file cannot be read
     */
    static Map<String, String> read(Path directory) throws IOException {
        Path file = directory.resolve(FILE_NAME);
        return Files.isRegularFile(file) ? parse(Files.readString(file, StandardCharsets.UTF_8)) : Map.of();
    }

    /**
     * @param text the text of a {@code .env} file
     * @return its variables
     */
    static Map<String, String> parse(String text) {
        if (text == null || text.isEmpty()) {
            return Map.of();
        }
        Map<String, String> variables = new LinkedHashMap<>();
        String source = text.startsWith("\uFEFF") ? text.substring(1) : text;
        int at = 0;
        while (at < source.length()) {
            int end = source.indexOf('\n', at);
            end = end < 0 ? source.length() : end;
            String line = source.substring(at, end).strip();
            int next = end + 1;
            if (line.length() > "export".length() && line.startsWith("export") && Character.isWhitespace(line.charAt("export".length()))) {
                line = line.substring("export".length()).stripLeading();
            }
            int equals = line.indexOf('=');
            if (!line.isEmpty() && !line.startsWith("#") && equals > 0 && line.substring(0, equals).strip().matches("[A-Za-z_][A-Za-z0-9_.-]*")) {
                String name = line.substring(0, equals).strip();
                String value = line.substring(equals + 1).strip();
                if (value.startsWith("\"") || value.startsWith("'") || value.startsWith("`")) {
                    char quote = value.charAt(0);
                    // the value starts after the quote, in the text and not in the line, since it may go on past the line
                    int start = source.indexOf(quote, source.indexOf('=', at)) + 1;
                    int close = closing(source, start, quote);
                    if (close >= 0) {
                        String quoted = source.substring(start, close).replace("\r\n", "\n");
                        variables.put(name, quote == '"' ? unescaped(quoted) : quoted);
                        int after = source.indexOf('\n', close);
                        next = after < 0 ? source.length() : after + 1;
                    } else {
                        // a quote that is never closed is part of a value with no quotes
                        variables.put(name, value);
                    }
                } else if (value.startsWith("#")) {
                    variables.put(name, "");
                } else {
                    int comment = findInlineComment(value);
                    variables.put(name, (comment < 0 ? value : value.substring(0, comment)).strip());
                }
            }
            at = next;
        }
        return variables;
    }

    private static int findInlineComment(String value) {
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) == '#' && Character.isWhitespace(value.charAt(i - 1))) {
                return i;
            }
        }
        return -1;
    }

    private static int closing(String text, int from, char quote) {
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && quote == '"') {
                i++;
            } else if (c == quote) {
                return i;
            }
        }
        return -1;
    }

    private static String unescaped(String quoted) {
        StringBuilder value = new StringBuilder(quoted.length());
        for (int i = 0; i < quoted.length(); i++) {
            char c = quoted.charAt(i);
            if (c != '\\' || i + 1 == quoted.length()) {
                value.append(c);
                continue;
            }
            char escaped = quoted.charAt(++i);
            switch (escaped) {
                case 'n' -> value.append('\n');
                case 'r' -> value.append('\r');
                case 't' -> value.append('\t');
                case '"', '\\' -> value.append(escaped);
                default -> value.append('\\').append(escaped);
            }
        }
        return value.toString();
    }
}
