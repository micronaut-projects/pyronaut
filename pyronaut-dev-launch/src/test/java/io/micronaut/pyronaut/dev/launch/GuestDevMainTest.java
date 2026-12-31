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
package io.micronaut.pyronaut.dev.launch;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The launcher of a guest language reads the manifest from its arguments as the launcher of the development
 * runtime does.
 */
class GuestDevMainTest {

    @Test
    void readsTheManifestInEitherSpelling() {
        assertEquals(Path.of("a.json"), GuestDevMain.manifest(new String[] {"--manifest", "a.json", "app"}));
        assertEquals(Path.of("b.json"), GuestDevMain.manifest(new String[] {"--manifest=b.json"}));
    }

    @Test
    void takesTheLastManifestThatIsNamed() {
        assertEquals(Path.of("b.json"),
            GuestDevMain.manifest(new String[] {"--manifest", "a.json", "--manifest=b.json"}));
        assertEquals(Path.of("c.json"),
            GuestDevMain.manifest(new String[] {"--manifest=b.json", "--manifest", "c.json"}));
    }

    @Test
    void skipsABlankManifestAndWhatFollowsTheEndOfTheOptions() {
        assertEquals(Path.of("a.json"),
            GuestDevMain.manifest(new String[] {"--manifest", "a.json", "--manifest", " ", "--manifest="}));
        assertNull(GuestDevMain.manifest(new String[] {"--", "--manifest", "a.json"}));
        assertNull(GuestDevMain.manifest(new String[] {"--manifest"}));
        assertNull(GuestDevMain.manifest(new String[0]));
    }

    @Test
    void takesTheValueOfTheOptionAsAValueAndNotAsAnOption() {
        // the value of --manifest is not read again as an option of its own
        assertEquals(Path.of("--"), GuestDevMain.manifest(new String[] {"--manifest", "--"}));
    }
}
