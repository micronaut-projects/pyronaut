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
package io.micronaut.pyronaut.nativebuild;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Builds a Crema native image capable of loading an already compiled Pyronaut
 * application at runtime.
 *
 * <p>The builder deliberately receives its runtime classpath explicitly. This
 * prevents build-time tooling from accidentally becoming part of a production
 * launcher image.</p>
 */
public final class PyronautNativeImageBuilder {
    /** The fixed production launcher entry point. */
    public static final String DEFAULT_MAIN_CLASS = "io.micronaut.pyronaut.run.PyronautRunMain";

    private static final String PRESERVE = "-H:Preserve=";
    private static final String PACKAGE_SELECTOR = "package=";
    private static final String CLASS_SUFFIX = ".class";
    private static final List<String> PRESERVED_JDK_MODULES = List.of(
        "java.base", "java.sql", "java.xml", "java.management", "java.naming", "java.rmi", "java.logging"
    );

    private static final List<String> COMMON_ARGUMENTS = List.of(
            "-Os",
            "--add-modules=java.net.http,java.naming,java.rmi,java.logging",
            "-H:+UnlockExperimentalVMOptions",
            "-H:EnableURLProtocols=jar",
            "-H:+RuntimeClassLoading",
            "-H:+AllowJRTFileSystem",
            "-H:+SharedArenaSupport",
            "-H:-SupportCompileInIsolates",
            "-H:-PreserveIncludesJNI",
            "-Dmicronaut.graalvm.imagesingletons.enabled=false",
            "--enable-http",
            "--enable-https",
            // Modules
            "-H:Preserve=module=java.base,module=java.sql,module=java.xml,module=java.management,module=java.naming,module=java.rmi,module=java.logging",

            /* java.* */
            "-H:Preserve=package=java.applet.*",
            // "-H:Preserve=package=java.awt.*",
            "-H:Preserve=package=java.beans.*",
            "-H:Preserve=package=java.io.*",
            "-H:Preserve=package=java.lang.*",
            "-H:Preserve=package=java.math.*",
            "-H:Preserve=package=java.net.*",
            "-H:Preserve=package=java.nio.*",
            "-H:Preserve=package=java.rmi.*",
            "-H:Preserve=package=java.security.*",
            "-H:Preserve=package=java.sql.*",
            "-H:Preserve=package=java.text.*",
            "-H:Preserve=package=java.time.*",
            "-H:Preserve=package=java.util.*",
            "-H:Preserve=package=java.util.logging",

            /* sun.* */
            // "-H:Preserve=package=sun.awt.*",
            // "-H:Preserve=package=sun.datatransfer.*",
            // "-H:Preserve=package=sun.font.*",
            "-H:Preserve=package=sun.instrument.*",
            "-H:Preserve=package=sun.invoke.*",
            // "-H:Preserve=package=sun.java2d.*",
            // "-H:Preserve=package=sun.launcher.*",
            // "-H:Preserve=package=sun.lwawt.*",
            "-H:Preserve=package=sun.management.*",
            "-H:Preserve=package=sun.misc.*",
            "-H:Preserve=package=sun.net.*",
            "-H:Preserve=package=sun.nio.*",
            "-H:Preserve=package=sun.print.*",
            "-H:Preserve=package=sun.reflect.*",
            "-H:Preserve=package=sun.rmi.*",
            "-H:Preserve=package=sun.security.*",
            // "-H:Preserve=package=sun.swing.*",
            "-H:Preserve=package=sun.text.*",
            // "-H:Preserve=package=sun.tools.*",
            "-H:Preserve=package=sun.util.*",

            /* javax.* */
            "-H:Preserve=package=javax.management.*",
            "-H:Preserve=package=javax.sql",
            "-H:Preserve=package=javax.xml.parsers",
            "-H:Preserve=package=javax.xml.transform.dom",
            "-H:Preserve=package=javax.xml.transform.sax",
            "-H:Preserve=package=javax.xml.transform",
            "-H:Preserve=package=javax.xml.validation",
            "-H:Preserve=package=javax.xml.xpath",
            "-H:Preserve=package=javax.xml",

            /* jakarta.* */
            "-H:Preserve=package=jakarta.*",
            "-H:Preserve=package=jakarta.annotation.*",
            "-H:Preserve=package=jakarta.inject.*",
            "-H:Preserve=package=jakarta.validation.*",
            "-H:Preserve=package=jakarta.persistence.*",
            "-H:Preserve=package=jakarta.transaction.*",

            /* jdk.internal.* */
            "-H:Preserve=package=jdk.internal.misc.*",
            "-H:Preserve=package=jdk.internal.access.*",

            /* io.micronaut.* */
            "-H:Preserve=package=io.micronaut.cache.*",
            "-H:Preserve=package=io.micronaut.data.*",
            "-H:Preserve=package=io.micronaut.discovery.*",
            "-H:Preserve=package=io.micronaut.transaction.*",
            "-H:Preserve=package=io.micronaut.jdbc.*",
            // The connection pools and their micronaut-sql configuration: without them a native
            // application fails with "Unable to call AOT method: ...HikariConfig.<init>" (#521).
            "-H:Preserve=package=io.micronaut.configuration.jdbc.*",
            "-H:Preserve=package=io.micronaut.sql.*",
            "-H:Preserve=package=com.zaxxer.hikari.*",
            "-H:Preserve=package=io.micronaut.management.*",
            "-H:Preserve=package=io.micronaut.messaging.*",
            "-H:Preserve=package=io.micronaut.reactor.*",
            "-H:Preserve=package=io.micronaut.core.annotation.*",
            "-H:Preserve=package=io.micronaut.core.beans.*",
            "-H:Preserve=package=io.micronaut.core.async.*",
            "-H:Preserve=package=io.micronaut.validation.*",
            "-H:Preserve=package=io.micronaut.core.exceptions.*",
            "-H:Preserve=package=io.micronaut.core.naming.*",
            "-H:Preserve=package=io.micronaut.core.order.*",
            "-H:Preserve=package=io.micronaut.core.propagation.*",
            "-H:Preserve=package=io.micronaut.core.reflect.*",
            "-H:Preserve=package=io.micronaut.core.type.*",
            "-H:Preserve=package=io.micronaut.core.util.*",
            // Python code reaches these Micronaut Core APIs (ResourceResolver, PropertyResolver,
            // ArgumentBinder, ExecutionFlow, ...) through host access, which needs reflection metadata.
            "-H:Preserve=package=io.micronaut.core.convert.*",
            "-H:Preserve=package=io.micronaut.core.io.*",
            "-H:Preserve=package=io.micronaut.core.value.*",
            "-H:Preserve=package=io.micronaut.core.bind.*",
            "-H:Preserve=package=io.micronaut.core.execution.*",
            "-H:Preserve=package=io.micronaut.core.attr.*",
            "-H:Preserve=package=io.micronaut.core.expressions.*",
            "-H:Preserve=package=io.micronaut.core.version.*",
            "-H:Preserve=package=io.micronaut.core.serialize.*",
            "-H:Preserve=package=io.micronaut.buffer.netty.*",
            "-H:Preserve=package=io.micronaut.inject.*",
            "-H:Preserve=package=io.micronaut.context.*",
            "-H:Preserve=package=io.micronaut.scheduling.*",
            "-H:Preserve=package=io.micronaut.security.annotation.*",
            "-H:Preserve=package=io.micronaut.runtime.*",
            // Runtime-loaded bean definitions instantiate these types (for
            // example LogbackLoggingSystem during eager bean initialization),
            // so they must be allocatable rather than merely reachable.
            "-H:Preserve=package=io.micronaut.logging.*",
            "-H:Preserve=package=io.micronaut.retry.*",
            "-H:Preserve=package=io.micronaut.health.*",
            "-H:Preserve=package=io.micronaut.http.*",
            "-H:Preserve=package=io.micronaut.websocket.*",
            "-H:Preserve=package=io.micronaut.http.netty.*",
            "-H:Preserve=package=io.micronaut.aop.*",
            "-H:Preserve=package=io.micronaut.jackson.*",
            "-H:Preserve=package=io.micronaut.json.*",
            "-H:Preserve=package=io.micronaut.serde.*",
            "-H:Preserve=package=io.micronaut.toml.*",
            "-H:Preserve=package=io.micronaut.views.*",
            "-H:Preserve=package=io.micronaut.web.router.*",


            /* netty.* */
            "-H:Preserve=package=io.netty.util.internal.logging.*",
            "-H:Preserve=package=io.netty.channel.nio",
            "-H:Preserve=package=io.netty.channel",
            "-H:Preserve=package=io.netty.handler.codec",
            "-H:Preserve=package=io.netty.handler.codec.http.*",
            "-H:Preserve=package=io.netty.handler.ssl",
            "-H:Preserve=package=io.netty.resolver.*",
            "-H:Preserve=package=io.netty.util.concurrent",
            "-H:Preserve=package=io.netty.util",
            "-H:Preserve=package=io.netty.util.internal",

            /* reactor.* */
            "-H:Preserve=package=reactor.core.*",
            "-H:Preserve=package=reactor.util.*",

            /* other runtime APIs */
            "-H:Preserve=package=javax.xml.namespace.*",
            "-H:Preserve=package=org.reactivestreams.*",

            /* other */
            "-H:Preserve=package=com.fasterxml.jackson.annotation.*",
            "-H:Preserve=package=com.google.gson.*",
            "-H:Preserve=package=org.slf4j.*",
            // jcl-over-slf4j shadows an application's commons-logging, so Commons Logging
            // callers such as spring-core reach LogFactory methods the image never compiled.
            "-H:Preserve=package=org.apache.commons.logging.*",
            "-H:Preserve=package=org.w3c.dom.bootstrap",
            "-H:Preserve=package=org.w3c.dom.events",
            "-H:Preserve=package=org.w3c.dom.ls",
            "-H:Preserve=package=org.w3c.dom",
            "-H:Preserve=package=org.xml.sax.ext",
            "-H:Preserve=package=org.xml.sax.helpers",
            "-H:Preserve=package=org.xml.sax",
            "-H:Preserve=package=tools.jackson.core.*",
            "-H:Preserve=package=ch.qos.logback.*",
            "-H:-PrintRestrictHeapAccessWarnings",

// Jakarta

// Processor
            "--initialize-at-build-time=jakarta.annotation",
            "--initialize-at-build-time=jakarta.inject",
            "--initialize-at-build-time=jakarta.validation",
            "--initialize-at-build-time=jakarta.persistence",
            "--initialize-at-build-time=jakarta.transaction",
            "--initialize-at-build-time=io.micronaut.inject.annotation",
            "--initialize-at-build-time=io.micronaut.inject.beans",

// Core
            "--initialize-at-build-time=io.micronaut.core.io",
            "--initialize-at-build-time=io.micronaut.core.optim",
            // Serde registrars inherit Ordered's default method and are stored in the image heap.
            "--initialize-at-build-time=io.micronaut.core.order.Ordered",
            "--initialize-at-build-time=io.micronaut.core.async.publisher.PublishersOptimizations",
            "--initialize-at-build-time=io.micronaut.core.util",
            "--initialize-at-build-time=io.micronaut.core.bind",
            "--initialize-at-build-time=io.micronaut.core.convert",
            // ConversionService.SHARED retains this registrar through its converter lambdas.
            "--initialize-at-build-time=io.micronaut.runtime.converters.time.TimeConverterRegistrar",
            "--initialize-at-build-time=io.micronaut.core.convert.ConversionContext",
            "--initialize-at-build-time=io.micronaut.core.convert.ImmutableArgumentConversionContext",
            "--initialize-at-build-time=io.micronaut.core.type",
            "--initialize-at-build-time=io.micronaut.core.annotation",
            "--initialize-at-build-time=io.micronaut.core.annotation.AnnotationValue",
            "--initialize-at-build-time=io.micronaut.core.annotation.AnnotationValueResolver",
            "--initialize-at-build-time=io.micronaut.core.reflect.ReflectionUtils",
            "--initialize-at-build-time=io.micronaut.core.reflect.ClassUtils$Optimizations",
            "--initialize-at-build-time=io.micronaut.scheduling.LoomSupport",
            "--initialize-at-build-time=io.micronaut.http.netty.channel.loom.PrivateLoomSupport",
            "--initialize-at-build-time=io.micronaut.http.netty.channel.loom.PrivateLoomSupport$PrivateLoomCondition",
            "--initialize-at-build-time=io.micronaut.http.MediaType",
            // MediaType's static fromType ClassValue and header cache entries are stored in the image heap with it.
            "--initialize-at-build-time=io.micronaut.http.MediaType$1",
            "--initialize-at-build-time=io.micronaut.http.MediaType$CachedMediaTypes",
            "--initialize-at-build-time=io.micronaut.http.annotation",
            "--initialize-at-build-time=io.micronaut.messaging",
            "--initialize-at-build-time=io.micronaut.messaging.annotation",
            "--initialize-at-build-time=io.micronaut.messaging.exceptions",
            "--initialize-at-build-time=io.micronaut.management.endpoint",
            "--initialize-at-build-time=io.micronaut.management.endpoint.annotation",
            "--initialize-at-build-time=io.micronaut.management.endpoint.health",
            "--initialize-at-build-time=io.micronaut.management.endpoint.indicator.annotation",
            "--initialize-at-build-time=io.micronaut.retry.annotation",
            "--initialize-at-build-time=io.micronaut.retry.event",
            "--initialize-at-build-time=io.micronaut.retry.exception",
//    Pyronaut
            "--initialize-at-build-time=io.micronaut.pyronaut.config.classloader",
            "--initialize-at-build-time=io.micronaut.pyronaut.config.model",

// Serde
            "--initialize-at-build-time=tools.jackson.core.io",
            "--initialize-at-build-time=tools.jackson.core.sym",
            "--initialize-at-build-time=tools.jackson.core.util",
            "--initialize-at-build-time=tools.jackson.core.json",
            "--initialize-at-build-time=tools.jackson.core.Version",
            "--initialize-at-build-time=tools.jackson.core.json.JsonFactory",
            "--initialize-at-build-time=tools.jackson.core",
            "--initialize-at-build-time=io.micronaut.json",
            "--initialize-at-build-time=io.micronaut.json.bind",
            "--initialize-at-build-time=io.micronaut.json.body",
            "--initialize-at-build-time=io.micronaut.json.convert",
            "--initialize-at-build-time=io.micronaut.json.codec",
            "--initialize-at-build-time=io.micronaut.json.tree",
            "--initialize-at-build-time=io.micronaut.serde.annotation",
            "--initialize-at-build-time=io.micronaut.serde.configuration",
            "--initialize-at-build-time=io.micronaut.serde",
            "--initialize-at-build-time=io.micronaut.serde.exceptions",
            "--initialize-at-build-time=io.micronaut.serde.reference",
            "--initialize-at-build-time=io.micronaut.serde.util",
            "--initialize-at-run-time=io.micronaut.serde.support.util",


// Validation
            "--initialize-at-build-time=io.micronaut.validation",
            "--initialize-at-build-time=io.micronaut.validation.validator",
            "--initialize-at-build-time=io.micronaut.validation.annotation",
            "--initialize-at-build-time=io.micronaut.validation.exceptions",
            "--initialize-at-build-time=io.micronaut.validation.validator",
            "--initialize-at-build-time=io.micronaut.validation.validator.constraints",
            "--initialize-at-build-time=io.micronaut.validation.validator.extractors",
            "--initialize-at-build-time=io.micronaut.validation.validator.messages",
            "--initialize-at-build-time=io.micronaut.validation.validator.resolver",

// Data
            "--initialize-at-build-time=io.micronaut.data.annotation",
            "--initialize-at-build-time=io.micronaut.data.exceptions",
            "--initialize-at-build-time=io.micronaut.data.event",
            "--initialize-at-build-time=io.micronaut.data.intercept",
            "--initialize-at-build-time=io.micronaut.data.intercept.annotation",
            "--initialize-at-build-time=io.micronaut.data.intercept.async",
            "--initialize-at-build-time=io.micronaut.data.intercept.reactive",
            "--initialize-at-build-time=io.micronaut.data.runtime.intercept",
            "--initialize-at-build-time=io.micronaut.data.runtime.intercept.async",
            "--initialize-at-build-time=io.micronaut.data.runtime.intercept.reactive",
            "--initialize-at-build-time=io.micronaut.data.runtime.intercept.criteria",
            "--initialize-at-build-time=io.micronaut.data.runtime.convert",


//    Runtime Init
            "--initialize-at-run-time=io.micronaut",
            "--initialize-at-build-time=io.micronaut.http.server.cors.CorsOriginConverter",
            "--initialize-at-run-time=jdk.internal.loader.ClassLoaders",
            "--initialize-at-run-time=jdk.internal.org.jline.terminal.impl.ffm",
            "--initialize-at-run-time=ch.qos.logback.classic.Logger",
            "--initialize-at-run-time=io.netty",
            "--initialize-at-run-time=ch.qos.logback",
            "--initialize-at-run-time=io.micronaut.core.beans.BeanIntrospector,io.micronaut.core.beans.DefaultBeanIntrospector",
            "--initialize-at-run-time=io.micronaut.core.io.socket.SocketUtils",
            "--initialize-at-run-time=io.micronaut.core.util.KotlinUtils",
            "--initialize-at-run-time=io.micronaut.core.type.RuntimeTypeInformation$LazyTypeInfo",
            "--initialize-at-run-time=io.micronaut.retry.intercept.CircuitBreakerRetry",
            "--initialize-at-run-time=io.micronaut.core.async.subscriber.CompletionAwareSubscriber",
            "-H:-UnlockExperimentalVMOptions"
    );

