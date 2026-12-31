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
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the command writes beside a jar, and what it is told of a build, a debugger and the tests to run.
 */
class PackagingTest {

    @Test
    void theDockerfileRunsTheJarOnTheImageTheProjectNames() {
        assertEquals("""
            # Written by micronaut build. The application is the jar beside this file: what it runs with is in it.
            FROM container-registry.oracle.com/graalvm/jdk:25
            WORKDIR /app
            COPY --chown=65532:65532 shop-1.0.0.jar /app/application.jar
            EXPOSE 8080
            USER 65532
            ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow", "-Xmx384m", "-Dgreeting=say \\"hi\\"", "-jar", "/app/application.jar"]
            """, Packaging.dockerfile(TypeScriptProject.BASE_IMAGE, "shop-1.0.0.jar", List.of("-Xmx384m", "-Dgreeting=say \"hi\"")));
        assertEquals("shop:1.0.0", Packaging.imageName("@acme/Shop", "1.0.0"));
        assertEquals("order-lines:0.1.0-SNAPSHOT", Packaging.imageName("order lines", "0.1.0-SNAPSHOT"));
        assertEquals("my-app:1.0", Packaging.imageName("---my..app---", "..1.0"));
        assertThrows(IllegalArgumentException.class, () -> Packaging.dockerfile("jdk\nRUN evil", "app.jar", List.of()));
    }

    @Test
    void anExecutableIsBuiltFromTheClassPathOfTheApplication() {
        List<String> command = Packaging.nativeImage(Path.of("/graalvm/bin/native-image"), List.of(Path.of("/app/classes"), Path.of("/repository/netty.jar")), "app.Main",
            Path.of("/app/dist/shop"), List.of("-Ob"));
        assertEquals(List.of("/graalvm/bin/native-image", "--enable-native-access=ALL-UNNAMED", "-Ob", "-cp",
            "/app/classes" + File.pathSeparator + "/repository/netty.jar", "-o", "/app/dist/shop", "app.Main"), command);
    }

    @Test
    void aDebuggerOfVsCodeAttachesAtThePortOfTheInspector() {
        Object launch = Json.parse(Packaging.launchConfiguration(9230));
        assertTrue(launch.toString().contains("port=9230"), launch.toString());
        assertTrue(launch.toString().contains("request=attach"), launch.toString());
        assertTrue(Packaging.logback().contains("%kvp"));
    }

