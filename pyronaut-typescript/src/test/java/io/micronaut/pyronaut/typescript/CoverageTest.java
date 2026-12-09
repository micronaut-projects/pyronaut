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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoverageTest {

    @TempDir
    Path project;

    @Test
    void theReportsOfTheApplicationsOfARunAreAddedUpForTheSourcesOfTheApplication() throws IOException {
        Path sources = Files.createDirectories(project.resolve("src/shop"));
        Files.writeString(sources.resolve("orders.ts"), "export class Orders {\n}\n");
        Files.writeString(sources.resolve("prices.ts"), "export class Prices {\n}\n");
        Files.writeString(sources.resolve("unused.ts"), "export class Unused {\n}\n");
        Path reports = Files.createDirectories(project.resolve(".micronaut/coverage"));
        // the application of one test file ran the first method of the orders, and that of another the second
        Files.writeString(reports.resolve("coverage-1.info"), """
            TN:
            SF:shop/orders.ts
            FN:3,place
            FN:8,cancel
            FNDA:1,place
            FNDA:0,cancel
            FNF:2
            FNH:1
            DA:3,1
            DA:4,1
            DA:8,0
            DA:9,0
            DA:10,0
            DA:14,0
            LF:6
            LH:2
            end_of_record
            TN:
            SF:shop/orders.test.ts
            DA:1,1
            LF:1
            LH:1
            end_of_record
            """);
        Files.writeString(reports.resolve("coverage-2.info"), """
            TN:
            SF:shop/orders.ts
            FN:3,place
            FN:8,cancel
            FNDA:0,place
            FNDA:1,cancel
            DA:3,0
            DA:4,0
            DA:8,1
            DA:9,1
            DA:10,0
            DA:14,0
            end_of_record
            TN:
            SF:shop/prices.ts
            DA:2,1
            end_of_record
            TN:
            SF:shared/audit.ts
            DA:2,1
            end_of_record
            """);
        // what is no report, as what an engine that did not close left, is not read
        Files.writeString(reports.resolve("engine-3.javascript"), "SF:/shop/orders.js\nDA:1,1\n");

        Coverage coverage = Coverage.read(reports).of(project.resolve("src"), project);

        // the sources by their paths in the project: not the test file, and not the source of a library
        assertEquals("""
            TN:
            SF:src/shop/orders.ts
            FN:3,place
            FN:8,cancel
            FNDA:1,place
            FNDA:1,cancel
            FNF:2
            FNH:2
            DA:3,1
            DA:4,1
            DA:8,1
            DA:9,1
            DA:10,0
            DA:14,0
            LF:6
            LH:4
            end_of_record
            TN:
            SF:src/shop/prices.ts
            FNF:0
            FNH:0
            DA:2,1
            LF:1
            LH:1
            end_of_record
            """, coverage.lcov());
        assertTrue(coverage.loaded("src/shop/orders.ts"));
        assertFalse(coverage.loaded("src/shop/unused.ts"));
        assertFalse(coverage.loaded("shop/orders.ts"));
        List<String> table = coverage.table(List.of("src/shop/unused.ts")).lines().toList();
        assertEquals(4, table.size(), table.toString());
        assertTrue(table.get(0).matches("  src/shop/orders\\.ts\\s+66\\.7%\\s+4/6\\s+not run: 10, 14"), table.get(0));
        assertTrue(table.get(1).matches("  src/shop/prices\\.ts\\s+100\\.0%\\s+1/1"), table.get(1));
        assertTrue(table.get(2).matches("  src/shop/unused\\.ts\\s+-\\s+loaded by no test"), table.get(2));
        assertTrue(table.get(3).matches("  All sources that were loaded\\s+71\\.4%\\s+5/7"), table.get(3));
        assertFalse(coverage.isEmpty());
        assertTrue(Coverage.read(project.resolve("none")).isEmpty());
    }

    @Test
    void functionsThatShareANameAreCountedEachByItself() throws IOException {
        Path sources = Files.createDirectories(project.resolve("src"));
        Files.writeString(sources.resolve("hooks.ts"), "export const a = () => 1;\nexport const b = () => 2;\n");
        Path reports = Files.createDirectories(project.resolve(".micronaut/coverage"));
        // two functions without a name, the first run by one test file and neither by the other
        String report = """
            TN:
            SF:hooks.ts
            FN:1,<anonymous>
            FN:2,<anonymous>
            FNDA:%d,<anonymous>
            FNDA:0,<anonymous>
            DA:1,%d
            DA:2,0
            end_of_record
            """;
        Files.writeString(reports.resolve("coverage-1.info"), report.formatted(3, 3));
        Files.writeString(reports.resolve("coverage-2.info"), report.formatted(0, 0));

        String lcov = Coverage.read(reports).of(sources, project).lcov();

        assertTrue(lcov.contains("FN:1,<anonymous>\nFN:2,<anonymous>\nFNDA:3,<anonymous>\nFNDA:0,<anonymous>\nFNF:2\nFNH:1\n"), lcov);
    }

    @Test
    void coverageIsOfOneRunAndAffectedTestsOfAWatchedOne() {
        MicronautMain.Options counted = MicronautMain.Options.parse(new String[] {"test", "--coverage", "test/shop"});
        assertTrue(counted.coverage());
        assertEquals(List.of("test/shop"), counted.selected());
        assertTrue(MicronautMain.Options.parse(new String[] {"test", "--watch", "--all"}).all());
        assertFalse(MicronautMain.Options.parse(new String[] {"test", "--watch"}).all());
        assertEquals("--coverage is for one run of the tests: leave out --watch",
            assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"test", "--coverage", "--watch"})).getMessage());
        assertEquals("--all says what --watch runs after an edit: without --watch every test runs",
            assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"test", "--all"})).getMessage());
        assertEquals("--coverage is an option of the test command",
            assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"build", "--coverage"})).getMessage());
    }

    @Test
    void handlesLcov2ChecksumsDuplicateNormalizedPathsAndAllTestExtensions() throws IOException {
        Path sources = Files.createDirectories(project.resolve("src/shop"));
        Files.writeString(sources.resolve("orders.ts"), "export class Orders {}\n");
        Files.writeString(sources.resolve("orders.test.mts"), "test\n");
        Files.writeString(sources.resolve("orders.spec.tsx"), "test\n");
        Path reports = Files.createDirectories(project.resolve(".micronaut/coverage"));
        Files.writeString(reports.resolve("coverage-1.info"), """
            TN:
            SF:shop/orders.ts
            FN:1,5,place
            FNDA:1,place
            DA:1,1,abc123
            end_of_record
            TN:
            SF:./shop/../shop/orders.ts
            DA:1,2,def456
            end_of_record
            TN:
            SF:shop/orders.test.mts
            DA:1,1
            end_of_record
            TN:
            SF:shop/orders.spec.tsx
            DA:1,1
            end_of_record
            """);

        Coverage coverage = Coverage.read(reports).of(project.resolve("src"), project);
        String lcov = coverage.lcov();
        assertTrue(lcov.contains("FN:1,place"), lcov);
        assertTrue(lcov.contains("DA:1,3"), lcov);
        assertFalse(lcov.contains("orders.test.mts"), lcov);
        assertFalse(lcov.contains("orders.spec.tsx"), lcov);
    }

    @Test
    void whatIsNoRecordOfASourceIsLeftOutAndTheLinesThatDidNotRunAreSaidAsRanges() throws IOException {
        Path sources = Files.createDirectories(project.resolve("src"));
        Files.writeString(sources.resolve("orders.ts"), "export class Orders {}\n");
        Path reports = Files.createDirectories(project.resolve(".micronaut/coverage"));
        // a line before any source, lines without a count, and one after the record ended count for nothing
        Files.writeString(reports.resolve("coverage-1.info"), """
            DA:1,5
            TN:
            SF:orders.ts
            DA:1
            FN:
            FNDA:
            DA:1,1
            DA:2,0
            DA:3,0
            DA:5,0
            DA:7,1
            DA:8,0
            end_of_record
            DA:2,9
            """);
        // a file that is no report
        Files.writeString(reports.resolve("notes.txt"), "DA:7,1\n");

        Coverage coverage = Coverage.read(reports).of(sources, project);

        assertEquals("""
            TN:
            SF:src/orders.ts
            FNF:0
            FNH:0
            DA:1,1
            DA:2,0
            DA:3,0
            DA:5,0
            DA:7,1
            DA:8,0
            LF:6
            LH:2
            end_of_record
            """, coverage.lcov());
        String table = coverage.table(List.of("src/unused.ts"));
        assertTrue(table.contains("src/orders.ts"), table);
        assertTrue(table.contains("33.3%        2/6  not run: 2-3, 5, 8"), table);
        assertTrue(table.contains("src/unused.ts                      -             loaded by no test"), table);
        assertTrue(table.contains("All sources that were loaded   33.3%        2/6"), table);
    }

    @Test
    void aDirectoryWithoutReportsHasNothingRun() throws IOException {
        Coverage coverage = Coverage.read(project.resolve("none"));

        assertTrue(coverage.isEmpty());
        assertEquals("", coverage.lcov());
        assertEquals("  All sources that were loaded       -        0/0" + System.lineSeparator(), coverage.table(List.of()));
    }

    @Test
    void theRunOfTheTestsWritesTheReportOfTheSourcesAndSaysWhichNoTestLoaded() throws IOException {
        Path sources = Files.createDirectories(project.resolve("src/shop"));
        Files.writeString(sources.resolve("orders.ts"), "export class Orders {}\n");
        Files.writeString(sources.resolve("unused.ts"), "export class Unused {}\n");
        Files.writeString(sources.resolve("types.d.ts"), "export type Id = string;\n");
        Files.writeString(sources.resolve("orders.test.ts"), "test\n");
        Files.writeString(sources.resolve("orders.spec.ts"), "test\n");
        Files.writeString(sources.resolve("README.md"), "read me\n");
        Path counted = Files.createDirectories(project.resolve(".micronaut/coverage/run-1"));
        Files.writeString(counted.resolve("coverage-1.info"), """
            TN:
            SF:shop/orders.ts
            DA:1,1
            end_of_record
            """);

        String said = DevAndTestRunner.coverage(counted, project.resolve("src"), project);

        assertEquals("""
            TN:
            SF:src/shop/orders.ts
            FNF:0
            FNH:0
            DA:1,1
            LF:1
            LH:1
            end_of_record
            """, Files.readString(project.resolve("coverage/lcov.info")));
        assertTrue(said.contains("Lines of the TypeScript sources that the tests ran"), said);
        assertTrue(said.contains("src/shop/orders.ts"), said);
        // a declaration, a test and what is no TypeScript are no sources a test could run
        assertTrue(said.contains("src/shop/unused.ts"), said);
        assertFalse(said.contains("types.d.ts"), said);
        assertFalse(said.contains("orders.test.ts"), said);
        assertFalse(said.contains("orders.spec.ts"), said);
        assertFalse(said.contains("README.md"), said);
        assertTrue(said.contains("Written to " + Path.of("coverage", "lcov.info")), said);
    }

    @Test
    void aRunThatRanNoSourceRemovesTheReportOfAnEarlierOne() throws IOException {
        Files.createDirectories(project.resolve("src"));
        Path earlier = Files.createDirectories(project.resolve("coverage")).resolve("lcov.info");
        Files.writeString(earlier, "TN:\n");
        Path counted = Files.createDirectories(project.resolve(".micronaut/coverage/run-1"));
        // what a test ran of a library is none of the sources of the application
        Files.writeString(counted.resolve("coverage-1.info"), "TN:\nSF:../node_modules/lib/index.ts\nDA:1,1\nend_of_record\n");

        String said = DevAndTestRunner.coverage(counted, project.resolve("src"), project);

        assertFalse(Files.exists(earlier));
        assertEquals("[micronaut] No line of a source of the application was run by a test: no coverage is written" + System.lineSeparator(), said);
    }
}
