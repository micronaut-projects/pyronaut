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
import java.util.List;

/**
 * The static compilation reports the processor's compilations wrote, kept beside its other state so that a pass that
 * has no sources any more removes the report of its own earlier compilation, wherever that was written, and nothing
 * else: not a report another pass wrote to the same directory since, nor files of the same names that the processor
 * never wrote.
 *
 * <p>Each line of the record names the pass, the SHA-256 of the {@code decisions.jsonl} its compilation wrote and the
 * report directory, which is the key: the pass that wrote a directory last owns it.</p>
 */
final class StaticCompilationReports {

    static final String RECORD_FILE = "static-compilation-reports";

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
     * Records the report a compilation of a pass wrote. A compilation that left the decisions as they were, as it
     * compiled nothing statically, leaves the record as it is.
     *
     * @param stateDirectory  The directory of the processor's state
     * @param pass            The pass, {@code main} or {@code test}
     * @param reportDirectory The report directory the pass's options name, or {@code null} when they name none
     * @param before          The decisions in the directory before the compilation, as {@link #stateOf} read them
     * @return Whether the record holds what the compilation wrote: {@code false} when it could not be written
     */
    static boolean recordWritten(Path stateDirectory, String pass, Path reportDirectory, DecisionsState before) {
        if (reportDirectory == null) {
            return true;
        }
        Path directory = reportDirectory.toAbsolutePath().normalize();
        DecisionsState after = stateOf(directory);
        if (after == null || after.equals(before)) {
            return true;
        }
        try {
            List<Entry> entries = new ArrayList<>(read(stateDirectory));
            entries.removeIf(entry -> entry.directory().equals(directory));
            entries.add(new Entry(pass, after.digest(), directory));
            write(stateDirectory, entries);
            return true;
        } catch (IOException e) {
            System.err.println("Unable to record the static compilation report in " + directory + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Removes the reports the earlier compilations of a pass that has no sources now wrote, so that they are not shown
     * as the current ones. A report whose decisions changed since, as another compilation wrote the directory, is kept;
     * a file that cannot be removed is reported, and its report stays recorded so that the next pass tries again.
     *
     * @param stateDirectory The directory of the processor's state
     * @param pass           The pass, {@code main} or {@code test}
     */
    static void clear(Path stateDirectory, String pass) {
        List<Entry> entries;
        try {
            entries = read(stateDirectory);
        } catch (IOException e) {
            System.err.println("Unable to read the record of the static compilation reports in " + stateDirectory + ": " + e.getMessage());
            return;
        }
        List<Entry> kept = new ArrayList<>();
        for (Entry entry : entries) {
            if (!entry.pass().equals(pass) || !clear(entry)) {
                kept.add(entry);
            }
        }
        if (kept.size() == entries.size()) {
            return;
        }
        try {
            write(stateDirectory, kept);
        } catch (IOException e) {
            System.err.println("Unable to record the static compilation reports in " + stateDirectory + ": " + e.getMessage());
        }
    }

    /**
     * @return Whether the entry is settled: its report removed, or no longer the one the pass wrote
     */
    private static boolean clear(Entry entry) {
        Path decisions = entry.directory().resolve(StaticCompilationDecisions.DECISIONS_FILE);
        try {
            if (!entry.digest().equals(digest(decisions))) {
                return true;
            }
        } catch (IOException e) {
            System.err.println("Unable to read the static compilation report " + decisions + ": " + e.getMessage());
            return false;
        }
        for (String file : REPORT_FILES) {
            Path stale = entry.directory().resolve(file);
            try {
                Files.deleteIfExists(stale);
            } catch (IOException e) {
                System.err.println("Unable to remove the static compilation report " + stale + " of an earlier compilation: " + e.getMessage());
                return false;
            }
        }
        return true;
    }

    private static List<Entry> read(Path stateDirectory) throws IOException {
        Path record = stateDirectory.resolve(RECORD_FILE);
        if (!Files.isRegularFile(record)) {
            return List.of();
        }
        List<Entry> entries = new ArrayList<>();
        for (String line : Files.readAllLines(record, StandardCharsets.UTF_8)) {
            String[] fields = line.split("\t", 3);
            if (fields.length == 3 && !fields[2].isEmpty()) {
                entries.add(new Entry(fields[0], fields[1], Path.of(fields[2])));
            }
        }
        return entries;
    }

    private static void write(Path stateDirectory, List<Entry> entries) throws IOException {
        Path record = stateDirectory.resolve(RECORD_FILE);
        if (entries.isEmpty()) {
            Files.deleteIfExists(record);
            return;
        }
        Files.createDirectories(stateDirectory);
        List<String> lines = entries.stream()
            .map(entry -> entry.pass() + "\t" + entry.digest() + "\t" + entry.directory())
            .toList();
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

    private record Entry(String pass, String digest, Path directory) {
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
