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
package io.micronaut.pyronaut.install;

import io.micronaut.pyronaut.config.model.PyronautHome;
import io.micronaut.pyronaut.config.model.python.PythonSettings;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.classfile.ClassFile;
import java.lang.constant.ConstantDescs;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Attributes;
import java.lang.classfile.MethodSignature;
import java.lang.classfile.Signature;
import java.lang.classfile.attribute.MethodParametersAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.constant.ClassDesc;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.lang.reflect.AccessFlag;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipException;

/**
 * Generates best-effort Python stub files from resolved Java classpath entries.
 */
@SuppressWarnings({"checkstyle:DeclarationOrder", "checkstyle:InnerTypeLast", "checkstyle:FileLength"})
final class PythonIdeStubGenerator {
    static final String STUBS_DIR_NAME = "ide-stubs";
    static final String STATE_FILE_NAME = ".python-ide-stubs.state";
    static final String GENERATED_MARKER_FILE_NAME = ".generated";
    private static final String GENERATOR_VERSION = "27";
    private static final String PACKAGE_PLACEHOLDER = "from __future__ import annotations\n";
    private static final String JAVA_MODULE_STUB = """
        from __future__ import annotations

        from typing import Any

        def type(name: str) -> Any: ...
        def instanceof(value: Any, java_type: Any) -> bool: ...
        def is_type(value: Any) -> bool: ...
        def is_function(value: Any) -> bool: ...
        def is_object(value: Any) -> bool: ...
        def is_symbol(value: Any) -> bool: ...
        def add_to_classpath(*paths: str) -> None: ...
        def __getattr__(name: str) -> Any: ...
        """;
    // java.util.Optional as Python receives it: an object, never None, whose value the Java methods return.
    // GraalPy passes arguments to Java methods by position only, and Optional has no public constructor.
    private static final String JAVA_UTIL_MODULE_STUB = """
        from __future__ import annotations

        from typing import Any, Callable, Generic, NoReturn, TypeVar

        _T = TypeVar("_T")
        _U = TypeVar("_U")

        class Optional(Generic[_T]):
            def __init__(self, no_public_constructor: NoReturn, /) -> None: ...
            @staticmethod
            def empty() -> Optional[Any]: ...
            @staticmethod
            def of(value: _U, /) -> Optional[_U]: ...
            @staticmethod
            def ofNullable(value: _U | None, /) -> Optional[_U]: ...
            def get(self) -> _T: ...
            def orElseThrow(self, exception_supplier: Callable[[], BaseException] = ..., /) -> _T: ...
            def orElse(self, other: _U, /) -> _T | _U: ...
            def orElseGet(self, supplier: Callable[[], _U], /) -> _T | _U: ...
            def isPresent(self) -> bool: ...
            def isEmpty(self) -> bool: ...
            def ifPresent(self, action: Callable[[_T], Any], /) -> None: ...
            def ifPresentOrElse(self, action: Callable[[_T], Any], empty_action: Callable[[], Any], /) -> None: ...
            def map(self, mapper: Callable[[_T], _U | None], /) -> Optional[_U]: ...
            def flatMap(self, mapper: Callable[[_T], Optional[_U]], /) -> Optional[_U]: ...
            def filter(self, predicate: Callable[[_T], bool], /) -> Optional[_T]: ...
            def stream(self) -> Any: ...
            def equals(self, obj: object, /) -> bool: ...
            def hashCode(self) -> int: ...
            def toString(self) -> str: ...

        def __getattr__(name: str) -> Any: ...
        """;
    // the name a generated stub gives java.util.Optional, unless a generated type has it
    private static final String JAVA_OPTIONAL_ALIAS = "_JavaOptional";
    private static final String SHARED_CACHE_DIR_PROPERTY = "pyronaut.ide-stubs.cache-dir";
    private static final String SHARED_CACHE_DIR_NAME = "ide-stubs";
    private static final String VFS_PYTHON_SOURCE_PREFIX = "META-INF/GRAALPY-VFS/micronaut-application/src/";

    private static final String MICRONAUT_JAVA_PACKAGE = "io.micronaut";
    /**
     * The one character Java's Unicode identifier classes accept that Python's ({@code XID_Start} and
     * {@code XID_Continue}) do not: U+2E2F VERTICAL TILDE, a letter that UAX #31 leaves out as pattern syntax.
     */
    private static final char VERTICAL_TILDE = '\u2E2F';
    private static final String JAVA_ITERABLE = "java/lang/Iterable";
    private static final String JAVA_COLLECTION = "java/util/Collection";
    private static final String JAVA_LIST = "java/util/List";
    private static final String JAVA_SET = "java/util/Set";
    private static final String RETURNS = ") -> ";
    private static final String RETURNS_NONE = ") -> None";
    /**
     * The Java bases a signature renders as a Python builtin (see {@code renderSignature}).
     */
    private static final Set<String> BUILTIN_BASES = Set.of(
        JAVA_LIST, JAVA_COLLECTION, JAVA_SET, JAVA_ITERABLE, "java/util/Map",
        "java/lang/String", "java/lang/CharSequence"
    );
    private static final String JAKARTA_JAVA_PACKAGE = "jakarta";
    private static final List<PackageMapping> SUPPORTED_PACKAGE_MAPPINGS = List.of(
        new PackageMapping(MICRONAUT_JAVA_PACKAGE, "micronaut"),
        new PackageMapping(JAKARTA_JAVA_PACKAGE, JAKARTA_JAVA_PACKAGE)
    );
    private static final Set<String> EXCLUDED_PACKAGE_SEGMENTS = Set.of(".internal.", ".impl.");
    private static final String INTERNAL_ANNOTATION_NAME = "io.micronaut.core.annotation.Internal";
    private static final Pattern SYNTHETIC_PARAMETER_NAME = Pattern.compile("arg\\d*");
    /**
     * The return annotation of an annotation called with its members ({@code Get("/x")}, {@code Header()}): the
     * {@code _M} type variable of {@link #ANNOTATION_MARKER_DECLARATIONS}, which type checkers solve from the type the
     * call is expected to have. As the default of a parameter or module attribute it marks
     * ({@code content_type: str = Header()}) the call takes that type, and as a decorator, where nothing is expected,
     * it takes the default of the variable, an annotation that returns what it decorates with its type intact.
     */
    private static final String ANNOTATION_CALL_RETURN = " -> _M";
    /**
     * The body of a stub that declares a signature only.
     */
    private static final String ELLIPSIS_BODY = ": ...\n";
    private static final String LIST_OPEN = "list[";
    private static final String TYPE_OPEN = "type[";
    private static final String DEF = "    def ";
    /**
     * Starts a class statement.
     */
    private static final String CLASS_KEYWORD = "class ";
    /**
     * The body of a class that declares nothing.
     */
    private static final String EMPTY_CLASS_BODY = "    ...\n";
    /**
     * Declares the {@code _M} return type variable of an annotation call and its default, the protocol of an applied
     * annotation, which joins another with {@code &} ({@code NotBlank() & Size(max=50)}), from any package: each stub
     * declares its own protocol, so the other side is not typed by it.
     */
    private static final String ANNOTATION_MARKER_DECLARATIONS = """
        class _Annotation(Protocol):
            \"""An annotation, applied with @ or as the default value of the parameter or attribute it marks.\"""
            def __call__(self, target: _T, /) -> _T: ...
            def __and__(self, other: object, /) -> _M: ...

        _M = _TypeVarWithDefault("_M", default=_Annotation)
        """;
    // Python rejects every binding of this name: "cannot assign to __debug__"
    private static final String PYTHON_DEBUG_CONSTANT = "__debug__";
    private static final Set<String> PYTHON_KEYWORDS = Set.of(
        "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class", "continue", "def", "del",
        "elif", "else", "except", "finally", "for", "from", "global", "if", "import", "in", "is", "lambda", "nonlocal",
        "not", "or", "pass", "raise", "return", "try", "while", "with", "yield"
    );

    /**
     * The binary names of the types named like a keyword whose escaped name is another type's own, in the same
     * package or enclosing type ({@code None} beside {@code None_}), while stubs are written: the literal name is
     * the type's, so the keyword type has none in Python.
     */
    private static final ThreadLocal<Set<String>> TYPES_WITHOUT_ALIAS = ThreadLocal.withInitial(Set::of);

    /**
     * How the stubs being written spell {@code typing.Any}: {@code Any}, or {@code _typing.Any} when one of the types
     * is itself named {@code Any}, so that the class neither redefines nor hides the typing fallback.
     */
    private static final ThreadLocal<String> TYPING_ANY = ThreadLocal.withInitial(() -> "Any");

    /**
     * The alias under which the stubs being written import {@code java.util.Optional}: {@code _JavaOptional}, with
     * underscores appended while a generated type has the name, so that no class declaration hides the import.
     */
    private static final ThreadLocal<JavaOptionalAlias> JAVA_OPTIONAL =
        ThreadLocal.withInitial(() -> new JavaOptionalAlias(JAVA_OPTIONAL_ALIAS));

    WriteResult write(Path projectDir,
                      PythonSettings.IdeStubs ideStubs,
                      List<EditorArtifactManifest.Entry> artifacts) throws IOException {
        try {
            return writeStubs(projectDir, ideStubs, artifacts);
        } finally {
            TYPES_WITHOUT_ALIAS.remove();
            TYPING_ANY.remove();
            JAVA_OPTIONAL.remove();
        }
    }

    /**
     * {@code typing.Any}, as the stubs being written spell it.
     */
    static String typingAny() {
        return TYPING_ANY.get();
    }

    /**
     * A callable of any signature, as {@code Callable[..., Any]}.
     */
    private static String anyCallable() {
        return "Callable[..., " + typingAny() + "]";
    }

    /**
     * Any class, as {@code type[Any]}.
     */
    private static String anyType() {
        return TYPE_OPEN + typingAny() + "]";
    }

    /**
     * An initializer that takes any arguments, as {@code def __init__(self, *args: Any, **kwargs: Any) -> None}.
     */
    private static String anyInitializer() {
        return "    def __init__(self, " + anyArguments() + RETURNS_NONE;
    }

    /**
     * Parameters that take any arguments, as {@code *args: Any, **kwargs: Any}.
     */
    private static String anyArguments() {
        return "*args: " + typingAny() + ", **kwargs: " + typingAny();
    }

    private WriteResult writeStubs(Path projectDir,
                                   PythonSettings.IdeStubs ideStubs,
                                   List<EditorArtifactManifest.Entry> artifacts) throws IOException {
        List<WarningDetail> warnings = new ArrayList<>();
        List<PackageMapping> packageMappings = configuredPackageMappings(ideStubs.packages(), warnings);
        List<Pattern> excludePatterns = configuredExcludePatterns(ideStubs.excludePatterns(), warnings);
        Path outputDir = resolveOutputDirectory(projectDir, ideStubs.destinationDir());
        validateOutputDirectory(projectDir, outputDir);
        List<ResolvedArtifact> jars = normalizedArtifacts(artifacts);
        // the curated modules (from pyronaut import http): their members' packages are stubbed whatever the
        // configured packages, so every name a facade exports resolves in the editor
        FacadeStubWriter.Facades facades = FacadeStubWriter.resolve(jars.stream().map(ResolvedArtifact::binaryJar).toList(), warnings);
        packageMappings = withFacadePackages(packageMappings, facades.packages());
        String state = hashClasspath(jars, packageMappings, excludePatterns, facades.fingerprint());
        Path stateFile = outputDir.resolve(STATE_FILE_NAME);
        if (Files.exists(stateFile) && Files.exists(outputDir.resolve(".generated")) && Files.readString(stateFile, StandardCharsets.UTF_8).trim().equals(state)) {
            return new WriteResult(Status.CACHED, 0, 0, List.of());
        }

        Path sharedOutputDir = sharedCacheDirectory(state);
        Path sharedStateFile = sharedOutputDir.resolve(STATE_FILE_NAME);
        if (Files.exists(sharedStateFile)
            && Files.exists(sharedOutputDir.resolve(".generated"))
            && Files.readString(sharedStateFile, StandardCharsets.UTF_8).trim().equals(state)) {
            replaceDirectory(outputDir, sharedOutputDir);
            return new WriteResult(Status.CACHED, 0, 0, List.of());
        }

        Map<String, PendingType> types = collectTypes(jars, packageMappings, excludePatterns, warnings);
        TYPES_WITHOUT_ALIAS.set(typesWithoutAlias(types.keySet()));
        types.keySet().removeIf(className -> !hasPythonTypeName(className));
        if (types.keySet().stream().anyMatch(className -> "Any".equals(pythonSimpleName(className)))) {
            TYPING_ANY.set("_typing.Any");
        }
        Set<String> typeNames = types.keySet().stream().map(PythonIdeStubGenerator::pythonSimpleName)
            .collect(Collectors.toSet());
        StringBuilder javaOptionalAlias = new StringBuilder(JAVA_OPTIONAL_ALIAS);
        while (typeNames.contains(javaOptionalAlias.toString())) {
            javaOptionalAlias.append('_');
        }
        JAVA_OPTIONAL.set(new JavaOptionalAlias(javaOptionalAlias.toString()));
        Map<String, Map<String, TypeDescriptor>> packages = assemblePackages(types);
        collectSyntheticPythonVfsStubs(jars, packages, warnings);
        if (packages.isEmpty() && facades.modules().isEmpty() && !hasPythonVfsSources(jars)) {
            deleteDirectoryIfExists(outputDir);
            Files.createDirectories(outputDir);
            Files.writeString(outputDir.resolve(GENERATED_MARKER_FILE_NAME), "generated\n", StandardCharsets.UTF_8);
            Files.writeString(stateFile, state, StandardCharsets.UTF_8);
            return new WriteResult(Status.NONE, 0, 0, warnings);
        }

        deleteDirectoryIfExists(sharedOutputDir);
        Files.createDirectories(sharedOutputDir);
        copyPythonVfsSources(jars, sharedOutputDir, warnings);
        int symbolCount = 0;
        Set<Path> packageFiles = new TreeSet<>();
        for (Map.Entry<String, Map<String, TypeDescriptor>> entry : packages.entrySet()) {
            Path packageFile = writePackage(sharedOutputDir, entry.getKey(), entry.getValue());
            packageFiles.add(packageFile);
            symbolCount += entry.getValue().size();
        }
        List<PackageMapping> mappings = packageMappings;
        try (ClassDocumentation documentation = new ClassDocumentation(jars, warnings)) {
            packageFiles.addAll(FacadeStubWriter.write(
                sharedOutputDir,
                facades,
                javaPackage -> mapPackage(javaPackage, mappings),
                (module, name) -> hasFacadeTarget(packages, types, module, name),
                documentation::of
            ));
        }
        ensureParentPackages(sharedOutputDir, packageFiles);
        writeJavaModuleStubs(sharedOutputDir);
        Files.writeString(sharedOutputDir.resolve(".generated"), "generated\n", StandardCharsets.UTF_8);
        Files.writeString(sharedStateFile, state, StandardCharsets.UTF_8);
        replaceDirectory(outputDir, sharedOutputDir);
        return new WriteResult(Status.GENERATED, packages.size(), symbolCount, warnings);
    }

    private static boolean hasFacadeTarget(Map<String, Map<String, TypeDescriptor>> packages,
                                           Map<String, PendingType> types,
                                           String module,
                                           String binaryName) {
        if (!hasPythonTypeName(binaryName)) {
            return false;
        }
        String outer = binaryName.split("\\$", 2)[0];
        for (String name = binaryName; !name.equals(outer); name = enclosingBinaryName(name)) {
            if (!types.containsKey(name)) {
                return false;
            }
        }
        return packages.getOrDefault(module, Map.of()).containsKey(pythonSimpleName(outer));
    }

