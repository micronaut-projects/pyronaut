package io.micronaut.pyronaut.tui.commands;

import io.micronaut.python.cli.ui.UiController;
import io.micronaut.python.cli.ui.UiModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TuiJunitReportParserTest {

    @TempDir
    Path reports;

    @Test
    void summarizesTheSuitesOfAReport() throws Exception {
        Files.writeString(reports.resolve("junit.xml"), """
            <testsuites>
              <testsuite name="books" tests="4" failures="1" errors="1" skipped="1">
                <testcase classname="tests.test_books" name="test_list"/>
                <testcase classname="tests.test_books" name="test_create">
                  <failure message="assert 1 == 2">trace</failure>
                </testcase>
                <testcase classname="tests.test_books" name="test_delete">
                  <error>  broken pipe  </error>
                </testcase>
                <testcase classname="tests.test_books" name="test_later">
                  <skipped/>
                </testcase>
              </testsuite>
            </testsuites>
            """);
        UiController controller = new UiController();

        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, controller);

        assertEquals(4, summary.total());
        assertEquals(1, summary.passed());
        assertEquals(2, summary.failed());
        assertEquals(1, summary.skipped());
        assertEquals(List.of(
            new TuiJunitReportParser.TestCaseResult("tests.test_books", "test_list", UiModel.Status.PASSED, null),
            new TuiJunitReportParser.TestCaseResult("tests.test_books", "test_create", UiModel.Status.FAILED, "assert 1 == 2"),
            new TuiJunitReportParser.TestCaseResult("tests.test_books", "test_delete", UiModel.Status.FAILED, "broken pipe"),
            new TuiJunitReportParser.TestCaseResult("tests.test_books", "test_later", UiModel.Status.SKIPPED, null)
        ), summary.cases());
    }

    @Test
    void countsTheCasesOfASuiteThatGivesNoCounts() throws Exception {
        Files.writeString(reports.resolve("junit.xml"), """
            <testsuite tests="" failures="1.0" skipped="many">
              <testcase name="first"/>
              <testcase name="second"/>
            </testsuite>
            """);

        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, new UiController());

        assertEquals(2, summary.total());
        assertEquals(1, summary.failed());
        assertEquals(0, summary.skipped());
        assertEquals(1, summary.passed());
        assertEquals("", summary.cases().get(0).className());
    }

    @Test
    void cutsALongFailureMessage() throws Exception {
        String message = "x".repeat(500);
        Files.writeString(reports.resolve("junit.xml"), """
            <testsuite tests="1" failures="1">
              <testcase classname="Long" name="fails"><failure message="%s"/></testcase>
            </testsuite>
            """.formatted(message));

        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, new UiController());

        assertEquals(400, summary.cases().get(0).message().length());
    }

    @Test
    void aFailureWithoutAMessageHasNone() throws Exception {
        Files.writeString(reports.resolve("junit.xml"), """
            <testsuite tests="1" failures="1">
              <testcase classname="Quiet" name="fails"><failure>   </failure></testcase>
            </testsuite>
            """);

        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, new UiController());

        assertNull(summary.cases().get(0).message());
        assertEquals(UiModel.Status.FAILED, summary.cases().get(0).status());
    }

    @Test
    void aReportOfAnotherRootHasNoSuites() throws Exception {
        Files.writeString(reports.resolve("junit.xml"), "<results><testsuite tests=\"3\"/></results>");

        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, new UiController());

        assertEquals(0, summary.total());
        assertTrue(summary.cases().isEmpty());
    }

    @Test
    void noReportIsAnEmptySummary() {
        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, new UiController());

        assertEquals(0, summary.total());
        assertTrue(summary.cases().isEmpty());
    }

    @Test
    void aReportThatIsNoXmlIsReportedAndSummarizedAsEmpty() throws Exception {
        Files.writeString(reports.resolve("junit.xml"), "<testsuite");
        UiController controller = new UiController();

        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, controller);

        assertEquals(0, summary.total());
        assertTrue(controller.getLastNotification().message().startsWith("Failed parsing junit report"));
        assertEquals(UiModel.Severity.WARNING, controller.getLastNotification().severity());
    }

    @Test
    void aReportWithADoctypeIsRefused() throws Exception {
        Files.writeString(reports.resolve("junit.xml"), """
            <?xml version="1.0"?>
            <!DOCTYPE testsuite [<!ENTITY secret SYSTEM "file:///etc/passwd">]>
            <testsuite tests="1"><testcase name="&secret;"/></testsuite>
            """);
        UiController controller = new UiController();

        TuiJunitReportParser.ReportSummary summary = TuiJunitReportParser.summarizeReports(reports, controller);

        assertEquals(0, summary.total());
        assertTrue(controller.getLastNotification().message().startsWith("Failed parsing junit report"));
    }

    @Test
    void rendersTheCasesAsATreeOfTheirClasses() {
        UiController controller = new UiController();
        TuiJunitReportParser.ReportSummary summary = new TuiJunitReportParser.ReportSummary(3, 1, 1, 1, List.of(
            new TuiJunitReportParser.TestCaseResult("tests.test_books", "test_list", UiModel.Status.PASSED, null),
            new TuiJunitReportParser.TestCaseResult("tests.test_books", "test_create", UiModel.Status.FAILED, "assert 1 == 2"),
            new TuiJunitReportParser.TestCaseResult(null, null, UiModel.Status.SKIPPED, " ")
        ));

        TuiJunitReportParser.renderSummary(summary, reports, controller);

        assertFalse(controller.isTesting());
        assertEquals(Optional.of(new UiController.TestSummary(1, 1, 1, 0, 0)), controller.getLastTestSummary());
        UiModel.TestSuite tree = assertInstanceOf(UiModel.TestSuite.class, controller.getTestTree());
        assertEquals(List.of("tests.test_books", "tests"), tree.classes().stream().map(UiModel.TestClass::name).toList());
        UiModel.TestClass books = tree.classes().get(0);
        assertEquals(List.of("test_list", "test_create"), books.methods().stream().map(UiModel.TestMethod::name).toList());
        UiModel.TestMethod failed = books.methods().get(1);
        assertEquals(UiModel.Status.FAILED, failed.status());
        assertEquals(Optional.of("assert 1 == 2"), failed.failureMessage());
        assertTrue(failed.logs().contains("assert 1 == 2"));
        assertEquals("<unknown>", tree.classes().get(1).methods().get(0).name());
    }

    @Test
    void renderingNoCasesSaysThereWereNoReports() {
        UiController controller = new UiController();

        TuiJunitReportParser.renderSummary(new TuiJunitReportParser.ReportSummary(0, 0, 0, 0, List.of()), reports, controller);

        assertEquals("No test reports found under " + reports, controller.getLastNotification().message());
    }
}
