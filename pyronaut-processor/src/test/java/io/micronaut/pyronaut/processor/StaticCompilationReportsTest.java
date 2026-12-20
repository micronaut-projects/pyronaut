package io.micronaut.pyronaut.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class StaticCompilationReportsTest {

    private static final List<String> REPORT_FILES = List.of("decisions.jsonl", "summary.txt", "index.html");

    @TempDir
    Path tempDir;

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "a read-only directory is how a removal is made to fail")
    void aReportThatCannotBeRemovedStaysRecordedForTheNextPass() throws Exception {
        Path state = tempDir.resolve("state");
        Path report = Files.createDirectories(tempDir.resolve("report/main"));
        for (String file : REPORT_FILES) {
            Files.writeString(report.resolve(file), file, StandardCharsets.UTF_8);
        }
        StaticCompilationReports.recordWritten(tempDir, state, "main", report, null);
        assertTrue(Files.isRegularFile(state.resolve(StaticCompilationReports.RECORD_FILE)));

        StaticCompilationReports.clear(tempDir, state, "test");
        assertTrue(Files.exists(report.resolve("decisions.jsonl")), "another pass's report is kept");
        assertTrue(Files.isRegularFile(state.resolve(StaticCompilationReports.RECORD_FILE)));

        Files.setPosixFilePermissions(report, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            // a process running as root can still remove entries from a read-only directory
            assumeFalse(Files.isWritable(report), "the report directory cannot be made read-only for this user");
            StaticCompilationReports.clear(tempDir, state, "main");
        } finally {
            Files.setPosixFilePermissions(report, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertTrue(Files.exists(report.resolve("decisions.jsonl")), "the decisions go last");
        assertTrue(Files.isRegularFile(state.resolve(StaticCompilationReports.RECORD_FILE)), "kept to try again");

        StaticCompilationReports.clear(tempDir, state, "main");
        for (String file : REPORT_FILES) {
            assertFalse(Files.exists(report.resolve(file)), file);
        }
        assertFalse(Files.exists(state.resolve(StaticCompilationReports.RECORD_FILE)));
    }

    @Test
    void decisionsTheCompilationLeftAsTheyWereAreNotRecorded() throws Exception {
        Path state = tempDir.resolve("state");
        Path report = Files.createDirectories(tempDir.resolve("report"));
        Files.writeString(report.resolve("decisions.jsonl"), "another pass's\n", StandardCharsets.UTF_8);
        StaticCompilationReports.DecisionsState before = StaticCompilationReports.stateOf(report);

        // a compilation that compiled nothing statically
        assertTrue(StaticCompilationReports.recordWritten(tempDir, state, "main", report, before));
        StaticCompilationReports.clear(tempDir, state, "main");

        assertFalse(Files.exists(state.resolve(StaticCompilationReports.RECORD_FILE)));
        assertTrue(Files.exists(report.resolve("decisions.jsonl")));
    }

    @Test
    void aReportThatCannotBeRecordedIsReported() throws Exception {
        Path report = Files.createDirectories(tempDir.resolve("report"));
        Files.writeString(report.resolve("decisions.jsonl"), "decisions\n", StandardCharsets.UTF_8);
        // the state directory cannot be created where a file is
        Path state = Files.writeString(tempDir.resolve("state"), "not a directory\n", StandardCharsets.UTF_8);

        assertFalse(StaticCompilationReports.recordWritten(tempDir, state, "main", report, null));
    }

    @Test
    void aFileReplacedSinceTheCompilationIsKept() throws Exception {
        Path state = tempDir.resolve("state");
        Path report = Files.createDirectories(tempDir.resolve("report"));
        for (String file : REPORT_FILES) {
            Files.writeString(report.resolve(file), file, StandardCharsets.UTF_8);
        }
        StaticCompilationReports.recordWritten(tempDir, state, "main", report, null);
        // another tool writes its own page there
        Files.writeString(report.resolve("index.html"), "another tool's page\n", StandardCharsets.UTF_8);

        StaticCompilationReports.clear(tempDir, state, "main");

        assertTrue(Files.exists(report.resolve("index.html")), "the replaced page is kept");
        assertFalse(Files.exists(report.resolve("decisions.jsonl")));
        assertFalse(Files.exists(report.resolve("summary.txt")));
        assertFalse(Files.exists(state.resolve(StaticCompilationReports.RECORD_FILE)));
    }

    @Test
    void aPageRenderedAgainForTheReportIsRemovedWithIt() throws Exception {
        Path state = tempDir.resolve("state");
        Path report = Files.createDirectories(tempDir.resolve("report"));
        Files.writeString(report.resolve("decisions.jsonl"), "decisions\n", StandardCharsets.UTF_8);
        StaticCompilationReports.recordWritten(tempDir, state, "main", report, null);
        // a build that found the sources unchanged renders the missing page
        Files.writeString(report.resolve("index.html"), "page\n", StandardCharsets.UTF_8);
        assertTrue(StaticCompilationReports.recordPage(tempDir, state, "test", report), "another pass's page needs no record");
        assertTrue(StaticCompilationReports.recordPage(tempDir, state, "main", report));

        StaticCompilationReports.clear(tempDir, state, "main");

        assertFalse(Files.exists(report.resolve("index.html")));
        assertFalse(Files.exists(report.resolve("decisions.jsonl")));
    }

    @Test
    void aCopyOfTheProjectRemovesItsOwnReportsAndNotTheOriginalsOutsideIt() throws Exception {
        Path original = Files.createDirectories(tempDir.resolve("original"));
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Path inside = Files.createDirectories(original.resolve("reports/main"));
        for (Path report : List.of(inside, outside)) {
            Files.writeString(report.resolve("decisions.jsonl"), "decisions\n", StandardCharsets.UTF_8);
            StaticCompilationReports.recordWritten(original, original.resolve("__pyronaut__"), "main", report, null);
        }
        // the project copied with its state, and built there
        Path copy = tempDir.resolve("copy");
        try (var paths = Files.walk(original)) {
            for (Path path : paths.toList()) {
                Path target = copy.resolve(original.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(path, target);
                }
            }
        }

        StaticCompilationReports.clear(copy, copy.resolve("__pyronaut__"), "main");

        assertFalse(Files.exists(copy.resolve("reports/main/decisions.jsonl")), "the copy's own report is removed");
        assertTrue(Files.exists(inside.resolve("decisions.jsonl")), "the original's report is kept");
        assertTrue(Files.exists(outside.resolve("decisions.jsonl")), "a report outside the project is the original's");
        assertFalse(Files.exists(copy.resolve("__pyronaut__").resolve(StaticCompilationReports.RECORD_FILE)));

        StaticCompilationReports.clear(original, original.resolve("__pyronaut__"), "main");
        assertFalse(Files.exists(inside.resolve("decisions.jsonl")));
        assertFalse(Files.exists(outside.resolve("decisions.jsonl")));
    }

    @Test
    void aReportInTheProjectDirectoryItselfIsRemoved() throws Exception {
        Path state = tempDir.resolve("__pyronaut__");
        Files.writeString(tempDir.resolve("decisions.jsonl"), "decisions\n", StandardCharsets.UTF_8);
        StaticCompilationReports.recordWritten(tempDir, state, "main", tempDir, null);

        StaticCompilationReports.clear(tempDir, state, "main");

        assertFalse(Files.exists(tempDir.resolve("decisions.jsonl")));
    }

    @Test
    void aReportWrittenOverSinceIsKeptAndForgotten() throws Exception {
        Path state = tempDir.resolve("state");
        Path report = Files.createDirectories(tempDir.resolve("report"));
        Files.writeString(report.resolve("decisions.jsonl"), "first\n", StandardCharsets.UTF_8);
        StaticCompilationReports.recordWritten(tempDir, state, "main", report, null);
        Files.writeString(report.resolve("decisions.jsonl"), "second\n", StandardCharsets.UTF_8);

        StaticCompilationReports.clear(tempDir, state, "main");

        assertTrue(Files.exists(report.resolve("decisions.jsonl")));
        assertFalse(Files.exists(state.resolve(StaticCompilationReports.RECORD_FILE)));
    }
}
