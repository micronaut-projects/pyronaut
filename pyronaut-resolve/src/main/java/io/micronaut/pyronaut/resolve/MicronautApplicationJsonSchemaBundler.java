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
package io.micronaut.pyronaut.resolve;

import io.micronaut.json.JsonMapper;
import io.micronaut.pyronaut.config.model.NativeProvidedJarResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Bundles Micronaut configuration schemas discovered on the runtime classpath
 * into a single application schema rooted by {@code x-micronaut.prefix}. The schema
 * is a JSON schema whatever format the configuration is written in, so every command
 * that resolves a class path writes it for the editor of its language.
 */
public final class MicronautApplicationJsonSchemaBundler {
    public static final String SCHEMA_FILE_NAME = "micronaut-application.schema.json";
    public static final String STATE_FILE_NAME = "micronaut-application.schema.state";

    private static final String SCHEMA_RESOURCE_PREFIX = "META-INF/micronaut-configuration-schemas/";
    private static final String ROOT_SCHEMA = "https://json-schema.org/draft/2020-12/schema";
    // Changes whenever the bundled schema is written differently, so that a schema of an older format is written again
    private static final String FORMAT = "2";
    private static final String PROPERTIES = "properties";
    private static final String DEFS = "$defs";
    private static final String TYPE = "type";
    private static final String OBJECT = "object";
    private static final String REF = "$ref";
    private static final String LOCAL_REF_PREFIX = "#/$defs/";
    // what only describes a value: what a reference says of these is said of the value where it is referred to
    private static final Set<String> ANNOTATIONS = Set.of(
        "title", "description", "markdownDescription", "default", "examples", "deprecated", "readOnly", "writeOnly", "$comment");
    // keywords whose meaning depends on the keywords beside them, as additionalProperties on properties
    private static final Set<String> ADJACENT = Set.of(
        PROPERTIES, "patternProperties", "additionalProperties", "unevaluatedProperties", "prefixItems", "items",
        "additionalItems", "unevaluatedItems", "contains", "minContains", "maxContains", "if", "then", "else");
    // keywords that read what every keyword beside them evaluated, the applicators among them included
    private static final Set<String> UNEVALUATED = Set.of("unevaluatedProperties", "unevaluatedItems");

    private final JsonMapper jsonMapper;
    private final NativeProvidedJarResolver nativeProvidedJarResolver;

    public MicronautApplicationJsonSchemaBundler() {
        this(JsonMapper.createDefault());
    }

    MicronautApplicationJsonSchemaBundler(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
        this.nativeProvidedJarResolver = new NativeProvidedJarResolver();
    }

    SchemaWriteResult writeFromManifest(Path manifestFile, Path schemaFile) throws IOException {
        if (!Files.exists(manifestFile)) {
            return SchemaWriteResult.none();
        }
        return write(Files.readAllLines(manifestFile, StandardCharsets.UTF_8), schemaFile);
    }

    public SchemaWriteResult write(List<String> runtimeClasspath, Path schemaFile) throws IOException {
        return write(runtimeClasspath, schemaFile, List.of());
    }

