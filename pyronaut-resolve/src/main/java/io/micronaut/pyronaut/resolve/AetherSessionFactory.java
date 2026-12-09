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
import org.eclipse.aether.AbstractRepositoryListener;
import org.eclipse.aether.ConfigurationProperties;
import org.eclipse.aether.RepositoryEvent;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.RepositorySystemSession.SessionBuilder;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.collection.DependencyCollectionContext;
import org.eclipse.aether.collection.DependencyManagement;
import org.eclipse.aether.collection.DependencyManager;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.Authentication;
import org.eclipse.aether.repository.Proxy;
import org.eclipse.aether.repository.ProxySelector;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.ArtifactDescriptorException;
import org.eclipse.aether.resolution.ArtifactDescriptorPolicy;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.supplier.SessionBuilderSupplier;
import org.eclipse.aether.transfer.TransferEvent;
import org.eclipse.aether.transfer.TransferListener;
import org.eclipse.aether.transport.file.FileTransporterFactory;
import org.eclipse.aether.transport.jdk.JdkTransporterFactory;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.eclipse.aether.util.repository.DefaultProxySelector;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Configures Maven Resolver {@link RepositorySystem}, sessions, repositories, proxies, and diagnostics.
 */
final class AetherSessionFactory {
    private static final String POM_EXTENSION = "pom";
    private static final String MAVEN_CENTRAL = "mavenCentral";
    private static final String MAVEN_LOCAL = "mavenLocal";
    private static final String REPOSITORY_ID_PREFIX = "repo-";
    private static final String SONATYPE_SNAPSHOTS_REPOSITORY = "https://central.sonatype.com/repository/maven-snapshots/";

    private final RepositorySystem repositorySystem;
    private final ProxyConfigurationLoader proxyConfigurationLoader;
    private final Function<String, String> envReader;

    AetherSessionFactory(RepositorySystem repositorySystem,
                         ProxyConfigurationLoader proxyConfigurationLoader,
                         Function<String, String> envReader) {
        this.repositorySystem = repositorySystem;
        this.proxyConfigurationLoader = proxyConfigurationLoader;
        this.envReader = envReader;
    }

    static RepositorySystem newRepositorySystem() {
        return new RepositorySystemSupplier() {
            @Override
            protected Map<String, TransporterFactory> createTransporterFactories() {
                Map<String, TransporterFactory> factories = new LinkedHashMap<>();
                factories.put(FileTransporterFactory.NAME, new FileTransporterFactory());
                factories.put(JdkTransporterFactory.NAME, new JdkTransporterFactory(getChecksumExtractor(), getPathProcessor()));
                return factories;
            }
        }.get();
    }

    RepositorySystem repositorySystem() {
        return repositorySystem;
    }

    ProxyConfigurationLoader.ProxyConfiguration loadProxy() {
        return proxyConfigurationLoader.load().orElse(null);
    }

    CloseableSession newSession(Path localRepositoryPath,
                                boolean offline,
                                ProxyConfigurationLoader.ProxyConfiguration proxyConfiguration,
                                boolean forceUpdates,
                                DependencyProgressListener progressListener,
                                DependencyLock lock,
                                MavenRepositoryConfiguration configuration) {
        SessionBuilderSupplier sessionSupplier = new SessionBuilderSupplier(repositorySystem);
        SessionBuilder sessionBuilder = sessionSupplier.get();
        if (!configuration.versionOverrides().isEmpty()) {
            sessionBuilder.setDependencyManager(new VersionOverrideDependencyManager(
                sessionSupplier.getDependencyManager(), configuration.versionOverrides()));
        }
        sessionBuilder.setOffline(offline);
        if (!offline && lock.repository() == null && !configuration.credentials().isEmpty()) {
            sessionBuilder.setAuthenticationSelector(configuration.authenticationSelector(envReader));
            // Resolver otherwise omits authentication on repositories declared in dependency POMs.
            sessionBuilder.setConfigProperty("aether.remoteRepositoryManager.authToDescriptorRepositories", true);
        }
        if (lock.repository() == null) {
            sessionBuilder.setMirrorSelector(configuration.mirrorSelector());
        }
        if (lock.repository() != null) {
            sessionBuilder.setConfigProperty("aether.offline.repositories", DependencyLock.LOCK_REPOSITORY_ID);
        }
        addVerificationListener(sessionBuilder, lock, configuration.verification());
        if (configuration.retryCount() != null) {
            sessionBuilder.setConfigProperty(ConfigurationProperties.HTTP_RETRY_HANDLER_COUNT, configuration.retryCount());
        }
        sessionBuilder.setArtifactDescriptorPolicy((session, request) -> {
            Artifact artifact = request.getArtifact();
            boolean pomOnly = artifact != null && POM_EXTENSION.equals(artifact.getExtension());
            return pomOnly ? ArtifactDescriptorPolicy.IGNORE_ERRORS : ArtifactDescriptorPolicy.IGNORE_INVALID;
        });
        if (forceUpdates) {
            sessionBuilder.setUpdatePolicy(RepositoryPolicy.UPDATE_POLICY_ALWAYS);
        }
        sessionBuilder.withLocalRepositoryBaseDirectories(localRepositoryPath.toAbsolutePath());
        Optional<ProxyConfigurationLoader.ProxyConfiguration> httpProxy = proxyConfigurationLoader.loadHttp();
        if (proxyConfiguration != null || httpProxy.isPresent()) {
            ProxySelector selector = buildProxySelector(proxyConfiguration, httpProxy.orElse(null));
            sessionBuilder.setProxySelector(selector);
        }
        if (progressListener != null) {
            sessionBuilder.withRepositoryListener(new ProgressRepositoryListener(progressListener));
            sessionBuilder.withTransferListener(new ProgressTransferListener(progressListener));
        }
        return sessionBuilder.build();
    }

