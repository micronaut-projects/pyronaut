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
import io.micronaut.pyronaut.toolchain.JavaToolchain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What the command reads before it resolves, runs or removes anything.
 */
class MicronautMainSyncTest {

    @TempDir
    Path directory;

    @Test
    void updateAndLockedAreRejectedTogetherBeforeAnythingIsTouched() {
        assertThrows(IllegalArgumentException.class, () -> CliOptions.parse(new String[]{"sync", "--update", "--locked"}));
        assertTrue(CliOptions.parse(new String[]{"sync", "--update"}).update());
    }

    @Test
    void aClassPathIsResolvedAgainWhereAnArtifactItListsIsGone() throws IOException {
        Path jar = Files.writeString(directory.resolve("a.jar"), "");
        Path classpath = Files.writeString(directory.resolve("runtime.classpath"), jar + "\n");
        String before = DependencySync.artifacts(List.of(classpath));
        // as after the local Maven repository was pruned
        Files.delete(jar);
        assertFalse(before.equals(DependencySync.artifacts(List.of(classpath))));
    }

    @Test
    void theJavaVersionIsTheOneTheProjectNamesAndNeverOneOlderThanMicronautNeeds() {
        assertEquals(JavaToolchain.JAVA_VERSION, JvmCommand.requiredJavaVersion(null));
        assertEquals(JavaToolchain.JAVA_VERSION, JvmCommand.requiredJavaVersion(toolchain(null)));
        assertEquals(JavaToolchain.JAVA_VERSION, JvmCommand.requiredJavaVersion(toolchain(21)));
        assertEquals(JavaToolchain.JAVA_VERSION + 1, JvmCommand.requiredJavaVersion(toolchain(JavaToolchain.JAVA_VERSION + 1)));
    }

    @Test
    void cleanRemovesWhatABuildWroteToDistAndLeavesTheRest(@TempDir Path project) throws IOException {
        Files.writeString(project.resolve("package.json"), "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Project loaded = Project.load(project);
        Path dist = Files.createDirectories(project.resolve("dist"));
        Path jar = Files.writeString(dist.resolve("shop-1.0.0.jar"), "jar");
        BuildCommand.recordOutput(loaded, jar);
        BuildCommand.recordOutput(loaded, jar);
        Path other = Files.writeString(dist.resolve("bundle.js"), "written by another script");

        BuildCommand.clean(loaded);
        assertFalse(Files.exists(jar));
        assertTrue(Files.isRegularFile(other));
        assertFalse(Files.exists(loaded.state()));

        Files.delete(other);
        Files.writeString(jar, "jar");
        BuildCommand.recordOutput(loaded, jar);
        BuildCommand.clean(loaded);
        assertFalse(Files.exists(dist), "a dist that only the build wrote to is removed");
    }

    @Test
    void cleanRemovesOnlyTheFilesOfTheProjectsOwnDist(@TempDir Path directory) throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path elsewhere = Files.createDirectories(directory.resolve("elsewhere"));
        Files.writeString(project.resolve("package.json"), "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Project loaded = Project.load(project);
        Path kept = Files.writeString(elsewhere.resolve("shop-1.0.0.jar"), "kept");

        // a directory of dist that is a link, where the account may make one: Windows asks a privilege of it
        Path dist = Files.createDirectories(project.resolve("dist"));
        try {
            Files.createSymbolicLink(dist.resolve("linked"), elsewhere);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "no symbolic link can be made here: " + e);
        }
        BuildCommand.recordOutput(loaded, dist.resolve("linked").resolve("shop-1.0.0.jar"));
        BuildCommand.clean(loaded);
        assertTrue(Files.isRegularFile(kept));

        // dist that is a link
        Files.delete(dist.resolve("linked"));
        Files.delete(dist);
        Files.createSymbolicLink(dist, elsewhere);
        BuildCommand.recordOutput(loaded, dist.resolve("shop-1.0.0.jar"));
        BuildCommand.clean(loaded);
        assertTrue(Files.isRegularFile(kept));
    }

    @Test
    void cleanRemovesTheDockerfileABuildOfAnImageWrote(@TempDir Path project) throws IOException {
        Files.writeString(project.resolve("package.json"), "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Project loaded = Project.load(project);
        Path dist = Files.createDirectories(project.resolve("dist"));
        Path jar = Files.writeString(dist.resolve("shop-1.0.0.jar"), "jar");
        BuildCommand.recordOutput(loaded, jar);
        Path dockerfile = BuildCommand.dockerfile(loaded, jar);
        Path other = Files.writeString(dist.resolve("bundle.js"), "written by another script");

        BuildCommand.clean(loaded);
        assertFalse(Files.exists(dockerfile));
        assertFalse(Files.exists(jar));
        assertTrue(Files.isRegularFile(other));
    }

    @Test
    void theConfigurationOfLogbackOfTheCommandIsWrittenOnlyWhereItChanged(@TempDir Path project) throws IOException {
        Files.writeString(project.resolve("package.json"), "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.4\" } }");
        Project loaded = Project.load(project);
        Path logback = BuildCommand.defaultLogging(loaded).resolve("logback.xml");
        FileTime written = FileTime.fromMillis(1_000_000_000_000L);
        Files.setLastModifiedTime(logback, written);

        // a second build leaves it with its time, and the jar it is packaged in is not written again for it
        BuildCommand.defaultLogging(loaded);
        assertEquals(written, Files.getLastModifiedTime(logback));

        Files.writeString(logback, "changed");
        BuildCommand.defaultLogging(loaded);
        assertEquals(Packaging.logback(), Files.readString(logback));
    }

    private static ProjectModel.Toolchain toolchain(Integer javaVersion) {
        return new ProjectModel.Toolchain(null, null, null, javaVersion, null, null);
    }
}
