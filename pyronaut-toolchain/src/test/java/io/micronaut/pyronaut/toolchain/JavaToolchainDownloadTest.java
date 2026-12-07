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
package io.micronaut.pyronaut.toolchain;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a download of a JDK refuses, from a server on this machine, and what it leaves behind: nothing.
 */
class JavaToolchainDownloadTest {

    @TempDir
    Path directory;

    private final List<String> said = new ArrayList<>();
    private HttpServer server;
    private String base;
    private Path sdks;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        sdks = directory.resolve("sdks");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void anAnswerOtherThanTheArchiveIsRefused() {
        server.createContext("/missing.zip", exchange -> send(exchange, 404, new byte[0]));

        IOException failure = assertThrows(IOException.class, () -> require("/missing.zip"));

        assertTrue(failure.getMessage().endsWith("answered 404"), failure.getMessage());
        assertNothingLeft();
    }

    @Test
    void aRedirectWithoutALocationOrOneRedirectTooManyIsRefused() {
        server.createContext("/nowhere.zip", exchange -> {
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/loop.zip", exchange -> {
            exchange.getResponseHeaders().add("Location", "/loop.zip");
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
        });

        IOException nowhere = assertThrows(IOException.class, () -> require("/nowhere.zip"));
        assertTrue(nowhere.getMessage().contains("redirected (302) without a Location header"), nowhere.getMessage());
        IOException loop = assertThrows(IOException.class, () -> require("/loop.zip"));
        assertTrue(loop.getMessage().startsWith("Too many redirects while downloading "), loop.getMessage());
        assertNothingLeft();
    }

    @Test
    void anArchiveThatSaysItIsLargerThanAJdkIsNotRead() {
        server.createContext("/huge.zip", exchange -> {
            exchange.sendResponseHeaders(200, JavaToolchain.MAX_ARCHIVE_BYTES + 1);
            // the headers reach the client, and of the body no more than a block
            exchange.getResponseBody().write(new byte[512]);
            exchange.getResponseBody().flush();
        });

        IOException failure = assertThrows(IOException.class, () -> require("/huge.zip"));

        assertTrue(failure.getMessage().endsWith("bytes, more than a JDK is"), failure.getMessage());
        assertNothingLeft();
    }

    @Test
    void anArchiveOfOtherThanOneDirectoryWithAJdkIsRefused() throws IOException {
        byte[] two = zip(Map.of("one/release", "", "two/release", ""));
        byte[] noJdk = zip(Map.of("graalvm-jdk-25/README", "no JDK here"));
        byte[] hidden = zip(Map.of(".download-jdk/release", ""));
        serve("/two.zip", two);
        serve("/no-jdk.zip", noJdk);
        serve("/hidden.zip", hidden);

        assertTrue(assertThrows(IOException.class, () -> require("/two.zip")).getMessage().endsWith("does not hold one directory"));
        assertTrue(assertThrows(IOException.class, () -> require("/no-jdk.zip")).getMessage().endsWith("does not hold a JDK"));
        assertTrue(assertThrows(IOException.class, () -> require("/hidden.zip")).getMessage().contains("holds an invalid directory name"));
        assertNothingLeft();
    }

    @Test
    void anArchiveAtAnAddressWithoutANameIsSavedUnderOneAndInstalled() throws IOException {
        byte[] jdk = zip(Map.of(
            "graalvm-jdk-25/release", "JAVA_VERSION=\"25.0.6\"\nGRAALVM_VERSION=\"25.6.5\"\n",
            "graalvm-jdk-25/bin/java", "",
            "graalvm-jdk-25/bin/java.exe", ""));
        serve("/latest/", jdk);

        Jdk installed = require("/latest/");

        assertEquals("25.0.6", installed.javaVersion());
        assertEquals(sdks.toAbsolutePath().normalize().resolve("graalvm-jdk-25"), installed.home());
        assertTrue(said.stream().anyMatch(line -> line.startsWith("Downloading jdk-archive, 0 MB, from 127.0.0.1")), said::toString);
        assertTrue(said.stream().anyMatch(line -> line.trim().equals("100%")), said::toString);
        assertTrue(said.stream().anyMatch(line -> line.startsWith("Installed ")), said::toString);
        assertNothingLeft();
    }

    @Test
    void anArchiveIsCheckedAgainstTheChecksumBesideItOrTheOneNamed() throws IOException {
        byte[] jdk = zip(Map.of("graalvm-jdk-25/release", "JAVA_VERSION=\"25.0.6\"\nGRAALVM_VERSION=\"25.6.5\"\n", "graalvm-jdk-25/bin/java", "", "graalvm-jdk-25/bin/java.exe", ""));
        server.createContext("/other.zip", exchange -> send(exchange, 200, jdk));
        server.createContext("/other.zip.sha256", exchange -> send(exchange, 200, ("0".repeat(64) + "  other.zip\n").getBytes(StandardCharsets.UTF_8)));
        server.createContext("/unchecked.zip", exchange -> send(exchange, 200, jdk));
        server.createContext("/unchecked.zip.sha256", exchange -> send(exchange, 404, new byte[0]));
        server.createContext("/garbled.zip", exchange -> send(exchange, 200, jdk));
        server.createContext("/garbled.zip.sha256", exchange -> send(exchange, 200, "not a checksum".getBytes(StandardCharsets.UTF_8)));

        IOException other = assertThrows(IOException.class, () -> require("/other.zip"));
        assertTrue(other.getMessage().contains("is not the archive that was asked for"), other.getMessage());
        IOException unchecked = assertThrows(IOException.class, () -> require("/unchecked.zip"));
        assertTrue(unchecked.getMessage().startsWith("Cannot verify SHA-256 checksum for "), unchecked.getMessage());
        IOException garbled = assertThrows(IOException.class, () -> require("/garbled.zip"));
        assertTrue(garbled.getMessage().startsWith("Invalid SHA-256 checksum content from "), garbled.getMessage());
        IOException named = assertThrows(IOException.class,
            () -> new JavaToolchain(name -> null, sdks, said::add).require(25, base + "/unchecked.zip", "1".repeat(64), false));
        assertTrue(named.getMessage().endsWith("and not " + "1".repeat(64)), named.getMessage());
        assertNothingLeft();

        Jdk installed = new JavaToolchain(name -> name.equals("MICRONAUT_JDK_SKIP_CHECKSUM") ? "true" : null, sdks, said::add)
            .require(25, base + "/unchecked.zip", false);

        assertEquals("25.0.6", installed.javaVersion());
        assertTrue(said.stream().anyMatch(line -> line.contains("(not checked: MICRONAUT_JDK_SKIP_CHECKSUM=true)")), said::toString);
        assertNothingLeft();
    }

    private Jdk require(String path) throws IOException {
        return new JavaToolchain(name -> null, sdks, said::add).require(25, base + path, false);
    }

    // a download that failed or was installed leaves no directory of its work behind
    private void assertNothingLeft() {
        if (!Files.isDirectory(sdks)) {
            return;
        }
        try (Stream<Path> entries = Files.list(sdks)) {
            assertFalse(entries.anyMatch(entry -> entry.getFileName().toString().startsWith(".download-")));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    // serves an archive, and beside it the file of its SHA-256 checksum
    private void serve(String path, byte[] archive) throws IOException {
        server.createContext(path, exchange -> send(exchange, 200, archive));
        try {
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive));
            server.createContext(path + ".sha256", exchange -> send(exchange, 200, (sha256 + "  archive\n").getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static void send(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
