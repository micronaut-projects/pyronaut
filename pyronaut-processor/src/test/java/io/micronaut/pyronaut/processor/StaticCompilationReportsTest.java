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
        StaticCompilationReports.recordWritten(state, "main", report, null);
        assertTrue(Files.isRegularFile(state.resolve(StaticCompilationReports.RECORD_FILE)));

        StaticCompilationReports.clear(state, "test");
        assertTrue(Files.exists(report.resolve("decisions.jsonl")), "another pass's report is kept");
        assertTrue(Files.isRegularFile(state.resolve(StaticCompilationReports.RECORD_FILE)));

        Files.setPosixFilePermissions(report, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            StaticCompilationReports.clear(state, "main");
        } finally {
            Files.setPosixFilePermissions(report, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertTrue(Files.exists(report.resolve("decisions.jsonl")), "the decisions go last");
        assertTrue(Files.isRegularFile(state.resolve(StaticCompilationReports.RECORD_FILE)), "kept to try again");

        StaticCompilationReports.clear(state, "main");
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
        assertTrue(StaticCompilationReports.recordWritten(state, "main", report, before));
        StaticCompilationReports.clear(state, "main");

        assertFalse(Files.exists(state.resolve(StaticCompilationReports.RECORD_FILE)));
        assertTrue(Files.exists(report.resolve("decisions.jsonl")));
    }

    @Test
    void aReportThatCannotBeRecordedIsReported() throws Exception {
        Path report = Files.createDirectories(tempDir.resolve("report"));
        Files.writeString(report.resolve("decisions.jsonl"), "decisions\n", StandardCharsets.UTF_8);
        // the state directory cannot be created where a file is
        Path state = Files.writeString(tempDir.resolve("state"), "not a directory\n", StandardCharsets.UTF_8);

        assertFalse(StaticCompilationReports.recordWritten(state, "main", report, null));
    }

    @Test
    void aReportWrittenOverSinceIsKeptAndForgotten() throws Exception {
        Path state = tempDir.resolve("state");
        Path report = Files.createDirectories(tempDir.resolve("report"));
        Files.writeString(report.resolve("decisions.jsonl"), "first\n", StandardCharsets.UTF_8);
        StaticCompilationReports.recordWritten(state, "main", report, null);
        Files.writeString(report.resolve("decisions.jsonl"), "second\n", StandardCharsets.UTF_8);

        StaticCompilationReports.clear(state, "main");

        assertTrue(Files.exists(report.resolve("decisions.jsonl")));
        assertFalse(Files.exists(state.resolve(StaticCompilationReports.RECORD_FILE)));
    }
}
