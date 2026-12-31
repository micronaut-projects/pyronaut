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

import io.micronaut.pyronaut.resolve.MavenRepositoryConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A project is brought up to the Micronaut of the command that runs, and never below what it names.
 */
class UpgradeCommandTest {

    // the settings of a user who has none
    private static final Supplier<MavenRepositoryConfiguration> NO_SETTINGS =
        () -> MavenRepositoryConfiguration.load(Path.of("no-such-directory", "settings.toml"));

    @TempDir
    Path directory;

    @Test
    void theVersionsAProjectNamesAreRaisedToThoseOfTheCommand() {
        String written = """
            {
              "name": "shop",
              "version": "1.0.0",
              "micronaut": {
                "core": "5.2.4",
                "platform": "5.2.1",
                "dependencies": { "runtime": ["io.micronaut:micronaut-http-server-netty"] }
              }
            }
            """;
        UpgradeCommand.Upgrade upgrade = UpgradeCommand.upgrade(written, "5.3.0", "5.2.4");
        assertEquals(List.of("Micronaut Core: 5.2.4 to 5.3.0", "The platform: 5.2.1 to 5.2.4"), upgrade.changes());
        assertEquals(written.replace("\"core\": \"5.2.4\"", "\"core\": \"5.3.0\"").replace("\"platform\": \"5.2.1\"", "\"platform\": \"5.2.4\""), upgrade.description());
        // the version of the package is no version of Micronaut
        assertTrue(upgrade.description().contains("\"version\": \"1.0.0\""));
    }

    @Test
    void theCompilerIsPinnedToTheReleaseTheCoreWorksWith() {
        String written = """
            {
              "devDependencies": { "typescript": "7.1.0-beta", "vitest": "^5.0.0" },
              "optionalDependencies": { "@typescript/typescript-linux-x64": "7.1.0-beta" },
              "config": { "typescript": "7.1.0-beta" },
              "micronaut": { "core": "5.3.0", "platform": "5.2.4" }
            }
            """;
        UpgradeCommand.Upgrade upgrade = UpgradeCommand.upgrade(written, "5.4.0", "5.2.4", "7.1.2");
        assertEquals(List.of("Micronaut Core: 5.3.0 to 5.4.0", "The TypeScript compiler: 7.1.0-beta to 7.1.2"), upgrade.changes());
        assertEquals(written.replace("5.3.0", "5.4.0")
            .replace("\"devDependencies\": { \"typescript\": \"7.1.0-beta\"", "\"devDependencies\": { \"typescript\": \"7.1.2\"")
            .replace("linux-x64\": \"7.1.0-beta\"", "linux-x64\": \"7.1.2\""), upgrade.description());
        // a project whose Core was raised before, with the compiler left as it was
        assertEquals(List.of("The TypeScript compiler: 7.1.0-beta to 7.1.2"),
            UpgradeCommand.upgrade(written.replace("5.3.0", "5.4.0"), "5.4.0", "5.2.4", "7.1.2").changes());
        // a newer Core keeps the compiler it works with, and what names no version is the project's
        assertEquals(List.of(), UpgradeCommand.upgrade(written.replace("5.3.0", "5.5.0"), "5.4.0", "5.2.4", "7.1.2").changes());
        String named = "{ \"devDependencies\": { \"typescript\": \"%s\" }, \"micronaut\": { \"core\": \"5.4.0\" } }";
        for (String own : List.of("file:../tsc", "../custom-ts", "./custom-ts", "~/custom-ts", "/work/custom-ts", "custom-ts.tgz", "custom-ts.TAR.GZ",
            "7.1.0-custom.tgz", "7.1.0-custom.tar.gz", "7.1.0-custom.tar",
            "owner/compiler", "owner/compiler#my-build", "github:owner/compiler", "git+ssh://git@example.com/compiler.git", "npm:@acme/typescript@7.1.0", "workspace:*")) {
            UpgradeCommand.Upgrade kept = UpgradeCommand.upgrade(named.formatted(own), "5.4.0", "5.2.4", "7.1.2");
            assertEquals(List.of(), kept.changes(), own);
            assertEquals(named.formatted(own), kept.description());
        }
        // a range and a tag are of the registry, which npm may have installed another release for
        for (String ofRegistry : List.of("^7.0.0", ">=7.0 <8", "7.x || 8", "*", "", "latest", "next-7")) {
            assertEquals(named.formatted("7.1.2"), UpgradeCommand.upgrade(named.formatted(ofRegistry), "5.4.0", "5.2.4", "7.1.2").description(), ofRegistry);
        }
    }

