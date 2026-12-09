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
package io.micronaut.pyronaut.resolve;

import io.micronaut.pyronaut.config.model.ProjectModelException;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.ArtifactRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * The {@code pyronaut.lock} file: every Maven artifact (JARs and the POMs needed
 * to read their dependencies) that Pyronaut resolves for a project, with the
 * repository it came from and its SHA-256 checksum.
 *
 * <p>A lock is used in one of five modes. Without a lock file nothing is
 * checked. When a lock file exists, every resolved artifact that the lock
 * lists must match its checksum ({@link Mode#VERIFY}). With {@code --locked}
 * every resolved artifact must also be listed ({@link Mode#LOCKED}), and a
 * lock repository restricts resolution to a directory holding exactly the
 * locked files. {@code pyronaut lock} records what was resolved
 * ({@link Mode#RECORD}).</p>
 *
 * <p>A tool that keeps the lock itself opens it with {@link #keep}: what the lock lists is checked, what is
 * resolved and not listed is added, and what is listed and no longer resolved is taken out ({@link Mode#UPDATE}).</p>
 */
@SuppressWarnings("checkstyle:InnerTypeLast")
public final class DependencyLock {
    public static final String FILE_NAME = "pyronaut.lock";
    public static final String LOCK_FILE_ENV = "PYRONAUT_LOCK_FILE";
    public static final String LOCKED_ENV = "PYRONAUT_LOCKED";
    public static final String LOCK_REPOSITORY_ENV = "PYRONAUT_LOCK_REPOSITORY";
    /** The {@code repository} of a Pyronaut module seeded into the local repository from the SDK wheel. */
    public static final String BUNDLED_REPOSITORY = "bundled";
    /** The {@code repository} of an artifact found in the local repository without a recorded origin. */
    public static final String LOCAL_REPOSITORY = "local";
    static final String LOCK_REPOSITORY_ID = "pyronaut-lock";
    static final int FORMAT_VERSION = 1;
    private static final String PYRONAUT_GROUP = "io.micronaut.pyronaut";
    private static final int MAX_REPORTED_VIOLATIONS = 20;
    private static final Set<String> UNLOCKED_CLASSIFIERS = Set.of("sources", "javadoc");
    private static final DependencyLock OFF = new DependencyLock(null, Mode.OFF, Map.of(), null, Tool.PYRONAUT);
    private static final ConcurrentMap<Path, Object> WRITE_LOCKS = new ConcurrentHashMap<>();

    private final Path file;
    private final Mode mode;
    private final Map<String, Entry> locked;
    private final Map<String, List<Entry>> lockedSnapshots;
    private final Path repository;
    private final SortedMap<String, Entry> recorded = new ConcurrentSkipListMap<>();
    private final Set<String> violations = new ConcurrentSkipListSet<>();
    private final Map<Path, String> checksums = new ConcurrentHashMap<>();
    private final Tool tool;
    private final Path localMavenRepository = MavenClasspathResolver.resolveLocalMavenRepository();
    // whether an artifact has another checksum than the lock lists, and whether one that has is a snapshot
    private volatile boolean mismatched;
    private volatile boolean snapshotMismatched;

    private DependencyLock(Path file, Mode mode, Map<String, Entry> locked, Path repository, Tool tool) {
        this.file = file;
        this.mode = mode;
        this.locked = locked;
        this.lockedSnapshots = indexSnapshots(locked);
        this.repository = repository;
        this.tool = tool;
    }

    /**
     * How the lock file takes part in resolution.
     */
    public enum Mode {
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
    public record Tool(String name, String update, String renew) {
        static final Tool PYRONAUT = new Tool("Pyronaut", "pyronaut lock", "pyronaut lock");
    }

    /**
     * What a resolution changed in the lock, in the coordinates of the artifacts.
     *
     * @param added       what was resolved and the lock did not list
     * @param removed     what the lock listed and was not resolved
     * @param republished the snapshots that are other files than the lock listed
     */
    public record Change(List<String> added, List<String> removed, List<String> republished) {
        public boolean none() {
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
    public record Entry(String coordinates, String path, String repository, String url, String sha256) {
    }

    /**
     * @return a disabled lock instance
     */
    public static DependencyLock off() {
        return OFF;
    }

    /**
     * Opens the lock for an install invocation.
     *
     * @param file       the lock file
     * @param recording  whether resolved artifacts are recorded ({@code pyronaut lock})
     * @param locked     whether every artifact must be listed in the lock
     * @param repository a directory, in Maven repository layout, holding the
     *                   locked artifacts; resolution then uses nothing else
     * @return the lock
     * @throws IOException if the lock file cannot be read
     */
    public static DependencyLock open(Path file, boolean recording, boolean locked, Path repository) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        if (recording) {
            if (locked || repository != null) {
                throw new IllegalArgumentException("--write-lock cannot be combined with --locked or --lock-repository");
            }
            DependencyLock lock = new DependencyLock(normalized, Mode.RECORD, Map.of(), null, Tool.PYRONAUT);
            // Several installer invocations (SDK setup and the project) record
            // into one lock file, so the entries already written are kept.
            if (Files.isRegularFile(normalized)) {
                lock.recorded.putAll(DependencyLockCodec.byPath(normalized, read(normalized)));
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
        Map<String, Entry> entries = DependencyLockCodec.byPath(normalized, read(normalized));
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
    public static DependencyLock keep(Path file, Tool tool, boolean locked, boolean renew) throws IOException {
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
        Map<String, Entry> entries = DependencyLockCodec.byPath(normalized, read(normalized, Files.readAllBytes(normalized), tool));
        return new DependencyLock(normalized, locked ? Mode.LOCKED : Mode.UPDATE, Map.copyOf(entries), null, tool);
    }

    /**
     * Opens the lock of a project whose tool keeps it up to date, for a resolution of a part of what the project
     * resolves: what the lock lists is checked, a snapshot as a release, since the lock is not written to take a
     * snapshot that was published again, and what it does not list is left out of it.
     *
     * @param file the lock file
     * @param tool the tool
     * @return the lock
     * @throws IOException if the lock file cannot be read
     */
    public static DependencyLock checking(Path file, Tool tool) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            return new DependencyLock(normalized, Mode.VERIFY, Map.of(), null, tool);
        }
        Map<String, Entry> entries = DependencyLockCodec.byPath(normalized, read(normalized, Files.readAllBytes(normalized), tool));
        return new DependencyLock(normalized, Mode.VERIFY, Map.copyOf(entries), null, tool);
    }

    /**
     * @return the active lock mode
     */
    public Mode mode() {
        return mode;
    }

    /**
     * @return whether lock tracking or verification is active
     */
    public boolean active() {
        return mode != Mode.OFF;
    }

    /**
     * Whether every resolution must observe each artifact, so that results
     * cached from an earlier invocation cannot be reused unchecked.
     *
     * @return {@code true} when cached classpaths must not bypass resolution
     */
    public boolean requiresResolution() {
        return mode == Mode.RECORD || mode == Mode.LOCKED || mode == Mode.UPDATE;
    }

    Path repository() {
        return repository;
    }

    /**
     * A fingerprint of the lock for the install cache key, so a changed lock
     * file or mode resolves again.
     *
     * @return a deterministic cache fingerprint string
     */
    public String fingerprint() {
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
     * @param artifact the resolved artifact
     * @param origin   the repository the artifact was resolved from; the
     *                 local repository when its origin is unknown
     */
    public void artifactResolved(Artifact artifact, ArtifactRepository origin) {
        if (mode == Mode.OFF || artifact == null || artifact.getPath() == null) {
            return;
        }
        if (artifact.getClassifier() != null && UNLOCKED_CLASSIFIERS.contains(artifact.getClassifier())) {
            // Source and Javadoc JARs are only used for editor support and
            // are optional: they never reach a classpath.
            return;
        }
        String path = layoutPath(artifact);
        Path resolvedFile = artifact.getPath().toAbsolutePath().normalize();
        String checksum;
        try {
            checksum = checksums.computeIfAbsent(resolvedFile, DependencyLock::uncheckedSha256);
        } catch (ProjectModelException e) {
            violations.add("Unable to compute the checksum of " + artifact + ": " + e.getMessage());
            return;
        }
        if (mode == Mode.RECORD) {
            recordArtifact(artifact, origin, path, checksum);
        } else if (mode == Mode.UPDATE) {
            update(artifact, origin, path, resolvedFile, checksum);
        } else {
            verify(artifact, path, resolvedFile, checksum);
        }
    }

    private void update(Artifact artifact, ArtifactRepository origin, String path, Path resolved, String checksum) {
        Entry entry = lookupLockedEntry(artifact, path);
        if (entry != null && entry.sha256().equalsIgnoreCase(checksum)) {
            recorded.put(entry.path(), entry);
        } else if (entry == null || artifact.isSnapshot()) {
            recordArtifact(artifact, origin, path, checksum);
        } else {
            verify(artifact, path, resolved, checksum);
        }
    }

    private void recordArtifact(Artifact artifact, ArtifactRepository origin, String path, String checksum) {
        if (origin instanceof RemoteRepository remote && !isLocalRepositoryOrigin(remote)) {
            String repositoryUrl = withTrailingSlash(remote.getUrl());
            recorded.put(path, new Entry(coordinates(artifact), path, repositoryUrl, repositoryUrl + path, checksum));
            return;
        }
        // Found in the local repository without a recorded remote origin.
        String repo = PYRONAUT_GROUP.equals(artifact.getGroupId()) ? BUNDLED_REPOSITORY : LOCAL_REPOSITORY;
        recorded.put(path, new Entry(coordinates(artifact), path, repo, "", checksum));
    }

    private boolean isLocalRepositoryOrigin(RemoteRepository remote) {
        if ("mavenLocal".equals(remote.getId())) {
            return true;
        }
        String url = remote.getUrl();
        if (url == null || !url.regionMatches(true, 0, "file:", 0, 5)) {
            return false;
        }
        try {
            Path originPath = Path.of(URI.create(url)).toAbsolutePath().normalize();
            return originPath.equals(localMavenRepository);
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    private void verify(Artifact artifact, String path, Path resolved, String checksum) {
        Entry entry = lookupLockedEntry(artifact, path);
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

    private Entry lookupLockedEntry(Artifact artifact, String path) {
        Entry entry = locked.get(path);
        if (entry != null || !artifact.isSnapshot()) {
            return entry;
        }
        String normalizedPath = layoutPath(artifact.setVersion(artifact.getBaseVersion()));
        Entry baseEntry = locked.get(normalizedPath);
        if (baseEntry != null) {
            return baseEntry;
        }
        List<Entry> candidates = lockedSnapshots.getOrDefault(normalizedPath, List.of());
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    private static Map<String, List<Entry>> indexSnapshots(Map<String, Entry> locked) {
        Map<String, List<Entry>> indexed = new LinkedHashMap<>();
        for (Entry entry : locked.values()) {
            if (entry.coordinates().isEmpty()) {
                continue;
            }
            Artifact artifact = new DefaultArtifact(entry.coordinates());
            if (artifact.isSnapshot()) {
                String normalizedPath = layoutPath(artifact.setVersion(artifact.getBaseVersion()));
                indexed.computeIfAbsent(normalizedPath, ignored -> new ArrayList<>()).add(entry);
            }
        }
        return indexed.isEmpty() ? Map.of() : Map.copyOf(indexed);
    }

    /**
     * @return what the resolutions so far change in the lock that is kept up to date or written anew; nothing for
     *     a lock that is only read
     */
    public Change change() {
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
    public void check() {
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
     *
     * @throws IOException if the lock file cannot be written
     */
    public void write() throws IOException {
        if (mode != Mode.RECORD && mode != Mode.UPDATE) {
            return;
        }
        check();
        if (mode == Mode.UPDATE && Files.isRegularFile(file) && recorded.equals(locked)) {
            return;
        }
        Object mutex = WRITE_LOCKS.computeIfAbsent(file.toAbsolutePath().normalize(), ignored -> new Object());
        synchronized (mutex) {
            Files.createDirectories(file.getParent());
            Path temporary = Files.createTempFile(file.getParent(), "." + file.getFileName() + ".", ".tmp");
            try {
                Files.writeString(temporary, DependencyLockCodec.render(recorded.values(), tool), StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException _) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }

    public static String render(Collection<Entry> entries) {
        return DependencyLockCodec.render(entries, Tool.PYRONAUT);
    }

    public static String render(Collection<Entry> entries, Tool tool) {
        return DependencyLockCodec.render(entries, tool);
    }

    public static List<Entry> read(Path file) throws IOException {
        return read(file, Files.readAllBytes(file));
    }

    static List<Entry> read(Path file, byte[] contents) throws IOException {
        return DependencyLockCodec.read(file, contents, Tool.PYRONAUT);
    }

    static List<Entry> read(Path file, byte[] contents, Tool tool) throws IOException {
        return DependencyLockCodec.read(file, contents, tool);
    }

    /**
     * The path of an artifact in the Maven repository layout, as served by a
     * remote repository.
     *
     * @param artifact Maven artifact
     * @return relative Maven repository layout path
     */
    public static String layoutPath(Artifact artifact) {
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

    private static String uncheckedSha256(Path file) {
        try {
            return sha256(file);
        } catch (IOException e) {
            throw new ProjectModelException(e.getMessage(), e);
        }
    }

    public static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            try (InputStream input = Files.newInputStream(file)) {
                while (true) {
                    int read = input.read(buffer);
                    if (read == -1) {
                        break;
                    }
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", e);
        }
    }
}
