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
package io.micronaut.test.pytest;

import io.micronaut.core.annotation.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Represent python originating assertion errors.
 *
 * <p>A failure raised by Python code carries the frames of its Python traceback as its stack trace, most recent call
 * first, so every report that prints a Java stack trace points at the Python file and line that failed.</p>
 */
public class PythonAssertionError extends AssertionError {
    private static final Pattern INTERNAL_STACK_FRAME = Pattern.compile(
        "^(com\\.oracle\\.truffle\\.|com\\.oracle\\.svm\\.|com\\.oracle\\.graal\\.python\\.|org\\.graalvm\\.polyglot\\.|org\\.graalvm\\.python\\.embedding\\.|org\\.junit\\.platform\\.|picocli\\.|io\\.micronaut\\.pyronaut\\.test\\.PyronautTestMain|io\\.micronaut\\.test\\.pytest\\.PytestTestEngine|io\\.micronaut\\.test\\.pytest\\.execution\\.PytestTestExecutor).*"
    );

    // the stack trace holds the frames too: a deserialized failure keeps them there
    private final transient List<PythonFrame> pythonFrames;

    public PythonAssertionError(String message, Throwable cause) {
        super(message, cause);
        this.pythonFrames = List.of();
    }

    public PythonAssertionError(String message) {
        super(message, null);
        this.pythonFrames = List.of();
    }

    private PythonAssertionError(String message, List<PythonFrame> pythonFrames, boolean ignored) {
        super(message, null);
        this.pythonFrames = List.copyOf(pythonFrames);
        if (!this.pythonFrames.isEmpty()) {
            List<StackTraceElement> stackTrace = new ArrayList<>(this.pythonFrames.size());
            for (int i = this.pythonFrames.size() - 1; i >= 0; i--) {
                stackTrace.add(this.pythonFrames.get(i).toStackTraceElement());
            }
            setStackTrace(stackTrace.toArray(StackTraceElement[]::new));
        }
    }

    /**
     * A failure raised by Python code, with the frames of its traceback as its stack trace.
     *
     * @param message The failure as pytest reports it: for an assertion, the assertion and its explanation
     * @param pythonFrames The frames of the Python traceback, outermost first as Python prints them
     * @return The failure
     * @since 0.2.0
     */
    public static PythonAssertionError fromPython(String message, List<PythonFrame> pythonFrames) {
        return new PythonAssertionError(message, pythonFrames, true);
    }

    /**
     * The frames of the Python traceback of the failure, outermost first as Python prints them.
     *
     * @return The frames, empty when the failure does not come from a Python traceback
     * @since 0.2.0
     */
    public List<PythonFrame> pythonFrames() {
        return pythonFrames == null ? List.of() : pythonFrames;
    }

    /**
     * A failure raised by Python code reads as pytest reports it, without the Java type in front.
     *
     * @return The description
     */
    @Override
    public String toString() {
        if (pythonFrames().isEmpty()) {
            return super.toString();
        }
        String message = getMessage();
        return message == null || message.isBlank() ? "AssertionError" : message;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        Throwable self = super.fillInStackTrace();
        StackTraceElement[] filtered = filterStackTrace(getStackTrace());
        setStackTrace(filtered);
        return self;
    }

    static StackTraceElement[] filterStackTrace(StackTraceElement[] stackTrace) {
        return Arrays.stream(stackTrace)
            .filter(frame -> !"java.base".equals(frame.getModuleName()))
            .filter(frame -> !"org.graalvm.nativeimage.builder".equals(frame.getModuleName()))
            .filter(frame -> !"org.graalvm.truffle.runtime.svm".equals(frame.getModuleName()))
            .filter(frame -> !INTERNAL_STACK_FRAME.matcher(frame.getClassName()).matches())
            .toArray(StackTraceElement[]::new);
    }

    /**
     * A frame of a Python traceback.
     *
     * @param module The module the code belongs to, for example {@code tests.test_app}
     * @param function The function, for example {@code test_index}
     * @param path The path of the Python file, as pytest reports it
     * @param line The line, starting at 1
     * @since 0.2.0
     */
    public record PythonFrame(@Nullable String module, String function, String path, int line) {

        public PythonFrame {
            Objects.requireNonNull(function, "function");
            Objects.requireNonNull(path, "path");
        }

        /**
         * The frame as a Java stack trace element: the module stands for the class and the file name for the source
         * file, so IDEs link the frame to the Python file.
         *
         * @return The element
         */
        public StackTraceElement toStackTraceElement() {
            String fileName = path;
            int separator = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\'));
            if (separator >= 0) {
                fileName = fileName.substring(separator + 1);
            }
            String declaringClass = module == null || module.isBlank() ? moduleOf(fileName) : module;
            return new StackTraceElement(declaringClass, function, fileName, line > 0 ? line : -1);
        }

        /**
         * The location as Python tools print it: the path and the line, then the function.
         *
         * @return The location
         */
        public String location() {
            return path + ":" + line + " in " + function;
        }

        private static String moduleOf(String fileName) {
            return fileName.endsWith(".py") ? fileName.substring(0, fileName.length() - 3) : fileName;
        }
    }
}
