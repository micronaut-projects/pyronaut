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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The options of the command line, and those of the environment, as the command reads them.
 */
class CliOptionsTest {

    @Test
    void theDirectoryOfTheProjectGoesAfterACommandOfItsOwnAndNotAfterOneThatSaysTheVersion() {
        assertEquals(List.of("upgrade", "--project-dir", "app"), CliOptions.normalizeSubcommand(new String[] {"--project-dir", "app", "upgrade"}));
        assertEquals(List.of("info", "--project-dir", "app"), CliOptions.normalizeSubcommand(new String[] {"--project-dir=app", "info"}));
        assertEquals(List.of("--version"), CliOptions.normalizeSubcommand(new String[] {"--project-dir", "app", "--version"}));
        assertEquals(List.of("version"), CliOptions.normalizeSubcommand(new String[] {"version"}));

        // a command of the project, another option before the command, or none at all are read as the options of
        // a command of the project
        assertNull(CliOptions.normalizeSubcommand(new String[] {"--project-dir", "app", "build"}));
        assertNull(CliOptions.normalizeSubcommand(new String[] {"--offline", "info"}));
        assertNull(CliOptions.normalizeSubcommand(new String[] {"--project-dir", "app"}));
        assertNull(CliOptions.normalizeSubcommand(new String[] {}));
        assertEquals("--project-dir needs a value", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.normalizeSubcommand(new String[] {"--project-dir"})).getMessage());
        assertEquals(2, MicronautMain.run(new String[] {"--project-dir"}));
    }

    @Test
    void theOptionsOfTheEnvironmentAreSplitAsAShellSplitsThem() {
        assertEquals(List.of(), CliOptions.splitShellArgs(null));
        assertEquals(List.of(), CliOptions.splitShellArgs("  "));
        assertEquals(List.of("-Da=one two", "-Db=it's", "-Dc=\"quoted\"", "-Dd=back\\slash", "-De=C:\\x"),
            CliOptions.splitShellArgs("  -Da='one two' -Db=\"it's\"\t-Dc=\"\\\"quoted\\\"\" -Dd=\"back\\\\slash\" -De=\"C:\\x\"  "));
        // an empty word in quotes is a word
        assertEquals(List.of("", "-Xmx1g"), CliOptions.splitShellArgs("'' -Xmx1g"));
        // a backslash at the end is a backslash
        assertEquals(List.of("a\\"), CliOptions.splitShellArgs("a\\"));
        assertEquals("Unterminated quote in JVM options: -Da='open", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.splitShellArgs("-Da='open")).getMessage());
    }

    @Test
    void aDebuggerListensOnAPortThatCanBeOne() {
        assertEquals(Packaging.INSPECT_PORT, CliOptions.parse(new String[] {"dev", "--inspect"}).inspect());
        CliOptions suspended = CliOptions.parse(new String[] {"dev", "--inspect-brk=9300"});
        assertEquals(9300, suspended.inspect());
        assertEquals(true, suspended.inspectSuspend());
        assertEquals("--inspect takes a port: --inspect=x", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.parse(new String[] {"dev", "--inspect=x"})).getMessage());
        assertEquals("--inspect port must be between 1 and 65535: 0", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.parse(new String[] {"dev", "--inspect=0"})).getMessage());
    }

    @Test
    void theOptionsOfTheTestsAreForTheTestsAndGoTogether() {
        assertEquals("--coverage is an option of the test command", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.parse(new String[] {"build", "--coverage"})).getMessage());
        assertEquals("--coverage is for one run of the tests: leave out --watch", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.parse(new String[] {"test", "--coverage", "--watch"})).getMessage());
        assertEquals("--all says what --watch runs after an edit: without --watch every test runs", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.parse(new String[] {"test", "--all"})).getMessage());
        assertEquals("--name selects tests, for the test command", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.parse(new String[] {"dev", "--name", "books"})).getMessage());
        assertEquals("--format is one of fat-jar, library, docker-jvm, native, and not war", assertThrows(IllegalArgumentException.class,
            () -> CliOptions.parse(new String[] {"build", "--format", "war"})).getMessage());
        assertEquals(List.of("test/books.test.ts"), CliOptions.parse(new String[] {"test", "test/books.test.ts", "--watch", "--all"}).selected());
    }
}
