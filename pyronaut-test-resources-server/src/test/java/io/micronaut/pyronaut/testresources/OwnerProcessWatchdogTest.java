package io.micronaut.pyronaut.testresources;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OwnerProcessWatchdogTest {

    @TempDir
    Path tempDir;

    @Test
    void stopsTheServerOnceItsOwnerExits() throws Exception {
        Process owner = javaChild(30_000);
        try {
            CountDownLatch stopped = new CountDownLatch(1);
            new OwnerProcessWatchdog(owner.pid(), stopped::countDown);

            assertEquals(1, stopped.getCount(), "the owner is still running");
            owner.destroyForcibly();
            assertTrue(stopped.await(10, TimeUnit.SECONDS), "the server stops when its owner is killed");
        } finally {
            owner.destroyForcibly();
        }
    }

    @Test
    void stopsTheServerWhenItsOwnerIsAlreadyGone() throws Exception {
        Process owner = javaChild(0);
        assertTrue(owner.waitFor(60, TimeUnit.SECONDS));
        CountDownLatch stopped = new CountDownLatch(1);
        new OwnerProcessWatchdog(owner.pid(), stopped::countDown);

        assertTrue(stopped.await(10, TimeUnit.SECONDS));
    }

    /**
     * A child JVM that sleeps for the given time, so the tests need no platform utilities.
     */
    private Process javaChild(long sleepMillis) throws IOException {
        Path source = tempDir.resolve("Owner.java");
        Files.writeString(source, """
            public class Owner {
                public static void main(String[] args) throws Exception {
                    Thread.sleep(Long.parseLong(args[0]));
                }
            }
            """);
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return new ProcessBuilder(java.toString(), source.toString(), Long.toString(sleepMillis))
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    }
}
