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
package io.micronaut.pyronaut.dev;

import io.micronaut.python.processing.model.ScriptDef;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

import java.util.ArrayList;
import java.util.List;

final class PythonTestModule {
    private static final Source TOP_LEVEL_CLASS_NAMES = Source.newBuilder("python", """
        (lambda ast: lambda source: [
            node.name for node in ast.parse(source).body if isinstance(node, ast.ClassDef)
        ])(__import__("ast"))
        """, "<pyronaut-test-module-class-names>").buildLiteral();

    private PythonTestModule() {
    }

    static String javaName(Context context, String moduleName, String source) {
        Value names = context.eval(TOP_LEVEL_CLASS_NAMES).execute(source);
        List<String> topLevelClasses = new ArrayList<>();
        for (long i = 0; i < names.getArraySize(); i++) {
            topLevelClasses.add(names.getArrayElement(i).asString());
        }
        return ScriptDef.toJavaClassName(moduleName, topLevelClasses);
    }
}
