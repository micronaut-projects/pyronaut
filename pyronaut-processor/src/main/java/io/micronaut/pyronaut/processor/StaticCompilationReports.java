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
package io.micronaut.pyronaut.processor;

import io.micronaut.pyronaut.processor.report.StaticCompilationDecisions;
import io.micronaut.pyronaut.processor.report.StaticCompilationReportPage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The static compilation reports the processor's compilations wrote, kept beside its other state so that a pass that
 * has no sources any more removes the report of its own earlier compilation, wherever that was written, and nothing
 * else: not a report another pass wrote to the same directory since, nor a file that was replaced since or that the
 * processor never wrote.
 *
 * <p>The first line of the record names the project directory. Each other line names the pass, the SHA-256 of each
 * file of the report its compilation wrote and the report directory, which is the key: the pass that wrote a directory
 * last owns it. A directory inside the project is recorded relative to it, so that a copy of the project removes its
 * own reports; one outside it is only removed from the project that recorded it.</p>
 */
final class StaticCompilationReports {

    static final String RECORD_FILE = "static-compilation-reports";

    private static final String ROOT = "root";

    /**
     * The files of a report, the decisions last: they identify the report, so a removal that fails part way is tried
     * again by the next pass without sources.
     */
    private static final List<String> REPORT_FILES = List.of(
        StaticCompilationSummary.SUMMARY_FILE,
        StaticCompilationReportPage.PAGE_FILE,
        StaticCompilationDecisions.DECISIONS_FILE
    );

    private StaticCompilationReports() {
    }

