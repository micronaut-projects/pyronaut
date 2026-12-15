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
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.pattern.EnsureExceptionHandling;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Context;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import ch.qos.logback.core.pattern.Converter;
import ch.qos.logback.core.pattern.ConverterUtil;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * Decides whether console logging prints exceptions raised in Python with
 * {@link PythonFirstThrowableConverter}, and builds the console encoders.
 *
 * <p>It does in development mode, when the {@code dev} environment is active, and nowhere else.
 * {@value #FULL_STACK_PROPERTY} (or the {@value #FULL_STACK_ENVIRONMENT} environment variable) set
 * to {@code true} prints every frame in development mode too.</p>
 */
final class DevelopmentStackTraces {
    static final String FULL_STACK_PROPERTY = "pyronaut.logging.full-stack";
    static final String FULL_STACK_ENVIRONMENT = "PYRONAUT_LOGGING_FULL_STACK";
    private static final String ENVIRONMENTS_PROPERTY = "micronaut.environments";
    private static final String ENVIRONMENTS_ENVIRONMENT = "MICRONAUT_ENVIRONMENTS";
    private static final String DEVELOPMENT_ENVIRONMENT = "dev";

    private DevelopmentStackTraces() {
    }

    /**
     * Creates a started console encoder for the pattern, which prints exceptions raised in Python
     * with their Python frames first when {@link #isEnabled()}.
     *
     * <p>The pattern is used as given. Only where Logback would add its own throwable conversion,
     * because the pattern has none, is {@link PythonFirstThrowableConverter} added instead, so a
     * pattern with {@code %ex{short}} or {@code %nopex} keeps what it asks for.</p>
     *
     * @param context The logger context
     * @param pattern The pattern
     * @return The encoder
     */
    static LayoutWrappingEncoder<ILoggingEvent> consoleEncoder(LoggerContext context, String pattern) {
        if (!isEnabled()) {
            PatternLayoutEncoder encoder = new PatternLayoutEncoder();
            encoder.setContext(context);
            encoder.setPattern(pattern);
            encoder.start();
            return encoder;
        }
        // the layout is built here, once: a PatternLayoutEncoder would start a layout of its own first
        PatternLayout layout = new PatternLayout();
        layout.setContext(context);
        layout.setPattern(pattern);
        layout.setPostCompileProcessor(new PythonFirstExceptionHandling());
        layout.start();
        LayoutWrappingEncoder<ILoggingEvent> encoder = new LayoutWrappingEncoder<>();
        encoder.setContext(context);
        encoder.setLayout(layout);
        encoder.start();
        return encoder;
    }

    static boolean isEnabled() {
        return isEnabled(System::getProperty, System::getenv);
    }

    static boolean isEnabled(UnaryOperator<@Nullable String> properties, UnaryOperator<@Nullable String> environment) {
        String fullStack = firstNonBlank(properties.apply(FULL_STACK_PROPERTY), environment.apply(FULL_STACK_ENVIRONMENT));
        return (fullStack == null || !Boolean.parseBoolean(fullStack.trim())) && isDevelopment(properties, environment);
    }

    private static boolean isDevelopment(UnaryOperator<@Nullable String> properties, UnaryOperator<@Nullable String> environment) {
        // Micronaut activates the environments of both the property and the variable
        return Stream.of(properties.apply(ENVIRONMENTS_PROPERTY), environment.apply(ENVIRONMENTS_ENVIRONMENT))
            .filter(environments -> environments != null && !environments.isBlank())
            .flatMap(environments -> Stream.of(environments.split(",")))
            .map(name -> name.trim().toLowerCase(Locale.ROOT))
            .anyMatch(DEVELOPMENT_ENVIRONMENT::equals);
    }

    private static @Nullable String firstNonBlank(@Nullable String first, @Nullable String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second == null || second.isBlank() ? null : second;
    }

    /**
     * Logback's post-compile step for a pattern without a throwable conversion, appending
     * {@link PythonFirstThrowableConverter} rather than the standard one. A pattern with a
     * throwable conversion of its own, {@code %nopex} included, is left as it is.
     */
    private static final class PythonFirstExceptionHandling extends EnsureExceptionHandling {
        @Override
        public void process(Context context, Converter<ILoggingEvent> head) {
            if (head != null && !chainHandlesThrowable(head)) {
                ConverterUtil.findTail(head).setNext(new PythonFirstThrowableConverter());
            } else {
                super.process(context, head);
            }
        }
    }
}
