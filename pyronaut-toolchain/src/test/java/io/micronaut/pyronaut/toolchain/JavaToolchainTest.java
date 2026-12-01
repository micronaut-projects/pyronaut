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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which JDK a command runs with: the one the user names where it serves, then the latest of those kept, and where
 * none is there and none may be downloaded, a message that says what was looked at.
 */
class JavaToolchainTest {

    @TempDir
    Path directory;

    @Test
    void aJdkIsReadFromItsReleaseFileWhereverAnArchivePutIt() throws IOException {
        Path plain = jdk("plain", "25.0.4", "25.4.4");
        Path archived = jdk("archive/graalvm-jdk-25.0.5/Contents/Home", "25.0.5", "25.4.5");
        Path other = jdk("temurin", "25.0.4", null);

        Jdk read = Jdk.read(plain);
        assertEquals(plain.toAbsolutePath().normalize(), read.home());
        assertEquals("25.0.4", read.javaVersion());
        assertEquals(25, read.major());
        assertTrue(read.serves(25));
        assertFalse(read.serves(26));
        assertEquals(plain.toAbsolutePath().normalize().resolve("bin").resolve("java"), read.java());
        // below the directory an archive unpacks to, and on macOS below Contents/Home
        assertEquals(archived.toAbsolutePath().normalize(), Jdk.read(directory.resolve("archive")).home());
        // a JDK that is no GraalVM serves no project: the run time of a guest language wants the Graal compiler
        assertFalse(Jdk.read(other).serves(25));
        assertEquals("Java 25.0.4, no GraalVM", Jdk.read(other).describe());
        assertNull(Jdk.read(directory.resolve("nothing")));
    }

    @Test
    void theJdkOfJavaHomeIsTakenWhereItServesAndElseTheLatestOfThoseKept() throws IOException {
        Path sdks = directory.resolve("sdks");
        Path old = jdk("sdks/graalvm-jdk-25.0.4", "25.0.4", "25.4.4");
        Path latest = jdk("sdks/graalvm-jdk-25.0.10/Contents/Home", "25.0.10", "25.4.10");
        jdk("sdks/graalvm-jdk-24", "24.0.2", "24.2.2");
        Path named = jdk("named", "26.0.1", "26.0.1");
        Path temurin = jdk("temurin", "25.0.4", null);

        // the one the user names
        assertEquals(named.toAbsolutePath().normalize(), toolchain(sdks, named, new ArrayList<>()).find(25).orElseThrow().home());
        // one that does not serve is passed over: no GraalVM, or an earlier Java
        assertEquals(latest.toAbsolutePath().normalize(), toolchain(sdks, temurin, new ArrayList<>()).find(25).orElseThrow().home());
        assertEquals(latest.toAbsolutePath().normalize(), toolchain(sdks, null, new ArrayList<>()).find(25).orElseThrow().home());
        assertTrue(toolchain(sdks, old, new ArrayList<>()).find(26).isEmpty());
        // 25.0.10 is later than 25.0.4, which a comparison of texts would not say
        assertTrue(JavaToolchain.compareVersions("25.0.10", "25.0.4") > 0);
    }

    @Test
    void whereNoneIsThereAndNoneMayBeDownloadedTheMessageSaysWhatWasLookedAt() throws IOException {
        Path sdks = directory.resolve("sdks");
        Path temurin = jdk("temurin", "25.0.4", null);
        List<String> said = new ArrayList<>();

        IllegalStateException none = assertThrows(IllegalStateException.class, () -> toolchain(sdks, null, said).require(25, null, true));
        assertTrue(none.getMessage().contains("JAVA_HOME is not set"), none.getMessage());
        assertTrue(none.getMessage().contains(sdks.toString()), none.getMessage());
        IllegalStateException unfit = assertThrows(IllegalStateException.class, () -> toolchain(sdks, temurin, said).require(25, null, true));
        assertTrue(unfit.getMessage().contains("is no GraalVM for Java 25 or later"), unfit.getMessage());
        // nothing was said of a download, and nothing was written
        assertEquals(List.of(), said);
        assertFalse(Files.exists(sdks));
    }

    @Test
    void theDownloadOfThisPlatformIsOracleGraalVmForTheJavaVersion() {
        String url = JavaToolchain.defaultDownload();
        assertTrue(url.startsWith("https://gds.oracle.com/download/graal/25i4/latest/graalvm-jdk-25i4-25_"), url);
        assertTrue(url.endsWith("_bin.tar.gz") || url.endsWith("_bin.zip"), url);
    }

    private JavaToolchain toolchain(Path sdks, Path javaHome, List<String> said) {
        Map<String, String> environment = javaHome == null ? Map.of() : Map.of("JAVA_HOME", javaHome.toString());
        return new JavaToolchain(environment::get, sdks, said::add);
    }

