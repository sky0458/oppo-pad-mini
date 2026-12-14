package io.github.externalvnc.common;

/** Fixed primitive schema for a single renderer-proven flight.
 * Host elapsed times unless explicitly tagged. Device timestamps for UVPP
 * measure the submitted graphics command, never physical display latency.
 * The caller owns and reuses the array; consumers must not retain it. */
public final class GpuPresentationTiming {
    private GpuPresentationTiming() { }
    public static final int PLAN = 0, BEGIN = 1, UPLOAD = 2, COMMIT = 3, PRESENT = 4, ACK = 5;
    public static final int STAGE_COUNT = 6;
    public static final int ELAPSED = 6, BUSY_GAP = 7, BUSY_COUNT = 8, CHUNKS = 9, KIND = 10;
    // ABI v7 ACK writes indices 11..19, only for a confirmed changed transaction.
    public static final int NATIVE_FILL = 11, NATIVE_FLUSH = 12, NATIVE_RECORD = 13,
            NATIVE_SUBMIT = 14, NATIVE_FENCE_OBSERVED = 15, NATIVE_CHUNKS = 16, NATIVE_FENCES = 17,
            NATIVE_VALID = 18, NATIVE_FUSED = 19;
    // ABI 18: only when NATIVE_VALID == DIRECT_SCHEMA. Zero draw means
    // timestamps unavailable, not zero GPU execution time.
    public static final int DIRECT_SCHEMA = 2, DIRECT_PUBLISH = 11, DIRECT_DRAW = 12;
    public static final int FUSED_ROUTE = 20;
    // ABI 9 appends five wall-clock recording stages and recording thread CPU.
    public static final int RECORD_RESET = 21, RECORD_BEGIN = 22, RECORD_TRANSFER = 23,
            RECORD_DRAW = 24, RECORD_END = 25, RECORD_CPU = 26;
    // ABI 10 appends accepted transaction cache reuse/build counts.
    public static final int RECORD_CACHE_HITS = 27, RECORD_CACHE_BUILDS = 28;
    // ABI 11 appends actual driver API durations and call counts per transaction.
    public static final int API_TO_TRANSFER = 29, API_COPY = 30, API_TO_SAMPLE = 31,
            API_TO_TRANSFER_CALLS = 32, API_COPY_CALLS = 33, API_TO_SAMPLE_CALLS = 34,
            API_VALID = 35;
    public static final int COMPUTE_CHUNKS = 36, COMPUTE_FIXED_DRAWS = 37;
    // ABI 15: conservative disjoint source damage, merged plan and its
    // bounding rectangle. The first three counts are bytes, not changed pixels.
    public static final int DAMAGE_SOURCE = 38, DAMAGE_PLANNED = 39,
            DAMAGE_BOUNDING = 40, DAMAGE_REGIONS = 41;
    // ABI 16. Worker-owned BUSY counts and host wake gaps, accumulated per flight.
    public static final int PREVIOUS_POLLS = 42, PREVIOUS_GAP = 43,
            STANDALONE_POLLS = 44, STANDALONE_GAP = 45,
            WSI_POLLS = 46, WSI_GAP = 47, LENGTH = 48;
}
