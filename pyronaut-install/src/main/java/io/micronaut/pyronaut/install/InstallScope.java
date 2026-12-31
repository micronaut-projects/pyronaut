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

import java.util.List;

/**
 * Supported dependency installation scopes.
 *
 * @deprecated the scopes moved with the resolver: use {@link io.micronaut.pyronaut.resolve.InstallScope}
 */
@Deprecated(since = "0.2.0", forRemoval = true)
public enum InstallScope {
    BUILD,
    RUNTIME,
    DEVELOPMENT_RUNTIME,
    TEST,
    TEST_RESOURCES_SERVER;

    /**
     * @return the value of the scope on the command line
     */
    public String cliValue() {
        return scope().cliValue();
    }

    /**
     * @return the name of the manifest file of the scope
     */
    public String manifestFile() {
        return scope().manifestFile();
    }

    /**
     * Dependencies supplied by Pyronaut whenever this scope is resolved.
     *
     * @return immutable default Maven coordinates
     */
    public List<String> defaultDependencies() {
        return scope().defaultDependencies();
    }

    /**
     * @return the scope that this one stands for
     */
    public io.micronaut.pyronaut.resolve.InstallScope scope() {
        return io.micronaut.pyronaut.resolve.InstallScope.valueOf(name());
    }
}
