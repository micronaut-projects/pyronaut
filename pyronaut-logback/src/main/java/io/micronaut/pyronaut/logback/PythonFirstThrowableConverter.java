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
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.CoreConstants;
import org.jspecify.annotations.Nullable;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Renders the stack trace of a logged exception raised in Python for reading during development.
 *
 * <p>When an exception, or one of its causes, carries Python frames (frames whose class is
 * {@code <python>}), every exception of the chain is printed with its Python frames first and each
 * run of two or more framework frames (Micronaut, Netty, Reactor, GraalVM and Truffle, the JDK)
 * collapsed into one {@code ... N framework frames} line. Python file paths under the working
 * directory are printed relative to it; other paths are left as they are. An exception without
 * Python frames is printed in full, as Logback's {@code %ex} prints it.</p>
 */
final class PythonFirstThrowableConverter extends ThrowableProxyConverter {
    /**
     * The conversion word the development console patterns use.
     */
    static final String CONVERSION_WORD = "pyronautEx";

    private static final String[] FRAMEWORK_PACKAGES = {
        "io.micronaut.",
        "io.netty.",
        "reactor.",
        "org.reactivestreams.",
        "org.graalvm.",
        "com.oracle.truffle.",
        "com.oracle.graal.",
        "java.",
        "javax.",
        "jdk.",
        "sun.",
        "com.sun.",
        "ch.qos.logback.",
        "org.slf4j."
    };

    private final @Nullable Path workingDirectory;

    PythonFirstThrowableConverter() {
        this(currentWorkingDirectory());
    }

    PythonFirstThrowableConverter(@Nullable Path workingDirectory) {
        this.workingDirectory = workingDirectory == null || workingDirectory.getNameCount() == 0
            ? null
            : workingDirectory.toAbsolutePath().normalize();
    }

    @Override
    protected String throwableProxyToString(IThrowableProxy throwable) {
        if (!hasGuestFrames(throwable, Collections.newSetFromMap(new IdentityHashMap<>()))) {
            return super.throwableProxyToString(throwable);
        }
        StringBuilder builder = new StringBuilder(BUILDER_CAPACITY);
        append(builder, null, ThrowableProxyUtil.REGULAR_EXCEPTION_INDENT, throwable);
        return builder.toString();
    }

    private void append(StringBuilder builder, @Nullable String prefix, int indent, @Nullable IThrowableProxy throwable) {
        if (throwable == null) {
            return;
        }
        ThrowableProxyUtil.indent(builder, indent - 1);
        if (prefix != null) {
            builder.append(prefix);
        }
        ThrowableProxyUtil.subjoinExceptionMessage(builder, throwable);
        builder.append(CoreConstants.LINE_SEPARATOR);
        appendFrames(builder, indent, throwable);
        IThrowableProxy[] suppressed = throwable.getSuppressed();
        if (suppressed != null) {
            for (IThrowableProxy current : suppressed) {
                append(builder, CoreConstants.SUPPRESSED, indent + ThrowableProxyUtil.SUPPRESSED_EXCEPTION_INDENT, current);
            }
        }
        append(builder, CoreConstants.CAUSED_BY, indent, throwable.getCause());
    }

    private void appendFrames(StringBuilder builder, int indent, IThrowableProxy throwable) {
        StackTraceElementProxy[] frames = throwable.getStackTraceElementProxyArray();
        if (frames == null) {
            return;
        }
        int commonFrames = Math.max(0, Math.min(throwable.getCommonFrames(), frames.length));
        int ownFrames = frames.length - commonFrames;
        List<StackTraceElementProxy> hostFrames = new ArrayList<>(ownFrames);
        for (int i = 0; i < ownFrames; i++) {
            StackTraceElementProxy frame = frames[i];
            StackTraceElement element = frame.getStackTraceElement();
            if (isGuestFrame(element)) {
                ThrowableProxyUtil.indent(builder, indent);
                builder.append("at ").append(relativize(element)).append(CoreConstants.LINE_SEPARATOR);
            } else {
                hostFrames.add(frame);
            }
        }
        int frameworkRun = 0;
        for (int i = 0; i < hostFrames.size(); i++) {
            StackTraceElementProxy frame = hostFrames.get(i);
            if (isFrameworkFrame(frame.getStackTraceElement())) {
                frameworkRun++;
                continue;
            }
            appendFrameworkRun(builder, indent, hostFrames, i, frameworkRun);
            frameworkRun = 0;
            appendHostFrame(builder, indent, frame);
        }
        appendFrameworkRun(builder, indent, hostFrames, hostFrames.size(), frameworkRun);
        if (commonFrames > 0) {
            ThrowableProxyUtil.indent(builder, indent);
            builder.append("... ").append(commonFrames).append(" common frames omitted").append(CoreConstants.LINE_SEPARATOR);
        }
    }