    private static final List<String> PYTHON_ARGUMENTS = List.of(
        "--enable-native-access=org.graalvm.truffle",
        "-H:+UnlockExperimentalVMOptions",
        "-H:+CopyLanguageResources",
        "-H:Preserve=package=org.graalvm.home.*",
        "-H:Preserve=package=org.graalvm.polyglot",
        "-H:-UnlockExperimentalVMOptions"
    );

    private final Path output;
    private final LinkedHashSet<Path> classpath = new LinkedHashSet<>();
    private final LinkedHashSet<Path> pythonClasspath = new LinkedHashSet<>();
    private final List<String> nativeImageArguments = new ArrayList<>();
    private final NativeImageCommandExecutor commandExecutor;
    private Path nativeImageExecutable = Path.of("native-image");
    private Path workingDirectory = Path.of(".");
    private String mainClass = DEFAULT_MAIN_CLASS;
    private boolean includePython;
    private boolean emitBuildReport;
    private boolean includeSbom;
    private boolean verbose;
    private boolean pgoInstrument;
    private final List<Path> pgoProfiles = new ArrayList<>();
    private boolean codeCompression;

    /**
     * @param output native executable output path
     */
    public PyronautNativeImageBuilder(Path output) {
        this(output, new ProcessNativeImageCommandExecutor());
    }