    // The proxy of an http:// repository is HTTP_PROXY where it is set; every other repository uses the primary one.
    // What decides is the scheme of the repository, not that of the proxy, which is http:// for most proxies.
    static ProxySelector buildProxySelector(ProxyConfigurationLoader.ProxyConfiguration primaryProxy,
                                            ProxyConfigurationLoader.ProxyConfiguration httpProxy) {
        DefaultProxySelector fallbackSelector = new DefaultProxySelector();
        if (primaryProxy != null) {
            fallbackSelector.add(toAetherProxy(primaryProxy), primaryProxy.nonProxyHosts());
        }
        DefaultProxySelector httpSelector = new DefaultProxySelector();
        if (httpProxy != null) {
            httpSelector.add(toAetherProxy(httpProxy), httpProxy.nonProxyHosts());
        }
        if (httpProxy == null || primaryProxy == null || httpProxy.equals(primaryProxy)) {
            return primaryProxy != null ? fallbackSelector : httpSelector;
        }
        return repository -> {
            String url = repository == null ? null : repository.getUrl();
            if (url != null && url.regionMatches(true, 0, "http:", 0, 5)) {
                return httpSelector.getProxy(repository);
            }
            return fallbackSelector.getProxy(repository);
        };
    }

    private static Proxy toAetherProxy(ProxyConfigurationLoader.ProxyConfiguration config) {
        return new Proxy(
            config.protocol(),
            config.host(),
            config.port(),
            authentication(config)
        );
    }

    List<RemoteRepository> repositoriesForResolution(ProjectModel model,
                                                     MavenRepositoryConfiguration configuration,
                                                     boolean forceUpdates,
                                                     Path projectDirectory,
                                                     boolean snapshotRequired) {
        List<String> declared = model.settings() == null || model.settings().repositories() == null
            ? List.of() : model.settings().repositories();
        boolean fromUserSettings = declared.isEmpty() && !configuration.repositories().isEmpty();
        List<String> base = effectiveRepositoryList(model, declared, configuration, snapshotRequired);
        List<RemoteRepository> projectRepositories = toRepositories(base, forceUpdates, projectDirectory, !fromUserSettings);
        return withPrepended(projectRepositories, configuration, forceUpdates);
    }

    // The repositories of a project after those the user's settings put before every project's: each that is not one
    // of the project's under an id of its own, prepend-0 and on, which the mirrors of the settings are selected by
    static List<RemoteRepository> withPrepended(List<RemoteRepository> projectRepositories,
                                                MavenRepositoryConfiguration configuration,
                                                boolean forceUpdates) {
        if (configuration.prependRepositories().isEmpty()) {
            return projectRepositories;
        }
        Map<String, RemoteRepository> byUrl = new LinkedHashMap<>();
        projectRepositories.forEach(repository -> byUrl.put(repository.getUrl(), repository));
        Map<String, RemoteRepository> ordered = new LinkedHashMap<>();
        for (RemoteRepository repository : toRepositories(configuration.prependRepositories(), forceUpdates, null, false)) {
            RemoteRepository effective = byUrl.get(repository.getUrl());
            if (effective == null) {
                effective = repository.getId().startsWith(REPOSITORY_ID_PREFIX)
                    ? new RemoteRepository.Builder(repository).setId("prepend-" + repository.getId().substring(REPOSITORY_ID_PREFIX.length())).build()
                    : repository;
            }
            ordered.putIfAbsent(effective.getUrl(), effective);
        }
        projectRepositories.forEach(repository -> ordered.putIfAbsent(repository.getUrl(), repository));
        return List.copyOf(ordered.values());
    }

