package io.micronaut.pyronaut.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

import static org.junit.jupiter.api.Assertions.assertEquals

class IncludedSourcesJarTest {
    @TempDir
    File directory

    @Test
    void putsTheSourcesOfAKotlinSourcesJarAtTheirPackagePaths() {
        File jar = jar("kotlin-sources.jar", [
            "META-INF/MANIFEST.MF"                      : "Manifest-Version: 1.0\n",
            "main/"                                     : null,
            "main/io/micronaut/http/annotation/"        : null,
            "main/io/micronaut/http/annotation/Get.java": "/** Get. */",
            "main/io/micronaut/http/Binder.kt"          : "class Binder"
        ])
        File copy = new File(directory, "repository/micronaut-http-sources.jar")

        IncludedSourcesJar.copy(jar, copy)

        assertEquals([
            "META-INF/MANIFEST.MF"                 : "Manifest-Version: 1.0\n",
            "io/micronaut/http/annotation/"        : null,
            "io/micronaut/http/annotation/Get.java": "/** Get. */",
            "io/micronaut/http/Binder.kt"          : "class Binder"
        ], entries(copy))
    }

    @Test
    void copiesASourcesJarWithTheSourcesAtTheirPackagePathsAsItIs() {
        File jar = jar("sources.jar", ["io/micronaut/http/annotation/Get.java": "/** Get. */"])
        File copy = new File(directory, "copy.jar")

        IncludedSourcesJar.copy(jar, copy)

        assertEquals(jar.bytes.toList(), copy.bytes.toList())
    }

    @Test
    void rewritesAKotlinSourcesJarInPlace() {
        File jar = jar("in-place.jar", ["main/io/micronaut/http/annotation/Get.java": "/** Get. */"])

        IncludedSourcesJar.normalize(jar)

        assertEquals(["io/micronaut/http/annotation/Get.java": "/** Get. */"], entries(jar))
    }

    private File jar(String name, Map<String, String> entries) {
        File jar = new File(directory, name)
        new ZipOutputStream(new FileOutputStream(jar)).withCloseable { out ->
            entries.each { entryName, content ->
                out.putNextEntry(new ZipEntry(entryName))
                if (content != null) {
                    out.write(content.getBytes("UTF-8"))
                }
                out.closeEntry()
            }
        }
        jar
    }

    private static Map<String, String> entries(File jar) {
        new ZipFile(jar).withCloseable { zip ->
            zip.entries().collectEntries { ZipEntry entry ->
                [(entry.name): entry.directory ? null : zip.getInputStream(entry).getText("UTF-8")]
            }
        }
    }
}