    PyronautNativeImageBuilder(Path output, NativeImageCommandExecutor commandExecutor) {
        this.output = Objects.requireNonNull(output, "output");
        this.commandExecutor = Objects.requireNonNull(commandExecutor, "commandExecutor");
    }

    /**
     * Set the native-image executable.
     *
     * @param executable native-image executable
     * @return this builder
     */
    public PyronautNativeImageBuilder nativeImageExecutable(Path executable) {
        nativeImageExecutable = Objects.requireNonNull(executable, "executable");
        return this;
    }

    /**
     * Set the directory in which native-image executes.
     *
     * @param directory build directory
     * @return this builder
     */
    public PyronautNativeImageBuilder workingDirectory(Path directory) {
        workingDirectory = Objects.requireNonNull(directory, "directory");
        return this;
    }

    /**
     * Add one Java runtime classpath entry.
     *
     * @param entry classpath entry
     * @return this builder
     */
    public PyronautNativeImageBuilder addClasspath(Path entry) {
        classpath.add(normalizeExisting(entry));
        return this;
    }

    /**
     * Add Java runtime classpath entries.
     *
     * @param entries classpath entries
     * @return this builder
     */
    public PyronautNativeImageBuilder addClasspath(Collection<Path> entries) {
        entries.forEach(this::addClasspath);
        return this;
    }

