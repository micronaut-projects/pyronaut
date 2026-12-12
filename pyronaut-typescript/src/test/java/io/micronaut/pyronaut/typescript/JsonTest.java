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

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonTest {

    @Test
    void enforcesRfc8259GrammarBomDepthAndFiniteNumbers() {
        assertEquals(Map.of("ok", true), Json.parse("\uFEFF{ \"ok\": true }"));
        assertEquals(Map.of("slash", "/"), Json.parse("{\"slash\":\"\\/\"}"));

        for (String invalid : new String[] {
            "01", "+1", "-.5", "1.", ".1", "1e", "1e999",
            "\"\\u+041\"", "\"\\u12\"", "\"\\q\"", "\"line\nbreak\""
        }) {
            assertThrows(IllegalArgumentException.class, () -> Json.parse(invalid), invalid);
        }

        assertThrows(IllegalArgumentException.class, () -> Json.write(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> Json.write(Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> Json.write(Float.NEGATIVE_INFINITY));

        String deep = "[".repeat(600) + "]".repeat(600);
        IllegalArgumentException depthError = assertThrows(IllegalArgumentException.class, () -> Json.parse(deep));
        assertTrue(depthError.getMessage().contains("nesting exceeds limit"), depthError.getMessage());
    }

    @Test
    void readsEveryEscapeOfAStringAndOnlyAsciiHexadecimalDigits() {
        assertEquals("\" \\ / \n \t \r \b \f é É", Json.parse("\"\\\" \\\\ \\/ \\n \\t \\r \\b \\f \\u00e9 \\u00C9\""));

        for (String invalid : new String[] {
            "\"open", "\"ends with a backslash\\", "\"\\u00\uFF10\uFF10\"", "\"\\u00g0\""
        }) {
            assertThrows(IllegalArgumentException.class, () -> Json.parse(invalid), invalid);
        }
    }
}
