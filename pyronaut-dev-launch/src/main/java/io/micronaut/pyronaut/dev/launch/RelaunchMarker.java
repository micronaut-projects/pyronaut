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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The file a launcher writes before its process ends with the status that asks for it to be started again, beside
 * the manifest it was started with. The command that started the process starts another only when it finds the
 * file, so that an application that ends with the same status of its own accord is not started again.
 */
public final class RelaunchMarker {

    /**
     * The name of the file, in the directory of the manifest.
     */
    public static final String FILE_NAME = "relaunch";

    /**
     * The status the development runtime ends its process with when it asks to be started again:
     * {@code MicronautDevMain.RELAUNCH}.
     */
    public static final int STATUS = 3;

    private RelaunchMarker() {
    }

    /**
     * @param directory the directory of the manifest
     * @return the marker of that directory
     */
    public static Path in(Path directory) {
        return directory.resolve(FILE_NAME);
    }

    /**
     * Removes the marker a process that is about to start may have been left.
     *
     * @param directory the directory of the manifest
     * @throws IOException if it cannot be removed
     */
    public static void clear(Path directory) throws IOException {
        Files.deleteIfExists(in(directory));
    }

    /**
     * Marks the end of the process as one that asks to be started again.
     *
     * @param directory the directory of the manifest
     * @param reason    why, for whoever reads the file
     * @return whether the marker was written; where it was not, the command takes the end for any other
     */
    public static boolean mark(Path directory, String reason) {
        Path marker = in(directory);
        try {
            Files.createDirectories(directory);
            Files.writeString(marker, reason + "\n", StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) {
            System.err.println("Cannot mark the relaunch in " + marker + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Says whether a process that ended asked to be started again, and takes the marker away.
     *
     * @param directory the directory of the manifest
     * @param status    the status the process ended with
     * @return whether to start it again
     */
    public static boolean taken(Path directory, int status) {
        Path marker = in(directory);
        if (status != STATUS || !Files.isRegularFile(marker)) {
            return false;
        }
        try {
            Files.deleteIfExists(marker);
        } catch (IOException _) {
            // started again all the same: the next start clears it
        }
        return true;
    }
}
