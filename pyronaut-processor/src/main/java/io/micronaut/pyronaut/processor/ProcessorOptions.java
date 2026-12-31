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
package io.micronaut.pyronaut.processor;

import io.micronaut.pyronaut.config.model.PyprojectModel;
import io.micronaut.pyronaut.config.model.ExternalProjectLayout;
import io.micronaut.pyronaut.processor.report.StaticCompilationReportPage;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Resolves annotation processor arguments from discovered visitors and application.toml. */
final class ProcessorOptions {
    /**
     * The option switching static compilation of Python on: {@code annotated} or {@code all}.
     */
    static final String STATIC_COMPILATION = "micronaut.python.compile.static";
    /**
     * The option naming the directory the static compilation report is written to.
     */
    static final String STATIC_COMPILATION_REPORT = "micronaut.python.compile.static.report";
    /**
     * The option naming the directories pytest is installed in, with which the compiler applies
     * pytest's assertion rewriting to the bytecode of the test modules.
     */
    static final String PYTEST_PATH = "micronaut.python.pytest.path";
    private static final String CACHE_FILE = "annotation-processor-options.properties";
    private static final String OPENAPI_ENABLED = "micronaut.openapi.enabled";
    private static final String REPORTS_DIR = "reports";
    private static final String STATIC_COMPILATION_REPORT_DIR = "static-compilation";
    private static final String STATIC_COMPILATION_TEST_REPORT_DIR = "static-compilation-tests";
    private static final Map<String, String> DEFAULTS = Map.of(
        "micronaut.openapi.views.spec", "swagger-ui.enabled=true,redoc.enabled=true"
    );

    private ProcessorOptions() {
    }

    static List<String> resolve(Path root, PyprojectModel model, List<String> explicit, boolean testPass) {
        return resolve(root, model, explicit, testPass, ProcessorSettings.DEFAULT);
    }

    static List<String> resolve(Path root, PyprojectModel model, List<String> explicit, boolean testPass, ProcessorSettings settings) {
        return resolve(root, model, explicit, testPass, settings, System.getenv());
    }

    static List<String> resolve(Path root, PyprojectModel model, List<String> explicit, boolean testPass, ProcessorSettings settings,
                                Map<String, String> environment) {
        Set<String> supported = readSupported(outputDirectory(root).resolve(CACHE_FILE));
        Map<String, String> values = new TreeMap<>();
        DEFAULTS.forEach((key, value) -> {
            if (supported.contains(key)) {
                values.put(key, value);
            }
        });
        loadApplicationOptions(root, model, supported, values);
        addSettings(settings, testPass, values);
        List<String> result = new ArrayList<>(addExplicitOptions(explicit, supported, values));
        if (testPass && supported.contains(OPENAPI_ENABLED)) {
            values.put(OPENAPI_ENABLED, "false");
        }
        addStaticCompilationReport(root, testPass, values);
        if (testPass && !values.containsKey(PYTEST_PATH)) {
            pytestSitePackages(root, environment).ifPresent(sitePackages -> values.put(PYTEST_PATH, sitePackages.toString()));
        }
        values.forEach((key, value) -> result.add("-A" + key + "=" + value));
        return List.copyOf(result);
    }

    /**
     * Adds the settings that are on: a project with both off keeps its option list, and its cache hits. A
     * setting switched off removes what the application configuration gave it, and explicit options still
     * apply after it.
     */
    private static void addSettings(ProcessorSettings settings, boolean testPass, Map<String, String> values) {
        if (settings.typeCheckSwitchedOff()) {
            values.remove(ProcessorSettings.TYPE_CHECK_OPTION);
        }
        if (settings.staticCompilationSwitchedOff()) {
            values.remove(ProcessorSettings.STATIC_COMPILATION_OPTION);
            values.remove(ProcessorSettings.STATIC_COMPILATION_REPORT_OPTION);
            values.remove(ProcessorSettings.STATIC_COMPILATION_STRICT_OPTION);
        }
        if (settings.typeChecks()) {
            values.put(ProcessorSettings.TYPE_CHECK_OPTION, settings.typeCheckMode());
        }
        if (settings.compilesStatically()) {
            values.put(ProcessorSettings.STATIC_COMPILATION_OPTION, settings.staticCompilationMode());
            Path report = settings.reportDirectory(testPass);
            if (report != null) {
                values.put(ProcessorSettings.STATIC_COMPILATION_REPORT_OPTION, report.toString());
            }
            if (settings.staticCompilationStrict()) {
                values.put(ProcessorSettings.STATIC_COMPILATION_STRICT_OPTION, "true");
            }
        }
    }

