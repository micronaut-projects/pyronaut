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

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Invokes {@code TypeScriptCompile} (via a JDK {@code @argfile} so long classpaths and documentation lists do not
 * overflow Windows command-line limits) and compiles worked local library dependencies, each with the JDK it asks for.
 */
final class TypeScriptCompiler {

    // how much of what the compile tool says is kept to tell what failed
    static final int MAX_HEARD_LINES = 10_000;
    private static final String COMPILE_TOOL = "io.micronaut.typescript.tool.TypeScriptCompile";

    // what the compile tool reports of a source: src/app/books.ts(3,5): of the TypeScript compiler, error: of the Java
    // compiler or a processor, and app/books.ts:3: of a processor that names the source and its line. A path can have a
    // colon, as that of a drive of Windows, and none with a space after it, as the "Note: " another message starts with.
    private static final Pattern SOURCE_DIAGNOSTIC = Pattern.compile("^(?:error: |[^\\s:](?:[^:]|:(?! ))*?(?:\\(\\d+,\\d+\\)|:\\d+): )");

    private TypeScriptCompiler() {
    }

    /**
     * @param said what the compile tool wrote to its error stream, a line each
     * @return whether a compilation that failed reported errors of the sources and nothing else: an error of the
     *     TypeScript compiler starts with the file and the place, {@code src/app/books.ts(3,5): }, and one of the Java
     *     compiler or a processor with {@code error: } or the source and its line, {@code app/books.ts:3: }, where the
     *     file can be an absolute path; an exception that ended the tool is no error of the sources
     */
    static boolean sourceErrorsOnly(List<String> said) {
        boolean diagnosed = false;
        for (String line : said) {
            if (toolFailure(line)) {
                return false;
            }
            diagnosed |= SOURCE_DIAGNOSTIC.matcher(line).find();
        }
        return diagnosed;
    }

    // Whether a line the compile tool wrote says the tool itself failed: it ended with an exception, or did not start
    private static boolean toolFailure(String line) {
        return line.startsWith("Exception in thread ") || line.startsWith("Error: Could not") || line.contains("java.lang.OutOfMemoryError");
    }

    /**
     * Keeps a line the compile tool wrote, as many as are kept: past them, one that says the tool failed is kept
     * still, as what tells the failure apart.
     *
     * @param said what was kept
     * @param line the line
     */
    static void hear(List<String> said, String line) {
        if (said.size() < MAX_HEARD_LINES || said.size() == MAX_HEARD_LINES && toolFailure(line)) {
            said.add(line);
        }
    }

    // Runs the compile tool as a command is run, its error stream copied to the command's and kept, a line each
    private static int executeHearing(Project project, JvmCommand jvm, List<String> command, List<String> said) throws IOException, InterruptedException {
        if (System.getenv("MICRONAUT_TRACE") != null) {
            System.err.println(JvmCommand.LOG_PREFIX + TestResourcesSession.redactSensitiveArgs(command));
        }
        ManagedProcess child = ManagedProcess.start(jvm.process(project, command).redirectInput(ProcessBuilder.Redirect.INHERIT)
            .redirectOutput(ProcessBuilder.Redirect.INHERIT), "micronaut-child");
        try (BufferedReader err = new BufferedReader(new InputStreamReader(child.process().getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = err.readLine()) != null) {
                System.err.println(line);
                hear(said, line);
            }
        } catch (IOException | RuntimeException e) {
            child.stop();
            throw e;
        }
        return child.waitFor();
    }

    static int compile(Project project, Libraries libraries, JvmCommand jvm, String kind, Path sources, List<Path> against, boolean application)
        throws IOException, InterruptedException {
        return compile(project, libraries, jvm, kind, sources, against, application, new AtomicBoolean());
    }

