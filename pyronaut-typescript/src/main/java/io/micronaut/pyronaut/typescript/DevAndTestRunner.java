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

import io.micronaut.pyronaut.dev.launch.DevLaunchManifest;
import io.micronaut.pyronaut.dev.launch.RelaunchMarker;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Runs {@code micronaut dev} and {@code micronaut test} sessions via the development launcher, watching {@code package.json},
 * {@code .env}, worked libraries, and front-end bundlers.
 */
final class DevAndTestRunner {

    static final int RESTART = -2;
    static final int RELAUNCH = -3;
    private static final int TEST_LIVERELOAD_PORT = 35730;
    private static final String BUILD = "build";
    private static final String RUNTIME = "runtime";
    private static final String VITEST = "vitest";
    private static final String GUEST_LAUNCHER = "io.micronaut.pyronaut.dev.launch.GuestDevMain";
    private static final String LAUNCH_JAR = "micronaut-pyronaut-dev-launch";
    private static final String COVERAGE_TOOL = "org.graalvm.tools:coverage-tool";
    private static final String COVERAGE = "coverage";
    // the names a test file of the project ends with, whose lines no coverage counts
    private static final String TEST_SUFFIX = ".test.ts";
    private static final String SPEC_SUFFIX = ".spec.ts";
    private static final String LOG_PREFIX = "[micronaut] ";
    private static final String RESTARTING = " changed: resolving the dependencies and starting again";
    private static final Pattern TEST_EXTENSION = Pattern.compile(".*\\.(test|spec)\\.(ts|tsx|mts|cts)$");

    private DevAndTestRunner() {
    }

