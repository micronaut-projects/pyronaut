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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads JSON into maps, lists, strings, numbers and booleans, and writes those as JSON. A {@code package.json} is
 * small and read once: the command needs no mapper for it, and so nothing that a native image would have to be told
 * of.
 */
final class Json {
    private static final int MAX_DEPTH = 512;
    private static final java.util.regex.Pattern RFC_NUMBER = java.util.regex.Pattern.compile("-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?");

    private final String text;
    private int at;

    private Json(String text) {
        this.text = text;
        if (text.startsWith("\uFEFF")) {
            this.at = 1;
        }
    }

    /**
     * @param text JSON
     * @return what it holds
     * @throws IllegalArgumentException if it is not JSON
     */
    static Object parse(String text) {
        Json json = new Json(text);
        Object value = json.value(0);
        json.space();
        if (json.at != text.length()) {
            throw json.unexpected();
        }
        return value;
    }

    /**
     * @param value maps, lists, strings, numbers, booleans and nulls, as {@link #parse} answers them
     * @return the value as JSON, as npm writes a {@code package.json}: two spaces a level, a member or an element
     *     on each line, and a line end after the last
     */
    static String write(Object value) {
        StringBuilder text = new StringBuilder();
        write(value, "", text);
        return text.append('\n').toString();
    }

    /**
     * @param value a string
     * @return the string as JSON, in quotes and with what JSON escapes escaped
     */
    static String quote(String value) {
        StringBuilder text = new StringBuilder();
        quote(value, text);
        return text.toString();
    }

    private static void write(Object value, String indent, StringBuilder text) {
        if (value instanceof Map<?, ?> object) {
            writeObject(object, indent, text);
        } else if (value instanceof List<?> array) {
            writeArray(array, indent, text);
        } else if (value instanceof String string) {
            quote(string, text);
        } else if (value instanceof Double d) {
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Non-finite JSON number: " + d);
            }
            text.append(d);
        } else if (value instanceof Float f) {
            if (!Float.isFinite(f)) {
                throw new IllegalArgumentException("Non-finite JSON number: " + f);
            }
            text.append(f);
        } else {
            text.append(value);
        }
    }

    private static void writeObject(Map<?, ?> object, String indent, StringBuilder text) {
        if (object.isEmpty()) {
            text.append("{}");
            return;
        }
        text.append('{');
        String inner = indent + "  ";
        boolean first = true;
        for (Map.Entry<?, ?> member : object.entrySet()) {
            text.append(first ? "\n" : ",\n").append(inner);
            quote(String.valueOf(member.getKey()), text);
            text.append(": ");
            write(member.getValue(), inner, text);
            first = false;
        }
        text.append('\n').append(indent).append('}');
    }

    private static void writeArray(List<?> array, String indent, StringBuilder text) {
        if (array.isEmpty()) {
            text.append("[]");
            return;
        }
        text.append('[');
        String inner = indent + "  ";
        boolean first = true;
        for (Object element : array) {
            text.append(first ? "\n" : ",\n").append(inner);
            write(element, inner, text);
            first = false;
        }
        text.append('\n').append(indent).append(']');
    }

    private static void quote(String string, StringBuilder text) {
        text.append('"');
        for (int i = 0; i < string.length(); i++) {
            char c = string.charAt(i);
            switch (c) {
                case '"' -> text.append("\\\"");
                case '\\' -> text.append("\\\\");
                case '\n' -> text.append("\\n");
                case '\t' -> text.append("\\t");
                case '\r' -> text.append("\\r");
                case '\b' -> text.append("\\b");
                case '\f' -> text.append("\\f");
                default -> {
                    if (c < 0x20) {
                        text.append(String.format("\\u%04x", (int) c));
                    } else {
                        text.append(c);
                    }
                }
            }
        }
        text.append('"');
    }

    private Object value(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("JSON nesting exceeds limit of " + MAX_DEPTH);
        }
        space();
        if (at >= text.length()) {
            throw unexpected();
        }
        char c = text.charAt(at);
        if (c == '{') {
            at++;
            return object(depth);
        }
        if (c == '[') {
            at++;
            return array(depth);
        }
        if (c == '"') {
            return string();
        }
        if (text.startsWith("true", at)) {
            at += 4;
            return Boolean.TRUE;
        }
        if (text.startsWith("false", at)) {
            at += 5;
            return Boolean.FALSE;
        }
        if (text.startsWith("null", at)) {
            at += 4;
            return null;
        }
        return number();
    }

    // An object, its opening brace read
    private Map<String, Object> object(int depth) {
        Map<String, Object> object = new LinkedHashMap<>();
        space();
        if (peek('}')) {
            return object;
        }
        do {
            space();
            String key = string();
            space();
            expect(':');
            object.put(key, value(depth + 1));
            space();
        } while (peek(','));
        expect('}');
        return object;
    }

    // An array, its opening bracket read
    private List<Object> array(int depth) {
        List<Object> array = new ArrayList<>();
        space();
        if (peek(']')) {
            return array;
        }
        do {
            array.add(value(depth + 1));
            space();
        } while (peek(','));
        expect(']');
        return array;
    }

    private Object number() {
        int start = at;
        while (at < text.length() && "+-0123456789.eE".indexOf(text.charAt(at)) >= 0) {
            at++;
        }
        if (start == at) {
            throw unexpected();
        }
        String number = text.substring(start, at);
        if (!RFC_NUMBER.matcher(number).matches()) {
            throw unexpected();
        }
        try {
            if (number.indexOf('.') < 0 && number.indexOf('e') < 0 && number.indexOf('E') < 0) {
                try {
                    return Long.valueOf(number);
                } catch (NumberFormatException _) {
                    // Fall through to finite double for integers outside long range.
                }
            }
            double parsed = Double.parseDouble(number);
            if (!Double.isFinite(parsed)) {
                throw unexpected();
            }
            return parsed;
        } catch (NumberFormatException _) {
            throw unexpected();
        }
    }

    private String string() {
        expect('"');
        StringBuilder value = new StringBuilder();
        while (true) {
            char c = next();
            if (c == '"') {
                return value.toString();
            }
            if (c < 0x20) {
                throw unexpected();
            }
            value.append(c == '\\' ? escaped() : c);
        }
    }

    // The character that follows, which there must be
    private char next() {
        if (at >= text.length()) {
            throw unexpected();
        }
        return text.charAt(at++);
    }

    // The character an escape past its backslash stands for
    private char escaped() {
        char escaped = next();
        return switch (escaped) {
            case '"', '\\', '/' -> escaped;
            case 'n' -> '\n';
            case 't' -> '\t';
            case 'r' -> '\r';
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'u' -> unicode();
            default -> throw unexpected();
        };
    }

    // The character the four hexadecimal digits of a unicode escape stand for
    private char unicode() {
        if (at + 4 > text.length()) {
            throw unexpected();
        }
        int code = 0;
        for (int i = 0; i < 4; i++) {
            int digit = hexDigit(text.charAt(at + i));
            if (digit < 0) {
                throw unexpected();
            }
            code = code * 16 + digit;
        }
        at += 4;
        return (char) code;
    }

    // The value of an ASCII hexadecimal digit, or -1 for any other character
    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    private void space() {
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
            at++;
        }
    }

    private boolean peek(char c) {
        if (at < text.length() && text.charAt(at) == c) {
            at++;
            return true;
        }
        return false;
    }

    private void expect(char c) {
        if (!peek(c)) {
            throw unexpected();
        }
    }

    private IllegalArgumentException unexpected() {
        return new IllegalArgumentException("Not JSON at character " + at);
    }
}