    private static List<String> effectiveRepositoryList(ProjectModel model,
                                                        List<String> declared,
                                                        MavenRepositoryConfiguration configuration,
                                                        boolean snapshotRequired) {
        List<String> repositories = baseRepositories(declared, configuration);
        if (model.settings() == null || !snapshotRequired || !snapshotRepositoryEnabled()) {
            return repositories;
        }
        List<String> withSnapshots = new ArrayList<>(repositories.size() + 2);
        withSnapshots.addAll(repositories);
        boolean localConfigured = repositories.stream()
            .anyMatch(repository -> repository != null && "mavenlocal".equals(repository.trim().toLowerCase(Locale.ROOT)));
        if (!localConfigured) {
            withSnapshots.add(MAVEN_LOCAL);
        }
        withSnapshots.add(SONATYPE_SNAPSHOTS_REPOSITORY);
        return withSnapshots;
    }

    // The repositories a project names, or, where it names none, those the user's settings name, or Maven Central
    static List<String> baseRepositories(List<String> declared, MavenRepositoryConfiguration configuration) {
        if (!declared.isEmpty()) {
            return declared;
        }
        return configuration.repositories().isEmpty() ? List.of(MAVEN_CENTRAL) : configuration.repositories();
    }

    static List<RemoteRepository> toRepositories(List<String> configuredRepositories,
                                                 boolean forceUpdates,
                                                 Path projectDirectory,
                                                 boolean validateProjectTrust) {
        List<String> repositories = configuredRepositories == null || configuredRepositories.isEmpty()
            ? List.of(MAVEN_CENTRAL)
            : configuredRepositories;

        Map<String, RemoteRepository> resolved = new LinkedHashMap<>();
        for (String repository : repositories) {
            if (repository == null) {
                continue;
            }
            String value = repository.trim();
            if (value.isEmpty()) {
                continue;
            }
            String lower = value.toLowerCase(Locale.ROOT);
            if ("mavencentral".equals(lower)) {
                resolved.put(MAVEN_CENTRAL, newRemoteRepository(MAVEN_CENTRAL, "https://repo1.maven.org/maven2/", forceUpdates));
            } else if ("mavenlocal".equals(lower)) {
                String localPath = MavenClasspathResolver.resolveLocalMavenRepository().toUri().toString();
                RepositoryPolicy localPolicy = new RepositoryPolicy(true, RepositoryPolicy.UPDATE_POLICY_NEVER, RepositoryPolicy.CHECKSUM_POLICY_IGNORE);
                resolved.put(
                    MAVEN_LOCAL,
                    new RemoteRepository.Builder(MAVEN_LOCAL, "default", localPath)
                        .setReleasePolicy(localPolicy)
                        .setSnapshotPolicy(localPolicy)
                        .build()
                );
            } else {
                String id = REPOSITORY_ID_PREFIX + resolved.size();
                String url;
                if (value.contains("://")) {
                    checkRepositoryUrl(value, validateProjectTrust);
                    url = value;
                } else {
                    url = repositoryPath(value, projectDirectory).toUri().toString();
                }
                resolved.put(id, newRemoteRepository(id, url, forceUpdates));
            }
        }
        return List.copyOf(resolved.values());
    }

