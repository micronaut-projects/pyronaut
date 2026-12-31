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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DotEnvTest {

    @Test
    void aLineIsAVariableAndAnythingElseSaysNothing() {
        Map<String, String> variables = DotEnv.parse("""
            # where the database is
            DATASOURCES_DEFAULT_URL=jdbc:postgresql://localhost/library

            export  API_KEY = abc123   # the key of the sandbox
            EMPTY=
            HASH=a#b
            not a variable
            =nothing
            """);
        assertEquals(List.of("DATASOURCES_DEFAULT_URL", "API_KEY", "EMPTY", "HASH"), List.copyOf(variables.keySet()));
        assertEquals("jdbc:postgresql://localhost/library", variables.get("DATASOURCES_DEFAULT_URL"));
        assertEquals("abc123", variables.get("API_KEY"));
        assertEquals("", variables.get("EMPTY"));
        assertEquals("a#b", variables.get("HASH"));
    }

    @Test
    void aQuotedValueIsTakenWholeAndOneInDoubleQuotesHasItsEscapes() {
        Map<String, String> variables = DotEnv.parse("""
            GREETING="Hello, \\"Ada\\"\\nand all" # said twice
            PATTERN='a\\nb # not a comment'
            KEY="-----BEGIN
            line two
            -----END"
            AFTER=still read
            OPEN="never closed
            """);
        assertEquals("Hello, \"Ada\"\nand all", variables.get("GREETING"));
        assertEquals("a\\nb # not a comment", variables.get("PATTERN"));
        assertEquals("-----BEGIN\nline two\n-----END", variables.get("KEY"));
        assertEquals("still read", variables.get("AFTER"));
        assertEquals("\"never closed", variables.get("OPEN"));
    }

    @Test
    void aProjectWithoutTheFileHasNoVariables(@TempDir Path directory) throws IOException {
        assertTrue(DotEnv.read(directory).isEmpty());
        Files.writeString(directory.resolve(".env"), "\uFEFFMICRONAUT_SERVER_PORT=8090\r\nNAME=value\r\n");
        assertEquals(Map.of("MICRONAUT_SERVER_PORT", "8090", "NAME", "value"), DotEnv.read(directory));
    }

    @Test
    void handlesTabsExportInlineCommentsOnEmptyValuesBackticksAndCrlfMultiline() {
        Map<String, String> variables = DotEnv.parse(
            "EMPTY_WITH_COMMENT=\t# nothing here\r\n"
                + "export\tTABBED=val\t# tab comment\r\n"
                + "BACKTICK=`line1\\n# kept\r\nline2`\r\n"
                + "MULTILINE=\"first\r\nsecond\"\r\n"
        );
        assertEquals("", variables.get("EMPTY_WITH_COMMENT"));
        assertEquals("val", variables.get("TABBED"));
        assertEquals("line1\\n# kept\nline2", variables.get("BACKTICK"));
        assertEquals("first\nsecond", variables.get("MULTILINE"));
    }

    @Test
    void whatIsNoVariableSaysNothing() {
        assertTrue(DotEnv.parse(null).isEmpty());
        assertTrue(DotEnv.parse("").isEmpty());
        Map<String, String> variables = DotEnv.parse("""
            export
            exported=1
            1NAME=2
            NAME WITH SPACES=3
            # COMMENTED=4
            """);
        assertEquals(Map.of("exported", "1"), variables);
    }

    @Test
    void anEscapeDoubleQuotesDoNotKnowIsKeptAndAQuotedValueMayEndTheFile() {
        assertEquals(Map.of("PATH_LIKE", "C:\\x\\", "LAST", "end"), DotEnv.parse("PATH_LIKE=\"C:\\x\\\\\"\nLAST='end'"));
        assertEquals(Map.of("OPEN", "'never closed"), DotEnv.parse("OPEN='never closed"));
    }
}
