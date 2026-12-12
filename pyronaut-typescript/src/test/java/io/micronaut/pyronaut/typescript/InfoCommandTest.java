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

import io.micronaut.pyronaut.toolchain.Jdk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What the command says of itself, of the machine and of a project, without resolving anything.
 */
class InfoCommandTest {

    @TempDir
    Path directory;

    @Test
    void theVersionIsTheOneOfThePackageTheCommandIsInstalledFrom() throws IOException {
        Path home = Files.createDirectories(directory.resolve("node_modules/@micronaut-projects/cli-darwin-arm64"));
        Files.writeString(home.resolve("package.json"), "{ \"name\": \"@micronaut-projects/cli-darwin-arm64\", \"version\": \"1.4.2\" }");
        InfoCommand.Installed installed = InfoCommand.installed(home, true);
        assertEquals("micronaut 1.4.2", InfoCommand.versionLine(installed));
        assertEquals(home, installed.home());

        List<String> lines = InfoCommand.command(installed);
        assertEquals("micronaut 1.4.2", lines.get(0));
        assertTrue(lines.get(1).contains(CommandVersions.COMMAND + ", a native executable"), lines.get(1));
        assertTrue(lines.stream().anyMatch(line -> line.contains("Micronaut Core") && line.contains(CommandVersions.CORE)), lines.toString());
        assertTrue(lines.stream().anyMatch(line -> line.contains("installed in") && line.endsWith(home.toString())), lines.toString());
    }

    @Test
    void aCommandThatIsRunFromItsBuildSaysTheVersionOfTheBuild() throws IOException {
        assertEquals("micronaut " + CommandVersions.COMMAND, InfoCommand.versionLine(InfoCommand.installed(null, false)));
        // a directory that is no package, and one whose package.json cannot be read
        InfoCommand.Installed beside = InfoCommand.installed(directory, false);
        assertEquals(CommandVersions.COMMAND, beside.version());
        assertNull(beside.home());
        Files.writeString(directory.resolve("package.json"), "{ not JSON");
        assertEquals(CommandVersions.COMMAND, InfoCommand.installed(directory, false).version());
        assertFalse(InfoCommand.command(beside).stream().anyMatch(line -> line.contains("installed in")));
        // the tests run the command from its build
        assertEquals("micronaut " + CommandVersions.COMMAND, InfoCommand.versionLine(InfoCommand.installed()));
    }

    @Test
    void theMachineIsDescribedWithWhatIsThereAndWhatIsNot() {
        List<String> found = InfoCommand.machine(Optional.of(new Jdk(Path.of("/opt/graalvm"), "25.0.2", "25.0.2+10.1")), "v26.12.1", "11.6.0");
        assertEquals("Machine", found.get(0));
        assertTrue(found.stream().anyMatch(line -> line.contains("JDK") && line.contains("GraalVM 25.0.2+10.1, Java 25.0.2, in /opt/graalvm")), found.toString());
        assertTrue(found.stream().anyMatch(line -> line.contains("Node.js") && line.endsWith("v26.12.1")), found.toString());
        assertTrue(found.stream().anyMatch(line -> line.contains("npm") && line.endsWith("11.6.0")), found.toString());

        List<String> missing = InfoCommand.machine(Optional.empty(), null, null);
        assertTrue(missing.stream().anyMatch(line -> line.contains("JDK") && line.contains("none of Java 25 found")), missing.toString());
        assertTrue(missing.stream().anyMatch(line -> line.contains("Node.js") && line.contains("not found on the PATH")), missing.toString());

        List<String> plain = InfoCommand.machine(Optional.of(new Jdk(Path.of("/opt/jdk"), "25.0.1", null)), null, null);
        assertTrue(plain.stream().anyMatch(line -> line.contains("Java 25.0.1, in /opt/jdk") && !line.contains("GraalVM")), plain.toString());
    }

