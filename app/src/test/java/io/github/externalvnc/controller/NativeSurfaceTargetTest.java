package io.github.externalvnc.controller;

import io.github.externalvnc.common.FrameDelivery;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class NativeSurfaceTargetTest {
    private static FrameDelivery delivery(AtomicInteger calls, CountDownLatch entered, CountDownLatch resume) {
        return (FrameDelivery) Proxy.newProxyInstance(FrameDelivery.class.getClassLoader(),
                new Class<?>[]{FrameDelivery.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("applyNativeSurface")) throw new AssertionError(method);
                    calls.incrementAndGet();
                    entered.countDown();
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("producer timeout");
                    return 4L;
                });
    }

    @Test public void invalidBindingAndRetiredSurfaceNeverPost() {
        var target = new NativeSurfaceTarget(new Object(), new NativeSurfaceGeometry(0, 0, 1, 1, 0, 0, 1, 1));
        var calls = new AtomicInteger();
        var frame = delivery(calls, new CountDownLatch(0), new CountDownLatch(0));
        assertEquals(-1L, target.post(frame, () -> false));
        target.retire();
        assertEquals(-1L, target.post(frame, () -> true));
        assertEquals(0, calls.get());
    }

    @Test public void retirementDrainsBlockedProducerAndPreventsFuturePosts() throws Exception {
        var target = new NativeSurfaceTarget(new Object(), new NativeSurfaceGeometry(0, 0, 1, 1, 0, 0, 1, 1));
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var retired = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var frame = delivery(calls, entered, resume);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var post = pool.submit(() -> target.post(frame, () -> true));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var close = pool.submit(() -> { target.retire(); retired.countDown(); });
            assertFalse(retired.await(30, TimeUnit.MILLISECONDS));
            resume.countDown();
            assertEquals(4L, post.get(5, TimeUnit.SECONDS).longValue());
            close.get(5, TimeUnit.SECONDS);
            assertEquals(-1L, target.post(frame, () -> true));
            assertEquals(1, calls.get());
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }
}
