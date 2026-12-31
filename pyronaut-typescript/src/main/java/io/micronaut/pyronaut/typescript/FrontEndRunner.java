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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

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
        if (!writesClient(project, libraries) || !FrontEnd.clientStale(project, libraries)) {
            return new Result(0, false);
        }
        int status = TypeScriptCompiler.compile(project, libraries, jvm, "main", project.sources(),
            DependencySync.classpath(project, libraries, "runtime"), true);
        return new Result(status, status == 0);
    }

    /**
     * @param project   the project
     * @param libraries its libraries
     * @return whether the build writes the client the pages import, from the routes: where it has the module that does
     * @throws IOException if the class path of the build cannot be read
     */
    static boolean writesClient(Project project, Libraries libraries) throws IOException {
        return DependencySync.classpath(project, libraries, "build").stream()
            .anyMatch(entry -> entry.getFileName().toString().startsWith("micronaut-http-browser-client"));
    }

    // The pages checked by the compiler of the project, where the front end has a configuration of it
    private static int checked(Project project, JvmCommand jvm, Path web) throws IOException, InterruptedException {
        if (!Files.isRegularFile(web.resolve("tsconfig.json"))) {
            return 0;
        }
        int status = jvm.execute(project, FrontEnd.check(project.tsc(), web, false));
        if (status != 0) {
            System.err.println("[micronaut] The front end does not compile");
        }
        return status;
    }

    // The bundle of the server and that of the browser, each of the entry of its name. A bundle whose entry was
    // taken away is no part of the application any more, and neither is what a bundle wrote beside it before and
    // does not now, as the stylesheet of CSS its entry no longer imports. Each is written apart first, into a
    // directory of this run's own that another command bundling at the same time does not touch: what was written
    // before stays where a bundle fails.
    private static int bundled(Project project, JvmCommand jvm, Path web, boolean development, boolean lenient)
        throws IOException, InterruptedException {
        int failed = 0;
        for (boolean server : List.of(true, false)) {
            String name = server ? "server" : "client";
            Path entry = FrontEnd.entry(web, name);
            // development mode and the tests write bundles of their own, which a build never packages
            Path bundles = project.webOutput(development);
            Path output = bundles.resolve(server ? FrontEnd.SERVER_BUNDLE : FrontEnd.BROWSER_BUNDLE);
            Path record = project.state().resolve(development ? "web-dev-outputs" : "web-outputs").resolve(name + ".txt");
            int status = 0;
            if (entry == null) {
                FrontEnd.replaceOutputs(bundles, output, null, record);
            } else {
                Path staged = Files.createTempDirectory(Files.createDirectories(project.state().resolve("web-staging")), name + "-");
                try {
                    status = jvm.execute(project, FrontEnd.bundle(project.esbuild(), entry, staged.resolve(output.getFileName()), server, development, false));
                    if (status == 0) {
                        FrontEnd.replaceOutputs(bundles, output, staged, record);
                    }
                } finally {
                    JvmCommand.deleteRecursively(staged);
                }
            }
            if (status != 0 && !lenient) {
                return status;
            }
            failed = failed == 0 ? status : failed;
        }
        return failed;
    }

    // esbuild for each bundle of the front end, which writes it again when a file of it changes, until the command
    // ends; and the compiler of the project, which checks the pages again as they change, where the front end has a
    // configuration of it: esbuild bundles a page whatever its types say
    static List<ManagedProcess> watchBundlers(Project project, JvmCommand jvm) throws IOException {
        List<ManagedProcess> bundlers = new ArrayList<>();
        Path web = project.web();
        if (web == null || !Files.isDirectory(web)) {
            return bundlers;
        }
        try {
            if (Files.isRegularFile(web.resolve("tsconfig.json"))) {
                ManagedProcess checker = ManagedProcess.start(
                    jvm.process(project, FrontEnd.check(project.tsc(), web, true)).inheritIO().redirectInput(ProcessBuilder.Redirect.PIPE),
                    "micronaut-front-end-check");
                bundlers.add(checker);
                checker.process().getOutputStream().close();
            }
            for (boolean server : List.of(true, false)) {
                Path entry = FrontEnd.entry(web, server ? "server" : "client");
                if (entry != null) {
                    // into the bundles of development mode, which a build never packages
                    Path output = project.webOutput(true).resolve(server ? FrontEnd.SERVER_BUNDLE : FrontEnd.BROWSER_BUNDLE);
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
            bundler.stop();
        }
    }

    // The tests of the pages of the front end, where it has any, on Node.js with the Vitest of the project: once, or
    // under --watch until the command ends. A selection that has none of them fails, as a test that was taken away
    // and is still asked for.
    static PageTests pageTests(Project project, Libraries libraries, CliOptions options, JvmCommand jvm,
                               TestResourcesManager testResources, boolean mainCompiled, List<String> files, boolean ownsInput)
        throws IOException, InterruptedException {
        Path web = project.web();
        if (web == null || !Files.isDirectory(web)) {
            return PageTests.done(0);
        }
        List<Path> selected = FrontEnd.selected(web, FrontEnd.tests(web), files);
        if (selected.isEmpty()) {
            if (files.isEmpty()) {
                return PageTests.done(0);
            }
            Path directory = project.directory().toAbsolutePath().normalize();
            List<String> asked = files.stream().map(file -> {
                Path path = Path.of(file).toAbsolutePath().normalize();
                return (path.startsWith(directory) ? directory.relativize(path) : path).toString();
            }).toList();
            System.err.println("[micronaut] No test of the pages is among " + String.join(", ", asked));
            return PageTests.done(1);
        }
        long started = System.nanoTime();
        ManagedProcess application = null;
        String applicationUrl = null;
        if (FrontEnd.needsApplication(web, selected, List.of())) {
            StartedApplication launched = pageApplication(project, libraries, options, jvm, testResources, mainCompiled);
            if (launched == null) {
                return PageTests.done(1);
            }
            application = launched.process();
            applicationUrl = launched.url();
            jvm.timed("application for the tests of the pages", started);
        }
        try {
            List<String> command = FrontEnd.runTests(project.nodeModules(), web, options.testName(), files, options.watch());
            if (System.getenv("MICRONAUT_TRACE") != null) {
                System.err.println("[micronaut] " + String.join(" ", command));
            }
            ProcessBuilder tests = jvm.process(project, command).inheritIO();
            if (!ownsInput) {
                // the launcher reads what is typed: Vitest, beside it, is told of no terminal and has no shortcuts
                tests.redirectInput(ProcessBuilder.Redirect.PIPE);
            }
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
            if (!ownsInput) {
                process.process().getOutputStream().close();
            }
            PageTests run = PageTests.running(process, application, () -> jvm.timed("tests of the pages", started));
            application = null;
            return run;
        } finally {
            if (application != null) {
                application.stop();
            }
        }
    }

    // The application as a test of a page calls it, started in its test environment on a port it chooses; its URL
    // is what it reports once it listens. Null where it does not compile or does not start.
    private static StartedApplication pageApplication(Project project, Libraries libraries, CliOptions options, JvmCommand jvm,
                                                      TestResourcesManager testResources, boolean mainCompiled)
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
        // with the bundles the tests wrote of the pages
        classpath.addAll(BuildCommand.applicationRoots(project, true));
        classpath.addAll(DependencySync.classpath(project, libraries, "test"));
        classpath.addAll(DependencySync.inspector(project, options, classpath));
        List<String> command = jvm.java(project, classpath);
        // what the application runs with elsewhere: the options the project names, MICRONAUT_JVM_OPTIONS and the
        // inspector that was asked for
        command.addAll(JvmCommand.applicationOptions(project, options));
        command.addAll(testResources.properties(project, libraries, jvm));
        command.add("-Dmicronaut.environments=test");
        Path launch = pageApplicationDirectory(project.state().resolve("test"));
        Path log = launch.resolve("application.log");
        Path address = launch.resolve("application.address");
        command.addAll(ApplicationStart.reportingAddress(address));
        command.add(Project.MAIN_CLASS);
        if (System.getenv("MICRONAUT_TRACE") != null) {
            System.err.println("[micronaut] " + TestResourcesSession.redactSensitiveArgs(command));
        }
        ProcessBuilder builder = jvm.process(project, command).redirectErrorStream(true).redirectOutput(log.toFile());
        JvmCommand.applyDotEnv(builder.environment(), project.directory());
        System.err.println("[micronaut] Starting the application for the tests of the pages, which logs to " + project.directory().relativize(log));
        ManagedProcess managed = ManagedProcess.start(builder, "micronaut-page-application");
        ApplicationStart.Outcome started = ApplicationStart.await(managed.process(), address, log, Duration.ofSeconds(120));
        if (started.hasStarted()) {
            return new StartedApplication(managed, started.url());
        }
        managed.stop();
        System.err.println("[micronaut] The application did not start for the tests of the pages: " + started.failure()
            + ". What it logged, in " + project.directory().relativize(log) + ", ends:");
        ApplicationStart.tail(log, 30).forEach(System.err::println);
        return null;
    }

    /**
     * A directory of this command's own for the address the application for the tests of the pages writes, and what
     * it logs, which another run of the tests at the same time neither reads nor writes. It stays after the command,
     * for what was logged, until a later run finds the command that made it ended.
     *
     * @param tests the directory of the state of the tests
     * @return the directory, made empty
     * @throws IOException if it cannot be made, or one of an ended command cannot be removed
     */
    static Path pageApplicationDirectory(Path tests) throws IOException {
        Files.createDirectories(tests);
        String prefix = "pages-application-";
        try (Stream<Path> found = Files.list(tests)) {
            for (Path other : found.filter(path -> path.getFileName().toString().startsWith(prefix)).toList()) {
                String pid = other.getFileName().toString().substring(prefix.length());
                boolean running = !pid.isEmpty() && pid.chars().allMatch(Character::isDigit)
                    && ProcessHandle.of(Long.parseLong(pid)).map(ProcessHandle::isAlive).orElse(false);
                if (!running) {
                    // another command that starts at the same time may remove it too
                    deleteRacing(other);
                }
            }
        }
        Path own = tests.resolve(prefix + ProcessHandle.current().pid());
        deleteRacing(own);
        return Files.createDirectories(own);
    }

    // Removes a directory that another command may be removing at the same time: what it removed first is gone
    // already, and is no failure
    private static void deleteRacing(Path directory) throws IOException {
        List<Path> files;
        try (Stream<Path> walked = Files.walk(directory)) {
            files = walked.sorted(Comparator.reverseOrder()).toList();
        } catch (NoSuchFileException _) {
            return;
        } catch (UncheckedIOException e) {
            if (e.getCause() instanceof NoSuchFileException) {
                // a directory below it was removed as it was walked: what is left is walked again
                deleteRacing(directory);
                return;
            }
            throw e.getCause();
        }
        for (Path file : files) {
            Files.deleteIfExists(file);
        }
    }

    /**
     * The application the tests of the pages call, and the URL they call it at.
     *
     * @param process the process it runs in
     * @param url     the URL it reported once it listened
     */
    private record StartedApplication(ManagedProcess process, String url) {
    }

    /**
     * Result of preparing front-end bundles.
     *
     * @param status       process exit status (0 on success)
     * @param mainCompiled whether main server sources are compiled
     */
    record Result(int status, boolean mainCompiled) {
    }

    /**
     * The tests of the pages as they run on Node.js, with the application they call where they call it; or the
     * status of tests that did not start, or that there were none of.
     */
    static final class PageTests {
        private final int status;
        private final ManagedProcess tests;
        private final ManagedProcess application;
        private final Runnable ended;
        private boolean stopped;

        private PageTests(int status, ManagedProcess tests, ManagedProcess application, Runnable ended) {
            this.status = status;
            this.tests = tests;
            this.application = application;
            this.ended = ended;
        }

        static PageTests done(int status) {
            return new PageTests(status, null, null, () -> { });
        }

        static PageTests running(ManagedProcess tests, ManagedProcess application, Runnable ended) {
            return new PageTests(0, tests, application, ended);
        }

        /**
         * @return whether nothing runs, and the status says why
         */
        boolean failedToStart() {
            return tests == null && status != 0;
        }

        /**
         * @return whether the tests run, and were not stopped
         */
        boolean runs() {
            return tests != null && !stopped && tests.process().isAlive();
        }

        /**
         * @return whether there was a test to run
         */
        boolean started() {
            return tests != null;
        }

        /**
         * @return whether the application was started for them
         */
        boolean hasApplication() {
            return application != null;
        }

        /**
         * @return the status of the tests where they ended by themselves, which under --watch they do only where
         *     Vitest fails; null while they run, and where they were stopped or never ran
         */
        Integer endedByItself() {
            return tests == null || stopped || tests.process().isAlive() ? null : tests.exitValue();
        }

        /**
         * @return the status of the tests once they ended, or that of the tests that did not start
         * @throws InterruptedException if the thread is interrupted while it waits
         */
        int waitFor() throws InterruptedException {
            if (tests == null) {
                return status;
            }
            try {
                return tests.waitFor();
            } finally {
                stop();
            }
        }

        /**
         * Ends the tests where they still run, and the application they call.
         */
        void stop() {
            if (tests == null || stopped) {
                return;
            }
            stopped = true;
            try {
                tests.stop();
            } finally {
                if (application != null) {
                    application.stop();
                }
                ended.run();
            }
        }
    }
}
