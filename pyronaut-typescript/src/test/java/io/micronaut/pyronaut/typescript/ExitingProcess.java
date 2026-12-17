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
package io.micronaut.pyronaut.typescript;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.concurrent.TimeUnit;

/**
 * A process that has ended by the time it is first waited for, and does something as it ends: what a child that
 * ends between two looks of development mode is to it.
 */
final class ExitingProcess extends Process {

    private final Edit asItEnds;
    private boolean ended;

    ExitingProcess(Edit asItEnds) {
        this.asItEnds = asItEnds;
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) {
        if (!ended) {
            ended = true;
            try {
                asItEnds.run();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return true;
    }

    @Override
    public int waitFor() {
        waitFor(0, TimeUnit.MILLISECONDS);
        return 0;
    }

    @Override
    public int exitValue() {
        return 0;
    }

    @Override
    public void destroy() {
        ended = true;
    }

    @Override
    public OutputStream getOutputStream() {
        return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream getInputStream() {
        return InputStream.nullInputStream();
    }

    @Override
    public InputStream getErrorStream() {
        return InputStream.nullInputStream();
    }

    /**
     * What the process does as it ends.
     */
    interface Edit {
        void run() throws IOException;
    }
}
