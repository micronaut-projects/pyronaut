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

import org.eclipse.aether.transfer.TransferEvent;
import org.eclipse.aether.transfer.TransferListener;

/**
 * Reports the artifact transfers of a Maven resolution to a {@link DependencyProgressListener}.
 */
final class ProgressTransferListener implements TransferListener {
    private final DependencyProgressListener listener;

    ProgressTransferListener(DependencyProgressListener listener) {
        this.listener = listener;
    }

    @Override
    public void transferInitiated(TransferEvent event) {
        // a transfer is reported once it starts, with its size
    }

    @Override
    public void transferStarted(TransferEvent event) {
        if (event.getResource() != null) {
            listener.artifactStarted(event.getResource().getResourceName());
            listener.artifactProgressed(event.getResource().getResourceName(),
                event.getTransferredBytes(), event.getResource().getContentLength());
        }
    }

    @Override
    public void transferProgressed(TransferEvent event) {
        if (event.getResource() != null) {
            listener.artifactProgressed(event.getResource().getResourceName(),
                event.getTransferredBytes(), event.getResource().getContentLength());
        }
    }

    @Override
    public void transferCorrupted(TransferEvent event) {
        // a corrupted transfer is retried or fails the resolution, which reports it
    }

    @Override
    public void transferSucceeded(TransferEvent event) {
        if (event.getResource() != null) {
            listener.artifactTransferFinished(event.getResource().getResourceName());
        }
    }

    @Override
    public void transferFailed(TransferEvent event) {
        // Transfer failures may belong to optional source artifacts. The enclosing
        // dependency resolution result is the authoritative scope failure signal.
    }
}
