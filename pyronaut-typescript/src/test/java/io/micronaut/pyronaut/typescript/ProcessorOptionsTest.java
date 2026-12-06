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

class ProcessorOptionsTest {

    @Test
    void whatTheConfigurationSwitchesOfSecurityIsAnOptionAndASecretIsNot() {
        assertEquals(List.of("-Amicronaut.security.enabled=true", "-Amicronaut.security.token.jwt.cookie.enabled=false", "-Amicronaut.security.token.jwt.enabled=true"),
            ProcessorOptions.of("""
                {
                  "micronaut": {
                    "server": { "port": 8080, "cors": { "enabled": true } },
                    "security": {
                      "enabled": true,
                      "authentication": "bearer",
                      "token": {
                        "jwt": {
                          "enabled": true,
                          "cookie": { "enabled": false },
                          "signatures": { "secret": { "generator": { "secret": "not for a command line" } } }
                        }
                      },
                      "intercept-url-map": [{ "pattern": "/swagger/**", "access": ["isAnonymous()"] }]
                    }
                  }
                }
                """));
    }

    @Test
    void aConfigurationThatSaysNothingOfSecurityGivesNoOption(@TempDir Path directory) throws IOException {
        assertEquals(List.of(), ProcessorOptions.of("{\"micronaut\": {\"application\": {\"name\": \"notes\"}}}"));
        assertEquals(List.of(), ProcessorOptions.of("not JSON"));
        assertEquals(List.of(), ProcessorOptions.of(List.of(directory)));
        Files.writeString(directory.resolve("application.json"), "{\"micronaut\": {\"security\": {\"enabled\": true}}}");
        assertEquals(List.of("-Amicronaut.security.enabled=true"), ProcessorOptions.of(List.of(directory.resolve("missing"), directory)));
    }

    @Test
    void supportsFlatDottedKeysMergesAcrossRootsAndRejectsControlChars(@TempDir Path directory) throws IOException {
        assertEquals(List.of("-Amicronaut.security.enabled=true", "-Amicronaut.security.token.jwt.enabled=false"),
            ProcessorOptions.of("{\"micronaut.security.enabled\": true, \"micronaut\": {\"security.token.jwt.enabled\": false}}"));

        Path first = Files.createDirectories(directory.resolve("first"));
        Path second = Files.createDirectories(directory.resolve("second"));
        Files.writeString(first.resolve("application.json"), "{\"micronaut\": {\"security\": {\"enabled\": true}}}");
        Files.writeString(second.resolve("application.json"), "{\"micronaut\": {\"security\": {\"enabled\": false, \"token\": {\"jwt\": {\"enabled\": true}}}}}");
        assertEquals(List.of("-Amicronaut.security.enabled=true", "-Amicronaut.security.token.jwt.enabled=true"),
            ProcessorOptions.of(List.of(first, second)));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> ProcessorOptions.of("{\"micronaut\": {\"security\": {\"bad\\nkey\": true}}}"));
    }
}
