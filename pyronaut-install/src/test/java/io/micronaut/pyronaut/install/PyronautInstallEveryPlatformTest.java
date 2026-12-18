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

import io.micronaut.pyronaut.resolve.MavenClasspathResolver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The resolutions that only record the lock for every platform fail the install as the scopes do: the first failure
 * is thrown, with the others suppressed on it.
 */
class PyronautInstallEveryPlatformTest {

    @Test
    void aResolutionThatSucceedsLeavesTheFirstFailure() {
        Future<MavenClasspathResolver.ResolvedScopeDetails> resolved =
            CompletableFuture.completedFuture(new MavenClasspathResolver.ResolvedScopeDetails(List.of(), null, List.of()));
        assertNull(PyronautInstallMain.awaitEveryPlatform(List.of(resolved), null));
        IllegalStateException first = new IllegalStateException("first");
        assertSame(first, PyronautInstallMain.awaitEveryPlatform(List.of(resolved), first));
    }

    @Test
    void aFailedResolutionIsAddedToTheFirstFailure() {
        IllegalStateException elsewhere = new IllegalStateException("elsewhere");
        IllegalStateException first = new IllegalStateException("first");
        RuntimeException failure = PyronautInstallMain.awaitEveryPlatform(List.of(failed(elsewhere)), first);
        assertSame(first, failure);
        assertArrayEquals(new Throwable[] {elsewhere}, failure.getSuppressed());
        // a failure that is no runtime exception is wrapped, and is the first where there is none
        Exception checked = new Exception("checked");
        RuntimeException wrapped = PyronautInstallMain.awaitEveryPlatform(List.of(failed(checked)), null);
        assertEquals("Dependency resolution failed", wrapped.getMessage());
        assertSame(checked, wrapped.getCause());
    }

    @Test
    void anInterruptedWaitEndsTheInstall() {
        Future<MavenClasspathResolver.ResolvedScopeDetails> pending = new CompletableFuture<>();
        Thread.currentThread().interrupt();
        try {
            IllegalStateException interrupted = assertThrows(IllegalStateException.class,
                () -> PyronautInstallMain.awaitEveryPlatform(List.of(pending), null));
            assertEquals("Dependency resolution was interrupted", interrupted.getMessage());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static Future<MavenClasspathResolver.ResolvedScopeDetails> failed(Throwable failure) {
        CompletableFuture<MavenClasspathResolver.ResolvedScopeDetails> future = new CompletableFuture<>();
        future.completeExceptionally(failure);
        return future;
    }
}