    /**
     * The decisions in a report directory before a compilation, to tell whether the compilation wrote them.
     *
     * @param reportDirectory The report directory the pass's options name, or {@code null} when they name none
     * @return The state of the decisions, or {@code null} when there are none or they cannot be read
     */
    static DecisionsState stateOf(Path reportDirectory) {
        if (reportDirectory == null) {
            return null;
        }
        Path decisions = reportDirectory.resolve(StaticCompilationDecisions.DECISIONS_FILE);
        try {
            String digest = digest(decisions);
            return digest == null ? null : new DecisionsState(digest, Files.getLastModifiedTime(decisions), Files.size(decisions));
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Records the report a compilation of a pass wrote, its page included. A compilation that left the decisions as
     * they were, as it compiled nothing statically, leaves the record as it is.
     *
     * @param projectDirectory The project directory
     * @param stateDirectory   The directory of the processor's state
     * @param pass             The pass, {@code main} or {@code test}
     * @param reportDirectory  The report directory the pass's options name, or {@code null} when they name none
     * @param before           The decisions in the directory before the compilation, as {@link #stateOf} read them
     * @return Whether the record holds what the compilation wrote: {@code false} when it could not be written
     */
    static boolean recordWritten(Path projectDirectory,
                                 Path stateDirectory,
                                 String pass,
                                 Path reportDirectory,
                                 DecisionsState before) {
        if (reportDirectory == null) {
            return true;
        }
        Path directory = reportDirectory.toAbsolutePath().normalize();
        DecisionsState after = stateOf(directory);
        if (after == null || after.equals(before)) {
            return true;
        }
        Path root = projectDirectory.toAbsolutePath().normalize();
        try {
            List<Entry> entries = new ArrayList<>(read(root, stateDirectory));
            entries.removeIf(entry -> entry.foreign() || entry.directory().equals(directory));
            entries.add(new Entry(pass, digests(directory), directory, false));
            write(root, stateDirectory, entries);
            return true;
        } catch (IOException e) {
            System.err.println("Unable to record the static compilation report in " + directory + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Records the page a pass rendered again for the report of its last compilation, when the pass still owns that
     * report, so that it is removed with the report.
     *
     * @param projectDirectory The project directory
     * @param stateDirectory   The directory of the processor's state
     * @param pass             The pass, {@code main} or {@code test}
     * @param reportDirectory  The report directory of the page
     * @return Whether the record holds the page, or does not need to: {@code false} when it could not be written
     */
    static boolean recordPage(Path projectDirectory, Path stateDirectory, String pass, Path reportDirectory) {
        Path directory = reportDirectory.toAbsolutePath().normalize();
        Path root = projectDirectory.toAbsolutePath().normalize();
        try {
            List<Entry> entries = new ArrayList<>(read(root, stateDirectory));
            for (int index = 0; index < entries.size(); index++) {
                Entry entry = entries.get(index);
                if (entry.pass().equals(pass) && !entry.foreign() && entry.directory().equals(directory)
                    && entry.matches(StaticCompilationDecisions.DECISIONS_FILE)) {
                    Map<String, String> digests = new LinkedHashMap<>(entry.digests());
                    String page = digest(directory.resolve(StaticCompilationReportPage.PAGE_FILE));
                    if (page != null) {
                        digests.put(StaticCompilationReportPage.PAGE_FILE, page);
                    }
                    entries.set(index, new Entry(pass, digests, directory, false));
                    write(root, stateDirectory, entries);
                    return true;
                }
            }
            return true;
        } catch (IOException e) {
            System.err.println("Unable to record the static compilation report page in " + directory + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Removes the reports the earlier compilations of a pass that has no sources now wrote, so that they are not shown
     * as the current ones. A report whose decisions changed since, as another compilation wrote the directory, is kept,
     * and so is each file replaced since; a file that cannot be removed is reported, and its report stays recorded so
     * that the next pass tries again.
     *
     * @param projectDirectory The project directory
     * @param stateDirectory   The directory of the processor's state
     * @param pass             The pass, {@code main} or {@code test}
     */
    static void clear(Path projectDirectory, Path stateDirectory, String pass) {
        Path root = projectDirectory.toAbsolutePath().normalize();
        List<Entry> entries;
        try {
            entries = read(root, stateDirectory);
        } catch (IOException e) {
            System.err.println("Unable to read the record of the static compilation reports in " + stateDirectory + ": " + e.getMessage());
            return;
        }
        List<Entry> kept = new ArrayList<>();
        for (Entry entry : entries) {
            // a directory outside the project that another checkout recorded is that checkout's
            boolean settled = entry.foreign() || entry.pass().equals(pass) && clear(entry);
            if (!settled) {
                kept.add(entry);
            }
        }
        if (kept.size() == entries.size()) {
            return;
        }
        try {
            write(root, stateDirectory, kept);
        } catch (IOException e) {
            System.err.println("Unable to record the static compilation reports in " + stateDirectory + ": " + e.getMessage());
        }
    }

    /**
     * @return Whether the entry is settled: the files of its report that are as the compilation left them removed, or
     *     the report no longer the one the pass wrote
     */
    private static boolean clear(Entry entry) {
        Path current = entry.directory().resolve(StaticCompilationDecisions.DECISIONS_FILE);
        try {
            if (!entry.matches(StaticCompilationDecisions.DECISIONS_FILE)) {
                return true;
            }
            for (String file : REPORT_FILES) {
                current = entry.directory().resolve(file);
                if (entry.matches(file)) {
                    Files.delete(current);
                }
            }
            return true;
        } catch (IOException e) {
            System.err.println("Unable to remove the static compilation report " + current + " of an earlier compilation: " + e.getMessage());
            return false;
        }
    }

    private static Map<String, String> digests(Path directory) throws IOException {
        Map<String, String> digests = new LinkedHashMap<>();
        for (String file : REPORT_FILES) {
            String digest = digest(directory.resolve(file));
            if (digest != null) {
                digests.put(file, digest);
            }
        }
        return digests;
    }

    private static List<Entry> read(Path root, Path stateDirectory) throws IOException {
        Path record = stateDirectory.resolve(RECORD_FILE);
        if (!Files.isRegularFile(record)) {
            return List.of();
        }
        Path recordedRoot = null;
        List<Entry> entries = new ArrayList<>();
        for (String line : Files.readAllLines(record, StandardCharsets.UTF_8)) {
            String[] fields = line.split("\t", 3);
            if (fields.length == 2 && ROOT.equals(fields[0])) {
                recordedRoot = Path.of(fields[1]);
            } else if (fields.length == 3 && !fields[2].isEmpty()) {
                Path directory = Path.of(fields[2]);
                boolean foreign = directory.isAbsolute() && !root.equals(recordedRoot);
                entries.add(new Entry(fields[0], parseDigests(fields[1]), root.resolve(directory).normalize(), foreign));
            }
        }
        return entries;
    }

    private static Map<String, String> parseDigests(String field) {
        Map<String, String> digests = new LinkedHashMap<>();
        for (String pair : field.split(";")) {
            int separator = pair.indexOf(':');
            if (separator > 0) {
                digests.put(pair.substring(0, separator), pair.substring(separator + 1));
            }
        }
        return digests;
    }

    private static void write(Path root, Path stateDirectory, List<Entry> entries) throws IOException {
        Path record = stateDirectory.resolve(RECORD_FILE);
        if (entries.isEmpty()) {
            Files.deleteIfExists(record);
            return;
        }
        Files.createDirectories(stateDirectory);
        List<String> lines = new ArrayList<>();
        lines.add(ROOT + "\t" + root);
        for (Entry entry : entries) {
            StringBuilder digests = new StringBuilder();
            entry.digests().forEach((file, digest) -> digests.append(digests.isEmpty() ? "" : ";").append(file).append(':').append(digest));
            String directory = entry.directory().startsWith(root) ? root.relativize(entry.directory()).toString() : entry.directory().toString();
            // the project directory itself relativizes to an empty path
            lines.add(entry.pass() + "\t" + digests + "\t" + (directory.isEmpty() ? "." : directory));
        }
        Path temporary = Files.createTempFile(stateDirectory, RECORD_FILE, ".tmp");
        try {
            Files.write(temporary, lines, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, record, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, record, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String digest(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * A report a compilation wrote.
     *
     * @param pass      The pass that wrote it
     * @param digests   The SHA-256 of each of its files, by name
     * @param directory The report directory
     * @param foreign   Whether another checkout recorded it outside its project, so that it is not this project's
     */
    private record Entry(String pass, Map<String, String> digests, Path directory, boolean foreign) {

        /**
         * @param file The name of a file of the report
         * @return Whether the file is as the compilation left it
         * @throws IOException When the file cannot be read
         */
        boolean matches(String file) throws IOException {
            String recorded = digests.get(file);
            return recorded != null && recorded.equals(digest(directory.resolve(file)));
        }
    }

    /**
     * The decisions file of a report directory, as a compilation found or left it.
     *
     * @param digest       The SHA-256 of the file
     * @param lastModified When it was last written
     * @param size         Its size
     */
    record DecisionsState(String digest, FileTime lastModified, long size) {
    }
}
