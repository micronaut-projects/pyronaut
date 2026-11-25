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
package io.micronaut.pyronaut.install;

import io.micronaut.json.tree.JsonNode;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.toml.Parser;
import io.micronaut.toml.TomlStreamReadException;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.ArtifactRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The {@code pyronaut.lock} file: every Maven artifact (JARs and the POMs needed
 * to read their dependencies) that Pyronaut resolves for a project, with the
 * repository it came from and its SHA-256 checksum.
 *
 * <p>A lock is used in one of four modes. Without a lock file nothing is
 * checked. When a lock file exists, every resolved artifact that the lock
 * lists must match its checksum ({@link Mode#VERIFY}). With {@code --locked}
 * every resolved artifact must also be listed ({@link Mode#LOCKED}), and a
 * lock repository restricts resolution to a directory holding exactly the
 * locked files. {@code pyronaut lock} records what was resolved
 * ({@link Mode#RECORD}).</p>
 *
 * <p>A tool that keeps the lock itself opens it with {@link #keep}: what the lock lists is checked, what is
 * resolved and not listed is added, and what is listed and no longer resolved is taken out ({@link Mode#UPDATE}).</p>
 *
 * <p>The lock is process wide because the installers each create their own
 * {@link MavenClasspathResolver}; {@link PyronautInstallMain} activates it
 * once per invocation.</p>
 */
@SuppressWarnings("checkstyle:InnerTypeLast")
final class DependencyLock {
    static final String FILE_NAME = "pyronaut.lock";
    static final String LOCK_FILE_ENV = "PYRONAUT_LOCK_FILE";
    static final String LOCKED_ENV = "PYRONAUT_LOCKED";
    static final String LOCK_REPOSITORY_ENV = "PYRONAUT_LOCK_REPOSITORY";
    static final String LOCK_REPOSITORY_ID = "pyronaut-lock";
    static final int FORMAT_VERSION = 1;
    /** The {@code repository} of a Pyronaut module seeded into the local repository from the SDK wheel. */
    static final String BUNDLED_REPOSITORY = "bundled";
    /** The {@code repository} of an artifact found in the local repository without a recorded origin. */
    static final String LOCAL_REPOSITORY = "local";
    private static final String PYRONAUT_GROUP = "io.micronaut.pyronaut";
    private static final int MAX_REPORTED_VIOLATIONS = 20;
    private static final Set<String> UNLOCKED_CLASSIFIERS = Set.of("sources", "javadoc");
    private static final DependencyLock OFF = new DependencyLock(null, Mode.OFF, Map.of(), null, Tool.PYRONAUT);
    private static final AtomicReference<DependencyLock> CURRENT = new AtomicReference<>(OFF);

    private final Path file;
    private final Mode mode;
    private final Map<String, Entry> locked;
    private final Path repository;
    private final SortedMap<String, Entry> recorded = new ConcurrentSkipListMap<>();
    private final Set<String> violations = new ConcurrentSkipListSet<>();
    private final Map<Path, String> checksums = new ConcurrentHashMap<>();
    private final Tool tool;
    // whether an artifact has another checksum than the lock lists, and whether one that has is a snapshot
    private volatile boolean mismatched;
    private volatile boolean snapshotMismatched;

    private DependencyLock(Path file, Mode mode, Map<String, Entry> locked, Path repository, Tool tool) {
        this.file = file;
        this.mode = mode;
        this.locked = locked;
        this.repository = repository;
        this.tool = tool;
    }

    /**
     * How the lock file takes part in resolution.
     */
    enum Mode {
        /** No lock file: nothing is checked or recorded. */
        OFF,
        /** Artifacts listed in the lock must match their checksum. */
        VERIFY,
        /** Every artifact must be listed in the lock and match its checksum. */
        LOCKED,
        /** Resolved artifacts are recorded into the lock file. */
        RECORD,
        /**
         * The lock file is kept up to date: an artifact it lists must match its checksum, unless it is a snapshot,
         * which is published again under the version it has; what is resolved is what the file lists afterwards.
         */
        UPDATE
    }

    /**
     * The tool that keeps a lock, as the lock file and what a user reads tell of it.
     *
     * @param name   the name of the tool
     * @param update the command that brings the lock up to date with the dependencies of the project
     * @param renew  the command that writes the lock anew from what is resolved, whatever it lists
     */
    record Tool(String name, String update, String renew) {
        static final Tool PYRONAUT = new Tool("Pyronaut", "pyronaut lock", "pyronaut lock");
    }

    /**
     * What a resolution changed in the lock, in the coordinates of the artifacts.
     *
     * @param added       what was resolved and the lock did not list
     * @param removed     what the lock listed and was not resolved
     * @param republished the snapshots that are other files than the lock listed
     */
    record Change(List<String> added, List<String> removed, List<String> republished) {
        boolean none() {
            return added.isEmpty() && removed.isEmpty() && republished.isEmpty();
        }
    }

    /**
     * A locked artifact.
     *
     * @param coordinates the Maven coordinates, {@code group:artifact:extension[:classifier]:version}
     * @param path        the path in the Maven repository layout
     * @param repository  the URL of the repository the artifact was resolved from, or
     *                    {@code bundled} or {@code local} when it has no remote origin
     * @param url         the URL the artifact can be downloaded from; empty for
     *                    {@link #BUNDLED_REPOSITORY bundled} and {@link #LOCAL_REPOSITORY local} artifacts
     * @param sha256      the SHA-256 checksum of the artifact
     */
    record Entry(String coordinates, String path, String repository, String url, String sha256) {
    }

    static DependencyLock off() {
        return OFF;
    }

    static DependencyLock current() {
        return CURRENT.get();
    }

    static void activate(DependencyLock lock) {
        CURRENT.set(lock == null ? OFF : lock);
    }

    /**
     * Opens the lock for an install invocation.
     *
     * @param file       the lock file
     * @param record     whether resolved artifacts are recorded ({@code pyronaut lock})
     * @param locked     whether every artifact must be listed in the lock
     * @param repository a directory, in Maven repository layout, holding the
     *                   locked artifacts; resolution then uses nothing else
     * @return the lock
     * @throws IOException if the lock file cannot be read
     */
    static DependencyLock open(Path file, boolean record, boolean locked, Path repository) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        if (record) {
            if (locked || repository != null) {
                throw new IllegalArgumentException("--write-lock cannot be combined with --locked or --lock-repository");
            }
            DependencyLock lock = new DependencyLock(normalized, Mode.RECORD, Map.of(), null, Tool.PYRONAUT);
            // Several installer invocations (SDK setup and the project) record
            // into one lock file, so the entries already written are kept.
            if (Files.isRegularFile(normalized)) {
                lock.recorded.putAll(byPath(normalized, read(normalized)));
            }
            return lock;
        }
        boolean enforced = locked || repository != null;
        if (!Files.isRegularFile(normalized)) {
            if (enforced) {
                throw new IllegalArgumentException("Locked resolution requires " + normalized
                    + ", which does not exist. Run `pyronaut lock` to create it.");
            }
            return OFF;
        }
        Map<String, Entry> entries = byPath(normalized, read(normalized));
        Path lockRepository = null;
        if (repository != null) {
            lockRepository = repository.toAbsolutePath().normalize();
            if (!Files.isDirectory(lockRepository)) {
                throw new IllegalArgumentException("Lock repository " + lockRepository + " is not a directory");
            }
        }
        return new DependencyLock(normalized, enforced ? Mode.LOCKED : Mode.VERIFY, Map.copyOf(entries), lockRepository, Tool.PYRONAUT);
    }

    /**
     * Opens the lock of a project whose tool keeps it up to date with each resolution, and has no command that
     * writes it.
     *
     * @param file   the lock file
     * @param tool   the tool
     * @param locked whether every artifact must be listed in the lock, which is then left as it is
     * @param renew  whether the lock is written anew from what is resolved, whatever it lists
     * @return the lock
     * @throws IOException if the lock file cannot be read
     */
    static DependencyLock keep(Path file, Tool tool, boolean locked, boolean renew) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        if (locked && renew) {
            throw new IllegalArgumentException("A lock that is written anew cannot be required to list every artifact");
        }
        if (renew) {
            return new DependencyLock(normalized, Mode.RECORD, Map.of(), null, tool);
        }
        if (!Files.isRegularFile(normalized)) {
            if (locked) {
                throw new IllegalArgumentException("Locked resolution requires " + normalized
                    + ", which does not exist. Run `" + tool.update() + "` to create it.");
            }
            return new DependencyLock(normalized, Mode.UPDATE, Map.of(), null, tool);
        }
        Map<String, Entry> entries = byPath(normalized, read(normalized, Files.readAllBytes(normalized), tool));
        return new DependencyLock(normalized, locked ? Mode.LOCKED : Mode.UPDATE, Map.copyOf(entries), null, tool);
    }

    Mode mode() {
        return mode;
    }

    boolean active() {
        return mode != Mode.OFF;
    }

    /**
     * Whether every resolution must observe each artifact, so that results
     * cached from an earlier invocation cannot be reused unchecked.
     */
    boolean requiresResolution() {
        return mode == Mode.RECORD || mode == Mode.LOCKED || mode == Mode.UPDATE;
    }

    Path repository() {
        return repository;
    }

    /**
     * A fingerprint of the lock for the install cache key, so a changed lock
     * file or mode resolves again.
     */
    String fingerprint() {
        if (mode == Mode.OFF) {
            return "off";
        }
        try {
            String contents = Files.isRegularFile(file) ? sha256(file) : "";
            return mode + ":" + contents + ":" + (repository == null ? "" : repository);
        } catch (IOException e) {
            throw new ProjectModelException("Failed reading " + file, e);
        }
    }

    /**
     * The repositories to resolve from: with a lock repository only that
     * directory is used, otherwise the configured repositories.
     */
    List<RemoteRepository> repositories(List<RemoteRepository> configured) {
        if (repository == null) {
            return configured;
        }
        // The lock repository holds only the artifacts themselves, without the
        // .sha1/.md5 files Maven publishes; SHA-256 is verified against the lock.
        RepositoryPolicy policy = new RepositoryPolicy(true, RepositoryPolicy.UPDATE_POLICY_NEVER, RepositoryPolicy.CHECKSUM_POLICY_IGNORE);
        return List.of(new RemoteRepository.Builder(LOCK_REPOSITORY_ID, "default", repository.toUri().toString())
            .setReleasePolicy(policy)
            .setSnapshotPolicy(policy)
            .build());
    }

    /**
     * Records or verifies an artifact that Maven Resolver has resolved.
     *
     * @param artifact     the resolved artifact
     * @param origin       the repository the artifact was resolved from; the
     *                     local repository when its origin is unknown
     */
    void artifactResolved(Artifact artifact, ArtifactRepository origin) {
        if (mode == Mode.OFF || artifact == null || artifact.getPath() == null) {
            return;
        }
        if (artifact.getClassifier() != null && UNLOCKED_CLASSIFIERS.contains(artifact.getClassifier())) {
            // Source and Javadoc JARs are only used for editor support and
            // are optional: they never reach a classpath.
            return;
        }
        String path = layoutPath(artifact);
        Path file = artifact.getPath().toAbsolutePath().normalize();
        String checksum;
        try {
            checksum = checksums.computeIfAbsent(file, DependencyLock::uncheckedSha256);
        } catch (ProjectModelException e) {
            violations.add("Unable to compute the checksum of " + artifact + ": " + e.getMessage());
            return;
        }
        if (mode == Mode.RECORD) {
            record(artifact, origin, path, checksum);
        } else if (mode == Mode.UPDATE) {
            update(artifact, origin, path, file, checksum);
        } else {
            verify(artifact, path, file, checksum);
        }
    }

    // What the lock lists and is the file it listed stays as it was written, with the origin it had then: a later
    // resolution finds it in the local repository. A snapshot is another file when it was published again.
    private void update(Artifact artifact, ArtifactRepository origin, String path, Path resolved, String checksum) {
        Entry entry = locked.get(path);
        if (entry != null && entry.sha256().equalsIgnoreCase(checksum)) {
            recorded.put(path, entry);
        } else if (entry == null || artifact.isSnapshot()) {
            record(artifact, origin, path, checksum);
        } else {
            verify(artifact, path, resolved, checksum);
        }
    }

    private void record(Artifact artifact, ArtifactRepository origin, String path, String checksum) {
        if (origin instanceof RemoteRepository remote) {
            String repositoryUrl = withTrailingSlash(remote.getUrl());
            recorded.put(path, new Entry(coordinates(artifact), path, repositoryUrl, repositoryUrl + path, checksum));
            return;
        }
        // Found in the local repository without a recorded origin. The
        // Pyronaut modules are seeded there from the SDK wheel and are not
        // necessarily published anywhere, so no download URL is guessed:
        // fetchers skip these entries and locked resolution takes them from
        // the local repository, verifying the checksum.
        String repository = PYRONAUT_GROUP.equals(artifact.getGroupId()) ? BUNDLED_REPOSITORY : LOCAL_REPOSITORY;
        recorded.put(path, new Entry(coordinates(artifact), path, repository, "", checksum));
    }

    private void verify(Artifact artifact, String path, Path resolved, String checksum) {
        Entry entry = locked.get(path);
        if (entry == null) {
            if (mode == Mode.LOCKED) {
                violations.add(coordinates(artifact) + " is not in " + file.getFileName());
            }
            return;
        }
        if (!entry.sha256().equalsIgnoreCase(checksum)) {
            mismatched = true;
            if (artifact.isSnapshot()) {
                snapshotMismatched = true;
            }
            violations.add(coordinates(artifact) + " does not match " + file.getFileName() + ": expected sha256 "
                + entry.sha256() + " but " + resolved + " has " + checksum);
        }
    }

    /**
     * @return what the resolutions so far change in the lock that is kept up to date or written anew; nothing for
     *     a lock that is only read
     */
    Change change() {
        if (mode != Mode.RECORD && mode != Mode.UPDATE) {
            return new Change(List.of(), List.of(), List.of());
        }
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> republished = new ArrayList<>();
        for (Entry entry : recorded.values()) {
            Entry listed = locked.get(entry.path());
            if (listed == null) {
                added.add(entry.coordinates());
            } else if (!listed.sha256().equalsIgnoreCase(entry.sha256())) {
                republished.add(entry.coordinates());
            }
        }
        locked.values().stream().filter(entry -> !recorded.containsKey(entry.path())).map(Entry::coordinates).sorted().forEach(removed::add);
        return new Change(List.copyOf(added), List.copyOf(removed), List.copyOf(republished));
    }

    /**
     * Fails when a resolution produced an artifact the lock rejects.
     */
    void check() {
        if (violations.isEmpty()) {
            return;
        }
        List<String> reported = new ArrayList<>(violations);
        StringBuilder message = new StringBuilder("Dependency lock verification failed (")
            .append(file)
            .append("):");
        reported.stream().limit(MAX_REPORTED_VIOLATIONS).forEach(violation -> message.append("\n  - ").append(violation));
        if (reported.size() > MAX_REPORTED_VIOLATIONS) {
            message.append("\n  (+").append(reported.size() - MAX_REPORTED_VIOLATIONS).append(" more)");
        }
        // an artifact that is not listed is added by the command that brings the lock up to date, and one that
        // is another file than the lock lists only by the command that writes the lock anew
        message.append("\nIf the dependencies changed intentionally, run `").append(mismatched ? tool.renew() : tool.update()).append("` to update ")
            .append(file.getFileName())
            .append(". A checksum mismatch can also mean a corrupted or tampered local repository entry.");
        if (snapshotMismatched) {
            message.append(" A snapshot that was published again under its version is another file than the one that was locked.");
        }
        throw new ProjectModelException(message.toString());
    }

    /**
     * A hint appended to resolution failures in locked mode.
     */
    String resolutionHint() {
        if (repository != null) {
            return ". Locked resolution only uses the lock repository " + repository
                + "; make sure it contains every artifact listed in " + file
                + " (artifacts recorded as bundled or local are taken from the local Maven repository instead)"
                + ", or run `" + tool.update() + "` if the dependencies changed";
        }
        return "";
    }

    /**
     * Writes the recorded artifacts to the lock file.
     */
    void write() throws IOException {
        if (mode != Mode.RECORD && mode != Mode.UPDATE) {
            return;
        }
        check();
        if (mode == Mode.UPDATE && Files.isRegularFile(file) && recorded.equals(locked)) {
            // nothing changed: the file is left as it is, with the time it has
            return;
        }
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
        try {
            Files.writeString(temporary, render(recorded.values(), tool), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            // what a write that failed left beside the lock
            Files.deleteIfExists(temporary);
        }
    }

    static String render(Collection<Entry> entries) {
        return render(entries, Tool.PYRONAUT);
    }

    static String render(Collection<Entry> entries, Tool tool) {
        StringBuilder toml = new StringBuilder()
            .append("# This file is generated by `").append(tool.update()).append("`. Do not edit it by hand.\n")
            .append("# It lists every Maven artifact ").append(tool.name()).append(" resolves, with its SHA-256 checksum.\n")
            .append("version = ").append(FORMAT_VERSION).append('\n');
        entries.stream()
            .sorted(java.util.Comparator.comparing(Entry::path))
            .forEach(entry -> toml.append("\n[[artifact]]\n")
                .append("coordinates = ").append(quote(entry.coordinates())).append('\n')
                .append("path = ").append(quote(entry.path())).append('\n')
                .append("repository = ").append(quote(entry.repository())).append('\n')
                .append(entry.url().isEmpty() ? "" : "url = " + quote(entry.url()) + "\n")
                .append("sha256 = ").append(quote(entry.sha256())).append('\n'));
        return toml.toString();
    }

    // The entries of a lock by their paths. A path that is listed twice is refused: the last of them would be the
    // one that is checked, and a second entry is how a merge leaves a file.
    private static Map<String, Entry> byPath(Path file, List<Entry> entries) {
        Map<String, Entry> listed = new ConcurrentHashMap<>();
        for (Entry entry : entries) {
            if (listed.putIfAbsent(entry.path(), entry) != null) {
                throw new IllegalArgumentException("Invalid " + file + ": artifact path " + entry.path() + " is listed twice");
            }
        }
        return listed;
    }

    static List<Entry> read(Path file) throws IOException {
        return read(file, Files.readAllBytes(file));
    }

    static List<Entry> read(Path file, byte[] contents) throws IOException {
        return read(file, contents, Tool.PYRONAUT);
    }

    static List<Entry> read(Path file, byte[] contents, Tool tool) throws IOException {
        JsonNode parsed;
        try {
            parsed = Parser.parse(new String(contents, StandardCharsets.UTF_8));
        } catch (TomlStreamReadException e) {
            throw new IllegalArgumentException("Invalid " + file + ": " + e.getMessage(), e);
        }
        JsonNode version = parsed.get("version");
        if (version == null || !version.isNumber() || !Integer.toString(FORMAT_VERSION).equals(version.getNumberValue().toString())) {
            throw new IllegalArgumentException("Unsupported " + file + " format version; expected version = "
                + FORMAT_VERSION + ". Run `" + tool.renew() + "` to regenerate it.");
        }
        JsonNode artifacts = parsed.get("artifact");
        if (artifacts == null) {
            return List.of();
        }
        if (!artifacts.isArray()) {
            throw new IllegalArgumentException("Invalid " + file + ": artifact must be an array of tables");
        }
        List<Entry> entries = new ArrayList<>(artifacts.size());
        for (int i = 0; i < artifacts.size(); i++) {
            JsonNode artifact = artifacts.get(i);
            String path = requiredString(file, artifact, "path");
            String sha256 = requiredString(file, artifact, "sha256");
            if (!sha256.matches("[0-9a-fA-F]{64}")) {
                throw new IllegalArgumentException("Invalid " + file + ": sha256 of " + path + " is not a SHA-256 checksum");
            }
            if (path.startsWith("/") || path.contains("\\") || List.of(path.split("/")).contains("..")) {
                throw new IllegalArgumentException("Invalid " + file + ": artifact path " + path + " must be relative");
            }
            entries.add(new Entry(
                optionalString(artifact, "coordinates"),
                path,
                optionalString(artifact, "repository"),
                optionalString(artifact, "url"),
                sha256.toLowerCase(Locale.ROOT)
            ));
        }
        return List.copyOf(entries);
    }

    /**
     * The path of an artifact in the Maven repository layout, as served by a
     * remote repository.
     */
    static String layoutPath(Artifact artifact) {
        String classifier = artifact.getClassifier() == null || artifact.getClassifier().isEmpty()
            ? ""
            : "-" + artifact.getClassifier();
        return artifact.getGroupId().replace('.', '/') + "/" + artifact.getArtifactId() + "/" + artifact.getBaseVersion()
            + "/" + artifact.getArtifactId() + "-" + artifact.getVersion() + classifier + "." + artifact.getExtension();
    }

    private static String coordinates(Artifact artifact) {
        return artifact.toString();
    }

    private static String withTrailingSlash(String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    private static String requiredString(Path file, JsonNode node, String name) {
        String value = optionalString(node, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException("Invalid " + file + ": every artifact requires " + name);
        }
        return value;
    }

    private static String optionalString(JsonNode node, String name) {
        JsonNode value = node == null ? null : node.get(name);
        return value == null || !value.isString() ? "" : value.getStringValue();
    }

    private static String quote(String value) {
        StringBuilder quoted = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> quoted.append("\\\"");
                case '\\' -> quoted.append("\\\\");
                case '\n' -> quoted.append("\\n");
                case '\t' -> quoted.append("\\t");
                default -> {
                    if (c < 0x20) {
                        quoted.append(String.format("\\u%04x", (int) c));
                    } else {
                        quoted.append(c);
                    }
                }
            }
        }
        return quoted.append('"').toString();
    }

    private static String uncheckedSha256(Path file) {
        try {
            return sha256(file);
        } catch (IOException e) {
            throw new ProjectModelException(e.getMessage(), e);
        }
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            try (InputStream input = Files.newInputStream(file)) {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", e);
        }
    }
}
