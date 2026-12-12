package io.github.externalvnc.common;

/** Fixed primitive schema for a single renderer-proven flight.
 * Host monotonic elapsed times, including JNI/driver call overhead; not GPU
 * execution timestamps, actual display latency, or thread CPU time.
 * The caller owns and reuses the array; consumers must not retain it. */
public final class GpuPresentationTiming {
    private GpuPresentationTiming() { }
    public static final int PLAN = 0, BEGIN = 1, UPLOAD = 2, COMMIT = 3, PRESENT = 4, ACK = 5;
    public static final int STAGE_COUNT = 6;
    public static final int ELAPSED = 6, BUSY_GAP = 7, BUSY_COUNT = 8, CHUNKS = 9, KIND = 10, LENGTH = 11;
}
