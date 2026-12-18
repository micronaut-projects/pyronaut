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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeModulesJunctionTest {

    @Test
    void aJunctionIsMadeOnlyForPathsThatTheCommandProcessorReadsAsWritten() {
        assertTrue(NodeModules.isPlainWindowsPath("C:\\Users\\me\\shop\\node_modules\\@acme\\kit"));
        assertTrue(NodeModules.isPlainWindowsPath("C:\\Users\\Jo Smith\\shop\\.micronaut\\node_modules\\date-fns+tz~1"));
        for (String path : java.util.List.of("C:\\shop & calc", "C:\\%TEMP%\\x", "C:\\a|b", "C:\\a>b", "C:\\a^b", "C:\\\"a", "C:\\a!b", "C:\\(a)", "")) {
            assertFalse(NodeModules.isPlainWindowsPath(path), path);
        }
    }
}
