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
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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

    // the executable Jdk.java() names on this platform
    private static final String JAVA = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java";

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
        assertEquals(plain.toAbsolutePath().normalize().resolve("bin").resolve(JAVA), read.java());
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
    void aJdkSetAsideOrUnpackedByADownloadAtWorkIsNotFound() throws IOException {
        Path sdks = directory.resolve("sdks");
        // where a download that replaces a kept JDK of an earlier Java has it for a while
        jdk("sdks/.download-1234", "25.0.4", "25.4.4");
        jdk("sdks/.download-1234/previous", "25.0.4", "25.4.4");

        assertTrue(toolchain(sdks, null, new ArrayList<>()).find(25).isEmpty());
    }

    @Test
    void aJdkKeptUnderAnotherNameThatStartsWithADotIsFoundWithoutADownload() throws IOException {
        Path sdks = directory.resolve("sdks");
        // as a download of an archive whose one directory is .graalvm keeps it
        Path kept = jdk("sdks/.graalvm", "25.0.4", "25.4.4");
        List<String> said = new ArrayList<>();

        assertEquals(kept, toolchain(sdks, null, said).require(25, null, true).home());
        assertEquals(List.of(), said);
    }

    @Test
    void theSizeAnExtendedHeaderGivesTheEntryThatFollowsIsTheSizeTheTarIsReadBy() throws IOException {
        // the extended header says the file is empty, and its own header says a block follows: the tar of the system
        // reads the next header where that block would be, and so does the check
        Path hidden = directory.resolve("hidden.tar.gz");
        try (OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(hidden))) {
            out.write(extendedHeader('x', "10 size=0\n"));
            out.write(tarHeader("graalvm-jdk-25/release", '0', 512));
            out.write(tarHeader("graalvm-jdk-25/device", '3', 0));
            out.write(new byte[1024]);
        }
        Path global = directory.resolve("global.tar.gz");
        try (OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(global))) {
            out.write(extendedHeader('g', "10 size=0\n"));
            out.write(new byte[1024]);
        }
        Path larger = directory.resolve("larger.tar.gz");
        try (OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(larger))) {
            out.write(extendedHeader('x', "13 size=1024\n"));
            out.write(tarHeader("graalvm-jdk-25/release", '0', 0));
            out.write(new byte[1024]);
            out.write(new byte[1024]);
        }

        IOException device = assertThrows(IOException.class, () -> JavaToolchain.checkTar(hidden, 1 << 20, 100));
        assertTrue(device.getMessage().contains("type 3"), device.getMessage());
        assertThrows(IOException.class, () -> JavaToolchain.checkTar(global, 1 << 20, 100));
        // the larger size the extended header gives is the one the limit is held to
        assertThrows(IOException.class, () -> JavaToolchain.checkTar(larger, 2048, 100));
        JavaToolchain.checkTar(larger, 1 << 20, 100);
    }

    @Test
    void anExtendedHeaderIsReadRecordByRecord() throws IOException {
        Path archive = Path.of("jdk.tar.gz");
        byte[] records = "20 path=a/long/name\n12 size=512\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(512, JavaToolchain.extendedSize(records, records.length, archive));
        byte[] none = "20 path=a/long/name\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(-1, JavaToolchain.extendedSize(none, none.length, archive));
        for (String invalid : new String[] {"8 size=0\n", "x size=0\n", "11 size=-1\n", "99 size=0\n", "10 size=0 "}) {
            byte[] bytes = invalid.getBytes(StandardCharsets.UTF_8);
            assertThrows(IOException.class, () -> JavaToolchain.extendedSize(bytes, bytes.length, archive), invalid);
        }
    }

    // An extended header of the tar format with its records, padded to whole blocks
    private static byte[] extendedHeader(char type, String records) {
        byte[] content = records.getBytes(StandardCharsets.UTF_8);
        byte[] header = tarHeader("PaxHeaders/entry", type, content.length);
        byte[] written = new byte[512 + (content.length + 511) / 512 * 512];
        System.arraycopy(header, 0, written, 0, 512);
        System.arraycopy(content, 0, written, 512, content.length);
        return written;
    }

    @Test
    void aTarIsReadBeforeItIsUnpackedAndRefusedWhereItHoldsMoreThanAJdkDoes() throws IOException {
        Path many = directory.resolve("many.tar.gz");
        Path sparse = directory.resolve("sparse.tar.gz");
        Path device = directory.resolve("device.tar.gz");
        Path fits = directory.resolve("fits.tar.gz");
        try (OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(many))) {
            for (int i = 0; i < 3; i++) {
                out.write(tarHeader("graalvm-jdk-25/file" + i, '0', 0));
            }
            out.write(new byte[1024]);
        }
        try (OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(sparse))) {
            out.write(tarHeader("graalvm-jdk-25/lib/modules", 'S', 0));
            out.write(new byte[1024]);
        }
        try (OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(device))) {
            out.write(tarHeader("graalvm-jdk-25/fifo", '6', 0));
            out.write(new byte[1024]);
        }
        try (OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(fits))) {
            out.write(tarHeader("graalvm-jdk-25/release", '0', 10));
            out.write(new byte[512]);
            out.write(new byte[1024]);
        }

        assertThrows(IOException.class, () -> JavaToolchain.checkTar(many, 1 << 20, 2));
        assertThrows(IOException.class, () -> JavaToolchain.checkTar(sparse, 1 << 20, 100));
        assertThrows(IOException.class, () -> JavaToolchain.checkTar(device, 1 << 20, 100));
        // an entry that says it is larger than the limit allows is refused before it is read
        assertThrows(IOException.class, () -> JavaToolchain.checkTar(fits, 768, 100));
        JavaToolchain.checkTar(many, 1 << 20, 3);
        JavaToolchain.checkTar(fits, 1 << 20, 100);
    }

    // A header of the tar format: a name, a type, and the size of what follows in octal digits
    private static byte[] tarHeader(String name, char type, long size) {
        byte[] header = new byte[512];
        byte[] named = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(named, 0, header, 0, named.length);
        byte[] octal = String.format("%011o", size).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(octal, 0, header, 124, octal.length);
        header[156] = (byte) type;
        return header;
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
        assertTrue(url.startsWith("https://download.oracle.com/graalvm/25/latest/graalvm-jdk-25_"), url);
        assertTrue(url.endsWith("_bin.tar.gz") || url.endsWith("_bin.zip"), url);
        assertEquals("https://download.oracle.com/graalvm/25/latest/graalvm-jdk-25_windows-x64_bin.zip",
            JavaToolchain.defaultDownloadFor("Windows 11", "amd64"));
        assertEquals("https://download.oracle.com/graalvm/25/latest/graalvm-jdk-25_linux-aarch64_bin.tar.gz",
            JavaToolchain.defaultDownloadFor("Linux", "aarch64"));
        assertThrows(IllegalStateException.class, () -> JavaToolchain.defaultDownloadFor("Windows 11", "aarch64"));
        assertThrows(IllegalStateException.class, () -> JavaToolchain.defaultDownloadFor("Mac OS X", "x86_64"));
    }

    @Test
    void jdkReadRequiresJavaBinaryAndNonBlankGraalVersion() throws IOException {
        Path noJavaBinary = Files.createDirectories(directory.resolve("no-bin"));
        Files.createDirectories(noJavaBinary.resolve("bin"));
        Files.writeString(noJavaBinary.resolve("release"), "JAVA_VERSION=\"25.0.4\"\nGRAALVM_VERSION=\"25.4.4\"\n");
        assertNull(Jdk.read(noJavaBinary));

        Path blankGraal = jdk("blank-graal", "25.0.4", "");
        Jdk read = Jdk.read(blankGraal);
        assertFalse(read.serves(25));
        assertNull(read.graalVmVersion());
    }

    @Test
    void requestingFutureJavaVersionWithoutCustomUrlFailsClearly() {
        JavaToolchain toolchain = toolchain(directory.resolve("sdks"), null, new ArrayList<>());
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> toolchain.require(26, null, false));
        assertTrue(ex.getMessage().contains("up to Java 25"), ex.getMessage());
    }

    @Test
    void zipUnpackSupportsValidZipAndRejectsZipSlip() throws IOException {
        Path validZip = directory.resolve("jdk.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(validZip))) {
            addZipEntry(zos, "graalvm-jdk-25/release", "JAVA_VERSION=\"25.0.4\"\nGRAALVM_VERSION=\"25.6.5\"\n");
            addZipEntry(zos, "graalvm-jdk-25/bin/java", "");
            addZipEntry(zos, "graalvm-jdk-25/bin/java.exe", "");
        }
        Path into = Files.createDirectories(directory.resolve("unpacked"));
        JavaToolchain.unpack(validZip, into);
        Jdk unpackedJdk = Jdk.read(into.resolve("graalvm-jdk-25"));
        assertTrue(unpackedJdk != null && unpackedJdk.serves(25));

        Path slipZip = directory.resolve("slip.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(slipZip))) {
            addZipEntry(zos, "../evil.txt", "pwned");
        }
        Path slipInto = Files.createDirectories(directory.resolve("slip-unpacked"));
        assertThrows(IOException.class, () -> JavaToolchain.unpack(slipZip, slipInto));
    }

    @Test
    void aZipIsUnpackedAsAZipWhateverItsFileIsNamed() throws IOException {
        // a download is named after the address asked for, which may redirect to a zip; GNU tar refuses a zip
        Path zip = directory.resolve("archive.tar.gz");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            addZipEntry(zos, "graalvm-jdk-25/release", "JAVA_VERSION=\"25.0.4\"\nGRAALVM_VERSION=\"25.6.5\"\n");
            addZipEntry(zos, "graalvm-jdk-25/bin/" + JAVA, "");
        }
        Path into = Files.createDirectories(directory.resolve("unpacked-zip"));
        JavaToolchain.unpack(zip, into);
        Jdk unpackedJdk = Jdk.read(into.resolve("graalvm-jdk-25"));
        assertTrue(unpackedJdk != null && unpackedJdk.serves(25));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void untarRejectsEscapingSymlinks() throws IOException, InterruptedException {
        Path staging = Files.createDirectories(directory.resolve("tar-src"));
        Path top = Files.createDirectories(staging.resolve("graalvm-jdk-25"));
        Files.createSymbolicLink(top.resolve("escape"), Path.of("../../outside"));
        Path archive = directory.resolve("evil.tar.gz");
        Process tar = new ProcessBuilder("tar", "-czf", archive.toString(), "-C", staging.toString(), "graalvm-jdk-25")
            .redirectErrorStream(true)
            .start();
        assertEquals(0, tar.waitFor());

        Path into = Files.createDirectories(directory.resolve("tar-unpacked"));
        assertThrows(IOException.class, () -> JavaToolchain.unpack(archive, into));
    }

    @Test
    void downloadRejectsInsecureRedirectsReplacesStaleKeptAndSerializesInJvm() throws Exception {
        byte[] zipBytes = createMockJdkZip("graalvm-jdk-25", "25.0.6", "25.6.5");
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(zipBytes));
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/redirect-evil", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://example.com/jdk.zip");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect-ok", exchange -> {
            exchange.getResponseHeaders().add("Location", "/graalvm-25.zip");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/graalvm-25.zip.sha256", exchange -> {
            byte[] digestBytes = (checksum + "  graalvm-25.zip\n").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, digestBytes.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(digestBytes);
            }
        });
        server.createContext("/graalvm-25.zip", exchange -> {
            hits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, zipBytes.length);
            exchange.getResponseBody().write(zipBytes);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Path sdks = directory.resolve("sdks");
            Files.createDirectories(sdks.resolve("graalvm-jdk-25")); // stale/corrupt kept dir

            assertThrows(IOException.class, () -> JavaToolchain.validateDownloadUri(URI.create("http://example.com/jdk.zip")));
            assertThrows(IOException.class, () -> toolchain(sdks, null, new ArrayList<>())
                .require(25, base + "/redirect-evil", false));

            List<String> messages = new ArrayList<>();
            JavaToolchain tc = toolchain(sdks, null, messages);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Callable<Jdk> task = () -> tc.require(25, base + "/redirect-ok", false);
                Future<Jdk> first = pool.submit(task);
                Future<Jdk> second = pool.submit(task);
                assertTrue(first.get().serves(25));
                assertTrue(second.get().serves(25));
            }
            assertEquals(1, hits.get());
        } finally {
            server.stop(0);
        }
    }

    private static byte[] createMockJdkZip(String dirName, String javaVersion, String graalVmVersion) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            addZipEntry(zos, dirName + "/release", "JAVA_VERSION=\"" + javaVersion + "\"\nGRAALVM_VERSION=\"" + graalVmVersion + "\"\n");
            addZipEntry(zos, dirName + "/bin/java", "");
            addZipEntry(zos, dirName + "/bin/java.exe", "");
        }
        return baos.toByteArray();
    }

    private static void addZipEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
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
            if (exchange.getRequestURI().getPath().endsWith(".sha256")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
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
            // Without an explicit checksum or companion .sha256, download fails closed by default
            Path others = directory.resolve("others");
            IOException missingChecksum = assertThrows(IOException.class,
                () -> new JavaToolchain(name -> null, others, said::add).require(25, url, null, false));
            assertTrue(missingChecksum.getMessage().contains("MICRONAUT_JDK_SKIP_CHECKSUM"), missingChecksum.getMessage());
            // When explicitly opted out, the computed checksum is logged and the JDK is unpacked
            new JavaToolchain(Map.of("MICRONAUT_JDK_SKIP_CHECKSUM", "true")::get, others, said::add).require(25, url, null, false);
            assertTrue(said.stream().anyMatch(line -> line.contains(checksum) && line.contains("MICRONAUT_JDK_SKIP_CHECKSUM")), said.toString());
            // a JDK older than the one asked for is not kept: kept, it would be found again, and no later download
            // could take its place
            Path older = directory.resolve("older");
            String message = assertThrows(IllegalStateException.class,
                () -> new JavaToolchain(Map.of("MICRONAUT_JDK_SKIP_CHECKSUM", "true")::get, older, said::add).require(26, url, null, false)).getMessage();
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
        // NO_PROXY=* disables proxies even with invalid port patterns nearby
        JavaToolchain wildcard = new JavaToolchain(Map.of("HTTPS_PROXY", "http://proxy.example:3128", "NO_PROXY", "badhost:notaport,*")::get, sdks, line -> { });
        assertTrue(wildcard.proxy(download).isEmpty());
        // proxy errors redact credentials
        List<String> warned = new ArrayList<>();
        JavaToolchain badCreds = new JavaToolchain(Map.of("HTTPS_PROXY", "https://alice:s3cr3t@bad host:notaport")::get, sdks, warned::add);
        assertTrue(badCreds.proxy(download).isEmpty());
        assertTrue(warned.stream().anyMatch(line -> line.contains("***@") && !line.contains("s3cr3t")), warned.toString());
        // a password with an @ of its own is hidden whole, and the warning is said once however often it is read
        warned.clear();
        JavaToolchain atInPassword = new JavaToolchain(Map.of("HTTPS_PROXY", "https://alice:p@ssw0rd@bad host:80")::get, sdks, warned::add);
        assertTrue(atInPassword.proxy(download).isEmpty());
        assertTrue(atInPassword.proxySelector().select(download).equals(List.of(java.net.Proxy.NO_PROXY)));
        assertEquals(1, warned.size(), warned.toString());
        assertTrue(warned.get(0).contains("https://***@bad host:80") && !warned.get(0).contains("ssw0rd"), warned.toString());
        assertEquals("http://***@proxy:3128", JavaToolchain.redactCredentials("http://alice:p@ss@proxy:3128"));
        assertEquals("proxy.example:3128", JavaToolchain.redactCredentials("proxy.example:3128"));

        // the proxy is chosen for each address a request goes to: a redirect to a host NO_PROXY names goes direct,
        // and one from such a host to another goes through the proxy
        java.net.ProxySelector each = named.proxySelector();
        assertEquals(java.net.Proxy.NO_PROXY, each.select(URI.create("https://mirror.internal.example/jdk.tar.gz")).get(0));
        assertEquals(3128, ((InetSocketAddress) each.select(download).get(0).address()).getPort());
        assertEquals(3128, ((InetSocketAddress) each.select(URI.create("https://other.example/jdk.tar.gz.sha256")).get(0).address()).getPort());
    }

    @Test
    void aReadThatEndsAsItIsGivenUpLeavesWhoCalledUninterrupted() throws IOException {
        InputStream body = new ByteArrayInputStream(new byte[0]);
        @SuppressWarnings("unchecked")
        HttpResponse<InputStream> response = (HttpResponse<InputStream>) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {HttpResponse.class}, (proxy, method, arguments) -> method.getName().equals("body") ? body : null);
        JavaToolchain toolchain = new JavaToolchain(name -> null, directory.resolve("sdks"), line -> { }).givingUpAfter(Duration.ofMillis(40));
        // a read that is busy past the time given, with nothing the interrupt of the watch stops, ends as it is given up
        String read = toolchain.readGivingUp(response, URI.create("https://example.com/jdk.tar.gz"), (in, progressed) -> {
            long until = System.nanoTime() + 400_000_000L;
            while (System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            return "read";
        });
        assertEquals("read", read);
        assertFalse(Thread.interrupted());

        // and an interrupt of whoever called is theirs, which ends the read and is kept
        InputStream stalled = new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    throw new java.io.InterruptedIOException("interrupted");
                }
                return -1;
            }
        };
        @SuppressWarnings("unchecked")
        HttpResponse<InputStream> waiting = (HttpResponse<InputStream>) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {HttpResponse.class}, (proxy, method, arguments) -> method.getName().equals("body") ? stalled : null);
        JavaToolchain patient = new JavaToolchain(name -> null, directory.resolve("sdks"), line -> { }).givingUpAfter(Duration.ofSeconds(30));
        Thread.currentThread().interrupt();
        assertThrows(java.io.InterruptedIOException.class, () -> patient.readGivingUp(waiting, URI.create("https://example.com/jdk.tar.gz"), (in, progressed) -> in.read()));
        assertTrue(Thread.interrupted());
    }

    @Test
    void aDownloadThatBringsNothingForAWhileIsGivenUpAndLeavesNothing() throws Exception {
        byte[] some = new byte[100];
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/stalls/", exchange -> {
            // the headers, a part of the body, and then nothing
            exchange.sendResponseHeaders(200, 1000);
            OutputStream body = exchange.getResponseBody();
            body.write(some);
            body.flush();
            try {
                done.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.createContext("/sha-stalls/jdk.tar.gz", exchange -> {
            exchange.sendResponseHeaders(200, some.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(some);
            }
        });
        server.createContext("/sha-stalls/jdk.tar.gz.sha256", exchange -> {
            exchange.sendResponseHeaders(200, 64);
            OutputStream body = exchange.getResponseBody();
            body.write("0123".getBytes(StandardCharsets.UTF_8));
            body.flush();
            try {
                done.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        Path sdks = directory.resolve("stalled-sdks");
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            for (String url : List.of(base + "/stalls/jdk.tar.gz", base + "/sha-stalls/jdk.tar.gz")) {
                JavaToolchain toolchain = new JavaToolchain(name -> null, sdks, line -> { }).givingUpAfter(Duration.ofMillis(500));
                long started = System.nanoTime();
                IOException stalled = assertThrows(IOException.class, () -> toolchain.require(25, url, null, false));
                assertTrue(stalled.getMessage().contains("brought nothing for"), stalled.getMessage());
                assertTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.SECONDS.toNanos(20), url);
                assertFalse(Thread.currentThread().isInterrupted());
                try (Stream<Path> kept = Files.list(sdks)) {
                    assertEquals(List.of(".lock"), kept.map(file -> file.getFileName().toString()).toList());
                }
            }
        } finally {
            done.countDown();
            server.stop(0);
        }
    }

    private Path jdk(String path, String javaVersion, String graalVmVersion) throws IOException {
        Path home = Files.createDirectories(directory.resolve(path));
        Path bin = Files.createDirectories(home.resolve("bin"));
        Files.writeString(bin.resolve(JAVA), "");
        Files.writeString(home.resolve("release"), "IMPLEMENTOR=\"Somebody\"\nJAVA_VERSION=\"" + javaVersion + "\"\n"
            + (graalVmVersion == null ? "" : "GRAALVM_VERSION=\"" + graalVmVersion + "\"\n"));
        return home;
    }
    @Test
    void anArchiveBeyondTheLimitsOrOfNoKnownKindIsNotUnpacked() throws IOException {
        Path zip = directory.resolve("big.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            addZipEntry(zos, "graalvm-jdk-25/release", "JAVA_VERSION=\"25.0.4\"\nGRAALVM_VERSION=\"25.6.5\"\n");
            addZipEntry(zos, "graalvm-jdk-25/lib/modules", "x".repeat(4096));
        }
        assertThrows(IOException.class, () -> JavaToolchain.unpack(zip, Files.createDirectories(directory.resolve("bytes")), 1024, 100));
        assertThrows(IOException.class, () -> JavaToolchain.unpack(zip, Files.createDirectories(directory.resolve("entries")), 1 << 20, 1));
        JavaToolchain.unpack(zip, Files.createDirectories(directory.resolve("fits")), 1 << 20, 100);

        Path gzip = directory.resolve("big.tar.gz");
        try (OutputStream out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(gzip))) {
            out.write(new byte[8192]);
        }
        assertThrows(IOException.class, () -> JavaToolchain.unpack(gzip, Files.createDirectories(directory.resolve("gzip")), 1024, 100));

        Path other = Files.writeString(directory.resolve("jdk.tar.xz"), "not an archive this command unpacks");
        assertThrows(IOException.class, () -> JavaToolchain.unpack(other, Files.createDirectories(directory.resolve("other"))));
    }

    @Test
    void aDownloadThatServesNotLeavesTheKeptJdkOfItsNameInPlace() throws Exception {
        byte[] older = createMockJdkZip("graalvm-jdk-25", "24.0.2", "24.2.2");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/graalvm.zip", exchange -> {
            exchange.sendResponseHeaders(200, older.length);
            exchange.getResponseBody().write(older);
            exchange.close();
        });
        server.start();
        try {
            Path sdks = directory.resolve("sdks");
            // a JDK kept under the name of the download, that serves Java 24 and not 25
            Path kept = jdk("sdks/graalvm-jdk-25", "24.0.1", "24.2.1");
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/graalvm.zip";
            assertThrows(IllegalStateException.class, () -> toolchain(sdks, null, new ArrayList<>()).require(25, url,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(older)), false));
            assertEquals("24.0.1", Jdk.read(kept).javaVersion());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aKeptJdkThatCannotBePutBackStaysReadableWhereTheFailureSaysEvenWhereTellingTheUserFails() throws Exception {
        byte[] newer = createMockJdkZip("graalvm-jdk-25", "25.0.6", "25.6.5");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/graalvm.zip", exchange -> {
            exchange.sendResponseHeaders(200, newer.length);
            exchange.getResponseBody().write(newer);
            exchange.close();
        });
        server.start();
        try {
            Path sdks = directory.resolve("sdks");
            // a JDK kept under the name of the download that does not serve Java 25: it is set aside for the new one
            Path kept = jdk("sdks/graalvm-jdk-25", "24.0.1", "24.2.1").toAbsolutePath().normalize();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/graalvm.zip";
            String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(newer));
            JavaToolchain toolchain = new JavaToolchain(name -> null, sdks, message -> {
                if (message.contains("is kept in")) {
                    throw new IllegalStateException("the terminal is gone");
                }
            }).directoryMove((from, to) -> {
                // nothing can be put where the JDK was kept: neither the new JDK, nor the previous one back
                if (to.toAbsolutePath().normalize().equals(kept)) {
                    throw new IOException("refused: " + to);
                }
                Files.move(from, to);
            });

            IOException failure = assertThrows(IOException.class, () -> toolchain.require(25, url, checksum, false));
            assertTrue(failure.getMessage().startsWith("refused"), failure.getMessage());
            List<String> suppressed = Arrays.stream(failure.getSuppressed()).map(Throwable::getMessage).toList();
            assertTrue(suppressed.contains("the terminal is gone"), suppressed.toString());
            String recovery = suppressed.stream().filter(message -> message.contains("could not be put back")).findFirst().orElseThrow();
            Path previous = Path.of(recovery.substring(recovery.indexOf(" is kept in ") + " is kept in ".length(), recovery.indexOf(": move it back")));
            assertTrue(previous.getFileName().toString().equals("previous") && previous.getParent().getFileName().toString().startsWith(".download-"), previous.toString());
            assertEquals("24.0.1", Jdk.read(previous).javaVersion());
            assertFalse(Files.exists(kept, LinkOption.NOFOLLOW_LINKS));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aProjectThatNeedsALaterJavaIsNotRunOnTheJdkKeptForAnEarlierOne() throws IOException {
        Path sdks = directory.resolve("sdks");
        jdk("sdks/graalvm-jdk-25", "25.0.4", "25.6.5");
        JavaToolchain toolchain = toolchain(sdks, null, new ArrayList<>());
        assertEquals("25.0.4", toolchain.require(25, null, true).javaVersion());
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> toolchain.require(26, null, true));
        assertTrue(failure.getMessage().contains("Java 26"), failure.getMessage());
    }
}
