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
package io.micronaut.typescript.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Stands in for the compile tool of Micronaut Core in the tests of the command: it notes its arguments, writes the
 * directories a compilation writes, and ends with the status a file of the sources names, if any.
 */
public final class TypeScriptCompile {

    private TypeScriptCompile() {
    }

    /**
     * @param args the arguments the command passes to the compile tool
     * @throws IOException if what it notes cannot be written
     */
    public static void main(String[] args) throws IOException {
        List<String> arguments = List.of(args);
        Path sources = Path.of(arguments.get(arguments.indexOf("--sources") + 1));
        Path output = Path.of(arguments.get(arguments.indexOf("--output") + 1));
        Path work = Path.of(arguments.get(arguments.indexOf("--work") + 1));
        Files.createDirectories(output);
        Files.createDirectories(work);
        Files.write(work.resolve("arguments.txt"), arguments);
        Files.writeString(work.resolve("tsconfig.editor.json"), "{}\n");
        // what it reports, as the compile tool reports an error of the sources or an exception that ended it
        Path said = sources.resolve("said");
        if (Files.isRegularFile(said)) {
            System.err.print(Files.readString(said));
        }
        Path status = sources.resolve("exit-status");
        if (Files.isRegularFile(status)) {
            System.exit(Integer.parseInt(Files.readString(status).trim()));
        }
    }
}
