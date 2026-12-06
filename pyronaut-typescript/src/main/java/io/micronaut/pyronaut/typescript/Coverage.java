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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The lines of the TypeScript sources of a project that its tests ran. Each test file runs in an application of its
 * own, and each application writes which lines of the sources it ran, in the LCOV format, with a source by its path
 * below the source directory. The reports are added up here, for the sources of the application alone: one report
 * that editors and services read, {@code lcov.info}, with the sources by their paths in the project, and a table for
 * whoever ran the tests.
 */
final class Coverage {

    private final Map<String, Source> sources = new TreeMap<>();

    private Coverage() {
    }

    /**
     * @param reports the directory the applications of a run wrote their reports into
     * @return what they ran, added up: a line is run as often as the application that ran it most ran it, summed
     *     over the applications
     * @throws IOException if a report cannot be read
     */
    static Coverage read(Path reports) throws IOException {
        Coverage coverage = new Coverage();
        if (!Files.isDirectory(reports)) {
            return coverage;
        }
        try (Stream<Path> files = Files.list(reports)) {
            for (Path file : files.filter(file -> file.getFileName().toString().endsWith(".info")).sorted().toList()) {
                coverage.add(Files.readAllLines(file));
            }
        }
        return coverage;
    }

    // Functions that share a name in a source, as functions without one do, are told apart by the order they come
    // in: the n-th FN of a name in a record and its n-th FNDA are one function, which a report of the same source
    // has in the same place
    private void add(List<String> report) {
        Source current = null;
        Map<String, Integer> declared = new HashMap<>();
        Map<String, Integer> called = new HashMap<>();
        for (String line : report) {
            if (line.startsWith("SF:")) {
                current = sources.computeIfAbsent(normalizeSourcePath(line.substring(3).strip()), source -> new Source());
                declared.clear();
                called.clear();
            } else if (line.equals("end_of_record")) {
                current = null;
            } else if (current != null) {
                int comma = line.indexOf(',');
                if (line.startsWith("DA:") && comma > 0) {
                    int lineNumber = Integer.parseInt(line.substring(3, comma).strip());
                    int secondComma = line.indexOf(',', comma + 1);
                    String countToken = (secondComma > 0 ? line.substring(comma + 1, secondComma) : line.substring(comma + 1)).strip();
                    current.lines.merge(lineNumber, Long.parseLong(countToken), Long::sum);
                } else if (line.startsWith("FNDA:") && comma > 0) {
                    current.calls.merge(Source.function(line.substring(comma + 1), called), Long.parseLong(line.substring(5, comma).strip()), Long::sum);
                } else if (line.startsWith("FN:") && comma > 0) {
                    int startLine = Integer.parseInt(line.substring(3, comma).strip());
                    String namePart = line.substring(comma + 1);
                    int endComma = namePart.indexOf(',');
                    if (endComma > 0 && isDigits(namePart.substring(0, endComma).strip())) {
                        // LCOV 2.0 format: FN:<startLine>,<endLine>,<name>
                        namePart = namePart.substring(endComma + 1);
                    }
                    current.functions.putIfAbsent(Source.function(namePart, declared), startLine);
                }
            }
        }
    }

    private static String normalizeSourcePath(String raw) {
        return raw.replace('\\', '/');
    }

    private static boolean isDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Keeps the sources of one directory, and names them by their paths in the project.
     *
     * @param directory the directory of the sources of the application
     * @param project   the directory of the project
     * @return the coverage of the sources that are files of the directory: not that of the tests, and not that of
     *     a library the application has
     */
    Coverage of(Path directory, Path project) {
        Path normalizedDirectory = directory.toAbsolutePath().normalize();
        Path normalizedProject = project.toAbsolutePath().normalize();
        Coverage kept = new Coverage();
        sources.forEach((source, counted) -> {
            Path file = normalizedDirectory.resolve(source).normalize();
            if (file.startsWith(normalizedDirectory) && Files.isRegularFile(file) && !isTest(source)) {
                String relative = normalizedProject.relativize(file).toString().replace('\\', '/');
                kept.sources.computeIfAbsent(relative, ignored -> new Source()).mergeFrom(counted);
            }
        });
        return kept;
    }

    private static boolean isTest(String source) {
        return source.matches(".*\\.(?:test|spec)\\.[cm]?[jt]sx?");
    }

