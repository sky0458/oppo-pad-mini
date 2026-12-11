package io.github.externalvnc.repo.manager.rfb;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Objects;

/** Optional transport-scoped SPSC read-ahead. The sole producer reads the
 * existing, already-bound socket. No packet is skipped or reordered. */
final class BoundedReceiveInput extends InputStream {
    static final int CAPACITY = 64 * 1024;
    private final InputStream input;
    private final byte[] ring = new byte[CAPACITY];
    private final byte[] single = new byte[1];
    private int head, tail, used, highWater;
    private long fullWaits;
    private boolean stopped, eof;
    private IOException failure;
    private Thread producer;
    private volatile long waitingSince;

    BoundedReceiveInput(InputStream input) { this.input = Objects.requireNonNull(input); }

    synchronized void start() {
        if (producer != null || stopped) throw new IllegalStateException("Receive already started");
        producer = new Thread(this::produce, "rfb-receive");
        producer.setDaemon(true);
        producer.start();
    }

    private void produce() {
        try {
            while (produceOnce()) { /* bounded by socket and ring backpressure */ }
        } catch (IOException error) {
            synchronized (this) { failure = error; notifyAll(); }
        } finally {
            synchronized (this) { eof = true; notifyAll(); }
        }
    }

    private boolean produceOnce() throws IOException {
        int offset, size;
        synchronized (this) {
            try {
                while (used == CAPACITY && !stopped) {
                    fullWaits++;
                    wait();
                }
            } catch (InterruptedException e) { throw interruptedReceive(e); }
            if (stopped) return false;
            offset = tail;
            size = Math.min(CAPACITY - used, CAPACITY - tail);
        }
        // Only producer writes free space. Reader cannot advance into this
        // region until the actual byte count is published under the monitor.
        int n = input.read(ring, offset, size);
        synchronized (this) {
            if (stopped || n < 0) return false;
            if (n == 0) throw new IOException("Blocking receive made no progress");
            tail = (tail + n) % CAPACITY;
            used += n;
            highWater = Math.max(highWater, used);
            notifyAll();
            return true;
        }
    }

    @Override public synchronized int read() throws IOException {
        return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
    }

    @Override public synchronized int read(byte[] dst, int offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset > dst.length - length)
            throw new IndexOutOfBoundsException("Invalid receive range");
        if (length == 0) return 0;
        if (producer == null) return input.read(dst, offset, length);
        awaitReadable();
        if (used == 0) return -1;
        return copyOut(dst, offset, length);
    }

    private void awaitReadable() throws IOException {
        if (awaitingData()) waitForData();
        if (stopped) throw new IOException("Receive stopped");
        if (used == 0 && failure != null) throw failure;
    }

    private boolean awaitingData() {
        return used == 0 && !stopped && !eof && failure == null;
    }

    private void waitForData() throws IOException {
        beginConsumerWait();
        try {
            while (awaitingData()) wait();
        } catch (InterruptedException e) {
            throw interruptedReceive(e);
        } finally { endConsumerWait(); }
    }

    // The watchdog observes the interval without acquiring the ring monitor.
    // Ready data and terminal states never publish a synthetic wait interval.
    private void beginConsumerWait() { waitingSince = System.nanoTime(); }
    private void endConsumerWait() { waitingSince = 0; }

    private int copyOut(byte[] dst, int offset, int length) {
        int n = Math.min(length, used);
        int first = Math.min(n, CAPACITY - head);
        System.arraycopy(ring, head, dst, offset, first);
        if (first < n) System.arraycopy(ring, 0, dst, offset + first, n - first);
        head = (head + n) % CAPACITY;
        used -= n;
        notifyAll();
        return n;
    }

    @Override public synchronized int available() throws IOException {
        return producer == null ? input.available() : used;
    }

    long waitingSince() { return waitingSince; }

    synchronized String summary() {
        return " prefetchBytes=" + used + " prefetchHighWater=" + highWater + " prefetchFullWaits=" + fullWaits;
    }

    /** Socket close by TcpDialer cancels a blocked producer read. This wakes
     * a producer waiting on full capacity and a consumer waiting on empty. */
    @Override public synchronized void close() {
        stopped = true;
        notifyAll();
    }

    boolean awaitStopped() {
        Thread thread;
        synchronized (this) { thread = producer; }
        if (thread == null) return true;
        try { thread.join(1000); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return !thread.isAlive();
    }

    private static InterruptedIOException interruptedReceive(InterruptedException cause) {
        Thread.currentThread().interrupt();
        var error = new InterruptedIOException("Receive interrupted");
        error.initCause(cause);
        return error;
    }
}