    private static void checkRepositoryUrl(String value, boolean validateProjectTrust) {
        if (!validateProjectTrust) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new ProjectModelException("Invalid repository URL: " + value, e);
        }
        String scheme = uri.getScheme();
        boolean secure = "https".equalsIgnoreCase(scheme) || "file".equalsIgnoreCase(scheme);
        boolean loopback = "http".equalsIgnoreCase(scheme) && isLoopbackHost(uri.getHost());
        if (secure || loopback) {
            return;
        }
        throw new ProjectModelException(
            "Refusing insecure project repository URL '" + value + "': use https:// (or configure HTTP mirrors in ~/.pyronaut/settings.toml)");
    }

    static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return normalized.equals("localhost")
            || normalized.equals("127.0.0.1")
            || normalized.equals("::1")
            || normalized.equals("[::1]");
    }

    // A relative path is read from the project directory, and may name a directory beside the project, such as a
    // repository a build writes next to it: an absolute path or a file: URL could name the same directory.
    static Path repositoryPath(String value, Path projectDirectory) {
        Path declared = Path.of(value);
        Path path = declared.isAbsolute() || projectDirectory == null ? declared : projectDirectory.toAbsolutePath().resolve(declared);
        return path.toAbsolutePath().normalize();
    }

    static boolean evictResolvedArtifacts(Path localRepositoryPath, DependencyResult result) {
        Path localRepositoryRoot = localRepositoryPath.toAbsolutePath().normalize();
        boolean evicted = false;
        for (ArtifactResult artifactResult : result.getArtifactResults()) {
            Artifact artifact = artifactResult.getArtifact();
            if (artifact == null || artifact.getPath() == null) {
                continue;
            }
            Path artifactPath = artifact.getPath().toAbsolutePath().normalize();
            if (!artifactPath.startsWith(localRepositoryRoot)) {
                continue;
            }
            if (isMavenLocalArtifact(artifactResult, artifactPath)) {
                continue;
            }
            evicted |= deleteLocalArtifactFile(artifactPath);
        }
        return evicted;
    }

    static String missingDescriptorDetails(Exception failure, Path localRepositoryPath, boolean offline) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ArtifactDescriptorException descriptorFailure) {
                Throwable reason = descriptorFailure.getCause() == null ? descriptorFailure : descriptorFailure.getCause();
                return " (" + descriptorFailure.getMessage() + ": " + reason.getMessage()
                    + "). Each dependency's POM is required to resolve its transitive dependencies. "
                    + missingDescriptorRemedy(descriptorFailure, localRepositoryPath, offline);
            }
        }
        return "";
    }

    private static String missingDescriptorRemedy(ArtifactDescriptorException failure,
                                                  Path localRepositoryPath,
                                                  boolean offline) {
        String rerun = offline ? "rerun without --offline" : "rerun";
        Artifact artifact = failure.getResult() == null || failure.getResult().getRequest() == null
            ? null
            : failure.getResult().getRequest().getArtifact();
        if (artifact != null) {
            List<Path> entries = new ArrayList<>();
            for (Path repository : List.of(localRepositoryPath, MavenClasspathResolver.resolveLocalMavenRepository())) {
                Path entry = repository.toAbsolutePath().normalize()
                    .resolve(artifact.getGroupId().replace('.', '/'))
                    .resolve(artifact.getArtifactId())
                    .resolve(artifact.getBaseVersion());
                if (Files.isDirectory(entry) && !entries.contains(entry)) {
                    entries.add(entry);
                }
            }
            if (!entries.isEmpty()) {
                return "The local Maven repository holds an incomplete entry for " + artifact.getGroupId() + ":"
                    + artifact.getArtifactId() + ":" + artifact.getBaseVersion() + ". Delete "
                    + entries.stream().map(Path::toString).collect(Collectors.joining(" and "))
                    + " and " + rerun + " to download the artifact together with its POM.";
            }
        }
        return offline
            ? "Rerun without --offline to download the missing POM."
            : "Make sure a configured repository provides the artifact and its POM.";
    }

    private static boolean isMavenLocalArtifact(ArtifactResult artifactResult, Path artifactPath) {
        if (artifactResult.getRepository() != null && MAVEN_LOCAL.equals(artifactResult.getRepository().getId())) {
            return true;
        }
        Path remoteRepositories = artifactPath.resolveSibling("_remote.repositories");
        if (!Files.exists(remoteRepositories)) {
            return true;
        }
        try {
            String localInstallMarker = artifactPath.getFileName() + ">=";
            return Files.readAllLines(remoteRepositories).stream()
                .anyMatch(line -> line.equals(localInstallMarker));
        } catch (IOException e) {
            throw new ProjectModelException("Failed reading local dependency provenance: " + remoteRepositories, e);
        }
    }

    private static boolean deleteLocalArtifactFile(Path artifactPath) {
        boolean deleted = false;
        try {
            deleted |= Files.deleteIfExists(artifactPath);
            deleted |= Files.deleteIfExists(artifactPath.resolveSibling(artifactPath.getFileName() + ".sha1"));
            deleted |= Files.deleteIfExists(artifactPath.resolveSibling(artifactPath.getFileName() + ".md5"));
            deleted |= Files.deleteIfExists(artifactPath.resolveSibling(artifactPath.getFileName() + ".lastUpdated"));
        } catch (IOException e) {
            throw new ProjectModelException("Failed refreshing local dependency artifact: " + artifactPath, e);
        }
        return deleted;
    }

    private static boolean snapshotRepositoryEnabled() {
        String configured = System.getProperty("pyronaut.sonatype.snapshots.enabled");
        if (configured == null) {
            configured = System.getenv("PYRONAUT_SONATYPE_SNAPSHOTS");
        }
        return configured == null || Boolean.parseBoolean(configured);
    }

    private static RemoteRepository newRemoteRepository(String id, String url, boolean forceUpdates) {
        RemoteRepository.Builder builder = new RemoteRepository.Builder(id, "default", url);
        if (forceUpdates) {
            RepositoryPolicy policy = new RepositoryPolicy(
                true,
                RepositoryPolicy.UPDATE_POLICY_ALWAYS,
                RepositoryPolicy.CHECKSUM_POLICY_WARN
            );
            builder.setReleasePolicy(policy);
            builder.setSnapshotPolicy(policy);
        }
        return builder.build();
    }

    private static void addVerificationListener(SessionBuilder sessionBuilder,
                                                DependencyLock lock,
                                                MavenArtifactVerification verification) {
        if (!lock.active() && !verification.active()) {
            return;
        }
        sessionBuilder.withRepositoryListener(new AbstractRepositoryListener() {
            @Override
            public void artifactResolved(RepositoryEvent event) {
                if (event.getExceptions() == null || event.getExceptions().isEmpty()) {
                    lock.artifactResolved(event.getArtifact(), event.getRepository());
                    verification.verifyPom(event.getArtifact());
                }
            }
        });
    }

    private static Authentication authentication(ProxyConfigurationLoader.ProxyConfiguration proxyConfiguration) {
        if ((proxyConfiguration.username() == null || proxyConfiguration.username().isBlank())
            && (proxyConfiguration.password() == null || proxyConfiguration.password().isBlank())) {
            return null;
        }
        AuthenticationBuilder authenticationBuilder = new AuthenticationBuilder();
        if (proxyConfiguration.username() != null && !proxyConfiguration.username().isBlank()) {
            authenticationBuilder.addUsername(proxyConfiguration.username());
        }
        if (proxyConfiguration.password() != null && !proxyConfiguration.password().isBlank()) {
            authenticationBuilder.addPassword(proxyConfiguration.password());
        }
        return authenticationBuilder.build();
    }

    private static final class ProgressRepositoryListener extends AbstractRepositoryListener {
        private final DependencyProgressListener listener;

        private ProgressRepositoryListener(DependencyProgressListener listener) {
            this.listener = listener;
        }

        @Override
        public void artifactResolving(RepositoryEvent event) {
            if (event.getArtifact() != null) {
                listener.artifactPlanned(event.getArtifact().toString());
            }
        }

        @Override
        public void artifactResolved(RepositoryEvent event) {
            if (event.getArtifact() != null) {
                listener.artifactCompleted(event.getArtifact().toString());
            }
        }
    }

    private record VersionOverrideDependencyManager(DependencyManager delegate,
                                                    Map<String, String> overrides) implements DependencyManager {
        @Override
        public DependencyManagement manageDependency(Dependency dependency) {
            DependencyManagement management = delegate.manageDependency(dependency);
            String module = dependency.getArtifact().getGroupId() + ":" + dependency.getArtifact().getArtifactId();
            String version = overrides.get(module);
            if (version == null) {
                return management;
            }
            if (management == null) {
                management = new DependencyManagement();
            }
            return management.setVersion(version);
        }

        @Override
        public DependencyManager deriveChildManager(DependencyCollectionContext context) {
            DependencyManager child = delegate.deriveChildManager(context);
            return child == null ? null : new VersionOverrideDependencyManager(child, overrides);
        }
    }

    private static final class ProgressTransferListener implements TransferListener {
        private final DependencyProgressListener listener;

        private ProgressTransferListener(DependencyProgressListener listener) {
            this.listener = listener;
        }

        @Override
        public void transferInitiated(TransferEvent event) {
            // a transfer is told of once it starts, with the size of what it moves
        }

        @Override
        public void transferStarted(TransferEvent event) {
            if (event.getResource() != null) {
                listener.artifactStarted(event.getResource().getResourceName());
                listener.artifactProgressed(event.getResource().getResourceName(),
                    event.getTransferredBytes(), event.getResource().getContentLength());
            }
        }

        @Override
        public void transferProgressed(TransferEvent event) {
            if (event.getResource() != null) {
                listener.artifactProgressed(event.getResource().getResourceName(),
                    event.getTransferredBytes(), event.getResource().getContentLength());
            }
        }

        @Override
        public void transferCorrupted(TransferEvent event) {
            // a corrupted transfer is retried or fails, and is told of then
        }

        @Override
        public void transferSucceeded(TransferEvent event) {
            if (event.getResource() != null) {
                listener.artifactTransferFinished(event.getResource().getResourceName());
            }
        }

        @Override
        public void transferFailed(TransferEvent event) {
            // a failed transfer fails the resolution, which says what could not be resolved
        }
    }
}
