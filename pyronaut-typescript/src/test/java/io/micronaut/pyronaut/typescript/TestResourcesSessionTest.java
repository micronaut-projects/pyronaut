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

import io.micronaut.testresources.buildtools.ServerSettings;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A session stops the server it started, and leaves running the one that ran before: which of the two it has is
 * told by the server the library answers with, not by the port that took a connection before.
 */
class TestResourcesSessionTest {

    @Test
    void theServerThatRanBeforeIsTheOneThatAnswersOnItsPortWithItsToken() {
        ServerSettings running = new ServerSettings(8901, "token", 60);
        assertFalse(TestResourcesSession.startedAnew(Optional.of(running), new ServerSettings(8901, "token", 60)));
        // where settings were there and the library started another server, as one for a port that some other
        // service took or for a token the server did not take, the session started it and stops it
        assertTrue(TestResourcesSession.startedAnew(Optional.of(running), new ServerSettings(8902, "token", 60)));
        assertTrue(TestResourcesSession.startedAnew(Optional.of(running), new ServerSettings(8901, "other", 60)));
        assertTrue(TestResourcesSession.startedAnew(Optional.empty(), running));
    }

    @Test
    void pyronautTestResourcesDisabledTurnsThemOffAsPyronautReadsIt() {
        for (String on : new String[] {"1", "true", "YES", " on "}) {
            assertTrue(MicronautMain.testResourcesDisabled(Map.of("PYRONAUT_TEST_RESOURCES_DISABLED", on)::get), on);
        }
        assertFalse(MicronautMain.testResourcesDisabled(Map.of("PYRONAUT_TEST_RESOURCES_DISABLED", "false")::get));
        assertFalse(MicronautMain.testResourcesDisabled(Map.<String, String>of()::get));
    }
}