    @Test
    void aProjectIsDescribedByItsFilesAlone() throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            {
              "name": "shop",
              "version": "1.2.3",
              "devDependencies": { "vitest": "^5.1.0" },
              "micronaut": {
                "core": "5.3.0",
                "platform": "5.2.4",
                "web": { "directory": "web" },
                "testResources": { "enabled": true },
                "dependencies": {
                  "runtime": ["io.micronaut:micronaut-http-server-netty", "ch.qos.logback:logback-classic"],
                  "build": ["io.micronaut.serde:micronaut-serde-processor"],
                  "test": ["io.micronaut:micronaut-http-client"]
                }
              }
            }
            """);
        Path root = directory.toAbsolutePath().normalize();

        List<String> unresolved = InfoCommand.project(directory);
        assertEquals("Project shop 1.2.3", unresolved.get(0));
        assertTrue(has(unresolved, "directory", root.toString()), unresolved.toString());
        assertTrue(has(unresolved, "Micronaut Core", "5.3.0"), unresolved.toString());
        assertTrue(has(unresolved, "Micronaut Platform", "5.2.4"), unresolved.toString());
        assertTrue(has(unresolved, "packaged as", "fat-jar"), unresolved.toString());
        assertTrue(has(unresolved, "sources", "src, tests in test"), unresolved.toString());
        assertTrue(has(unresolved, "TypeScript compiler", "not installed: run `npm install`"), unresolved.toString());
        assertTrue(has(unresolved, "Vitest", "not installed"), unresolved.toString());
        assertTrue(has(unresolved, "test resources", "on"), unresolved.toString());
        assertTrue(has(unresolved, "front end", "web"), unresolved.toString());
        assertFalse(unresolved.stream().anyMatch(line -> line.contains("features")), unresolved.toString());
        assertTrue(unresolved.contains("Java dependencies, not resolved yet: micronaut.lock is written by `micronaut sync`"), unresolved.toString());
        // named as the project names it, where nothing says a version
        assertTrue(has(unresolved, "runtime", "io.micronaut:micronaut-http-server-netty"), unresolved.toString());

        // installed and synced: the compiler and Vitest by their packages, the dependencies by the lock file
        for (String platform : List.of("darwin-arm64", "darwin-x64", "linux-arm64", "linux-x64", "win32-arm64", "win32-x64")) {
            Path compiler = Files.createDirectories(directory.resolve("node_modules/@typescript/typescript-" + platform + "/lib"));
            Files.writeString(compiler.resolve(platform.startsWith("win32") ? "tsc.exe" : "tsc"), "");
            Files.writeString(compiler.getParent().resolve("package.json"), "{ \"version\": \"7.1.0\" }");
        }
        Files.writeString(Files.createDirectories(directory.resolve("node_modules/vitest")).resolve("package.json"), "{ \"version\": \"5.1.0\" }");
        Files.writeString(directory.resolve("micronaut-cli.yml"), "sourceLanguage: typescript\nfeatures: [netty-server, vitest]\n");
        Files.writeString(directory.resolve("micronaut.lock"), """
            version = 1

            [[artifact]]
            coordinates = "ch.qos.logback:logback-classic:jar:1.5.37"
            path = "ch/qos/logback/logback-classic/1.5.37/logback-classic-1.5.37.jar"

            [[artifact]]
            coordinates = "ch.qos.logback:logback-classic:pom:1.5.37"

            [[artifact]]
            coordinates = "io.micronaut:micronaut-http-server-netty:jar:5.3.0"

            [[artifact]]
            coordinates = "io.netty:netty-transport-native-epoll:jar:linux-x86_64:4.2.20.Final"

