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
import java.util.Arrays;

/**
 * Stands in for the tool of Micronaut Core that writes the modules of npm packages, in the tests of the command: it
 * notes the packages it was asked for and warns of a package that needs a module of Node.js, as the tool does.
 */
public final class NpmPackages {

    private NpmPackages() {
    }

    /**
     * @param args the directory of the npm packages, the output, and the packages
     * @throws IOException if what it notes cannot be written
     */
    public static void main(String[] args) throws IOException {
        Path output = Files.createDirectories(Path.of(args[1]));
        Files.write(output.resolve("packages.txt"), Arrays.asList(args).subList(2, args.length));
        for (int i = 2; i < args.length; i++) {
            System.err.println("warning: " + args[i] + ": index.js needs the module fs of Node.js");
        }
        System.err.println("written");
    }
}
