package com.seibel.distanthorizons.core;

import com.seibel.distanthorizons.core.util.ratelimiting.SupplierBasedRateLimiter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class SupplierBasedRateLimiterTest {
    @Test public void firstUseReadsTheSessionRateAndLimitsImmediateRetries() {
        AtomicInteger rate = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        SupplierBasedRateLimiter<Integer> limiter = new SupplierBasedRateLimiter<>(rate::get, rejected::set);
        // The request queue creates the limiter before it assigns the session.
        rate.set(1);
        assertTrue(limiter.tryAcquire(1));
        assertFalse(limiter.tryAcquire(2));
        assertEquals(2, rejected.get());
        assertEquals(0, limiter.acquireOrDrain(10000));
    }

    @Test public void drainIsBoundedByTheAvailableBurst() {
        SupplierBasedRateLimiter<Void> limiter = new SupplierBasedRateLimiter<>(() -> 20);
        int acquired = limiter.acquireOrDrain(10000);
        assertTrue("drained " + acquired, acquired > 0 && acquired <= 21);
    }

    @Test public void concurrentRejectionsReleaseWorkersAndResumeWithoutABurst() throws Exception {
        SupplierBasedRateLimiter<Void> limiter = new SupplierBasedRateLimiter<>(() -> 1);
        assertTrue(limiter.tryAcquire());
        ExecutorService workers = Executors.newFixedThreadPool(8);
        Future<?>[] responses = new Future<?>[8];
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int i = 0; i < responses.length; i++) {
                responses[i] = workers.submit(() -> {
                    ready.countDown();
                    start.await();
                    limiter.acquireAll();
                    return null;
                });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            workers.shutdown();
            assertTrue("rate-limit handlers occupied workers", workers.awaitTermination(5, TimeUnit.SECONDS));
            for (Future<?> response : responses) response.get();
            assertFalse(limiter.tryAcquire());
            assertEquals(0, limiter.acquireOrDrain(10));
            Thread.sleep(1050);
            assertTrue(limiter.tryAcquire());
            assertFalse(limiter.tryAcquire());
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }
}
