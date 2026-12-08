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

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NpmRangeTest {

    @Test
    void aCaretRangeKeepsTheFirstPartThatIsNotZero() {
        assertIn("^4.5.0", "4.5.0", "4.5.1", "4.9.0");
        assertOut("^4.5.0", "4.0.0", "4.4.9", "5.0.0", "5.0.0-beta.1", "4.6.0-beta.1");
        assertIn("^0.2.3", "0.2.3", "0.2.9");
        assertOut("^0.2.3", "0.2.2", "0.3.0");
        assertIn("^0.0.3", "0.0.3");
        assertOut("^0.0.3", "0.0.4");
        assertIn("^1.2.x", "1.2.0", "1.9.9");
        assertIn("^0.0.x", "0.0.7");
        assertOut("^0.0.x", "0.1.0");
        assertIn("^0.x", "0.9.0");
        assertOut("^0.x", "1.0.0");
        assertIn("^1.2.3-beta.2", "1.2.3-beta.2", "1.2.3-beta.10", "1.2.3", "1.5.0");
        assertOut("^1.2.3-beta.2", "1.2.3-beta.1", "1.2.4-beta.3");
    }

    @Test
    void aTildeRangeKeepsTheMinorVersionWhereOneIsNamed() {
        assertIn("~1.2.3", "1.2.3", "1.2.9");
        assertOut("~1.2.3", "1.3.0", "1.2.2");
        assertIn("~1.2", "1.2.0", "1.2.9");
        assertOut("~1.2", "1.3.0");
        assertIn("~1", "1.9.0");
        assertOut("~1", "2.0.0");
        assertIn("~>1.2.3", "1.2.5");
    }

    @Test
    void aVersionSomeOfWhosePartsAreAnyIsEveryVersionOfThoseNamed() {
        assertIn("1.x", "1.0.0", "1.9.9");
        assertOut("1.x", "2.0.0", "0.9.9");
        assertIn("1.2.*", "1.2.7");
        assertOut("1.2.X", "1.3.0");
        assertIn("*", "0.0.1", "10.0.0");
        assertOut("*", "1.0.0-beta.1");
        assertIn("", "3.0.0");
        assertIn("1.2", "1.2.5");
        assertIn("v1.2.3", "1.2.3");
        assertIn("=1.2.3", "1.2.3");
        assertOut("1.2.3", "1.2.4");
    }

    @Test
    void comparatorsAreAllToHoldAndSetsOfThemAreAlternatives() {
        assertIn(">=1.2.3 <2.0.0", "1.2.3", "1.9.9");
        assertOut(">=1.2.3 <2.0.0", "1.2.2", "2.0.0");
        assertIn(">= 1.2.3 < 2", "1.5.0");
        assertOut(">= 1.2.3 < 2", "2.0.0");
        assertIn(">1", "2.0.0");
        assertOut(">1", "1.9.9");
        assertIn(">1.2", "1.3.0");
        assertOut(">1.2", "1.2.9");
        assertIn("<=1.2", "1.2.9");
        assertOut("<=1.2", "1.3.0");
        assertIn("<1.2", "1.1.9");
        assertOut("<1.2", "1.2.0");
        assertIn("^3.0.0 || ^4.0.0", "3.5.0", "4.1.0");
        assertOut("^3.0.0 || ^4.0.0", "2.0.0", "5.0.0");
        assertIn("1.2.3 - 2.3.4", "1.2.3", "2.3.4");
        assertOut("1.2.3 - 2.3.4", "2.3.5", "1.2.2");
        assertIn("1.2 - 2", "1.2.0", "2.9.9");
        assertOut("1.2 - 2", "3.0.0", "1.1.9");
    }

    @Test
    void whatNpmInstallsByOtherMeansThanAVersionIsNoRange() {
        for (String range : new String[] {"latest", "file:../zod", "npm:zod@^4.0.0", "workspace:*", "git+https://example.com/zod.git",
            "https://example.com/zod.tgz", "user/repo", ">=1.2.3 <", "1.2.3.4"}) {
            assertEquals(Optional.empty(), NpmRange.parse(range), range);
        }
        assertEquals(Optional.empty(), NpmRange.parse(null));
        // nor is a version npm would not install one
        assertEquals(Optional.empty(), NpmRange.parse("^1.0.0").orElseThrow().includes("1.0"));
        assertEquals(Optional.empty(), NpmRange.parse("^1.0.0").orElseThrow().includes(null));
    }

    @Test
    void anEqualsSignOrAVBetweenAnOperatorAndItsVersionIsReadAsNpmReadsIt() {
        assertIn("^=1.2.3", "1.2.3", "1.4.0");
        assertOut("^=1.2.3", "2.0.0", "1.2.2");
        assertIn("~=1.2.3", "1.2.9");
        assertOut("~=1.2.3", "1.3.0");
        assertIn(">=v1.2.0", "1.2.0", "3.0.0");
        assertIn("==1.2.3", "1.2.3");
        assertIn("=1.0.0 - =2.0.0", "1.5.0");
        assertOut("=1.0.0 - =2.0.0", "2.0.1");
    }

    @Test
    void versionsAreRankedAsSemanticVersioningRanksThem() {
        assertTrue(version("1.0.0-alpha").compareTo(version("1.0.0-alpha.1")) < 0);
        assertTrue(version("1.0.0-alpha.1").compareTo(version("1.0.0-alpha.beta")) < 0);
        assertTrue(version("1.0.0-beta.2").compareTo(version("1.0.0-beta.11")) < 0);
        assertTrue(version("1.0.0-rc.1").compareTo(version("1.0.0")) < 0);
        assertTrue(version("1.0.0-beta.99999999999999999999").compareTo(version("1.0.0-beta.100000000000000000000")) < 0);
        assertEquals(0, version("1.0.0+build.1").compareTo(version("1.0.0+build.2")));
        // an empty identifier is no version, and a long prerelease is read without a stack that grows with it
        for (String invalid : new String[] {"1.0.0-alpha..1", "1.0.0-.alpha", "1.0.0-alpha.", "1.0.0+build..1", "1.0.0+"}) {
            assertTrue(NpmRange.Version.parse(invalid).isEmpty(), invalid);
        }
        assertTrue(NpmRange.parse("^1.0.0-alpha..1").isEmpty());
        String identifiers = String.join(".", java.util.Collections.nCopies(100_000, "a"));
        assertEquals(0, version("1.0.0-" + identifiers).compareTo(version("1.0.0-" + identifiers)));
    }

    private static NpmRange.Version version(String text) {
        return NpmRange.Version.parse(text).orElseThrow();
    }

    private static void assertIn(String range, String... versions) {
        for (String version : versions) {
            assertEquals(Optional.of(true), NpmRange.parse(range).orElseThrow().includes(version), version + " in " + range);
        }
    }

    private static void assertOut(String range, String... versions) {
        for (String version : versions) {
            assertEquals(Optional.of(false), NpmRange.parse(range).orElseThrow().includes(version), version + " out of " + range);
        }
    }
}
