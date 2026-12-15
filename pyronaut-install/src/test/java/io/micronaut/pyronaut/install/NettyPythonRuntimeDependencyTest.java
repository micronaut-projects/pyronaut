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
package io.micronaut.pyronaut.install;

import io.micronaut.pyronaut.config.model.PyprojectModel;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

class NettyPythonRuntimeDependencyTest {

    @Test
    void includesNettyAsyncioInTheDefaultProjectRuntime() {
        // https://github.com/micronaut-projects/pyronaut/issues/508
        String pythonContext = "io.micronaut:micronaut-context-python";
        String nettyAsyncio = "io.micronaut:micronaut-context-python-netty";
        String coreVersion = "5.2.23";
        PyprojectModel model = new PyprojectModel(null, null, new PyprojectModel.Pyronaut(
            null, null, List.of(),
            new PyprojectModel.Dependencies(List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), Map.of()),
            null, null, null, null, null, null, null, null, null, null, false));

        List<String> runtime = new MavenClasspathResolver().coordinatesForScope(
            model, InstallScope.RUNTIME, Map.of(pythonContext, coreVersion, nettyAsyncio, coreVersion));

        assertTrue(runtime.contains(pythonContext + ":" + coreVersion), runtime::toString);
        assertTrue(runtime.contains(nettyAsyncio + ":" + coreVersion),
            () -> "Project runtime is missing the Netty asyncio dependency: " + runtime);
    }
}