    /**
     * Bundles configuration schemas from the runtime classpath and processor options into {@code schemaFile}.
     *
     * @param runtimeClasspath the runtime classpath entries (JARs or class directories)
     * @param schemaFile the target schema file path
     * @param processorOptions annotation processor options filtering schema emission
     * @return the schema write result
     * @throws IOException if writing fails
     */
    public SchemaWriteResult write(List<String> runtimeClasspath, Path schemaFile, List<String> processorOptions) throws IOException {
        List<String> options = processorOptions == null ? List.of() : processorOptions;
        List<String> normalizedClasspath = runtimeClasspath.stream()
            .filter(entry -> entry != null && !entry.isBlank())
            .filter(entry -> entry.endsWith(".jar") || Files.isDirectory(Path.of(entry)))
            .distinct()
            .sorted()
            .toList();
        List<Path> nativeProvidedJars = nativeProvidedJarResolver.resolve().stream()
            .map(NativeProvidedJarResolver.JarPair::binary)
            .toList();
        String classpathHash = hashClasspath(mergeClasspath(normalizedClasspath, nativeProvidedJars));
        Path stateFile = schemaFile.resolveSibling(STATE_FILE_NAME);
        String optionState = String.join("\n", new TreeSet<>(options));
        String presentState = "present:" + FORMAT + ":" + classpathHash + "\n" + optionState;
        String emptyState = "empty:" + FORMAT + ":" + classpathHash + "\n" + optionState;
        SchemaWriteResult unchanged = unchanged(stateFile, schemaFile, presentState, emptyState);
        if (unchanged != null) {
            return unchanged;
        }

        Map<String, Object> root = emptyRoot();
        int merged = mergeClasspathSchemas(root, normalizedClasspath)
            + mergeNativeProvidedSchemas(root, nativeProvidedJars, normalizedClasspath);
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) root.get(PROPERTIES);
        for (String option : new TreeSet<>(options)) {
            addProcessorOptionSchema(properties, option);
        }
        if (merged == 0 && options.isEmpty()) {
            Files.deleteIfExists(schemaFile);
            writeAtomic(stateFile, emptyState);
            return SchemaWriteResult.none();
        }
        if (((Map<?, ?>) root.get(DEFS)).isEmpty()) {
            root.remove(DEFS);
        }
        writeAtomic(schemaFile, jsonMapper.writeValueAsString(root));
        writeAtomic(stateFile, presentState);
        return SchemaWriteResult.generated(merged);
    }

    // What the last write left, where it was of the same class path and options: the schema it wrote, or that there
    // was none to write; null where the schema is to be written again
    private static SchemaWriteResult unchanged(Path stateFile,
                                               Path schemaFile,
                                               String presentState,
                                               String emptyState) throws IOException {
        if (!Files.exists(stateFile)) {
            return null;
        }
        // Compare trimmed values: with no processor options the state ends in a
        // newline that the trimmed read would otherwise never match.
        String existingState = Files.readString(stateFile, StandardCharsets.UTF_8).trim();
        if (existingState.equals(presentState.trim()) && Files.exists(schemaFile)) {
            return SchemaWriteResult.cached();
        }
        if (existingState.equals(emptyState.trim())) {
            return SchemaWriteResult.none();
        }
        return null;
    }

    private static Map<String, Object> emptyRoot() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", ROOT_SCHEMA);
        root.put("title", "Micronaut application configuration schema");
        root.put(TYPE, OBJECT);
        root.put(PROPERTIES, new LinkedHashMap<String, Object>());
        root.put(DEFS, new LinkedHashMap<String, Object>());
        return root;
    }

    private int mergeClasspathSchemas(Map<String, Object> root, List<String> classpath) throws IOException {
        int merged = 0;
        for (String entry : new TreeSet<>(classpath)) {
            Path path = Path.of(entry);
            if (Files.isDirectory(path)) {
                merged += mergeDirectorySchemas(root, path);
            } else if (Files.isRegularFile(path)) {
                try {
                    merged += mergeJarSchemas(root, path);
                } catch (ZipException ignored) {
                    // Not every test fixture jar is a real zip; ignore classpath entries that
                    // do not expose Micronaut schema resources.
                }
            }
        }
        return merged;
    }

    private int mergeNativeProvidedSchemas(Map<String, Object> root,
                                           List<Path> nativeProvidedJars,
                                           List<String> classpath) throws IOException {
        int merged = 0;
        for (Path jar : nativeProvidedJars) {
            if (!classpath.contains(jar.toString())) {
                try {
                    merged += mergeJarSchemas(root, jar);
                } catch (ZipException ignored) {
                    // Ignore an unreadable optional native-provided archive.
                }
            }
        }
        return merged;
    }

    @SuppressWarnings("unchecked")
    private static void addProcessorOptionSchema(Map<String, Object> rootProperties, String option) {
        String[] segments = option.split("\\.");
        Map<String, Object> properties = rootProperties;
        for (int index = 0; index < segments.length - 1; index++) {
            Object existing = properties.get(segments[index]);
            if (!(existing instanceof Map<?, ?> existingMap)) {
                Map<String, Object> table = new LinkedHashMap<>();
                table.put(TYPE, OBJECT);
                table.put(PROPERTIES, new LinkedHashMap<String, Object>());
                properties.put(segments[index], table);
                existing = table;
            }
            Map<String, Object> existingSchema = new LinkedHashMap<>((Map<String, Object>) existing);
            properties.put(segments[index], existingSchema);
            Object nested = existingSchema.get(PROPERTIES);
            if (!(nested instanceof Map<?, ?>)) {
                nested = new LinkedHashMap<String, Object>();
                existingSchema.put(PROPERTIES, nested);
            } else if (!(nested instanceof LinkedHashMap<?, ?>)) {
                nested = new LinkedHashMap<>((Map<String, Object>) nested);
                existingSchema.put(PROPERTIES, nested);
            }
            properties = (Map<String, Object>) nested;
        }
        properties.putIfAbsent(segments[segments.length - 1], Map.of(
            TYPE, List.of("string", "boolean", "integer", "number", "array", OBJECT),
            "description", "Annotation processor option discovered by Pyronaut."
        ));
    }

    private static String hashClasspath(List<String> runtimeClasspath) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String entry : runtimeClasspath) {
                Path path = Path.of(entry).toAbsolutePath().normalize();
                digest.update(path.toString().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\0');
                if (Files.isRegularFile(path)) {
                    digest.update(("jar:" + Files.size(path) + ":" + Files.getLastModifiedTime(path).toInstant()).getBytes(StandardCharsets.UTF_8));
                } else if (Files.isDirectory(path)) {
                    Path schemaDir = path.resolve(SCHEMA_RESOURCE_PREFIX);
                    if (Files.isDirectory(schemaDir)) {
                        try (var files = Files.walk(schemaDir)) {
                            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                                digest.update(("dir:" + schemaDir.relativize(file) + ":" + Files.size(file)
                                    + ":" + Files.getLastModifiedTime(file).toInstant() + "\n").getBytes(StandardCharsets.UTF_8));
                            }
                        }
                    }
                }
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 algorithm is unavailable", e);
        }
    }

    private static void writeAtomic(Path target, String content) throws IOException {
        Path normalized = target.toAbsolutePath().normalize();
        Files.createDirectories(normalized.getParent());
        Path temporary = Files.createTempFile(normalized.getParent(), "." + normalized.getFileName() + ".", ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, normalized, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, normalized, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private int mergeDirectorySchemas(Map<String, Object> root, Path directory) throws IOException {
        Path schemaRoot = directory.resolve(SCHEMA_RESOURCE_PREFIX);
        if (!Files.isDirectory(schemaRoot)) {
            return 0;
        }
        int merged = 0;
        try (var files = Files.walk(schemaRoot)) {
            List<Path> schemaFiles = files.filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().endsWith(".json"))
                .sorted()
                .toList();
            for (Path schemaFile : schemaFiles) {
                try (InputStream inputStream = Files.newInputStream(schemaFile)) {
                    merged += mergeSchemaResource(root, inputStream);
                }
            }
        }
        return merged;
    }

    // Merges one schema resource into the bundled schema, under its prefix: 1 where it was merged, and 0 for a
    // schema that names no prefix
    @SuppressWarnings("unchecked")
    private int mergeSchemaResource(Map<String, Object> root, InputStream inputStream) throws IOException {
        Map<String, Object> schema = jsonMapper.readValue(inputStream, Map.class);
        String prefix = readPrefix(schema);
        if (prefix == null || prefix.isBlank()) {
            return 0;
        }
        Map<String, Object> normalized = normalizeSchema(schema, (Map<String, Object>) root.get(DEFS), prefix);
        mergeIntoPath((Map<String, Object>) root.get(PROPERTIES), prefix, normalized);
        return 1;
    }

    private static List<String> mergeClasspath(List<String> runtimeClasspath, List<Path> nativeProvidedJars) {
        LinkedHashSet<String> merged = new LinkedHashSet<>(runtimeClasspath);
        nativeProvidedJars.forEach(jar -> merged.add(jar.toString()));
        return List.copyOf(merged);
    }

    private int mergeJarSchemas(Map<String, Object> root, Path jarFile) throws IOException {
        int merged = 0;
        try (ZipFile zipFile = new ZipFile(jarFile.toFile())) {
            List<String> entries = zipFile.stream()
                .map(ZipEntry::getName)
                .filter(name -> name.startsWith(SCHEMA_RESOURCE_PREFIX) && name.endsWith(".json"))
                .sorted()
                .toList();
            for (String entryName : entries) {
                ZipEntry entry = zipFile.getEntry(entryName);
                if (entry == null) {
                    continue;
                }
                try (InputStream inputStream = zipFile.getInputStream(entry)) {
                    merged += mergeSchemaResource(root, inputStream);
                }
            }
        }
        return merged;
    }

    @SuppressWarnings("unchecked")
    private static String readPrefix(Map<String, Object> schema) {
        Object micronaut = schema.get("x-micronaut");
        if (micronaut instanceof Map<?, ?> values) {
            Object prefix = values.get("prefix");
            if (prefix instanceof String text && !text.isBlank()) {
                return text;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeSchema(Map<String, Object> schema,
                                                       Map<String, Object> bundledDefs,
                                                       String prefix) {
        Map<String, Object> copy = deepCopyMap(schema);
        Object defsObject = copy.remove(DEFS);
        Map<String, Object> defs = defsObject instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        copy.remove("$schema");
        copy.remove("$id");
        return inlineLocalRefs(copy, new Definitions(defs, bundledDefs, prefix), new HashSet<>());
    }

    private static Map<String, Object> inlineLocalRefs(Map<String, Object> node,
                                                       Definitions definitions,
                                                       Set<String> activeRefs) {
        Map<String, Object> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : node.entrySet()) {
            resolved.put(entry.getKey(), inlineValue(entry.getValue(), definitions, activeRefs));
        }
        return resolved;
    }

    @SuppressWarnings("unchecked")
    private static Object inlineValue(Object value, Definitions definitions, Set<String> activeRefs) {
        if (value instanceof Map<?, ?> mapValue) {
            Object ref = mapValue.get(REF);
            if (ref instanceof String refValue && refValue.startsWith(LOCAL_REF_PREFIX)) {
                String name = refValue.substring(LOCAL_REF_PREFIX.length());
                if (!activeRefs.add(name)) {
                    // A definition that refers to itself cannot be inlined: it is kept once in the
                    // bundled schema, under a name of its own, and referred to there
                    Map<String, Object> reference = new LinkedHashMap<>();
                    reference.put(REF, LOCAL_REF_PREFIX + pointerSegment(definitions.bundledName(name)));
                    putSiblings(reference, mapValue, definitions, activeRefs);
                    return reference;
                }
                try {
                    Object referenced = definitions.source().get(name);
                    if (referenced instanceof Map<?, ?> referencedMap) {
                        Map<String, Object> target = inlineLocalRefs(
                            deepCopyMap((Map<String, Object>) referencedMap), definitions, activeRefs);
                        return withSiblings(target, mapValue, definitions, activeRefs);
                    }
                    return referenced;
                } finally {
                    activeRefs.remove(name);
                }
            }
            return inlineLocalRefs(deepCopyMap((Map<String, Object>) mapValue), definitions, activeRefs);
        }
        if (value instanceof List<?> list) {
            List<Object> resolved = new ArrayList<>(list.size());
            for (Object element : list) {
                resolved.add(inlineValue(element, definitions, activeRefs));
            }
            return resolved;
        }
        return value;
    }

    // The definition a reference was replaced with, and what the reference says beside it. A sibling is added to the
    // definition where that changes nothing a value is checked by: it describes the value, or it constrains what the
    // definition does not and neither reads what the keywords beside it evaluated. Otherwise the siblings stay where
    // the reference was and the definition is applied there under allOf, as the reference applied it: both hold, and
    // what the definition evaluated is evaluated for the keywords beside it, as unevaluatedProperties needs. A
    // definition with unevaluatedProperties or unevaluatedItems sees only what it evaluated itself, so it keeps a
    // subschema of its own beside any keyword that could evaluate something.
    private static Map<String, Object> withSiblings(Map<String, Object> target,
                                                    Map<?, ?> reference,
                                                    Definitions definitions,
                                                    Set<String> activeRefs) {
        Map<String, Object> siblings = new LinkedHashMap<>();
        putSiblings(siblings, reference, definitions, activeRefs);
        boolean overlapping = siblings.entrySet().stream().anyMatch(sibling -> !ANNOTATIONS.contains(sibling.getKey())
            && target.containsKey(sibling.getKey()) && !Objects.equals(target.get(sibling.getKey()), sibling.getValue()));
        boolean adjacent = siblings.keySet().stream().anyMatch(ADJACENT::contains) && target.keySet().stream().anyMatch(ADJACENT::contains);
        boolean sealed = target.keySet().stream().anyMatch(UNEVALUATED::contains)
            && siblings.keySet().stream().anyMatch(key -> !ANNOTATIONS.contains(key));
        if (!overlapping && !adjacent && !sealed) {
            target.putAll(siblings);
            return target;
        }
        Map<String, Object> combined = new LinkedHashMap<>(siblings);
        List<Object> all = new ArrayList<>();
        all.add(target);
        if (siblings.get("allOf") instanceof List<?> more) {
            all.addAll(more);
        }
        combined.put("allOf", all);
        return combined;
    }

    private static void putSiblings(Map<String, Object> target,
                                    Map<?, ?> reference,
                                    Definitions definitions,
                                    Set<String> activeRefs) {
        for (Map.Entry<?, ?> entry : reference.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (!REF.equals(key)) {
                target.put(key, inlineValue(deepCopyValue(entry.getValue()), definitions, activeRefs));
            }
        }
    }

    // A JSON pointer segment escapes '~' and '/'
    private static String pointerSegment(String name) {
        return name.replace("~", "~0").replace("/", "~1");
    }

    @SuppressWarnings("unchecked")
    private static void mergeIntoPath(Map<String, Object> rootProperties, String prefix, Map<String, Object> schema) {
        String[] segments = prefix.split("\\.");
        Map<String, Object> properties = rootProperties;
        for (int i = 0; i < segments.length - 1; i++) {
            Map<String, Object> segmentSchema = ensureObjectSchema(properties, segments[i]);
            properties = ensureProperties(segmentSchema);
        }
        String leaf = segments[segments.length - 1];
        Map<String, Object> existing = (Map<String, Object>) properties.get(leaf);
        if (existing == null) {
            properties.put(leaf, schema);
            return;
        }
        mergeSchema(existing, schema);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ensureObjectSchema(Map<String, Object> properties, String key) {
        Object existing = properties.get(key);
        if (existing instanceof Map<?, ?> map) {
            Map<String, Object> schema = (Map<String, Object>) map;
            schema.putIfAbsent(TYPE, OBJECT);
            ensureProperties(schema);
            return schema;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        created.put(TYPE, OBJECT);
        created.put(PROPERTIES, new LinkedHashMap<String, Object>());
        properties.put(key, created);
        return created;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ensureProperties(Map<String, Object> schema) {
        Object properties = schema.get(PROPERTIES);
        if (properties instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        schema.put(PROPERTIES, created);
        return created;
    }

    private static void mergeSchema(Map<String, Object> target, Map<String, Object> source) {
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            mergeKeyword(target, entry.getKey(), entry.getValue());
        }
    }

    // Merges a keyword of a schema into a schema of the same value: a keyword it has not is copied, the properties
    // of both are merged by name, two schemas otherwise are merged, and two lists are joined. A value it has already
    // stays.
    @SuppressWarnings("unchecked")
    private static void mergeKeyword(Map<String, Object> target, String key, Object sourceValue) {
        Object targetValue = target.get(key);
        if (targetValue == null) {
            target.put(key, deepCopyValue(sourceValue));
        } else if (targetValue instanceof Map<?, ?> targetMap && sourceValue instanceof Map<?, ?> sourceMap) {
            if (PROPERTIES.equals(key)) {
                mergeProperties((Map<String, Object>) targetMap, (Map<String, Object>) sourceMap);
            } else {
                mergeSchema((Map<String, Object>) targetMap, (Map<String, Object>) sourceMap);
            }
        } else if (targetValue instanceof List<?> targetList && sourceValue instanceof List<?> sourceList) {
            target.put(key, mergeLists(targetList, sourceList));
        }
    }

    @SuppressWarnings("unchecked")
    private static void mergeProperties(Map<String, Object> target, Map<String, Object> source) {
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            Object existing = target.get(entry.getKey());
            if (existing instanceof Map<?, ?> existingMap && entry.getValue() instanceof Map<?, ?> newMap) {
                mergeSchema((Map<String, Object>) existingMap, (Map<String, Object>) newMap);
            } else if (existing == null) {
                target.put(entry.getKey(), deepCopyValue(entry.getValue()));
            }
        }
    }

    private static List<Object> mergeLists(List<?> target, List<?> source) {
        LinkedHashSet<Object> merged = new LinkedHashSet<>();
        for (Object element : target) {
            merged.add(deepCopyValue(element));
        }
        for (Object element : source) {
            merged.add(deepCopyValue(element));
        }
        return new ArrayList<>(merged);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Object deepCopyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            return deepCopyMap((Map<String, Object>) map);
        }
        if (value instanceof Collection<?> collection) {
            List<Object> copy = new ArrayList<>(collection.size());
            for (Object element : collection) {
                copy.add(deepCopyValue(element));
            }
            return copy;
        }
        return value;
    }

    /**
     * What a call did.
     *
     * @param status        whether a schema was written, was there already, or is not there
     * @param mergedSchemas how many schemas of the class path were bundled, where one was written
     */
    public record SchemaWriteResult(Status status, int mergedSchemas) {
        static SchemaWriteResult generated(int mergedSchemas) {
            return new SchemaWriteResult(Status.GENERATED, mergedSchemas);
        }

        static SchemaWriteResult cached() {
            return new SchemaWriteResult(Status.CACHED, 0);
        }

        static SchemaWriteResult none() {
            return new SchemaWriteResult(Status.NONE, 0);
        }

        /**
         * @return whether a schema is available after the write attempt
         */
        public boolean available() {
            return status != Status.NONE;
        }
    }

    /**
     * Whether a schema was written, was there already for the same class path, or is not there.
     */
    public enum Status {
        GENERATED,
        CACHED,
        NONE
    }

    /**
     * The definitions of one schema and the definitions of the bundled schema that the
     * recursive ones of the schema are kept in.
     *
     * @param source the definitions of the schema
     * @param bundled the definitions of the bundled schema
     * @param prefix the prefix of the schema
     * @param names the bundled name of each recursive definition of the schema
     */
    private record Definitions(Map<String, Object> source,
                               Map<String, Object> bundled,
                               String prefix,
                               Map<String, String> names) {

        Definitions(Map<String, Object> source, Map<String, Object> bundled, String prefix) {
            this(source, bundled, prefix, new HashMap<>());
        }

        @SuppressWarnings("unchecked")
        String bundledName(String name) {
            String existing = names.get(name);
            if (existing != null) {
                return existing;
            }
            // Schemas of other prefixes, or of the same prefix in another jar, may define the same name differently
            String base = prefix + "." + name;
            String unique = base;
            for (int i = 2; bundled.containsKey(unique); i++) {
                unique = base + "-" + i;
            }
            names.put(name, unique);
            bundled.put(unique, Map.of());
            Object referenced = source.get(name);
            Map<String, Object> definition = referenced instanceof Map<?, ?> map
                ? inlineLocalRefs(deepCopyMap((Map<String, Object>) map), this, new HashSet<>(Set.of(name)))
                : new LinkedHashMap<>();
            bundled.put(unique, definition);
            return unique;
        }
    }
}