    @Test
    void aVersionIsNeverLowered() {
        String newer = "{ \"micronaut\": { \"core\": \"5.4.0-SNAPSHOT\", \"platform\": \"5.2.4\" } }";
        UpgradeCommand.Upgrade upgrade = UpgradeCommand.upgrade(newer, "5.3.0", "5.2.4");
        assertTrue(upgrade.changes().isEmpty());
        assertEquals(newer, upgrade.description());
        // a snapshot comes before its release
        assertEquals(List.of("Micronaut Core: 5.3.0-SNAPSHOT to 5.3.0"),
            UpgradeCommand.upgrade("{ \"micronaut\": { \"core\": \"5.3.0-SNAPSHOT\" } }", "5.3.0", "5.2.4").changes());
    }

    @Test
    void aVersionWrittenAsAnObjectIsRaisedToo() {
        UpgradeCommand.Upgrade upgrade = UpgradeCommand.upgrade("{ \"micronaut\": { \"core\": { \"version\": \"5.2.0\" }, \"platform\": \"5.2.4\" } }", "5.3.0", "5.2.4");
        assertEquals("{ \"micronaut\": { \"core\": { \"version\": \"5.3.0\" }, \"platform\": \"5.2.4\" } }", upgrade.description());
    }

    @Test
    void onlyTheVersionsOfTheMicronautFieldAreRaised() {
        // another field, and an object within, may have a "core" or a "platform" of their own
        String written = "{ \"config\": { \"core\": \"1.0.0\", \"platform\": \"x\" }, \"note\": \"\\\"micronaut\\\": {\", \"micronaut\": { \"core\": \"5.2.0\", \"platform\": \"5.2.0\" } }";
        UpgradeCommand.Upgrade upgrade = UpgradeCommand.upgrade(written, "5.3.0", "5.2.4");
        assertEquals("{ \"config\": { \"core\": \"1.0.0\", \"platform\": \"x\" }, \"note\": \"\\\"micronaut\\\": {\", \"micronaut\": { \"core\": \"5.3.0\", \"platform\": \"5.2.4\" } }", upgrade.description());
        assertEquals(List.of(), UpgradeCommand.upgrade("{ \"config\": { \"core\": \"1.0.0\" } }", "5.3.0", "5.2.4").changes());
    }

    @Test
    void theCommandWritesTheFileUnlessItIsAskedNotTo() throws IOException {
        Path file = directory.resolve("package.json");
        // the repositories it names have whatever this command names, a snapshot of a development build too
        String old = "{ \"micronaut\": { \"core\": \"5.0.0\", \"platform\": \"5.0.0\", \"repositories\": [\"https://repo.example/maven\"] } }";
        Files.writeString(file, old);
        assertEquals(0, MicronautMain.run(new String[] {"upgrade", "--dry-run", "--project-dir", directory.toString()}));
        assertEquals(old, Files.readString(file));

        assertEquals(0, MicronautMain.run(new String[] {"upgrade", "--project-dir", directory.toString()}));
        String upgraded = Files.readString(file);
        assertTrue(upgraded.contains("\"core\": \"" + CommandVersions.CORE + "\""), upgraded);
        assertTrue(upgraded.contains("\"platform\": \"" + CommandVersions.PLATFORM + "\""), upgraded);
        // again, and nothing changes
        assertEquals(0, MicronautMain.run(new String[] {"upgrade", "--project-dir", directory.toString()}));
        assertEquals(upgraded, Files.readString(file));

        assertEquals(2, MicronautMain.run(new String[] {"upgrade", "--project-dir", directory.resolve("none").toString()}));
        assertEquals(2, MicronautMain.run(new String[] {"upgrade", "--latest"}));
        assertEquals(0, MicronautMain.run(new String[] {"upgrade", "--help"}));
        assertEquals(2, MicronautMain.run(new String[] {"upgrade", "--project-dir"}));
    }

