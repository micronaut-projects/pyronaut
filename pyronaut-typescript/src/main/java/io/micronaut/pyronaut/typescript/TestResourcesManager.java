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
package io.micronaut.pyronaut.typescript;

import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.resolve.InstallScope;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Instance-scoped owner of a {@link TestResourcesSession} that outlives {@code dev}/{@code test} restarts within one
 * command invocation and shuts down cleanly on close.
 */
final class TestResourcesManager implements AutoCloseable {

    private TestResourcesSession session;
    private List<Path> classpath = List.of();
    private ProjectModel.TestResources configured;
    private Thread shutdownHook;

    synchronized List<String> properties(Project project, Libraries libraries, JvmCommand jvm) throws IOException {
        if (!project.testResources() || MicronautMain.testResourcesDisabled(System::getenv)) {
            stop();
            return List.of();
        }
        List<Path> resolvedClasspath = DependencySync.classpath(project, libraries, InstallScope.TEST_RESOURCES_SERVER.cliValue());
        ProjectModel.TestResources currentConfigured = project.model().settings().testResources();
        if (session != null && (!resolvedClasspath.equals(classpath) || !currentConfigured.equals(configured))) {
            stop();
        }
        if (session == null) {
            long started = System.nanoTime();
            ensureHook();
            session = TestResourcesSession.start(project.state().resolve("test-resources"), currentConfigured, resolvedClasspath, jvm.jdk().java());
            classpath = resolvedClasspath;
            configured = currentConfigured;
            System.err.printf(Locale.ROOT, "[micronaut] test resources at %s%s, in %.2f s%n", session.uri(),
                session.started() ? "" : " of a session that runs already", (System.nanoTime() - started) / 1e9);
        }
        return session.properties();
    }

    synchronized void stop() {
        if (session != null) {
            session.stop();
            session = null;
        }
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // Shutdown already in progress.
            }
            shutdownHook = null;
        }
    }

    @Override
    public void close() {
        stop();
    }

    private void ensureHook() {
        if (shutdownHook != null) {
            return;
        }
        shutdownHook = new Thread(this::stop, "micronaut-test-resources");
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            shutdownHook = null;
        }
    }
}
