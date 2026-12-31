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
 * It answers as the server of Micronaut Test Resources 4.3 does: in the binary type of test resources and no other,
 * so that a request that accepts JSON alone is refused, and to the token it was started with alone. It needs nothing
 * but the JDK, so that a test launches it with its own classes as the class path.
 */
public final class TestResourcesService {

    // what a test has it write into its port file instead of its port, as a server that cannot be reached would
    private static final String PORT_FILE_CONTENT = "fake.port-file-content";
    // what a test passes in the environment of the server, which it says in its output
    private static final String ENVIRONMENT = "FAKE_SERVER_ENV";
    // a server of a test that is never stopped ends on its own
    private static final long LIFETIME_MILLIS = 60_000;
    // the type the server of test resources produces, and the only one it answers in
    private static final String BINARY_TYPE = "application/x-test-resources+binary";
    // the token the build tools start the server with, which every request has to carry
    private static final String TOKEN_PROPERTY = "server.access-token";
    // an empty list as the server writes it: the header TRB1, the version 1, the tag of a list and a count of none
    private static final byte[] NO_ENTRIES = {'T', 'R', 'B', '1', 1, 5, 0, 0, 0, 0};
    // what the server answers a request to stop: the header, the version, the tag of a boolean and true
    private static final byte[] STOPPED = {'T', 'R', 'B', '1', 1, 1, 1};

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
        server.createContext("/requirements/entries", exchange -> {
            if (admitted(exchange)) {
                respond(exchange, 200, BINARY_TYPE, NO_ENTRIES);
            }
        });
        server.createContext("/stop", exchange -> {
            if (admitted(exchange)) {
                respond(exchange, 200, BINARY_TYPE, STOPPED);
                end(0);
            }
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

    // Whether a request is answered, as the server of test resources answers it: one without the token is refused,
    // and so is one that accepts no type the server produces, as the build tools' request for JSON
    private static boolean admitted(HttpExchange exchange) throws IOException {
        String token = System.getProperty(TOKEN_PROPERTY);
        if (token != null && !token.equals(exchange.getRequestHeaders().getFirst("Access-Token"))) {
            respond(exchange, 401, null, new byte[0]);
            return false;
        }
        String accepted = exchange.getRequestHeaders().getFirst("Accept");
        if (accepted != null && !accepted.contains(BINARY_TYPE) && !accepted.contains("*/*")) {
            respond(exchange, 406, "application/json", ("{\"message\":\"Specified Accept Types [" + accepted + "] not supported. Supported types: ["
                + BINARY_TYPE + "]\"}").getBytes(StandardCharsets.UTF_8));
            return false;
        }
        return true;
    }

    private static void respond(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        if (type != null) {
            exchange.getResponseHeaders().add("Content-Type", type);
        }
        if (body.length == 0) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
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
