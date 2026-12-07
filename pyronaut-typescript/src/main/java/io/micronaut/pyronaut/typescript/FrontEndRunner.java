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

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Type-checks, bundles, watches, and tests front-end pages configured under {@code "web"}.
 */
final class FrontEndRunner {

    private FrontEndRunner() {
    }

    static Result prepare(Project project, Libraries libraries, JvmCommand jvm, boolean compiled, boolean development, boolean lenient)
        throws IOException, InterruptedException {
        Path web = project.web();
        if (web == null) {
            return new Result(0, compiled);
        }
        if (!Files.isDirectory(web)) {
            throw new IllegalArgumentException("The front end of the project, " + project.directory().relativize(web) + ", is not there");
        }
        long started = System.nanoTime();
        // each step goes on from one that failed in development mode, and the first that failed ends the others
        Result client = compiled ? new Result(0, true) : clientCompiled(project, libraries, jvm);
        int status = client.status();
        if (status == 0 || lenient) {
            status = checked(project, jvm, web);
        }
        if (status == 0 || lenient) {
            status = bundled(project, jvm, web, development, lenient);
        }
        if (status != 0 && !lenient) {
            return new Result(status, client.mainCompiled());
        }
        jvm.timed("front end", started);
        return new Result(0, client.mainCompiled());
    }

    // The sources compiled where the client of the front end, which the build writes from them, is older than one of
    // them or than one of the libraries the project works on
    private static Result clientCompiled(Project project, Libraries libraries, JvmCommand jvm) throws IOException, InterruptedException {
        boolean writesClient = DependencySync.classpath(project, libraries, "build").stream()
            .anyMatch(entry -> entry.getFileName().toString().startsWith("micronaut-http-browser-client"));
        if (!writesClient || !FrontEnd.clientStale(project, libraries)) {
            return new Result(0, false);
        }
        int status = TypeScriptCompiler.compile(project, libraries, jvm, "main", project.sources(),
            DependencySync.classpath(project, libraries, "runtime"), true);
        return new Result(status, status == 0);
    }

    // The pages checked by the compiler of the project, where the front end has a configuration of it
    private static int checked(Project project, JvmCommand jvm, Path web) throws IOException, InterruptedException {
        if (!Files.isRegularFile(web.resolve("tsconfig.json"))) {
            return 0;
        }
        int status = jvm.execute(project, List.of(project.tsc().toString(), "-p", web.toString()));
        if (status != 0) {
            System.err.println("[micronaut] The front end does not compile");
        }
        return status;
    }

    // The bundle of the server and that of the browser, each of the entry of its name. A bundle whose entry was
    // taken away is no part of the application any more.
    private static int bundled(Project project, JvmCommand jvm, Path web, boolean development, boolean lenient)
        throws IOException, InterruptedException {
        int failed = 0;
        for (boolean server : List.of(true, false)) {
            Path entry = FrontEnd.entry(web, server ? "server" : "client");
            Path output = project.webOutput().resolve(server ? FrontEnd.SERVER_BUNDLE : FrontEnd.BROWSER_BUNDLE);
            int status = 0;
            if (entry == null) {
                Files.deleteIfExists(output);
            } else {
                status = jvm.execute(project, FrontEnd.bundle(project.esbuild(), entry, output, server, development, false));
            }
            if (status != 0 && !lenient) {
                return status;
            }
            failed = failed == 0 ? status : failed;
        }
        return failed;
    }

    static List<ManagedProcess> watchBundlers(Project project, JvmCommand jvm) throws IOException {
        List<ManagedProcess> bundlers = new ArrayList<>();
        Path web = project.web();
        if (web == null || !Files.isDirectory(web)) {
            return bundlers;
        }
        try {
            for (boolean server : List.of(true, false)) {
                Path entry = FrontEnd.entry(web, server ? "server" : "client");
                if (entry != null) {
                    Path output = project.webOutput().resolve(server ? FrontEnd.SERVER_BUNDLE : FrontEnd.BROWSER_BUNDLE);
                    ManagedProcess bundler = ManagedProcess.start(
                        jvm.process(project, FrontEnd.bundle(project.esbuild(), entry, output, server, true, true)).inheritIO(),
                        "micronaut-bundler");
                    bundlers.add(bundler);
                }
            }
            return bundlers;
        } catch (IOException | RuntimeException e) {
            stopBundlers(bundlers);
            throw e;
        }
    }

