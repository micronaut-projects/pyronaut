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

        assertEquals("shop.orderLines.order_lines_controller_test", MicronautMain.testClass(project.tests(), project.tests().resolve("shop/orderLines/order-lines.controller.test.ts")));
        assertEquals("smoke_test", MicronautMain.testClass(project.tests(), project.tests().resolve("smoke.test.ts")));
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
}
