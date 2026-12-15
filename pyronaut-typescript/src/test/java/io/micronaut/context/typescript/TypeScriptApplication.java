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
package io.micronaut.context.typescript;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * Stands in for the application in the tests of the command: it notes the arguments it was started with in the
 * directory it runs in. Started on a port, as for the tests of the pages, it notes its environments instead and
 * listens on the port until it is ended, or fails where the environment variable {@value #FAIL} is set. As the
 * application does, it listens on a port it chooses where it is given {@code -1}, and writes its address, whole, to
 * the file {@code micronaut.typescript.server-address-file} names once it listens.
 */
public final class TypeScriptApplication {

    /** The environment variable that has the application fail as it starts on a port. */
    public static final String FAIL = "SHOP_START_FAILS";

    private TypeScriptApplication() {
    }

    /**
     * @param args the arguments of the application
     * @throws IOException if they cannot be noted
     */
    public static void main(String[] args) throws IOException {
        String port = System.getProperty("micronaut.server.port");
        if (port == null) {
            Files.write(Path.of("ran.txt"), List.of(args));
            // what of the resources of the project its class path has
            List<String> found = new java.util.ArrayList<>();
            for (String name : List.of("application.json", "shared.txt", "package.json")) {
                if (TypeScriptApplication.class.getClassLoader().getResource(name) != null) {
                    found.add(name);
                }
            }
            Files.write(Path.of("resources-found.txt"), found);
            return;
        }
        if (System.getenv(FAIL) != null) {
            throw new IllegalStateException("The application does not start: " + FAIL + " is set");
        }
        // and a system property the project names for the application, where it names one
        String marker = System.getProperty("shop.marker");
        Files.writeString(Path.of("listened.txt"), System.getProperty("micronaut.environments", "") + (marker == null ? "" : "\n" + marker));
        // and what it serves of the bundle of the browser, where its class path has one
        var bundle = TypeScriptApplication.class.getClassLoader().getResource("static/client.js");
        if (bundle != null) {
            Files.writeString(Path.of("bundle-served.txt"), bundle.toString());
        }
        try (ServerSocket server = new ServerSocket(Math.max(0, Integer.parseInt(port)))) {
            String addressFile = System.getProperty("micronaut.typescript.server-address-file");
            if (addressFile != null) {
                Path address = Path.of(addressFile);
                Path written = Files.writeString(address.resolveSibling(address.getFileName() + ".tmp"),
                    "http://localhost:" + server.getLocalPort() + "\n");
                Files.move(written, address, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            while (!server.isClosed()) {
                server.accept().close();
            }
        }
    }
}
