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

import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.PyronautManagedVersions;
import io.micronaut.toml.Parser;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectDependenciesTest {
    @TempDir
    Path tempDir;

    private String previousHome;
    private String previousMavenRepoLocal;

    @BeforeEach
    void isolateEnvironment() throws IOException {
        previousHome = System.getProperty("pyronaut.home");
        previousMavenRepoLocal = System.getProperty("maven.repo.local");
        Path home = Files.createDirectories(tempDir.resolve("home"));
        System.setProperty("pyronaut.home", home.toString());
        System.setProperty("maven.repo.local", tempDir.resolve("m2-local").toString());
    }

    @AfterEach
    void restoreEnvironment() {
        restoreProperty("pyronaut.home", previousHome);
        restoreProperty("maven.repo.local", previousMavenRepoLocal);
    }

    @Test
    void resolvesUpdatesLocksAndValidatesInLockedMode() throws Exception {
        Path remoteRepo = Files.createDirectories(tempDir.resolve("remote-repo"));
        writeJarArtifact(remoteRepo, "com.example", "app", "1.0", "");
        Path projectDir = Files.createDirectories(tempDir.resolve("project"));
        ProjectModel model = new ProjectModel(
            new ProjectModel.Project("demo", "1.0.0", List.of()),
            null,
            new ProjectModel.Settings(
                null, null, List.of(remoteRepo.toUri().toString()), null,
                new ProjectModel.Dependencies(List.of("com.example:app:1.0"), List.of(), List.of(), List.of()),
                null, null, null, null, null, null, null, null, false, null
            )
        );
        ProjectDependencies dependencies = new ProjectDependencies(GuestLanguage.TYPESCRIPT);
        Path localRepo = tempDir.resolve("local-repo");

        ProjectDependencies.Resolved updated = dependencies.resolve(new ProjectDependencies.Request(
            model, projectDir, localRepo, false,
            List.of(InstallScope.RUNTIME), "micronaut.lock", ProjectDependencies.Lock.UPDATE,
            "Micronaut", "micronaut sync", "micronaut sync --update"
        ));
        assertFalse(updated.lockUnchanged());
        assertTrue(updated.classpaths().get(InstallScope.RUNTIME).stream().anyMatch(p -> p.endsWith("app-1.0.jar")));

        ProjectDependencies.Resolved locked = dependencies.resolve(new ProjectDependencies.Request(
            model, projectDir, localRepo, true,
            List.of(InstallScope.RUNTIME), "micronaut.lock", ProjectDependencies.Lock.LOCKED,
            "Micronaut", "micronaut sync", "micronaut sync --update"
        ));
        assertTrue(locked.lockUnchanged());

        Files.writeString(localRepo.resolve("com/example/app/1.0/app-1.0.jar"), "tampered", StandardCharsets.UTF_8);
        ProjectModelException failure = assertThrows(ProjectModelException.class, () -> dependencies.resolve(new ProjectDependencies.Request(
            model, projectDir, localRepo, true,
            List.of(InstallScope.RUNTIME), "micronaut.lock", ProjectDependencies.Lock.LOCKED,
            "Micronaut", "micronaut sync", "micronaut sync --update"
        )));
        assertTrue(failure.getMessage().contains("does not match micronaut.lock"), failure.getMessage());
    }

    @Test
    void aResolutionOfPartOfTheProjectChecksTheLockAndLeavesItForALockedResolutionOfTheWhole() throws Exception {
        Path remoteRepo = Files.createDirectories(tempDir.resolve("remote-repo"));
        writeJarArtifact(remoteRepo, "com.example", "app", "1.0", "");
        writeJarArtifact(remoteRepo, "com.example", "client", "1.0", "");
        Path projectDir = Files.createDirectories(tempDir.resolve("project"));
        Path localRepo = tempDir.resolve("local-repo");
        ProjectDependencies dependencies = new ProjectDependencies(GuestLanguage.TYPESCRIPT);
        dependencies.resolve(request(remoteRepo, projectDir, localRepo, List.of("com.example:app:1.0", "com.example:client:1.0"), ProjectDependencies.Lock.UPDATE));
        Path lock = projectDir.resolve("micronaut.lock");
        String whole = Files.readString(lock);

        // a run that leaves a part out, as test resources, resolves without it and leaves the lock as it was
        ProjectDependencies.Resolved part = dependencies.resolve(request(remoteRepo, projectDir, localRepo, List.of("com.example:app:1.0"), ProjectDependencies.Lock.CHECK));
        assertTrue(part.lockUnchanged());
        assertFalse(part.classpaths().get(InstallScope.RUNTIME).stream().anyMatch(p -> p.endsWith("client-1.0.jar")));
        assertEquals(whole, Files.readString(lock));

        // so a locked resolution of the whole passes after it
        ProjectDependencies.Resolved locked = dependencies.resolve(request(remoteRepo, projectDir, localRepo, List.of("com.example:app:1.0", "com.example:client:1.0"), ProjectDependencies.Lock.LOCKED));
        assertTrue(locked.classpaths().get(InstallScope.RUNTIME).stream().anyMatch(p -> p.endsWith("client-1.0.jar")));

        // and what the lock lists is still checked
        Files.writeString(localRepo.resolve("com/example/app/1.0/app-1.0.jar"), "tampered", StandardCharsets.UTF_8);
        ProjectModelException failure = assertThrows(ProjectModelException.class, () -> dependencies.resolve(
            request(remoteRepo, projectDir, localRepo, List.of("com.example:app:1.0"), ProjectDependencies.Lock.CHECK)));
        assertTrue(failure.getMessage().contains("does not match micronaut.lock"), failure.getMessage());
        assertEquals(whole, Files.readString(lock));
    }

    private static ProjectDependencies.Request request(Path remoteRepo, Path projectDir, Path localRepo, List<String> runtime, ProjectDependencies.Lock lock) {
        ProjectModel model = new ProjectModel(
            new ProjectModel.Project("demo", "1.0.0", List.of()),
            null,
            new ProjectModel.Settings(
                null, null, List.of(remoteRepo.toUri().toString()), null,
                new ProjectModel.Dependencies(runtime, List.of(), List.of(), List.of()),
                null, null, null, null, null, null, null, null, false, null
            )
        );
        return new ProjectDependencies.Request(model, projectDir, localRepo, false, List.of(InstallScope.RUNTIME), "micronaut.lock", lock,
            "Micronaut", "micronaut sync", "micronaut sync --update");
    }

    @Test
    void localMavenRepositoryOriginNeverLeaksHomeDirectoryPathIntoLockfile() throws Exception {
        Path m2Local = MavenClasspathResolver.resolveLocalMavenRepository();
        Path snapshotJar = m2Local.resolve("com/example/snap/1.0-SNAPSHOT/snap-1.0-SNAPSHOT.jar");
        Files.createDirectories(snapshotJar.getParent());
        Files.writeString(snapshotJar, "snapshot-bytes", StandardCharsets.UTF_8);

        Path lockFile = tempDir.resolve("micronaut.lock");
        DependencyLock lock = DependencyLock.open(lockFile, true, false, null);
        RemoteRepository localM2AsRemote = new RemoteRepository.Builder(
            "repo-1", "default", m2Local.toUri().toString()).build();
        lock.artifactResolved(new DefaultArtifact("com.example:snap:jar:1.0-SNAPSHOT").setPath(snapshotJar), localM2AsRemote);
        lock.write();

        List<DependencyLock.Entry> entries = DependencyLock.read(lockFile);
        assertEquals(1, entries.size());
        assertEquals(DependencyLock.LOCAL_REPOSITORY, entries.getFirst().repository());
        assertEquals("", entries.getFirst().url());
    }

    @Test
    void verifiesBaseSnapshotAgainstLockedTimestampedSnapshotEntry() throws Exception {
        Path timestampedJar = tempDir.resolve("repo/com/example/snap/1.0-SNAPSHOT/snap-1.0-20261206.120000-1.jar");
        Files.createDirectories(timestampedJar.getParent());
        Files.writeString(timestampedJar, "snapshot-v1", StandardCharsets.UTF_8);
        String checksum = DependencyLock.sha256(timestampedJar);

        Path lockFile = tempDir.resolve("micronaut.lock");
        DependencyLock.Entry entry = new DependencyLock.Entry(
            "com.example:snap:jar:1.0-20261206.120000-1",
            "com/example/snap/1.0-SNAPSHOT/snap-1.0-20261206.120000-1.jar",
            "https://repo.example/",
            "https://repo.example/com/example/snap/1.0-SNAPSHOT/snap-1.0-20261206.120000-1.jar",
            checksum
        );
        Files.writeString(lockFile, DependencyLock.render(List.of(entry)), StandardCharsets.UTF_8);

        DependencyLock lock = DependencyLock.open(lockFile, false, true, null);
        Path normalizedLocalJar = tempDir.resolve("local/com/example/snap/1.0-SNAPSHOT/snap-1.0-SNAPSHOT.jar");
        Files.createDirectories(normalizedLocalJar.getParent());
        Files.writeString(normalizedLocalJar, "snapshot-v1", StandardCharsets.UTF_8);
        lock.artifactResolved(new DefaultArtifact("com.example:snap:jar:1.0-SNAPSHOT").setPath(normalizedLocalJar), null);
        lock.check();
    }

    @Test
    void rejectsUnsafeLockPathsAndMismatchedCoordinates() throws IOException {
        Path lockFile = tempDir.resolve("pyronaut.lock");
        for (String badPath : List.of("C:foo/bar.jar", "a//b/bar.jar", "a/./b/bar.jar", "/abs/bar.jar", "dir/")) {
            Files.writeString(lockFile, """
                version = 1
                [[artifact]]
                path = "%s"
                sha256 = "%s"
                """.formatted(badPath, "a".repeat(64)), StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> DependencyLock.read(lockFile), badPath);
        }

        Files.writeString(lockFile, """
            version = 1
            [[artifact]]
            coordinates = "com.example:real:jar:1.0"
            path = "com/example/other/1.0/other-1.0.jar"
            sha256 = "%s"
            """.formatted("a".repeat(64)), StandardCharsets.UTF_8);
        IllegalArgumentException mismatch = assertThrows(IllegalArgumentException.class,
            () -> DependencyLock.open(lockFile, false, true, null));
        assertTrue(mismatch.getMessage().contains("do not match path"), mismatch.getMessage());
    }

    @Test
    void enforcesHttpsForProjectReposAndCredentialsAndExcludesSecurityAnnotationsInProductionControlPanel() throws Exception {
        MavenClasspathResolver resolver = new MavenClasspathResolver();
        ProjectModel httpModel = new ProjectModel(null, null, new ProjectModel.Settings(
            null, null, List.of("http://insecure.example.com/maven"), null,
            new ProjectModel.Dependencies(List.of("com.example:app:1.0"), List.of(), List.of(), List.of()),
            null, null, null, null, null, null, null, null, false, null
        ));
        ProjectModelException insecureRepo = assertThrows(ProjectModelException.class,
            () -> resolver.resolveScopeDetails(httpModel, InstallScope.RUNTIME, tempDir.resolve("local"), true));
        assertTrue(insecureRepo.getMessage().contains("https://"), insecureRepo.getMessage());

        assertThrows(ProjectModelException.class, () -> MavenRepositoryCredentials.read(Parser.parse("""
            [[credentials]]
            url = "http://insecure.example.com/maven"
            username = "u"
            password = "p"
            """).get("credentials")));

        // Wildcard io.micronaut.* matches io.micronaut itself
        Path jar = tempDir.resolve("local/io/micronaut/micronaut-core/5.4.0/micronaut-core-5.4.0.jar");
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, "core-bytes", StandardCharsets.UTF_8);
        Path settings = Path.of(System.getProperty("pyronaut.home")).resolve("settings.toml");
        Path bundleLock = Path.of(System.getProperty("pyronaut.home")).resolve("bundle.lock");
        Files.writeString(bundleLock, "version = 1\n", StandardCharsets.UTF_8);
        Files.writeString(settings, """
            [maven.verification]
            lock-file = "bundle.lock"
            groups = ["io.micronaut.*"]
            """, StandardCharsets.UTF_8);
        MavenArtifactVerification verification = MavenRepositoryConfiguration.load(settings).verification();
        verification.verifyArtifact(new DefaultArtifact("io.micronaut:micronaut-core:jar:5.4.0").setPath(jar));
        assertThrows(ProjectModelException.class, verification::check);

        // Security annotations alone do not satisfy production Control Panel security
        Path remoteRepo = Files.createDirectories(tempDir.resolve("sec-repo"));
        String cpVersion = PyronautManagedVersions.micronautControlPanelVersion();
        writeJarArtifact(remoteRepo, "io.micronaut.controlpanel", "micronaut-control-panel-ui", cpVersion, "");
        writeJarArtifact(remoteRepo, "io.micronaut.controlpanel", "micronaut-control-panel-management", cpVersion, "");
        writeJarArtifact(remoteRepo, "io.micronaut.security", "micronaut-security-annotations", "1.0", "");
        Files.deleteIfExists(settings);
        ProjectModel controlPanelModel = new ProjectModel(
            new ProjectModel.Project("demo", "1.0.0", List.of()),
            null,
            new ProjectModel.Settings(
                null, null, List.of(remoteRepo.toUri().toString()), null,
                new ProjectModel.Dependencies(List.of("io.micronaut.security:micronaut-security-annotations:1.0"), List.of(), List.of(), List.of()),
                null, new ProjectModel.ControlPanel(true, "/control-panel", true),
                null, null, null, null, null, null, false, null
            )
        );
        ProjectModelException missingRuntimeSec = assertThrows(ProjectModelException.class,
            () -> resolver.resolveScopeDetails(controlPanelModel, InstallScope.RUNTIME, tempDir.resolve("sec-local"), false));
        assertTrue(missingRuntimeSec.getMessage().contains("Micronaut Security runtime dependency"), missingRuntimeSec.getMessage());
    }

    @Test
    void proxyLoaderRedactsCredentialsValidatesPortAndSeparatesHttpProxy() {
        ProxyConfigurationLoader badUrl = new ProxyConfigurationLoader(
            Map.of("HTTPS_PROXY", "https://alice:topsecret@bad host:3128"),
            tempDir.resolve("missing.toml"),
            tempDir.resolve("missing.xml")
        );
        ProjectModelException badUrlError = assertThrows(ProjectModelException.class, badUrl::load);
        assertFalse(badUrlError.getMessage().contains("topsecret"), badUrlError.getMessage());
        assertTrue(badUrlError.getMessage().contains("***@"), badUrlError.getMessage());
        // a password with an @ of its own, which a malformed address has not encoded, is hidden whole
        ProjectModelException atInPassword = assertThrows(ProjectModelException.class, new ProxyConfigurationLoader(
            Map.of("HTTP_PROXY", "http://alice:p@ss@proxy:3128"), tempDir.resolve("missing.toml"), tempDir.resolve("missing.xml"))::load);
        assertTrue(atInPassword.getMessage().endsWith("http://***@proxy:3128"), atInPassword.getMessage());

        ProxyConfigurationLoader badPort = new ProxyConfigurationLoader(
            Map.of("HTTPS_PROXY", "https://proxy.example:70000"),
            tempDir.resolve("missing.toml"),
            tempDir.resolve("missing.xml")
        );
        assertThrows(ProjectModelException.class, badPort::load);

        ProxyConfigurationLoader dual = new ProxyConfigurationLoader(
            Map.of("HTTPS_PROXY", "https://secure-proxy:8443", "HTTP_PROXY", "http://plain-proxy:8080"),
            tempDir.resolve("missing.toml"),
            tempDir.resolve("missing.xml")
        );
        assertEquals("secure-proxy", dual.load().orElseThrow().host());
        assertEquals("plain-proxy", dual.loadHttp().orElseThrow().host());
    }

    @Test
    void overlappingResolutionsOfTwoProjectsEachRecordInTheirOwnLock() throws Exception {
        Path remoteRepo = Files.createDirectories(tempDir.resolve("remote-repo"));
        writeJarArtifact(remoteRepo, "com.example", "app", "1.0", "");
        writeJarArtifact(remoteRepo, "com.example", "dep", "2.0", "");
        ProjectDependencies dependencies = new ProjectDependencies(GuestLanguage.TYPESCRIPT);
        Path localRepo = tempDir.resolve("local-repo");
        Map<String, Path> projects = Map.of("com.example:app:1.0", Files.createDirectories(tempDir.resolve("app")),
            "com.example:dep:2.0", Files.createDirectories(tempDir.resolve("dep")));
        for (int round = 0; round < 5; round++) {
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> running = new ArrayList<>();
                for (Map.Entry<String, Path> project : projects.entrySet()) {
                    ProjectModel model = new ProjectModel(
                        new ProjectModel.Project(project.getValue().getFileName().toString(), "1.0.0", List.of()),
                        null,
                        new ProjectModel.Settings(
                            null, null, List.of(remoteRepo.toUri().toString()), null,
                            new ProjectModel.Dependencies(List.of(project.getKey()), List.of(), List.of(), List.of()),
                            null, null, null, null, null, null, null, null, false, null
                        )
                    );
                    running.add(pool.submit(() -> {
                        start.await();
                        return dependencies.resolve(new ProjectDependencies.Request(model, project.getValue(), localRepo, false,
                            List.of(InstallScope.RUNTIME), "micronaut.lock", ProjectDependencies.Lock.UPDATE,
                            "Micronaut", "micronaut sync", "micronaut sync --update"));
                    }));
                }
                start.countDown();
                for (Future<?> each : running) {
                    each.get();
                }
            }
            for (Map.Entry<String, Path> project : projects.entrySet()) {
                String artifact = project.getKey().split(":")[1];
                List<String> paths = DependencyLock.read(project.getValue().resolve("micronaut.lock")).stream().map(DependencyLock.Entry::path).toList();
                assertFalse(paths.isEmpty(), project.getKey());
                assertTrue(paths.stream().allMatch(p -> p.startsWith("com/example/" + artifact + "/")), project.getKey() + " records " + paths);
            }
        }
    }

    @Test
    void resolvesTheSourcesOfTheScopesThatAskForThem() throws Exception {
        Path remoteRepo = Files.createDirectories(tempDir.resolve("remote-repo"));
        writeJarArtifact(remoteRepo, "com.example", "documented", "1.0", "");
        Files.writeString(remoteRepo.resolve("com/example/documented/1.0/documented-1.0-sources.jar"), "sources", StandardCharsets.UTF_8);
        ProjectModel model = new ProjectModel(
            new ProjectModel.Project("demo", "1.0.0", List.of()),
            null,
            new ProjectModel.Settings(
                null, null, List.of(remoteRepo.toUri().toString()), null,
                new ProjectModel.Dependencies(List.of("com.example:documented:1.0"), List.of(), List.of(), List.of()),
                null, null, null, null, null, null, null, null, false, null
            )
        );

        ProjectDependencies.Resolved resolved = new ProjectDependencies(GuestLanguage.TYPESCRIPT).withSources(java.util.Set.of(InstallScope.RUNTIME))
            .resolve(new ProjectDependencies.Request(model, Files.createDirectories(tempDir.resolve("project")), tempDir.resolve("local-repo"), false,
                List.of(InstallScope.RUNTIME, InstallScope.BUILD), "micronaut.lock", ProjectDependencies.Lock.UPDATE,
                "Micronaut", "micronaut sync", "micronaut sync --update"));

        List<Path> sources = resolved.sources().get(InstallScope.RUNTIME);
        assertTrue(sources.stream().anyMatch(p -> p.endsWith("documented-1.0-sources.jar")), sources::toString);
        // a scope that does not ask has none, nor has a resolution of nothing but class paths
        assertFalse(resolved.sources().containsKey(InstallScope.BUILD));
        assertTrue(new ProjectDependencies.Resolved(resolved.classpaths(), List.of(), List.of(), List.of()).sources().isEmpty());
    }

    private static void writeJarArtifact(Path repository, String group, String artifact, String version, String body) throws IOException {
        Path dir = repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(artifact + "-" + version + ".pom"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version>%s
            </project>
            """.formatted(group, artifact, version, body), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(artifact + "-" + version + ".jar"), artifact + "-" + version, StandardCharsets.UTF_8);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
