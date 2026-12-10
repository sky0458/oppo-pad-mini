package io.github.externalvnc.service;

import java.util.ArrayDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class NativeStatusMailboxTest {
    @Test public void blockedUiHasOneWakeAndOnlyLatestStatus() {
        var queue = new ArrayDeque<Runnable>();
        var mailbox = new NativeStatusMailbox<Runnable>(queue::addLast, (previous, next) -> next, Runnable::run);
        var seen = new AtomicInteger();
        for (int i = 1; i <= 100; i++) {
            int value = i;
            mailbox.publish(() -> seen.set(value));
        }
        assertEquals(1, queue.size());
        queue.removeFirst().run();
        assertEquals(100, seen.get());
        assertTrue(queue.isEmpty());
        mailbox.publish(() -> {
            seen.set(101);
            mailbox.publish(() -> seen.set(102));
        });
        queue.removeFirst().run();
        assertEquals(1, queue.size());
        queue.removeFirst().run();
        assertEquals(102, seen.get());
    }

    @Test public void rejectedUiDoesNotPreventLaterNotification() {
        var rejected = new AtomicInteger(1);
        var queue = new ArrayDeque<Runnable>();
        var mailbox = new NativeStatusMailbox<Runnable>(work -> {
            if (rejected.getAndDecrement() > 0) throw new RejectedExecutionException();
            queue.add(work);
        }, (previous, next) -> next, Runnable::run);
        var seen = new AtomicInteger();
        mailbox.publish(() -> seen.set(1));
        assertTrue(queue.isEmpty());
        mailbox.publish(() -> seen.set(2));
        queue.removeFirst().run();
        assertEquals(2, seen.get());
    }
}