    @Test
    void aJdkIsDownloadedOverHttpsOrFromThisMachineAndIsTheArchiveItsChecksumIsOf() throws Exception {
        jdk("packed/graalvm-jdk-25.0.9", "25.0.9", "25.4.9");
        Path archive = directory.resolve("graalvm.tar.gz");
        assertEquals(0, new ProcessBuilder("tar", "-czf", archive.toString(), "-C", directory.resolve("packed").toString(), "graalvm-jdk-25.0.9").inheritIO().start().waitFor());
        byte[] bytes = Files.readAllBytes(archive);
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jdk/", exchange -> {
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(bytes);
            }
        });
        server.start();
        Path sdks = directory.resolve("sdks");
        List<String> said = new ArrayList<>();
        JavaToolchain toolchain = new JavaToolchain(name -> null, sdks, said::add);
        try {
            // what ends the address is no name of a file here: it may be nothing
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/jdk/";
            // an archive that is not the one the checksum is of is not unpacked, and nothing of it is kept
            IOException refused = assertThrows(IOException.class, () -> toolchain.require(25, url, "0".repeat(64), false));
            assertTrue(refused.getMessage().contains("is not the archive that was asked for"), refused.getMessage());
            assertTrue(refused.getMessage().contains(checksum), refused.getMessage());
            assertTrue(toolchain.find(25).isEmpty());
            try (Stream<Path> kept = Files.list(sdks)) {
                assertEquals(List.of(".lock"), kept.map(file -> file.getFileName().toString()).toList());
            }
            Jdk jdk = toolchain.require(25, url, checksum.toUpperCase(Locale.ROOT), false);
            assertEquals("25.0.9", jdk.javaVersion());
            assertEquals(sdks.resolve("graalvm-jdk-25.0.9").toAbsolutePath().normalize(), jdk.home());
            // and where no checksum is given, the one the archive has is said
            Path others = directory.resolve("others");
            new JavaToolchain(name -> null, others, said::add).require(25, url, null, false);
            assertTrue(said.stream().anyMatch(line -> line.contains(checksum) && line.contains("not checked")), said.toString());
            // a JDK older than the one asked for is not kept: kept, it would be found again, and no later download
            // could take its place
            Path older = directory.resolve("older");
            String message = assertThrows(IllegalStateException.class, () -> new JavaToolchain(name -> null, older, said::add).require(26, url, null, false)).getMessage();
            assertTrue(message.contains("needs a GraalVM for Java 26"), message);
            try (Stream<Path> kept = Files.list(older)) {
                assertEquals(List.of(".lock"), kept.map(file -> file.getFileName().toString()).toList());
            }
        } finally {
            server.stop(0);
        }
        // from another machine a JDK comes over HTTPS: what is downloaded is run
        for (String address : List.of("http://example.com/jdk.tar.gz", "ftp://example.com/jdk.tar.gz", "file:///tmp/jdk.tar.gz", "jdk.tar.gz")) {
            String message = assertThrows(IllegalStateException.class, () -> toolchain.require(26, address, null, false)).getMessage();
            assertTrue(message.contains("over HTTPS"), message);
        }
        assertTrue(assertThrows(IllegalStateException.class, () -> toolchain.require(26, "https://example.com/jdk.tar.gz", "abc", false)).getMessage().contains("Not a SHA-256 checksum"));
    }

    @Test
    void theProxyOfTheEnvironmentIsTheOneADownloadGoesThrough() {
        Path sdks = directory.resolve("sdks");
        JavaToolchain named = new JavaToolchain(Map.of("HTTPS_PROXY", "http://proxy.example:3128", "NO_PROXY", "localhost, .internal.example,*.lab.example")::get, sdks, line -> { });
        URI download = URI.create("https://downloads.example.com/jdk.tar.gz");
        InetSocketAddress proxy = (InetSocketAddress) named.proxy(download).orElseThrow().select(download).get(0).address();
        assertEquals("proxy.example", proxy.getHostString());
        assertEquals(3128, proxy.getPort());
        assertTrue(named.proxy(URI.create("https://mirror.internal.example/jdk.tar.gz")).isEmpty());
        assertTrue(named.proxy(URI.create("https://a.lab.example/jdk.tar.gz")).isEmpty());
        assertTrue(named.proxy(URI.create("https://localhost/jdk.tar.gz")).isEmpty());
        // a proxy for HTTPS is none for HTTP
        assertTrue(named.proxy(URI.create("http://localhost.example/jdk.tar.gz")).isEmpty());
        // as tools write it too: in small letters, and without a scheme
        JavaToolchain small = new JavaToolchain(Map.of("https_proxy", "proxy.example:8080")::get, sdks, line -> { });
        assertEquals(8080, ((InetSocketAddress) small.proxy(download).orElseThrow().select(download).get(0).address()).getPort());
        assertTrue(new JavaToolchain(Map.<String, String>of()::get, sdks, line -> { }).proxy(download).isEmpty());
        // an entry with a port excludes the host on that port only, the one of the scheme where the address has none
        JavaToolchain ported = new JavaToolchain(Map.of("HTTPS_PROXY", "http://proxy.example:3128", "NO_PROXY", "downloads.example.com:443,.mirror.example:8443")::get, sdks, line -> { });
        assertTrue(ported.proxy(download).isEmpty());
        assertTrue(ported.proxy(URI.create("https://downloads.example.com:8443/jdk.tar.gz")).isPresent());
        assertTrue(ported.proxy(URI.create("https://a.mirror.example:8443/jdk.tar.gz")).isEmpty());
        assertTrue(ported.proxy(URI.create("https://a.mirror.example/jdk.tar.gz")).isPresent());
    }

    private Path jdk(String path, String javaVersion, String graalVmVersion) throws IOException {
        Path home = Files.createDirectories(directory.resolve(path));
        Files.createDirectories(home.resolve("bin"));
        Files.writeString(home.resolve("release"), "IMPLEMENTOR=\"Somebody\"\nJAVA_VERSION=\"" + javaVersion + "\"\n"
            + (graalVmVersion == null ? "" : "GRAALVM_VERSION=\"" + graalVmVersion + "\"\n"));
        return home;
    }
}
