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

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

        assertEquals(List.of(), ProcessorOptions.of("{\"micronaut\": {\"security\": {\"bad\\nkey\": true, \"a=b\": true}}}"));
    }

    @Test
    void aKeyThatJavacTakesAsNoOptionIsLeftOutAndTheRestCompile(@TempDir Path directory) throws IOException {
        List<String> options = ProcessorOptions.of("""
            {"micronaut": {"security": {"enabled": true, "basic-auth": {"enabled": true}, "token": {"jwt": {"enabled": true}}, "2fa": {"enabled": false}}}}
            """);
        assertEquals(List.of("-Amicronaut.security.enabled=true", "-Amicronaut.security.token.jwt.enabled=true"), options);
        assertFalse(ProcessorOptions.isOptionKey("micronaut.security.basic-auth.enabled"));
        assertFalse(ProcessorOptions.isOptionKey("micronaut..security"));
        assertTrue(ProcessorOptions.isOptionKey("micronaut.security.token.jwt.enabled"));

        // what javac is given with the options: it rejects a key that is no option before it compiles anything
        Path source = Files.writeString(directory.resolve("Example.java"), "class Example {}");
        List<String> arguments = new ArrayList<>(options);
        arguments.addAll(List.of("-Amicronaut.security.basic.enabled=true", "-proc:none", "-d", directory.resolve("classes").toString(), source.toString()));
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, said, said, arguments.toArray(String[]::new)), said.toString(StandardCharsets.UTF_8));
        // and one that is no option is what javac rejects
        assertTrue(ToolProvider.getSystemJavaCompiler().run(null, said, said,
            "-Amicronaut.security.basic-auth.enabled=true", "-proc:none", "-d", directory.resolve("classes").toString(), source.toString()) != 0);
    }

    @Test
    void aConfigurationThatIsNoJsonYetIsNotReadAsOneWithoutOptions(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("application.json"), "{\"micronaut\": {\"security\": {\"enabled\": tr");
        assertEquals(Optional.empty(), ProcessorOptions.whereReadable(List.of(directory)));
        assertEquals(List.of(), ProcessorOptions.of(List.of(directory)));
        Files.writeString(directory.resolve("application.json"), "{\"micronaut\": {\"security\": {\"enabled\": true}}}");
        assertEquals(Optional.of(List.of("-Amicronaut.security.enabled=true")), ProcessorOptions.whereReadable(List.of(directory)));
    }
}
