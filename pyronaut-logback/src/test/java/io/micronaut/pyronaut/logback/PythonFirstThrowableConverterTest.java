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

import ch.qos.logback.classic.pattern.ThrowableProxyConverter;
import ch.qos.logback.classic.spi.ThrowableProxy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PythonFirstThrowableConverterTest {
    private static final String NL = System.lineSeparator();

    @TempDir
    Path projectDir;

    /**
     * A request failure as the framework logs it: a framework exception caused by one raised in
     * Python, whose Python code called into Java that called back into the framework.
     */
    static Throwable requestFailure(Path projectDir) {
        RuntimeException python = new RuntimeException("ValueError: no owner 42");
        python.setStackTrace(new StackTraceElement[] {
            frame("java.lang.Integer", "parseInt", "Integer.java", 662),
            frame("com.oracle.truffle.host.HostMethodDesc$SingleMethod", "invoke", "HostMethodDesc.java", 320),
            frame("<python>", "find_owner", projectDir.resolve("src/petclinic/owners.py").toString(), 42),
            frame("<python>", "loads", "/opt/graalpy/lib/python3.13/json/__init__.py", 346),
            frame("<python>", "show_owner", "/graalpy_vfs/src/petclinic/routes.py", 18),
            frame("org.graalvm.polyglot.Value", "execute", "Value.java", 878),
            frame("com.oracle.truffle.polyglot.PolyglotValueDispatch", "execute", "PolyglotValueDispatch.java", 2410),
            frame("com.example.petclinic.AuditService", "record", "AuditService.java", 27),
            frame("io.micronaut.context.DefaultBeanContext", "getBean", "DefaultBeanContext.java", 1050),
            frame("com.example.petclinic.Main", "main", "Main.java", 12),
            frame("java.lang.Thread", "run", "Thread.java", 1583)
        });
        IllegalStateException request = new IllegalStateException("Request failed", python);
        request.setStackTrace(new StackTraceElement[] {
            frame("io.micronaut.http.server.RouteExecutor", "handle", "RouteExecutor.java", 411),
            frame("io.micronaut.http.server.RouteExecutor", "execute", "RouteExecutor.java", 380),
            frame("petclinic.owners.$OwnerController$Definition$Exec", "dispatch", null, -1),
            frame("io.netty.channel.AbstractChannelHandlerContext", "fireChannelRead", "AbstractChannelHandlerContext.java", 444),
            frame("java.lang.Thread", "run", "Thread.java", 1583)
        });
        return request;
    }

    @Test
    void printsPythonFramesFirstAndCollapsesFrameworkFrames() {
        String rendered = render(new PythonFirstThrowableConverter(projectDir), requestFailure(projectDir));

        assertEquals(
            "java.lang.IllegalStateException: Request failed" + NL
                + "\t... 5 framework frames" + NL
                + "Caused by: java.lang.RuntimeException: ValueError: no owner 42" + NL
                + "\tat <python>.find_owner(" + Path.of("src", "petclinic", "owners.py") + ":42)" + NL
                + "\tat <python>.loads(/opt/graalpy/lib/python3.13/json/__init__.py:346)" + NL
                + "\tat <python>.show_owner(/graalpy_vfs/src/petclinic/routes.py:18)" + NL
                + "\t... 4 framework frames" + NL
                + "\tat com.example.petclinic.AuditService.record(AuditService.java:27)" + NL
                + "\tat io.micronaut.context.DefaultBeanContext.getBean(DefaultBeanContext.java:1050)" + NL
                + "\tat com.example.petclinic.Main.main(Main.java:12)" + NL
                + "\t... 1 common frames omitted" + NL,
            rendered
        );
    }

    @Test
    void printsSuppressedExceptionsWithTheirPythonFrames() {
        Throwable failure = requestFailure(projectDir);
        IllegalArgumentException cleanup = new IllegalArgumentException("cleanup failed");
        cleanup.setStackTrace(new StackTraceElement[] {
            frame("<python>", "close", projectDir.resolve("src/petclinic/db.py").toString(), 9),
            frame("io.micronaut.runtime.Shutdown", "close", "Shutdown.java", 1),
            frame("io.micronaut.runtime.Shutdown", "run", "Shutdown.java", 2)
        });
        failure.addSuppressed(cleanup);

        String rendered = render(new PythonFirstThrowableConverter(projectDir), failure);

        assertTrue(rendered.contains(
            "\tSuppressed: java.lang.IllegalArgumentException: cleanup failed" + NL
                + "\t\tat <python>.close(" + Path.of("src", "petclinic", "db.py") + ":9)" + NL
                + "\t\t... 2 framework frames" + NL
                + "Caused by: java.lang.RuntimeException: ValueError: no owner 42" + NL
        ), rendered);
    }

    @Test
    void printsExceptionsWithoutPythonFramesInFull() {
        IllegalStateException failure = new IllegalStateException("Startup failed");
        failure.setStackTrace(new StackTraceElement[] {
            frame("io.micronaut.context.DefaultBeanContext", "start", "DefaultBeanContext.java", 10),
            frame("io.micronaut.runtime.Micronaut", "start", "Micronaut.java", 20),
            frame("java.lang.Thread", "run", "Thread.java", 1583)
        });
        ThrowableProxyConverter standard = new ThrowableProxyConverter();
        standard.start();

        String rendered = render(new PythonFirstThrowableConverter(projectDir), failure);

        assertEquals(standard.convert(event(failure)), rendered);
        assertTrue(rendered.contains("at io.micronaut.runtime.Micronaut.start(Micronaut.java:20)"), rendered);
        assertFalse(rendered.contains("framework frames"), rendered);
    }

    @Test
    void printsExceptionsWithOnlyOtherGuestLanguageFramesInFull() {
        IllegalStateException failure = new IllegalStateException("Script failed");
        failure.setStackTrace(new StackTraceElement[] {
            frame("<js>", "render", "view.js", 3),
            frame("org.graalvm.polyglot.Value", "execute", "Value.java", 878),
            frame("io.micronaut.http.server.RouteExecutor", "handle", "RouteExecutor.java", 411),
            frame("java.lang.Thread", "run", "Thread.java", 1583)
        });
        ThrowableProxyConverter standard = new ThrowableProxyConverter();
        standard.start();

        String rendered = render(new PythonFirstThrowableConverter(projectDir), failure);

        assertEquals(standard.convert(event(failure)), rendered);
        assertFalse(rendered.contains("framework frames"), rendered);
    }

    @Test
    void leavesPathsAloneWithoutAWorkingDirectory() {
        String rendered = render(new PythonFirstThrowableConverter(null), requestFailure(projectDir));

        assertTrue(rendered.contains("\tat <python>.find_owner(" + projectDir.resolve("src/petclinic/owners.py") + ":42)"), rendered);
    }

    @Test
    void classifiesFrames() {
        assertTrue(PythonFirstThrowableConverter.isPythonFrame(frame("<python>", "f", "a.py", 1)));
        assertFalse(PythonFirstThrowableConverter.isPythonFrame(frame("<js>", "f", "a.js", 1)));
        assertFalse(PythonFirstThrowableConverter.isPythonFrame(frame("com.example.Python", "f", "Python.java", 1)));
        for (String className : List.of(
            "io.micronaut.http.server.RouteExecutor",
            "io.netty.channel.DefaultChannelPipeline",
            "reactor.core.publisher.Mono",
            "com.oracle.truffle.polyglot.PolyglotValueDispatch",
            "com.oracle.graal.python.nodes.call.CallNode",
            "org.graalvm.polyglot.Value",
            "jdk.internal.reflect.DirectMethodHandleAccessor",
            "java.lang.reflect.Method",
            "example.$OwnerController$Definition$Exec"
        )) {
            assertTrue(PythonFirstThrowableConverter.isFrameworkFrame(frame(className, "m", null, -1)), className);
        }
        assertFalse(PythonFirstThrowableConverter.isFrameworkFrame(frame("com.example.OwnerService", "m", null, -1)));
        assertFalse(PythonFirstThrowableConverter.isFrameworkFrame(frame("OwnerService", "m", null, -1)));
    }

    static String render(PythonFirstThrowableConverter converter, Throwable throwable) {
        converter.start();
        return converter.convert(event(throwable));
    }

    static ch.qos.logback.classic.spi.LoggingEvent event(Throwable throwable) {
        ch.qos.logback.classic.spi.LoggingEvent event = new ch.qos.logback.classic.spi.LoggingEvent();
        event.setThrowableProxy(new ThrowableProxy(throwable));
        return event;
    }

    static StackTraceElement frame(String className, String method, String file, int line) {
        return new StackTraceElement(className, method, file, line);
    }
}
