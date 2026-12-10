package io.github.externalvnc.app;

import java.io.ByteArrayOutputStream;

/** Bounded capture: immutable prefix + whole-record rolling tail.
 * Byte budget includes 12-byte tail record headers (size and elapsed ns).
 * Only export allocates another payload buffer; append allocates nothing. */
final class CaptureBuffer {
    private static final int HEADER = 12;
    private final byte[] first, tail;
    private int prefixUsed, prefixCount, head, end, tailUsed, tailCount, payloadBytes;
    private long omitted, firstNs = -1, prefixEndNs = -1, lastNs = -1;
    private boolean prefixClosed;

    CaptureBuffer(int budget) {
        first = new byte[budget / 4];
        tail = new byte[budget - first.length];
    }

    void append(byte[] record, long elapsed) {
        if (record.length == 0) return;
        if (!prefixClosed && record.length <= first.length - prefixUsed) {
            System.arraycopy(record, 0, first, prefixUsed, record.length);
            prefixUsed += record.length;
            prefixCount++;
            if (firstNs < 0) firstNs = elapsed;
            prefixEndNs = lastNs = elapsed;
            return;
        }
        if (record.length > tail.length - HEADER) {
            omitted++;
            return;
        }
        prefixClosed = true;
        int required = record.length + HEADER;
        while (required > tail.length - tailUsed) evict();
        put(record.length, 4);
        put(elapsed, 8);
        int n = Math.min(record.length, tail.length - end);
        System.arraycopy(record, 0, tail, end, n);
        System.arraycopy(record, n, tail, 0, record.length - n);
        end = (end + record.length) % tail.length;
        tailUsed += required;
        payloadBytes += record.length;
        tailCount++;
        lastNs = elapsed;
    }

    private void evict() {
        int n = (int) get(head, 4);
        head = (head + HEADER + n) % tail.length;
        tailUsed -= HEADER + n;
        payloadBytes -= n;
        tailCount--;
        omitted++;
    }

    private void put(long value, int bytes) {
        for (int i = 0; i < bytes; i++) {
            tail[end] = (byte) (value >>> (8 * i));
            end = (end + 1) % tail.length;
        }
    }

    private long get(int pos, int bytes) {
        long result = 0;
        for (int i = 0; i < bytes; i++)
            result |= ((long) tail[(pos + i) % tail.length] & 255) << (8 * i);
        return result;
    }

    int records() { return prefixCount + tailCount; }
    int bytes() { return prefixUsed + payloadBytes; }
    int occupied() { return prefixUsed + tailUsed; }
    long omitted() { return omitted; }
    long firstNs() { return prefixCount == 0 ? tailStartNs() : firstNs; }
    long prefixEndNs() { return prefixEndNs; }
    long tailStartNs() { return tailCount == 0 ? -1 : get((head + 4) % tail.length, 8); }
    long lastNs() { return lastNs; }

    String text() {
        var out = new ByteArrayOutputStream(bytes());
        out.write(first, 0, prefixUsed);
        int pos = head;
        for (int i = 0; i < tailCount; i++) {
            int size = (int) get(pos, 4);
            pos = (pos + HEADER) % tail.length;
            int n = Math.min(size, tail.length - pos);
            out.write(tail, pos, n);
            out.write(tail, 0, size - n);
            pos = (pos + size) % tail.length;
        }
        return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }
}