    /**
     * Add one Python/Truffle runtime classpath entry. Entries are included only
     * when {@link #includePython(boolean)} is enabled.
     *
     * @param entry Python classpath entry
     * @return this builder
     */
    public PyronautNativeImageBuilder addPythonClasspath(Path entry) {
        pythonClasspath.add(normalizeExisting(entry));
        return this;
    }

    /**
     * Add Python/Truffle runtime classpath entries.
     *
     * @param entries Python classpath entries
     * @return this builder
     */
    public PyronautNativeImageBuilder addPythonClasspath(Collection<Path> entries) {
        entries.forEach(this::addPythonClasspath);
        return this;
    }

    /**
     * Enable or disable Python and Truffle support.
     *
     * @param enabled whether Python dependencies and native-image options are included
     * @return this builder
     */
    public PyronautNativeImageBuilder includePython(boolean enabled) {
        includePython = enabled;
        return this;
    }

    /**
     * Configure whether native-image runs with {@code --verbose}, printing the
     * builder command line and every applied configuration.
     *
     * @param enabled whether to pass {@code --verbose}
     * @return this builder
     */
    public PyronautNativeImageBuilder verbose(boolean enabled) {
        verbose = enabled;
        return this;
    }

    /**
     * Configure whether native-image emits its build report.
     *
     * @param enabled whether to emit the report
     * @return this builder
     */
    public PyronautNativeImageBuilder emitBuildReport(boolean enabled) {
        emitBuildReport = enabled;
        return this;
    }

