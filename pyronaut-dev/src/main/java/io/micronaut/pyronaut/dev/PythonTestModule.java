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

import io.micronaut.context.python.PythonContextRuntime;
import io.micronaut.python.processing.model.ScriptDef;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class PythonTestModule {
    private static final Pattern PYTHON_TYPE_PATTERN = Pattern.compile("(?m)^\\h*+class\\h++([A-Za-z_][\\w]*)\\h*+[:(]");
    private static final Pattern PYTHON_JUNIT_MODULE_CALL = Pattern.compile("(?m)^\\h*+@?MicronautTest\\h*+(?:\\(|$)");
    private static final Source MODULE_METADATA = Source.newBuilder("python", """
        (lambda ast: lambda source: (lambda tree: (
            any(
                isinstance(node, ast.ImportFrom)
                and node.level == 0
                and node.module == "micronaut.test.extensions.junit5.annotation"
                and any(alias.name == "MicronautTest" for alias in node.names)
                for node in ast.walk(tree)
            ),
            [node.name for node in tree.body if isinstance(node, ast.ClassDef)]
        ))(ast.parse(source)))(__import__("ast"))
        """, "<pyronaut-test-module-metadata>").buildLiteral();

    private PythonTestModule() {
    }

    static void addClassNames(Set<String> classNames, String fileName, String packageName, String source) {
        String packagePrefix = packageName + ".";
        if (PYTHON_JUNIT_MODULE_CALL.matcher(source).find()) {
            Value metadata = PythonContextRuntime.getContext().eval(MODULE_METADATA).execute(source);
            if (metadata.getArrayElement(0).asBoolean()) {
                String moduleName = fileName.substring(0, fileName.length() - ".py".length());
                classNames.add(packagePrefix + javaName(moduleName, metadata.getArrayElement(1)));
            }
        }
        if (source.contains("@Test")) {
            Matcher typeMatcher = PYTHON_TYPE_PATTERN.matcher(source);
            while (typeMatcher.find()) {
                classNames.add(packagePrefix + typeMatcher.group(1));
            }
        }
    }

    private static String javaName(String moduleName, Value names) {
        List<String> topLevelClasses = new ArrayList<>();
        for (long i = 0; i < names.getArraySize(); i++) {
            topLevelClasses.add(names.getArrayElement(i).asString());
        }
        return ScriptDef.toJavaClassName(moduleName, topLevelClasses);
    }
}
