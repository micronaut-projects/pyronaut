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

import io.micronaut.pyronaut.config.model.PyronautHome;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The JDK the tools and the application of a project run with: a GraalVM of the Java version the project needs or
 * a later one, since the run time of a guest language is compiled by the Graal compiler.
 *
 * <p>One is looked for where the user says, {@code JAVA_HOME}, then among those this tool or Pyronaut downloaded
 * before, in the {@code sdks} directory of Pyronaut's data home. Where there is none, one is downloaded there:
 * Oracle GraalVM from Oracle's download service, or what the project names. Nothing is installed anywhere else, and
 * nothing of the machine is changed.</p>
 */
public final class JavaToolchain {

    /**
     * The Java version Micronaut Core 5.3 and its guest languages need.
     */
    public static final int JAVA_VERSION = 25;

    private static final String DOWNLOADS = "https://gds.oracle.com/download/graal";
    // Oracle GraalVM for the JDK above, as its download service names the line
    private static final String DEFAULT_VERSION = JAVA_VERSION + "i4";

    private final Function<String, String> environment;
    private final Path sdks;
    private final Consumer<String> messages;

    /**
     * @param environment reads an environment variable
     * @param sdks        the directory downloaded JDKs are kept in
     * @param messages    receives what the user is told while a JDK is downloaded
     */
    public JavaToolchain(Function<String, String> environment, Path sdks, Consumer<String> messages) {
        this.environment = environment;
        this.sdks = sdks;
        this.messages = messages;
    }

    /**
     * @param messages receives what the user is told while a JDK is downloaded
     * @return the toolchain of this machine: its environment, and the JDKs Pyronaut keeps
     */
    public static JavaToolchain ofThisMachine(Consumer<String> messages) {
        return new JavaToolchain(System::getenv, PyronautHome.dataHome().resolve("sdks"), messages);
    }

    /**
     * Looks for a JDK without downloading one.
     *
     * @param javaVersion the Java version that is needed, or a later one
     * @return the JDK, where the machine has one
     */
    public Optional<Jdk> find(int javaVersion) {
        String configured = environment.apply("JAVA_HOME");
        if (configured != null && !configured.isBlank()) {
            Jdk jdk = Jdk.read(Path.of(configured));
            if (jdk != null && jdk.serves(javaVersion)) {
                return Optional.of(jdk);
            }
        }
        if (!Files.isDirectory(sdks)) {
            return Optional.empty();
        }
        List<Jdk> kept = new ArrayList<>();
        try (Stream<Path> directories = Files.list(sdks)) {
            for (Path directory : directories.filter(Files::isDirectory).sorted().toList()) {
                Jdk jdk = Jdk.read(directory);
                if (jdk != null && jdk.serves(javaVersion)) {
                    kept.add(jdk);
                }
            }
        } catch (IOException e) {
            return Optional.empty();
        }
        // the latest of those that serve
        return kept.stream().max(Comparator.comparing(Jdk::javaVersion, JavaToolchain::compareVersions));
    }

    /**
     * Finds a JDK, or downloads one.
     *
     * @param javaVersion the Java version that is needed, or a later one
     * @param downloadUrl where the project says its JDK is downloaded from, or null for Oracle GraalVM
     * @param offline     whether nothing may be downloaded
     * @return the JDK
     * @throws IOException           if the download fails
     * @throws IllegalStateException if there is none and none may or can be downloaded
     */
    public Jdk require(int javaVersion, String downloadUrl, boolean offline) throws IOException {
        Optional<Jdk> found = find(javaVersion);
        if (found.isPresent()) {
            return found.get();
        }
        String configured = environment.apply("JAVA_HOME");
        String why = configured == null || configured.isBlank() ? "JAVA_HOME is not set"
            : "JAVA_HOME, " + configured + ", is no GraalVM for Java " + javaVersion + " or later";
        if (offline) {
            throw new IllegalStateException("No GraalVM for Java " + javaVersion + " or later: " + why + ", none is kept in " + sdks
                + ", and --offline downloads none");
        }
        String url = downloadUrl != null && !downloadUrl.isBlank() ? downloadUrl : defaultDownload();
        Files.createDirectories(sdks);
        Jdk downloaded;
        // One download at a time: a second command that starts meanwhile, as the steps of a build do, waits for
        // the first and finds the JDK it installed
        try (FileChannel channel = FileChannel.open(sdks.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock lock = channel.lock()) {
            Optional<Jdk> installed = find(javaVersion);
            if (installed.isPresent()) {
                return installed.get();
            }
            messages.accept("No GraalVM for Java " + javaVersion + " or later (" + why + "): downloading one into " + sdks);
            downloaded = download(URI.create(url));
        }
        if (!downloaded.serves(javaVersion)) {
            throw new IllegalStateException(url + " is " + downloaded.describe() + ", and the project needs a GraalVM for Java " + javaVersion + " or later");
        }
        return downloaded;
    }

    /**
     * @return where Oracle GraalVM for this platform is downloaded from
     * @throws IllegalStateException if there is no build for this platform
     */
    static String defaultDownload() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String platform = os.contains("mac") ? "macos" : os.contains("win") ? "windows" : os.contains("linux") ? "linux" : null;
        String cpu = arch.equals("aarch64") || arch.equals("arm64") ? "aarch64" : arch.equals("x86_64") || arch.equals("amd64") ? "x64" : null;
        if (platform == null || cpu == null || platform.equals("macos") && cpu.equals("x64")) {
            throw new IllegalStateException("No GraalVM is downloaded for " + os + " on " + arch + ": install one and name it with JAVA_HOME");
        }
        return DOWNLOADS + "/" + DEFAULT_VERSION + "/latest/graalvm-jdk-" + DEFAULT_VERSION + "-" + JAVA_VERSION + "_" + platform + "-" + cpu + "_bin."
            + (platform.equals("windows") ? "zip" : "tar.gz");
    }

