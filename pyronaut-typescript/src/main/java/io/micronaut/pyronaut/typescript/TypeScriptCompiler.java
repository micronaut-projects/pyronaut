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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Invokes {@code TypeScriptCompile} (via a JDK {@code @argfile} so long classpaths and documentation lists do not
 * overflow Windows command-line limits) and compiles worked local library dependencies using the shared JDK.
 */
final class TypeScriptCompiler {

    private static final String COMPILE_TOOL = "io.micronaut.typescript.tool.TypeScriptCompile";

    private TypeScriptCompiler() {
    }

    static int compile(Project project, Libraries libraries, JvmCommand jvm, String kind, Path sources, List<Path> against, boolean application)
        throws IOException, InterruptedException {
        long started = System.nanoTime();
        if (!Files.isDirectory(sources)) {
            throw new IllegalStateException("The project has no sources: " + sources + " is no directory");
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
        toolArgs.addAll(project.compilerOptions(application));
        Path documentation = project.sourcesFile(application ? "runtime" : "test");
        List<String> documented = Files.isRegularFile(documentation)
            ? Files.readAllLines(documentation).stream().filter(line -> !line.isBlank()).toList()
            : List.of();
        if (!documented.isEmpty()) {
            toolArgs.add("--documentation");
            toolArgs.add(String.join(File.pathSeparator, documented));
        }
        List<String> command = jvm.javaWithArgsFile(buildClasspath, toolArgs, project.work(kind).resolve("compile.args"));
        int status = jvm.execute(project, command);
        if (status == 0 && application && "main".equals(kind)) {
            FrontEnd.recordClientInputs(project, libraries);
        }
        jvm.timed("sources compiled", started);
        return status;
    }

    static int compileLibraries(Libraries libraries, CliOptions options, JvmCommand sharedJvm) throws IOException, InterruptedException {
        for (Libraries.Library library : libraries.all()) {
            if (!library.worked()) {
                continue;
            }
            long started = System.nanoTime();
            Libraries nested = Libraries.of(library.project());
            int status = DependencySync.sync(library.project(), nested, options, sharedJvm, false, true);
            if (status == 0) {
                status = compile(library.project(), nested, sharedJvm, "main", library.project().sources(),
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