    /**
     * Adds the options given as {@code name=value}, with or without {@code -A}, the last value of a
     * name winning. An OpenAPI option the visitors on the classpath do not support is dropped.
     *
     * @return The options given without a name and a value, which are passed on as they are
     */
    private static List<String> addExplicitOptions(List<String> explicit, Set<String> supported, Map<String, String> values) {
        List<String> raw = new ArrayList<>();
        for (String option : explicit == null ? List.<String>of() : explicit) {
            String normalized = option.startsWith("-A") ? option.substring(2) : option;
            int equals = normalized.indexOf('=');
            if (equals <= 0) {
                raw.add(option);
                continue;
            }
            String key = normalized.substring(0, equals);
            if (supported.contains(key) || !key.startsWith("micronaut.openapi.")) {
                values.put(key, normalized.substring(equals + 1));
            }
        }
        return raw;
    }

    /**
     * The compiler writes its decisions where the page is rendered from, next to the test reports,
     * unless an option names another directory.
     */
    private static void addStaticCompilationReport(Path root, boolean testPass, Map<String, String> values) {
        String staticCompilation = values.get(STATIC_COMPILATION);
        if (staticCompilation != null && !"off".equalsIgnoreCase(staticCompilation.trim()) && !values.containsKey(STATIC_COMPILATION_REPORT)) {
            values.put(STATIC_COMPILATION_REPORT, staticCompilationReportDirectory(root, testPass).toString());
        }
    }

    /**
     * The {@code site-packages} directory pytest is installed in, of the virtual environment the tests
     * run with: the project's {@code .venv}, or the one {@code VIRTUAL_ENV} names when the project has
     * none. The compiler rewrites the assertions of the test modules with that pytest, so that a
     * failing {@code assert} explains its operands. Nothing when pytest is not installed there.
     *
     * @param root        The project root
     * @param environment The environment variables
     * @return The directory
     */
    static Optional<Path> pytestSitePackages(Path root, Map<String, String> environment) {
        Path projectVenv = root.resolve(".venv");
        Path venv;
        if (Files.isDirectory(projectVenv)) {
            venv = projectVenv;
        } else {
            String virtualEnv = environment.get("VIRTUAL_ENV");
            if (virtualEnv == null || virtualEnv.isBlank()) {
                return Optional.empty();
            }
            venv = Path.of(virtualEnv);
        }
        List<Path> candidates = new ArrayList<>();
        // Windows virtual environments keep their packages in Lib/site-packages, POSIX ones in lib/<python>/site-packages
        candidates.add(venv.resolve("Lib").resolve("site-packages"));
        Path lib = venv.resolve("lib");
        if (Files.isDirectory(lib)) {
            try (Stream<Path> versions = Files.list(lib)) {
                versions.sorted().forEach(version -> candidates.add(version.resolve("site-packages")));
            } catch (IOException _) {
                // An unreadable environment has no pytest to rewrite the assertions with.
            }
        }
        return candidates.stream()
            .filter(sitePackages -> Files.isDirectory(sitePackages.resolve("_pytest")))
            .findFirst()
            .map(Path::toAbsolutePath);
    }

    private static Path outputDirectory(Path root) {
        return ExternalProjectLayout.isExternal(root) ? ExternalProjectLayout.outputDirectory(root) : root.resolve("__pyronaut__");
    }

    /**
     * The directory the static compilation report of a pass is written to unless an option names
     * another one: {@code reports/static-compilation} of the Pyronaut output directory, or
     * {@code reports/static-compilation-tests} for the test pass.
     *
     * @param root     The project root
     * @param testPass Whether the options are those of the test pass
     * @return The directory
     */
    static Path staticCompilationReportDirectory(Path root, boolean testPass) {
        return outputDirectory(root).resolve(REPORTS_DIR).resolve(testPass ? STATIC_COMPILATION_TEST_REPORT_DIR : STATIC_COMPILATION_REPORT_DIR);
    }

    /**
     * @param options The resolved options of a pass
     * @return The directory the static compilation report is written to, or {@code null} when the pass writes none
     */
    static Path staticCompilationReport(List<String> options) {
        return StaticCompilationReportPage.reportDirectory(options);
    }

