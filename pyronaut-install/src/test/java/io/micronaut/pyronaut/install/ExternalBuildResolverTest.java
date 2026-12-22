/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.micronaut.pyronaut.install;

import io.micronaut.pyronaut.config.model.ExternalProjectLayout.ProjectKind;
import io.micronaut.pyronaut.resolve.InstallScope;
import io.micronaut.pyronaut.resolve.MavenClasspathResolver;
import io.micronaut.pyronaut.resolve.ProxyConfigurationLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExternalBuildResolverTest {
    @Test
    void selectsPlatformBuildToolAndPrefersMatchingProjectWrapper(@TempDir Path directory) throws Exception {
        for (ProjectKind kind : List.of(ProjectKind.MAVEN, ProjectKind.GRADLE)) {
            String tool = kind == ProjectKind.MAVEN ? "mvn" : "gradle";
            String windowsSuffix = kind == ProjectKind.MAVEN ? ".cmd" : ".bat";
            for (boolean windows : List.of(false, true)) {
                Path root = Files.createDirectories(directory.resolve(kind + " with spaces " + windows));
                String suffix = windows ? windowsSuffix : "";
                assertEquals(tool + suffix, ExternalBuildResolver.buildToolCommand(root, kind, windows));
                Files.writeString(root.resolve(tool + "w" + (windows ? "" : windowsSuffix)), "wrong platform");
                assertEquals(tool + suffix, ExternalBuildResolver.buildToolCommand(root, kind, windows));
                Path wrapper = Files.writeString(root.resolve(tool + "w" + suffix), "matching wrapper");
                assertEquals(wrapper.toAbsolutePath().toString(), ExternalBuildResolver.buildToolCommand(root, kind, windows));
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void startsWindowsBuildToolWrappersWithSpaces(@TempDir Path directory) throws Exception {
        Path root = Files.createDirectories(directory.resolve("project with spaces"));
        for (ProjectKind kind : List.of(ProjectKind.MAVEN, ProjectKind.GRADLE)) {
            String wrapper = kind == ProjectKind.MAVEN ? "mvnw.cmd" : "gradlew.bat";
            Files.writeString(root.resolve(wrapper), "@echo off\r\nif not \"%~1\"==\"argument with spaces\" exit /b 17\r\nexit /b 0\r\n");
            Process process = new ProcessBuilder(ExternalBuildResolver.buildToolCommand(root, kind, true), "argument with spaces")
                .directory(root.toFile()).inheritIO().start();
            assertEquals(0, process.waitFor());
        }
    }

    @Test
    void externalInstallHashChangesWhenWindowsWrapperChanges(@TempDir Path root) throws Exception {
        for (String name : List.of("mvnw.cmd", "gradlew.bat")) {
            Path wrapper = root.resolve(name);
            Files.writeString(wrapper, "first version");
            String before = ResolutionCache.externalInstallHash(root, root.resolve("repo"));
            Files.writeString(wrapper, "updated version");
            assertNotEquals(before, ResolutionCache.externalInstallHash(root, root.resolve("repo")));
        }
    }

    @Test
    void readsConfiguredMavenResourceDirectories() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-resources");
        var resources = Files.createDirectories(root.resolve("custom/main-resources"));
        Files.writeString(root.resolve("pom.xml"), """
            <project><build><resources><resource><directory>custom/main-resources</directory></resource></resources></build></project>
            """);
        assertEquals(java.util.List.of(resources.toAbsolutePath()), ExternalBuildResolver.mavenResources(root, "main", "src/main/resources"));
    }

    @Test
    void readsConfiguredMavenSourceDirectory() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-sources");
        var sources = Files.createDirectories(root.resolve("custom/main-java"));
        Files.writeString(root.resolve("pom.xml"), "<project><build><sourceDirectory>custom/main-java</sourceDirectory></build></project>");
        assertEquals(java.util.List.of(sources.toAbsolutePath()), ExternalBuildResolver.mavenSources(root, "sourceDirectory", "src/main/java"));
    }

    @Test
    void resolvesProjectBasedirMavenPathsRelativeToProjectRoot() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-basedir");
        var sources = Files.createDirectories(root.resolve("custom/main-java"));
        Files.writeString(root.resolve("pom.xml"), "<project><build><sourceDirectory>${project.basedir}/custom/main-java</sourceDirectory></build></project>");
        assertEquals(java.util.List.of(sources.toAbsolutePath()), ExternalBuildResolver.mavenSources(root, "sourceDirectory", "src/main/java"));
    }

    @Test
    void externalInstallHashChangesWhenBuildDescriptorChanges() throws Exception {
        var root = Files.createTempDirectory("pyronaut-cache");
        Files.writeString(root.resolve("build.gradle"), "plugins { id 'java' }");
        var repository = root.resolve("repo");
        String before = ResolutionCache.externalInstallHash(root, repository);
        Files.writeString(root.resolve("build.gradle"), "plugins { id 'java-library' }");
        org.junit.jupiter.api.Assertions.assertNotEquals(before, ResolutionCache.externalInstallHash(root, repository));
    }

    @Test
    void keepsDifferentGradleArtifactsWithTheSameVersionWhenMergingClasspaths() {
        var version = "4.2.16.Final";
        var handler = java.nio.file.Path.of(
            "/gradle/io.netty/netty-handler/" + version + "/hash/netty-handler-" + version + ".jar");
        var buffer = java.nio.file.Path.of(
            "/gradle/io.netty/netty-buffer/" + version + "/hash/netty-buffer-" + version + ".jar");

        assertEquals(java.util.List.of(handler, buffer), ExternalBuildResolver.mergeClasspath(
            java.util.List.of(handler, buffer), java.util.List.of()));
    }

    @Test
    void doesNotInjectManagedDevelopmentSupportUnlessControlPanelIsEnabled() throws Exception {
        MavenClasspathResolver resolver = new MavenClasspathResolver(
            new ProxyConfigurationLoader(), name -> null);

        assertTrue(resolver.resolveManagedDevelopmentSupport(
            Files.createTempDirectory("pyronaut-managed-development"), true, java.util.List.of()).isEmpty());
    }

    @Test
    void detectsGradleTestResourcesPlugin() throws Exception {
        var root = gradleProject("pyronaut-gradle-test-resources");
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { id(\"io.micronaut.test-resources\") version \"5.0.0\" }");

        assertTrue(ExternalBuildResolver.testResourcesEnabled(root, ProjectKind.GRADLE, null));
    }

    @Test
    void doesNotEnableGradleTestResourcesWhenPluginIsAbsent() throws Exception {
        var root = gradleProject("pyronaut-gradle-no-test-resources");
        Files.writeString(root.resolve("build.gradle"), "plugins { id 'java' }");

        assertFalse(ExternalBuildResolver.testResourcesEnabled(root, ProjectKind.GRADLE, null));
    }

    @Test
    void doesNotEnableGradleTestResourcesForAnUnappliedPluginReference() throws Exception {
        var root = gradleProject("pyronaut-gradle-unapplied-test-resources");
        Files.writeString(root.resolve("build.gradle.kts"), "// id(\"io.micronaut.test-resources\") version \"5.0.0\"");

        assertFalse(ExternalBuildResolver.testResourcesEnabled(root, ProjectKind.GRADLE, null));
    }

    @Test
    void doesNotEnableGradleTestResourcesWhenThePluginIsAppliedFalse() throws Exception {
        var root = gradleProject("pyronaut-gradle-test-resources-apply-false");
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { id(\"io.micronaut.test-resources\") version \"5.0.0\" apply false }");

        assertFalse(ExternalBuildResolver.testResourcesEnabled(root, ProjectKind.GRADLE, null));
    }

    @Test
    void detectsMavenTestResourcesWhenEnabledInTheMavenModel() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-test-resources");
        var pom = root.resolve("pom.xml");
        Files.writeString(pom, "<project><properties><micronaut.test.resources.enabled>true</micronaut.test.resources.enabled></properties></project>");

        assertTrue(ExternalBuildResolver.testResourcesEnabled(root, ProjectKind.MAVEN, pom));
    }

    @Test
    void doesNotEnableMavenTestResourcesWhenDisabledInTheMavenModel() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-no-test-resources");
        var pom = root.resolve("pom.xml");
        Files.writeString(pom, "<project><properties><micronaut.test.resources.enabled>false</micronaut.test.resources.enabled></properties><dependencies><dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-client</artifactId></dependency></dependencies></project>");

        assertFalse(ExternalBuildResolver.testResourcesEnabled(root, ProjectKind.MAVEN, pom));
    }

    @Test
    void preparesCompleteMavenServerClasspathWithoutApplicationRuntime() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-test-resources-classpath");
        var effectivePom = root.resolve("effective-pom.xml");
        Files.writeString(effectivePom, """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>application</artifactId><version>1.0</version>
              <dependencies>
                <dependency><groupId>com.mysql</groupId><artifactId>mysql-connector-j</artifactId><version>9.0.0</version></dependency>
                <dependency><groupId>io.micronaut.data</groupId><artifactId>micronaut-data-jdbc</artifactId><version>4.0.0</version></dependency>
                <dependency><groupId>com.example</groupId><artifactId>application-only</artifactId><version>1.0</version></dependency>
                <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-server</artifactId><version>4.1.0</version></dependency>
                <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-control-panel</artifactId><version>4.1.0</version></dependency>
              </dependencies>
            </project>
            """);

        ExternalBuildResolver.prepareMavenTestResourcesPom(effectivePom);

        String generated = Files.readString(effectivePom);
        assertFalse(generated.contains("application-only"));
        assertTrue(generated.contains("micronaut-http-server"));
        assertTrue(generated.contains("micronaut-test-resources-jdbc-mysql"));
        // 4.1.0 publishes no thin server
        assertTrue(generated.contains("<artifactId>micronaut-test-resources-server</artifactId>"));
        assertFalse(generated.contains("<artifactId>micronaut-test-resources-server-thin</artifactId>"));
        assertTrue(generated.contains("4.1.0"));
        assertTrue(generated.contains("nashorn-core"));
    }

    @Test
    void preparesTheThinServerFromTheVersionThatPublishesIt() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-test-resources-thin-server");
        var effectivePom = root.resolve("effective-pom.xml");
        Files.writeString(effectivePom, """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>application</artifactId><version>1.0</version>
              <dependencies>
                <dependency><groupId>com.mysql</groupId><artifactId>mysql-connector-j</artifactId><version>9.0.0</version></dependency>
                <dependency><groupId>io.micronaut.data</groupId><artifactId>micronaut-data-jdbc</artifactId><version>4.0.0</version></dependency>
                <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-server</artifactId><version>4.3.1</version></dependency>
              </dependencies>
            </project>
            """);

        ExternalBuildResolver.prepareMavenTestResourcesPom(effectivePom);

        String generated = Files.readString(effectivePom);
        assertTrue(generated.contains("micronaut-test-resources-jdbc-mysql"));
        assertTrue(generated.contains("<artifactId>micronaut-test-resources-server-thin</artifactId>"));
        // the fat server bundles a Micronaut core of its own
        assertFalse(generated.contains("<artifactId>micronaut-test-resources-server</artifactId>"));
    }

    @Test
    void theServerOfTheVersionTheProjectNamesIsPreparedBeforeOneDependencyManagementNames() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-test-resources-direct-server");
        var effectivePom = root.resolve("effective-pom.xml");
        Files.writeString(effectivePom, """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>application</artifactId><version>1.0</version>
              <dependencyManagement>
                <dependencies>
                  <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-server</artifactId><version>4.3.1</version></dependency>
                </dependencies>
              </dependencyManagement>
              <dependencies>
                <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-server</artifactId><version>4.1.0</version></dependency>
              </dependencies>
            </project>
            """);

        ExternalBuildResolver.prepareMavenTestResourcesPom(effectivePom);

        String generated = Files.readString(effectivePom);
        String dependencies = generated.substring(generated.indexOf("</dependencyManagement>"));
        assertTrue(dependencies.contains("<artifactId>micronaut-test-resources-server</artifactId>"), generated);
        assertFalse(dependencies.contains("<artifactId>micronaut-test-resources-server-thin</artifactId>"), generated);
        assertFalse(dependencies.contains("4.3.1"), generated);
    }

    @Test
    void aServerAPlatformGivesTheVersionOfIsTheServerOfThatVersion(@TempDir Path directory) throws Exception {
        // a platform at 4.1.0, which publishes no thin server, manages the server the project names without a version
        Path repository = directory.resolve("repository");
        List<String[]> managed = new java.util.ArrayList<>();
        for (String module : InstallScope.testResourcesServerDefaults("4.1.0")) {
            String[] parts = module.split(":");
            String version = "io.micronaut.testresources".equals(parts[0]) ? "4.1.0" : "1.0.0";
            managed.add(new String[] {parts[0], parts[1], version});
            artifact(repository, parts[0], parts[1], version, "jar", "");
        }
        StringBuilder management = new StringBuilder();
        for (String[] module : managed) {
            management.append("<dependency><groupId>").append(module[0]).append("</groupId><artifactId>").append(module[1])
                .append("</artifactId><version>").append(module[2]).append("</version></dependency>");
        }
        artifact(repository, "com.example", "platform", "1.0.0", "pom",
            "<dependencyManagement><dependencies>" + management + "</dependencies></dependencyManagement>");
        Path root = gradleProject("pyronaut-gradle-test-resources-platform");
        Files.writeString(root.resolve("settings.gradle"), "rootProject.name = 'application'\n");
        Files.writeString(root.resolve("build.gradle"), """
            plugins { id 'java' }
            repositories { maven { url = uri('%s') } }
            configurations { testResourcesService { canBeResolved = true; canBeConsumed = false } }
            dependencies {
                testResourcesService platform('com.example:platform:1.0.0')
                testResourcesService 'io.micronaut.testresources:micronaut-test-resources-server'
            }
            """.formatted(repository.toUri()));

        List<Path> classpath = ExternalBuildResolver.resolveClasspath(root, ProjectKind.GRADLE, "testResources", true, null);

        List<String> names = classpath.stream().map(path -> path.getFileName().toString()).toList();
        assertTrue(names.contains("micronaut-test-resources-server-4.1.0.jar"), names.toString());
        assertTrue(names.stream().noneMatch(name -> name.startsWith("micronaut-test-resources-server-thin")), names.toString());
    }

    @Test
    void theServerTheProjectPinsIsPreparedWhicheverOfItAndAClientOfAnotherVersionComesFirst() throws Exception {
        String server = "<dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-server</artifactId><version>4.1.0</version></dependency>";
        String client = "<dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-client</artifactId><version>4.3.1</version></dependency>";
        List<String> generated = new java.util.ArrayList<>();
        for (String dependencies : List.of(client + server, server + client)) {
            var effectivePom = Files.createTempDirectory("pyronaut-maven-test-resources-server-and-client").resolve("effective-pom.xml");
            Files.writeString(effectivePom, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>example</groupId><artifactId>application</artifactId><version>1.0</version>
                  <dependencies>%s</dependencies>
                </project>
                """.formatted(dependencies));

            ExternalBuildResolver.prepareMavenTestResourcesPom(effectivePom);

            String pom = Files.readString(effectivePom);
            String modules = serverDependencies(pom);
            assertTrue(modules.contains("micronaut-test-resources-server:4.1.0"), pom);
            assertFalse(modules.contains("micronaut-test-resources-server-thin"), pom);
            generated.add(modules);
        }
        assertEquals(generated.get(0), generated.get(1));
    }

    // The server modules of a generated POM, in order
    private static String serverDependencies(String pom) {
        var matcher = java.util.regex.Pattern.compile("<artifactId>(micronaut-test-resources-[^<]+)</artifactId>\\s*<version>([^<]+)</version>").matcher(pom);
        List<String> modules = new java.util.ArrayList<>();
        while (matcher.find()) {
            modules.add(matcher.group(1) + ":" + matcher.group(2));
        }
        return modules.stream().sorted().toList().toString();
    }

    @Test
    void aServerAPlatformRaisesToAVersionWithAThinServerIsTheThinServerOfThatVersion(@TempDir Path directory) throws Exception {
        // the project asks for the 4.1.0 server, and a platform at 4.3.1 raises it
        Path repository = directory.resolve("repository");
        StringBuilder management = new StringBuilder();
        for (String module : InstallScope.testResourcesServerDefaults("4.3.1")) {
            String[] parts = module.split(":");
            String version = "io.micronaut.testresources".equals(parts[0]) ? "4.3.1" : "1.0.0";
            management.append("<dependency><groupId>").append(parts[0]).append("</groupId><artifactId>").append(parts[1])
                .append("</artifactId><version>").append(version).append("</version></dependency>");
            artifact(repository, parts[0], parts[1], version, "jar", "");
        }
        management.append("<dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-server</artifactId>")
            .append("<version>4.3.1</version></dependency>");
        artifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "4.3.1", "jar", "");
        artifact(repository, "io.micronaut.testresources", "micronaut-test-resources-server", "4.1.0", "jar", "");
        artifact(repository, "com.example", "platform", "1.0.0", "pom",
            "<dependencyManagement><dependencies>" + management + "</dependencies></dependencyManagement>");
        Path root = gradleProject("pyronaut-gradle-test-resources-platform-raises");
        Files.writeString(root.resolve("settings.gradle"), "rootProject.name = 'application'\n");
        Files.writeString(root.resolve("build.gradle"), """
            plugins { id 'java' }
            repositories { maven { url = uri('%s') } }
            configurations { testResourcesService { canBeResolved = true; canBeConsumed = false } }
            dependencies {
                testResourcesService platform('com.example:platform:1.0.0')
                testResourcesService 'io.micronaut.testresources:micronaut-test-resources-server:4.1.0'
            }
            """.formatted(repository.toUri()));

        List<Path> classpath = ExternalBuildResolver.resolveClasspath(root, ProjectKind.GRADLE, "testResources", true, null);

        List<String> names = classpath.stream().map(path -> path.getFileName().toString()).toList();
        assertTrue(names.contains("micronaut-test-resources-server-thin-4.3.1.jar"), names.toString());
        assertTrue(names.stream().noneMatch(name -> name.startsWith("micronaut-test-resources-server-4")), names.toString());
    }

    // Writes an artifact to a Maven repository: a POM with the given content, and a jar where it is one
    private static void artifact(Path repository, String group, String artifact, String version, String packaging, String content) throws Exception {
        Path directory = Files.createDirectories(repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version));
        Files.writeString(directory.resolve(artifact + "-" + version + ".pom"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version><packaging>%s</packaging>
              %s
            </project>
            """.formatted(group, artifact, version, packaging, content));
        if ("jar".equals(packaging)) {
            try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(directory.resolve(artifact + "-" + version + ".jar")))) {
                jar.putNextEntry(new java.util.zip.ZipEntry("META-INF/"));
            }
        }
    }

    @Test
    void externalInstallHashChangesWhenTheControlPanelIsTurnedOn(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        Path repository = root.resolve("repo");

        // a project installed without the Control Panel resolves again once PYRONAUT_CONTROL_PANEL_ENABLED=true
        assertNotEquals(ResolutionCache.externalInstallHash(root, repository, "v", false),
            ResolutionCache.externalInstallHash(root, repository, "v", true));
        assertEquals(ResolutionCache.externalInstallHash(root, repository, "v", true),
            ResolutionCache.externalInstallHash(root, repository, "v", true));
    }

    @Test
    void externalInstallHashChangesWithTheVersionOfTheInstallCache(@TempDir Path root) throws Exception {
        // a Maven or Gradle project installed by a Pyronaut whose server classpath was another is resolved again
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        Path repository = root.resolve("repo");
        assertNotEquals(ResolutionCache.externalInstallHash(root, repository, "test-resources-server-classpath-v2"),
            ResolutionCache.externalInstallHash(root, repository));
        assertEquals(ResolutionCache.externalInstallHash(root, repository), ResolutionCache.externalInstallHash(root, repository));
    }

    @Test
    void theCommandOfEachScopeNamesWhatItResolves(@TempDir Path root) throws Exception {
        Path output = root.resolve("classpath");
        java.util.Map<String, String> mavenScopes = java.util.Map.of("build", "compile", "test", "test", "runtime", "runtime");
        mavenScopes.forEach((scope, included) -> {
            try {
                List<Path> temporary = new java.util.ArrayList<>();
                List<String> command = ExternalBuildResolver.mavenClasspathCommand(root, scope, false, null, output, temporary);
                assertTrue(command.contains("dependency:build-classpath"), command.toString());
                assertTrue(command.contains("-Dmdep.outputFile=" + output), command.toString());
                assertTrue(command.contains("-DincludeScope=" + included), command.toString());
                assertTrue(temporary.isEmpty());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        java.util.Map<String, String> gradleScopes = java.util.Map.of("build", "compileClasspath", "test", "testRuntimeClasspath",
            "annotationProcessor", "annotationProcessor", "runtime", "runtimeClasspath", "testResources", "testResourcesService");
        for (var scope : gradleScopes.entrySet()) {
            List<Path> temporary = new java.util.ArrayList<>();
            List<String> command = ExternalBuildResolver.gradleClasspathCommand(root, root, scope.getKey(), output, temporary);
            assertEquals(List.of(root.resolve("external-" + scope.getKey() + ".gradle")), temporary);
            assertEquals("__pyronautWriteClasspath", command.getLast());
            String script = Files.readString(temporary.getFirst());
            assertTrue(script.contains("findByName('" + scope.getValue() + "')"), script);
            // only the test-resources server is given the defaults of the server
            assertEquals("testResources".equals(scope.getKey()), script.contains("micronaut-test-resources-server"), script);
        }
    }

    @Test
    void theVersionDependencyManagementNamesComesBeforeThatOfABuildPluginsServer() throws Exception {
        var effectivePom = Files.createTempDirectory("pyronaut-maven-test-resources-plugin-server").resolve("effective-pom.xml");
        Files.writeString(effectivePom, """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>application</artifactId><version>1.0</version>
              <dependencyManagement>
                <dependencies>
                  <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-client</artifactId><version>4.3.1</version></dependency>
                </dependencies>
              </dependencyManagement>
              <build>
                <plugins>
                  <plugin>
                    <groupId>example</groupId><artifactId>example-maven-plugin</artifactId><version>1.0</version>
                    <dependencies>
                      <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-server</artifactId><version>4.1.0</version></dependency>
                    </dependencies>
                  </plugin>
                </plugins>
              </build>
            </project>
            """);

        ExternalBuildResolver.prepareMavenTestResourcesPom(effectivePom);

        String pom = Files.readString(effectivePom);
        String modules = serverDependencies(pom.replaceAll("(?s)<dependencyManagement>.*</dependencyManagement>", "")
            .replaceAll("(?s)<build>.*</build>", ""));
        assertTrue(modules.contains("micronaut-test-resources-server-thin:4.3.1"), pom);
        assertFalse(modules.contains("micronaut-test-resources-server:"), pom);
        assertFalse(modules.contains("4.1.0"), pom);
    }

    @Test
    void theVersionOfAServerOrClientNamedOnlyInDependencyManagementOrAsTheThinServerIsTheOneUsed() throws Exception {
        var root = Files.createTempDirectory("pyronaut-maven-test-resources-managed-server");
        var effectivePom = root.resolve("effective-pom.xml");
        // no direct server or client: the version dependency management names is the one
        Files.writeString(effectivePom, """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>application</artifactId><version>1.0</version>
              <dependencyManagement>
                <dependencies>
                  <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-client</artifactId><version>4.1.0</version></dependency>
                </dependencies>
              </dependencyManagement>
            </project>
            """);
        ExternalBuildResolver.prepareMavenTestResourcesPom(effectivePom);
        String managed = Files.readString(effectivePom);
        String dependencies = managed.substring(managed.indexOf("</dependencyManagement>"));
        assertTrue(dependencies.contains("<artifactId>micronaut-test-resources-server</artifactId>"), managed);
        assertTrue(dependencies.contains("<version>4.1.0</version>"), managed);

        // a direct thin server names the version too
        Files.writeString(effectivePom, """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>example</groupId><artifactId>application</artifactId><version>1.0</version>
              <dependencies>
                <dependency><groupId>io.micronaut.testresources</groupId><artifactId>micronaut-test-resources-server-thin</artifactId><version>4.3.1</version></dependency>
              </dependencies>
            </project>
            """);
        ExternalBuildResolver.prepareMavenTestResourcesPom(effectivePom);
        String thin = Files.readString(effectivePom);
        assertTrue(thin.contains("<artifactId>micronaut-test-resources-server-thin</artifactId>"), thin);
        assertTrue(thin.contains("<version>4.3.1</version>"), thin);
        assertFalse(thin.contains("<artifactId>micronaut-test-resources-server</artifactId>"), thin);
    }

    /**
     * Creates a Gradle project that runs this repository's Gradle wrapper, so the
     * result does not depend on whichever Gradle version is installed on the PATH.
     */
    private static Path gradleProject(String prefix) throws Exception {
        Path repositoryRoot = Path.of("").toAbsolutePath();
        while (repositoryRoot != null && !Files.isRegularFile(repositoryRoot.resolve("gradlew"))) {
            repositoryRoot = repositoryRoot.getParent();
        }
        assertTrue(repositoryRoot != null, "Could not locate the repository Gradle wrapper");
        Path root = Files.createTempDirectory(prefix);
        for (String script : List.of("gradlew", "gradlew.bat")) {
            Files.copy(repositoryRoot.resolve(script), root.resolve(script), StandardCopyOption.COPY_ATTRIBUTES);
        }
        Path wrapper = Files.createDirectories(root.resolve("gradle/wrapper"));
        for (String file : new String[] {"gradle-wrapper.jar", "gradle-wrapper.properties"}) {
            Files.copy(repositoryRoot.resolve("gradle/wrapper").resolve(file), wrapper.resolve(file));
        }
        return root;
    }
}
