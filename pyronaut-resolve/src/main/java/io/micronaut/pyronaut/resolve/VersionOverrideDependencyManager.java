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
package io.micronaut.pyronaut.resolve;

import org.eclipse.aether.collection.DependencyCollectionContext;
import org.eclipse.aether.collection.DependencyManagement;
import org.eclipse.aether.collection.DependencyManager;
import org.eclipse.aether.graph.Dependency;

import java.util.Map;

/**
 * A dependency manager that pins the versions of the configured modules over what the delegate manages, at every
 * level of the dependency graph.
 *
 * @param delegate the dependency manager whose management the overrides apply on top of
 * @param overrides the version to use for each {@code group:artifact} module
 */
record VersionOverrideDependencyManager(DependencyManager delegate,
                                       Map<String, String> overrides) implements DependencyManager {
    @Override
    public DependencyManagement manageDependency(Dependency dependency) {
        DependencyManagement management = delegate.manageDependency(dependency);
        String module = dependency.getArtifact().getGroupId() + ":" + dependency.getArtifact().getArtifactId();
        String version = overrides.get(module);
        if (version == null) {
            return management;
        }
        if (management == null) {
            management = new DependencyManagement();
        }
        return management.setVersion(version);
    }

    @Override
    public DependencyManager deriveChildManager(DependencyCollectionContext context) {
        DependencyManager child = delegate.deriveChildManager(context);
        return child == null ? null : new VersionOverrideDependencyManager(child, overrides);
    }
}