    private static List<ResolvedArtifact> normalizedArtifacts(List<EditorArtifactManifest.Entry> artifacts) {
        LinkedHashMap<Path, ResolvedArtifact> jars = new LinkedHashMap<>();
        if (artifacts == null) {
            return List.of();
        }
        for (EditorArtifactManifest.Entry entry : artifacts) {
            if (entry == null) {
                continue;
            }
            Path binaryPath = entry.binaryPath();
            if (!Files.isRegularFile(binaryPath) || !binaryPath.getFileName().toString().endsWith(".jar")) {
                continue;
            }
            Path sourcePath = entry.sourcePath();
            if (sourcePath != null && !Files.isRegularFile(sourcePath)) {
                sourcePath = null;
            }
            jars.putIfAbsent(binaryPath, new ResolvedArtifact(
                binaryPath,
                sourcePath,
                blankToNull(entry.groupId()),
                blankToNull(entry.artifactId()),
                blankToNull(entry.version())
            ));
        }
        return jars.values().stream()
            .distinct()
            .sorted(Comparator.comparing(ResolvedArtifact::binaryJar))
            .toList();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Path resolveOutputDirectory(Path projectDir, String destinationDir) {
        Path configured = Path.of(destinationDir);
        return configured.isAbsolute() ? configured.normalize() : projectDir.resolve(configured).normalize();
    }

    /**
     * The output directory is replaced wholesale on every regeneration, so refuse
     * destinations that would delete user content: the project directory itself
     * (or an ancestor of it) and non-empty directories that were not produced by
     * this generator.
     */
    private static void validateOutputDirectory(Path projectDir, Path outputDir) throws IOException {
        Path normalizedProject = projectDir.toAbsolutePath().normalize();
        Path normalizedOutput = outputDir.toAbsolutePath().normalize();
        if (normalizedProject.startsWith(normalizedOutput)) {
            throw new IOException("Invalid IDE stub destination directory " + normalizedOutput
                + ": it must not be the project directory or one of its parent directories");
        }
        if (!Files.isDirectory(normalizedOutput)
            || Files.exists(normalizedOutput.resolve(GENERATED_MARKER_FILE_NAME))
            || Files.exists(normalizedOutput.resolve(STATE_FILE_NAME))) {
            return;
        }
        try (var entries = Files.list(normalizedOutput)) {
            if (entries.findAny().isPresent()) {
                throw new IOException("Refusing to replace IDE stub destination directory " + normalizedOutput
                    + " because it contains files that were not generated by Pyronaut; "
                    + "configure an empty directory or remove the existing content first");
            }
        }
    }

    private static Path sharedCacheDirectory(String state) {
        String configured = System.getProperty(SHARED_CACHE_DIR_PROPERTY);
        Path root = configured == null || configured.isBlank()
            ? PyronautHome.cacheHome().resolve(SHARED_CACHE_DIR_NAME)
            : Path.of(configured);
        return root.resolve(state.substring(0, 2)).resolve(state).normalize();
    }

    private static String hashClasspath(List<ResolvedArtifact> jars,
                                        List<PackageMapping> packageMappings,
                                        List<Pattern> excludePatterns,
                                        String facadesFingerprint) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(("generator-version=" + GENERATOR_VERSION + "\n").getBytes(StandardCharsets.UTF_8));
            digest.update(("facades=" + facadesFingerprint + "\n").getBytes(StandardCharsets.UTF_8));
            digest.update("scopes=runtime,test\n".getBytes(StandardCharsets.UTF_8));
            for (PackageMapping mapping : packageMappings) {
                digest.update(("package-mapping=" + mapping.javaPrefix() + "->" + mapping.pythonPrefix() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            }
            for (Pattern excludePattern : excludePatterns) {
                digest.update(("exclude-pattern=" + excludePattern.pattern() + "\n").getBytes(StandardCharsets.UTF_8));
            }
            for (ResolvedArtifact jar : jars) {
                if (jar.groupId() != null && jar.artifactId() != null && jar.version() != null) {
                    digest.update(("artifact=" + jar.groupId() + ":" + jar.artifactId() + ":" + jar.version() + "\n")
                        .getBytes(StandardCharsets.UTF_8));
                    digest.update(("artifact-sha256=" + fileHash(jar.binaryJar()) + "\n").getBytes(StandardCharsets.UTF_8));
                    if (jar.sourceJar() != null && Files.exists(jar.sourceJar())) {
                        digest.update(("source-sha256=" + fileHash(jar.sourceJar()) + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                    continue;
                }
                digest.update(jar.binaryJar().toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
                digest.update(Long.toString(Files.size(jar.binaryJar())).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
                digest.update(Long.toString(Files.getLastModifiedTime(jar.binaryJar()).toMillis()).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
                if (jar.sourceJar() != null && Files.exists(jar.sourceJar())) {
                    digest.update(jar.sourceJar().toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) '\n');
                    digest.update(Long.toString(Files.size(jar.sourceJar())).getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) '\n');
                    digest.update(Long.toString(Files.getLastModifiedTime(jar.sourceJar()).toMillis()).getBytes(StandardCharsets.UTF_8));
                    digest.update((byte) '\n');
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 algorithm is unavailable", e);
        }
    }

    private static String fileHash(Path file) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream inputStream = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = inputStream.read(buffer)) > -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Map<String, PendingType> collectTypes(List<ResolvedArtifact> jars,
                                                        List<PackageMapping> packageMappings,
                                                        List<Pattern> excludePatterns,
                                                        List<WarningDetail> warnings) throws IOException {
        // Two passes, because a nested type is emitted inside its enclosing type and the two arrive
        // independently -- one .class entry each, in an order that puts `Mapper$Mapping` before
        // `Mapper`, since '$' sorts below '.'. So collect everything first, then resolve nesting.
        Map<String, PendingType> pending = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (ResolvedArtifact artifact : jars) {
            collectJarClassModels(artifact, packageMappings, excludePatterns, seen, pending, warnings);
        }
        return pending;
    }

    /**
     * Groups the collected types into modules, emitting a nested type inside its enclosing type
     * rather than beside it.
     *
     * <p>A nested type whose enclosing type is not itself emitted -- excluded, internal, or not
     * public -- stays at module level under its own simple name, so that nothing is lost.
     *
     * @param pending Every type to emit, keyed by binary name
     * @return The type descriptors by module, then by module-level symbol name
     */
    private static Map<String, Map<String, TypeDescriptor>> assemblePackages(Map<String, PendingType> pending) {
        Map<String, Map<String, TypeDescriptor>> packages = new TreeMap<>();
        for (PendingType type : pending.values()) {
            String enclosing = enclosingBinaryName(type.className());
            if (enclosing != null && pending.containsKey(enclosing)) {
                continue;
            }
            TypeDescriptor descriptor = describeClassModel(type, pending);
            packages.computeIfAbsent(type.module(), ignored -> new TreeMap<>())
                .putIfAbsent(descriptor.symbolName(), descriptor);
        }
        return packages;
    }

    /**
     * The binary name of the type a nested type is declared in.
     *
     * @param className A binary class name, nested types separated by {@code $}
     * @return The enclosing type's binary name, or {@code null} when the type is top level
     */
    private static String enclosingBinaryName(String className) {
        int separator = className.lastIndexOf('$');
        return separator < 0 ? null : className.substring(0, separator);
    }

    /**
     * The types declared directly inside the given type, in the order they are emitted.
     *
     * @param className The enclosing type's binary name
     * @param pending Every type being emitted, keyed by binary name
     * @return The directly nested types, ordered by simple name
     */
    private static List<PendingType> nestedTypes(String className, Map<String, PendingType> pending) {
        return pending.values().stream()
            .filter(candidate -> className.equals(enclosingBinaryName(candidate.className())))
            .sorted(Comparator.comparing(candidate -> simpleName(candidate.className())))
            .toList();
    }

    private static void collectJarClassModels(ResolvedArtifact artifact,
                                              List<PackageMapping> packageMappings,
                                              List<Pattern> excludePatterns,
                                              Set<String> seen,
                                              Map<String, PendingType> pending,
                                              List<WarningDetail> warnings) throws IOException {
        try (ZipFile binary = new ZipFile(artifact.binaryJar().toFile());
             ZipFile source = openSourceZip(artifact, warnings)) {
            for (ZipEntry entry : binary.stream().filter(e -> e.getName().endsWith(".class")).sorted(Comparator.comparing(ZipEntry::getName)).toList()) {
                String className = classNameFromEntry(entry.getName());
                if (entry.getName().equals("module-info.class") || !seen.add(className)
                    || !matchesMappedPackage(entry.getName(), packageMappings) || isExcludedPackage(className)
                    || isExcludedTypeName(className, excludePatterns) || !hasPythonTypeName(className)) {
                    continue;
                }
                try (InputStream input = binary.getInputStream(entry)) {
                    ClassModel model = ClassFile.of().parse(input.readAllBytes());
                    if (!model.flags().has(AccessFlag.PUBLIC) || model.flags().has(AccessFlag.SYNTHETIC)) {
                        continue;
                    }
                    String module = mapPackage(packageName(className), packageMappings);
                    SourceDocumentationParser.ParsedSourceDocumentation documentation = sourceDocumentation(source, className, warnings);
                    if (module == null || isInternalType(model, documentation)) {
                        continue;
                    }
                    if (hasMissingTypeReference(model)) {
                        warnings.add(WarningDetail.of("Skipped stub generation for " + className + " because a referenced type is unavailable"));
                        continue;
                    }
                    pending.putIfAbsent(className, new PendingType(model, className, module, documentation));
                } catch (RuntimeException e) {
                    warnings.add(WarningDetail.fromThrowable("Skipped stub generation for " + className, e));
                }
            }
        } catch (ZipException ignored) {
            warnings.add(WarningDetail.of("Skipped stub generation for non-zip artifact " + artifact.binaryJar().getFileName()));
        }
    }

    private static boolean hasMissingTypeReference(ClassModel model) {
        return model.fields().stream()
            .anyMatch(field -> field.fieldType().stringValue().contains("MissingDependency"))
            || model.methods().stream().anyMatch(method ->
            method.methodTypeSymbol().returnType().displayName().contains("MissingDependency")
                || method.methodTypeSymbol().parameterList().stream()
                .anyMatch(type -> type.displayName().contains("MissingDependency")));
    }

    private static ZipFile openSourceZip(ResolvedArtifact artifact, List<WarningDetail> warnings) throws IOException {
        if (artifact.sourceJar() == null) {
            return null;
        }
        try {
            return new ZipFile(artifact.sourceJar().toFile());
        } catch (IOException ignored) {
            warnings.add(WarningDetail.of("Skipped source documentation for non-zip artifact " + artifact.sourceJar().getFileName()));
            return null;
        }
    }

    private static boolean hasPythonVfsSources(List<ResolvedArtifact> jars) throws IOException {
        for (ResolvedArtifact artifact : jars) {
            try (ZipFile zipFile = new ZipFile(artifact.binaryJar().toFile())) {
                if (zipFile.stream()
                    .map(ZipEntry::getName)
                    .anyMatch(PythonIdeStubGenerator::isPythonVfsSourceEntry)) {
                    return true;
                }
            } catch (ZipException ignored) {
                // collectPackages already reports invalid archive inputs.
            }
        }
        return false;
    }

    private static void copyPythonVfsSources(List<ResolvedArtifact> jars,
                                             Path outputDir,
                                             List<WarningDetail> warnings) throws IOException {
        for (ResolvedArtifact artifact : jars) {
            try (ZipFile zipFile = new ZipFile(artifact.binaryJar().toFile())) {
                List<? extends ZipEntry> entries = zipFile.stream()
                    .filter(entry -> isPythonVfsSourceEntry(entry.getName()))
                    .sorted(Comparator.comparing(ZipEntry::getName))
                    .toList();
                for (ZipEntry entry : entries) {
                    copyPythonVfsSource(zipFile, entry, outputDir);
                }
            } catch (ZipException ignored) {
                // collectPackages already reports invalid archive inputs.
            } catch (IOException e) {
                warnings.add(WarningDetail.fromThrowable(
                    "Skipped Python VFS source extraction for " + artifact.binaryJar().getFileName(),
                    e
                ));
            }
        }
    }

    private static void copyPythonVfsSource(ZipFile zipFile,
                                            ZipEntry entry,
                                            Path outputDir) throws IOException {
        String relativeName = entry.getName().substring(VFS_PYTHON_SOURCE_PREFIX.length());
        Path relativePath = Path.of(relativeName).normalize();
        if (relativePath.isAbsolute() || relativePath.startsWith("..")) {
            return;
        }
        Path target = outputDir.resolve(relativePath);
        if (Files.exists(target)) {
            return;
        }
        Files.createDirectories(target.getParent());
        try (InputStream inputStream = zipFile.getInputStream(entry)) {
            Files.copy(inputStream, target);
        }
    }

    private static boolean isPythonVfsSourceEntry(String name) {
        return name.startsWith(VFS_PYTHON_SOURCE_PREFIX)
            && name.endsWith(".py")
            && !name.endsWith("/");
    }

    private static void collectSyntheticPythonVfsStubs(List<ResolvedArtifact> jars,
                                                       Map<String, Map<String, TypeDescriptor>> packages,
                                                       List<WarningDetail> warnings) throws IOException {
        boolean hasPyronautTestPackage = false;
        for (ResolvedArtifact artifact : jars) {
            try (ZipFile zipFile = new ZipFile(artifact.binaryJar().toFile())) {
                hasPyronautTestPackage |= zipFile.getEntry(VFS_PYTHON_SOURCE_PREFIX + "pyronaut/test/__init__.py") != null
                    && zipFile.getEntry(VFS_PYTHON_SOURCE_PREFIX + "pyronaut/test/test.py") != null;
            } catch (ZipException ignored) {
                // collectPackages already reports invalid archive inputs.
            }
        }
        if (!hasPyronautTestPackage) {
            return;
        }
        packages.computeIfAbsent("pyronaut.test", ignored -> new TreeMap<>())
            .putIfAbsent(
                "MicronautTest",
                new TypeDescriptor(
                    "pyronaut.test",
                    "MicronautTest",
                    renderPyronautTestStub(),
                    Set.of(new ImportRef("micronaut.context", "ApplicationContext")),
                    Set.of(),
                    false,
                    false
                )
            );
    }

    /**
     * The stub of {@code pyronaut.test}, in which every {@code Any} is the typing fallback, spelled as the other stubs
     * spell it.
     */
    private static String renderPyronautTestStub() {
        return """
            class MicronautTest:
                environments: list[str]
                packages: list[str]
                transactional: bool
                rollback: bool
                rebuild_context: bool
                start_application: bool
                resolve_parameters: bool
                context_builder: Any
                properties: dict[str, Any]
                sql: Any
                def __init__(self, environments: list[str] = ..., packages: list[str] = ..., transactional: bool = False, rollback: bool = True, rebuild_context: bool = False, start_application: bool = True, resolve_parameters: bool = True, context_builder: Any = ..., properties: dict[str, Any] = ..., sql: Any = ...) -> None: ...

            class Sql:
                scripts: list[str]
                phase: str
                data_source_name: str
                resource_type: str
                def __init__(self, scripts: str | list[str], phase: str = ..., data_source_name: str = ..., resource_type: str = ...) -> None: ...
                def as_dict(self) -> dict[str, Any]: ...
                class Phase:
                    BEFORE_ALL: str
                    BEFORE_EACH: str
                    AFTER_ALL: str
                    AFTER_EACH: str

            class ApplicationContextWrapper(ApplicationContext):
                java_ctx: Any
                def __init__(self, java_app_context: Any) -> None: ...
                def stop(self) -> ApplicationContextWrapper: ...
                def close(self) -> ApplicationContextWrapper: ...
                def __getitem__(self, key: Any) -> Any: ...
                def get_bean(self, key: Any, *, name: str | None = ...) -> Any: ...
                def __contains__(self, key: Any) -> bool: ...
                def get(self, key: Any, default: Any = ...) -> Any: ...

            def micronaut_test_fixture(request: Any, micronaut_test: MicronautTest | None = ...) -> ApplicationContextWrapper: ...
            def create_plugin(*args: Any, **kwargs: Any) -> Any: ...
            def run_pytest(*args: Any, **kwargs: Any) -> Any: ...
            __all__: list[str]
            """.replaceAll("\\bAny\\b", typingAny());
    }

    private static Map<String, SymbolRef> buildSymbolRegistry(List<LoadedType> loadedTypes) {
        Map<String, SymbolRef> symbolRegistry = new HashMap<>();
        for (LoadedType loadedType : loadedTypes) {
            symbolRegistry.putIfAbsent(
                loadedType.type().getName(),
                new SymbolRef(loadedType.moduleName(), loadedType.type().getSimpleName())
            );
        }
        return symbolRegistry;
    }

    private static SourceDocumentationParser.ParsedSourceDocumentation sourceDocumentation(ZipFile sourceZip,
                                                                                           String className,
                                                                                           List<WarningDetail> warnings) {
        if (sourceZip == null) {
            return SourceDocumentationParser.ParsedSourceDocumentation.empty();
        }
        String outer = className.split("\\$", 2)[0];
        ZipEntry sourceEntry = sourceZip.getEntry(outer.replace('.', '/') + ".java");
        if (sourceEntry == null) {
            return SourceDocumentationParser.ParsedSourceDocumentation.empty();
        }
        try (InputStream inputStream = sourceZip.getInputStream(sourceEntry)) {
            String source = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
            return SourceDocumentationParser.parse(source, className.substring(className.lastIndexOf('.') + 1));
        } catch (Exception e) {
            warnings.add(WarningDetail.fromThrowable("Skipped source documentation for " + className, e));
            return SourceDocumentationParser.ParsedSourceDocumentation.empty();
        }
    }

    private static boolean matchesMappedPackage(String entry, List<PackageMapping> packageMappings) {
        String className = classNameFromEntry(entry);
        int lastDot = className.lastIndexOf('.');
        if (lastDot < 0) {
            return false;
        }
        return mapPackage(className.substring(0, lastDot), packageMappings) != null;
    }

    private static boolean isExcludedPackage(String className) {
        for (String segment : EXCLUDED_PACKAGE_SEGMENTS) {
            if (className.contains(segment)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInternalType(ClassModel type,
                                          SourceDocumentationParser.ParsedSourceDocumentation documentation) {
        if (documentation != null && documentation.isAnnotatedWith("Internal")) {
            return true;
        }
        return type.findAttribute(Attributes.runtimeVisibleAnnotations())
            .stream()
            .flatMap(attribute -> attribute.annotations().stream())
            .anyMatch(annotation -> INTERNAL_ANNOTATION_NAME.replace('.', '/').equals(annotation.className().stringValue()));
    }

    private static boolean isInternalType(Class<?> type,
                                          SourceDocumentationParser.ParsedSourceDocumentation documentation) {
        if (documentation != null && documentation.isAnnotatedWith("Internal")) {
            return true;
        }
        return Arrays.stream(type.getAnnotations())
            .anyMatch(annotation -> INTERNAL_ANNOTATION_NAME.equals(annotation.annotationType().getName()));
    }

    private static TypeDescriptor describeClassModel(PendingType type, Map<String, PendingType> pending) {
        return describeClassModel(type, pending, false);
    }

    /**
     * Renders one type's stub, with any types nested inside it rendered inside its body.
     *
     * @param type The type to render
     * @param pending Every type being emitted, so that nested types can be found
     * @param asMember Whether this type is itself being rendered inside an enclosing type, in which
     *                 case an annotation becomes a method and so needs a receiver parameter
     * @return The rendered descriptor
     */
    private static TypeDescriptor describeClassModel(PendingType type,
                                                     Map<String, PendingType> pending,
                                                     boolean asMember) {
        ClassModel model = type.model();
        String simpleName = pythonSimpleName(type.className());
        List<PendingType> children = nestedTypes(type.className(), pending);
        NestedTypes nested = renderNestedTypes(children, pending);
        if (model.flags().has(AccessFlag.ANNOTATION)) {
            return describeAnnotationModel(type, simpleName, nested, asMember);
        }
        Set<String> declaredNames = declaredMemberNames(model);
        // a nested type is a member of the enclosing class too, so a keyword alias cannot take its name
        children.forEach(child -> declaredNames.add(pythonSimpleName(child.className())));
        if (model.flags().has(AccessFlag.ENUM)) {
            return describeEnumModel(type, simpleName, nested, declaredNames);
        }
        return describeClassOrInterfaceModel(type, simpleName, nested, declaredNames);
    }

    /**
     * Renders the types nested inside a type. A nested type is reached through its enclosing type in Python --
     * {@code Mapper.Mapping}, since there is no {@code Mapping} of its own -- so it is rendered inside the enclosing
     * type's body.
     *
     * @param children The nested types
     * @param pending Every type being emitted
     * @return The nested types rendered, indented for the enclosing body
     */
    private static NestedTypes renderNestedTypes(List<PendingType> children, Map<String, PendingType> pending) {
        StringBuilder text = new StringBuilder();
        Set<ImportRef> imports = new LinkedHashSet<>();
        Set<TypeVarBinding> typeVars = new LinkedHashSet<>();
        boolean annotations = false;
        boolean enums = false;
        for (PendingType child : children) {
            TypeDescriptor rendered = describeClassModel(child, pending, true);
            text.append(indentBlock(rendered.renderedStub(), "    "));
            imports.addAll(rendered.imports());
            typeVars.addAll(rendered.typeVarBindings());
            // The flags drive the module's `_T` TypeVar and `from enum import Enum`, so a nested
            // annotation or enum has to raise them on the enclosing type that carries it.
            annotations |= rendered.annotationLike();
            enums |= rendered.enumLike();
        }
        return new NestedTypes(text.toString(), imports, typeVars, annotations, enums);
    }

    private static TypeDescriptor describeAnnotationModel(PendingType type,
                                                          String simpleName,
                                                          NestedTypes nested,
                                                          boolean asMember) {
        List<MethodModel> members = annotationMembers(type.model());
        Map<String, String> keywords = annotationKeywords(members.stream().map(member -> member.methodName().stringValue()).toList());
        String invocation = renderAnnotationInvocation(members, keywords);
        // IDEs resolve hover documentation against the matched overload, so every signature carries the docstring.
        String annotationDocumentation = annotationDocumentation(members, keywords, type.documentation());
        String receiverName = receiverName(keywords.values());
        if (!nested.isEmpty()) {
            return describeAnnotationHolder(type.module(), simpleName, nested, invocation, annotationDocumentation, receiverName);
        }
        String receiver = asMember ? receiverName : "";
        String separator = asMember && !invocation.isBlank() ? ", " : "";
        StringBuilder annotationStub = new StringBuilder("@overload\ndef ").append(simpleName)
            .append("(").append(receiver).append(separator).append(invocation).append(")").append(ANNOTATION_CALL_RETURN);
        appendCallableBody(annotationStub, annotationDocumentation, "");
        annotationStub.append("@overload\ndef ").append(simpleName)
            .append("(").append(asMember ? "self, " : "").append("target: _T, /) -> _T");
        appendCallableBody(annotationStub, annotationDocumentation, "");
        annotationStub.append("def ").append(simpleName)
            .append("(").append(asMember ? "self, " : "").append(anyArguments()).append(") -> Callable[[_T], _T] | _T");
        appendCallableBody(annotationStub, annotationDocumentation, "");
        // a member such as Class<java.util.Optional> value() renders the alias of java.util.Optional
        return new TypeDescriptor(type.module(), simpleName, annotationStub.toString(),
            javaOptionalImports(annotationStub), Set.of(), true, false);
    }

    /**
     * Renders an annotation that carries nested types. It cannot stay a bare {@code def}, because a function holds no
     * names. A callable class does both: {@code @Mapper} still applies, and {@code Mapper.Mapping} resolves. Only
     * annotations with nested types take this shape, so every other annotation stub is unchanged.
     */
    private static TypeDescriptor describeAnnotationHolder(String module,
                                                           String simpleName,
                                                           NestedTypes nested,
                                                           String invocation,
                                                           String annotationDocumentation,
                                                           String receiverName) {
        String holder = "_" + simpleName + "Annotation";
        StringBuilder annotationStub = new StringBuilder(CLASS_KEYWORD).append(holder).append("(Protocol):\n");
        appendDocstring(annotationStub, annotationDocumentation, "    ");
        annotationStub.append(nested.text());
        annotationStub.append("    @overload\n    def __call__(").append(receiverName);
        if (!invocation.isBlank()) {
            annotationStub.append(", ").append(invocation);
        }
        annotationStub.append(")").append(ANNOTATION_CALL_RETURN).append(ELLIPSIS_BODY);
        annotationStub.append("    @overload\n    def __call__(self, target: _T, /) -> _T: ...\n");
        annotationStub.append("    def __call__(self, " + anyArguments() + ") -> Callable[[_T], _T] | _T: ...\n");
        annotationStub.append("\n").append(simpleName).append(": ").append(holder).append("\n");
        Set<ImportRef> imports = new LinkedHashSet<>(nested.imports());
        imports.addAll(javaOptionalImports(annotationStub));
        return new TypeDescriptor(module, simpleName, annotationStub.toString(),
            Set.copyOf(imports), Set.copyOf(nested.typeVars()), true, nested.enums());
    }

    private static TypeDescriptor describeEnumModel(PendingType type,
                                                    String simpleName,
                                                    NestedTypes nested,
                                                    Set<String> declaredNames) {
        ClassModel model = type.model();
        SourceDocumentationParser.ParsedSourceDocumentation documentation = type.documentation();
        StringBuilder enumStub = new StringBuilder(CLASS_KEYWORD).append(simpleName).append("(Enum):\n");
        appendDocstring(enumStub, documentation.classDocumentation(), "    ");
        enumStub.append(nested.text());
        List<FieldModel> constants = model.fields().stream()
            .filter(field -> isNamedEnumConstant(field, declaredNames))
            .toList();
        for (FieldModel field : constants) {
            enumStub.append("    ").append(escapeKeyword(field.fieldName().stringValue())).append(" = ...\n");
            appendDocstring(enumStub, documentation.fieldDocumentation(field.fieldName().stringValue()), "    ");
        }
        if (nested.isEmpty() && constants.isEmpty()) {
            enumStub.append(EMPTY_CLASS_BODY);
        }
        return new TypeDescriptor(type.module(), simpleName, enumStub.toString(),
            Set.copyOf(nested.imports()), Set.copyOf(nested.typeVars()), nested.annotations(), true);
    }

    private static TypeDescriptor describeClassOrInterfaceModel(PendingType type,
                                                                String simpleName,
                                                                NestedTypes nested,
                                                                Set<String> declaredNames) {
        ClassModel model = type.model();
        SourceDocumentationParser.ParsedSourceDocumentation documentation = type.documentation();
        java.lang.classfile.ClassSignature classSignature = model.findAttribute(Attributes.signature())
            .map(SignatureAttribute::asClassSignature).orElse(null);
        List<Signature.TypeParam> classTypeParameters = classSignature == null ? List.of() : classSignature.typeParameters();
        Map<String, String> classTypeVariables = typeVariables(classTypeParameters, "_" + simpleName);
        Set<TypeVarBinding> typeVarBindings = typeVarBindings(classTypeParameters, classTypeVariables, Map.of());
        StringBuilder stub = new StringBuilder(CLASS_KEYWORD).append(simpleName)
            .append(classBaseList(model, classSignature, classTypeVariables)).append(":\n");
        appendDocstring(stub, documentation.classDocumentation(), "    ");
        stub.append(nested.text());
        boolean members = !nested.isEmpty();
        members |= appendFields(stub, model, declaredNames, classTypeVariables, documentation);
        if (!model.flags().has(AccessFlag.INTERFACE)) {
            // the source declares the constructor by the Java name, not the escaped one (None, not None_)
            members |= appendConstructors(stub, model, classTypeVariables, documentation, simpleName(type.className()));
        }
        for (Map.Entry<MethodGroupKey, List<MethodModel>> entry : methodGroups(model, declaredNames).entrySet()) {
            appendMethodGroup(stub, entry.getKey(), entry.getValue(), classTypeVariables, typeVarBindings, documentation, simpleName);
            members = true;
        }
        if (!members) {
            stub.append(EMPTY_CLASS_BODY);
        }
        Set<ImportRef> imports = new LinkedHashSet<>(classModelImports(model, type.module()));
        imports.addAll(javaOptionalImports(stub));
        imports.addAll(nested.imports());
        typeVarBindings.addAll(nested.typeVars());
        return new TypeDescriptor(type.module(), simpleName, stub.toString(), Set.copyOf(imports),
            Set.copyOf(typeVarBindings), nested.annotations(), nested.enums());
    }

    /**
     * The parenthesised bases of a class stub: {@code Protocol} last for an interface, after the protocols it extends
     * (the only order Python can linearize), {@code Generic[...]} for a generic class with no other base, else nothing.
     */
    private static String classBaseList(ClassModel model,
                                        java.lang.classfile.ClassSignature classSignature,
                                        Map<String, String> classTypeVariables) {
        List<String> bases = new ArrayList<>(classBases(model, classSignature, classTypeVariables));
        if (model.flags().has(AccessFlag.INTERFACE)) {
            bases.add(classTypeVariables.isEmpty() ? "Protocol" : "Protocol[" + String.join(", ", classTypeVariables.values()) + "]");
        }
        if (bases.isEmpty() && !classTypeVariables.isEmpty()) {
            bases.add("Generic[" + String.join(", ", classTypeVariables.values()) + "]");
        }
        return bases.isEmpty() ? "" : "(" + String.join(", ", bases) + ")";
    }

    private static boolean appendFields(StringBuilder stub,
                                        ClassModel model,
                                        Set<String> declaredNames,
                                        Map<String, String> classTypeVariables,
                                        SourceDocumentationParser.ParsedSourceDocumentation documentation) {
        boolean any = false;
        for (FieldModel field : model.fields().stream().sorted(Comparator.comparing(f -> f.fieldName().stringValue())).toList()) {
            if (!field.flags().has(AccessFlag.PUBLIC) || field.flags().has(AccessFlag.SYNTHETIC)
                || !hasPythonName(field.fieldName().stringValue(), declaredNames)) {
                continue;
            }
            boolean isStatic = field.flags().has(AccessFlag.STATIC);
            Signature fieldSignature = field.findAttribute(Attributes.signature()).map(SignatureAttribute::asTypeSignature).orElse(null);
            String fieldType = fieldSignature == null ? renderClassDesc(field.fieldTypeSymbol()) : renderSignature(fieldSignature, classTypeVariables);
            stub.append("    ").append(escapeKeyword(field.fieldName().stringValue())).append(": ")
                .append(isStatic ? "ClassVar[" + fieldType + "]" : fieldType).append("\n");
            // PEP 257 attribute docstring, which IDEs show on hover (unlike comments).
            appendDocstring(stub, documentation.fieldDocumentation(field.fieldName().stringValue()), "    ");
            any = true;
        }
        return any;
    }

    private static boolean appendConstructors(StringBuilder stub,
                                              ClassModel model,
                                              Map<String, String> classTypeVariables,
                                              SourceDocumentationParser.ParsedSourceDocumentation documentation,
                                              String simpleName) {
        List<MethodModel> constructors = model.methods().stream()
            .filter(method -> method.methodName().equalsString("<init>") && method.flags().has(AccessFlag.PUBLIC))
            .sorted(Comparator.comparingInt(method -> method.methodTypeSymbol().parameterCount())).toList();
        if (constructors.isEmpty()) {
            return false;
        }
        boolean overloadedConstructors = constructors.size() > 1;
        List<RenderedMethod> renderedConstructors = new ArrayList<>(constructors.size());
        for (MethodModel constructor : constructors) {
            String parameters = renderParameters(constructor, classTypeVariables, documentation, simpleName);
            String constructorDocumentation = documentation.constructorDocumentation(
                simpleName, constructor.methodTypeSymbol().parameterCount(), parameterTypeSignature(constructor));
            renderedConstructors.add(new RenderedMethod(parameters, "None", constructorDocumentation));
            if (overloadedConstructors) {
                stub.append("    @overload\n");
            }
            stub.append("    def __init__(self");
            if (!parameters.isEmpty()) {
                stub.append(", ").append(parameters);
            }
            stub.append(RETURNS_NONE);
            if (overloadedConstructors) {
                stub.append(ELLIPSIS_BODY);
            } else {
                appendCallableBody(stub, constructorDocumentation, "    ");
            }
        }
        if (overloadedConstructors) {
            stub.append(anyInitializer());
            appendCallableBody(stub, mergeOverloadDocumentation("__init__", renderedConstructors), "    ");
        }
        return true;
    }

    /**
     * The public methods of a class that Python can name, grouped by name and staticness, each group in descriptor
     * order.
     */
    private static Map<MethodGroupKey, List<MethodModel>> methodGroups(ClassModel model, Set<String> declaredNames) {
        Map<MethodGroupKey, List<MethodModel>> methodGroups = new LinkedHashMap<>();
        model.methods().stream()
            .filter(method -> !method.methodName().equalsString("<init>") && !method.methodName().equalsString("<clinit>"))
            .filter(method -> method.flags().has(AccessFlag.PUBLIC) && !method.flags().has(AccessFlag.SYNTHETIC) && !method.flags().has(AccessFlag.BRIDGE))
            .filter(method -> hasPythonName(method.methodName().stringValue(), declaredNames))
            .sorted(Comparator.comparing((MethodModel method) -> method.methodName().stringValue()).thenComparing(method -> method.methodType().stringValue()))
            .forEach(method -> methodGroups.computeIfAbsent(
                new MethodGroupKey(method.methodName().stringValue(), method.flags().has(AccessFlag.STATIC)),
                ignored -> new ArrayList<>()).add(method));
        return methodGroups;
    }

    private static void appendMethodGroup(StringBuilder stub,
                                          MethodGroupKey key,
                                          List<MethodModel> overloads,
                                          Map<String, String> classTypeVariables,
                                          Set<TypeVarBinding> typeVarBindings,
                                          SourceDocumentationParser.ParsedSourceDocumentation documentation,
                                          String simpleName) {
        boolean overloaded = overloads.size() > 1;
        List<RenderedMethod> renderedOverloads = new ArrayList<>(overloads.size());
        for (MethodModel method : overloads) {
            Map<String, String> methodTypeVariables = new LinkedHashMap<>(classTypeVariables);
            MethodSignature methodSignature = method.findAttribute(Attributes.signature()).map(SignatureAttribute::asMethodSignature).orElse(null);
            if (methodSignature != null) {
                methodTypeVariables.putAll(typeVariables(methodSignature.typeParameters(), "_" + simpleName + "_" + key.name()));
            }
            typeVarBindings.addAll(typeVarBindings(
                methodSignature == null ? List.of() : methodSignature.typeParameters(), methodTypeVariables, classTypeVariables));
            String parameters = renderParameters(method, methodTypeVariables, documentation, simpleName);
            String returnType = methodSignature == null
                ? renderClassDesc(method.methodTypeSymbol().returnType())
                : renderSignature(methodSignature.result(), methodTypeVariables);
            String methodDocumentation = documentation.methodDocumentation(
                key.name(), method.methodTypeSymbol().parameterCount(), parameterTypeSignature(method));
            renderedOverloads.add(new RenderedMethod(parameters, returnType, methodDocumentation));
            if (overloaded) {
                stub.append("    @overload\n");
            }
            appendMethodSignature(stub, key, parameters, returnType);
            if (overloaded) {
                stub.append(ELLIPSIS_BODY);
            } else {
                appendCallableBody(stub, methodDocumentation, "    ");
            }
        }
        if (overloaded) {
            appendOverloadImplementation(stub, key, renderedOverloads);
        }
    }

    private static void appendMethodSignature(StringBuilder stub, MethodGroupKey key, String parameters, String returnType) {
        if (key.isStatic()) {
            stub.append("    @staticmethod\n    def ").append(escapeKeyword(key.name())).append("(").append(parameters).append(RETURNS).append(returnType);
        } else {
            stub.append(DEF).append(escapeKeyword(key.name())).append("(self");
            if (!parameters.isEmpty()) {
                stub.append(", ").append(parameters);
            }
            stub.append(RETURNS).append(returnType);
        }
    }

    /**
     * The types nested inside a type, rendered for its body, with what they add to the module.
     *
     * @param text The rendered stubs, indented
     * @param imports Their imports
     * @param typeVars Their type variables
     * @param annotations Whether one of them is an annotation
     * @param enums Whether one of them is an enum
     */
    private record NestedTypes(String text,
                               Set<ImportRef> imports,
                               Set<TypeVarBinding> typeVars,
                               boolean annotations,
                               boolean enums) {
        boolean isEmpty() {
            return text.isEmpty();
        }
    }

    /**
     * Indents a rendered stub so that it can be nested inside an enclosing type's body.
     *
     * @param text The rendered stub
     * @param indent The indent to apply to every non-blank line
     * @return The indented block, newline terminated
     */
    private static String indentBlock(String text, String indent) {
        StringBuilder indented = new StringBuilder();
        text.lines().forEach(line -> indented.append(line.isBlank() ? line : indent + line).append("\n"));
        return indented.toString();
    }

    private static Set<ImportRef> classModelImports(ClassModel model, String module) {
        Set<ImportRef> imports = new LinkedHashSet<>();
        model.superclass().ifPresent(type -> addClassNameImport(type.asInternalName(), module, imports));
        model.interfaces().forEach(type -> addClassNameImport(type.asInternalName(), module, imports));
        model.fields().forEach(field -> addClassDescImport(field.fieldTypeSymbol(), module, imports));
        model.methods().forEach(method -> {
            method.methodTypeSymbol().parameterList().forEach(type -> addClassDescImport(type, module, imports));
            addClassDescImport(method.methodTypeSymbol().returnType(), module, imports);
        });
        return Set.copyOf(imports);
    }

    private static void addClassDescImport(ClassDesc type, String module, Set<ImportRef> imports) {
        if (type.isArray()) {
            addClassDescImport(type.componentType(), module, imports);
            return;
        }
        addClassNameImport(type.packageName() + "." + type.displayName(), module, imports);
    }

    private static void addClassNameImport(String className, String module, Set<ImportRef> imports) {
        String dottedName = className.replace('/', '.');
        int separator = dottedName.lastIndexOf('.');
        if (separator < 0) {
            return;
        }
        String packageName = dottedName.substring(0, separator);
        // A nested type is imported by the outermost type enclosing it; that is the only
        // module-level name, and the one the reference `Mapper.Mapping` is resolved against.
        String displayName = dottedName.substring(separator + 1);
        if (!hasPythonTypeName(dottedName)) {
            return;
        }
        String symbolName = escapeKeyword(importedName(displayName));
        if (!(packageName.startsWith(MICRONAUT_JAVA_PACKAGE) || packageName.startsWith(JAKARTA_JAVA_PACKAGE))) {
            return;
        }
        // the module a stub is written to escapes keywords (io.micronaut.core.async is micronaut.core.async_)
        String mappedPackage = escapePackageKeywords(packageName.startsWith(MICRONAUT_JAVA_PACKAGE)
            ? "micronaut" + packageName.substring(MICRONAUT_JAVA_PACKAGE.length())
            : packageName);
        if (!mappedPackage.equals(module)) {
            imports.add(new ImportRef(mappedPackage, symbolName));
        }
    }

    private static List<String> classBases(ClassModel model,
                                           java.lang.classfile.ClassSignature signature,
                                           Map<String, String> typeVariables) {
        List<String> bases = new ArrayList<>();
        if (signature != null) {
            // a base the stubs do not define (java.io.Closeable), or Python cannot name, is left out: as Any it would
            // say nothing, and could repeat
            Signature.ClassTypeSig superclass = signature.superclassSignature();
            if (superclass != null && isStubbedBase(superclass.className())) {
                bases.add(renderSignature(superclass, typeVariables));
            }
            boolean protocol = model.flags().has(AccessFlag.INTERFACE);
            signature.superinterfaceSignatures().stream()
                .filter(value -> isStubbedBase(value.className()))
                .map(value -> protocol ? protocolBase(value, typeVariables) : renderSignature(value, typeVariables))
                .filter(Objects::nonNull)
                .forEach(bases::add);
            // Collection is an Iterable, so an Iterable base beside it would come before its own subtype
            if (bases.stream().anyMatch(base -> base.startsWith("_abc.Collection"))) {
                bases.removeIf(base -> base.startsWith("_abc.Iterable"));
            }
        } else {
            model.superclass().map(entry -> mappedReferenceName(entry.asInternalName().replace('/', '.')))
                .ifPresent(bases::add);
            model.interfaces().stream()
                .map(entry -> mappedReferenceName(entry.asInternalName().replace('/', '.')))
                .filter(Objects::nonNull)
                .forEach(bases::add);
        }
        return List.copyOf(new LinkedHashSet<>(bases));
    }

    /**
     * A base of an interface, whose stub is a {@code Protocol} and so can only extend protocols: a collection is the
     * {@code collections.abc} protocol it implements ({@code Iterable<String>} is {@code _abc.Iterable[str]}), a
     * stubbed type is itself, and a builtin that is no protocol ({@code list}, {@code dict}, {@code str}) is none.
     */
    private static String protocolBase(Signature.ClassTypeSig base, Map<String, String> typeVariables) {
        String protocol = switch (base.className()) {
            case JAVA_ITERABLE -> "_abc.Iterable";
            case JAVA_COLLECTION, JAVA_LIST, JAVA_SET -> "_abc.Collection";
            default -> BUILTIN_BASES.contains(base.className()) ? null : "";
        };
        if (protocol == null) {
            return null;
        }
        if (protocol.isEmpty()) {
            return renderSignature(base, typeVariables);
        }
        return base.typeArgs().isEmpty() ? protocol : protocol + "[" + base.typeArgs().stream()
            .map(argument -> renderTypeArgument(argument, typeVariables))
            .collect(Collectors.joining(", ")) + "]";
    }

    /**
     * Whether a stub names a Java base: one Python maps to a builtin ({@code Iterable<String>} is {@code list[str]}),
     * or a type the stubs define.
     *
     * @param internalName The base's internal name, such as {@code java/lang/Iterable}
     */
    private static boolean isStubbedBase(String internalName) {
        return BUILTIN_BASES.contains(internalName) || mappedReferenceName(internalName.replace('/', '.')) != null;
    }

    /**
     * The members of an annotation, {@code value} first and the rest by name.
     */
    private static List<MethodModel> annotationMembers(ClassModel model) {
        return model.methods().stream()
            .filter(candidate -> candidate.flags().has(AccessFlag.PUBLIC))
            .filter(candidate -> candidate.methodTypeSymbol().parameterCount() == 0)
            .filter(candidate -> !candidate.methodName().equalsString("<init>") && !candidate.methodName().equalsString("<clinit>"))
            .sorted(Comparator
                .comparing((MethodModel candidate) -> !candidate.methodName().equalsString("value"))
                .thenComparing(candidate -> candidate.methodName().stringValue()))
            .toList();
    }

    /**
     * The keyword each annotation member is passed by, keyed by the member's name. A member keeps its
     * own name, a keyword escaped ({@code None_}) unless another member already has that name; a member
     * Python cannot name ({@code $anchor}), or whose escaped name is taken, has none and is left out.
     */
    private static Map<String, String> annotationKeywords(List<String> memberNames) {
        Set<String> declared = new HashSet<>(memberNames);
        Map<String, String> keywords = new LinkedHashMap<>();
        for (String member : memberNames) {
            if (!isPythonIdentifier(member)) {
                continue;
            }
            // the declared name, a keyword escaped: an annotation member is passed by its name, so it is never renamed
            String keyword = escapeKeyword(member);
            if (keyword.equals(member) || !declared.contains(keyword)) {
                keywords.put(member, keyword);
            }
        }
        return keywords;
    }

    /**
     * A name for the receiver of an annotation call that no keyword of the call takes: {@code self},
     * unless the annotation has a member of that name.
     */
    private static String receiverName(Collection<String> keywords) {
        StringBuilder name = new StringBuilder("self");
        while (keywords.contains(name.toString())) {
            name.insert(0, '_');
        }
        return name.toString();
    }

    private static String renderAnnotationInvocation(List<MethodModel> members, Map<String, String> keywords) {
        String positional = null;
        List<String> keywordMembers = new ArrayList<>();
        for (MethodModel method : members) {
            String keyword = keywords.get(method.methodName().stringValue());
            if (keyword == null) {
                continue;
            }
            MethodSignature signature = method.findAttribute(Attributes.signature()).map(SignatureAttribute::asMethodSignature).orElse(null);
            String type = signature == null
                ? renderAnnotationMemberType(method.methodTypeSymbol().returnType())
                : renderAnnotationMemberSignature(signature.result());
            String member = keyword + ": " + type + " = ...";
            if (method.methodName().equalsString("value")) {
                positional = member;
            } else {
                keywordMembers.add(member);
            }
        }
        StringBuilder invocation = new StringBuilder();
        if (positional != null) {
            invocation.append(positional);
            if (!keywordMembers.isEmpty()) {
                invocation.append(", *, ");
            }
        } else if (!keywordMembers.isEmpty()) {
            invocation.append("*, ");
        }
        invocation.append(String.join(", ", keywordMembers));
        return invocation.toString();
    }

    private static String annotationDocumentation(List<MethodModel> annotationMembers,
                                                  Map<String, String> keywords,
                                                  SourceDocumentationParser.ParsedSourceDocumentation documentation) {
        StringBuilder text = new StringBuilder();
        if (documentation.classDocumentation() != null) {
            text.append(documentation.classDocumentation());
        }
        for (MethodModel member : annotationMembers) {
            String memberName = member.methodName().stringValue();
            // documented under the keyword the call signature gives the member
            String parameterName = keywords.get(memberName);
            String memberDocumentation = parameterName == null ? null : annotationMemberDocumentation(
                documentation.methodDocumentation(memberName, 0, List.of()));
            if (memberDocumentation == null || text.indexOf(":param " + parameterName + ":") >= 0) {
                continue;
            }
            if (!text.isEmpty()) {
                text.append("\n");
            }
            text.append(":param ").append(parameterName).append(": ").append(memberDocumentation);
        }
        return text.isEmpty() ? null : text.toString();
    }

    /**
     * Collapses an annotation member's Javadoc into a single {@code :param:} description, falling back to
     * its {@code @return} text when the member has no description (a common Javadoc style for members).
     */
    private static String annotationMemberDocumentation(String documentation) {
        if (documentation == null || documentation.isBlank()) {
            return null;
        }
        List<String> description = new ArrayList<>();
        String returnDescription = null;
        for (String line : documentation.split("\n")) {
            String stripped = line.strip();
            if (stripped.startsWith(":return:")) {
                returnDescription = stripped.substring(":return:".length()).strip();
            } else if (!stripped.isEmpty()) {
                description.add(stripped);
            }
        }
        String rendered = description.isEmpty() ? returnDescription : String.join(" ", description);
        return rendered == null || rendered.isBlank() ? null : rendered;
    }

    private static String renderAnnotationMemberSignature(Signature signature) {
        String rendered = renderSignature(signature, Map.of());
        if (rendered.startsWith(LIST_OPEN) && rendered.endsWith("]")) {
            String component = rendered.substring(5, rendered.length() - 1);
            if (!component.equals("str") && !component.equals("int") && !component.equals("bool") && !component.equals("float")) {
                component = anyCallable();
            }
            return component + " | list[" + component + "]";
        }
        if (rendered.equals("type")) {
            return anyType();
        }
        if (rendered.startsWith(TYPE_OPEN)) {
            return rendered;
        }
        if (rendered.matches("[A-Z][A-Za-z0-9_]*")) {
            return anyCallable();
        }
        return rendered;
    }

    private static String renderAnnotationMemberType(ClassDesc type) {
        String rendered = renderClassDesc(type);
        if (!type.isArray()) {
            if (rendered.equals("Class")) {
                return anyType();
            }
            return rendered;
        }
        String component = renderClassDesc(type.componentType());
        if (!component.equals("str") && !component.equals("int") && !component.equals("bool") && !component.equals("float")) {
            component = anyCallable();
        }
        return component + " | list[" + component + "]";
    }

    private static String renderParameters(MethodModel method,
                                           Map<String, String> typeVariables,
                                           SourceDocumentationParser.ParsedSourceDocumentation documentation,
                                           String ownerName) {
        MethodSignature signature = method.findAttribute(Attributes.signature()).map(SignatureAttribute::asMethodSignature).orElse(null);
        List<String> compiledNames = classFileParameterNames(method);
        List<String> documentationNames = method.methodName().equalsString(ConstantDescs.INIT_NAME)
            ? documentation.constructorParameterNames(ownerName, method.methodTypeSymbol().parameterCount(), parameterTypeSignature(method))
            : documentation.methodParameterNames(
                method.methodName().stringValue(), method.methodTypeSymbol().parameterCount(), parameterTypeSignature(method));
        // the generic signature omits the synthetic and implicit parameters the descriptor leads with (the
        // enclosing instance of an inner class constructor, for one), so it lines up with the descriptor's tail
        int signatureOffset = signature == null ? 0 : method.methodTypeSymbol().parameterCount() - signature.arguments().size();
        StringBuilder parameters = new StringBuilder();
        Set<String> usedNames = reservedParameterNames(!method.flags().has(AccessFlag.STATIC));
        for (int index = 0; index < method.methodTypeSymbol().parameterCount(); index++) {
            if (!parameters.isEmpty()) {
                parameters.append(", ");
            }
            // an implicit parameter (this$0, the enclosing instance) has no name Python can use
            String name = index < signatureOffset ? null : parameterName(index, compiledNames, documentationNames);
            String type = signature == null || index < signatureOffset ? renderClassDesc(method.methodTypeSymbol().parameterType(index))
                : renderSignature(signature.arguments().get(index - signatureOffset), typeVariables);
            parameters.append(uniqueParameterName(name, index, usedNames)).append(": ").append(type);
        }
        return parameters.toString();
    }

    private static String parameterName(int index, List<String> compiledNames, List<String> documentationNames) {
        String name = index < compiledNames.size() ? compiledNames.get(index) : null;
        if (name == null && index < documentationNames.size()) {
            name = documentationNames.get(index);
        }
        return name;
    }

    /**
     * The erased parameter types as simple names, matching {@link SourceDocumentationParser}'s keys. A nested
     * type's display name is its binary name ({@code PropertySource$Origin}), while source refers to it as
     * {@code Origin}.
     */
    static List<String> parameterTypeSignature(MethodModel method) {
        return method.methodTypeSymbol().parameterList().stream()
            .map(ClassDesc::displayName)
            .map(name -> name.substring(name.lastIndexOf('$') + 1))
            .toList();
    }

    private static List<String> classFileParameterNames(MethodModel method) {
        int parameterCount = method.methodTypeSymbol().parameterCount();
        return method.findAttribute(Attributes.methodParameters())
            .map(MethodParametersAttribute::parameters)
            // Implicit (outer instance, enum name/ordinal) parameters can make the attribute disagree with the descriptor.
            .filter(parameters -> parameters.size() == parameterCount)
            .map(parameters -> parameters.stream()
                .map(parameter -> parameter.name().map(Utf8Entry::stringValue).orElse(null))
                .toList())
            .orElse(List.of());
    }

    private static Map<String, String> typeVariables(List<Signature.TypeParam> parameters, String prefix) {
        Map<String, String> variables = new LinkedHashMap<>();
        for (Signature.TypeParam parameter : parameters) {
            variables.put(parameter.identifier(), prefix + "_" + sanitizeTypeVarSegment(parameter.identifier()));
        }
        return variables;
    }

    private static Set<TypeVarBinding> typeVarBindings(List<Signature.TypeParam> parameters,
                                                        Map<String, String> variables,
                                                        Map<String, String> inherited) {
        Set<TypeVarBinding> bindings = new LinkedHashSet<>();
        for (Signature.TypeParam parameter : parameters) {
            String identifier = parameter.identifier();
            String alias = variables.get(identifier);
            if (!inherited.containsKey(identifier) || !Objects.equals(inherited.get(identifier), alias)) {
                String bound = parameter.classBound().map(value -> renderSignature(value, variables)).orElse(typingAny());
                String declaration = typingAny().equals(bound)
                    ? alias + " = TypeVar(\"" + alias + "\")"
                    : alias + " = TypeVar(\"" + alias + "\", bound=" + bound + ")";
                bindings.add(new TypeVarBinding(alias, declaration, javaOptionalImports(declaration)));
            }
        }
        return bindings;
    }

    private static String renderSignature(Signature signature, Map<String, String> typeVariables) {
        if (signature instanceof Signature.TypeVarSig variable) {
            return typeVariables.getOrDefault(variable.identifier(), typingAny());
        }
        if (signature instanceof Signature.ArrayTypeSig array) {
            return LIST_OPEN + renderSignature(array.componentSignature(), typeVariables) + "]";
        }
        if (signature instanceof Signature.BaseTypeSig primitive) {
            return renderClassDesc(ClassDesc.ofDescriptor(String.valueOf(primitive.baseType())));
        }
        if (signature instanceof Signature.ClassTypeSig type) {
            String raw = switch (type.className()) {
                case JAVA_LIST, JAVA_COLLECTION, JAVA_SET, JAVA_ITERABLE -> "list";
                case "java/util/Map" -> "dict";
                case "java/lang/String", "java/lang/CharSequence" -> "str";
                // java.util.Optional, which Python receives as is: typing's Optional would tell a type checker
                // the value is T or None (#505). The alias leaves the name Optional to io.micronaut and jakarta types
                case "java/util/Optional" -> JAVA_OPTIONAL.get().name();
                case "java/lang/Class" -> "type";
                default -> mappedReferenceName(type.className().replace('/', '.'));
            };
            if (raw == null) {
                return typingAny();
            }
            if (type.typeArgs().isEmpty()) {
                // a raw java.util.Optional, such as List<Optional>'s argument, is generic in the stubs
                return "java/util/Optional".equals(type.className()) ? raw + "[" + typingAny() + "]" : raw;
            }
            return raw + "[" + type.typeArgs().stream().map(argument -> renderTypeArgument(argument, typeVariables)).collect(java.util.stream.Collectors.joining(", ")) + "]";
        }
        return typingAny();
    }

    /**
     * The import of {@code java.util.Optional} that a rendered stub or {@code TypeVar} declaration needs: it is
     * needed where the rendering of a Java signature produced its alias, which no generated type is named.
     */
    private static Set<ImportRef> javaOptionalImports(CharSequence rendered) {
        JavaOptionalAlias alias = JAVA_OPTIONAL.get();
        return alias.reference().matcher(rendered).find() ? Set.of(alias.importRef()) : Set.of();
    }

    private static String renderTypeArgument(Signature.TypeArg argument, Map<String, String> typeVariables) {
        if (argument instanceof Signature.TypeArg.Bounded bounded) {
            return renderSignature(bounded.boundType(), typeVariables);
        }
        return typingAny();
    }

    private static String renderClassDesc(ClassDesc type) {
        if (type.isArray()) {
            return LIST_OPEN + renderClassDesc(type.componentType()) + "]";
        }
        return switch (type.descriptorString()) {
            case "V" -> "None";
            case "Z" -> "bool";
            case "B", "S", "I", "J" -> "int";
            case "F", "D" -> "float";
            case "C", "Ljava/lang/String;", "Ljava/lang/CharSequence;" -> "str";
            case "Ljava/lang/Object;" -> typingAny();
            // a raw java.util.Optional, declared without type arguments, so without a generic signature
            case "Ljava/util/Optional;" -> JAVA_OPTIONAL.get().name() + "[" + typingAny() + "]";
            default -> mappedClassDescriptorName(type);
        };
    }

    private static String mappedClassDescriptorName(ClassDesc type) {
        return Objects.requireNonNullElse(mappedReferenceName(type.packageName() + "." + type.displayName()), typingAny());
    }

    /**
     * The name a stub refers to a Java type by, when the stubs map its package (Micronaut's and Jakarta's), or
     * {@code null} for another type, such as {@code java.lang.Object}, or one Python cannot name.
     *
     * @param binaryName A package-qualified binary name, nested types separated by {@code $}
     */
    private static String mappedReferenceName(String binaryName) {
        String packageName = packageName(binaryName);
        return packageName.equals(MICRONAUT_JAVA_PACKAGE) || packageName.startsWith("io.micronaut.")
            || packageName.equals(JAKARTA_JAVA_PACKAGE) || packageName.startsWith(JAKARTA_JAVA_PACKAGE + ".")
            ? referenceName(binaryName)
            : null;
    }

    private static String packageName(String className) {
        int separator = className.lastIndexOf('.');
        return separator < 0 ? "" : className.substring(0, separator);
    }

    private static String simpleName(String className) {
        className = className.replace('$', '.');
        int separator = className.lastIndexOf('.');
        return separator < 0 ? className : className.substring(separator + 1);
    }

    /**
     * The name a type is referenced by within its own module. A nested type keeps its enclosing
     * types, because that is how it is reached in Python: {@code Mapper.Mapping}, never
     * {@code Mapping}, which does not exist as a type of its own. The package goes, and a keyword is escaped
     * ({@code None_}).
     *
     * @param binaryName A package-qualified binary name, nested types separated by {@code $}
     * @return The dotted reference name, or {@code null} when Python cannot name the type
     */
    private static String referenceName(String binaryName) {
        if (!hasPythonTypeName(binaryName)) {
            return null;
        }
        return Arrays.stream(typeDisplayName(binaryName).split("\\$")).map(PythonIdeStubGenerator::escapeKeyword)
            .collect(Collectors.joining("."));
    }

    /**
     * The name a type is declared under in its stub: its simple name, escaped with a trailing underscore when it is a
     * keyword ({@code None_}), as the runtime names the module of a Java type.
     */
    private static String pythonSimpleName(String className) {
        return escapeKeyword(simpleName(className));
    }

    /**
     * Whether a stub can declare and reference a type: each type in its name, the enclosing ones included, is a
     * Python identifier, and a keyword's escaped name ({@code None_}) is not another type's own. A name Python never
     * binds ({@code __debug__}), or a keyword whose escaped name is taken, leaves the type out, and a reference to it
     * is typed {@code Any}.
     *
     * @param binaryName A package-qualified binary name, nested types separated by {@code $}
     * @return Whether Python can name the type
     */
    static boolean hasPythonTypeName(String binaryName) {
        if (!Arrays.stream(typeDisplayName(binaryName).split("\\$", -1)).allMatch(PythonIdeStubGenerator::isPythonIdentifier)) {
            return false;
        }
        // the module is named after the package, so each segment must be one too (io.micronaut.$events is not)
        String packageName = packageName(binaryName);
        if (!packageName.isEmpty()
            && !Arrays.stream(packageName.split("\\.", -1)).allMatch(PythonIdeStubGenerator::isPythonIdentifier)) {
            return false;
        }
        Set<String> withoutAlias = TYPES_WITHOUT_ALIAS.get();
        for (String name = binaryName; name != null; name = enclosingBinaryName(name)) {
            if (withoutAlias.contains(name)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The types named like a keyword whose escaped name another of the types has, in the same package or
     * enclosing type. The literal name is reserved first: {@code None_} names the class declared {@code None_}.
     *
     * @param classNames The binary names of the types being stubbed
     * @return The binary names of the keyword types left without a name
     */
    static Set<String> typesWithoutAlias(Set<String> classNames) {
        Set<String> withoutAlias = new HashSet<>();
        for (String className : classNames) {
            if (PYTHON_KEYWORDS.contains(simpleName(className)) && classNames.contains(className + "_")) {
                withoutAlias.add(className);
            }
        }
        return withoutAlias;
    }

    private static String typeDisplayName(String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }

    /**
     * The module-level symbol a type is imported under. For a nested type that is the outermost
     * type enclosing it, since only that one is a module-level name.
     *
     * @param displayName A name relative to its package, nested types separated by {@code $}
     * @return The importable symbol name
     */
    private static String importedName(String displayName) {
        String dotted = displayName.replace('$', '.');
        int separator = dotted.indexOf('.');
        return separator < 0 ? dotted : dotted.substring(0, separator);
    }

    private static String classNameFromEntry(String entry) {
        return entry.substring(0, entry.length() - ".class".length()).replace('/', '.');
    }

    private static List<PackageMapping> configuredPackageMappings(List<String> configuredPackages,
                                                                  List<WarningDetail> warnings) {
        LinkedHashMap<String, PackageMapping> mappings = new LinkedHashMap<>();
        for (String configuredPackage : configuredPackages) {
            String candidate = configuredPackage == null ? "" : configuredPackage.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            boolean matched = false;
            for (PackageMapping supported : SUPPORTED_PACKAGE_MAPPINGS) {
                if (candidate.equals(supported.javaPrefix()) || candidate.startsWith(supported.javaPrefix() + ".")) {
                    String suffix = candidate.substring(supported.javaPrefix().length());
                    mappings.putIfAbsent(candidate, new PackageMapping(candidate, supported.pythonPrefix() + suffix));
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                warnings.add(WarningDetail.of(
                    "Skipped unsupported IDE stub package '" + candidate + "'. Only io.micronaut and jakarta package roots are supported."
                ));
            }
        }
        return List.copyOf(mappings.values());
    }

    private static List<Pattern> configuredExcludePatterns(List<String> configuredPatterns,
                                                           List<WarningDetail> warnings) {
        if (configuredPatterns == null || configuredPatterns.isEmpty()) {
            return List.of();
        }
        LinkedHashMap<String, Pattern> patterns = new LinkedHashMap<>();
        for (String configuredPattern : configuredPatterns) {
            String candidate = configuredPattern == null ? "" : configuredPattern.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            try {
                patterns.putIfAbsent(candidate, wildcardPattern(candidate));
            } catch (Exception e) {
                warnings.add(WarningDetail.of(
                    "Skipped invalid IDE stub exclusion pattern '" + candidate + "'."
                ));
            }
        }
        return List.copyOf(patterns.values());
    }

    private static Pattern wildcardPattern(String pattern) {
        StringBuilder regex = new StringBuilder(pattern.length() * 2);
        regex.append("^");
        for (int i = 0; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            switch (ch) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append(".");
                case '.', '(', ')', '[', ']', '{', '}', '^', '$', '+', '|', '\\' -> regex.append("\\").append(ch);
                default -> regex.append(ch);
            }
        }
        regex.append("$");
        return Pattern.compile(regex.toString());
    }

    private static boolean isExcludedTypeName(String className, List<Pattern> excludePatterns) {
        for (Pattern excludePattern : excludePatterns) {
            if (excludePattern.matcher(className).matches()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIgnoredLinkageFailure(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (containsKotlinReference(current.getClass().getName())) {
                return true;
            }
            String message = current.getMessage();
            if (containsKotlinReference(message)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean containsKotlinReference(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String normalized = value.replace('/', '.');
        return normalized.contains("kotlin.")
            || normalized.contains("kotlinx.");
    }

    private static TypeDescriptor describeType(LoadedType loadedType,
                                               Map<String, SymbolRef> symbolRegistry) {
        Class<?> type = loadedType.type();
        String mappedModule = loadedType.moduleName();
        if (type.isAnnotation()) {
            return renderAnnotation(type, mappedModule, loadedType.documentation().classDocumentation(), symbolRegistry);
        }
        if (type.isEnum()) {
            return new TypeDescriptor(
                mappedModule,
                type.getSimpleName(),
                renderEnum(type, loadedType.documentation().classDocumentation()),
                Set.of(),
                Set.of(),
                false,
                true
            );
        }
        return renderClass(type, mappedModule, loadedType.documentation(), symbolRegistry);
    }

    private static TypeDescriptor renderAnnotation(Class<?> type,
                                                   String currentModule,
                                                   String documentation,
                                                   Map<String, SymbolRef> symbolRegistry) {
        StringBuilder builder = new StringBuilder();
        Set<ImportRef> imports = new LinkedHashSet<>();
        String invocation = renderAnnotationInvocation(type, currentModule, symbolRegistry, imports, false);
        if (invocation != null) {
            builder.append("@overload\n");
            builder.append("def ").append(type.getSimpleName()).append("(");
            if (!invocation.isBlank()) {
                builder.append(invocation);
            }
            builder.append(")").append(ANNOTATION_CALL_RETURN).append(ELLIPSIS_BODY);
        }
        builder.append("@overload\n");
        builder.append("def ").append(type.getSimpleName()).append("(target: _T, /) -> _T: ...\n");
        builder.append("def ").append(type.getSimpleName()).append("(").append(anyArguments()).append(") -> Callable[[_T], _T] | _T");
        appendCallableBody(builder, documentation, "");
        return new TypeDescriptor(currentModule, type.getSimpleName(), builder.toString(), Set.copyOf(imports), Set.of(), true, false);
    }

    private static String renderAnnotationInvocation(Class<?> type,
                                                     String currentModule,
                                                     Map<String, SymbolRef> symbolRegistry,
                                                     Set<ImportRef> imports,
                                                     boolean includeReceiver) {
        final Method[] members;
        try {
            members = type.getDeclaredMethods();
        } catch (LinkageError e) {
            return includeReceiver ? "self" : null;
        }
        Arrays.sort(members, Comparator.comparing(Method::getName));
        List<String> keywordArguments = new ArrayList<>();
        String positional = null;
        for (Method member : members) {
            if (!Modifier.isPublic(member.getModifiers()) || member.isSynthetic() || member.getParameterCount() != 0) {
                continue;
            }
            MappedType mappedType = mapAnnotationMemberType(member.getGenericReturnType(), currentModule, symbolRegistry);
            imports.addAll(mappedType.imports());
            String rendered = sanitizeParameterName(member.getName(), keywordArguments.size()) + ": " + mappedType.rendered();
            if (member.getDefaultValue() != null) {
                rendered += " = ...";
            }
            if ("value".equals(member.getName())) {
                positional = rendered;
            } else {
                keywordArguments.add(rendered);
            }
        }
        StringBuilder builder = new StringBuilder();
        if (includeReceiver) {
            builder.append("self");
        }
        if (positional != null) {
            if (!builder.isEmpty()) {
                builder.append(", ");
            }
            builder.append(positional);
            if (!keywordArguments.isEmpty()) {
                builder.append(", *, ");
            }
        } else if (!keywordArguments.isEmpty()) {
            if (!builder.isEmpty()) {
                builder.append(", ");
            }
            builder.append("*, ");
        }
        if (!keywordArguments.isEmpty()) {
            builder.append(String.join(", ", keywordArguments));
        }
        return builder.toString();
    }

    private static MappedType mapAnnotationMemberType(Type type,
                                                      String currentModule,
                                                      Map<String, SymbolRef> symbolRegistry) {
        MappedType mappedType = mapType(type, currentModule, symbolRegistry);
        String scalarType = annotationScalarType(type, currentModule, symbolRegistry);
        if (scalarType == null || scalarType.equals(mappedType.rendered())) {
            return mappedType;
        }
        return new MappedType(scalarType + " | " + mappedType.rendered(), mappedType.imports());
    }

    private static String annotationScalarType(Type type,
                                               String currentModule,
                                               Map<String, SymbolRef> symbolRegistry) {
        if (type instanceof Class<?> cls && cls.isArray()) {
            return mapClass(cls.getComponentType(), currentModule, symbolRegistry).rendered();
        }
        if (type instanceof GenericArrayType genericArrayType) {
            return mapType(genericArrayType.getGenericComponentType(), currentModule, symbolRegistry).rendered();
        }
        if (type instanceof ParameterizedType parameterizedType && parameterizedType.getRawType() instanceof Class<?> rawClass) {
            if (List.class.isAssignableFrom(rawClass) || Set.class.isAssignableFrom(rawClass) || Iterable.class.isAssignableFrom(rawClass)) {
                Type[] arguments = parameterizedType.getActualTypeArguments();
                return firstTypeArgument(arguments, currentModule, symbolRegistry, GenericTypeContext.empty()).rendered();
            }
        }
        return null;
    }

    private static String renderEnum(Class<?> type, String documentation) {
        StringBuilder builder = new StringBuilder();
        builder.append(CLASS_KEYWORD).append(type.getSimpleName()).append("(Enum):\n");
        appendDocstring(builder, documentation, "    ");
        Object[] constants = type.getEnumConstants();
        if (constants == null || constants.length == 0) {
            builder.append(EMPTY_CLASS_BODY);
            return builder.toString();
        }
        for (Object constant : constants) {
            builder.append("    ")
                .append(((Enum<?>) constant).name())
                .append(" = ...\n");
        }
        return builder.toString();
    }

    private static TypeDescriptor renderClass(Class<?> type,
                                              String currentModule,
                                              SourceDocumentationParser.ParsedSourceDocumentation documentation,
                                              Map<String, SymbolRef> symbolRegistry) {
        StringBuilder builder = new StringBuilder();
        Set<ImportRef> imports = new LinkedHashSet<>();
        GenericTypeContext classGenericContext = classTypeContext(type, currentModule, symbolRegistry);
        Set<TypeVarBinding> typeVarBindings = new LinkedHashSet<>(classGenericContext.bindings().values());
        classGenericContext.bindings().values().forEach(binding -> imports.addAll(binding.imports()));
        builder.append(CLASS_KEYWORD).append(type.getSimpleName());
        List<String> classBases = classBases(type, currentModule, symbolRegistry, imports, classGenericContext);
        if (!classBases.isEmpty()) {
            builder.append("(").append(String.join(", ", classBases)).append(")");
        }
        builder.append(":\n");
        appendDocstring(builder, documentation.classDocumentation(), "    ");
        boolean hasMembers = false;
        hasMembers |= renderFields(builder, type, currentModule, symbolRegistry, imports, classGenericContext, documentation);
        if (!type.isInterface()) {
            hasMembers |= renderConstructors(builder, type, currentModule, symbolRegistry, imports, classGenericContext, documentation);
        }
        hasMembers |= renderMethods(builder, type, currentModule, symbolRegistry, imports, classGenericContext, typeVarBindings, documentation);
        if (!hasMembers) {
            builder.append(EMPTY_CLASS_BODY);
        }
        return new TypeDescriptor(currentModule, type.getSimpleName(), builder.toString(), Set.copyOf(imports), Set.copyOf(typeVarBindings), false, false);
    }

    private static List<String> classBases(Class<?> type,
                                           String currentModule,
                                           Map<String, SymbolRef> symbolRegistry,
                                           Set<ImportRef> imports,
                                           GenericTypeContext genericContext) {
        LinkedHashSet<String> bases = new LinkedHashSet<>();
        String superType = renderBaseType(type.getGenericSuperclass(), currentModule, symbolRegistry, imports, genericContext);
        if (superType != null && !superType.isBlank()) {
            bases.add(superType);
        }
        for (Type interfaceType : type.getGenericInterfaces()) {
            String rendered = renderBaseType(interfaceType, currentModule, symbolRegistry, imports, genericContext);
            if (rendered != null && !rendered.isBlank()) {
                bases.add(rendered);
            }
        }
        // Protocol comes after the protocols an interface extends, the only order Python can linearize
        String genericBase = type.isInterface() ? protocolBase(genericContext) : genericBase(genericContext);
        if (!genericBase.isEmpty()) {
            bases.add(genericBase);
        }
        return List.copyOf(bases);
    }

    private static String renderBaseType(Type type,
                                         String currentModule,
                                         Map<String, SymbolRef> symbolRegistry,
                                         Set<ImportRef> imports,
                                         GenericTypeContext genericContext) {
        if (type == null) {
            return null;
        }
        if (type instanceof Class<?> cls && cls == Object.class) {
            return null;
        }
        MappedType mappedType = mapType(type, currentModule, symbolRegistry, genericContext);
        if (typingAny().equals(mappedType.rendered())) {
            return null;
        }
        imports.addAll(mappedType.imports());
        return mappedType.rendered();
    }

    private static boolean renderFields(StringBuilder builder,
                                        Class<?> type,
                                        String currentModule,
                                        Map<String, SymbolRef> symbolRegistry,
                                        Set<ImportRef> imports,
                                        GenericTypeContext genericContext,
                                        SourceDocumentationParser.ParsedSourceDocumentation documentation) {
        Field[] fields = type.getDeclaredFields();
        Arrays.sort(fields, Comparator.comparing(Field::getName));
        boolean emittedAny = false;
        for (Field field : fields) {
            if (!Modifier.isPublic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            MappedType mappedType = mapType(field.getGenericType(), currentModule, symbolRegistry, genericContext);
            imports.addAll(mappedType.imports());
            appendIndentedComment(builder, documentation.fieldDocumentation(field.getName()), "    ");
            builder.append("    ")
                .append(field.getName())
                .append(": ");
            if (Modifier.isStatic(field.getModifiers())) {
                builder.append("ClassVar[").append(mappedType.rendered()).append("]");
            } else {
                builder.append(mappedType.rendered());
            }
            builder.append("\n");
            emittedAny = true;
        }
        return emittedAny;
    }

    private static boolean renderConstructors(StringBuilder builder,
                                              Class<?> type,
                                              String currentModule,
                                              Map<String, SymbolRef> symbolRegistry,
                                              Set<ImportRef> imports,
                                              GenericTypeContext genericContext,
                                              SourceDocumentationParser.ParsedSourceDocumentation documentation) {
        Constructor<?>[] constructors = type.getDeclaredConstructors();
        Arrays.sort(constructors, Comparator.<Constructor<?>>comparingInt(Constructor::getParameterCount)
            .thenComparing(constructor -> erasedDescriptor(constructor.getParameterTypes(), void.class)));
        List<Constructor<?>> publicConstructors = Arrays.stream(constructors)
            .filter(constructor -> Modifier.isPublic(constructor.getModifiers()))
            .filter(constructor -> !constructor.isSynthetic())
            .toList();
        if (publicConstructors.isEmpty()) {
            builder.append(anyInitializer() + ELLIPSIS_BODY);
            return true;
        }
        boolean overloaded = publicConstructors.size() > 1;
        List<String> constructorDocs = new ArrayList<>();
        for (Constructor<?> constructor : publicConstructors) {
            List<String> parameterTypes = parameterTypeSignature(constructor.getParameterTypes());
            String renderedParameters = renderParameters(
                constructor.getParameters(),
                currentModule,
                symbolRegistry,
                imports,
                genericContext,
                documentation.constructorParameterNames(type.getSimpleName(), constructor.getParameterCount(), parameterTypes)
            );
            String constructorDocumentation = documentation.constructorDocumentation(type.getSimpleName(), constructor.getParameterCount(), parameterTypes);
            if (constructorDocumentation != null && !constructorDocumentation.isBlank()) {
                constructorDocs.add(constructorDocumentation);
            }
            if (overloaded) {
                builder.append("    @overload\n");
            }
            builder.append("    def __init__(self");
            if (!renderedParameters.isEmpty()) {
                builder.append(", ").append(renderedParameters);
            }
            builder.append(RETURNS_NONE);
            if (overloaded) {
                builder.append(ELLIPSIS_BODY);
            } else {
                appendCallableBody(builder, constructorDocumentation, "    ");
            }
        }
        if (overloaded) {
            builder.append(anyInitializer());
            appendCallableBody(builder, firstDocumentation(constructorDocs), "    ");
        }
        return true;
    }

    private static boolean renderMethods(StringBuilder builder,
                                         Class<?> type,
                                         String currentModule,
                                         Map<String, SymbolRef> symbolRegistry,
                                         Set<ImportRef> imports,
                                         GenericTypeContext classGenericContext,
                                         Set<TypeVarBinding> typeVarBindings,
                                         SourceDocumentationParser.ParsedSourceDocumentation documentation) {
        Method[] methods = type.getDeclaredMethods();
        // getDeclaredMethods() has no defined order, so same-arity overloads are ordered by their erased descriptor.
        Arrays.sort(methods, Comparator.comparing(Method::getName)
            .thenComparingInt(Method::getParameterCount)
            .thenComparing(method -> erasedDescriptor(method.getParameterTypes(), method.getReturnType())));
        Map<MethodGroupKey, List<Method>> grouped = new LinkedHashMap<>();
        for (Method method : methods) {
            if (!Modifier.isPublic(method.getModifiers()) || method.isSynthetic() || method.isBridge()) {
                continue;
            }
            grouped.computeIfAbsent(
                new MethodGroupKey(method.getName(), Modifier.isStatic(method.getModifiers())),
                ignored -> new ArrayList<>()
            ).add(method);
        }
        boolean emittedAny = false;
        for (Map.Entry<MethodGroupKey, List<Method>> entry : grouped.entrySet()) {
            List<Method> overloads = entry.getValue();
            boolean overloaded = overloads.size() > 1;
            List<RenderedMethod> renderedOverloads = new ArrayList<>(overloads.size());
            for (Method method : overloads) {
                GenericTypeContext genericContext = combineContexts(
                    classGenericContext,
                    methodTypeContext(type, method, currentModule, symbolRegistry)
                );
                typeVarBindings.addAll(genericContext.bindings().values());
                genericContext.bindings().values().forEach(binding -> imports.addAll(binding.imports()));
                List<String> parameterTypes = parameterTypeSignature(method.getParameterTypes());
                MappedType returnType = mapType(method.getGenericReturnType(), currentModule, symbolRegistry, genericContext);
                imports.addAll(returnType.imports());
                String renderedParameters = renderParameters(
                    method.getParameters(),
                    currentModule,
                    symbolRegistry,
                    imports,
                    genericContext,
                    documentation.methodParameterNames(method.getName(), method.getParameterCount(), parameterTypes)
                );
                String methodDocumentation = documentation.methodDocumentation(method.getName(), method.getParameterCount(), parameterTypes);
                renderedOverloads.add(new RenderedMethod(
                    renderedParameters,
                    returnType.rendered(),
                    methodDocumentation
                ));
                if (overloaded) {
                    builder.append("    @overload\n");
                }
                if (entry.getKey().isStatic()) {
                    builder.append("    @staticmethod\n");
                    builder.append(DEF)
                        .append(escapeKeyword(method.getName()))
                        .append("(")
                        .append(renderedParameters)
                        .append(RETURNS)
                        .append(returnType.rendered());
                    if (overloaded) {
                        builder.append(ELLIPSIS_BODY);
                    } else {
                        appendCallableBody(builder, methodDocumentation, "    ");
                    }
                } else {
                    builder.append(DEF)
                        .append(escapeKeyword(method.getName()))
                        .append("(self");
                    if (!renderedParameters.isEmpty()) {
                        builder.append(", ").append(renderedParameters);
                    }
                    builder.append(RETURNS)
                        .append(returnType.rendered());
                    if (overloaded) {
                        builder.append(ELLIPSIS_BODY);
                    } else {
                        appendCallableBody(builder, methodDocumentation, "    ");
                    }
                }
                emittedAny = true;
            }
            if (overloaded) {
                appendOverloadImplementation(builder, entry.getKey(), renderedOverloads);
            }
        }
        return emittedAny;
    }

    private static void appendOverloadImplementation(StringBuilder builder,
                                                     MethodGroupKey key,
                                                     List<RenderedMethod> renderedOverloads) {
        String returnType = mergedReturnType(renderedOverloads);
        String documentation = mergeOverloadDocumentation(key.name(), renderedOverloads);
        if (key.isStatic()) {
            builder.append("    @staticmethod\n");
            builder.append(DEF)
                .append(escapeKeyword(key.name()))
                .append("(").append(anyArguments()).append(RETURNS)
                .append(returnType);
            appendCallableBody(builder, documentation, "    ");
            return;
        }
        builder.append(DEF)
            .append(escapeKeyword(key.name()))
            .append("(self, ").append(anyArguments()).append(RETURNS)
            .append(returnType);
        appendCallableBody(builder, documentation, "    ");
    }

    private static String mergedReturnType(List<RenderedMethod> renderedMethods) {
        LinkedHashSet<String> returnTypes = new LinkedHashSet<>();
        for (RenderedMethod renderedMethod : renderedMethods) {
            returnTypes.add(renderedMethod.returnType());
        }
        return String.join(" | ", returnTypes);
    }

    private static String firstDocumentation(List<String> documentation) {
        for (String candidate : documentation) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return null;
    }

    private static String mergeOverloadDocumentation(String methodName,
                                                     List<RenderedMethod> renderedMethods) {
        List<String> docs = renderedMethods.stream()
            .map(RenderedMethod::documentation)
            .filter(Objects::nonNull)
            .map(String::strip)
            .filter(text -> !text.isEmpty())
            .distinct()
            .toList();
        if (docs.isEmpty()) {
            return null;
        }
        if (docs.size() == 1) {
            return docs.getFirst();
        }
        StringBuilder builder = new StringBuilder();
        builder.append("Overloads for `").append(methodName).append("`:\n");
        for (int i = 0; i < docs.size(); i++) {
            if (i > 0) {
                builder.append("\n\n");
            }
            builder.append(docs.get(i));
        }
        return builder.toString();
    }

    private static String renderParameters(Parameter[] parameters,
                                           String currentModule,
                                           Map<String, SymbolRef> symbolRegistry,
                                           Set<ImportRef> imports,
                                           GenericTypeContext genericContext,
                                           List<String> sourceParameterNames) {
        if (parameters == null || parameters.length == 0) {
            return "";
        }
        List<String> rendered = new ArrayList<>(parameters.length);
        for (int i = 0; i < parameters.length; i++) {
            Parameter parameter = parameters[i];
            MappedType mappedType = mapType(parameter.getParameterizedType(), currentModule, symbolRegistry, genericContext);
            imports.addAll(mappedType.imports());
            String candidateName = parameter.isNamePresent() ? parameter.getName() : null;
            if (candidateName == null
                && sourceParameterNames != null
                && i < sourceParameterNames.size()) {
                candidateName = sourceParameterNames.get(i);
            }
            rendered.add(sanitizeParameterName(candidateName, i) + ": " + mappedType.rendered());
        }
        return String.join(", ", rendered);
    }

    /**
     * The names a signature cannot give a parameter: {@code self}, the receiver of a constructor or an instance
     * method. A static method has no receiver, so its parameter keeps the name.
     *
     * @param receiver Whether the signature has a receiver
     * @return The reserved names, which the caller adds to
     */
    private static Set<String> reservedParameterNames(boolean receiver) {
        Set<String> names = new HashSet<>();
        if (receiver) {
            names.add("self");
        }
        return names;
    }

    /**
     * A parameter name Python accepts that no earlier parameter of the signature has: Python rejects a
     * signature that repeats one, as {@code None} and {@code None_} would once {@code None} is escaped.
     */
    private static String uniqueParameterName(String candidate, int index, Set<String> usedNames) {
        String name = sanitizeParameterName(candidate, index);
        if (usedNames.add(name)) {
            return name;
        }
        StringBuilder unique = new StringBuilder("arg").append(index);
        while (!usedNames.add(unique.toString())) {
            unique.append('_');
        }
        return unique.toString();
    }

    /**
     * A parameter name Python accepts. A name that is no Python identifier is a compiler's
     * ({@code this$0}, the enclosing instance) or one only Java can spell, so the parameter is
     * positional and named by its index.
     */
    private static String sanitizeParameterName(String candidate, int index) {
        if (candidate == null || candidate.isBlank() || SYNTHETIC_PARAMETER_NAME.matcher(candidate).matches()
            || !isPythonIdentifier(candidate)) {
            return "arg" + index;
        }
        // the soft keywords match and case are valid names, escaped as they always were
        return PYTHON_KEYWORDS.contains(candidate) || "match".equals(candidate) || "case".equals(candidate)
            ? candidate + "_"
            : candidate;
    }

    private static String erasedDescriptor(Class<?>[] parameterTypes, Class<?> returnType) {
        return java.lang.invoke.MethodType.methodType(returnType, parameterTypes).toMethodDescriptorString();
    }

    private static List<String> parameterTypeSignature(Type[] parameterTypes) {
        if (parameterTypes == null || parameterTypes.length == 0) {
            return List.of();
        }
        List<String> signature = new ArrayList<>(parameterTypes.length);
        for (Type parameterType : parameterTypes) {
            signature.add(normalizeTypeSignature(parameterType));
        }
        return List.copyOf(signature);
    }

    private static String normalizeTypeSignature(Type type) {
        if (type instanceof Class<?> cls) {
            if (cls.isArray()) {
                return normalizeTypeSignature(cls.getComponentType()) + "[]";
            }
            return cls.isPrimitive() ? cls.getName() : cls.getSimpleName();
        }
        if (type instanceof ParameterizedType parameterizedType) {
            return normalizeTypeSignature(parameterizedType.getRawType());
        }
        String name = type == null ? "Any" : type.getTypeName();
        int genericIndex = name.indexOf('<');
        if (genericIndex > -1) {
            name = name.substring(0, genericIndex);
        }
        if (name.endsWith("[]")) {
            String component = name.substring(0, name.length() - 2);
            int dotIndex = component.lastIndexOf('.');
            return (dotIndex > -1 ? component.substring(dotIndex + 1) : component) + "[]";
        }
        int dotIndex = name.lastIndexOf('.');
        return dotIndex > -1 ? name.substring(dotIndex + 1) : name;
    }

    private static MappedType mapType(Type type,
                                      String currentModule,
                                      Map<String, SymbolRef> symbolRegistry) {
        return mapType(type, currentModule, symbolRegistry, GenericTypeContext.empty());
    }

    private static MappedType mapType(Type type,
                                      String currentModule,
                                      Map<String, SymbolRef> symbolRegistry,
                                      GenericTypeContext genericContext) {
        return mapType(type, currentModule, symbolRegistry, genericContext, java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static MappedType mapType(Type type,
                                      String currentModule,
                                      Map<String, SymbolRef> symbolRegistry,
                                      GenericTypeContext genericContext,
                                      Set<Type> visiting) {
        if (type == null) {
            return MappedType.any();
        }
        if (!visiting.add(type)) {
            return MappedType.any();
        }
        try {
            if (type instanceof Class<?> cls) {
                return mapClass(cls, currentModule, symbolRegistry);
            }
            if (type instanceof ParameterizedType parameterizedType && parameterizedType.getRawType() instanceof Class<?> rawClass) {
                return mapParameterized(rawClass, parameterizedType.getActualTypeArguments(), currentModule, symbolRegistry, genericContext, visiting);
            }
            if (type instanceof TypeVariable<?> typeVariable) {
                TypeVarBinding binding = genericContext.bindings().get(typeVariable);
                return binding != null
                    ? new MappedType(binding.name(), Set.of())
                    : firstUsefulBound(typeVariable.getBounds(), currentModule, symbolRegistry, genericContext, visiting);
            }
            if (type instanceof WildcardType wildcardType) {
                return mapWildcard(wildcardType, currentModule, symbolRegistry, genericContext, visiting);
            }
            if (type instanceof GenericArrayType genericArrayType) {
                MappedType componentType = mapType(genericArrayType.getGenericComponentType(), currentModule, symbolRegistry, genericContext, visiting);
                return new MappedType(LIST_OPEN + componentType.rendered() + "]", componentType.imports());
            }
            return MappedType.any();
        } finally {
            visiting.remove(type);
        }
    }

    /**
     * A parameterized type: a collection, map, {@code Optional} or {@code Class} as Python's, else the mapped raw
     * type with its mapped arguments.
     */
    private static MappedType mapParameterized(Class<?> rawClass,
                                               Type[] arguments,
                                               String currentModule,
                                               Map<String, SymbolRef> symbolRegistry,
                                               GenericTypeContext genericContext,
                                               Set<Type> visiting) {
        if (List.class.isAssignableFrom(rawClass) || Set.class.isAssignableFrom(rawClass) || Iterable.class.isAssignableFrom(rawClass)) {
            MappedType firstType = firstTypeArgument(arguments, currentModule, symbolRegistry, genericContext, visiting);
            return new MappedType(LIST_OPEN + firstType.rendered() + "]", firstType.imports());
        }
        if (Map.class.isAssignableFrom(rawClass)) {
            MappedType keyType = arguments.length > 0 ? mapType(arguments[0], currentModule, symbolRegistry, genericContext, visiting) : MappedType.any();
            MappedType valueType = arguments.length > 1 ? mapType(arguments[1], currentModule, symbolRegistry, genericContext, visiting) : MappedType.any();
            Set<ImportRef> imports = new LinkedHashSet<>();
            imports.addAll(keyType.imports());
            imports.addAll(valueType.imports());
            return new MappedType("dict[" + keyType.rendered() + ", " + valueType.rendered() + "]", Set.copyOf(imports));
        }
        if (java.util.Optional.class.isAssignableFrom(rawClass)) {
            MappedType firstType = firstTypeArgument(arguments, currentModule, symbolRegistry, genericContext, visiting);
            // java.util.Optional, which Python receives as is: typing's Optional would tell a type
            // checker the value is T or None (#505). It is imported under its own alias, so that an
            // io.micronaut or jakarta type named Optional keeps its name
            Set<ImportRef> imports = new LinkedHashSet<>(firstType.imports());
            JavaOptionalAlias alias = JAVA_OPTIONAL.get();
            imports.add(alias.importRef());
            return new MappedType(alias.name() + "[" + firstType.rendered() + "]", Set.copyOf(imports));
        }
        if (rawClass == Class.class) {
            MappedType firstType = firstTypeArgument(arguments, currentModule, symbolRegistry, genericContext, visiting);
            return new MappedType(TYPE_OPEN + firstType.rendered() + "]", firstType.imports());
        }
        MappedType rawMapped = mapClass(rawClass, currentModule, symbolRegistry);
        if (typingAny().equals(rawMapped.rendered()) || arguments.length == 0) {
            return rawMapped;
        }
        List<String> renderedArguments = new ArrayList<>(arguments.length);
        Set<ImportRef> imports = new LinkedHashSet<>(rawMapped.imports());
        for (Type argument : arguments) {
            MappedType mappedArgument = mapType(argument, currentModule, symbolRegistry, genericContext, visiting);
            imports.addAll(mappedArgument.imports());
            renderedArguments.add(mappedArgument.rendered());
        }
        return new MappedType(rawMapped.rendered() + "[" + String.join(", ", renderedArguments) + "]", Set.copyOf(imports));
    }

    /**
     * A wildcard as its upper bound other than {@code Object}, else its lower bound, else {@code Any}.
     */
    private static MappedType mapWildcard(WildcardType wildcardType,
                                          String currentModule,
                                          Map<String, SymbolRef> symbolRegistry,
                                          GenericTypeContext genericContext,
                                          Set<Type> visiting) {
        Type[] upperBounds = wildcardType.getUpperBounds();
        if (upperBounds.length > 0 && upperBounds[0] != Object.class) {
            return mapType(upperBounds[0], currentModule, symbolRegistry, genericContext, visiting);
        }
        Type[] lowerBounds = wildcardType.getLowerBounds();
        return lowerBounds.length > 0
            ? mapType(lowerBounds[0], currentModule, symbolRegistry, genericContext, visiting)
            : MappedType.any();
    }

    private static MappedType firstUsefulBound(Type[] bounds,
                                               String currentModule,
                                               Map<String, SymbolRef> symbolRegistry,
                                               GenericTypeContext genericContext) {
        return firstUsefulBound(bounds, currentModule, symbolRegistry, genericContext, java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static MappedType firstUsefulBound(Type[] bounds,
                                               String currentModule,
                                               Map<String, SymbolRef> symbolRegistry,
                                               GenericTypeContext genericContext,
                                               Set<Type> visiting) {
        if (bounds == null || bounds.length == 0) {
            return MappedType.any();
        }
        for (Type bound : bounds) {
            if (bound == Object.class) {
                continue;
            }
            return mapType(bound, currentModule, symbolRegistry, genericContext, visiting);
        }
        return MappedType.any();
    }

    private static MappedType firstTypeArgument(Type[] arguments,
                                                String currentModule,
                                                Map<String, SymbolRef> symbolRegistry,
                                                GenericTypeContext genericContext) {
        return firstTypeArgument(arguments, currentModule, symbolRegistry, genericContext, java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static MappedType firstTypeArgument(Type[] arguments,
                                                String currentModule,
                                                Map<String, SymbolRef> symbolRegistry,
                                                GenericTypeContext genericContext,
                                                Set<Type> visiting) {
        return arguments.length == 0 ? MappedType.any() : mapType(arguments[0], currentModule, symbolRegistry, genericContext, visiting);
    }

    private static MappedType mapClass(Class<?> cls,
                                       String currentModule,
                                       Map<String, SymbolRef> symbolRegistry) {
        if (cls == void.class || cls == Void.class) {
            return new MappedType("None", Set.of());
        }
        if (cls == boolean.class || cls == Boolean.class) {
            return new MappedType("bool", Set.of());
        }
        if (cls == byte.class || cls == short.class || cls == int.class || cls == long.class
            || Number.class.isAssignableFrom(cls) && cls != Float.class && cls != Double.class) {
            return new MappedType("int", Set.of());
        }
        if (cls == float.class || cls == double.class || cls == Float.class || cls == Double.class) {
            return new MappedType("float", Set.of());
        }
        if (cls == String.class || cls == char.class || cls == Character.class) {
            return new MappedType("str", Set.of());
        }
        if (cls.isAnnotation()) {
            return new MappedType(anyCallable(), Set.of());
        }
        SymbolRef symbolRef = symbolRegistry.get(cls.getName());
        if (symbolRef != null) {
            if (Objects.equals(symbolRef.moduleName(), currentModule)) {
                return new MappedType(symbolRef.symbolName(), Set.of());
            }
            return new MappedType(
                symbolRef.symbolName(),
                Set.of(new ImportRef(symbolRef.moduleName(), symbolRef.symbolName()))
            );
        }
        if (CharSequence.class.isAssignableFrom(cls)) {
            return new MappedType("str", Set.of());
        }
        if (cls == Class.class) {
            return new MappedType(anyType(), Set.of());
        }
        if (cls.isArray()) {
            MappedType componentType = mapClass(cls.getComponentType(), currentModule, symbolRegistry);
            return new MappedType(LIST_OPEN + componentType.rendered() + "]", componentType.imports());
        }
        if (cls == Object.class) {
            return MappedType.any();
        }
        return MappedType.any();
    }

    /**
     * Adds the packages of the facades' members the configured packages do not cover, each under the module
     * the runtime serves it as: without a leading {@code io.}, keyword segments suffixed by an underscore.
     */
    private static List<PackageMapping> withFacadePackages(List<PackageMapping> packageMappings, Set<String> facadePackages) {
        List<PackageMapping> mappings = new ArrayList<>(packageMappings);
        for (String javaPackage : facadePackages) {
            if (mapPackage(javaPackage, mappings) == null) {
                String pythonName = javaPackage.startsWith("io.") ? javaPackage.substring(3) : javaPackage;
                mappings.add(new PackageMapping(javaPackage, pythonName));
            }
        }
        return List.copyOf(mappings);
    }

    /**
     * The documentation of the Java types the facades export, read from the sources jar of the jar declaring each.
     */
    private static final class ClassDocumentation implements AutoCloseable {
        private final List<ResolvedArtifact> jars;
        private final List<WarningDetail> warnings;
        private final Map<ResolvedArtifact, ZipFile> binaryZips = new HashMap<>();
        private final Map<ResolvedArtifact, ZipFile> sourceZips = new HashMap<>();
        private final Map<String, SourceDocumentationParser.ParsedSourceDocumentation> parsed = new HashMap<>();

        ClassDocumentation(List<ResolvedArtifact> jars, List<WarningDetail> warnings) {
            this.jars = jars;
            this.warnings = warnings;
        }

        SourceDocumentationParser.ParsedSourceDocumentation of(String binaryName) {
            return parsed.computeIfAbsent(binaryName, this::read);
        }

        private SourceDocumentationParser.ParsedSourceDocumentation read(String binaryName) {
            String entry = binaryName.replace('.', '/') + ".class";
            for (ResolvedArtifact jar : jars) {
                if (jar.sourceJar() == null) {
                    continue;
                }
                try {
                    ZipFile binary = binaryZips.computeIfAbsent(jar, this::open);
                    if (binary == null || binary.getEntry(entry) == null) {
                        continue;
                    }
                    ZipFile source = sourceZips.computeIfAbsent(jar, artifact -> open(artifact.sourceJar()));
                    return sourceDocumentation(source, binaryName, warnings);
                } catch (RuntimeException e) {
                    warnings.add(WarningDetail.fromThrowable("Skipped the documentation of " + binaryName, e));
                    return null;
                }
            }
            return null;
        }

        private ZipFile open(ResolvedArtifact artifact) {
            return open(artifact.binaryJar());
        }

        private ZipFile open(Path path) {
            try {
                return new ZipFile(path.toFile());
            } catch (IOException e) {
                warnings.add(WarningDetail.fromThrowable("Skipped " + path + " for the facade documentation", e));
                return null;
            }
        }

        @Override
        public void close() {
            for (ZipFile zip : binaryZips.values()) {
                closeQuietly(zip);
            }
            for (ZipFile zip : sourceZips.values()) {
                closeQuietly(zip);
            }
        }

        private static void closeQuietly(ZipFile zip) {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                    // read only
                }
            }
        }
    }

    private static String mappedPackage(Class<?> type, List<PackageMapping> packageMappings) {
        return mapPackage(type.getPackageName(), packageMappings);
    }

    private static String mapPackage(String javaPackage, List<PackageMapping> packageMappings) {
        for (PackageMapping mapping : packageMappings) {
            if (javaPackage.equals(mapping.javaPrefix())) {
                return escapePackageKeywords(mapping.pythonPrefix());
            }
            if (javaPackage.startsWith(mapping.javaPrefix() + ".")) {
                return escapePackageKeywords(mapping.pythonPrefix() + javaPackage.substring(mapping.javaPrefix().length()));
            }
        }
        return null;
    }

    private static String escapePackageKeywords(String module) {
        return Arrays.stream(module.split("\\."))
            .map(PythonIdeStubGenerator::escapeKeyword)
            .collect(Collectors.joining("."));
    }

    /**
     * Whether {@code name} is a Python identifier: a letter or underscore, then letters, digits or
     * underscores. Java also accepts {@code $}, which the compiler uses for synthetic names
     * ({@code this$0}) and which some APIs use for members Python cannot name ({@code $anchor}).
     * {@code __debug__} is an identifier Python never lets a stub declare, as a parameter, a keyword
     * argument, an attribute, a method or a class, so it counts as none.
     *
     * @param name The name
     * @return Whether Python accepts it as an identifier
     */
    static boolean isPythonIdentifier(String name) {
        // Python reads identifiers NFKC-normalized, so a name normalization changes (U+037A) names another
        // attribute than the Java member, or is not an identifier at all
        if (name == null || name.isEmpty() || PYTHON_DEBUG_CONSTANT.equals(name)
            || !Normalizer.isNormalized(name, Normalizer.Form.NFKC)) {
            return false;
        }
        int first = name.codePointAt(0);
        if ((first != '_' && !Character.isUnicodeIdentifierStart(first)) || name.indexOf(VERTICAL_TILDE) >= 0) {
            return false;
        }
        return name.codePoints().skip(1).allMatch(codePoint -> codePoint == '_'
            || Character.isUnicodeIdentifierPart(codePoint) && !Character.isIdentifierIgnorable(codePoint));
    }

    /**
     * Whether a field is an enum constant that keeps a name in the stubs (see {@link #hasPythonName}).
     */
    private static boolean isNamedEnumConstant(FieldModel field, Set<String> declaredNames) {
        return field.flags().has(AccessFlag.ENUM) && hasPythonName(field.fieldName().stringValue(), declaredNames);
    }

    /**
     * Whether a member keeps a name in the stubs: a Python identifier, escaped with a trailing underscore
     * when it is a keyword, which the runtime resolves to the member. The escaped name must not be
     * another member's own, or the stub would describe two members under one name.
     *
     * @param name The Java member name
     * @param declaredNames The names of the class's members
     * @return Whether the member is rendered
     */
    static boolean hasPythonName(String name, Set<String> declaredNames) {
        return isPythonIdentifier(name) && !(PYTHON_KEYWORDS.contains(name) && declaredNames.contains(name + "_"));
    }

    private static Set<String> declaredMemberNames(ClassModel model) {
        Set<String> names = new HashSet<>();
        model.fields().forEach(field -> names.add(field.fieldName().stringValue()));
        model.methods().forEach(method -> names.add(method.methodName().stringValue()));
        return names;
    }

    static String escapeKeyword(String name) {
        return PYTHON_KEYWORDS.contains(name) ? name + "_" : name;
    }

    private static Path writePackage(Path outputDir,
                                     String moduleName,
                                     Map<String, TypeDescriptor> symbols) throws IOException {
        Path packageDir = outputDir;
        for (String segment : moduleName.split("\\.")) {
            packageDir = packageDir.resolve(segment);
        }
        Files.createDirectories(packageDir);
        Path packageFile = packageDir.resolve("__init__.pyi");
        boolean hasAnnotations = symbols.values().stream().anyMatch(TypeDescriptor::annotationLike);
        boolean hasEnums = symbols.values().stream().anyMatch(TypeDescriptor::enumLike);
        Map<String, Set<String>> imports = new TreeMap<>();
        Map<String, TypeVarBinding> typeVarBindings = new TreeMap<>();
        for (TypeDescriptor descriptor : symbols.values()) {
            addImports(imports, moduleName, descriptor.imports());
            for (TypeVarBinding typeVarBinding : descriptor.typeVarBindings()) {
                typeVarBindings.putIfAbsent(typeVarBinding.name(), typeVarBinding);
                addImports(imports, moduleName, typeVarBinding.imports());
            }
        }

        StringBuilder builder = new StringBuilder();
        builder.append("from __future__ import annotations\n\n");
        appendTypingImports(builder, symbols.values(), hasAnnotations);
        if (hasEnums) {
            builder.append("from enum import Enum\n");
        }
        for (Map.Entry<String, Set<String>> entry : imports.entrySet()) {
            builder.append("from ")
                .append(entry.getKey())
                .append(" import ")
                .append(String.join(", ", entry.getValue()))
                .append("\n");
        }
        if (hasEnums || !imports.isEmpty()) {
            builder.append("\n");
        }
        if (hasAnnotations) {
            typeVarBindings.putIfAbsent("_T", new TypeVarBinding("_T", "_T = TypeVar(\"_T\")", Set.of()));
        }
        appendTypeVarDeclarations(builder, typeVarBindings.values());
        if (hasAnnotations) {
            builder.append(ANNOTATION_MARKER_DECLARATIONS).append("\n");
        }
        for (TypeDescriptor descriptor : symbols.values()) {
            builder.append(descriptor.renderedStub()).append("\n");
        }
        Files.writeString(packageFile, builder.toString(), StandardCharsets.UTF_8);
        return packageFile;
    }

    /**
     * The typing imports of a stub: {@code typing}'s names, its {@code Any} as the stubs spell it, the
     * {@code TypeVar} an annotation's default needs, and the {@code collections.abc} protocols of interface bases.
     */
    private static void appendTypingImports(StringBuilder builder, Collection<TypeDescriptor> symbols, boolean hasAnnotations) {
        if ("Any".equals(typingAny())) {
            builder.append("from typing import Any, Callable, ClassVar, Generic, Protocol, TypeVar, overload\n");
        } else {
            builder.append("import typing as _typing\n");
            builder.append("from typing import Callable, ClassVar, Generic, Protocol, TypeVar, overload\n");
        }
        if (hasAnnotations) {
            builder.append("from typing_extensions import TypeVar as _TypeVarWithDefault\n");
        }
        // the protocols an interface's collection base is (see protocolBase)
        if (symbols.stream().anyMatch(descriptor -> descriptor.renderedStub().contains("(_abc.")
            || descriptor.renderedStub().contains(", _abc."))) {
            builder.append("import collections.abc as _abc\n");
        }
    }

    /**
     * Adds the imports a stub of the module needs, without those of the module itself.
     */
    private static void addImports(Map<String, Set<String>> imports, String moduleName, Collection<ImportRef> importRefs) {
        for (ImportRef importRef : importRefs) {
            if (!moduleName.equals(importRef.moduleName())) {
                imports.computeIfAbsent(importRef.moduleName(), ignored -> new TreeSet<>()).add(importRef.symbolName());
            }
        }
    }

    private static void appendTypeVarDeclarations(StringBuilder builder, Collection<TypeVarBinding> typeVarBindings) {
        if (typeVarBindings.isEmpty()) {
            return;
        }
        for (TypeVarBinding typeVarBinding : typeVarBindings) {
            builder.append(typeVarBinding.declaration()).append("\n");
        }
        builder.append("\n");
    }

    private static GenericTypeContext methodTypeContext(Class<?> owner,
                                                        Method method,
                                                        String currentModule,
                                                        Map<String, SymbolRef> symbolRegistry) {
        TypeVariable<Method>[] typeParameters = method.getTypeParameters();
        if (typeParameters.length == 0) {
            return GenericTypeContext.empty();
        }
        Map<TypeVariable<?>, TypeVarBinding> bindings = new IdentityHashMap<>();
        for (TypeVariable<Method> typeParameter : typeParameters) {
            MappedType bound = firstUsefulBound(typeParameter.getBounds(), currentModule, symbolRegistry, GenericTypeContext.empty());
            Set<ImportRef> boundImports = new LinkedHashSet<>(bound.imports());
            String alias = "_" + sanitizeTypeVarSegment(owner.getSimpleName())
                + "_" + sanitizeTypeVarSegment(method.getName())
                + "_" + sanitizeTypeVarSegment(typeParameter.getName());
            String declaration = boundImports.isEmpty() || typingAny().equals(bound.rendered())
                ? alias + " = TypeVar(\"" + alias + "\")"
                : alias + " = TypeVar(\"" + alias + "\", bound=" + bound.rendered() + ")";
            bindings.put(typeParameter, new TypeVarBinding(alias, declaration, Set.copyOf(boundImports)));
        }
        return new GenericTypeContext(Map.copyOf(bindings));
    }

    private static GenericTypeContext classTypeContext(Class<?> type,
                                                       String currentModule,
                                                       Map<String, SymbolRef> symbolRegistry) {
        TypeVariable<?>[] typeParameters = type.getTypeParameters();
        if (typeParameters.length == 0) {
            return GenericTypeContext.empty();
        }
        Map<TypeVariable<?>, TypeVarBinding> bindings = new IdentityHashMap<>();
        for (TypeVariable<?> typeParameter : typeParameters) {
            MappedType bound = firstUsefulBound(typeParameter.getBounds(), currentModule, symbolRegistry, GenericTypeContext.empty());
            Set<ImportRef> boundImports = new LinkedHashSet<>(bound.imports());
            String alias = "_" + sanitizeTypeVarSegment(type.getSimpleName()) + "_" + sanitizeTypeVarSegment(typeParameter.getName());
            String declaration = boundImports.isEmpty() || typingAny().equals(bound.rendered())
                ? alias + " = TypeVar(\"" + alias + "\")"
                : alias + " = TypeVar(\"" + alias + "\", bound=" + bound.rendered() + ")";
            bindings.put(typeParameter, new TypeVarBinding(alias, declaration, Set.copyOf(boundImports)));
        }
        return new GenericTypeContext(Map.copyOf(bindings));
    }

    private static GenericTypeContext combineContexts(GenericTypeContext first,
                                                      GenericTypeContext second) {
        if (first.bindings().isEmpty()) {
            return second;
        }
        if (second.bindings().isEmpty()) {
            return first;
        }
        Map<TypeVariable<?>, TypeVarBinding> bindings = new IdentityHashMap<>();
        bindings.putAll(first.bindings());
        bindings.putAll(second.bindings());
        return new GenericTypeContext(Map.copyOf(bindings));
    }

    private static String genericBase(GenericTypeContext genericContext) {
        if (genericContext.bindings().isEmpty()) {
            return "";
        }
        return "Generic[" + genericContext.bindings().values().stream()
            .map(TypeVarBinding::name)
            .distinct()
            .sorted()
            .reduce((left, right) -> left + ", " + right)
            .orElse("") + "]";
    }

    private static String protocolBase(GenericTypeContext genericContext) {
        if (genericContext.bindings().isEmpty()) {
            return "Protocol";
        }
        return "Protocol[" + genericContext.bindings().values().stream()
            .map(TypeVarBinding::name)
            .distinct()
            .sorted()
            .reduce((left, right) -> left + ", " + right)
            .orElse("") + "]";
    }

    private static String sanitizeTypeVarSegment(String value) {
        if (value == null || value.isBlank()) {
            return "T";
        }
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if ((i == 0 && Character.isJavaIdentifierStart(ch)) || (i > 0 && Character.isJavaIdentifierPart(ch))) {
                builder.append(ch);
            } else {
                builder.append('_');
            }
        }
        return builder.isEmpty() ? "T" : builder.toString();
    }

    /**
     * Writes the stubs of GraalPy's {@code java} module, and of {@code java.util} with the {@code Optional}
     * that the generated signatures refer to, unless the configured packages generated them. A placeholder
     * {@code java/__init__.pyi} or {@code java/util/__init__.pyi}, written for a generated {@code java.*} or
     * {@code java.util.*} package, is replaced.
     */
    private static void writeJavaModuleStubs(Path outputDir) throws IOException {
        writeUnlessGenerated(outputDir.resolve("java/__init__.pyi"), withTypingAny(JAVA_MODULE_STUB));
        writeUnlessGenerated(outputDir.resolve("java/util/__init__.pyi"), withTypingAny(JAVA_UTIL_MODULE_STUB));
    }

    /**
     * Writes a fixed module stub where no stub is, or where a placeholder of a parent package is.
     */
    private static void writeUnlessGenerated(Path stubFile, String stub) throws IOException {
        if (!Files.exists(stubFile) || Files.readString(stubFile, StandardCharsets.UTF_8).equals(PACKAGE_PLACEHOLDER)) {
            Files.createDirectories(stubFile.getParent());
            Files.writeString(stubFile, stub, StandardCharsets.UTF_8);
        }
    }

    /**
     * A fixed module stub, with typing's {@code Any} spelled as the other stubs spell it.
     */
    private static String withTypingAny(String stub) {
        if ("Any".equals(typingAny())) {
            return stub;
        }
        return stub
            .replace("from typing import Any\n", "import typing as _typing\n")
            .replace("from typing import Any, ", "import typing as _typing\nfrom typing import ")
            .replaceAll("(?<![.\\w])Any\\b", typingAny());
    }

    private static void ensureParentPackages(Path outputDir, Set<Path> packageFiles) throws IOException {
        for (Path packageFile : packageFiles) {
            Path current = packageFile.getParent();
            while (current != null && !current.equals(outputDir.getParent()) && !current.equals(outputDir)) {
                Path parentInit = current.resolve("__init__.pyi");
                if (!Files.exists(parentInit)) {
                    Files.writeString(parentInit, PACKAGE_PLACEHOLDER, StandardCharsets.UTF_8);
                }
                current = current.getParent();
            }
            Path rootInit = outputDir.resolve("__init__.pyi");
            if (!Files.exists(rootInit)) {
                Files.writeString(rootInit, PACKAGE_PLACEHOLDER, StandardCharsets.UTF_8);
            }
        }
    }

    private static void deleteDirectoryIfExists(Path directory) throws IOException {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            walk.sorted(Comparator.reverseOrder())
                .forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                });
        } catch (RuntimeException e) {
            if (e.getCause() instanceof IOException ioException) {
                throw ioException;
            }
            throw e;
        }
    }

    private static void replaceDirectory(Path target, Path source) throws IOException {
        deleteDirectoryIfExists(target);
        Files.createDirectories(target);
        try (var walk = Files.walk(source)) {
            for (Path sourcePath : walk.sorted().toList()) {
                Path relative = source.relativize(sourcePath);
                if (relative.toString().isEmpty()) {
                    continue;
                }
                Path targetPath = target.resolve(relative);
                if (Files.isDirectory(sourcePath)) {
                    Files.createDirectories(targetPath);
                } else {
                    Files.createDirectories(targetPath.getParent());
                    Files.copy(sourcePath, targetPath);
                }
            }
        }
    }

    enum Status {
        GENERATED,
        CACHED,
        NONE
    }

    record WriteResult(Status status, int packageCount, int symbolCount, List<WarningDetail> warnings) {
    }

    private record PackageMapping(String javaPrefix, String pythonPrefix) {
    }

    private record TypeDescriptor(String moduleName,
                                  String symbolName,
                                  String renderedStub,
                                  Set<ImportRef> imports,
                                  Set<TypeVarBinding> typeVarBindings,
                                  boolean annotationLike,
                                  boolean enumLike) {
    }

    /**
     * A type that has passed the collection filters and is waiting for nesting to be resolved.
     *
     * @param model The parsed class file
     * @param className The binary name, nested types separated by {@code $}
     * @param module The Python module it belongs to
     * @param documentation Documentation parsed from the sources jar, when there was one
     */
    private record PendingType(ClassModel model,
                               String className,
                               String module,
                               SourceDocumentationParser.ParsedSourceDocumentation documentation) {
    }

    private record LoadedType(Class<?> type,
                              String moduleName,
                              SourceDocumentationParser.ParsedSourceDocumentation documentation) {
    }

    private record SymbolRef(String moduleName, String symbolName) {
    }

    private record MethodGroupKey(String name, boolean isStatic) {
    }

    private record RenderedMethod(String parameters, String returnType, String documentation) {
    }

    private record ImportRef(String moduleName, String symbolName) {
    }

    private record MappedType(String rendered, Set<ImportRef> imports) {
        private static MappedType any() {
            return new MappedType(typingAny(), Set.of());
        }
    }

    private record TypeVarBinding(String name, String declaration, Set<ImportRef> imports) {
    }

    private record GenericTypeContext(Map<TypeVariable<?>, TypeVarBinding> bindings) {
        private static GenericTypeContext empty() {
            return new GenericTypeContext(Map.of());
        }
    }

    record WarningDetail(String summary, String detail) {
        static WarningDetail of(String summary) {
            return new WarningDetail(summary, summary);
        }

        static WarningDetail fromThrowable(String summary, Throwable throwable) {
            StringWriter stringWriter = new StringWriter();
            try (PrintWriter printWriter = new PrintWriter(stringWriter)) {
                throwable.printStackTrace(printWriter);
            }
            String message = throwable.getMessage();
            String detail = summary
                + System.lineSeparator()
                + throwable.getClass().getName()
                + (message == null || message.isBlank() ? "" : ": " + message)
                + System.lineSeparator()
                + stringWriter;
            return new WarningDetail(summary + ": " + throwable.getClass().getSimpleName(), detail);
        }
    }

    private static void appendIndentedComment(StringBuilder builder, String documentation, String indent) {
        if (documentation == null || documentation.isBlank()) {
            return;
        }
        for (String line : documentation.split("\n", -1)) {
            builder.append(indent).append("#");
            if (!line.isBlank()) {
                builder.append(" ").append(line);
            }
            builder.append("\n");
        }
    }

    private static void appendDocstring(StringBuilder builder, String documentation, String indent) {
        if (documentation == null || documentation.isBlank()) {
            return;
        }
        builder.append(indent).append("\"\"\"\n");
        String escaped = FacadeStubWriter.escapeDocstring(documentation);
        for (String line : escaped.split("\n", -1)) {
            builder.append(indent).append(line).append("\n");
        }
        builder.append(indent).append("\"\"\"\n");
    }

    private static void appendCallableBody(StringBuilder builder, String documentation, String indent) {
        if (documentation == null || documentation.isBlank()) {
            builder.append(ELLIPSIS_BODY);
            return;
        }
        builder.append(":\n");
        appendDocstring(builder, documentation, indent + "    ");
        builder.append(indent).append(EMPTY_CLASS_BODY);
    }

    private record ResolvedArtifact(Path binaryJar, Path sourceJar, String groupId, String artifactId, String version) {
    }

    /**
     * The alias of {@code java.util.Optional} in the stubs being written, its import, and a reference to it.
     *
     * @param name the alias
     * @param importRef the import of java.util.Optional under the alias
     * @param reference a reference to the alias in rendered stub text
     */
    private record JavaOptionalAlias(String name, ImportRef importRef, Pattern reference) {
        JavaOptionalAlias(String name) {
            this(name, new ImportRef("java.util", "Optional as " + name), Pattern.compile("(?<![\\w.])" + Pattern.quote(name) + "(?!\\w)"));
        }
    }
}
