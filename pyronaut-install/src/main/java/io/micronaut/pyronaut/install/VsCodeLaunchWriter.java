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

import io.micronaut.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes VS Code launch configurations that delegate Java execution to Pyronaut.
 */
final class VsCodeLaunchWriter {
    static final String LAUNCH_FILE = "launch.json";
    static final String RUN_NAME = "Pyronaut: Run Direct Sources";
    static final String TEST_NAME = "Pyronaut: Test Direct Sources";
    static final String ATTACH_PYTHON_NAME = "Pyronaut: Attach to Python";
    /**
     * The port of GraalPy's Debug Adapter Protocol server that {@code pyronaut dev --debug-python} starts by default.
     */
    static final int DEBUG_PYTHON_PORT = 4711;
    private static final Set<String> MANAGED_NAMES = Set.of(RUN_NAME, TEST_NAME);
    // the launch setting that connects VS Code to a debug adapter server already listening on a port
    private static final String DEBUG_SERVER = "debugServer";

    private final JsonMapper jsonMapper;

    VsCodeLaunchWriter() {
        this(JsonMapper.createDefault());
    }

    VsCodeLaunchWriter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    void ensureWritten(Path projectDir, List<Path> sourceFiles) throws IOException {
        Path launchFile = projectDir.resolve(VsCodeSettingsWriter.VSCODE_DIR).resolve(LAUNCH_FILE);
        Map<String, Object> launch = readLaunch(launchFile);
        if (launch == null) {
            return;
        }
        List<Object> configurations = configurations(launch);
        if (configurations == null) {
            return;
        }
        configurations.removeIf(candidate -> isNamed(candidate, MANAGED_NAMES));
        DirectSourceLaunchCommand.Commands commands = DirectSourceLaunchCommand.build(projectDir, sourceFiles);
        configurations.add(configuration(
            RUN_NAME,
            commands.development()
        ));
        if (commands.test() != null) {
            configurations.add(configuration(TEST_NAME, commands.test()));
        }
        write(launchFile, launch, configurations);
    }

    /**
     * Writes the configuration that attaches VS Code to GraalPy's Debug Adapter Protocol server, which
     * {@code pyronaut dev --debug-python} starts. VS Code connects to the running server through
     * {@code debugServer}, as the GraalVM documentation of the debug adapter shows. A port set in an earlier
     * configuration, for {@code --debug-python=<port>}, is kept, and so are other configurations.
     *
     * @param projectDir The project directory
     * @throws IOException If the file cannot be written
     */
    void ensureAttachPythonWritten(Path projectDir) throws IOException {
        Path launchFile = projectDir.resolve(VsCodeSettingsWriter.VSCODE_DIR).resolve(LAUNCH_FILE);
        Map<String, Object> launch = readLaunch(launchFile);
        if (launch == null) {
            return;
        }
        List<Object> configurations = configurations(launch);
        if (configurations == null) {
            return;
        }
        Object port = DEBUG_PYTHON_PORT;
        for (Object candidate : configurations) {
            if (isNamed(candidate, Set.of(ATTACH_PYTHON_NAME)) && candidate instanceof Map<?, ?> existing
                && isPort(existing.get(DEBUG_SERVER))) {
                port = existing.get(DEBUG_SERVER);
            }
        }
        configurations.removeIf(candidate -> isNamed(candidate, Set.of(ATTACH_PYTHON_NAME)));
        Map<String, Object> attach = new LinkedHashMap<>();
        attach.put("name", ATTACH_PYTHON_NAME);
        attach.put("type", "node");
        attach.put("request", "attach");
        attach.put(DEBUG_SERVER, port);
        configurations.add(attach);
        write(launchFile, launch, configurations);
    }

    private void write(Path launchFile, Map<String, Object> launch, List<Object> configurations) throws IOException {
        launch.putIfAbsent("version", "0.2.0");
        launch.put("configurations", configurations);
        String content = jsonMapper.writeValueAsString(launch);
        if (!Files.isRegularFile(launchFile) || !Files.readString(launchFile).equals(content)) {
            Files.createDirectories(launchFile.getParent());
            Files.writeString(launchFile, content, StandardCharsets.UTF_8);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readLaunch(Path launchFile) throws IOException {
        if (!Files.exists(launchFile)) {
            return new LinkedHashMap<>();
        }
        try (var input = Files.newInputStream(launchFile)) {
            Object parsed = jsonMapper.readValue(input, Map.class);
            if (parsed instanceof Map<?, ?> map) {
                return new LinkedHashMap<>((Map<String, Object>) map);
            }
            System.err.println("Warning: skipped VS Code launch update because launch.json is not a JSON object.");
        } catch (Exception e) {
            System.err.println("Warning: skipped VS Code launch update because launch.json could not be parsed: "
                + e.getMessage());
        }
        return null;
    }

    private static List<Object> configurations(Map<String, Object> launch) {
        Object current = launch.get("configurations");
        if (current == null) {
            return new ArrayList<>();
        }
        if (current instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        System.err.println("Warning: skipped VS Code launch update because configurations is not a JSON array.");
        return null;
    }

    private static boolean isNamed(Object candidate, Set<String> names) {
        // an entry the user has not finished may have no name; Set.of rejects contains(null)
        return candidate instanceof Map<?, ?> map && map.get("name") instanceof String name && names.contains(name);
    }

    private static boolean isPort(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue() == number.intValue() && number.intValue() > 0 && number.intValue() < 65536;
        }
        // VS Code also accepts a variable in its place, an input variable naming the port for one
        return value instanceof String text && !text.isBlank();
    }

    private static Map<String, Object> configuration(String name, String command) {
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put("name", name);
        configuration.put("type", "node-terminal");
        configuration.put("request", "launch");
        configuration.put("command", command);
        configuration.put("cwd", "${workspaceFolder}");
        return configuration;
    }
}