    boolean isEmpty() {
        return sources.isEmpty();
    }

    /**
     * @return the report, in the LCOV format
     */
    String lcov() {
        StringBuilder report = new StringBuilder();
        sources.forEach((source, counted) -> {
            report.append("TN:\nSF:").append(source).append('\n');
            counted.functions.forEach((function, line) -> report.append("FN:").append(line).append(',').append(Source.name(function)).append('\n'));
            counted.functions.keySet().forEach(function -> report.append("FNDA:").append(counted.calls.getOrDefault(function, 0L)).append(',').append(Source.name(function)).append('\n'));
            report.append("FNF:").append(counted.functions.size()).append('\n');
            report.append("FNH:").append(counted.functions.keySet().stream().filter(function -> counted.calls.getOrDefault(function, 0L) > 0).count()).append('\n');
            counted.lines.forEach((line, count) -> report.append("DA:").append(line).append(',').append(count).append('\n'));
            report.append("LF:").append(counted.lines.size()).append('\n').append("LH:").append(counted.run()).append('\n').append("end_of_record\n");
        });
        return report.toString();
    }

    /**
     * @param unloaded the sources of the application that no test loaded, by their paths in the project
     * @return a table of the sources: the share of the lines of each that ran, how many of how many, and the lines
     *     that did not; then the sources no test loaded, of which nothing is known but that; then all of it
     */
    String table(List<String> unloaded) {
        int width = Stream.concat(sources.keySet().stream(), unloaded.stream()).mapToInt(String::length).max().orElse(0);
        width = Math.max(width, "All sources that were loaded".length());
        StringBuilder table = new StringBuilder();
        long lines = 0;
        long run = 0;
        for (Map.Entry<String, Source> source : sources.entrySet()) {
            Source counted = source.getValue();
            lines += counted.lines.size();
            run += counted.run();
            table.append(row(width, source.getKey(), counted.run(), counted.lines.size(), counted.missed()));
        }
        for (String source : unloaded) {
            table.append(String.format(Locale.ROOT, "  %-" + width + "s  %6s  %9s  %s%n", source, "-", "", "loaded by no test"));
        }
        table.append(row(width, "All sources that were loaded", run, lines, ""));
        return table.toString();
    }

    private static String row(int width, String name, long run, long lines, String missed) {
        String share = lines == 0 ? "-" : String.format(Locale.ROOT, "%.1f%%", 100.0 * run / lines);
        return String.format(Locale.ROOT, "  %-" + width + "s  %6s  %9s  %s%n", name, share, run + "/" + lines, missed.isEmpty() ? "" : "not run: " + missed).stripTrailing() + System.lineSeparator();
    }

    private static final class Source {
        final Map<Integer, Long> lines = new TreeMap<>();
        final Map<String, Integer> functions = new LinkedHashMap<>();
        final Map<String, Long> calls = new LinkedHashMap<>();

        // the key of a function: its name, and how many of that name came before it in the record
        static String function(String name, Map<String, Integer> seen) {
            return name + '\0' + seen.merge(name, 1, Integer::sum);
        }

        static String name(String function) {
            return function.substring(0, function.lastIndexOf('\0'));
        }

        void mergeFrom(Source other) {
            other.lines.forEach((line, count) -> lines.merge(line, count, Long::sum));
            other.functions.forEach(functions::putIfAbsent);
            other.calls.forEach((fn, count) -> calls.merge(fn, count, Long::sum));
        }

        long run() {
            return lines.values().stream().filter(count -> count > 0).count();
        }

        // the lines that did not run, as ranges: 12-14, 20
        String missed() {
            List<String> ranges = new ArrayList<>();
            Integer from = null;
            Integer to = null;
            for (Map.Entry<Integer, Long> line : lines.entrySet()) {
                if (line.getValue() > 0) {
                    continue;
                }
                if (to != null && line.getKey() == to + 1) {
                    to = line.getKey();
                    continue;
                }
                if (from != null) {
                    ranges.add(from.equals(to) ? from.toString() : from + "-" + to);
                }
                from = line.getKey();
                to = from;
            }
            if (from != null) {
                ranges.add(from.equals(to) ? from.toString() : from + "-" + to);
            }
            return String.join(", ", ranges);
        }
    }
}
