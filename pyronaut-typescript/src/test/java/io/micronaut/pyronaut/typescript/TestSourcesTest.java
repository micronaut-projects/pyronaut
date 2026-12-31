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
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestSourcesTest {

    @TempDir
    Path directory;

    @Test
    void sanitizesHyphenAndKeywordPackagesAndSupportsAllTypeScriptTestExtensions() throws IOException {
        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"platform\": \"5.2.6\" } }");
        Path tests = Files.createDirectories(directory.resolve("test/my-feature/class/123"));
        Files.writeString(tests.resolve("widget.test.tsx"), "");
        Files.writeString(tests.resolve("helper.spec.mts"), "");
        Files.writeString(directory.resolve("test/plain.spec.cts"), "");
        Files.writeString(directory.resolve("test/ignore.txt"), "");

        Project project = Project.load(directory);
        Path output = directory.resolve(".micronaut/test-sources.properties");
        TestSources.write(output, project);

        Properties loaded = new Properties();
        try (InputStream in = Files.newInputStream(output)) {
            loaded.load(in);
        }
        assertEquals("test/my-feature/class/123/widget.test.tsx", loaded.getProperty("my_feature.class_._123.widget_test"));
        assertEquals("test/my-feature/class/123/helper.spec.mts", loaded.getProperty("my_feature.class_._123.helper_spec"));
        assertEquals("test/plain.spec.cts", loaded.getProperty("plain_spec"));
        assertEquals(3, loaded.size());
        assertTrue(Files.isRegularFile(output));
    }
}