    @Test
    void avoidsNestedKeysHandlesMultiKeyObjectsAndRejectsMalformedJson() throws IOException {
        String multiKey = """
            {
              "micronaut": {
                "core": { "repositories": ["central"], "version": "5.2.0" },
                "platform": "5.2.0",
                "nested": { "core": "1.0.0", "platform": "1.0.0" }
              }
            }
            """;
        UpgradeCommand.Upgrade upgrade = UpgradeCommand.upgrade(multiKey, "5.4.0", "5.3.0");
        assertTrue(upgrade.description().contains("\"version\": \"5.4.0\""), upgrade.description());
        assertTrue(upgrade.description().contains("\"platform\": \"5.3.0\""), upgrade.description());
        assertTrue(upgrade.description().contains("\"nested\": { \"core\": \"1.0.0\", \"platform\": \"1.0.0\" }"), upgrade.description());

        // Unterminated trailing quote should return null instead of throwing StringIndexOutOfBoundsException
        assertEquals(null, UpgradeCommand.micronautField("{ \"micronaut\": \""));

        Files.writeString(directory.resolve("package.json"), "{ \"micronaut\": { \"core\": ");
        assertEquals(1, MicronautMain.run(new String[] {"upgrade", "--project-dir", directory.toString()}));
    }

    @Test
    void aSnapshotIsNotNamedWhereTheProjectCouldNotResolveIt() {
        String plain = "{ \"name\": \"shop\", \"micronaut\": { \"core\": \"5.3.0\" } }";
        // the default repositories, where sync searches no snapshot repository
        assertTrue(UpgradeCommand.unresolvable(plain, plain.replace("5.3.0", "5.4.0-SNAPSHOT"), null, NO_SETTINGS, directory).contains("5.4.0-SNAPSHOT"));
        String platform = "{ \"micronaut\": { \"core\": \"5.3.0\", \"platform\": \"5.2.4\" } }";
        assertTrue(UpgradeCommand.unresolvable(platform, platform.replace("5.2.4", "5.4.0-SNAPSHOT"), "false", NO_SETTINGS, directory).contains("5.4.0-SNAPSHOT"));
        // Maven Central named on its own holds no snapshot either
        String central = "{ \"micronaut\": { \"core\": \"5.3.0\", \"repositories\": [\"mavenCentral\"] } }";
        assertTrue(UpgradeCommand.unresolvable(central, central.replace("5.3.0", "5.4.0-SNAPSHOT"), null, NO_SETTINGS, directory).contains("5.4.0-SNAPSHOT"));
        // a release, repositories the project names, or the snapshot repository asked for
        assertNull(UpgradeCommand.unresolvable(plain, plain.replace("5.3.0", "5.4.0"), null, NO_SETTINGS, directory));
        String named = "{ \"micronaut\": { \"core\": \"5.3.0\", \"repositories\": [\"mavenCentral\", \"https://repo.example/snapshots\"] } }";
        assertNull(UpgradeCommand.unresolvable(named, named.replace("5.3.0", "5.4.0-SNAPSHOT"), null, NO_SETTINGS, directory));
        assertNull(UpgradeCommand.unresolvable(plain, plain.replace("5.3.0", "5.4.0-SNAPSHOT"), "true", NO_SETTINGS, directory));
        // a snapshot the upgrade does not write: only the platform is raised, to a release
        String platformOnly = "{ \"micronaut\": { \"platform\": \"5.2.4\" } }";
        assertNull(UpgradeCommand.unresolvable(platformOnly, platformOnly.replace("5.2.4", "5.2.6"), null, NO_SETTINGS, directory));
    }