    /**
     * @param sourceErrors set to whether a compilation that failed reported errors of the sources and nothing else
     * @return the status of the compile tool
     * @see #compile(Project, Libraries, JvmCommand, String, Path, List, boolean)
     */
    static int compile(Project project, Libraries libraries, JvmCommand jvm, String kind, Path sources, List<Path> against, boolean application,
                       AtomicBoolean sourceErrors) throws IOException, InterruptedException {
        long started = System.nanoTime();
        if (!Files.isDirectory(sources)) {
            throw new IllegalStateException("The project has no sources: " + sources + " is no directory");
        }
        // read once: the output is kept for the options the compiler is told of
        List<String> processorOptions = application ? ProcessorOptions.of(project.resourceRoots()) : List.of();
        if (application) {
            forgetOutputOfOtherOptions(project, kind, List.of(project.classes(kind), project.work(kind)), processorOptions);
        }
        List<Path> buildClasspath = DependencySync.classpath(project, libraries, "build");
        List<Path> effectiveClasspath = DependencySync.withBuildScope(against, buildClasspath);
        List<String> toolArgs = new ArrayList<>();
        toolArgs.add("-Dslf4j.internal.verbosity=ERROR");
        toolArgs.add(COMPILE_TOOL);
        toolArgs.addAll(List.of(
            "--incremental", "true",
            "--sources", sources.toString(),
            "--classpath", String.join(File.pathSeparator, effectiveClasspath.stream().map(Path::toString).toList()),
            "--output", project.classes(kind).toString(),
            "--work", project.work(kind).toString()));
        toolArgs.addAll(compilerOptions(project, application, processorOptions, jvm.sourceMaps()));
        Path documentation = project.sourcesFile(application ? "runtime" : "test");
        List<String> documented = Files.isRegularFile(documentation)
            ? Files.readAllLines(documentation).stream().filter(line -> !line.isBlank()).toList()
            : List.of();
        if (!documented.isEmpty()) {
            toolArgs.add("--documentation");
            toolArgs.add(String.join(File.pathSeparator, documented));
        }
        List<String> command = jvm.javaWithArgsFile(buildClasspath, toolArgs, project.work(kind).resolve("compile.args"));
        List<String> said = new ArrayList<>();
        int status = executeHearing(project, jvm, command, said);
        sourceErrors.set(status != 0 && sourceErrorsOnly(said));
        if (status == 0 && application && "main".equals(kind) && project.web() != null && FrontEndRunner.writesClient(project, libraries)) {
            FrontEnd.recordClientInputs(project, libraries);
        }
        jvm.timed("sources compiled", started);
        return status;
    }

    /**
     * Output that was compiled with other options of the processors than the configuration gives now is compiled
     * anew: an incremental compile keeps what Micronaut OpenAPI wrote of the security of an operation unchanged where
     * the source of the operation is.
     *
     * @param project the project
     * @param kind    the kind of the output
     * @param outputs the directories of the output and of the state the compiler keeps of it
     * @throws IOException if the output cannot be removed
     */
    static void forgetOutputOfOtherOptions(Project project, String kind, List<Path> outputs) throws IOException {
        forgetOutputOfOtherOptions(project, kind, outputs, ProcessorOptions.of(project.resourceRoots()));
    }

    /**
     * @param project          the project
     * @param kind             the kind of the output
     * @param outputs          the directories of the output and of the state the compiler keeps of it
     * @param processorOptions the options of the processors the compiler is told of, as they were read for it
     * @throws IOException if the output cannot be removed
     */
    static void forgetOutputOfOtherOptions(Project project, String kind, List<Path> outputs, List<String> processorOptions) throws IOException {
        String options = String.join("\n", processorOptions) + "\n";
        Path stamp = project.state().resolve("classes").resolve(kind + ".processor-options");
        if (Files.isRegularFile(stamp) && Files.readString(stamp, StandardCharsets.UTF_8).equals(options)) {
            return;
        }
        for (Path output : outputs) {
            JvmCommand.deleteRecursively(output);
        }
        JvmCommand.write(stamp, options);
    }

    /**
     * @param project          the project
     * @param application      whether the sources of the application are compiled, and not its tests
     * @param processorOptions the options of the processors
     * @param sourceMaps       whether a debugger is asked for, which maps what runs back to the TypeScript sources
     * @return the options of the compiler
     */
    static List<String> compilerOptions(Project project, boolean application, List<String> processorOptions, boolean sourceMaps) {
        return withSourceMaps(project.compilerOptions(application, processorOptions), sourceMaps);
    }

    /**
     * @param options    the options of the compiler
     * @param sourceMaps whether a debugger is asked for
     * @return the options, and where a debugger is asked for, the one that has the compiler write source maps
     */
    static List<String> withSourceMaps(List<String> options, boolean sourceMaps) {
        List<String> arguments = new ArrayList<>(options);
        if (sourceMaps) {
            arguments.addAll(List.of("--source-maps", "true"));
        }
        return arguments;
    }

    // Each library with the JDK its own toolchain asks for: a library may need a newer Java than the application
    static int compileLibraries(Libraries libraries, CliOptions options, JvmCommand sharedJvm) throws IOException, InterruptedException {
        for (Libraries.Library library : libraries.all()) {
            if (!library.worked()) {
                continue;
            }
            long started = System.nanoTime();
            Libraries nested = Libraries.of(library.project());
            JvmCommand jvm = sharedJvm.forProject(library.project());
            int status = DependencySync.sync(library.project(), nested, options, jvm, false, true);
            if (status == 0) {
                status = compile(library.project(), nested, jvm, "main", library.project().sources(),
                    DependencySync.classpath(library.project(), nested, "runtime"), true);
            }
            if (status != 0) {
                System.err.println("[micronaut] The library " + library.name() + " does not compile: " + library.project().directory());
                return status;
            }
            sharedJvm.timed("library " + library.name() + " compiled", started);
        }
        return 0;
    }
}
