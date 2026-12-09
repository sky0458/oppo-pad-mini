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
                    if (method.getName().equals("openNativeWindow")) return null;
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

    @Test public void bindingInvalidatedWhileOpeningWindowClosesWithoutPosting() {
        var target = new NativeSurfaceTarget(new Object(), new NativeSurfaceGeometry(0, 0, 1, 1, 0, 0, 1, 1));
        var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
        var opens = new AtomicInteger();
        var closes = new AtomicInteger();
        var frame = (FrameDelivery) Proxy.newProxyInstance(FrameDelivery.class.getClassLoader(),
                new Class<?>[]{FrameDelivery.class}, (proxy, method, args) -> {
                    if (method.getName().equals("openNativeWindow")) {
                        opens.incrementAndGet();
                        valid.set(false);
                        return (FrameDelivery.SurfaceWindow) closes::incrementAndGet;
                    }
                    throw new AssertionError("invalid binding must not reach " + method.getName());
                });
        assertEquals(-1L, target.post(frame, valid::get));
        assertEquals(1, opens.get());
        assertEquals(1, closes.get());
        target.retire();
        assertEquals(-1L, target.post(frame, () -> true));
        assertEquals(1, closes.get());
    }

    @Test public void cachedWindowIsOpenedOnceAndClosedExactlyOnce() {
        var target = new NativeSurfaceTarget(new Object(), new NativeSurfaceGeometry(0, 0, 1, 1, 0, 0, 1, 1));
        var opens = new AtomicInteger();
        var posts = new AtomicInteger();
        var closes = new AtomicInteger();
        FrameDelivery.SurfaceWindow window = closes::incrementAndGet;
        var frame = (FrameDelivery) Proxy.newProxyInstance(FrameDelivery.class.getClassLoader(),
                new Class<?>[]{FrameDelivery.class}, (proxy, method, args) -> {
                    if (method.getName().equals("openNativeWindow")) {
                        opens.incrementAndGet();
                        return window;
                    }
                    if (method.getName().equals("applyNativeWindow")) {
                        assertSame(window, args[0]);
                        posts.incrementAndGet();
                        return 4L;
                    }
                    throw new AssertionError(method);
                });
        assertEquals(4L, target.post(frame, () -> true));
        assertEquals(4L, target.post(frame, () -> true));
        target.retire();
        target.retire();
        assertEquals(-1L, target.post(frame, () -> true));
        assertEquals(1, opens.get());
        assertEquals(2, posts.get());
        assertEquals(1, closes.get());
    }

    @Test public void failedAndThrowingPostCloseCachedWindowBeforeNextAttempt() {
        var target = new NativeSurfaceTarget(new Object(), new NativeSurfaceGeometry(0, 0, 1, 1, 0, 0, 1, 1));
        var opens = new AtomicInteger();
        var closes = new AtomicInteger();
        var posts = new AtomicInteger();
        var frame = (FrameDelivery) Proxy.newProxyInstance(FrameDelivery.class.getClassLoader(),
                new Class<?>[]{FrameDelivery.class}, (proxy, method, args) -> {
                    if (method.getName().equals("openNativeWindow")) {
                        opens.incrementAndGet();
                        return (FrameDelivery.SurfaceWindow) closes::incrementAndGet;
                    }
                    if (method.getName().equals("applyNativeWindow")) {
                        return switch (posts.incrementAndGet()) {
                            case 1 -> -1L;
                            case 2 -> throw new IllegalStateException("post failure");
                            default -> 4L;
                        };
                    }
                    throw new AssertionError(method);
                });
        assertEquals(-2L, target.post(frame, () -> true));
        assertEquals(1, closes.get());
        assertThrows(IllegalStateException.class, () -> target.post(frame, () -> true));
        assertEquals(2, closes.get());
        assertEquals(4L, target.post(frame, () -> true));
        assertEquals(4L, target.post(frame, () -> true));
        assertEquals(3, opens.get());
        target.retire();
        assertEquals(3, closes.get());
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