    @Test
    void aSnapshotWrittenAsAnObjectIsRefusedAndTheFileIsLeftAsItWas() throws IOException {
        String object = "{ \"micronaut\": { \"core\": { \"version\": \"5.3.0\" } } }";
        assertTrue(UpgradeCommand.unresolvable(object, object.replace("5.3.0", "5.4.0-SNAPSHOT"), null, NO_SETTINGS, directory).contains("5.4.0-SNAPSHOT"));

        Path file = Files.writeString(directory.resolve("package.json"), object);
        assertEquals(1, UpgradeCommand.upgradeFile(file, false, "5.4.0-SNAPSHOT", "5.2.6", null, NO_SETTINGS));
        assertEquals(object, Files.readString(file));
    }

    @Test
    void aSnapshotIsNamedWhereTheUsersSettingsGiveSyncARepositoryThatCouldHoldIt() throws IOException {
        String central = "{ \"micronaut\": { \"core\": \"5.3.0\", \"repositories\": [\"mavenCentral\"] } }";
        String plain = "{ \"micronaut\": { \"core\": \"5.3.0\" } }";
        // one put before those of every project
        Supplier<MavenRepositoryConfiguration> prepended = settings("prepend-repositories = [\"https://repo.example/snapshots\"]");
        assertNull(UpgradeCommand.unresolvable(central, central.replace("5.3.0", "5.4.0-SNAPSHOT"), null, prepended, directory));
        // one for a project that names none, and not for one that names its own
        Supplier<MavenRepositoryConfiguration> defaults = settings("repositories = [\"https://repo.example/snapshots\"]");
        assertNull(UpgradeCommand.unresolvable(plain, plain.replace("5.3.0", "5.4.0-SNAPSHOT"), null, defaults, directory));
        assertTrue(UpgradeCommand.unresolvable(central, central.replace("5.3.0", "5.4.0-SNAPSHOT"), null, defaults, directory).contains("5.4.0-SNAPSHOT"));
    }

    // The Maven settings of a user, with the given lines in [maven]
    @Test
    void aRepositoryIsHeldToTheAddressSyncSearchesItAtAfterTheMirrors() throws IOException {
        // Maven Central named by its address is Maven Central, and the file is left as it was
        for (String address : List.of("https://repo1.maven.org/maven2/", "https://repo.maven.apache.org/maven2")) {
            String central = "{ \"micronaut\": { \"core\": \"5.3.0\", \"repositories\": [\"" + address + "\"] } }";
            assertTrue(UpgradeCommand.unresolvable(central, central.replace("5.3.0", "5.4.0-SNAPSHOT"), null, NO_SETTINGS, directory).contains("5.4.0-SNAPSHOT"), address);
            Path file = Files.writeString(directory.resolve("package.json"), central);
            assertEquals(1, UpgradeCommand.upgradeFile(file, false, "5.4.0-SNAPSHOT", "5.2.6", null, NO_SETTINGS), address);
            assertEquals(central, Files.readString(file), address);
        }
        // and one a mirror takes the place of is searched at the mirror, which could hold the snapshot
        String central = "{ \"micronaut\": { \"core\": \"5.3.0\", \"repositories\": [\"mavenCentral\"] } }";
        String plain = "{ \"micronaut\": { \"core\": \"5.3.0\" } }";
        Supplier<MavenRepositoryConfiguration> mirrored = settings("""
            [[maven.mirrors]]
            id = "snapshots"
            url = "https://repo.example/snapshots"
            mirror-of = "mavenCentral"
            """);
        assertNull(UpgradeCommand.unresolvable(central, central.replace("5.3.0", "5.4.0-SNAPSHOT"), null, mirrored, directory));
        assertNull(UpgradeCommand.unresolvable(plain, plain.replace("5.3.0", "5.4.0-SNAPSHOT"), null, mirrored, directory));
        Path file = Files.writeString(directory.resolve("package.json"), central);
        assertEquals(0, UpgradeCommand.upgradeFile(file, false, "5.4.0-SNAPSHOT", "5.2.6", null, mirrored));
        assertTrue(Files.readString(file).contains("5.4.0-SNAPSHOT"));
        // a mirror of Maven Central itself is Maven Central
        Supplier<MavenRepositoryConfiguration> centralMirror = settings("""
            [[maven.mirrors]]
            id = "central"
            url = "https://repo.maven.apache.org/maven2/"
            mirror-of = "*"
            """);
        String named = "{ \"micronaut\": { \"core\": \"5.3.0\", \"repositories\": [\"https://repo.example/snapshots\"] } }";
        assertTrue(UpgradeCommand.unresolvable(named, named.replace("5.3.0", "5.4.0-SNAPSHOT"), null, centralMirror, directory).contains("5.4.0-SNAPSHOT"));
        // a repository the settings put first is mirrored by the id sync gives it, prepend-0: to Maven Central here,
        // so sync searches Central alone, and the file is left as it was
        Supplier<MavenRepositoryConfiguration> prependedToCentral = settings("""
            prepend-repositories = ["https://repo.example/snapshots"]
            [[maven.mirrors]]
            id = "central"
            url = "https://repo1.maven.org/maven2/"
            mirror-of = "prepend-0"
            """);
        assertTrue(UpgradeCommand.unresolvable(central, central.replace("5.3.0", "5.4.0-SNAPSHOT"), null, prependedToCentral, directory).contains("5.4.0-SNAPSHOT"));
        Path prepended = Files.writeString(directory.resolve("package.json"), central);
        assertEquals(1, UpgradeCommand.upgradeFile(prepended, false, "5.4.0-SNAPSHOT", "5.2.6", null, prependedToCentral));
        assertEquals(central, Files.readString(prepended));
    }

