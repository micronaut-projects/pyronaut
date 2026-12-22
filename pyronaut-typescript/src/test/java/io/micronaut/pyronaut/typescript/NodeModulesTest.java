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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where the packages of a project are installed, and the one directory they are linked in where there are several.
 */
class NodeModulesTest {

    @TempDir
    Path directory;

    @Test
    void aWorkspaceIsWhatPnpmOrNpmSaysIsOne() throws IOException {
        Path root = directory.resolve("pnpm");
        Path app = Files.createDirectories(root.resolve("packages/app"));
        Files.writeString(root.resolve("pnpm-workspace.yaml"), "packages:\n  - packages/*\n");
        // a package.json that cannot be read names no workspace, and the search goes on above it
        Files.writeString(root.resolve("packages/package.json"), "{ not json");
        assertEquals(root, NodeModules.workspace(app));

        Path alone = Files.createDirectories(directory.resolve("alone/app"));
        Files.writeString(directory.resolve("alone/package.json"), "{ \"name\": \"not a workspace\" }");
        assertNull(NodeModules.workspace(alone));
    }

    @Test
    void theOnlyDirectoryOfPackagesIsTheOneThePackagesAreIn() throws IOException {
        Path project = Files.createDirectories(directory.resolve("project"));
        Path state = directory.resolve("state");
        assertEquals(project.resolve("node_modules"), NodeModules.of(project, state));
        Files.createDirectories(project.resolve("node_modules"));
        assertEquals(project.resolve("node_modules"), NodeModules.of(project, state));
        assertFalse(Files.exists(state));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void thePackagesOfAWorkspaceAreLinkedInOneDirectoryOnce() throws IOException {
        Path root = directory.resolve("workspace");
        Files.createDirectories(root);
        Files.writeString(root.resolve(Project.FILE_NAME), "{ \"workspaces\": [\"app\"] }");
        Path app = Files.createDirectories(root.resolve("app"));
        Files.createDirectories(app.resolve("node_modules/zod"));
        Files.createDirectories(root.resolve("node_modules/zod"));
        Files.createDirectories(root.resolve("node_modules/@acme/kit"));
        Files.createDirectories(root.resolve("node_modules/.bin"));
        Path state = directory.resolve("state");

        Path joined = NodeModules.of(app, state);
        assertEquals(state.resolve("node_modules"), joined);
        // the project's own package before that of the workspace, and nothing that is no package
        assertEquals(app.resolve("node_modules/zod").toRealPath(), joined.resolve("zod").toRealPath());
        assertEquals(root.resolve("node_modules/@acme/kit").toRealPath(), joined.resolve("@acme/kit").toRealPath());
        assertFalse(Files.exists(joined.resolve(".bin"), LinkOption.NOFOLLOW_LINKS));
        // linked once: a link taken away since is not made again while npm installed nothing
        Files.delete(joined.resolve("zod"));
        assertEquals(joined, NodeModules.of(app, state));
        assertFalse(Files.exists(joined.resolve("zod"), LinkOption.NOFOLLOW_LINKS));
        // the joined directory gone, as after a clean, is joined again
        // its links taken away, not what they lead to: the walk does not follow them
        try (Stream<Path> paths = Files.walk(joined)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
        assertEquals(joined, NodeModules.of(app, state));
        assertEquals(app.resolve("node_modules/zod").toRealPath(), joined.resolve("zod").toRealPath());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void whatIsLinkedAndIsNoPackageAnyMoreIsTakenAway() throws IOException {
        Path own = Files.createDirectories(directory.resolve("own"));
        Path workspace = Files.createDirectories(directory.resolve("workspace"));
        Files.createDirectories(own.resolve("zod"));
        Files.createDirectories(workspace.resolve("@acme/kit"));
        Path joined = Files.createDirectories(directory.resolve("joined"));
        // a directory that is no link, a link to a package that is gone, and a link to another place
        Files.createDirectories(joined.resolve("left-behind/lib"));
        Files.writeString(joined.resolve("left-behind/lib/index.js"), "");
        Path gone = Files.createDirectories(directory.resolve("gone"));
        Files.createSymbolicLink(joined.resolve("gone"), gone);
        Files.delete(gone);
        Files.createDirectories(joined.resolve("@acme"));
        Files.createSymbolicLink(joined.resolve("@acme/kit"), Files.createDirectories(directory.resolve("elsewhere")));
        Files.createSymbolicLink(joined.resolve("zod"), own.resolve("zod"));

        NodeModules.join(joined, List.of(own, workspace, directory.resolve("missing")));

        assertFalse(Files.exists(joined.resolve("left-behind")));
        assertFalse(Files.exists(joined.resolve("gone"), LinkOption.NOFOLLOW_LINKS));
        assertEquals(workspace.resolve("@acme/kit").toRealPath(), joined.resolve("@acme/kit").toRealPath());
        assertTrue(Files.isSymbolicLink(joined.resolve("zod")));
        assertEquals(own.resolve("zod").toRealPath(), joined.resolve("zod").toRealPath());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aCopyIsLinkedOnlyUnderTheNameOfAPackage() throws IOException {
        Path own = Files.createDirectories(directory.resolve("own"));
        Path copy = Files.createDirectories(directory.resolve("copy"));
        Path joined = directory.resolve("joined/node_modules");
        for (String name : List.of("../../escaped", "..", "@scope/../../../escaped", "a/b", "a\\b", "C:escaped")) {
            assertThrows(IllegalArgumentException.class, () -> NodeModules.join(joined, List.of(own), Map.of(name, copy)), name);
        }
        assertFalse(Files.exists(directory.resolve("escaped"), LinkOption.NOFOLLOW_LINKS));
        NodeModules.join(joined, List.of(own), Map.of("@scope/codec", copy, "codec", copy));
        assertTrue(Files.isSymbolicLink(joined.resolve("@scope/codec")));
        assertTrue(Files.isSymbolicLink(joined.resolve("codec")));
    }
}
