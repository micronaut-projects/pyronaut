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
package io.micronaut.pyronaut.nativebuild;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where the reachability metadata repository is read from, and how it is read.
 */
class MetadataRepositoryDownloadTest {

    @TempDir
    Path tempDir;

    @Test
    void theRepositoryIsReadFromWhatTheProjectNamesOrElseFromMavenCentral() {
        assertEquals(URI.create("https://mirror.example.com/metadata.zip"), source(null, " https://mirror.example.com/metadata.zip "));
        assertEquals(URI.create("file:///srv/metadata.zip"), source(null, "file:///srv/metadata.zip"));
        for (String loopback : List.of("localhost", "127.0.0.1", "[::1]")) {
            assertEquals("http", source(null, "http://" + loopback + ":8080/metadata.zip").getScheme(), loopback);
        }
        assertEquals(URI.create("https://repo1.maven.org/maven2/org/graalvm/buildtools/graalvm-reachability-metadata/1.1.14/graalvm-reachability-metadata-1.1.14-repository.zip"),
            source(" 1.1.14 ", null));
        URI central = source(null, " ");
        assertEquals("repo1.maven.org", central.getHost());
        assertEquals(central, source(" ", null));
    }

    @Test
    void aRepositoryElsewhereOrOfAVersionThatIsNoneIsRefused() {
        for (String refused : List.of("http://example.com/metadata.zip", "ftp://example.com/metadata.zip", "http:///metadata.zip", "https://example.com/a b.zip")) {
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> source(null, refused), refused);
            assertTrue(failure.getMessage().startsWith("Invalid [tool.pyronaut.build.metadata] repository-url '" + refused + "'"), failure.getMessage());
        }
        for (String refused : List.of("../1.0", "-1.0", "1.0/../..")) {
            assertEquals("Invalid [tool.pyronaut.build.metadata] version '" + refused + "'",
                assertThrows(IllegalStateException.class, () -> source(refused, null), refused).getMessage());
        }
    }

    @Test
    void anArchiveOfAFileIsExtracted() throws IOException {
        Path archive = Files.write(tempDir.resolve("metadata.zip"), archive());
        Path extracted = tempDir.resolve("extracted");

        new PyronautNativeBuildMain.HttpMetadataRepositoryDownloader().download(archive.toUri(), extracted);

        assertEquals("[]", Files.readString(extracted.resolve("index.json")));
    }

    @Test
    void anArchiveIsDownloadedAndAFailureIsSaid() throws IOException {
        byte[] archive = archive();
        // the address the client connects to: a JVM that prefers IPv6 would otherwise bind ::1
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/metadata.zip", exchange -> {
            exchange.sendResponseHeaders(200, archive.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(archive);
            }
        });
        server.createContext("/missing.zip", exchange -> {
            byte[] text = "not found".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, text.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(text);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Path extracted = tempDir.resolve("downloaded");
            new PyronautNativeBuildMain.HttpMetadataRepositoryDownloader().download(URI.create(base + "/metadata.zip"), extracted);
            assertEquals("[]", Files.readString(extracted.resolve("index.json")));

            IOException failure = assertThrows(IOException.class,
                () -> new PyronautNativeBuildMain.HttpMetadataRepositoryDownloader().download(URI.create(base + "/missing.zip"), tempDir.resolve("missing")));
            assertEquals("HTTP 404 downloading reachability metadata from " + base + "/missing.zip", failure.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aDownloadIsReadNoFurtherThanItsLimit() throws IOException {
        URI source = URI.create("https://example.com/metadata.zip");
        try (InputStream within = new PyronautNativeBuildMain.BoundedInputStream(new ByteArrayInputStream(new byte[] {1, 2, 3}), 3, source)) {
            assertEquals(1, within.read());
            byte[] rest = new byte[4];
            assertEquals(2, within.read(rest, 0, 4));
            assertArrayEquals(new byte[] {2, 3, 0, 0}, rest);
            assertEquals(-1, within.read());
            assertEquals(-1, within.read(rest, 0, 4));
        }
        try (InputStream beyond = new PyronautNativeBuildMain.BoundedInputStream(new ByteArrayInputStream(new byte[] {1, 2, 3}), 2, source)) {
            IOException failure = assertThrows(IOException.class, () -> beyond.read(new byte[3], 0, 3));
            assertEquals("Reachability metadata download from " + source + " exceeds 2 bytes", failure.getMessage());
        }
        try (InputStream oneByOne = new PyronautNativeBuildMain.BoundedInputStream(new ByteArrayInputStream(new byte[] {1, 2}), 1, source)) {
            assertEquals(1, oneByOne.read());
            assertThrows(IOException.class, oneByOne::read);
        }
    }

    private static URI source(String version, String repositoryUrl) {
        return PyronautNativeBuildMain.metadataSource(new PyronautNativeBuildMain.MetadataOptions(true, version, repositoryUrl, List.of()));
    }

    private static byte[] archive() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("schemas/"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("index.json"));
            zip.write("[]".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
}