    private void appendFrameworkRun(StringBuilder builder, int indent, List<StackTraceElementProxy> frames, int end, int length) {
        if (length == 1) {
            // A single frame is as short as the line that would replace it.
            appendHostFrame(builder, indent, frames.get(end - 1));
        } else if (length > 1) {
            ThrowableProxyUtil.indent(builder, indent);
            builder.append("... ").append(length).append(" framework frames").append(CoreConstants.LINE_SEPARATOR);
        }
    }

    private void appendHostFrame(StringBuilder builder, int indent, StackTraceElementProxy frame) {
        ThrowableProxyUtil.indent(builder, indent);
        builder.append(frame);
        extraData(builder, frame);
        builder.append(CoreConstants.LINE_SEPARATOR);
    }

    private StackTraceElement relativize(StackTraceElement element) {
        String fileName = element.getFileName();
        if (workingDirectory == null || fileName == null) {
            return element;
        }
        Path file;
        try {
            file = Path.of(fileName);
        } catch (InvalidPathException e) {
            return element;
        }
        if (!file.isAbsolute()) {
            return element;
        }
        file = file.normalize();
        if (!file.startsWith(workingDirectory) || file.equals(workingDirectory)) {
            return element;
        }
        String relative = workingDirectory.relativize(file).toString();
        return new StackTraceElement(element.getClassName(), element.getMethodName(), relative, element.getLineNumber());
    }

    private static boolean hasGuestFrames(@Nullable IThrowableProxy throwable, Set<IThrowableProxy> seen) {
        if (throwable == null || !seen.add(throwable)) {
            return false;
        }
        StackTraceElementProxy[] frames = throwable.getStackTraceElementProxyArray();
        if (frames != null) {
            for (StackTraceElementProxy frame : frames) {
                if (isGuestFrame(frame.getStackTraceElement())) {
                    return true;
                }
            }
        }
        IThrowableProxy[] suppressed = throwable.getSuppressed();
        if (suppressed != null) {
            for (IThrowableProxy current : suppressed) {
                if (hasGuestFrames(current, seen)) {
                    return true;
                }
            }
        }
        return hasGuestFrames(throwable.getCause(), seen);
    }

    /**
     * Whether a frame belongs to guest code. GraalVM reports a guest frame with the language in
     * angle brackets as its class name, for example {@code <python>}.
     *
     * @param element The frame
     * @return True for a guest frame
     */
    static boolean isGuestFrame(StackTraceElement element) {
        String className = element.getClassName();
        return className.startsWith("<") && className.endsWith(">");
    }

    /**
     * Whether a host frame belongs to the framework rather than to the application.
     *
     * @param element The frame
     * @return True for a framework frame
     */
    static boolean isFrameworkFrame(StackTraceElement element) {
        String className = element.getClassName();
        for (String frameworkPackage : FRAMEWORK_PACKAGES) {
            if (className.startsWith(frameworkPackage)) {
                return true;
            }
        }
        // Classes Micronaut generates for application beans, such as $OwnerController$Definition$Exec.
        int simpleName = className.lastIndexOf('.') + 1;
        return className.startsWith("$", simpleName);
    }

    private static @Nullable Path currentWorkingDirectory() {
        String directory = System.getProperty("user.dir");
        if (directory == null || directory.isBlank()) {
            return null;
        }
        try {
            return Path.of(directory);
        } catch (InvalidPathException e) {
            return null;
        }
    }
}
