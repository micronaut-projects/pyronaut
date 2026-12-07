package io.micronaut.pyronaut.gradle

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * The sources jar of a Micronaut Core module built from source.
 *
 * <p>A Core module that applies the Kotlin plugin has two tasks that write its {@code -sources.jar}: {@code sourcesJar}
 * with the sources at their package paths, and {@code kotlinSourcesJar} with the same sources under {@code main/}.
 * Both are artifacts of its publication, so the jar in the build directory and in Maven Local is the one of
 * whichever task ran last, and the editor stubs find no documentation in the second. A copy taken here puts the
 * sources back at their package paths.
 */
final class IncludedSourcesJar {
    /** The directory {@code kotlinSourcesJar} puts the sources of the main source set in. */
    static final String SOURCE_SET_DIRECTORY = "main/"

    private IncludedSourcesJar() {
    }

    /**
     * Copies a sources jar, with the sources at their package paths.
     *
     * @param source the sources jar a Core build wrote
     * @param target the copy
     */
    static void copy(File source, File target) {
        target.parentFile.mkdirs()
        if (!underSourceSetDirectory(source)) {
            Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return
        }
        File written = new File(target.parentFile, target.name + ".tmp")
        new ZipFile(source).withCloseable { zip ->
            new ZipOutputStream(new FileOutputStream(written)).withCloseable { out ->
                zip.entries().each { ZipEntry entry ->
                    String name = entry.name.startsWith(SOURCE_SET_DIRECTORY) ?
                        entry.name.substring(SOURCE_SET_DIRECTORY.length()) :
                        entry.name
                    if (name.isEmpty()) {
                        return
                    }
                    ZipEntry copied = new ZipEntry(name)
                    copied.time = entry.time
                    out.putNextEntry(copied)
                    if (!entry.directory) {
                        zip.getInputStream(entry).withCloseable { out << it }
                    }
                    out.closeEntry()
                }
            }
        }
        Files.move(written.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /**
     * Rewrites a sources jar in place, with the sources at their package paths.
     *
     * @param jar the sources jar
     */
    static void normalize(File jar) {
        if (underSourceSetDirectory(jar)) {
            copy(jar, jar)
        }
    }

    private static boolean underSourceSetDirectory(File jar) {
        new ZipFile(jar).withCloseable { zip ->
            zip.entries().any { ZipEntry entry -> entry.name.startsWith(SOURCE_SET_DIRECTORY) }
        }
    }
}
