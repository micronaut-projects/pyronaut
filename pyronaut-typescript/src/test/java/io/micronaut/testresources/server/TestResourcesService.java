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
package io.micronaut.testresources.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Stands in for the server of Micronaut Test Resources in the tests of the command: it listens where it is told,
 * writes its port where the build tools read it, says it has nothing to resolve, and ends when it is asked to stop.
 * It needs nothing but the JDK, so that a test launches it with its own classes as the class path.
 */
public final class TestResourcesService {

    // what a test has it write into its port file instead of its port, as a server that cannot be reached would
    private static final String PORT_FILE_CONTENT = "fake.port-file-content";
    // what a test passes in the environment of the server, which it says in its output
    private static final String ENVIRONMENT = "FAKE_SERVER_ENV";
    // a server of a test that is never stopped ends on its own
    private static final long LIFETIME_MILLIS = 60_000;

    private TestResourcesService() {
    }

    /**
     * @param args the arguments the build tools start the server with
     * @throws IOException if the server cannot listen or write its port
     */
    public static void main(String[] args) throws IOException {
        Path portFile = null;
        for (String arg : args) {
            if (arg.startsWith("--port-file=")) {
                portFile = Path.of(arg.substring("--port-file=".length()));
            }
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), Integer.getInteger("micronaut.server.port", 0)), 0);
        server.createContext("/requirements/entries", exchange -> respond(exchange, "application/json", "[]"));
        server.createContext("/stop", exchange -> {
            respond(exchange, "application/x-test-resources+binary", "0");
            end(0);
        });
        server.start();
        System.out.println("fake test resources server on port " + server.getAddress().getPort() + ", environment " + System.getenv(ENVIRONMENT));
        if (portFile != null) {
            String content = System.getProperty(PORT_FILE_CONTENT, String.valueOf(server.getAddress().getPort()));
            Path staged = portFile.resolveSibling(portFile.getFileName() + ".tmp");
            Files.writeString(staged, content);
            Files.move(staged, portFile, StandardCopyOption.ATOMIC_MOVE);
        }
        end(LIFETIME_MILLIS);
    }

    private static void respond(HttpExchange exchange, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    // the server ends a moment later, once what it answered has gone
    private static void end(long afterMillis) {
        Thread ending = new Thread(() -> {
            try {
                Thread.sleep(afterMillis + 100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            System.exit(0);
        }, "fake-test-resources-end");
        ending.setDaemon(true);
        ending.start();
    }
}
