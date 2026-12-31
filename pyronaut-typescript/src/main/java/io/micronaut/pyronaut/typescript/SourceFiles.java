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
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * The files of sources that are looked at while they are edited: an editor may write, rename and remove a file between
 * two looks at it.
 */
final class SourceFiles {

    private SourceFiles() {
    }

    /**
     * @param root a file, or a directory of sources
     * @return the regular files there are, in the order of their paths, each with when it was written and its size;
     *     what is removed as it is looked at is not among them, and is a change to the next look
     * @throws IOException if a directory cannot be read
     */
    static List<String> state(Path root) throws IOException {
        List<String> files = new ArrayList<>();
        visit(root, (file, attributes) -> files.add(file + " " + attributes.lastModifiedTime().toMillis() + " " + attributes.size()));
        Collections.sort(files);
        return files;
    }

    /**
     * @param root a file, or a directory of sources
     * @return the regular files there are, in the order of their paths: one of them may be gone by the time it is read
     * @throws IOException if a directory cannot be read
     */
    static List<Path> list(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        visit(root, (file, attributes) -> files.add(file));
        Collections.sort(files);
        return files;
    }

    private static void visit(Path root, BiConsumer<Path, BasicFileAttributes> visitor) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                BasicFileAttributes leadsTo = attrs.isSymbolicLink() ? target(file) : attrs;
                if (leadsTo != null && leadsTo.isRegularFile()) {
                    visitor.accept(file, leadsTo);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                return whereGone(failure);
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                return failure == null ? FileVisitResult.CONTINUE : whereGone(failure);
            }
        });
    }

    /**
     * @param link a symbolic link
     * @return what it leads to, or null where that cannot be told, as of a link that leads nowhere or to itself: it is
     *     no file of the sources
     */
    private static BasicFileAttributes target(Path link) {
        try {
            return Files.readAttributes(link, BasicFileAttributes.class);
        } catch (IOException _) {
            return null;
        }
    }

    /**
     * @param failure why a file or a directory could not be read
     * @return that the visit goes on, where it was removed since it was listed
     * @throws IOException the failure, where it is another
     */
    static FileVisitResult whereGone(IOException failure) throws IOException {
        if (failure instanceof NoSuchFileException) {
            return FileVisitResult.CONTINUE;
        }
        throw failure;
    }
}
