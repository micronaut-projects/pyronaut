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
package io.micronaut.pyronaut.dev;

import io.micronaut.core.annotation.Nullable;
import io.micronaut.dev.compile.CompilationRequest;
import io.micronaut.dev.compile.CompilationResult;
import io.micronaut.dev.compile.SourceCompiler;
import io.micronaut.dev.compile.SourceKind;
import io.micronaut.pyronaut.processor.report.StaticCompilationReportPage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Renders the static compilation report page again after each compilation of the development runtime.
 *
 * <p>{@code pyronaut dev} and {@code pyronaut test -t} compile changed sources in process with the options
 * {@code pyronaut process} saved, so the Python annotation processor writes its decisions to the report directory those
 * options name, but nothing renders them: the page would show the outcome of the last {@code pyronaut process}. Only the
 * compilers are wrapped; the application's code is not touched.</p>
 */
final class StaticCompilationReportRefresh {

    private StaticCompilationReportRefresh() {
    }

    /**
     * The compilers, each rendering the static compilation report page of its compilation, when its options name a
     * report directory.
     *
     * @param compilers The compilers by language
     * @return The compilers to use
     */
    static Map<SourceKind, SourceCompiler> refreshingAfterCompilation(Map<SourceKind, SourceCompiler> compilers) {
        Map<SourceKind, SourceCompiler> refreshing = new LinkedHashMap<>();
        // a compiler handling several languages is one compiler, wrapped once
        Map<SourceCompiler, SourceCompiler> wrapped = new IdentityHashMap<>();
        compilers.forEach((kind, compiler) -> refreshing.put(kind, wrapped.computeIfAbsent(compiler, Refreshing::new)));
        return refreshing;
    }

    /**
     * Renders the page of the report directory a compilation's options name, when the compilation ran.
     *
     * @param request The compilation
     * @param result Its result
     * @return The page written, or {@code null} when none was
     */
    static @Nullable Path refresh(CompilationRequest request, @Nullable CompilationResult result) {
        if (result == null || result.status() == CompilationResult.Status.NOTHING_TO_DO) {
            return null;
        }
        Path directory = StaticCompilationReportPage.reportDirectory(request.options());
        if (directory == null) {
            return null;
        }
        try {
            return StaticCompilationReportPage.write(directory);
        } catch (IOException | RuntimeException e) {
            // the page is a report of the compilation: the reload goes on without it
            System.err.println("Unable to render the static compilation report in " + directory + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * A compiler that renders the static compilation report page after each compilation.
     *
     * @param delegate The compiler
     */
    private record Refreshing(SourceCompiler delegate) implements SourceCompiler {

        @Override
        public Set<SourceKind> kinds() {
            return delegate.kinds();
        }

        @Override
        public Set<SourceKind> jointKinds() {
            return delegate.jointKinds();
        }

        @Override
        public boolean isAvailable() {
            return delegate.isAvailable();
        }

        @Override
        public CompilationResult compile(CompilationRequest request) {
            CompilationResult result = delegate.compile(request);
            refresh(request, result);
            return result;
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