    /**
     * Configure whether the native executable embeds and exports an SBOM.
     *
     * @param enabled whether to include the SBOM
     * @return this builder
     */
    public PyronautNativeImageBuilder includeSbom(boolean enabled) {
        includeSbom = enabled;
        return this;
    }

    /**
     * Configure whether the image is instrumented to collect profile-guided optimization data.
     * An instrumented executable writes its profile on exit, to {@code default.iprof} or the file
     * named by {@code -XX:ProfilesDumpFile}.
     *
     * @param enabled whether to pass {@code --pgo-instrument}
     * @return this builder
     */
    public PyronautNativeImageBuilder pgoInstrument(boolean enabled) {
        pgoInstrument = enabled;
        return this;
    }

    /**
     * Optimize the image with previously collected profiles. Every profile is passed to a single
     * {@code --pgo} option, so profiles from separate training processes are merged.
     *
     * @param profiles the {@code .iprof} files collected from an instrumented image
     * @return this builder
     */
    public PyronautNativeImageBuilder pgoProfiles(Collection<Path> profiles) {
        Objects.requireNonNull(profiles, "profiles").forEach(profile -> pgoProfiles.add(normalizeExisting(profile)));
        return this;
    }

    /**
     * Configure whether cold code is stored in the compressed code section.
     *
     * @param enabled whether to pass {@code -H:+EnableCodeCompression}
     * @return this builder
     */
    public PyronautNativeImageBuilder codeCompression(boolean enabled) {
        codeCompression = enabled;
        return this;
    }

