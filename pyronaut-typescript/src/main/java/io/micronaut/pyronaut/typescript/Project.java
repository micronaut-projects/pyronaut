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

import io.micronaut.json.tree.JsonNode;
import io.micronaut.pyronaut.config.model.ProjectModel;
import io.micronaut.pyronaut.config.model.ProjectModelException;
import io.micronaut.pyronaut.config.model.ProjectModelReader;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A TypeScript project: its {@code package.json}, and where its sources and outputs are.
 *
 * <p>What a Python project says in the {@code [tool.pyronaut]} tables of its {@code pyproject.toml}, a TypeScript
 * project says in the {@code "micronaut"} field of its {@code package.json}: the settings every project has and those of
 * TypeScript, written as JSON is, in camel case, and none of those of Python. The reader of the project model reads the file as the kind it is, so everything that takes that
 * model serves both, and an error names a setting as the {@code package.json} has it.</p>
 *
 * @param directory       the directory of the project
 * @param name            the name of the package
 * @param version         the version of the package
 * @param npmDependencies the names of the npm packages the application needs when it runs
 * @param npmDevelopment  the names of the npm packages it needs to be built and tested
 * @param sources         the directory of the TypeScript sources of the application
 * @param tests           the directory of the test files
 * @param model           the settings of the project
 */
record Project(Path directory, String name, String version, List<String> npmDependencies, List<String> npmDevelopment, Path sources, Path tests, ProjectModel model) {

    static final String FILE_NAME = "package.json";
    static final String FIELD = "micronaut";
    static final String MAIN_CLASS = "io.micronaut.context.typescript.TypeScriptApplication";
    // what the tool keeps of a project, beside node_modules as npm keeps what it installs
    private static final String STATE = ".micronaut";
    // the names npm gives Windows and 64-bit ARM in the names of the packages of a platform
    private static final String WINDOWS = "win32";
    private static final String ARM64 = "arm64";
    // a name something is imported by: from "name", import "name", import("name") and require("name")
    // the words after which a slash starts a regular expression rather than divides
    private static final Set<String> EXPRESSION_KEYWORDS = Set.of("return", "typeof", "instanceof", "in", "of", "new",
        "delete", "void", "throw", "case", "do", "else", "yield", "await");
    private static final Pattern IMPORTED = Pattern.compile("(?:\\bfrom\\s*|\\bimport\\s*(?:\\(\\s*)?|\\brequire\\s*\\(\\s*)([\"'])([^\"'\\n]+)\\1");
    // an import or an export of types, which loads nothing when the application runs
    private static final Pattern TYPES_ONLY = Pattern.compile("\\b(?:import|export)\\s+type\\s+(?!from\\b)[^;\"']*?\\bfrom\\s*([\"'])[^\"'\\n]+\\1");
    private static final Pattern SOURCE = Pattern.compile(".*\\.[cm]?[jt]sx?");

    /**
     * @param directory the directory of a project
     * @return the project
     * @throws IOException if its package.json cannot be read
     */
    static Project load(Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Path file = root.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("No " + FILE_NAME + " in " + root);
        }
        Object read;
        try {
            read = Json.parse(Files.readString(file));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(file + ": " + e.getMessage());
        }
        if (!(read instanceof Map<?, ?> packageJson)) {
            throw new IllegalArgumentException(file + " is not a JSON object");
        }
        if (!(packageJson.get(FIELD) instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(file + " has no \"" + FIELD + "\" field: it names the Micronaut platform and the Java dependencies of the project");
        }
        ProjectModel model;
        try {
            model = new ProjectModelReader(TypeScriptProject.PACKAGE_JSON).readTree(JsonNode.from(packageJson));
        } catch (ProjectModelException e) {
            throw new IllegalArgumentException(file + ": " + e.getMessage(), e);
        }
        TypeScriptProject.Settings typescript = model.settings().language(TypeScriptProject.Settings.class);
        Path sources = root.resolve(text(typescript.sources(), "src")).normalize();
        Path tests = root.resolve(text(typescript.testSources(), "test")).normalize();
        // The tests are compiled apart from the application and against it, and a test file among the sources of the
        // application is left out of it: a directory that held both would be in the application and out of it.
        if (sources.startsWith(tests) || tests.startsWith(sources)) {
            throw new IllegalArgumentException(file + ": the tests are in a directory of their own, and \"sources\" of the \"" + FIELD + "\" field has \"typescript\": \""
                + typescript.sources() + "\" and \"typescriptTest\": \"" + typescript.testSources() + "\", of which one is in the other");
        }
        return new Project(root, text(packageJson.get("name"), root.getFileName() == null ? "application" : root.getFileName().toString()), text(packageJson.get("version"), "0.0.0"),
            names(packageJson.get("dependencies")), names(packageJson.get("devDependencies")), sources, tests, model);
    }

