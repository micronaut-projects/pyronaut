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
package io.micronaut.pyronaut.install;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VsCodeLaunchWriterTest {

    @Test
    void attachToPythonReplacesItsOwnEntryAndKeepsTheOthers(@TempDir Path project) throws Exception {
        Path launchFile = project.resolve(".vscode/launch.json");
        Files.createDirectories(launchFile.getParent());
        Files.writeString(launchFile, """
            {
              "version": "0.2.0",
              "configurations": [
                {"name": "User Launch", "type": "node-terminal", "request": "launch", "command": "user-command"},
                {"name": "Pyronaut: Attach to Python", "type": "python", "request": "launch"}
              ]
            }
            """);

        VsCodeLaunchWriter writer = new VsCodeLaunchWriter();
        writer.ensureAttachPythonWritten(project);
        String launch = Files.readString(launchFile);

        assertTrue(launch.contains("\"name\":\"User Launch\""));
        assertTrue(launch.contains(
            "{\"name\":\"Pyronaut: Attach to Python\",\"type\":\"node\",\"request\":\"attach\",\"debugServer\":4711}"));
        assertFalse(launch.contains("\"type\":\"python\""));

        writer.ensureAttachPythonWritten(project);
        assertEquals(launch, Files.readString(launchFile));
    }

    @Test
    void attachToPythonKeepsThePortSetForDebugPython(@TempDir Path project) throws Exception {
        Path launchFile = project.resolve(".vscode/launch.json");
        VsCodeLaunchWriter writer = new VsCodeLaunchWriter();
        writer.ensureAttachPythonWritten(project);
        // the user follows the guide for --debug-python=5678
        Files.writeString(launchFile, Files.readString(launchFile).replace("\"debugServer\":4711", "\"debugServer\":5678"));

        writer.ensureAttachPythonWritten(project);

        assertTrue(Files.readString(launchFile).contains("\"debugServer\":5678"), Files.readString(launchFile));
        // a value that is not a port is replaced by the default
        Files.writeString(launchFile, Files.readString(launchFile).replace("\"debugServer\":5678", "\"debugServer\":true"));
        writer.ensureAttachPythonWritten(project);
        assertTrue(Files.readString(launchFile).contains("\"debugServer\":4711"), Files.readString(launchFile));
    }

    @Test
    void attachToPythonKeepsAnEntryWithoutAName(@TempDir Path project) throws Exception {
        Path launchFile = project.resolve(".vscode/launch.json");
        Files.createDirectories(launchFile.getParent());
        Files.writeString(launchFile, """
            {"version": "0.2.0", "configurations": [{"type": "node"}, {"name": 7, "type": "node"}]}
            """);

        new VsCodeLaunchWriter().ensureAttachPythonWritten(project);

        String launch = Files.readString(launchFile);
        assertTrue(launch.contains("{\"type\":\"node\"}"), launch);
        assertTrue(launch.contains("{\"name\":7,\"type\":\"node\"}"), launch);
        assertTrue(launch.contains("\"debugServer\":4711"), launch);
    }
}