    /**
     * Add a native-image argument after the curated production arguments.
     *
     * @param argument native-image argument
     * @return this builder
     */
    public PyronautNativeImageBuilder addNativeImageArgument(String argument) {
        nativeImageArguments.add(Objects.requireNonNull(argument, "argument"));
        return this;
    }

    /**
     * Preserve all classes in the supplied application package for reflective
     * access in a closed-world native image.
     *
     * @param packageName application package
     * @return this builder
     */
    public PyronautNativeImageBuilder preservePackage(String packageName) {
        String value = Objects.requireNonNull(packageName, "packageName").trim();
        if (!value.isEmpty()) {
            addNativeImageArgument("-H:Preserve=package=" + value + ".*");
        }
        return this;
    }

    /**
     * Preserve all classes in the supplied application packages.
     *
     * @param packageNames application packages
     * @return this builder
     */
    public PyronautNativeImageBuilder preservePackages(Collection<String> packageNames) {
        Objects.requireNonNull(packageNames, "packageNames").stream()
            .filter(Objects::nonNull)
            .map(String::trim)
            .filter(value -> !value.isEmpty())
            .distinct()
            .forEach(this::preservePackage);
        return this;
    }

    /**
     * Add native-image arguments after the curated production arguments.
     *
     * @param arguments native-image arguments
     * @return this builder
     */
    public PyronautNativeImageBuilder addNativeImageArguments(Collection<String> arguments) {
        Objects.requireNonNull(arguments, "arguments").forEach(this::addNativeImageArgument);
        return this;
    }

