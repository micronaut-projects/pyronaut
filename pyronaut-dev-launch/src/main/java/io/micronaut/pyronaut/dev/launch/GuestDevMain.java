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
package io.micronaut.pyronaut.dev.launch;

import io.micronaut.dev.DevRuntime;
import io.micronaut.dev.MicronautDevMain;

import java.nio.file.Path;

/**
 * The launcher a command of a guest language starts in a JVM of its own, with a manifest it wrote:
 * {@code java -cp ... io.micronaut.pyronaut.dev.launch.GuestDevMain --manifest <file> [arguments of the application]}.
 * It is the launcher of {@code micronaut-dev} with the one thing a command needs of it beyond the manifest: a
 * process that ends because its budget of generations is spent says so with the {@link RelaunchMarker}, in
 * development mode and in test mode, so that the command starts it again and takes no other end for that.
 *
 * <p>A language that runs the development runtime inside a process it has already prepared, as Pyronaut does with
 * its Python context, extends {@link MicronautDevMain} itself and marks a relaunch the same way.</p>
 */
public class GuestDevMain extends MicronautDevMain {

    private final Path directory;

    /**
     * @param directory the directory of the manifest
     */
    public GuestDevMain(Path directory) {
        this.directory = directory;
    }

    /**
     * @param args {@code --manifest <file>}, followed by the arguments of the application
     * @throws Exception if the launch fails
     */
    public static void main(String[] args) throws Exception {
        // as the launcher of the development runtime reads its arguments: the last manifest that is named, in
        // either spelling, so that the directory that is marked for a relaunch is the one of the manifest it runs
        Path manifest = null;
        for (int i = 0; i < args.length; i++) {
            if ("--".equals(args[i])) {
                break;
            }
            if (MANIFEST_OPTION.equals(args[i]) && i + 1 < args.length) {
                if (!args[i + 1].isBlank()) {
                    manifest = Path.of(args[i + 1]);
                }
                i++;
            } else if (args[i].startsWith(MANIFEST_OPTION + "=")) {
                String value = args[i].substring(MANIFEST_OPTION.length() + 1);
                if (!value.isBlank()) {
                    manifest = Path.of(value);
                }
            }
        }
        Path directory = manifest == null ? null : manifest.toAbsolutePath().normalize().getParent();
        if (directory == null) {
            System.err.println("Usage: --manifest <file> [arguments of the application]");
            System.exit(2);
            return;
        }
        int status = new GuestDevMain(directory).runForStatus(args);
        if (status == RELAUNCH) {
            // test mode returns the status where development mode calls relaunch: marked either way
            RelaunchMarker.mark(directory, "the development runtime asked to be started again");
        } else {
            RelaunchMarker.clear(directory);
        }
        if (status != RUNNING) {
            System.exit(status);
        }
    }

    @Override
    protected void relaunch(DevRuntime runtime) {
        RelaunchMarker.mark(directory, "generation budget of " + runtime.manifest().maxGenerations() + " spent");
        super.relaunch(runtime);
    }
}
