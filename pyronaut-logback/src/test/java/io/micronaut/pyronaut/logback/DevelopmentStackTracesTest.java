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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.core.encoder.Encoder;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class DevelopmentStackTracesTest {
    private static final String ENVIRONMENTS = "micronaut.environments";

    private final LoggerContext context = new LoggerContext();

    @TempDir
    Path projectDir;

    private String previousFullStack;

    @BeforeEach
    void rememberFullStack() {
        previousFullStack = System.getProperty(DevelopmentStackTraces.FULL_STACK_PROPERTY);
    }

    @AfterEach
    void cleanUp() {
        context.stop();
        System.clearProperty(ENVIRONMENTS);
        if (previousFullStack == null) {
            System.clearProperty(DevelopmentStackTraces.FULL_STACK_PROPERTY);
        } else {
            System.setProperty(DevelopmentStackTraces.FULL_STACK_PROPERTY, previousFullStack);
        }
        System.clearProperty(PyronautLauncherLogging.APPLICATION_DEFAULTS_MARKER);
    }

    /**
     * Activates the dev environment with frames collapsed, which the system property keeps even when
     * PYRONAUT_LOGGING_FULL_STACK is set in the environment the tests run in.
     */
    private static void developmentMode() {
        System.setProperty(ENVIRONMENTS, "dev");
        System.setProperty(DevelopmentStackTraces.FULL_STACK_PROPERTY, "false");
    }

    @Test
    void appliesOnlyInDevelopmentModeByDefault() {
        assertTrue(enabled(Map.of(ENVIRONMENTS, "dev"), Map.of()));
        assertTrue(enabled(Map.of(ENVIRONMENTS, "local, DEV"), Map.of()));
        assertTrue(enabled(Map.of(), Map.of("MICRONAUT_ENVIRONMENTS", "dev")));
        assertFalse(enabled(Map.of(), Map.of()));
        assertFalse(enabled(Map.of(ENVIRONMENTS, "test"), Map.of()));
        assertFalse(enabled(Map.of(ENVIRONMENTS, "development"), Map.of()));
        // Micronaut activates the environments of both the property and the variable
        assertTrue(enabled(Map.of(ENVIRONMENTS, "local"), Map.of("MICRONAUT_ENVIRONMENTS", "dev")));
        assertTrue(enabled(Map.of(ENVIRONMENTS, "dev"), Map.of("MICRONAUT_ENVIRONMENTS", "local")));
        assertFalse(enabled(Map.of(ENVIRONMENTS, "local"), Map.of("MICRONAUT_ENVIRONMENTS", "test")));
    }

    @Test
    void fullStackShowsEveryFrameInDevelopmentMode() {
        assertFalse(enabled(Map.of(ENVIRONMENTS, "dev", DevelopmentStackTraces.FULL_STACK_PROPERTY, "true"), Map.of()));
        assertFalse(enabled(Map.of(ENVIRONMENTS, "dev"), Map.of(DevelopmentStackTraces.FULL_STACK_ENVIRONMENT, "true")));
        assertTrue(enabled(Map.of(ENVIRONMENTS, "dev", DevelopmentStackTraces.FULL_STACK_PROPERTY, "false"), Map.of()));
        // The system property wins over the environment variable.
        assertTrue(enabled(
            Map.of(ENVIRONMENTS, "dev", DevelopmentStackTraces.FULL_STACK_PROPERTY, "false"),
            Map.of(DevelopmentStackTraces.FULL_STACK_ENVIRONMENT, "true")
        ));
        // Outside development mode stack traces are always printed in full.
        assertFalse(enabled(Map.of(DevelopmentStackTraces.FULL_STACK_PROPERTY, "false"), Map.of()));
    }

    @Test
    void developmentConsoleCollapsesFrameworkFrames() {
        developmentMode();

        String logged = logRequestFailure();

        assertTrue(logged.contains(": Unexpected error" + System.lineSeparator()
            + "java.lang.IllegalStateException: Request failed" + System.lineSeparator()
            + "\t... 5 framework frames" + System.lineSeparator()
            + "Caused by: java.lang.RuntimeException: ValueError: no owner 42" + System.lineSeparator()
            + "\tat <python>.find_owner("), logged);
        assertFalse(logged.contains("RouteExecutor"), logged);
    }

    @Test
    void theSettingShowsEveryFrameInDevelopmentMode() {
        developmentMode();
        System.setProperty(DevelopmentStackTraces.FULL_STACK_PROPERTY, "true");
        Throwable failure = PythonFirstThrowableConverterTest.requestFailure(projectDir);

        String logged = logRequestFailure();

        assertFalse(logged.contains("framework frames"), logged);
        for (Throwable current = failure; current != null; current = current.getCause()) {
            StackTraceElement[] frames = current.getStackTrace();
            // The last frame of the cause is the one it shares with the request, which Logback
            // always folds into "... 1 common frames omitted".
            int shown = current == failure ? frames.length : frames.length - 1;
            for (int i = 0; i < shown; i++) {
                assertTrue(logged.contains("\tat " + frames[i] + System.lineSeparator()), "missing " + frames[i] + " in " + logged);
            }
        }
    }

    @Test
    void developmentConsoleStartsEachConverterOnce() {
        developmentMode();
        Map<String, String> registry = new java.util.HashMap<>();
        registry.put("started", CountingConverter.class.getName());
        context.putObject(ch.qos.logback.core.CoreConstants.PATTERN_RULE_REGISTRY, registry);
        CountingConverter.STARTS.set(0);

        LayoutWrappingEncoder<ILoggingEvent> encoder = DevelopmentStackTraces.consoleEncoder(context, "%started %msg%n");

        assertEquals("%started %msg%n", pattern(encoder));
        // a PatternLayoutEncoder would compile and start a first layout, then discard it
        assertEquals(1, CountingConverter.STARTS.get());
    }

    /**
     * A converter that counts how often a layout starts it.
     */
    public static final class CountingConverter extends ch.qos.logback.classic.pattern.ClassicConverter {
        static final java.util.concurrent.atomic.AtomicInteger STARTS = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public void start() {
            STARTS.incrementAndGet();
            super.start();
        }

        @Override
        public String convert(ILoggingEvent event) {
            return "";
        }
    }

    @Test
    void productionConsoleIsUnchanged() {
        // the environments of MICRONAUT_ENVIRONMENTS stay active whatever the property says
        assumeFalse(DevelopmentStackTraces.isEnabled(name -> null, System::getenv),
            "the environment variables of this run turn development mode on");
        System.setProperty(ENVIRONMENTS, "prod");

        PyronautLauncherLogging.initializeApplicationDefaults(context, null);

        LayoutWrappingEncoder<ILoggingEvent> encoder = rootEncoder();
        assertEquals(
            "%cyan(%d{yyyy-MM-dd HH:mm:ss.SSS}) %gray([%level]) %magenta(%logger{36}): %msg%n",
            pattern(encoder)
        );
        assertTrue(logRequestFailure().contains("\tat io.micronaut.http.server.RouteExecutor.handle(RouteExecutor.java:411)"));
    }

    @Test
    void pythonDictConfigConsoleHandlersUseTheDevelopmentConverter() {
        developmentMode();
        LoggerContext shared = (LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        try {
            LogbackConfigurer.configure(Map.of(
                "formatters", Map.of("plain", Map.of("format", "%(message)s")),
                "handlers", Map.of(
                    "console", Map.of("class", "logging.StreamHandler", "formatter", "plain"),
                    "file", Map.of("class", "logging.FileHandler", "formatter", "plain",
                        "filename", projectDir.resolve("app.log").toString())
                ),
                "root", Map.of("level", "INFO", "handlers", java.util.List.of("console", "file"))
            ));
            Logger root = shared.getLogger(Logger.ROOT_LOGGER_NAME);
            LayoutWrappingEncoder<ILoggingEvent> console = encoder(((ConsoleAppender<ILoggingEvent>) root.getAppender("console")).getEncoder());
            LayoutWrappingEncoder<ILoggingEvent> file = encoder(((ch.qos.logback.core.FileAppender<ILoggingEvent>) root.getAppender("file")).getEncoder());
            assertEquals("%msg%n", pattern(console));
            assertEquals("%msg%n", pattern(file));
            String consoleOutput = encodeRequestFailure(console, shared);
            assertTrue(consoleOutput.contains("\t... 5 framework frames"), consoleOutput);
            String fileOutput = encodeRequestFailure(file, shared);
            assertTrue(fileOutput.contains("\tat io.micronaut.http.server.RouteExecutor.handle(RouteExecutor.java:411)"), fileOutput);
            assertFalse(fileOutput.contains("framework frames"), fileOutput);
        } finally {
            shared.reset();
            System.clearProperty(PyronautLauncherLogging.PYTHON_LOGGING_CONFIGURED);
        }
    }

    @Test
    void consoleHandlersKeepTheThrowableConversionTheirFormatAsksFor() {
        developmentMode();
        LoggerContext shared = (LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        try {
            LogbackConfigurer.configure(Map.of(
                "formatters", Map.of(
                    "short", Map.of("format", "%(message)s%n%ex{short}"),
                    "none", Map.of("format", "%(message)s%nopex")
                ),
                "handlers", Map.of(
                    "short", Map.of("class", "logging.StreamHandler", "formatter", "short"),
                    "none", Map.of("class", "logging.StreamHandler", "formatter", "none")
                ),
                "root", Map.of("level", "INFO", "handlers", java.util.List.of("short", "none"))
            ));
            Logger root = shared.getLogger(Logger.ROOT_LOGGER_NAME);

            String shortTrace = encodeRequestFailure(encoder(((ConsoleAppender<ILoggingEvent>) root.getAppender("short")).getEncoder()), shared);
            // %ex{short}: the first frame of the exception, printed once, with no frames reordered or collapsed
            assertEquals(1, shortTrace.split("IllegalStateException: Request failed", -1).length - 1, shortTrace);
            assertTrue(shortTrace.contains("\tat io.micronaut.http.server.RouteExecutor.handle(RouteExecutor.java:411)"), shortTrace);
            assertFalse(shortTrace.contains("framework frames"), shortTrace);

            String noTrace = encodeRequestFailure(encoder(((ConsoleAppender<ILoggingEvent>) root.getAppender("none")).getEncoder()), shared);
            assertEquals("Unexpected error", noTrace.strip(), noTrace);
        } finally {
            shared.reset();
            System.clearProperty(PyronautLauncherLogging.PYTHON_LOGGING_CONFIGURED);
        }
    }

    private String encodeRequestFailure(LayoutWrappingEncoder<ILoggingEvent> encoder, LoggerContext loggerContext) {
        Logger logger = loggerContext.getLogger("petclinic.owners");
        LoggingEvent event = new LoggingEvent(
            Logger.class.getName(),
            logger,
            Level.ERROR,
            "Unexpected error",
            PythonFirstThrowableConverterTest.requestFailure(projectDir),
            null
        );
        return new String(encoder.encode(event), StandardCharsets.UTF_8);
    }

    private String logRequestFailure() {
        if (!context.getLogger(Logger.ROOT_LOGGER_NAME).iteratorForAppenders().hasNext()) {
            PyronautLauncherLogging.initializeApplicationDefaults(context, null);
        }
        Logger logger = context.getLogger("petclinic.owners");
        LoggingEvent event = new LoggingEvent(
            Logger.class.getName(),
            logger,
            Level.ERROR,
            "Unexpected error",
            PythonFirstThrowableConverterTest.requestFailure(projectDir),
            null
        );
        return new String(rootEncoder().encode(event), StandardCharsets.UTF_8);
    }

    private LayoutWrappingEncoder<ILoggingEvent> rootEncoder() {
        ConsoleAppender<ILoggingEvent> appender = (ConsoleAppender<ILoggingEvent>) context.getLogger(Logger.ROOT_LOGGER_NAME)
            .iteratorForAppenders()
            .next();
        return encoder(appender.getEncoder());
    }

    private static LayoutWrappingEncoder<ILoggingEvent> encoder(Encoder<ILoggingEvent> encoder) {
        return (LayoutWrappingEncoder<ILoggingEvent>) encoder;
    }

    private static String pattern(LayoutWrappingEncoder<ILoggingEvent> encoder) {
        return ((PatternLayout) encoder.getLayout()).getPattern();
    }

    private static boolean enabled(Map<String, String> properties, Map<String, String> environment) {
        return DevelopmentStackTraces.isEnabled(properties::get, environment::get);
    }
}