            [[artifact]]
            coordinates = "io.micronaut.serde:micronaut-serde-processor:jar:3.2.6"
            """);
        List<String> resolved = InfoCommand.project(directory);
        assertTrue(has(resolved, "TypeScript compiler", "7.1.0"), resolved.toString());
        assertTrue(has(resolved, "Vitest", "5.1.0"), resolved.toString());
        assertTrue(has(resolved, "features", "netty-server, vitest"), resolved.toString());
        assertTrue(resolved.contains("Java dependencies, with the versions of micronaut.lock"), resolved.toString());
        assertTrue(has(resolved, "runtime", "io.micronaut:micronaut-http-server-netty 5.3.0"), resolved.toString());
        assertTrue(has(resolved, "runtime", "ch.qos.logback:logback-classic 1.5.37"), resolved.toString());
        assertTrue(has(resolved, "build", "io.micronaut.serde:micronaut-serde-processor 3.2.6"), resolved.toString());
        // named by the project and not in the lock file: the project changed since it was synced
        assertTrue(has(resolved, "test", "io.micronaut:micronaut-http-client (not in micronaut.lock: run `micronaut sync`)"), resolved.toString());
        // nothing was written
        assertFalse(Files.exists(directory.resolve(".micronaut")));
    }

    @Test
    void aDirectoryThatIsNoProjectIsSaidToBeNone() throws IOException {
        List<String> none = InfoCommand.project(directory);
        assertEquals(1, none.size());
        assertTrue(none.get(0).startsWith("No project: No package.json in "), none.toString());

        Files.writeString(directory.resolve("package.json"), "{ \"name\": \"plain\" }");
        assertTrue(InfoCommand.project(directory).get(0).contains("has no \"micronaut\" field"));
    }

    @Test
    void theLockFileGivesTheVersionOfEachJar() {
        Map<String, String> versions = InfoCommand.locked("""
            coordinates = "a.b:one:jar:1.0"
            coordinates = "a.b:one:pom:1.0"
            coordinates = "a.b:two:jar:natives:2.0"
            coordinates = "a.b:three:pom:3.0"
            """);
        assertEquals(Map.of("a.b:one", "1.0", "a.b:two", "2.0"), versions);
    }

    @Test
    void theCommandAnswersToItsNames() {
        assertEquals(0, MicronautMain.run(new String[] {"--version"}));
        assertEquals(0, MicronautMain.run(new String[] {"-V"}));
        assertEquals(0, MicronautMain.run(new String[] {"version"}));
        assertEquals(0, MicronautMain.run(new String[] {"info", "--help"}));
        assertEquals(2, MicronautMain.run(new String[] {"info", "--json"}));
        assertEquals(2, MicronautMain.run(new String[] {"info", "--project-dir"}));
        assertEquals(0, MicronautMain.run(new String[] {"info", "--project-dir", directory.toString()}));
    }

    @Test
    void doesNotMutateWorkspaceStateAndHandlesMissingFeaturesLine() throws IOException {
        Path workspace = Files.createDirectories(directory.resolve("ws"));
        Files.writeString(workspace.resolve("package.json"), "{ \"name\": \"ws\", \"workspaces\": [\"app\"] }");
        Files.writeString(Files.createDirectories(workspace.resolve("node_modules/vitest")).resolve("package.json"), "{ \"version\": \"5.1.0\" }");
        Path app = Files.createDirectories(workspace.resolve("app"));
        Files.writeString(app.resolve("package.json"), "{ \"name\": \"app\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.6\" } }");
        Files.writeString(app.resolve("micronaut-cli.yml"), "sourceLanguage: typescript\n");
        Files.createDirectories(app.resolve("node_modules/other"));

        List<String> lines = InfoCommand.project(app);
        assertTrue(has(lines, "Vitest", "5.1.0"), lines.toString());
        assertFalse(Files.exists(app.resolve(".micronaut")));
    }

    @Test
    void theCompilerIsTheVersionOfItsPackageOrTheFileWhereThePackageSaysNone() throws IOException {
        assumeTrue(System.getenv("MICRONAUT_TYPESCRIPT_TSC") == null, "the environment names the compiler");
        Path app = Files.createDirectories(directory.resolve("app"));
        Files.writeString(app.resolve("package.json"), "{ \"name\": \"app\", \"version\": \"1.0.0\", \"micronaut\": { \"platform\": \"5.2.6\" } }");
        assertTrue(has(InfoCommand.project(app), "TypeScript compiler", "not installed: run `npm install`"), InfoCommand.project(app).toString());

        String platform = Project.platformOf(System.getProperty("os.name", ""));
        Path installed = app.resolve("node_modules/@typescript/typescript-" + platform + "-" + Project.cpuOf(System.getProperty("os.arch", "")));
        Path tsc = installed.resolve("lib").resolve(platform.equals("win32") ? "tsc.exe" : "tsc");
        Files.createDirectories(tsc.getParent());
        Files.writeString(tsc, "");
        // a package that says no version of itself, or that names a path rather than a package, is the file
        for (String description : List.of("[]", "{ \"name\": \"../evil\", \"version\": \"7.1.0\" }", "{ \"version\": \" \" }", "{ \"version\": ")) {
            Files.writeString(installed.resolve("package.json"), description);
            assertTrue(has(InfoCommand.project(app), "TypeScript compiler", tsc.toString()), description);
        }
        Files.writeString(installed.resolve("package.json"), "{ \"name\": \"@typescript/typescript\", \"version\": \"7.1.0\" }");
        assertTrue(has(InfoCommand.project(app), "TypeScript compiler", "7.1.0"), InfoCommand.project(app).toString());
    }

    @Test
    void aProbeThatFailsIsSaidAsItFailed() {
        IOException io = new IOException("unreadable");
        assertSame(io, InfoCommand.unwrapped(new ExecutionException(io)));
        IllegalStateException state = new IllegalStateException("broken");
        assertSame(state, assertThrows(IllegalStateException.class, () -> InfoCommand.unwrapped(new ExecutionException(state))));
        Error error = new AssertionError("other");
        IOException wrapped = InfoCommand.unwrapped(new ExecutionException(error));
        assertEquals("Failed to collect environment info", wrapped.getMessage());
        assertSame(error, wrapped.getCause());
    }

    private static boolean has(List<String> lines, String label, String value) {
        return lines.stream().anyMatch(line -> line.strip().startsWith(label + " ") && line.endsWith(" " + value));
    }
}
