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
import java.util.regex.Pattern;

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

    private static final String EXPORT = "export";
    private static final String BYTE_ORDER_MARK = "\uFEFF";
    private static final String QUOTES = "\"'`";
    private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");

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
        String source = text.startsWith(BYTE_ORDER_MARK) ? text.substring(1) : text;
        int at = 0;
        while (at < source.length()) {
            at = readLine(source, at, variables);
        }
        return variables;
    }

    // Reads the variable of the line that starts at an offset, where it has one, and returns where the next line
    // starts: past the lines a value in quotes goes on over
    private static int readLine(String source, int at, Map<String, String> variables) {
        int end = source.indexOf('\n', at);
        int next = end < 0 ? source.length() : end + 1;
        String line = withoutExport(source.substring(at, next).strip());
        int equals = line.indexOf('=');
        if (line.startsWith("#") || equals <= 0) {
            return next;
        }
        String name = line.substring(0, equals).strip();
        if (!VARIABLE.matcher(name).matches()) {
            return next;
        }
        String value = line.substring(equals + 1).strip();
        if (!value.isEmpty() && QUOTES.indexOf(value.charAt(0)) >= 0) {
            return readQuoted(source, source.indexOf('=', at), name, value, variables, next);
        }
        variables.put(name, unquoted(value));
        return next;
    }

    private static String withoutExport(String line) {
        if (line.length() > EXPORT.length() && line.startsWith(EXPORT) && Character.isWhitespace(line.charAt(EXPORT.length()))) {
            return line.substring(EXPORT.length()).stripLeading();
        }
        return line;
    }

    // Reads a value in quotes, which starts after the quote in the text and not in the line, since it may go on past
    // the line, and returns where the line after it starts. A quote that is never closed is part of a value with no
    // quotes, on its line.
    private static int readQuoted(String source, int equals, String name, String value, Map<String, String> variables, int next) {
        char quote = value.charAt(0);
        int start = source.indexOf(quote, equals) + 1;
        int close = closing(source, start, quote);
        if (close < 0) {
            variables.put(name, value);
            return next;
        }
        String quoted = source.substring(start, close).replace("\r\n", "\n");
        variables.put(name, quote == '"' ? unescaped(quoted) : quoted);
        int after = source.indexOf('\n', close);
        return after < 0 ? source.length() : after + 1;
    }

    // A value with no quotes ends at a '#' that follows a space, and a value that starts with one is empty
    private static String unquoted(String value) {
        if (value.startsWith("#")) {
            return "";
        }
        int comment = findInlineComment(value);
        return (comment < 0 ? value : value.substring(0, comment)).strip();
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
        int at = from;
        while (at < text.length()) {
            char c = text.charAt(at);
            if (c == quote) {
                return at;
            }
            // in double quotes a backslash escapes the character after it, a quote among them
            at += c == '\\' && quote == '"' ? 2 : 1;
        }
        return -1;
    }

    private static String unescaped(String quoted) {
        StringBuilder value = new StringBuilder(quoted.length());
        int at = 0;
        while (at < quoted.length()) {
            char c = quoted.charAt(at);
            if (c != '\\' || at + 1 == quoted.length()) {
                value.append(c);
                at++;
                continue;
            }
            char escaped = quoted.charAt(at + 1);
            switch (escaped) {
                case 'n' -> value.append('\n');
                case 'r' -> value.append('\r');
                case 't' -> value.append('\t');
                case '"', '\\' -> value.append(escaped);
                default -> value.append('\\').append(escaped);
            }
            at += 2;
        }
        return value.toString();
    }
}
