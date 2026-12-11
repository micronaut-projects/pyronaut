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
package io.micronaut.pyronaut.testresources;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Property;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Internal;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * Stops the test resources server when the Pyronaut command that owns it exits.
 *
 * <p>{@code pyronaut dev} and {@code pyronaut test} stop the server they start when they end normally, on Ctrl-C,
 * SIGTERM or SIGHUP. When the command is killed or crashes, nothing stopped the server, and it kept its containers
 * running (#515). The owning command passes its process id with {@code --owner-pid}, and the server exits, closing
 * its containers, once that process is gone.</p>
 */
@Internal
@Context
@Requires(property = OwnerProcessWatchdog.OWNER_PID_PROPERTY)
public final class OwnerProcessWatchdog {
    /**
     * System property naming the process id of the command that owns the server.
     */
    public static final String OWNER_PID_PROPERTY = "pyronaut.test-resources.owner-pid";

    /**
     * Watches the owner and exits the server when it is gone.
     *
     * @param ownerPid the process id of the owning command
     */
    @Inject
    public OwnerProcessWatchdog(@Property(name = OWNER_PID_PROPERTY) long ownerPid) {
        this(ownerPid, () -> {
            System.err.println("The Pyronaut command that started this test resources server (process " + ownerPid
                + ") has exited; stopping the server.");
            System.exit(0);
        });
    }

    OwnerProcessWatchdog(long ownerPid, Runnable onOwnerExit) {
        Optional<ProcessHandle> owner = ProcessHandle.of(ownerPid);
        if (owner.isPresent()) {
            // runs on a pool thread: the owner may already be gone while the server is still starting
            owner.get().onExit().thenRunAsync(onOwnerExit);
        } else {
            new Thread(onOwnerExit, "pyronaut-test-resources-owner-watchdog").start();
        }
    }
}
