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
import org.eclipse.aether.repository.ProxySelector;
import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AetherSessionFactoryTest {

    @TempDir
    Path tempDir;

    @Test
    void eachRepositoryUsesTheProxyOfItsScheme() {
        ProxyConfigurationLoader loader = new ProxyConfigurationLoader(
            Map.of("HTTPS_PROXY", "http://secure-proxy:8443", "HTTP_PROXY", "http://plain-proxy:8080"),
            tempDir.resolve("missing.toml"),
            tempDir.resolve("missing.xml")
        );
        ProxySelector selector = AetherSessionFactory.buildProxySelector(loader.load().orElseThrow(), loader.loadHttp().orElseThrow());

        assertEquals("secure-proxy", selector.getProxy(repository("https://repo.example/maven2/")).getHost());
        assertEquals("plain-proxy", selector.getProxy(repository("http://repo.example/maven2/")).getHost());
    }

    @Test
    void aRelativeRepositoryPathOfAnUntrustedProjectStaysInTheProject() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path outside = Files.createDirectories(tempDir.resolve("outside"));

        assertEquals(project.resolve("repo").toAbsolutePath().normalize(),
            AetherSessionFactory.repositoryPath("repo", project, true));
        assertThrows(ProjectModelException.class, () -> AetherSessionFactory.repositoryPath("../outside", project, true));
        assertThrows(ProjectModelException.class, () -> AetherSessionFactory.repositoryPath("repo/../../outside", project, true));

        Files.createSymbolicLink(project.resolve("link"), outside);
        assertThrows(ProjectModelException.class, () -> AetherSessionFactory.repositoryPath("link", project, true));
        assertThrows(ProjectModelException.class, () -> AetherSessionFactory.repositoryPath("link/missing", project, true));

        // repositories of the user's own settings are not checked
        assertEquals(outside.toAbsolutePath().normalize(), AetherSessionFactory.repositoryPath("../outside", project, false));
    }

    private static RemoteRepository repository(String url) {
        return new RemoteRepository.Builder("repo", "default", url).build();
    }
}