    /**
     * Override the fixed launcher main class for a specialized image.
     *
     * @param value main class
     * @return this builder
     */
    public PyronautNativeImageBuilder mainClass(String value) {
        mainClass = Objects.requireNonNull(value, "value");
        return this;
    }

    /**
     * Execute native-image.
     *
     * @return result of the native-image invocation
     * @throws IOException when preparation or process execution fails
     * @throws InterruptedException if interrupted while native-image runs
     */
    public BuildResult build() throws IOException, InterruptedException {
        Path normalizedOutput = output.toAbsolutePath().normalize();
        Path outputParent = normalizedOutput.getParent();
        if (outputParent != null) {
            Files.createDirectories(outputParent);
        }
        Path normalizedWorkingDirectory = workingDirectory.toAbsolutePath().normalize();
        Files.createDirectories(normalizedWorkingDirectory);

        LinkedHashSet<Path> effectiveClasspath = new LinkedHashSet<>(classpath);
        if (includePython) {
            effectiveClasspath.addAll(pythonClasspath);
        }
        if (effectiveClasspath.isEmpty()) {
            throw new IllegalStateException("A Crema image requires at least one runtime classpath entry");
        }

        List<String> command = new ArrayList<>();
        command.add(nativeImageExecutable.toString());
        if (verbose) {
            command.add("--verbose");
        }
        command.add("-cp");
        command.add(effectiveClasspath.stream().map(Path::toString).collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
        command.addAll(effectiveCommonArguments(effectiveClasspath));
        if (emitBuildReport) {
            command.add("--emit");
            command.add("build-report");
        }
        if (includeSbom) {
            command.add("-H:IncludeSBOM=embed,export");
        }
        if (includePython) {
            command.addAll(PYTHON_ARGUMENTS);
        }
        command.addAll(optimizationArguments());
        command.addAll(nativeImageArguments);
        command.add(mainClass);
        command.add(normalizedOutput.toString());
        List<String> nativeImageCmd = List.copyOf(command);
        int exitCode = commandExecutor.execute(nativeImageCmd, normalizedWorkingDirectory);
        if (exitCode == 0 && includePython) {
            Path languageResources = normalizedOutput.resolveSibling("resources");
            if (!Files.isDirectory(languageResources)) {
                throw new IllegalStateException(
                    "Python native image did not copy language resources beside the executable: " + languageResources
                );
            }
        }
        return new BuildResult(exitCode, normalizedOutput, normalizedWorkingDirectory);
    }

    private List<String> optimizationArguments() {
        if (pgoInstrument && !pgoProfiles.isEmpty()) {
            throw new IllegalStateException("An image cannot be instrumented for PGO and optimized with PGO profiles at the same time");
        }
        List<String> arguments = new ArrayList<>();
        if (pgoInstrument) {
            arguments.add("--pgo-instrument");
        }
        if (!pgoProfiles.isEmpty()) {
            arguments.add("--pgo=" + pgoProfiles.stream().map(Path::toString).collect(java.util.stream.Collectors.joining(",")));
        }
        if (codeCompression) {
            // COMMON_ARGUMENTS ends by locking experimental options again.
            arguments.add("-H:+UnlockExperimentalVMOptions");
            arguments.add("-H:+EnableCodeCompression");
            arguments.add("-H:-UnlockExperimentalVMOptions");
        }
        return arguments;
    }

    private static Path normalizeExisting(Path entry) {
        return Objects.requireNonNull(entry, "entry").toAbsolutePath().normalize();
    }

    private static List<String> effectiveCommonArguments(Collection<Path> classpath) {
        List<String> arguments = new ArrayList<>();
        Set<String> indexedPackages = null;
        for (String argument : COMMON_ARGUMENTS) {
            if (argument.startsWith(PRESERVE + PACKAGE_SELECTOR)) {
                if (indexedPackages == null) {
                    indexedPackages = indexClasspathPackages(classpath);
                }
                addPreservedPackages(argument, indexedPackages, arguments);
            } else {
                arguments.add(argument);
            }
        }
        return arguments;
    }

    // Each package an argument preserves that is of the JDK or of the class path, as an argument of its own
    private static void addPreservedPackages(String argument, Set<String> indexedPackages, List<String> arguments) {
        for (String selector : argument.substring(PRESERVE.length()).split(",")) {
            if (selector.startsWith(PACKAGE_SELECTOR) && isPresent(selector.substring(PACKAGE_SELECTOR.length()), indexedPackages)) {
                arguments.add(PRESERVE + selector);
            }
        }
    }

    private static boolean isPresent(String packageName, Set<String> indexedPackages) {
        return containsJdkPackage(packageName) || hasIndexedPackage(indexedPackages, packagePrefix(packageName));
    }

    // A package selector without the .* that takes in the packages within it
    private static String packagePrefix(String packageName) {
        return packageName.endsWith(".*") ? packageName.substring(0, packageName.length() - 2) : packageName;
    }

    private static boolean containsJdkPackage(String packageName) {
        String packagePrefix = packagePrefix(packageName);
        return ModuleLayer.boot().modules().stream()
            .filter(module -> PRESERVED_JDK_MODULES.contains(module.getName()))
            .flatMap(module -> module.getPackages().stream())
            .anyMatch(candidate -> candidate.equals(packagePrefix) || candidate.startsWith(packagePrefix + "."));
    }

    private static boolean hasIndexedPackage(Set<String> indexedPackages, String packagePrefix) {
        if (indexedPackages.contains(packagePrefix)) {
            return true;
        }
        String childPrefix = packagePrefix + ".";
        for (String candidate : indexedPackages) {
            if (candidate.startsWith(childPrefix)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> indexClasspathPackages(Collection<Path> classpath) {
        Set<String> packages = new HashSet<>();
        for (Path entry : classpath) {
            if (Files.isDirectory(entry)) {
                indexDirectory(entry, packages);
            } else if (Files.isRegularFile(entry) && entry.getFileName().toString().endsWith(".jar")) {
                indexJar(entry, packages);
            }
        }
        return packages;
    }

    private static void indexDirectory(Path entry, Set<String> packages) {
        try (var files = Files.walk(entry)) {
            files.filter(path -> Files.isRegularFile(path) && path.getFileName().toString().endsWith(CLASS_SUFFIX))
                .map(file -> entry.relativize(file).getParent())
                .filter(Objects::nonNull)
                .map(relative -> relative.toString().replace('\\', '/').replace('/', '.'))
                .filter(pkg -> !pkg.isEmpty())
                .forEach(packages::add);
        } catch (IOException _) {
            // Native-image will report unreadable classpath entries itself.
        }
    }

    private static void indexJar(Path entry, Set<String> packages) {
        // Single pass over the central directory per JAR instead of rescanning per preserved package.
        try (ZipFile zip = new ZipFile(entry.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry zipEntry = entries.nextElement();
                String name = zipEntry.getName();
                int slash = name.lastIndexOf('/');
                if (!zipEntry.isDirectory() && name.endsWith(CLASS_SUFFIX) && slash > 0) {
                    packages.add(name.substring(0, slash).replace('/', '.'));
                }
            }
        } catch (IOException _) {
            // Native-image will report unreadable classpath entries itself.
        }
    }

    /**
     * Result returned after invoking native-image.
     *
     * @param exitCode native-image process exit code
     * @param executable generated native executable
     * @param outputDirectory native-image working directory
     */
    public record BuildResult(int exitCode, Path executable, Path outputDirectory) {
    }

    @FunctionalInterface
    interface NativeImageCommandExecutor {
        int execute(List<String> command, Path workingDirectory) throws IOException, InterruptedException;
    }

    private static final class ProcessNativeImageCommandExecutor implements NativeImageCommandExecutor {
        @Override
        public int execute(List<String> command, Path workingDirectory) throws IOException, InterruptedException {
            ProcessBuilder processBuilder = new ProcessBuilder(command)
                .directory(workingDirectory.toFile())
                .inheritIO();
            // The native-build distribution launcher exports its own
            // CLASSPATH (including both production runners). It must not leak
            // into an application image whose explicit -cp is language
            // specific.
            processBuilder.environment().remove("CLASSPATH");
            return processBuilder.start().waitFor();
        }
    }
}
