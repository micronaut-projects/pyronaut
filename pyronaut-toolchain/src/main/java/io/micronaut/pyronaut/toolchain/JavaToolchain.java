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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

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
     * The Java version Micronaut Core 5.4 and its guest languages need.
     */
    public static final int JAVA_VERSION = 25;

    // what a download of a JDK may come to: an archive of GraalVM is some hundreds of megabytes, and unpacked about
    // a gigabyte; well beyond either, what is downloaded or unpacked is no JDK
    static final long MAX_ARCHIVE_BYTES = 2L * 1024 * 1024 * 1024;
    static final long MAX_UNPACKED_BYTES = 6L * 1024 * 1024 * 1024;
    static final int MAX_ENTRIES = 200_000;

    private static final String DOWNLOADS = "https://download.oracle.com/graalvm";
    private static final String HTTPS = "https";
    private static final String HTTP = "http";
    private static final String SKIP_CHECKSUM_ENV = "MICRONAUT_JDK_SKIP_CHECKSUM";
    private static final String MACOS = "macos";
    private static final String WINDOWS = "windows";
    private static final String AARCH64 = "aarch64";
    private static final String X64 = "x64";
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_CHECKSUM_BYTES = 8 * 1024;
    // how long a download may go without a byte before it is given up, with the lock on the kept JDKs it holds
    private static final Duration STALLED = Duration.ofSeconds(90);
    // an entry of NO_PROXY that names a port: host:port, *.domain:port or .domain:port
    private static final Pattern HOST_PORT = Pattern.compile("([^:\\[\\]]+):(\\d+)");
    private static final Pattern SHA256_PATTERN = Pattern.compile("[0-9a-fA-F]{64}");
    // the directories of the downloads at work, beside the JDKs that are kept
    private static final String DOWNLOAD_PREFIX = ".download-";
    private static final int TAR_BLOCK = 512;
    private static final int MAX_TAR_ATTRIBUTES = 1024 * 1024;
    private static final ConcurrentMap<Path, Object> DOWNLOAD_LOCKS = new ConcurrentHashMap<>();

    private final Function<String, String> environment;
    private final Path sdks;
    private final Consumer<String> messages;
    // how a JDK is moved between the directory it is kept in and the download: a test makes a move fail with it
    private DirectoryMove directoryMove = JavaToolchain::move;

    /**
     * @param environment reads an environment variable
     * @param sdks        the directory downloaded JDKs are kept in
     * @param messages    receives what the user is told while a JDK is downloaded
     */
    // the proxies the environment names that are no address, which are said once
    private final Set<String> warnedProxies = ConcurrentHashMap.newKeySet();
    // how long a download may bring nothing before it is given up
    private Duration stalled = STALLED;

    public JavaToolchain(Function<String, String> environment, Path sdks, Consumer<String> messages) {
        this.environment = environment;
        this.sdks = sdks;
        this.messages = messages;
    }

    /**
     * @param directoryMove how the JDKs of a download are moved into and out of the directory they are kept in
     * @return this toolchain
     */
    JavaToolchain directoryMove(DirectoryMove directoryMove) {
        this.directoryMove = directoryMove;
        return this;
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
            // a download at work is no JDK kept; a JDK whose directory starts with another dot is
            for (Path directory : directories.filter(Files::isDirectory)
                .filter(directory -> !directory.getFileName().toString().startsWith(DOWNLOAD_PREFIX)).sorted().toList()) {
                Jdk jdk = Jdk.read(directory);
                if (jdk != null && jdk.serves(javaVersion)) {
                    kept.add(jdk);
                }
            }
        } catch (IOException _) {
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
        boolean customUrl = downloadUrl != null && !downloadUrl.isBlank();
        if (!customUrl && javaVersion > JAVA_VERSION) {
            throw new IllegalStateException("Oracle GraalVM is only downloaded up to Java " + JAVA_VERSION
                + ", and the project needs Java " + javaVersion + ": install one and name it with JAVA_HOME");
        }
        String url = customUrl ? downloadUrl : defaultDownload();
        URI from = downloadUri(url);
        String expectedSha256 = expectedSha256(sha256);
        Jdk downloaded = downloadOnce(javaVersion, why, from, expectedSha256);
        if (!downloaded.serves(javaVersion)) {
            throw new IllegalStateException(url + " is " + downloaded.describe() + ", and the project needs a GraalVM for Java " + javaVersion + " or later");
        }
        return downloaded;
    }

    // The address a JDK is downloaded from, which is one over HTTPS, or one of the machine itself
    private static URI downloadUri(String url) {
        URI from;
        try {
            from = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("A JDK is downloaded over HTTPS, and " + url + " is not: what is downloaded is run", e);
        }
        if (!allowedScheme(from)) {
            throw new IllegalStateException("A JDK is downloaded over HTTPS, and " + url + " is not: what is downloaded is run");
        }
        return from;
    }

    // The checksum that is named, in lower case, or null where none is
    private static String expectedSha256(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return null;
        }
        String stripped = sha256.strip();
        if (!SHA256_PATTERN.matcher(stripped).matches()) {
            throw new IllegalStateException("Not a SHA-256 checksum for the JDK that is downloaded: " + sha256);
        }
        return stripped.toLowerCase(Locale.ROOT);
    }

    // One download at a time: both within this JVM and across processes, a second command waits for the first and
    // finds the JDK it installed
    private Jdk downloadOnce(int javaVersion, String why, URI from, String expectedSha256) throws IOException {
        Path normalizedSdks = sdks.toAbsolutePath().normalize();
        Files.createDirectories(normalizedSdks);
        Object jvmLock = DOWNLOAD_LOCKS.computeIfAbsent(normalizedSdks, ignored -> new Object());
        synchronized (jvmLock) {
            try (FileChannel channel = FileChannel.open(normalizedSdks.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var _ = channel.lock()) {
                Optional<Jdk> installed = find(javaVersion);
                if (installed.isPresent()) {
                    return installed.get();
                }
                messages.accept("No GraalVM for Java " + javaVersion + " or later (" + why + "): downloading one into " + sdks);
                return download(from, expectedSha256, javaVersion);
            }
        }
    }

    /**
     * @return where Oracle GraalVM for this platform is downloaded from
     * @throws IllegalStateException if there is no build for this platform
     */
    static String defaultDownload() {
        return defaultDownloadFor(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    static String defaultDownloadFor(String osName, String osArch) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        String platform = platformOf(os);
        String cpu = cpuOf(arch);
        if (platform == null || cpu == null || !hasBuild(platform, cpu)) {
            throw new IllegalStateException("No GraalVM is downloaded for " + os + " on " + arch + ": install one and name it with JAVA_HOME");
        }
        return DOWNLOADS + "/" + JAVA_VERSION + "/latest/graalvm-jdk-" + JAVA_VERSION + "_" + platform + "-" + cpu + "_bin."
            + (platform.equals(WINDOWS) ? "zip" : "tar.gz");
    }

    // The name of the operating system in the names of the downloads, or null for one there is none for
    private static String platformOf(String os) {
        if (os.contains("mac")) {
            return MACOS;
        }
        if (os.contains("win")) {
            return WINDOWS;
        }
        if (os.contains("linux")) {
            return "linux";
        }
        return null;
    }

    // The name of the processor in the names of the downloads, or null for one there is none for
    private static String cpuOf(String arch) {
        if (arch.equals(AARCH64) || arch.equals("arm64")) {
            return AARCH64;
        }
        if (arch.equals("x86_64") || arch.equals("amd64")) {
            return X64;
        }
        return null;
    }

    // There is no GraalVM for macOS on Intel, nor for Windows on ARM
    private static boolean hasBuild(String platform, String cpu) {
        return !(platform.equals(MACOS) && cpu.equals(X64))
            && !(platform.equals(WINDOWS) && cpu.equals(AARCH64));
    }

    // Downloads an archive of a JDK and unpacks it into a directory of its own among the kept ones. A JDK that does
    // not serve the version is not kept: kept, it would be found again, and no later download could replace it.
    private Jdk download(URI url, String sha256, int javaVersion) throws IOException {
        Path normalizedSdks = sdks.toAbsolutePath().normalize();
        Files.createDirectories(normalizedSdks);
        validateDownloadUri(url);
        String name = archiveName(url);
        Path working = Files.createTempDirectory(normalizedSdks, DOWNLOAD_PREFIX);
        // set where the JDK that was kept could not be put back: what is left of the download is then left too
        boolean keepWorking = false;
        try {
            // under a name of its own: what the address ends in is told to the user and is no name of a file here
            Path archive = working.resolve(name.toLowerCase(Locale.ROOT).endsWith(".zip") ? "archive.zip" : "archive.tar.gz");
            fetch(url, archive, name, sha256);
            Path unpacked = Files.createDirectory(working.resolve("unpacked"));
            unpack(archive, unpacked, MAX_UNPACKED_BYTES, MAX_ENTRIES);
            Path top = topDirectory(unpacked, name);
            checkUnpacked(Jdk.read(top), name, url, javaVersion);
            Path kept = normalizedSdks.resolve(top.getFileName().toString()).normalize();
            if (!kept.getParent().equals(normalizedSdks)) {
                throw new IOException(name + " resolves outside " + normalizedSdks);
            }
            Jdk existing = Files.exists(kept, LinkOption.NOFOLLOW_LINKS) ? Jdk.read(kept) : null;
            if (existing != null && existing.serves(javaVersion)) {
                messages.accept("Using existing " + existing.describe() + " in " + kept);
                return existing;
            }
            // set aside, and removed with the rest of the download only once the new one is in its place
            Path previous = setAside(kept, working);
            Jdk jdk;
            try {
                jdk = moveIntoPlace(top, kept, name);
            } catch (IOException | RuntimeException e) {
                if (previous != null) {
                    // the download holds the only copy of the previous JDK until it is back in its place
                    keepWorking = true;
                    if (putBack(previous, kept, working, e)) {
                        keepWorking = false;
                    }
                }
                throw e;
            }
            messages.accept("Installed " + jdk.describe() + " in " + kept);
            return jdk;
        } finally {
            if (!keepWorking) {
                deleteRecursively(working);
            }
        }
    }

    // What was unpacked is a JDK that serves the version
    private static void checkUnpacked(Jdk unpackedJdk, String name, URI url, int javaVersion) throws IOException {
        if (unpackedJdk == null) {
            throw new IOException(name + " does not hold a JDK");
        }
        if (!unpackedJdk.serves(javaVersion)) {
            throw new IllegalStateException(url + " is " + unpackedJdk.describe() + ", and the project needs a GraalVM for Java " + javaVersion + " or later");
        }
    }

    // Moves a JDK that is kept under the name of the new one into the download, or null where there is none
    private Path setAside(Path kept, Path working) throws IOException {
        if (!Files.exists(kept, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Path previous = working.resolve("previous");
        directoryMove.move(kept, previous);
        return previous;
    }

    private String fetchCompanionSha256(HttpClient client, URI resolvedArchiveUri) throws IOException {
        URI checksumUri = companionSha256Uri(resolvedArchiveUri);
        HttpResponse<InputStream> response = sendWithValidatedRedirects(client, checksumUri, Duration.ofSeconds(30));
        int status = response.statusCode();
        if (status != 200) {
            response.body().close();
            throw new IOException("Cannot verify SHA-256 checksum for " + resolvedArchiveUri
                + ": " + checksumUri + " answered " + status
                + ". Set " + SKIP_CHECKSUM_ENV + "=true to bypass checksum verification.");
        }
        byte[] bytes = readGivingUp(response, checksumUri, (in, progressed) -> {
            byte[] read = new byte[MAX_CHECKSUM_BYTES + 1];
            int length = 0;
            int count;
            while (length < read.length && (count = in.read(read, length, read.length - length)) >= 0) {
                length += count;
                progressed.set(System.nanoTime());
            }
            return Arrays.copyOf(read, length);
        });
        if (bytes.length > MAX_CHECKSUM_BYTES) {
            throw new IOException("Checksum response from " + checksumUri + " exceeds " + MAX_CHECKSUM_BYTES + " bytes");
        }
        String text = new String(bytes, StandardCharsets.UTF_8).strip();
        String token = text.isEmpty() ? "" : text.split("\\s+")[0];
        if (!SHA256_PATTERN.matcher(token).matches()) {
            throw new IOException("Invalid SHA-256 checksum content from " + checksumUri + ": " + text);
        }
        return token.toLowerCase(Locale.ROOT);
    }

    private static URI companionSha256Uri(URI archiveUri) throws IOException {
        String raw = archiveUri.toString();
        int queryOrFragment = raw.indexOf('?');
        int fragment = raw.indexOf('#');
        if (fragment >= 0 && (queryOrFragment < 0 || fragment < queryOrFragment)) {
            queryOrFragment = fragment;
        }
        String base = queryOrFragment >= 0 ? raw.substring(0, queryOrFragment) : raw;
        try {
            return URI.create(base + ".sha256");
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid companion checksum URI for " + archiveUri, e);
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
        return proxyFor(url).map(proxy -> ProxySelector.of((InetSocketAddress) proxy.address()));
    }

    // The proxies of the environment chosen for each address a request goes to, as curl chooses them: a redirect to
    // another host, and the .sha256 file beside the archive, are each sent as NO_PROXY and the scheme say for theirs
    ProxySelector proxySelector() {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return List.of(proxyFor(uri).orElse(Proxy.NO_PROXY));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException e) {
                // the request fails with the error, which is reported
            }
        };
    }

    private Optional<Proxy> proxyFor(URI url) {
        String host = url.getHost() == null ? "" : url.getHost().toLowerCase(Locale.ROOT);
        if (excludedFromProxy(url, host)) {
            return Optional.empty();
        }
        String proxy = named(HTTPS.equalsIgnoreCase(url.getScheme()) ? "HTTPS_PROXY" : "HTTP_PROXY");
        if (proxy == null) {
            return Optional.empty();
        }
        try {
            URI address = URI.create(proxy.contains("://") ? proxy : HTTP + "://" + proxy);
            if (address.getHost() == null) {
                return Optional.empty();
            }
            return Optional.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(address.getHost(), address.getPort() < 0 ? 80 : address.getPort())));
        } catch (IllegalArgumentException _) {
            // said once, though it is read for each request
            if (warnedProxies.add(proxy)) {
                messages.accept("The proxy the environment names is no address and is not used: " + redactCredentials(proxy));
            }
            return Optional.empty();
        }
    }

    // Whether NO_PROXY names the host of the address
    private boolean excludedFromProxy(URI url, String host) {
        String excluded = named("NO_PROXY");
        if (excluded == null) {
            return false;
        }
        int port = url.getPort() >= 0 ? url.getPort() : defaultPort(url.getScheme());
        for (String pattern : excluded.split(",")) {
            if (excludes(pattern.strip().toLowerCase(Locale.ROOT), host, port)) {
                return true;
            }
        }
        return false;
    }

    private static int defaultPort(String scheme) {
        return HTTPS.equalsIgnoreCase(scheme) ? 443 : 80;
    }

    // Whether an entry of NO_PROXY names the host on the port: *, a host, a domain, and either on a port only
    private static boolean excludes(String entry, String host, int port) {
        String suffix = entry;
        // host:port excludes the host on that port only
        Matcher withPort = HOST_PORT.matcher(suffix);
        if (withPort.matches()) {
            Integer excludedPort = parsePort(withPort.group(2));
            if (excludedPort == null || excludedPort != port) {
                return false;
            }
            suffix = withPort.group(1);
        }
        if (suffix.equals("*")) {
            return true;
        }
        suffix = suffix.startsWith("*") ? suffix.substring(1) : suffix;
        return !suffix.isEmpty() && (host.equals(suffix) || host.endsWith(suffix.startsWith(".") ? suffix : "." + suffix));
    }

    private static Integer parsePort(String raw) {
        try {
            int parsed = Integer.parseInt(raw);
            return parsed > 0 && parsed <= 65535 ? parsed : null;
        } catch (NumberFormatException _) {
            return null;
        }
    }

    // The address with what is before its last @ hidden: a password may hold an @ of its own, which a malformed
    // address, the one that is told, has not encoded. An @ of the path is taken for one of the password as well,
    // which hides more of an address than there is to hide and nothing that should be seen.
    static String redactCredentials(String value) {
        int schemeEnd = value.indexOf("://");
        int start = schemeEnd >= 0 ? schemeEnd + 3 : 0;
        int at = value.lastIndexOf('@');
        if (at < start) {
            return value;
        }
        return value.substring(0, start) + "***@" + value.substring(at + 1);
    }

    private String named(String variable) {
        String value = environment.apply(variable);
        if (value == null || value.isBlank()) {
            value = environment.apply(variable.toLowerCase(Locale.ROOT));
        }
        return value == null || value.isBlank() ? null : value.strip();
    }

    /**
     * @param giveUp how long a download may bring nothing before it is given up, which a test shortens
     * @return this toolchain
     */
    JavaToolchain givingUpAfter(Duration giveUp) {
        this.stalled = giveUp;
        return this;
    }

    // The name of the archive a download is told to the user by: the last part of its address, where that is a name
    private static String archiveName(URI url) {
        String urlPath = url.getPath();
        String rawName = urlPath == null ? "" : urlPath.substring(urlPath.lastIndexOf('/') + 1);
        return rawName.isBlank() || rawName.equals(".") || rawName.equals("..") || rawName.contains("\0")
            ? "jdk-archive"
            : rawName;
    }

    // Downloads the archive, following redirects to HTTPS only, through the proxy the environment names, refuses
    // one larger than a JDK is, and checks its SHA-256 checksum
    private void fetch(URI url, Path archive, String name, String sha256) throws IOException {
        MessageDigest digest = sha256Digest();
        HttpClient.Builder building = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(30));
        building.proxy(proxySelector());
        try (HttpClient client = building.build()) {
            HttpResponse<InputStream> response = sendWithValidatedRedirects(client, url, stalled);
            if (response.statusCode() != 200) {
                response.body().close();
                throw new IOException(url + " answered " + response.statusCode());
            }
            URI resolvedArchiveUri = response.uri();
            long size = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (size > MAX_ARCHIVE_BYTES) {
                response.body().close();
                throw new IOException(url + " is " + size + " bytes, more than a JDK is");
            }
            messages.accept("Downloading " + name + (size > 0 ? ", " + size / (1024 * 1024) + " MB," : "") + " from " + url.getHost());
            receive(response, archive, digest, size, url);
            verifyChecksum(client, resolvedArchiveUri, sha256, HexFormat.of().formatHex(digest.digest()), name, url);
        }
    }

    // Saves the body of the response as the archive. A download that stops without ending would hold the lock on the
    // kept JDKs for good, and every other command of the machine with it: one that brings nothing for a while is given up.
    private void receive(HttpResponse<InputStream> response, Path archive, MessageDigest digest, long size, URI url) throws IOException {
        readGivingUp(response, url, (in, progressed) -> {
            try (OutputStream out = Files.newOutputStream(archive)) {
                copyArchive(in, out, digest, size, url, progressed);
            }
            return null;
        });
    }

    // Reads the body of a response, and gives up on one that brings nothing for a while: the archive, and the
    // checksum beside it, whose headers alone the timeout of the request bounds
    /**
     * Reads a body, which is given up where nothing was read of it for the time this toolchain gives.
     *
     * @param response the response
     * @param url      what was downloaded, as it is told
     * @param read     what reads the body
     * @param <T>      what is read
     * @return what is read
     * @throws IOException if the body cannot be read, or was given up
     */
    <T> T readGivingUp(HttpResponse<InputStream> response, URI url, BodyRead<T> read) throws IOException {
        AtomicLong progressed = new AtomicLong(System.nanoTime());
        Duration giveUp = stalled;
        long checked = Math.max(10, Math.min(1000, giveUp.toMillis() / 4));
        FutureTask<T> reading = new FutureTask<>(() -> {
            try (InputStream in = response.body()) {
                return read.read(in, progressed);
            }
        });
        // The body is read by a thread of its own, which is what is interrupted where the read is given up: an
        // interrupt of the thread that called is its own, and is kept
        Thread reader = Thread.ofVirtual().name("micronaut-jdk-download").start(reading);
        try {
            while (true) {
                try {
                    return reading.get(checked, TimeUnit.MILLISECONDS);
                } catch (TimeoutException _) {
                    if (System.nanoTime() - progressed.get() >= giveUp.toNanos()) {
                        stop(reader, response);
                        if (reading.state() == Future.State.SUCCESS) {
                            // it ended as it was given up
                            return reading.resultNow();
                        }
                        throw new IOException("The download of " + url + " brought nothing for " + giveUp.toSeconds() + " seconds and was given up");
                    }
                }
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException failed) {
                throw failed;
            }
            if (cause instanceof RuntimeException failed) {
                throw failed;
            }
            if (cause instanceof Error failed) {
                throw failed;
            }
            throw new IOException(cause);
        } catch (InterruptedException e) {
            stop(reader, response);
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted = new InterruptedIOException("The download of " + url + " was interrupted");
            interrupted.initCause(e);
            throw interrupted;
        }
    }

    // Ends the read of a body: its thread is interrupted and the body closed, and the thread is waited for, so that
    // nothing of the read goes on once the download is over
    private static void stop(Thread reader, HttpResponse<InputStream> response) {
        reader.interrupt();
        try {
            response.body().close();
        } catch (IOException _) {
            // closed already
        }
        boolean interrupted = false;
        while (reader.isAlive()) {
            try {
                reader.join();
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // Copies what is downloaded, telling the user how far it is every quarter of its size where the size is known
    private void copyArchive(InputStream in, OutputStream out, MessageDigest digest, long size, URI url, AtomicLong progressed) throws IOException {
        byte[] buffer = new byte[1 << 16];
        long read = 0;
        long told = 0;
        int count;
        while ((count = in.read(buffer)) >= 0) {
            out.write(buffer, 0, count);
            digest.update(buffer, 0, count);
            progressed.set(System.nanoTime());
            read += count;
            if (read > MAX_ARCHIVE_BYTES) {
                throw new IOException(url + " sent more than " + MAX_ARCHIVE_BYTES + " bytes, more than a JDK is");
            }
            if (size > 0 && (read - told) * 4 >= size) {
                told = read;
                messages.accept("  " + read * 100 / size + "%");
            }
        }
        if (size > 0 && read != size) {
            throw new IOException(url + " ended after " + read + " of " + size + " bytes");
        }
    }

    // Checks the archive against the checksum the project names or, without one, the .sha256 file beside the archive,
    // unless the environment says not to
    private void verifyChecksum(HttpClient client, URI resolvedArchiveUri, String sha256, String has, String name, URI url) throws IOException {
        String expectedSha256 = sha256;
        boolean skipChecksum = "true".equalsIgnoreCase(named(SKIP_CHECKSUM_ENV));
        if (expectedSha256 == null && !skipChecksum) {
            expectedSha256 = fetchCompanionSha256(client, resolvedArchiveUri);
        }
        if (expectedSha256 != null && !expectedSha256.equals(has)) {
            throw new IOException(name + " from " + url.getHost() + " is not the archive that was asked for: its SHA-256 checksum is " + has + " and not " + expectedSha256);
        }
        if (expectedSha256 == null) {
            messages.accept("  SHA-256 " + has + " (not checked: " + SKIP_CHECKSUM_ENV + "=true)");
        }
    }

    // The one directory an archive of a JDK unpacks to
    private static Path topDirectory(Path unpacked, String name) throws IOException {
        Path top;
        try (Stream<Path> entries = Files.list(unpacked)) {
            List<Path> directories = entries.filter(entry -> Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)).toList();
            if (directories.size() != 1) {
                throw new IOException(name + " does not hold one directory");
            }
            top = directories.get(0);
        }
        String topName = top.getFileName().toString();
        if (topName.isBlank() || topName.equals(".") || topName.equals("..") || topName.startsWith(DOWNLOAD_PREFIX)) {
            throw new IOException(name + " holds an invalid directory name: " + topName);
        }
        return top;
    }

    private Jdk moveIntoPlace(Path top, Path kept, String name) throws IOException {
        directoryMove.move(top, kept);
        Jdk jdk = Jdk.read(kept);
        if (jdk == null) {
            throw new IOException(name + " does not hold a JDK");
        }
        return jdk;
    }

    // Puts the JDK that was kept back where it was, after the new one could not be put there; where it cannot be,
    // the user is told where it is, the failure says so, and false is returned
    private boolean putBack(Path previous, Path kept, Path working, Exception failure) {
        try {
            if (Files.exists(kept, LinkOption.NOFOLLOW_LINKS)) {
                directoryMove.move(kept, working.resolve("failed"));
            }
            directoryMove.move(previous, kept);
            return true;
        } catch (IOException restore) {
            failure.addSuppressed(restore);
            failure.addSuppressed(new IOException("The JDK that was in " + kept + " could not be put back, and is kept in "
                + previous + ": move it back to " + kept + " to use it again"));
            try {
                messages.accept("The JDK that was in " + kept + " is kept in " + previous + ": move it back to use it again");
            } catch (RuntimeException report) {
                failure.addSuppressed(report);
            }
            return false;
        }
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException _) {
            Files.move(from, to);
        }
    }

    private static HttpResponse<InputStream> sendWithValidatedRedirects(HttpClient client, URI initialUrl, Duration timeout) throws IOException {
        URI current = initialUrl;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            validateDownloadUri(current);
            HttpRequest request = HttpRequest.newBuilder(current)
                .header("User-Agent", "micronaut-cli")
                .timeout(timeout)
                .GET()
                .build();
            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while downloading " + current, e);
            }
            int status = response.statusCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                response.body().close();
                String location = response.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    throw new IOException(current + " redirected (" + status + ") without a Location header");
                }
                current = current.resolve(location);
                continue;
            }
            return response;
        }
        throw new IOException("Too many redirects while downloading " + initialUrl);
    }

    static void validateDownloadUri(URI uri) throws IOException {
        if (allowedScheme(uri)) {
            return;
        }
        throw new IOException("Refusing non-HTTPS JDK download URL: " + uri);
    }

    // HTTPS, or HTTP to the machine itself
    private static boolean allowedScheme(URI uri) {
        String scheme = uri.getScheme();
        return HTTPS.equalsIgnoreCase(scheme) || (HTTP.equalsIgnoreCase(scheme) && isLoopbackHost(uri.getHost()));
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return normalized.equals("localhost")
            || normalized.equals("127.0.0.1")
            || normalized.equals("::1")
            || normalized.equals("[::1]");
    }

    static void unpack(Path archive, Path into) throws IOException {
        unpack(archive, into, MAX_UNPACKED_BYTES, MAX_ENTRIES);
    }

    /**
     * Unpacks a zip, or a tar compressed with gzip, refusing one that unpacks to more than the limits allow.
     *
     * @param archive    the archive
     * @param into       the directory to unpack into
     * @param maxBytes   the most bytes it may unpack to
     * @param maxEntries the most entries a zip may have
     * @throws IOException if it cannot be unpacked, or is beyond the limits
     */
    static void unpack(Path archive, Path into, long maxBytes, int maxEntries) throws IOException {
        Path normalizedInto = into.toAbsolutePath().normalize();
        // what the archive is, is told by its first bytes: the address it came from may name neither, or
        // redirect to one that names the other, and only bsdtar would take a zip for a tar
        if (isZip(archive)) {
            unzip(archive, normalizedInto, maxBytes, maxEntries);
        } else if (isGzip(archive)) {
            // the tar of the system unpacks it, which is told no limit: what it would write is counted first
            checkTar(archive, maxBytes, maxEntries);
            untar(archive, normalizedInto);
        } else {
            throw new IOException(archive.getFileName() + " is neither a zip nor a tar compressed with gzip");
        }
        verifyNoEscapingSymlinks(normalizedInto);
    }

    private static boolean isGzip(Path archive) throws IOException {
        byte[] signature = new byte[2];
        try (InputStream in = Files.newInputStream(archive)) {
            return in.readNBytes(signature, 0, signature.length) == signature.length
                && (signature[0] & 0xff) == 0x1f && (signature[1] & 0xff) == 0x8b;
        }
    }

    // Reads the tar as the tar of the system would, without writing anything: it may unpack to no more bytes and
    // entries than the limits allow, and hold only what a JDK holds, files, directories and links. A sparse file
    // would be written larger than the archive holds, and a device or a pipe is no part of a JDK.
    static void checkTar(Path archive, long maxBytes, int maxEntries) throws IOException {
        byte[] block = new byte[TAR_BLOCK];
        long total = 0;
        int entries = 0;
        // the size an extended header gives the entry that follows: the tar of the system reads that many bytes of
        // the entry, whatever the size in the entry's own header says
        long extendedSize = -1;
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
            while (true) {
                int read = in.readNBytes(block, 0, TAR_BLOCK);
                total += read;
                checkTotal(archive, total, maxBytes);
                if (read < TAR_BLOCK) {
                    // the end of what was compressed
                    return;
                }
                if (isZeros(block)) {
                    continue;
                }
                char type = (char) (block[156] & 0xff);
                entries = countTarEntry(archive, type, entries, maxEntries);
                boolean extended = type == 'x' || type == 'g';
                long size = tarSize(block, archive);
                if (extendedSize >= 0 && !extended && type != 'L' && type != 'K') {
                    size = extendedSize;
                    extendedSize = -1;
                }
                long padded = (size + TAR_BLOCK - 1) / TAR_BLOCK * TAR_BLOCK;
                checkTotal(archive, total + padded, maxBytes);
                if (extended) {
                    byte[] attributes = readExtendedHeader(in, archive, size, padded);
                    total += attributes.length;
                    extendedSize = sizeGivenBy(attributes, size, type, archive, extendedSize);
                } else {
                    total += skip(in, padded, block);
                }
            }
        }
    }

    // The entries counted with the one a header of the given type starts: a sparse file, a device or a pipe is no
    // part of a JDK, and a header of the entry that follows, or of all of them, is no entry of its own
    private static int countTarEntry(Path archive, char type, int entries, int maxEntries) throws IOException {
        return switch (type) {
            case 'S', '3', '4', '6' -> throw new IOException(archive.getFileName() + " holds an entry of type " + type + ", which no JDK holds");
            case 'x', 'g', 'L', 'K' -> entries;
            default -> {
                if (entries + 1 > maxEntries) {
                    throw new IOException(archive.getFileName() + " holds more than " + maxEntries + " entries, more than a JDK has");
                }
                yield entries + 1;
            }
        };
    }

    // The size an extended header gives the entry that follows, or the one given before where it gives none
    private static long sizeGivenBy(byte[] attributes, long size, char type, Path archive, long givenBefore) throws IOException {
        long given = extendedSize(attributes, (int) Math.min(size, attributes.length), archive);
        if (given >= 0 && type == 'g') {
            throw new IOException(archive.getFileName() + " gives every entry one size, which no JDK does");
        }
        return given >= 0 ? given : givenBefore;
    }

    // The records of an extended header, those of a sparse file refused
    private static byte[] readExtendedHeader(InputStream in, Path archive, long size, long padded) throws IOException {
        if (padded > MAX_TAR_ATTRIBUTES) {
            throw new IOException(archive.getFileName() + " holds an extended header larger than a JDK has");
        }
        byte[] attributes = in.readNBytes((int) padded);
        if (new String(attributes, 0, (int) Math.min(size, attributes.length), StandardCharsets.UTF_8).contains("GNU.sparse.")) {
            throw new IOException(archive.getFileName() + " holds a sparse file, which no JDK holds");
        }
        return attributes;
    }

    // The size the records of an extended header give, or -1 where they give none. A record is its length in
    // decimal digits, a space, a keyword, an equals sign, its value and a newline; of the records that give a size,
    // the last is the one the tar of the system reads.
    static long extendedSize(byte[] attributes, int length, Path archive) throws IOException {
        long size = -1;
        int at = 0;
        while (at < length) {
            int space = at;
            long recordLength = 0;
            while (space < length && attributes[space] >= '0' && attributes[space] <= '9') {
                recordLength = recordLength * 10 + (attributes[space] - '0');
                if (recordLength > length) {
                    throw invalidExtendedHeader(archive);
                }
                space++;
            }
            int end = at + (int) recordLength;
            if (space == at || space >= length || attributes[space] != ' ' || end > length || end <= space + 1 || attributes[end - 1] != '\n') {
                throw invalidExtendedHeader(archive);
            }
            String record = new String(attributes, space + 1, end - space - 2, StandardCharsets.UTF_8);
            if (record.startsWith("size=")) {
                size = decimal(record.substring("size=".length()), archive);
            }
            at = end;
        }
        return size;
    }

    private static long decimal(String digits, Path archive) throws IOException {
        if (digits.isEmpty() || digits.length() > 18 || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw invalidExtendedHeader(archive);
        }
        return Long.parseLong(digits);
    }

    private static IOException invalidExtendedHeader(Path archive) {
        return new IOException(archive.getFileName() + " holds an extended header that is not valid");
    }

    private static void checkTotal(Path archive, long total, long maxBytes) throws IOException {
        if (total > maxBytes) {
            throw new IOException(archive.getFileName() + " unpacks to more than " + maxBytes + " bytes, more than a JDK is");
        }
    }

    // Reads past bytes of the stream, as many as there are up to the count
    private static long skip(InputStream in, long count, byte[] buffer) throws IOException {
        long skipped = 0;
        while (skipped < count) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, count - skipped));
            if (read < 0) {
                break;
            }
            skipped += read;
        }
        return skipped;
    }

    private static boolean isZeros(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    // The size field of a tar header: octal digits, or a number in base 256 where its first bit is set
    static long tarSize(byte[] block, Path archive) throws IOException {
        long size = 0;
        if ((block[124] & 0x80) != 0) {
            for (int i = 125; i < 136; i++) {
                if (size > (Long.MAX_VALUE >> 8)) {
                    throw new IOException(archive.getFileName() + " holds an entry larger than a JDK is");
                }
                size = (size << 8) | (block[i] & 0xff);
            }
            return size;
        }
        int i = 124;
        while (i < 136 && (block[i] == ' ' || block[i] == 0)) {
            i++;
        }
        for (; i < 136 && block[i] != ' ' && block[i] != 0; i++) {
            if (block[i] < '0' || block[i] > '7') {
                throw new IOException(archive.getFileName() + " holds a tar header that is not valid");
            }
            size = size * 8 + (block[i] - '0');
        }
        return size;
    }

    // The tar the system installs where it installs its commands, before one that the PATH may name elsewhere
    private static String tar() {
        String systemRoot = System.getenv("SystemRoot");
        List<Path> installed = new ArrayList<>(List.of(Path.of("/usr/bin/tar"), Path.of("/bin/tar")));
        if (systemRoot != null && !systemRoot.isBlank()) {
            installed.add(Path.of(systemRoot, "System32", "tar.exe"));
        }
        for (Path candidate : installed) {
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return "tar";
    }

    private static boolean isZip(Path archive) throws IOException {
        byte[] signature = new byte[4];
        try (InputStream in = Files.newInputStream(archive)) {
            if (in.readNBytes(signature, 0, signature.length) < signature.length) {
                return false;
            }
        }
        // a local file header, or the end of the central directory of an empty zip
        return signature[0] == 'P' && signature[1] == 'K'
            && (signature[2] == 3 && signature[3] == 4 || signature[2] == 5 && signature[3] == 6);
    }

    private static void unzip(Path archive, Path into, long maxBytes, int maxEntries) throws IOException {
        byte[] buffer = new byte[1 << 16];
        long total = 0;
        int entries = 0;
        boolean posix = Files.getFileAttributeView(into, PosixFileAttributeView.class) != null;
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (++entries > maxEntries) {
                    throw new IOException(archive.getFileName() + " has more than " + maxEntries + " entries, more than a JDK has");
                }
                Path target = zipTarget(into, entry);
                if (entry.isDirectory()) {
                    if (!target.equals(into)) {
                        Files.createDirectories(target);
                    }
                } else {
                    total = unzipFile(in, target, buffer, total, maxBytes, archive);
                    if (posix && entry.getName().contains("/bin/")) {
                        makeOwnerExecutable(target);
                    }
                }
                in.closeEntry();
            }
        }
    }

    // Where an entry of a zip is unpacked to, which is never outside the directory unpacked into
    private static Path zipTarget(Path into, ZipEntry entry) throws IOException {
        String entryName = entry.getName();
        if (entryName.contains("\0") || entryName.contains("\\")) {
            throw new IOException("Unsafe zip entry name: " + entryName);
        }
        Path target = into.resolve(entryName).normalize();
        if (!target.startsWith(into)) {
            throw new IOException("Zip entry escapes target directory: " + entryName);
        }
        if (!entry.isDirectory() && target.equals(into)) {
            throw new IOException("Unsafe zip entry name: " + entryName);
        }
        return target;
    }

    // Writes the current entry of the zip, and returns how many bytes the zip has unpacked to with it
    private static long unzipFile(InputStream in, Path target, byte[] buffer, long total, long maxBytes, Path archive) throws IOException {
        long unpacked = total;
        Files.createDirectories(target.getParent());
        try (OutputStream out = Files.newOutputStream(target)) {
            int count;
            while ((count = in.read(buffer)) >= 0) {
                unpacked += count;
                if (unpacked > maxBytes) {
                    throw new IOException(archive.getFileName() + " unpacks to more than " + maxBytes + " bytes, more than a JDK is");
                }
                out.write(buffer, 0, count);
            }
        }
        return unpacked;
    }

    private static void makeOwnerExecutable(Path file) throws IOException {
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
        permissions.add(PosixFilePermission.OWNER_EXECUTE);
        Files.setPosixFilePermissions(file, permissions);
    }

    // With the tar of the system, which keeps links and permissions on Unix .tar.gz archives
    private static void untar(Path archive, Path into) throws IOException {
        Process process = new ProcessBuilder(tar(), "-xf", archive.toAbsolutePath().normalize().toString(), "-C", into.toString())
            .redirectErrorStream(true)
            .start();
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

    private static void verifyNoEscapingSymlinks(Path root) throws IOException {
        Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                checkLink(dir, attrs);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                checkLink(file, attrs);
                return FileVisitResult.CONTINUE;
            }

            private void checkLink(Path entry, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink() || Files.isSymbolicLink(entry)) {
                    Path linkTarget = Files.readSymbolicLink(entry);
                    Path resolved = entry.getParent().resolve(linkTarget).normalize();
                    if (!resolved.startsWith(root)) {
                        throw new IOException("Archive symlink escapes target directory: " + entry.getFileName() + " -> " + linkTarget);
                    }
                }
            }
        });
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
        } catch (NumberFormatException _) {
            return -1;
        }
    }

    /**
     * What is read of a body, which notes the time it last read something.
     *
     * @param <T> what is read
     */
    @FunctionalInterface
    interface BodyRead<T> {
        /**
         * @param in         the body
         * @param progressed the time something was last read, which the read sets
         * @return what is read
         * @throws IOException if the body cannot be read
         */
        T read(InputStream in, AtomicLong progressed) throws IOException;
    }

    /**
     * Moves a directory.
     */
    @FunctionalInterface
    interface DirectoryMove {
        /**
         * @param from the directory moved
         * @param to   where it is moved to
         * @throws IOException if it is not moved
         */
        void move(Path from, Path to) throws IOException;
    }
}