    // Downloads an archive of a JDK and unpacks it into a directory of its own among the kept ones
    private Jdk download(URI url) throws IOException {
        Files.createDirectories(sdks);
        String name = url.getPath().substring(url.getPath().lastIndexOf('/') + 1);
        Path working = Files.createTempDirectory(sdks, ".download-");
        try {
            Path archive = working.resolve(name);
            HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(30)).build();
            HttpResponse<InputStream> response;
            try {
                response = client.send(HttpRequest.newBuilder(url).header("User-Agent", "micronaut-cli").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while downloading " + url, e);
            }
            if (response.statusCode() != 200) {
                response.body().close();
                throw new IOException(url + " answered " + response.statusCode());
            }
            long size = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            messages.accept("Downloading " + name + (size > 0 ? ", " + size / (1024 * 1024) + " MB," : "") + " from " + url.getHost());
            try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(archive)) {
                byte[] buffer = new byte[1 << 16];
                long read = 0;
                long told = 0;
                int count;
                while ((count = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, count);
                    read += count;
                    if (size > 0 && (read - told) * 4 >= size) {
                        told = read;
                        messages.accept("  " + read * 100 / size + "%");
                    }
                }
                if (size > 0 && read != size) {
                    throw new IOException(url + " ended after " + read + " of " + size + " bytes");
                }
            }
            Path unpacked = Files.createDirectory(working.resolve("unpacked"));
            unpack(archive, unpacked);
            Path top;
            try (Stream<Path> entries = Files.list(unpacked)) {
                List<Path> directories = entries.filter(Files::isDirectory).toList();
                if (directories.size() != 1) {
                    throw new IOException(name + " does not hold one directory");
                }
                top = directories.get(0);
            }
            Path kept = sdks.resolve(top.getFileName().toString());
            if (!Files.exists(kept)) {
                try {
                    Files.move(top, kept, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(top, kept);
                }
            }
            Jdk jdk = Jdk.read(kept);
            if (jdk == null) {
                throw new IOException(name + " does not hold a JDK");
            }
            messages.accept("Installed " + jdk.describe() + " in " + kept);
            return jdk;
        } finally {
            deleteRecursively(working);
        }
    }

    // With the tar of the system, which every platform a JDK is downloaded for has, and which keeps the links and
    // the permissions of the archive as they are
    private static void unpack(Path archive, Path into) throws IOException {
        Process process = new ProcessBuilder("tar", "-xf", archive.toString(), "-C", into.toString()).redirectErrorStream(true).start();
        String said;
        try (InputStream output = process.getInputStream()) {
            said = new String(output.readAllBytes()).strip();
        }
        try {
            if (process.waitFor() != 0) {
                throw new IOException("Could not unpack " + archive.getFileName() + ": " + said);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while unpacking " + archive.getFileName(), e);
        }
    }

    private void deleteRecursively(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        } catch (IOException | UncheckedIOException e) {
            // What is left is a directory whose name starts with a dot, which no JDK is looked for in. Said, and
            // not thrown: this runs as a download ends, and what the download failed with is what the user needs
            messages.accept("Could not remove " + directory + ": " + e.getMessage());
        }
    }

    // 25.0.4 before 25.0.10: by their numbers, and whatever is no number last
    static int compareVersions(String left, String right) {
        String[] a = left.split("[.+_-]");
        String[] b = right.split("[.+_-]");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            long x = number(i < a.length ? a[i] : "0");
            long y = number(i < b.length ? b[i] : "0");
            if (x != y) {
                return Long.compare(x, y);
            }
        }
        return 0;
    }

    private static long number(String part) {
        try {
            return Long.parseLong(part);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
