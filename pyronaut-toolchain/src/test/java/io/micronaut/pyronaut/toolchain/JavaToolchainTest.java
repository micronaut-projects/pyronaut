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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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

    private Path jdk(String path, String javaVersion, String graalVmVersion) throws IOException {
        Path home = Files.createDirectories(directory.resolve(path));
        Files.createDirectories(home.resolve("bin"));
        Files.writeString(home.resolve("release"), "IMPLEMENTOR=\"Somebody\"\nJAVA_VERSION=\"" + javaVersion + "\"\n"
            + (graalVmVersion == null ? "" : "GRAALVM_VERSION=\"" + graalVmVersion + "\"\n"));
        return home;
    }
}
