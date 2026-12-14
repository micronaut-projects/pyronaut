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
package io.micronaut.pyronaut.run.python;

import io.micronaut.context.python.GraalPyContextFactory;
import io.micronaut.context.python.PythonContextRuntime;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class GraalPySharedEngineSentinelTest {
    // Isolate the metaclass assignment reported in https://github.com/micronaut-projects/pyronaut/issues/517.
    private static final String CREATE_SENTINEL = """
        class Sentinel(type):
            def __new__(metaclass, name, bases, attributes):
                marker = type.__new__(metaclass, name, bases, attributes)
                marker.__class__ = marker
                return marker

        class Marker(Sentinel, metaclass=Sentinel):
            pass

        assert type(Marker) is Marker
        """;

    @Test
    void permitsSentinelMetaclassAssignmentWithSharedEngine() {
        try (var standalone = Context.create("python")) {
            assertDoesNotThrow(() -> {
                standalone.eval("python", CREATE_SENTINEL);
            }, "Sentinel assignment with an implicit engine");
        }

        try (var engine = Engine.create("python");
             var first = Context.newBuilder("python").engine(engine).build();
             var second = Context.newBuilder("python").engine(engine).build()) {
            first.initialize("python");
            assertDoesNotThrow(() -> {
                second.eval("python", CREATE_SENTINEL);
            }, "Sentinel assignment with a shared engine");
        }
    }

    @Test
    void permitsSentinelMetaclassAssignmentInMicronautContext() throws Exception {
        Context context = GraalPyContextFactory.bootstrapReusableContext(getClass().getClassLoader());
        try {
            assertDoesNotThrow(() -> {
                context.eval("python", CREATE_SENTINEL);
            }, "Sentinel assignment in Micronaut's GraalPy context");
        } finally {
            PythonContextRuntime.setReuseContext(false);
            PythonContextRuntime.resetContext();
            context.close();
        }
    }
}