    private static Set<String> readSupported(Path cacheFile) {
        Properties properties = new Properties();
        if (Files.isRegularFile(cacheFile)) {
            try (var reader = Files.newBufferedReader(cacheFile, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (IOException _) {
                // A missing or unreadable cache simply means no discovered options.
            }
        }
        String value = properties.getProperty("options", "");
        Set<String> result = new LinkedHashSet<>();
        for (String option : value.split(",")) {
            if (!option.isBlank()) {
                result.add(option.trim());
            }
        }
        return result;
    }

    private static Path applicationToml(Path root, PyprojectModel model) {
        String resources = model == null || model.pyronaut() == null || model.pyronaut().sources() == null
            ? "src/main/resources" : model.pyronaut().sources().resources();
        Path path = Path.of(resources);
        return (path.isAbsolute() ? path : root.resolve(path)).normalize().resolve("application.toml");
    }

    private static void loadApplicationOptions(Path root,
                                                PyprojectModel model,
                                                Set<String> supported,
                                                Map<String, String> values) {
        if (supported.isEmpty()) {
            return;
        }
        Path resources = applicationToml(root, model).getParent();
        if (!Files.isDirectory(resources)) {
            return;
        }
        try {
            URL url = resources.toUri().toURL();
            try (URLClassLoader loader = new URLClassLoader(new URL[]{url}, ProcessorOptions.class.getClassLoader());
                 io.micronaut.context.ApplicationContext context = io.micronaut.context.ApplicationContext.builder(loader)
                     .deduceEnvironment(false)
                     .deducePackage(false)
                     .exclude("io.micronaut.logging.*")
                     .build()) {
                context.getEnvironment().start();
                for (String key : supported) {
                    context.getProperty(key, Object.class).ifPresent(value -> values.put(key, scalar(value)));
                }
            }
        } catch (Exception e) {
            System.err.println("Unable to load application configuration from " + resources + ": " + e.getMessage());
        }
    }

    private static String scalar(Object value) {
        if (value instanceof Iterable<?> iterable) {
            List<String> values = new ArrayList<>();
            iterable.forEach(item -> values.add(scalar(item)));
            return String.join(",", values);
        }
        return String.valueOf(value);
    }

    /**
     * The type checking and static compilation settings of a run, resolved from the flags and the
     * project model. They travel as {@code -A} options, so the processor source cache fingerprints
     * them without further work: switching a mode on or off re-processes the sources.
     *
     * @param typeCheckMode           off, warn or error
     * @param staticCompilationMode   off, annotated or all
     * @param staticCompilationReport the report directory, given a sub-directory per pass
     * @param staticCompilationStrict whether an unhonoured CompileStatic fails the build
     * @param typeCheckSwitchedOff whether type checking was switched off, not merely left unset
     * @param staticCompilationSwitchedOff whether static compilation was switched off, not merely left unset
     */
    record ProcessorSettings(String typeCheckMode,
                             String staticCompilationMode,
                             Path staticCompilationReport,
                             boolean staticCompilationStrict,
                             boolean typeCheckSwitchedOff,
                             boolean staticCompilationSwitchedOff) {
        static final ProcessorSettings DEFAULT = new ProcessorSettings("off", "off", null, false);
        static final String TYPE_CHECK_OPTION = "micronaut.python.typecheck";
        static final String STATIC_COMPILATION_OPTION = "micronaut.python.compile.static";
        static final String STATIC_COMPILATION_REPORT_OPTION = "micronaut.python.compile.static.report";
        static final String STATIC_COMPILATION_STRICT_OPTION = "micronaut.python.compile.static.strict";

        ProcessorSettings(String typeCheckMode, String staticCompilationMode, Path staticCompilationReport, boolean staticCompilationStrict) {
            this(typeCheckMode, staticCompilationMode, staticCompilationReport, staticCompilationStrict, false, false);
        }

        /**
         * The settings a pass runs with, read from its resolved options, where an explicit option or the
         * application configuration may have changed a flag's setting.
         *
         * @param options The pass's options, as {@link ProcessorOptions#resolve} returns them
         * @return The settings, whose report directory is the pass's own
         */
        static ProcessorSettings ofPass(List<String> options) {
            Map<String, String> values = new TreeMap<>();
            for (String option : options) {
                int equals = option.indexOf('=');
                if (option.startsWith("-A") && equals > 2) {
                    values.put(option.substring(2, equals), option.substring(equals + 1));
                }
            }
            String report = values.get(STATIC_COMPILATION_REPORT_OPTION);
            return new ProcessorSettings(
                values.getOrDefault(TYPE_CHECK_OPTION, "off"),
                values.getOrDefault(STATIC_COMPILATION_OPTION, "off"),
                report == null || report.isBlank() ? null : Path.of(report).toAbsolutePath().normalize(),
                Boolean.parseBoolean(values.get(STATIC_COMPILATION_STRICT_OPTION))
            );
        }

        boolean typeChecks() {
            return !"off".equals(typeCheckMode);
        }

        boolean compilesStatically() {
            return !"off".equals(staticCompilationMode);
        }

        /**
         * @return The settings a pass runs with, for the console, or {@code null} when both are off
         */
        String describe() {
            List<String> parts = new ArrayList<>();
            if (typeChecks()) {
                parts.add("type-check " + typeCheckMode);
            }
            if (compilesStatically()) {
                parts.add("static " + staticCompilationMode + (staticCompilationStrict ? " (strict)" : ""));
            }
            return parts.isEmpty() ? null : String.join(" · ", parts);
        }

        /**
         * @return The report directory of a pass's settings, as {@link #ofPass} reads it, or {@code null} when
         *     nothing is compiled
         */
        Path passReportDirectory() {
            return compilesStatically() ? staticCompilationReport : null;
        }

        /**
         * @param testPass Whether the test pass is meant
         * @return The report directory of the pass, or {@code null} when nothing is compiled
         */
        Path reportDirectory(boolean testPass) {
            return compilesStatically() && staticCompilationReport != null
                ? staticCompilationReport.resolve(testPass ? "test" : "main").toAbsolutePath().normalize()
                : null;
        }
    }
}