    private static String text(Object value, String otherwise) {
        return value instanceof String text && !text.isBlank() ? text : otherwise;
    }

    // The names of the packages a description depends on: a name npm installs no package under is none, and is not
    // to lead out of a node_modules
    private static List<String> names(Object dependencies) {
        List<String> names = new ArrayList<>();
        if (dependencies instanceof Map<?, ?> named) {
            named.keySet().stream().map(String::valueOf).filter(NodeModules::isPackageName).forEach(names::add);
        }
        return List.copyOf(names);
    }

    /**
     * The npm packages the tests need when they run: those the application needs, and of the development
     * dependencies the ones a source or a test file imports. The other development dependencies are tools, the
     * compiler and this command among them, which nothing loads into the application.
     *
     * @return the names of the packages, those of the application first
     * @throws IOException if a source cannot be read
     */
    List<String> testPackages() throws IOException {
        Set<String> packages = new LinkedHashSet<>(npmDependencies);
        Set<String> imported = new LinkedHashSet<>();
        for (Path root : new LinkedHashSet<>(List.of(sources, tests))) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            for (Path file : SourceFiles.list(root)) {
                if (SOURCE.matcher(file.getFileName().toString()).matches()) {
                    try {
                        imported.addAll(imports(Files.readString(file)));
                    } catch (NoSuchFileException _) {
                        // removed since it was listed, as an edit under --watch may: it imports nothing any more
                    }
                }
            }
        }
        for (String name : npmDevelopment) {
            if (imported.contains(name)) {
                packages.add(name);
            }
        }
        return List.copyOf(packages);
    }

    /**
     * @param source the text of a source file
     * @return the packages it loads when it runs: what a comment names is nothing it imports, and neither is an
     *     import of types
     */
    static Set<String> imports(String source) {
        Set<String> imported = new LinkedHashSet<>();
        Matcher matcher = IMPORTED.matcher(TYPES_ONLY.matcher(uncommented(source)).replaceAll(" "));
        while (matcher.find()) {
            String name = packageOf(matcher.group(2));
            if (name != null) {
                imported.add(name);
            }
        }
        return imported;
    }

    // The text of a source without its comments, nor the text of its templates. A string is kept whole, so that what
    // looks like a comment in it ends nothing: a URL, for one. What a template interpolates is code, and is kept.
    private static String uncommented(String source) {
        StringBuilder text = new StringBuilder(source.length());
        code(source, 0, false, text);
        return text.toString();
    }

    // Copies the code from the position on, up to the end of the source or, in an interpolation, up to the brace that
    // closes it; returns where it stopped
    private static int code(String source, int from, boolean interpolated, StringBuilder text) {
        int depth = 0;
        int at = from;
        while (at < source.length()) {
            char c = source.charAt(at);
            if (c == '}' && interpolated && depth == 0) {
                return at;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
            at = token(source, at, text);
        }
        return at;
    }

    // Copies what starts at the position: a string whole, a template as its interpolations, a comment as nothing, or
    // a space where it stands between two words, a regular expression as a space, and any other character as it is;
    // returns where that ends
    private static int token(String source, int at, StringBuilder text) {
        char c = source.charAt(at);
        if (c == '"' || c == '\'') {
            int end = quotedEnd(source, at);
            text.append(source, at, end);
            return end;
        }
        if (c == '`') {
            return template(source, at, text);
        }
        int commentEnd = commentEnd(source, at);
        if (commentEnd < 0) {
            // what a regular expression holds is neither code nor an import: a brace in it closes no interpolation
            int regexEnd = c == '/' ? regexEnd(source, at) : -1;
            if (regexEnd > 0) {
                text.append(' ');
                return regexEnd;
            }
            text.append(c);
            return at + 1;
        }
        if (source.charAt(at + 1) == '*') {
            text.append(' ');
        }
        return commentEnd;
    }

    // Copies a template: its text as spaces, as nothing it says is imported, and what it interpolates as code; returns
    // where it ends, past its closing quote or at the end of the source
    private static int template(String source, int at, StringBuilder text) {
        // a template with nothing interpolated that is what import() or require() is called with names a module, as
        // a string does: it is copied as one
        int plainEnd = plainTemplateEnd(source, at);
        if (plainEnd > 0 && calledWith(text)) {
            text.append('"').append(source, at + 1, plainEnd).append('"');
            return plainEnd + 1;
        }
        text.append('`');
        int length = source.length();
        int end = at + 1;
        while (end < length && source.charAt(end) != '`') {
            if (source.startsWith("${", end)) {
                text.append("${");
                end = code(source, end + 2, true, text);
                if (end < length) {
                    text.append('}');
                    end++;
                }
            } else {
                text.append(' ');
                end += source.charAt(end) == '\\' ? 2 : 1;
            }
        }
        if (end < length) {
            text.append('`');
        }
        return Math.min(end + 1, length);
    }

    // Whether what was copied ends with a call of import() or require() that is open for its argument, whatever
    // space is between them
    private static boolean calledWith(CharSequence text) {
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        if (end == 0 || text.charAt(end - 1) != '(') {
            return false;
        }
        end--;
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return endsWithWord(text, end, "import") || endsWithWord(text, end, "require");
    }

    // Whether the text ends at the position with the word, which no letter of a name comes before
    private static boolean endsWithWord(CharSequence text, int end, String word) {
        int start = end - word.length();
        if (start < 0 || !text.subSequence(start, end).toString().equals(word)) {
            return false;
        }
        return start == 0 || !Character.isJavaIdentifierPart(text.charAt(start - 1));
    }

    // Where the template that starts at the position closes, where it holds text alone, on one line, with nothing a
    // string of double quotes would read otherwise; -1 where it holds more
    private static int plainTemplateEnd(String source, int at) {
        for (int end = at + 1; end < source.length(); end++) {
            char c = source.charAt(end);
            if (c == '`') {
                return end > at + 1 ? end : -1;
            }
            if (c == '\\' || c == '"' || c == '\'' || c == '\n' || c == '\r' || c == '$' && source.startsWith("${", end)) {
                return -1;
            }
        }
        return -1;
    }

    // Where the comment that starts at the position ends: at the end of its line for a line comment, past its close
    // for a block comment, or at the end of the source; -1 where no comment starts there
    private static int commentEnd(String source, int at) {
        if (source.charAt(at) != '/' || at + 1 >= source.length()) {
            return -1;
        }
        char next = source.charAt(at + 1);
        if (next == '/') {
            int end = source.indexOf('\n', at);
            return end < 0 ? source.length() : end;
        }
        if (next == '*') {
            int end = source.indexOf("*/", at + 2);
            return end < 0 ? source.length() : end + 2;
        }
        return -1;
    }

    // Where the regular expression that starts at the slash ends, past its flags; -1 where the slash divides, after
    // a value, or where the line ends before the expression does
    private static int regexEnd(String source, int at) {
        if (!startsExpression(source, at)) {
            return -1;
        }
        boolean inClass = false;
        int end = at + 1;
        while (end < source.length()) {
            char c = source.charAt(end);
            if (c == '\n') {
                return -1;
            }
            if (c == '\\') {
                end += 2;
                continue;
            }
            if (c == '[') {
                inClass = true;
            } else if (c == ']') {
                inClass = false;
            } else if (c == '/' && !inClass) {
                end++;
                while (end < source.length() && Character.isLetter(source.charAt(end))) {
                    end++;
                }
                return end;
            }
            end++;
        }
        return -1;
    }

    // Whether what is before the position leaves room for a value rather than follows one: an operator, an opening
    // bracket, a separator, the start of the source, or a word such as return after which an expression comes. An
    // increment or a decrement is none of them: before a slash it follows the value it changes, as in count++ / 2.
    // A run of plus signs is read as JavaScript reads it, two at a time: one left over, as in count+++/x/, is an
    // operator, and the slash after it starts a regular expression.
    private static boolean startsExpression(String source, int at) {
        int before = at - 1;
        while (before >= 0 && Character.isWhitespace(source.charAt(before))) {
            before--;
        }
        if (before < 0) {
            return true;
        }
        char c = source.charAt(before);
        if (c == '+' || c == '-') {
            int run = 1;
            while (before - run >= 0 && source.charAt(before - run) == c) {
                run++;
            }
            if (run % 2 == 0) {
                return false;
            }
        }
        if ("(,=:[!&|?{};+-*%<>~^".indexOf(c) >= 0) {
            return true;
        }
        if (!Character.isJavaIdentifierPart(c)) {
            return false;
        }
        int start = before;
        while (start > 0 && Character.isJavaIdentifierPart(source.charAt(start - 1))) {
            start--;
        }
        return EXPRESSION_KEYWORDS.contains(source.substring(start, before + 1));
    }

    // Where the string that starts at the quote ends: past its closing quote, at the end of its line where it is not
    // closed, or at the end of the source
    private static int quotedEnd(String source, int at) {
        char quote = source.charAt(at);
        int length = source.length();
        int end = at + 1;
        while (end < length && source.charAt(end) != quote && source.charAt(end) != '\n') {
            end += source.charAt(end) == '\\' ? 2 : 1;
        }
        return Math.min(end + 1, length);
    }

    /**
     * @param names the names of npm packages
     * @return those packages and what is installed for them: what each depends on, and so on
     * @throws IOException if the description of a package cannot be read
     */
    Set<String> installedFor(List<String> names) throws IOException {
        Set<String> reached = new LinkedHashSet<>();
        Deque<String> next = new ArrayDeque<>(names);
        while (!next.isEmpty()) {
            String name = next.poll();
            Path description = nodeModules().resolve(name).resolve(FILE_NAME);
            if (!reached.add(name) || !Files.isRegularFile(description)) {
                continue;
            }
            try {
                if (Json.parse(Files.readString(description)) instanceof Map<?, ?> described) {
                    for (String kind : List.of("dependencies", "optionalDependencies", "peerDependencies")) {
                        next.addAll(names(described.get(kind)));
                    }
                }
            } catch (IllegalArgumentException _) {
                // a description that is no JSON names nothing
            }
        }
        return reached;
    }

    /**
     * @return the name of the jar of the application: the name of the package and its version, of which nothing is
     *     kept that would name another directory than the one the jar is written into
     */
    String jarName() {
        return fileName(name.startsWith("@") ? name.substring(1) : name) + "-" + fileName(version) + ".jar";
    }

    private static String fileName(String text) {
        String named = text.replaceAll("[^A-Za-z0-9._+-]", "-");
        return named.chars().allMatch(c -> c == '.') ? "-" : named;
    }

    /**
     * @return what a command that runs has to be started again for when it changes: the dependencies and the
     *     settings, and not the scripts of the file or how it is laid out
     */
    String described() {
        return String.join("\n", name, version, npmDependencies.toString(), npmDevelopment.toString(), sources.toString(), tests.toString(), String.valueOf(model));
    }

    /**
     * @return the directories of resources of the application that exist: its own, and those the project adds
     */
    List<Path> resourceRoots() {
        return roots(resources(), model.settings().sources().additionalResources());
    }

    /**
     * @return whether the project has test resources: the command then starts their server for development mode and
     *     for the tests
     */
    boolean testResources() {
        ProjectModel.TestResources configured = model.settings().testResources();
        return configured != null && Boolean.TRUE.equals(configured.enabled());
    }

    /**
     * @return the directories of resources of the tests that exist
     */
    List<Path> testResourceRoots() {
        return roots(testResourcesDirectory(), model.settings().sources().additionalTestResources());
    }

    // a blank directory of the project is its default one, as resources() and testResourcesDirectory() read it, and a
    // blank one it adds is none: it would put the whole of the project on the class path
    private List<Path> roots(Path first, List<String> others) {
        List<Path> roots = new ArrayList<>();
        List<Path> named = new ArrayList<>();
        named.add(first);
        if (others != null) {
            others.stream().filter(name -> name != null && !name.isBlank()).forEach(name -> named.add(directory.resolve(name)));
        }
        for (Path name : named) {
            Path root = name.normalize();
            if (Files.isDirectory(root) && !roots.contains(root)) {
                roots.add(root);
            }
        }
        return roots;
    }

    // The package a name is imported from, where it is one: not a file of the project, and not a module of the run time
    private static String packageOf(String imported) {
        if (imported.startsWith(".") || imported.startsWith("/") || imported.contains(":")) {
            return null;
        }
        String[] parts = imported.split("/");
        if (imported.startsWith("@")) {
            return parts.length < 2 ? null : parts[0] + "/" + parts[1];
        }
        return parts[0];
    }

    Path state() {
        return directory.resolve(STATE);
    }

    /**
     * @return the directory that has the npm packages of the project: its own {@code node_modules}, or that of the
     *     workspace the project is a package of, or one the command keeps that joins the two
     */
    Path nodeModules() {
        return NodeModules.of(directory, state());
    }

    /**
     * @return how the project is packaged where a build is not told otherwise: {@code fat-jar}, {@code library},
     *     {@code docker-jvm} or {@code native}
     */
    String format() {
        return model.settings().packaging().format().value();
    }

    /**
     * @return what the project file says of the JVM and of a container image
     */
    TypeScriptProject.Settings typescript() {
        return model.settings().language(TypeScriptProject.Settings.class);
    }

    /**
     * @return whether the project is a library: its beans are for the applications that depend on it, and it is
     *     packaged as a jar of its own classes
     */
    boolean library() {
        return model.settings().packaging().format().equals(TypeScriptProject.LIBRARY);
    }

    /**
     * The arguments of the compile tool that are the same for a build and for the launcher of development mode,
     * which passes them on: the compiler and the npm packages. For the application also where its tests are, which
     * has the tool leave a test file among its sources out and say so.
     *
     * @param application whether the sources are the application's, not those of its tests
     * @return the arguments
     */
    List<String> compilerOptions(boolean application) {
        return compilerOptions(application, application ? processorOptions() : List.of());
    }

    /**
     * @param application      whether the sources are the application's, not those of its tests
     * @param processorOptions the options of the processors, as the configuration was read for this compile
     * @return the arguments
     */
    List<String> compilerOptions(boolean application, List<String> processorOptions) {
        List<String> arguments = new ArrayList<>(List.of("--tsc", tsc().toString()));
        arguments.addAll(sourceOptions(application, processorOptions));
        return arguments;
    }

    /**
     * @param application whether the sources are the application's, not those of its tests
     * @return the arguments of the compile tool that say what the sources are compiled with and as, beside the
     *     compiler
     */
    List<String> sourceOptions(boolean application) {
        return sourceOptions(application, application ? processorOptions() : List.of());
    }

    // what the configuration switches on for the processors, as it is now
    private List<String> processorOptions() {
        try {
            return ProcessorOptions.of(resourceRoots());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * @param application      whether the sources are the application's, not those of its tests
     * @param processorOptions the options of the processors, as the configuration was read for this compile
     * @return the arguments of the compile tool that say what the sources are compiled with and as, beside the
     *     compiler
     */
    List<String> sourceOptions(boolean application, List<String> processorOptions) {
        List<String> arguments = new ArrayList<>();
        if (Files.isDirectory(nodeModules())) {
            arguments.addAll(List.of("--node-modules", nodeModules().toString()));
        }
        if (application) {
            arguments.addAll(List.of("--tests-in", tests.toString()));
            // what the configuration switches on, for a processor that reads it as the application is built
            arguments.addAll(processorOptions);
            Path client = clientDirectory();
            if (client != null) {
                // where the front end keeps the client the build writes from the routes, for a page to import
                arguments.add("-Amicronaut.http.browser.client.directory=" + client);
            }
        }
        if (application && library()) {
            // what depends on the library imports its sources by the name of the package
            arguments.addAll(List.of("--name", name));
        }
        return arguments;
    }

    /**
     * @return the directory of the configuration and other resources of the application, where the project has one
     */
    Path resources() {
        return directory.resolve(text(model.settings().sources().resources(), "resources"));
    }

    /**
     * @return the directory of the resources of the tests, which the tests find before those of the application
     */
    Path testResourcesDirectory() {
        return directory.resolve(text(model.settings().sources().testResources(), "test-resources"));
    }

    /**
     * @param kind {@code main}, {@code test}, or what development mode compiles into
     * @return the class output of that kind
     */
    Path classes(String kind) {
        return state().resolve("classes").resolve(kind);
    }

    Path work(String kind) {
        return state().resolve("work").resolve(kind);
    }

    /**
     * @param kind {@code main} or {@code test}
     * @return where the modules of the npm packages are written for the run time to load
     */
    Path npmModules(String kind) {
        return state().resolve("npm").resolve(kind);
    }

    /**
     * @param scope the name of a scope
     * @return the file that lists the jars of sources of the scope, a path on each line
     */
    Path sourcesFile(String scope) {
        return state().resolve("resolved").resolve(scope + ".sources");
    }

    /**
     * @param scope the name of a scope
     * @return the file that lists the class path of the scope, a path on each line
     */
    Path classpathFile(String scope) {
        return state().resolve("resolved").resolve(scope + ".classpath");
    }

    /**
     * @return the directory of the front end of the project, or null where it names none
     */
    Path web() {
        String web = typescript().webDirectory();
        return web == null || web.isBlank() ? null : directory.resolve(web).normalize();
    }

    /**
     * @return the directory the build writes the client for the browser to: the one the project names, or else the
     *     directory {@code generated} of its front end, or null where it has neither
     */
    Path clientDirectory() {
        String client = typescript().clientDirectory();
        if (client != null && !client.isBlank()) {
            return directory.resolve(client).normalize();
        }
        Path web = web();
        return web == null ? null : web.resolve("generated");
    }

    /**
     * @return the directory the bundles of the front end are written to for a build, which is one of the resources
     *     of the application where the project has a front end
     */
    Path webOutput() {
        return webOutput(false);
    }

    /**
     * @param development whether the bundles are those of development mode and the tests, which a build never
     *     packages: esbuild of development mode writes them again while a build may run
     * @return the directory the bundles of the front end are written to
     */
    Path webOutput(boolean development) {
        return state().resolve(development ? "web-dev" : "web");
    }

    /**
     * @return the executable of esbuild, of the package of the platform that the package esbuild installs
     */
    Path esbuild() {
        String platform = platformOf(System.getProperty("os.name", ""));
        Path installed = nodeModules().resolve("@esbuild").resolve(platform + "-" + cpuOf(System.getProperty("os.arch", "")));
        Path executable = platform.equals(WINDOWS) ? installed.resolve("esbuild.exe") : installed.resolve("bin").resolve("esbuild");
        if (!Files.isRegularFile(executable)) {
            throw new IllegalStateException("The front end is bundled with esbuild, which is not installed: " + executable
                + " is missing. Run `npm install --save-dev esbuild`");
        }
        return executable;
    }

    /**
     * @return the tsc executable of the typescript package the project has installed
     */
    Path tsc() {
        String configured = System.getenv("MICRONAUT_TYPESCRIPT_TSC");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        String platform = platformOf(System.getProperty("os.name", ""));
        Path executable = nodeModules().resolve("@typescript").resolve("typescript-" + platform + "-" + cpuOf(System.getProperty("os.arch", ""))).resolve("lib")
            .resolve(platform.equals(WINDOWS) ? "tsc.exe" : "tsc");
        if (!Files.isRegularFile(executable)) {
            throw new IllegalStateException("The TypeScript compiler is not installed: " + executable + " is missing. Run `npm install`; the project needs the typescript package among its devDependencies.");
        }
        return executable;
    }

    /**
     * @param osName the name of an operating system, as the system property {@code os.name} gives it
     * @return its name in the names of the npm packages of a platform, as those of esbuild and of the TypeScript
     *     compiler: {@code darwin}, {@code win32} or {@code linux}
     */
    static String platformOf(String osName) {
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            return "darwin";
        }
        return os.contains("win") ? WINDOWS : "linux";
    }

    /**
     * @param arch the architecture of a machine, as the system property {@code os.arch} gives it
     * @return its name in the names of the npm packages of a platform: {@code arm64} or {@code x64}
     */
    static String cpuOf(String arch) {
        return arch.equals("aarch64") || arch.equals(ARM64) ? ARM64 : "x64";
    }
}