    @Test
    void aBuildADebuggerAndTheTestsToRunAreOptionsOfTheCommand() {
        MicronautMain.Options build = MicronautMain.Options.parse(new String[] {"build", "--format", "docker-jvm"});
        assertEquals("docker-jvm", build.format());
        assertNull(build.inspect());
        assertEquals("--format is one of fat-jar, library, docker-jvm, native, and not zip",
            assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"build", "--format", "zip"})).getMessage());

        MicronautMain.Options dev = MicronautMain.Options.parse(new String[] {"dev", "--inspect"});
        assertEquals(9229, dev.inspect());
        assertFalse(dev.inspectSuspend());
        MicronautMain.Options waiting = MicronautMain.Options.parse(new String[] {"run", "--inspect-brk=9230", "--", "--inspect"});
        assertEquals(9230, waiting.inspect());
        assertTrue(waiting.inspectSuspend());
        // what follows -- is the application's
        assertEquals(List.of("--inspect"), waiting.applicationArguments());
        for (int port : new int[] {-1, 0, 65536}) {
            assertEquals("--inspect port must be between 1 and 65535: " + port,
                assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"dev", "--inspect=" + port})).getMessage());
        }
        assertEquals(1, MicronautMain.Options.parse(new String[] {"dev", "--inspect=1"}).inspect());
        assertEquals(65535, MicronautMain.Options.parse(new String[] {"dev", "--inspect-brk=65535"}).inspect());
        assertEquals("--inspect takes a port: --inspect=soon",
            assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"dev", "--inspect=soon"})).getMessage());

        MicronautMain.Options test = MicronautMain.Options.parse(new String[] {"test", "test/shop", "orders", "--name", "is a bean", "--watch"});
        assertEquals(List.of("test/shop", "orders"), test.selected());
        assertEquals("is a bean", test.testName());
        assertTrue(test.watch());
        // a word after another command is no test to run
        assertEquals("Unknown argument: orders", assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"build", "orders"})).getMessage());
        assertEquals("--name selects tests, for the test command",
            assertThrows(IllegalArgumentException.class, () -> MicronautMain.Options.parse(new String[] {"build", "--name", "x"})).getMessage());
    }

    @Test
    void aTestFileADirectoryAndAPatternSelectTheClassesOfTheTestFiles(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            { "name": "shop", "micronaut": { "core": "5.3.0", "platform": "5.2.4" } }
            """);
        Project project = Project.load(directory);
        Files.createDirectories(project.tests().resolve("shop/orderLines"));
        Files.writeString(project.tests().resolve("shop/orderLines/order-lines.controller.test.ts"), "");
        Files.writeString(project.tests().resolve("smoke.test.ts"), "");

        assertEquals("shop.orderLines.order_lines_controller_test", TestSources.testClass(project.tests(), project.tests().resolve("shop/orderLines/order-lines.controller.test.ts")));
        assertEquals("smoke_test", TestSources.testClass(project.tests(), project.tests().resolve("smoke.test.ts")));
        // a file whose name starts with a digit, as Core names its class: the digit is replaced, not kept
        assertEquals("shop._23_test", TestSources.testClass(project.tests(), project.tests().resolve("shop/123.test.ts")));
        assertEquals("shop._orders_test", TestSources.testClass(project.tests(), project.tests().resolve("shop/-orders.test.ts")));
        assertEquals(List.of("shop.orderLines.order_lines_controller_test", "smoke_test", "shop.*", "shop.orderLines.*", "*", "*orders*", "*Test", "shop.other_test"),
            MicronautMain.testPatterns(project, List.of("test/shop/orderLines/order-lines.controller.test.ts", "smoke.test.ts", "test/shop", "shop/orderLines", "test", "orders", "*Test",
                "shop.other_test")));
        // a pattern is not looked for among the files, where on Windows it is no path: a directory of the name is not it
        if (java.io.File.separatorChar == '/') {
            Files.createDirectories(project.tests().resolve("*Test"));
        }
        assertEquals(List.of("*Test", "order?Test", "*a\u0000b*"), MicronautMain.testPatterns(project, List.of("*Test", "order?Test", "a\u0000b")));
        // a file that is not there is a pattern, which runs nothing and says so
        assertEquals(List.of("test/gone.test.ts"), MicronautMain.testPatterns(project, List.of("test/gone.test.ts")));
    }

    @Test
    void theProgramThatBuildsAnImageIsTheOneNamedOrTheFirstOnThePath(@TempDir Path directory) throws IOException {
        assertEquals("nerdctl", Packaging.containerTool("  nerdctl ", "/usr/bin", false));
        assertNull(Packaging.containerTool(null, null, false));
        assertNull(Packaging.containerTool(" ", directory.toString(), false));

        Path first = Files.createDirectories(directory.resolve("first"));
        Path second = Files.createDirectories(directory.resolve("second dir"));
        Path podman = Files.writeString(first.resolve("podman"), "");
        Path docker = Files.writeString(second.resolve("docker"), "");
        String path = String.join(File.pathSeparator, "", "  ", first.toString(), "\"" + second + "\"");
        if (File.separatorChar == '/') {
            // a file that cannot be executed is no program, but where Windows finds one by its extension
            assertNull(Packaging.containerTool(null, path, false));
            assertTrue(podman.toFile().setExecutable(true) && docker.toFile().setExecutable(true));
        }
        // docker before podman, wherever on the path each is
        assertEquals(docker.toString(), Packaging.containerTool(null, path, false));
        Files.delete(docker);
        assertEquals(podman.toString(), Packaging.containerTool(null, path, false));

        Path windows = Files.writeString(second.resolve("podman.cmd"), "");
        assertEquals(windows.toString(), Packaging.containerTool(null, second.toString(), true));
    }

    @Test
    void aNameOrAVersionTooLongForAnImageIsCut() {
        String name = "a".repeat(127) + "-" + "b".repeat(10);
        assertEquals("a".repeat(127) + ":" + "1".repeat(128), Packaging.imageName(name, "1".repeat(200)));
        assertEquals("app:latest", Packaging.imageName("@acme/---", "..."));
    }

    @Test
    void aDockerfileIsWrittenForAJarBesideItAndNothingElse() {
        assertEquals("Invalid Dockerfile jar filename: ../app.jar",
            assertThrows(IllegalArgumentException.class, () -> Packaging.dockerfile(TypeScriptProject.BASE_IMAGE, "../app.jar", List.of())).getMessage());
        assertEquals("Dockerfile jar must not be blank",
            assertThrows(IllegalArgumentException.class, () -> Packaging.dockerfile(TypeScriptProject.BASE_IMAGE, " ", List.of())).getMessage());
        assertEquals("Dockerfile jvmOption contains invalid control character",
            assertThrows(IllegalArgumentException.class, () -> Packaging.dockerfile(TypeScriptProject.BASE_IMAGE, "app.jar", List.of("-Da=\u007f"))).getMessage());
    }

    @Test
    void theArgumentsOfAnExecutableAreWrittenToAFileThatNativeImageReads(@TempDir Path directory) throws IOException {
        Path argsFile = directory.resolve("native/args.txt");
        Path nativeImage = Path.of("/graalvm/bin/native-image");
        Path classes = Path.of("/app/my classes");
        Path executable = Path.of("/app/shop");
        List<String> command = Packaging.nativeImage(nativeImage, List.of(classes), "app.Main", executable,
            List.of("", "-H:Name=it's", "-Dpath=C:\\x", "#hash", "-Dplain"), argsFile);
        assertEquals(List.of(nativeImage.toString(), "@" + argsFile.toAbsolutePath().normalize()), command);
        List<String> lines = Files.readAllLines(argsFile);
        assertEquals(Packaging.JVM_FLAGS.get(0), lines.get(0));
        assertEquals(List.of("\"\"", "\"-H:Name=it's\"", "\"-Dpath=C:\\\\x\"", "\"#hash\"", "-Dplain", "-cp"), lines.subList(1, 7));
        // what native-image reads back is the path as it was, the backslashes of one on Windows among it
        assertEquals(classes.toString(), argument(lines.get(7)));
        assertEquals(List.of("-o", executable.toString(), "app.Main"), List.of(lines.get(8), argument(lines.get(9)), lines.get(10)));
        assertEquals("C:\\x\"y", argument("\"C:\\\\x\\\"y\""));
    }

    @Test
    void theOptionsAProjectNamesForItsExecutableAreAmongItsArguments(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("package.json"), """
            {
              "name": "shop",
              "micronaut": {
                "platform": "5.2.4",
                "build": { "nativeImageArgs": ["--initialize-at-run-time=app.Clock", "-Dgreeting=good day"] }
              }
            }
            """);
        Project project = Project.load(directory);
        assertEquals(List.of("--initialize-at-run-time=app.Clock", "-Dgreeting=good day"), BuildCommand.namedImageOptions(project, null));
        // those of the environment are for one build, and native-image goes by the last of two that say otherwise
        List<String> options = BuildCommand.namedImageOptions(project, " -Ob  -Dgreeting=hello ");
        assertEquals(List.of("--initialize-at-run-time=app.Clock", "-Dgreeting=good day", "-Ob", "-Dgreeting=hello"), options);

        Path argsFile = directory.resolve("args.txt");
        Packaging.nativeImage(Path.of("/graalvm/bin/native-image"), List.of(Path.of("/app/classes")), "app.Main", Path.of("/app/shop"), options, argsFile);
        assertEquals(options, Files.readAllLines(argsFile).subList(1, 5).stream().map(PackagingTest::argument).toList());
    }

    // An argument as native-image reads it from a line of its argument file: a quoted one without its quotes and
    // with what is escaped in it unescaped
    private static String argument(String line) {
        if (line.length() < 2 || !line.startsWith("\"") || !line.endsWith("\"")) {
            return line;
        }
        StringBuilder argument = new StringBuilder();
        String quoted = line.substring(1, line.length() - 1);
        for (int i = 0; i < quoted.length(); i++) {
            char c = quoted.charAt(i);
            argument.append(c == '\\' && i + 1 < quoted.length() ? quoted.charAt(++i) : c);
        }
        return argument.toString();
    }
}
