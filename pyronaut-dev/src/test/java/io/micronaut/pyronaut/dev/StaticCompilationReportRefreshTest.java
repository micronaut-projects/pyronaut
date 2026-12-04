package io.micronaut.pyronaut.dev;

import io.micronaut.dev.compile.CompilationRequest;
import io.micronaut.dev.compile.CompilationResult;
import io.micronaut.dev.compile.SourceCompiler;
import io.micronaut.dev.compile.SourceKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticCompilationReportRefreshTest {

    @TempDir
    Path project;

    @Test
    void aReloadThatChangesTheOutcomeOfAFunctionRendersThePageAgain() throws Exception {
        Path report = project.resolve("__pyronaut__/reports/static-compilation/main");
        Path page = report.resolve("index.html");
        List<String> outcomes = new ArrayList<>(List.of("SKIPPED", "COMPILED"));
        // the Python annotation processor writes the decisions of each compilation where the options say
        DecisionsCompiler python = new DecisionsCompiler(report, outcomes);
        Map<SourceKind, SourceCompiler> compilers = new LinkedHashMap<>();
        compilers.put(SourceKind.PYTHON, python);
        compilers.put(SourceKind.JAVA, python);

        Map<SourceKind, SourceCompiler> refreshing = StaticCompilationReportRefresh.refreshingAfterCompilation(compilers);
        assertSame(refreshing.get(SourceKind.PYTHON), refreshing.get(SourceKind.JAVA), "a compiler of both languages is wrapped once");
        SourceCompiler compiler = refreshing.get(SourceKind.PYTHON);

        CompilationRequest request = request(List.of("-Amicronaut.python.compile.static=all", "-Amicronaut.python.compile.static.report=" + report));
        assertTrue(compiler.compile(request).isSuccess());
        assertTrue(Files.readString(page).contains("<span class=\"status-badge\">SKIPPED</span>"));

        // the change that makes the function compile
        assertTrue(compiler.compile(request).isSuccess());
        String html = Files.readString(page);
        assertTrue(html.contains("<span class=\"status-badge\">COMPILED</span>"), html);
        assertFalse(html.contains("<span class=\"status-badge\">SKIPPED</span>"));
    }

    @Test
    void aCompilationWithoutAReportDirectoryOrWithNothingToDoRendersNothing() throws Exception {
        Path report = project.resolve("report");
        Files.createDirectories(report);
        Files.writeString(report.resolve("decisions.jsonl"), decisions("COMPILED"));

        CompilationRequest unnamed = request(List.of("-Amicronaut.python.compile.static=all"));
        assertEquals(null, StaticCompilationReportRefresh.refresh(unnamed, success()));

        CompilationRequest named = request(List.of("-Amicronaut.python.compile.static.report=" + report));
        assertEquals(null, StaticCompilationReportRefresh.refresh(named, CompilationResult.nothingToDo()));
        assertFalse(Files.exists(report.resolve("index.html")));

        assertEquals(report.resolve("index.html"), StaticCompilationReportRefresh.refresh(named, success()));
    }

    @Test
    void aPageThatCannotBeRenderedLeavesTheResultOfTheCompilation() throws Exception {
        Path report = project.resolve("truncated");
        Files.createDirectories(report);
        // a line the processor did not finish writing
        Files.writeString(report.resolve("decisions.jsonl"), "{\"record\":\"plan\",\"mode\":\"all\"}\n{\"record\":\"dec");
        CompilationResult result = success();
        SourceCompiler compiler = StaticCompilationReportRefresh.refreshingAfterCompilation(Map.of(SourceKind.PYTHON, new FixedCompiler(result)))
            .get(SourceKind.PYTHON);

        assertSame(result, compiler.compile(request(List.of("-Amicronaut.python.compile.static.report=" + report))));
        assertFalse(Files.exists(report.resolve("index.html")));
    }

    private CompilationRequest request(List<String> options) {
        return new CompilationRequest(SourceKind.PYTHON, List.of(), Set.of(project.resolve("src/app.py")), Set.of(), false,
            List.of(), List.of(), project.resolve("classes"), project.resolve("generated"), options);
    }

    private static CompilationResult success() {
        return new CompilationResult(CompilationResult.Status.SUCCESS, List.of(), Set.of(), Set.of(), Duration.ZERO);
    }

    private static String decisions(String outcome) {
        return "{\"record\":\"plan\",\"mode\":\"all\",\"coverage\":\"incremental\"}\n"
            + "{\"record\":\"decision\",\"name\":\"OwnerService.find\",\"source\":\"src/app.py\",\"line\":3,\"column\":4,"
            + "\"outcome\":\"" + outcome + "\",\"scope\":\"MODE\",\"reasons\":[]}\n";
    }

    private record DecisionsCompiler(Path report, List<String> outcomes) implements SourceCompiler {

        @Override
        public Set<SourceKind> kinds() {
            return Set.of(SourceKind.PYTHON, SourceKind.JAVA);
        }

        @Override
        public CompilationResult compile(CompilationRequest request) {
            try {
                Files.createDirectories(report);
                Files.writeString(report.resolve("decisions.jsonl"), decisions(outcomes.removeFirst()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return success();
        }
    }

    private record FixedCompiler(CompilationResult result) implements SourceCompiler {

        @Override
        public Set<SourceKind> kinds() {
            return Set.of(SourceKind.PYTHON);
        }

        @Override
        public CompilationResult compile(CompilationRequest request) {
            return result;
        }
    }
}
