package io.micronaut.pyronaut.testresources;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OwnerProcessWatchdogTest {

    @Test
    void stopsTheServerOnceItsOwnerExits() throws Exception {
        Process owner = new ProcessBuilder("sleep", "30").start();
        CountDownLatch stopped = new CountDownLatch(1);
        new OwnerProcessWatchdog(owner.pid(), stopped::countDown);

        assertEquals(1, stopped.getCount(), "the owner is still running");
        owner.destroyForcibly();
        assertTrue(stopped.await(10, TimeUnit.SECONDS), "the server stops when its owner is killed");
    }

    @Test
    void stopsTheServerWhenItsOwnerIsAlreadyGone() throws Exception {
        Process owner = new ProcessBuilder("true").start();
        owner.waitFor();
        CountDownLatch stopped = new CountDownLatch(1);
        new OwnerProcessWatchdog(owner.pid(), stopped::countDown);

        assertTrue(stopped.await(10, TimeUnit.SECONDS));
    }
}