    static void stopBundlers(List<ManagedProcess> bundlers) {
        for (ManagedProcess bundler : bundlers) {
            try {
                bundler.stop();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static int pageTests(Project project, Libraries libraries, CliOptions options, JvmCommand jvm,
                         TestResourcesManager testResources, boolean mainCompiled, List<String> files)
        throws IOException, InterruptedException {
        Path web = project.web();
        if (web == null || !Files.isDirectory(web)) {
            return 0;
        }
        List<Path> discoveredTests = FrontEnd.tests(web);
        if (discoveredTests.isEmpty()) {
            return 0;
        }
        long started = System.nanoTime();
        ManagedProcess application = null;
        String applicationUrl = null;
        if (FrontEnd.needsApplication(web, discoveredTests, files)) {
            int port;
            try (ServerSocket free = new ServerSocket(0)) {
                port = free.getLocalPort();
            }
            application = pageApplication(project, libraries, options, jvm, testResources, mainCompiled, port);
            if (application == null) {
                return 1;
            }
            applicationUrl = "http://localhost:" + port;
            jvm.timed("application for the tests of the pages", started);
        }
        try {
            List<String> command = FrontEnd.runTests(project.nodeModules(), web, options.testName(), files);
            if (System.getenv("MICRONAUT_TRACE") != null) {
                System.err.println("[micronaut] " + String.join(" ", command));
            }
            ProcessBuilder tests = jvm.process(project, command).inheritIO();
            // as for the application: what the environment has wins over .env, and the URL is the application's
            JvmCommand.applyDotEnv(tests.environment(), project.directory());
            if (applicationUrl != null) {
                tests.environment().put(FrontEnd.APPLICATION_URL, applicationUrl);
            }
            ManagedProcess process;
            try {
                process = ManagedProcess.start(tests, "micronaut-page-tests");
            } catch (IOException e) {
                throw new IllegalStateException("The tests of the pages run on Node.js, and `node` could not be started: " + e.getMessage(), e);
            }
            try {
                return process.waitFor();
            } finally {
                jvm.timed("tests of the pages", started);
            }
        } finally {
            if (application != null) {
                application.stop();
            }
        }
    }

    private static ManagedProcess pageApplication(Project project, Libraries libraries, CliOptions options, JvmCommand jvm,
                                                  TestResourcesManager testResources, boolean mainCompiled, int port)
        throws IOException, InterruptedException {
        int status = mainCompiled ? 0 : TypeScriptCompiler.compile(project, libraries, jvm, "main", project.sources(),
            DependencySync.classpath(project, libraries, "runtime"), true);
        if (status == 0) {
            status = NpmModuleBuilder.build(project, libraries, jvm, "main", project.npmDependencies(), project.npmDependencies());
        }
        if (status != 0) {
            return null;
        }
        List<Path> classpath = new ArrayList<>(project.testResourceRoots());
        classpath.addAll(BuildCommand.applicationRoots(project));
        classpath.addAll(DependencySync.classpath(project, libraries, "test"));
        List<String> command = jvm.java(project, classpath);
        command.addAll(JvmCommand.applicationOptions(project, options));
        command.addAll(testResources.properties(project, libraries, jvm));
        command.add("-Dmicronaut.environments=test");
        command.add("-Dmicronaut.server.port=" + port);
        command.add(Project.MAIN_CLASS);
        Path log = project.state().resolve("test").resolve("pages-application.log");
        Files.createDirectories(log.getParent());
        if (System.getenv("MICRONAUT_TRACE") != null) {
            System.err.println("[micronaut] " + TestResourcesSession.redactSensitiveArgs(command));
        }
        ProcessBuilder builder = jvm.process(project, command).redirectErrorStream(true).redirectOutput(log.toFile());
        JvmCommand.applyDotEnv(builder.environment(), project.directory());
        System.err.println("[micronaut] Starting the application for the tests of the pages, which logs to " + project.directory().relativize(log));
        ManagedProcess managed = ManagedProcess.start(builder, "micronaut-page-application");
        Optional<String> failed = ApplicationStart.await(managed.process(), port, log, Duration.ofSeconds(120));
        if (failed.isEmpty()) {
            return managed;
        }
        managed.stop();
        System.err.println("[micronaut] The application did not start for the tests of the pages: " + failed.get()
            + ". What it logged, in " + project.directory().relativize(log) + ", ends:");
        List<String> lines = Files.readAllLines(log);
        lines.subList(Math.max(0, lines.size() - 30), lines.size()).forEach(System.err::println);
        return null;
    }

    /**
     * Result of preparing front-end bundles.
     *
     * @param status       process exit status (0 on success)
     * @param mainCompiled whether main server sources are compiled
     */
    record Result(int status, boolean mainCompiled) {
    }
}
