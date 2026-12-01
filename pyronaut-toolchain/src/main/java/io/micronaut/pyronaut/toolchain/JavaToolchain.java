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
import java.net.InetSocketAddress;
import java.net.ProxySelector;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
    // how long a download may go without a byte before it is given up, with the lock on the kept JDKs it holds
    private static final Duration STALLED = Duration.ofSeconds(90);
    // an entry of NO_PROXY that names a port: host:port, *.domain:port or .domain:port
    private static final Pattern HOST_PORT = Pattern.compile("([^:\\[\\]]+):(\\d+)");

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
     * @param downloadUrl where the JDK is downloaded from, or null for Oracle GraalVM
     * @param offline     whether nothing may be downloaded
     * @return the JDK
     * @throws IOException           if the download fails
     * @throws IllegalStateException if there is none and none may or can be downloaded
     */
    public Jdk require(int javaVersion, String downloadUrl, boolean offline) throws IOException {
        return require(javaVersion, downloadUrl, null, offline);
    }

    /**
     * Finds a JDK, or downloads one. What is downloaded is run, and is kept for every project of the machine: where
     * it comes from is for the user of the machine to say and not for a project, and it comes over HTTPS, or from
     * the machine itself.
     *
     * @param javaVersion the Java version that is needed, or a later one
     * @param downloadUrl where the JDK is downloaded from, or null for Oracle GraalVM
     * @param sha256      the SHA-256 checksum the archive has to have, or null where none is known
     * @param offline     whether nothing may be downloaded
     * @return the JDK
     * @throws IOException           if the download fails, or the archive is not the one the checksum is of
     * @throws IllegalStateException if there is none and none may or can be downloaded
     */
    public Jdk require(int javaVersion, String downloadUrl, String sha256, boolean offline) throws IOException {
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
        URI from = URI.create(url);
        String host = from.getHost() == null ? "" : from.getHost();
        boolean here = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]");
        if (!"https".equalsIgnoreCase(from.getScheme()) && !("http".equalsIgnoreCase(from.getScheme()) && here)) {
            throw new IllegalStateException("A JDK is downloaded over HTTPS, and " + url + " is not: what is downloaded is run");
        }
        if (sha256 != null && !sha256.isBlank() && !sha256.strip().matches("[0-9a-fA-F]{64}")) {
            throw new IllegalStateException("Not a SHA-256 checksum for the JDK that is downloaded: " + sha256);
        }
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
            downloaded = download(from, sha256 == null || sha256.isBlank() ? null : sha256.strip().toLowerCase(Locale.ROOT), javaVersion);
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

    // Downloads an archive of a JDK and unpacks it into a directory of its own among the kept ones. A JDK that does
    // not serve the version is not kept: kept, it would be found again, and no later download could replace it.
    private Jdk download(URI url, String sha256, int javaVersion) throws IOException {
        Files.createDirectories(sdks);
        String path = url.getPath() == null ? "" : url.getPath();
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (name.isBlank()) {
            name = "JDK";
        }
        Path working = Files.createTempDirectory(sdks, ".download-");
        try {
            // under a name of its own: what the address ends in is told to the user and is no name of a file here
            Path archive = working.resolve(name.toLowerCase(Locale.ROOT).endsWith(".zip") ? "archive.zip" : "archive.tar.gz");
            HttpClient.Builder building = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(30));
            proxy(url).ifPresent(building::proxy);
            HttpClient client = building.build();
            HttpResponse<InputStream> response;
            try {
                // the time the answer may take to begin: what follows it is watched below
                response = client.send(HttpRequest.newBuilder(url).timeout(STALLED).header("User-Agent", "micronaut-cli").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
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
            MessageDigest digest = sha256Digest();
            AtomicLong progressed = new AtomicLong(System.nanoTime());
            Thread reading = Thread.currentThread();
            // A download that stops without ending would hold the lock on the kept JDKs for good, and every other
            // command of the machine with it: one that brings nothing for a while is given up.
            Thread watch = Thread.ofPlatform().daemon().name("micronaut-jdk-download").start(() -> {
                try {
                    while (System.nanoTime() - progressed.get() < STALLED.toNanos()) {
                        Thread.sleep(1000);
                    }
                    reading.interrupt();
                    response.body().close();
                } catch (InterruptedException | IOException e) {
                    // the download ended, or the stream was closed already
                }
            });
            try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(archive)) {
                byte[] buffer = new byte[1 << 16];
                long read = 0;
                long told = 0;
                int count;
                while ((count = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, count);
                    digest.update(buffer, 0, count);
                    progressed.set(System.nanoTime());
                    read += count;
                    if (size > 0 && (read - told) * 4 >= size) {
                        told = read;
                        messages.accept("  " + read * 100 / size + "%");
                    }
                }
                if (size > 0 && read != size) {
                    throw new IOException(url + " ended after " + read + " of " + size + " bytes");
                }
            } catch (IOException e) {
                if (System.nanoTime() - progressed.get() >= STALLED.toNanos()) {
                    Thread.interrupted();
                    throw new IOException("The download of " + url + " brought nothing for " + STALLED.toSeconds() + " seconds and was given up", e);
                }
                throw e;
            } finally {
                watch.interrupt();
            }
            String has = HexFormat.of().formatHex(digest.digest());
            if (sha256 != null && !sha256.equals(has)) {
                throw new IOException(name + " from " + url.getHost() + " is not the archive that was asked for: its SHA-256 checksum is " + has + " and not " + sha256);
            }
            if (sha256 == null) {
                messages.accept("  SHA-256 " + has + " (not checked: no checksum was given for it)");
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
            Jdk unpackedJdk = Jdk.read(top);
            if (unpackedJdk == null) {
                throw new IOException(name + " does not hold a JDK");
            }
            if (!unpackedJdk.serves(javaVersion)) {
                throw new IllegalStateException(url + " is " + unpackedJdk.describe() + ", and the project needs a GraalVM for Java " + javaVersion + " or later");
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

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // The proxy the environment names for an address, as the tools of the command line read it: HTTPS_PROXY or
    // HTTP_PROXY by the scheme, unless NO_PROXY names the host. A proxy that asks for a password is not served.
    Optional<ProxySelector> proxy(URI url) {
        String host = url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.ROOT);
        String excluded = named("NO_PROXY");
        if (excluded != null) {
            int port = url.getPort() >= 0 ? url.getPort() : "https".equalsIgnoreCase(url.getScheme()) ? 443 : 80;
            for (String pattern : excluded.split(",")) {
                String suffix = pattern.strip().toLowerCase(Locale.ROOT);
                // host:port excludes the host on that port only
                Matcher withPort = HOST_PORT.matcher(suffix);
                if (withPort.matches()) {
                    if (Integer.parseInt(withPort.group(2)) != port) {
                        continue;
                    }
                    suffix = withPort.group(1);
                }
                suffix = suffix.startsWith("*") ? suffix.substring(1) : suffix;
                if (suffix.equals("*") || !suffix.isEmpty() && (host.equals(suffix) || host.endsWith(suffix.startsWith(".") ? suffix : "." + suffix))) {
                    return Optional.empty();
                }
            }
        }
        String proxy = named("https".equalsIgnoreCase(url.getScheme()) ? "HTTPS_PROXY" : "HTTP_PROXY");
        if (proxy == null) {
            return Optional.empty();
        }
        try {
            URI address = URI.create(proxy.contains("://") ? proxy : "http://" + proxy);
            if (address.getHost() == null) {
                return Optional.empty();
            }
            return Optional.of(ProxySelector.of(new InetSocketAddress(address.getHost(), address.getPort() < 0 ? 80 : address.getPort())));
        } catch (IllegalArgumentException e) {
            messages.accept("The proxy the environment names is no address and is not used: " + proxy);
            return Optional.empty();
        }
    }

    private String named(String variable) {
        String value = environment.apply(variable);
        if (value == null || value.isBlank()) {
            value = environment.apply(variable.toLowerCase(Locale.ROOT));
        }
        return value == null || value.isBlank() ? null : value.strip();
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