    @Test
    void aRepositoryOfTheProjectIsReadFromTheProjectWhereverTheCommandRuns() throws IOException {
        // the project names repo, the settings put the same directory first by a path read from the settings'
        // directory, and the mirror sync selects by the project's id, repo-0, is Maven Central: sync searches Central
        // alone, from any directory
        // the settings are read from their real directory, so the project is put under the real path of a temporary
        // directory that a link may lead to, as /var is on macOS
        Path project = Files.createDirectories(directory.toRealPath().resolve("project"));
        Files.createDirectories(project.resolve("repo"));
        String named = "{ \"micronaut\": { \"core\": \"5.3.0\", \"repositories\": [\"repo\"] } }";
        Supplier<MavenRepositoryConfiguration> sameDirectory = settings("""
            prepend-repositories = ["../project/repo"]
            [[maven.mirrors]]
            id = "central"
            url = "https://repo1.maven.org/maven2/"
            mirror-of = "repo-0"
            """);
        Path file = Files.writeString(project.resolve("package.json"), named);
        assertEquals(1, UpgradeCommand.upgradeFile(file, false, "5.4.0-SNAPSHOT", "5.2.6", null, sameDirectory));
        assertEquals(named, Files.readString(file));
    }

    private Supplier<MavenRepositoryConfiguration> settings(String lines) throws IOException {
        Path file = Files.writeString(Files.createDirectories(directory.resolve("settings")).resolve("settings.toml"), "[maven]\n" + lines + "\n");
        MavenRepositoryConfiguration read = MavenRepositoryConfiguration.load(file);
        return () -> read;
    }

    @Test
    void anUpgradeOfOnlyThePlatformToAReleaseIsWrittenByACommandOfACoreSnapshot() {
        String written = "{ \"micronaut\": { \"platform\": \"5.2.4\" } }";
        UpgradeCommand.Upgrade upgrade = UpgradeCommand.upgrade(written, "5.4.0-SNAPSHOT", "5.2.6");
        assertEquals("{ \"micronaut\": { \"platform\": \"5.2.6\" } }", upgrade.description());
        assertNull(UpgradeCommand.unresolvable(written, upgrade.description(), null, NO_SETTINGS, directory));
    }

    @Test
    void theManifestKeepsWhoMayReadIt() throws IOException {
        Path file = Files.writeString(directory.resolve("package.json"), "{}");
        if (Files.getFileAttributeView(file, PosixFileAttributeView.class) == null) {
            return;
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));

        UpgradeCommand.writeAtomic(file, "{ \"name\": \"shop\" }");

        assertEquals("{ \"name\": \"shop\" }", Files.readString(file));
        assertEquals(PosixFilePermissions.fromString("rw-r--r--"), Files.getPosixFilePermissions(file));
    }
}