    static int dev(Project project, Libraries libraries, CliOptions options, JvmCommand jvm, TestResourcesManager testResources, boolean restarted)
        throws IOException, InterruptedException {
        int status = DependencySync.sync(project, libraries, options, jvm, restarted, false);
        if (status == 0) {
            status = NpmModuleBuilder.build(project, libraries, jvm, "main", project.npmDependencies(), project.npmDependencies());
        }
        if (status != 0) {
            return status;
        }
        FrontEndRunner.prepare(project, libraries, jvm, false, true, true);
        Path directory = project.state().resolve("dev");
        Configured configured = configured(project);
        Path manifest = manifest(project, libraries, options, directory, RUNTIME, configured).write("dev.properties", "Written by micronaut dev for the micronaut-dev runtime");
        List<Path> classpath = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("main"))) {
            classpath.add(project.npmModules("main"));
        }
        classpath.addAll(DependencySync.withBuildScope(DependencySync.classpath(project, libraries, "development-runtime"),
            DependencySync.classpath(project, libraries, BUILD)));
        List<ManagedProcess> bundlers = FrontEndRunner.watchBundlers(project, jvm);
        try {
            return develop(project, libraries, options, jvm, directory,
                launcher(project, options, jvm, classpath, testResources.properties(project, libraries, jvm), manifest), null, configured);
        } finally {
            FrontEndRunner.stopBundlers(bundlers);
        }
    }

    static int test(Project project, Libraries libraries, CliOptions options, JvmCommand jvm, TestResourcesManager testResources, boolean restarted)
        throws IOException, InterruptedException {
        int status = DependencySync.sync(project, libraries, options, jvm, restarted, false);
        if (status != 0) {
            return status;
        }
        List<String> needed = project.testPackages();
        Set<String> packages = new LinkedHashSet<>(needed);
        if (NodeModules.resolvePackage(project.directory(), VITEST) != null) {
            packages.add(VITEST);
        }
        status = NpmModuleBuilder.build(project, libraries, jvm, "test", List.copyOf(packages),
            needed.stream().filter(name -> !name.equals(VITEST)).toList());
        if (status != 0) {
            return status;
        }
        FrontEndRunner.Result frontEndResult = FrontEndRunner.prepare(project, libraries, jvm, false, true, false);
        if (frontEndResult.status() != 0) {
            return frontEndResult.status();
        }
        // Of what was asked for, a file or a directory of the front end is a test of a page, which runs on Node.js,
        // and the rest is the application's. Without a selection both run. Once, the tests of the pages run first;
        // under --watch they run beside those of the application, and both until the command ends.
        List<String> selected = new ArrayList<>(options.selected());
        List<String> pages = pagesOf(project, selected);
        boolean pagesOnly = !pages.isEmpty() && selected.isEmpty();
        boolean pagesRun = options.selected().isEmpty() || !pages.isEmpty();
        FrontEndRunner.PageTests pageRun = pagesRun
            ? FrontEndRunner.pageTests(project, libraries, options, jvm, testResources, frontEndResult.mainCompiled(), pages, pagesOnly)
            : FrontEndRunner.PageTests.done(0);
        int pageTests = 0;
        BooleanStep startAgain = () -> pagesStartAgain(pageRun, project.web(), pages);
        if (pagesOnly && options.watch()) {
            return watchedPages(pageRun, startAgain);
        }
        if (pagesOnly || !options.watch() || pageRun.failedToStart()) {
            pageTests = pageRun.waitFor();
            if (pagesOnly || options.watch()) {
                return pageTests;
            }
        }
        try {
            int ended = applicationTests(project, libraries, options, jvm, testResources, selected, needed,
                tests -> whilePagesTested(pageRun, pagesRun ? startAgain : () -> false, tests));
            return withPageTests(ended, pageTests, pageRun);
        } finally {
            pageRun.stop();
        }
    }

    // The tests of the application, in the launcher's test mode. Under --watch the tests of the pages run beside
    // them, and are watched with what is watched of the application's: where Vitest ends with a failure of its own, as
    // a configuration it cannot load, the launcher is ended and the command fails with it.
    private static int applicationTests(Project project, Libraries libraries, CliOptions options, JvmCommand jvm, TestResourcesManager testResources,
                                        List<String> selected, List<String> needed, UnaryOperator<Step> withPages)
        throws IOException, InterruptedException {
        Path directory = project.state().resolve("test");
        List<Path> testClasspath = DependencySync.withBuildScope(DependencySync.classpath(project, libraries, "test"),
            DependencySync.classpath(project, libraries, BUILD));
        Configured configured = configured(project);
        Path manifest = testManifest(project, libraries, options, configured, selected, testClasspath);
        List<Path> classpath = new ArrayList<>();
        if (Files.isDirectory(project.npmModules("test"))) {
            classpath.add(project.npmModules("test"));
        }
        classpath.addAll(testClasspath);
        if (options.coverage()) {
            classpath.addAll(DependencySync.graalTool(project, options, classpath, COVERAGE, COVERAGE_TOOL, "micronaut test --coverage", "the coverage tool"));
        }
        Path sources = directory.resolve("test-sources.properties");
        TestSources.write(sources, project);
        List<String> properties = testProperties(project, options, sources);
        properties.addAll(testResources.properties(project, libraries, jvm));
        Step watching = options.watch() ? withPages.apply(testsWatcher(project, sources, needed)) : null;
        return withCoverage(project, options, properties,
            () -> develop(project, libraries, options, jvm, directory, launcher(project, options, jvm, classpath, properties, manifest), watching, configured));
    }

    /**
     * The status of the command once the tests of the application ended. Where they passed, the tests of the pages
     * decide: those that ran before them, or under --watch those that ran beside them, where Vitest failed since the
     * launcher was last waited for, as in the same poll the launcher ended in.
     *
     * @param ended     the status of the tests of the application
     * @param pageTests the status of the tests of the pages that ran before them
     * @param pageRun   the tests of the pages that run beside them
     * @return the status of the command
     */
    static int withPageTests(int ended, int pageTests, FrontEndRunner.PageTests pageRun) {
        if (ended != 0) {
            return ended;
        }
        Integer pages = pagesFailed(pageRun);
        return pages != null ? pages : pageTests;
    }

    // The status the command ends with where the tests of the pages ended by themselves with a failure, which under
    // --watch they do only where Vitest fails; null while they run, or where they passed
    private static Integer pagesFailed(FrontEndRunner.PageTests pageRun) {
        Integer pages = pageRun.endedByItself();
        if (pages == null || pages == 0) {
            return null;
        }
        System.err.println(LOG_PREFIX + "The tests of the pages ended with status " + pages + ": ending the tests");
        // a status of Vitest is none of those the launcher is started again for
        return pages == RESTART || pages == RELAUNCH ? 1 : pages;
    }

    // Takes the files and the directories of the front end out of what was asked for, and returns them
    private static List<String> pagesOf(Project project, List<String> selected) {
        List<String> pages = new ArrayList<>();
        Path web = project.web();
        if (web != null) {
            Path normalizedWeb = web.toAbsolutePath().normalize();
            selected.removeIf(asked -> {
                try {
                    Path path = project.directory().toAbsolutePath().normalize().resolve(asked).normalize();
                    if (path.startsWith(normalizedWeb)) {
                        pages.add(path.toString());
                        return true;
                    }
                } catch (InvalidPathException _) {
                    // Wildcard pattern (e.g. *foo* on Windows): leave for server test matcher.
                }
                return false;
            });
        }
        return pages;
    }

    // What the launcher is told of the tests: the application is compiled against what it runs with, and the tests
    // against what they have beside
    private static Path testManifest(Project project, Libraries libraries, CliOptions options, Configured configured, List<String> selected,
                                     List<Path> testClasspath) throws IOException {
        Path reports = testReports(project);
        DevLaunchManifest described = manifest(project, libraries, options, project.state().resolve("test"), RUNTIME, configured);
        described.testMode()
            .classpath("test.compile-classpath", "test-compile.argfile", testClasspath)
            .testSources("typescript", project.tests(), project.classes("dev-test"), described.argumentFile("test-options.argfile",
                TypeScriptCompiler.compilerOptions(project, false, List.of(), options.inspect() != null)))
            .roots("test.resources.config", project.testResourceRoots())
            .set("test.compile.typescript.at-start", "true")
            .set("test.runner", "junit-platform")
            .set("test.selection", options.watch() && !options.all() ? "affected" : "all")
            .set("test.reports", reports.toString())
            .set("test.html-report", project.state().resolve("reports").resolve("tests-html").toString())
            .set("livereload.port", String.valueOf(TEST_LIVERELOAD_PORT));
        if (!options.watch()) {
            described.set("test.once", "true");
        }
        List<String> patterns = testPatterns(project, selected);
        if (!patterns.isEmpty()) {
            described.set("test.filter", described.argumentFile("test-filter.argfile", patterns));
        }
        return described.write("test.properties", "Written by micronaut test for the test mode of the micronaut-dev runtime");
    }

    private static Path testReports(Project project) {
        return project.state().resolve("reports").resolve("tests");
    }

    // What the listener of the tests is told: where it writes events.ndjson, which an editor follows the runs by,
    // and which file each test class is; and the name a test is selected by
    private static List<String> testProperties(Project project, CliOptions options, Path sources) {
        List<String> properties = new ArrayList<>(List.of(
            "-Dpyronaut.dev.test.events=" + testReports(project).resolve("events.ndjson"),
            "-Dpyronaut.dev.test.project-dir=" + project.directory(),
            "-Dpyronaut.dev.test.sources=" + sources));
        if (options.testName() != null) {
            properties.add("-Dmicronaut.typescript.vitest.name=" + options.testName());
        }
        return properties;
    }

    // A test file that is added while the tests are watched is one the listener is told the source of as well, and a
    // test that imports an installed package no test imported before has its modules read: the launcher starts
    // again, as for a changed project file
    static Step testsWatcher(Project project, Path sources, List<String> needed) {
        Set<String> started = Set.copyOf(needed);
        Set<Path> roots = new LinkedHashSet<>(List.of(project.sources(), project.tests()));
        // the first poll reads the imports again: a test edited while the modules were read is one it sees
        long[] seen = {Long.MIN_VALUE};
        return () -> {
            TestSources.write(sources, project);
            long state = sourcesState(roots);
            if (state == seen[0]) {
                return null;
            }
            seen[0] = state;
            if (Set.copyOf(project.testPackages()).equals(started)) {
                return null;
            }
            System.err.println(LOG_PREFIX + "the tests import other npm packages: reading them and starting again");
            return RESTART;
        };
    }

    // What is watched beside the tests of the application: the tests of the pages, which watch until the command
    // ends, and whose end with a failure ends the run with their status. Where one is added that calls the
    // application, and the application was not started for them, or the first one, the tests start again with it.
    static Step whilePagesTested(FrontEndRunner.PageTests pageRun, BooleanStep startAgain, Step tests) {
        return () -> {
            Integer pages = pagesFailed(pageRun);
            if (pages != null) {
                return pages;
            }
            if (startAgain.run()) {
                return startAgainForPages();
            }
            return tests.run();
        };
    }

    /**
     * Waits for the tests of the pages where they are watched and nothing runs beside them, and ends them.
     *
     * @param pageRun          the tests
     * @param startAgain       whether one was added that they are to start again for
     * @return their status, or RESTART where they are to start again with the application
     * @throws IOException          if the tests there are cannot be read
     * @throws InterruptedException if the thread is interrupted while it waits
     */
    static int watchedPages(FrontEndRunner.PageTests pageRun, BooleanStep startAgain) throws IOException, InterruptedException {
        try {
            while (pageRun.runs()) {
                if (startAgain.run()) {
                    return startAgainForPages();
                }
                Thread.sleep(500);
            }
            return pageRun.waitFor();
        } finally {
            pageRun.stop();
        }
    }

    private static int startAgainForPages() {
        System.err.println(LOG_PREFIX + "A test of the pages was added: starting the tests again with it");
        return RESTART;
    }

    /**
     * @param pageRun the tests of the pages that run, or none where there were none
     * @param web     the directory of the front end, or null
     * @param files   the files and directories that were asked for, or none for every test
     * @return whether the tests of the pages are to start again: there is one now where none ran, or one that calls
     *     the application, which was not started for them
     * @throws IOException if the directory cannot be read
     */
    static boolean pagesStartAgain(FrontEndRunner.PageTests pageRun, Path web, List<String> files) throws IOException {
        if (pageRun.hasApplication() || web == null || !Files.isDirectory(web)) {
            return false;
        }
        List<Path> tests = FrontEnd.tests(web);
        return pageRun.started() ? FrontEnd.needsApplication(web, tests, files) : !FrontEnd.selected(web, tests, files).isEmpty();
    }

    // Runs the tests, and with --coverage adds up what they ran once they ended. Each application of the run, one
    // for each test file, writes the lines it ran into a directory of this run's own, which another run of the tests
    // at the same time neither removes nor adds to. It is made last, so that whatever fails after it is within what
    // removes it.
    private static int withCoverage(Project project, CliOptions options, List<String> properties, TestRun run) throws IOException, InterruptedException {
        if (!options.coverage()) {
            return run.run();
        }
        Path counted = Files.createTempDirectory(Files.createDirectories(project.state().resolve(COVERAGE)), "run-");
        try {
            properties.add("-Dmicronaut.typescript.coverage=" + counted);
            int ended = run.run();
            if (ended != RESTART && ended != RELAUNCH) {
                System.out.print(coverage(counted, project.sources(), project.directory()));
            }
            return ended;
        } finally {
            JvmCommand.deleteRecursively(counted);
        }
    }

    static List<String> testPatterns(Project project, List<String> selected) {
        List<String> patterns = new ArrayList<>();
        for (String named : selected) {
            patterns.add(testPattern(project, named));
        }
        return patterns;
    }

    private static String testPattern(Project project, String named) {
        // a pattern is no file: on Windows, a name with a star or a question mark is no path at all
        if (named.contains("*") || named.contains("?")) {
            return named;
        }
        Path found = testFile(project, named);
        if (found != null && Files.isDirectory(found)) {
            // named as the tests in it are: test/my-feature holds my_feature.*
            String directory = TestSources.testPackage(project.tests(), found);
            return directory.isEmpty() ? "*" : directory + ".*";
        }
        if (found != null && TEST_EXTENSION.matcher(named).matches()) {
            return TestSources.testClass(project.tests(), found);
        }
        return named.contains(".") ? named : "*" + named + "*";
    }

    // The file or the directory among the tests a name names, from the working directory, the project or the tests
    private static Path testFile(Project project, String named) {
        Path given;
        try {
            given = Path.of(named);
        } catch (InvalidPathException _) {
            // Wildcards such as *foo* or a?b are invalid paths on Windows; such a name is a pattern
            return null;
        }
        for (Path base : List.of(Path.of("").toAbsolutePath(), project.directory(), project.tests())) {
            Path candidate = base.resolve(given).normalize();
            if (candidate.startsWith(project.tests()) && Files.exists(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static int develop(Project project, Libraries libraries, CliOptions options, JvmCommand jvm, Path directory, List<String> command, Step whileRunning,
                               Configured snapshot) throws IOException, InterruptedException {
        // what the sources are compiled with of the configuration, options of the processors in no reload: those the
        // manifest was written with, for every start of the launcher, which compiles with them
        Watched watched = new Watched(project.directory().resolve(Project.FILE_NAME), project.directory().resolve(".env"),
            snapshot.written(), snapshot.processorOptions());
        // the file as it was read: one written since, while the dependencies were resolved, is no file the process
        // starts with; the watch of the launcher moves it on for what it saw
        watched.projectWritten = project.written();
        while (true) {
            // seen before a process starts, which may end before the file is looked at while it runs
            if (editedSince(project, watched.projectWritten)) {
                System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
                return RESTART;
            }
            watched.started(libraries);
            // an edit since the options were read switches others on before the launcher starts
            if (!configurationWritten(project).equals(watched.configured) && optionsSwitched(project, watched.processorOptions)) {
                System.err.println("[micronaut] The configuration switches other security settings, which the sources are compiled with: compiling them again");
                return RELAUNCH;
            }
            if (System.getenv("MICRONAUT_TRACE") != null) {
                System.err.println(LOG_PREFIX + TestResourcesSession.redactSensitiveArgs(command));
            }
            ProcessBuilder application = jvm.process(project, command);
            JvmCommand.applyDotEnv(application.environment(), project.directory());
            ManagedProcess managed = ManagedProcess.start(application.inheritIO(), "micronaut-child");
            Ended ended;
            try {
                ended = endedFor(new Watching(project, options, jvm), managed, watched, whileRunning);
            } finally {
                if (managed.process().isAlive()) {
                    managed.stop();
                }
            }
            if (ended == Ended.RESTART) {
                return RESTART;
            }
            if (ended == Ended.STOPPED) {
                return watched.stoppedWith;
            }
            if (ended == Ended.LIBRARY || ended == Ended.RECOMPILE) {
                // the manifest is written anew, and the output of other options is compiled again
                return RELAUNCH;
            }
            if (!RelaunchMarker.taken(directory, managed.exitValue())) {
                return managed.exitValue();
            }
        }
    }

    // Waits for the launcher to end, and ends it where it is to start again. A look at what is watched that fails is
    // said, and the launcher is watched on.
    private static Ended endedFor(Watching watching, ManagedProcess managed, Watched watched, Step whileRunning)
        throws InterruptedException {
        while (!managed.waitFor(500, TimeUnit.MILLISECONDS)) {
            try {
                Ended ended = watchOnce(watching, watched, whileRunning);
                if (ended != Ended.RUNNING) {
                    managed.stop();
                    return ended;
                }
            } catch (IOException | RuntimeException transientFailure) {
                System.err.println("[micronaut] Watch iteration error (continuing): " + transientFailure.getMessage());
            }
        }
        try {
            return endedAtExit(watching, watched);
        } catch (IOException | RuntimeException failure) {
            System.err.println("[micronaut] Watch iteration error (continuing): " + failure.getMessage());
            return Ended.EXITED;
        }
    }

    // A look, as the launcher ended, at the project file, which may have been written after the last look while it
    // ran: whether it is to start again
    static Ended endedAtExit(Watching watching, Watched watched) throws IOException {
        long now = modifiedMillis(watched.projectFile);
        boolean edited = now != watched.projectWritten;
        watched.projectWritten = now;
        if (edited && restartFor(watching.project())) {
            System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
            return Ended.RESTART;
        }
        return Ended.EXITED;
    }

    // One look at what the launcher is started again for: the tests import other npm packages, a library of the
    // project changed and compiled, the configuration switches other options of the processors on, or the project
    // file or the .env file changed
    static Ended watchOnce(Watching watching, Watched watched, Step whileRunning) throws IOException, InterruptedException {
        Integer step = whileRunning == null ? null : whileRunning.run();
        if (step != null) {
            if (step == RESTART) {
                return Ended.RESTART;
            }
            watched.stoppedWith = step;
            return Ended.STOPPED;
        }
        String libraryNow = watched.libraries.written();
        boolean libraryEdited = !libraryNow.equals(watched.libraryFiles);
        if (libraryEdited && readLibrariesAgain(watching.project(), watched) && libraryCompiled(watching, watched.libraries)) {
            return Ended.LIBRARY;
        }
        String configuredNow = configurationWritten(watching.project());
        boolean configurationEdited = !configuredNow.equals(watched.configured);
        watched.configured = configuredNow;
        if (configurationEdited && optionsSwitched(watching.project(), watched.processorOptions)) {
            System.err.println("[micronaut] The configuration switches other security settings, which the sources are compiled with: compiling them again and starting again");
            return Ended.RECOMPILE;
        }
        long now = modifiedMillis(watched.projectFile);
        boolean edited = now != watched.projectWritten;
        watched.projectWritten = now;
        if (edited && restartFor(watching.project())) {
            System.err.println(LOG_PREFIX + Project.FILE_NAME + RESTARTING);
            return Ended.RESTART;
        }
        long envNow = modifiedMillis(watched.envFile);
        boolean envEdited = envNow != watched.envWritten;
        watched.envWritten = envNow;
        if (envEdited) {
            System.err.println("[micronaut] .env changed: starting again with the updated environment");
            return Ended.RESTART;
        }
        return Ended.RUNNING;
    }

    // Whether the options of the processors the configuration switches on are others than those the sources were
    // compiled with: a file that is no JSON yet is one somebody is in the middle of editing
    private static boolean optionsSwitched(Project project, List<String> processorOptions) throws IOException {
        Optional<List<String>> optionsNow = ProcessorOptions.whereReadable(project.resourceRoots());
        return optionsNow.isPresent() && !optionsNow.get().equals(processorOptions);
    }

    // Reads the libraries of the project again where one changed, since what changed may be what it says of itself: a
    // library is compiled against what it depends on now, and may have other sources, which are what is watched if it
    // does not compile. One that cannot be read is said, once, and read again at the next look, whether what is watched
    // changes or not, as npm may link a library that moved in a directory that is not watched yet.
    static boolean readLibrariesAgain(Project project, Watched watched) {
        try {
            Libraries libraries = watched.libraries.again(project);
            String files = libraries.written();
            if (!libraries.again(project).described().equals(libraries.described())) {
                // written since it was read, which the files do not tell any more
                watched.libraryFiles = null;
                return false;
            }
            watched.libraryFiles = files;
            watched.libraries = libraries;
            watched.unreadLibraries = null;
            return true;
        } catch (IOException | RuntimeException e) {
            watched.libraryFiles = null;
            String why = String.valueOf(e.getMessage());
            if (!why.equals(watched.unreadLibraries)) {
                System.err.println("[micronaut] A library of the project changed and cannot be read, so the application runs on as it was: " + why);
                watched.unreadLibraries = why;
            }
            return false;
        }
    }

    // Compiles a library of the project that changed: whether the launcher is to start again with it. A library whose
    // dependencies cannot be resolved, or whose sources are gone, is waited for as one that does not compile is.
    private static boolean libraryCompiled(Watching watching, Libraries libraries) throws InterruptedException {
        System.err.println("[micronaut] A library of the project changed: compiling it");
        try {
            if (TypeScriptCompiler.compileLibraries(libraries, watching.options(), watching.jvm()) != 0) {
                return false;
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("[micronaut] The library cannot be compiled, so the application runs on as it was: " + e.getMessage());
            return false;
        }
        System.err.println("[micronaut] Starting again with the library as it is now");
        return true;
    }

    static Configured configured(Project project) throws IOException {
        String written = configurationWritten(project);
        return new Configured(written, ProcessorOptions.of(project.resourceRoots()));
    }

    // When the configuration files of the project were last written, to tell when to read them again
    private static String configurationWritten(Project project) {
        StringBuilder written = new StringBuilder();
        for (Path root : project.resourceRoots()) {
            written.append(modifiedMillis(root.resolve("application.json"))).append(' ');
        }
        return written.toString();
    }

    private static long modifiedMillis(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : -1L;
        } catch (IOException _) {
            return -1L;
        }
    }

    /**
     * @param project the project as it was read
     * @param written when its file was written as it was read, or -1 where that is not known
     * @return whether its file was written since and says other dependencies or settings than the command runs with
     */
    static boolean editedSince(Project project, long written) throws IOException {
        Path file = project.directory().resolve(Project.FILE_NAME);
        return written != -1 && Files.isRegularFile(file) && Files.getLastModifiedTime(file).toMillis() != written && restartFor(project);
    }

    private static boolean restartFor(Project project) {
        try {
            return !Project.load(project.directory()).described().equals(project.described());
        } catch (IOException | RuntimeException e) {
            System.err.println(LOG_PREFIX + Project.FILE_NAME + " changed and cannot be read, so the application runs on as it was: " + e.getMessage());
            return false;
        }
    }

    /**
     * Adds up what the applications of a run wrote of the lines they ran, for the sources of the application: a
     * report in the format editors and services read, {@code coverage/lcov.info}, and a table for whoever ran the
     * tests.
     *
     * @param counted          the directory the applications wrote what they ran into
     * @param sources          the directory of the sources of the application
     * @param projectDirectory the directory of the project
     * @return what is said to whoever ran the tests
     * @throws IOException if a report cannot be read or written
     */
    static String coverage(Path counted, Path sources, Path projectDirectory) throws IOException {
        Path normalizedSources = sources.toAbsolutePath().normalize();
        Path normalizedProject = projectDirectory.toAbsolutePath().normalize();
        Coverage coverage = Coverage.read(counted).of(normalizedSources, normalizedProject);
        Path report = projectDirectory.resolve(COVERAGE).resolve("lcov.info");
        if (coverage.isEmpty()) {
            // the report of an earlier run is not this run's
            Files.deleteIfExists(report);
            return LOG_PREFIX + "No line of a source of the application was run by a test: no coverage is written" + System.lineSeparator();
        }
        String lcov = coverage.lcov();
        JvmCommand.write(report, lcov);
        List<String> unloaded = new ArrayList<>();
        try (Stream<Path> files = Files.walk(normalizedSources)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String path = normalizedProject.relativize(file).toString().replace(File.separatorChar, '/');
                if (path.endsWith(".ts") && !path.endsWith(".d.ts") && !isTestFile(path) && !coverage.loaded(path)) {
                    unloaded.add(path);
                }
            }
        }
        return System.lineSeparator() + "Lines of the TypeScript sources that the tests ran" + System.lineSeparator()
            + coverage.table(unloaded) + "Written to " + projectDirectory.relativize(report) + System.lineSeparator();
    }

    // Whether a file is one of the tests by its name
    private static boolean isTestFile(String name) {
        return name.endsWith(TEST_SUFFIX) || name.endsWith(SPEC_SUFFIX);
    }

    // What the launcher is told of the project in either mode, with the options of the processors as they were read
    // once: those the output is kept for and the compiler is told of are the ones the launcher is watched against
    private static DevLaunchManifest manifest(Project project, Libraries libraries, CliOptions options, Path directory, String scope, Configured configured)
        throws IOException {
        DevLaunchManifest manifest = DevLaunchManifest.in(directory, project.directory()).set("main-class", Project.MAIN_CLASS);
        // the compiler of the launcher keeps its state beside the output, and tells by it what changed of the sources
        Path classes = project.classes("dev");
        TypeScriptCompiler.forgetOutputOfOtherOptions(project, "dev",
            List.of(classes, classes.resolveSibling("dev-typescript"), classes.resolveSibling("dev-typescript-work")), configured.processorOptions());
        List<Path> reloadable = new ArrayList<>();
        reloadable.add(project.classes("dev"));
        List<Path> resources = new ArrayList<>();
        if (project.web() != null) {
            // the bundles of the front end in development mode, which the command wrote and writes again as the pages
            // change: made where the first bundle failed, so that the application has the bundle once the page is
            // fixed. Before the project's own resources, as at run time: the first resource of a name is the one loaded
            resources.add(Files.createDirectories(project.webOutput(true)));
        }
        resources.addAll(project.resourceRoots());
        reloadable.addAll(resources);
        return manifest.reloadable(reloadable)
            .classpath("compile-classpath", "compile.argfile",
                DependencySync.withBuildScope(DependencySync.classpath(project, libraries, scope), DependencySync.classpath(project, libraries, BUILD)))
            .sources("typescript", project.sources(), project.classes("dev"), manifest.argumentFile("options.argfile",
                TypeScriptCompiler.compilerOptions(project, true, configured.processorOptions(), options.inspect() != null)))
            .set("compile.typescript.at-start", "true")
            .roots("resources.config", List.of(project.resources()))
            .roots("resources.other", resources.stream().filter(root -> !root.equals(project.resources().normalize())).toList());
    }

    private static List<String> launcher(Project project, CliOptions options, JvmCommand jvm, List<Path> classpath, List<String> properties, Path manifest)
        throws IOException {
        Path library = launchLibrary();
        if (library == null) {
            throw new IllegalStateException("The launcher of development mode is not installed with the command: no " + LAUNCH_JAR + " jar beside it");
        }
        List<Path> launched = new ArrayList<>();
        launched.add(library);
        launched.addAll(classpath);
        launched.addAll(DependencySync.inspector(project, options, classpath));
        List<String> command = jvm.java(project, launched);
        command.addAll(JvmCommand.applicationOptions(project, options));
        command.addAll(properties);
        command.add(GUEST_LAUNCHER);
        command.add("--manifest");
        command.add(manifest.toString());
        command.addAll(options.applicationArguments());
        return command;
    }

    private static Path launchLibrary() throws IOException {
        if (System.getProperty("org.graalvm.nativeimage.imagecode") == null) {
            return launchLibrary(System.getProperty("java.class.path", ""));
        }
        Path executable = ProcessHandle.current().info().command().map(Path::of).orElse(null);
        Path home = executable == null || executable.getParent() == null ? null : executable.getParent().getParent();
        Path libraries = home == null ? null : home.resolve("lib");
        if (libraries == null || !Files.isDirectory(libraries)) {
            throw new IllegalStateException("The jars that package an application are not installed beside the command: " + libraries);
        }
        try (Stream<Path> files = Files.list(libraries)) {
            return files.filter(file -> file.getFileName().toString().startsWith(LAUNCH_JAR)).findFirst().orElse(null);
        }
    }

    /**
     * @param classpath the class path of the command on the JVM
     * @return the jar of the launcher of development mode on it, or null where it is not
     */
    static Path launchLibrary(String classpath) {
        for (String entry : classpath.split(File.pathSeparator)) {
            Path path = Path.of(entry);
            if (path.getFileName() != null && path.getFileName().toString().startsWith(LAUNCH_JAR)) {
                return path.toAbsolutePath();
            }
        }
        return null;
    }

    /**
     * @param roots directories of sources
     * @return what changes when a source file is added, removed or written: a digest of the files and the times
     *     each was last written, so that an edit of one is a change wherever the clock had put the others
     * @throws IOException if a directory cannot be read
     */
    static long sourcesState(Set<Path> roots) throws IOException {
        List<String> files = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            files.addAll(SourceFiles.state(root));
        }
        Collections.sort(files);
        return ByteBuffer.wrap(HexFormat.of().parseHex(JvmCommand.digest(String.join("\n", files)).substring(0, 16))).getLong();
    }

    // A run of the tests in the launcher: its status
    @FunctionalInterface
    private interface TestRun {
        int run() throws IOException, InterruptedException;
    }

    // What is asked every half second while tests are watched
    @FunctionalInterface
    interface BooleanStep {
        boolean run() throws IOException;
    }

    // What is done every half second while the launcher runs
    @FunctionalInterface
    interface Step {
        /**
         * @return null while the launcher runs on, RESTART where it is to start again, or the status the run ends
         *     with where it is to end
         */
        Integer run() throws IOException;
    }

    /**
     * What the configuration said the sources are compiled with when it was read for a launcher.
     *
     * @param written          when its files were written, which is taken before they are read: an edit after it is
     *                         one the launcher is watched for
     * @param processorOptions the options of the processors it switches on
     */
    record Configured(String written, List<String> processorOptions) {
    }

    // How the launcher of development mode ended, or that it runs on: by itself, to start again with what the
    // project file or the .env file says, to start again with a library that was compiled, to compile the
    // sources again with other options, or ended for what ran beside it, with the status of that
    enum Ended {
        RUNNING,
        EXITED,
        RESTART,
        LIBRARY,
        RECOMPILE,
        STOPPED
    }

    /**
     * What development mode compiles a library that changed with.
     *
     * @param project the project
     * @param options what the command was asked
     * @param jvm     what starts the JVM of the compile tool
     */
    record Watching(Project project, CliOptions options, JvmCommand jvm) {
    }

    // What development mode watches while the launcher runs: when the project file and the .env file were written,
    // the sources of the libraries, and the configuration with the options of the processors the sources were
    // compiled with
    static final class Watched {
        private final Path projectFile;
        private final Path envFile;
        private final List<String> processorOptions;
        // when the project file was written as the launcher saw it last, or -1 where that is to be read as it starts
        private long projectWritten = -1;
        private long envWritten;
        // the libraries of the project as they were read last
        private Libraries libraries;
        // their files as they were then, or null where they are to be read again
        private String libraryFiles;
        // why they could not be read again, as it was said, or null where they were
        private String unreadLibraries;
        private String configured;
        // the status the run ends with where what ran beside the launcher ended it
        private int stoppedWith;

        Watched(Path projectFile, Path envFile, String configured, List<String> processorOptions) {
            this.projectFile = projectFile;
            this.envFile = envFile;
            this.configured = configured;
            this.processorOptions = processorOptions;
        }

        // What is watched as the launcher starts
        void started(Libraries current) throws IOException {
            if (projectWritten == -1) {
                projectWritten = modifiedMillis(projectFile);
            }
            envWritten = modifiedMillis(envFile);
            libraries = current;
            libraryFiles = current.written();
        }

        Libraries libraries() {
            return libraries;
        }
    }
}
