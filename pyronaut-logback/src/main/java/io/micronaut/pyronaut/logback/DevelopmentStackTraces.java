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
package io.micronaut.pyronaut.logback;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.core.CoreConstants;
import ch.qos.logback.core.pattern.DynamicConverter;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Decides whether console logging prints exceptions raised in Python with
 * {@link PythonFirstThrowableConverter}, and builds the console encoders.
 *
 * <p>It does by default in development mode, when the {@code dev} environment is active, and
 * nowhere else. {@value #COLLAPSE_PROPERTY} (or the {@value #COLLAPSE_ENVIRONMENT} environment
 * variable) set to {@code false} prints every frame in development mode too; set to {@code true}
 * it applies outside development mode.</p>
 */
final class DevelopmentStackTraces {
    static final String COLLAPSE_PROPERTY = "pyronaut.logging.collapse-framework-frames";
    static final String COLLAPSE_ENVIRONMENT = "PYRONAUT_LOGGING_COLLAPSE_FRAMEWORK_FRAMES";
    private static final String ENVIRONMENTS_PROPERTY = "micronaut.environments";
    private static final String ENVIRONMENTS_ENVIRONMENT = "MICRONAUT_ENVIRONMENTS";
    private static final String DEVELOPMENT_ENVIRONMENT = "dev";

    private DevelopmentStackTraces() {
    }

    /**
     * Creates a started console encoder for the pattern, which prints exceptions raised in Python
     * with their Python frames first when {@link #isEnabled()}.
     *
     * @param context The logger context
     * @param pattern The pattern, without a throwable conversion
     * @return The encoder
     */
    static PatternLayoutEncoder consoleEncoder(LoggerContext context, String pattern) {
        PatternLayoutEncoder encoder = new PatternLayoutEncoder();
        encoder.setContext(context);
        if (isEnabled()) {
            registerConverter(context);
            encoder.setPattern(pattern + "%" + PythonFirstThrowableConverter.CONVERSION_WORD);
        } else {
            encoder.setPattern(pattern);
        }
        encoder.start();
        return encoder;
    }

    static boolean isEnabled() {
        return isEnabled(System::getProperty, System::getenv);
    }

    static boolean isEnabled(Function<String, @Nullable String> properties, Function<String, @Nullable String> environment) {
        String configured = firstNonBlank(properties.apply(COLLAPSE_PROPERTY), environment.apply(COLLAPSE_ENVIRONMENT));
        if (configured != null) {
            return Boolean.parseBoolean(configured.trim());
        }
        String environments = firstNonBlank(properties.apply(ENVIRONMENTS_PROPERTY), environment.apply(ENVIRONMENTS_ENVIRONMENT));
        return environments != null && Arrays.stream(environments.split(","))
            .map(name -> name.trim().toLowerCase(Locale.ROOT))
            .anyMatch(DEVELOPMENT_ENVIRONMENT::equals);
    }

    @SuppressWarnings("unchecked")
    private static void registerConverter(LoggerContext context) {
        // The context registry is what a <conversionRule> in logback.xml fills. A supplier, rather
        // than a class name, needs no reflection in the native development launcher.
        Map<String, Supplier<DynamicConverter>> registry =
            (Map<String, Supplier<DynamicConverter>>) context.getObject(CoreConstants.PATTERN_RULE_REGISTRY_FOR_SUPPLIERS);
        if (registry == null) {
            registry = new HashMap<>();
            context.putObject(CoreConstants.PATTERN_RULE_REGISTRY_FOR_SUPPLIERS, registry);
        }
        registry.put(PythonFirstThrowableConverter.CONVERSION_WORD, PythonFirstThrowableConverter::new);
    }

    private static @Nullable String firstNonBlank(@Nullable String first, @Nullable String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second == null || second.isBlank() ? null : second;
    }
}
