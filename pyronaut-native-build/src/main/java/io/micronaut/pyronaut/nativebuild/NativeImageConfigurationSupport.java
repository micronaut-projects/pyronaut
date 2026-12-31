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
package io.micronaut.pyronaut.nativebuild;

import io.micronaut.pyronaut.nativemetadata.ReachabilityMetadata;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

final class NativeImageConfigurationSupport {
    private static final Set<String> MICRONAUT_NATIVE_IMAGE_MODULES = Set.of(
        "io.micronaut:micronaut-core",
        "io.micronaut:micronaut-inject"
    );

    private NativeImageConfigurationSupport() {
    }

    static void addBundledConfigurationExclusions(List<String> command,
                                                  List<Path> runtimeClasspath,
                                                  Set<String> overridingArtifacts,
                                                  Function<Path, String> gavResolver,
                                                  boolean verbose) {
        // only the jar whose own version selected overriding metadata, group:artifact:version, loses its configuration
        List<String> exclusions = ReachabilityMetadata.exclusions(overridingArtifacts, runtimeClasspath, entry -> {
            String gav = gavResolver.apply(entry);
            if (gav == null) {
                return null;
            }
            String module = gav.substring(0, gav.lastIndexOf(':'));
            // Keep Micronaut's feature registration and build-time initialization options.
            return MICRONAUT_NATIVE_IMAGE_MODULES.contains(module) ? null : gav;
        });
        command.addAll(exclusions);
        if (verbose) {
            System.err.println("Bundled native-image configurations excluded: " + exclusions.size() / 3 + ", overriding metadata artifacts: " + overridingArtifacts);
        }
    }
}
