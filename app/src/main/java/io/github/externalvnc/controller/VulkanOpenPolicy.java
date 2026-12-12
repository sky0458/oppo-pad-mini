package io.github.externalvnc.controller;

import java.util.function.LongUnaryOperator;

/** Bounded cold-path staging downgrade. Only explicitly proven Native rollback
 * may authorize another open. No retries on driver ambiguity, unsupported
 * extensions, surface failure or a previous owner. */
final class VulkanOpenPolicy {
    private static final long MIN_STAGING = 2L * 1024 * 1024;
    private static final long MEMORY_TYPE_REJECTED = -209, BUDGET_REJECTED = -210;

    record Attempt(long result, long capacity) {
        boolean rolledBack() { return result >= -214 && result <= -201; }
    }

    private VulkanOpenPolicy() { }

    static Attempt open(int width, long requested, LongUnaryOperator nativeOpen) {
        long minimum = Math.max(MIN_STAGING, (long) width * Integer.BYTES);
        long capacity = requested;
        while (true) {
            long result = nativeOpen.applyAsLong(capacity);
            long next = capacity / 2;
            if ((result != MEMORY_TYPE_REJECTED && result != BUDGET_REJECTED) || next < minimum)
                return new Attempt(result, capacity);
            capacity = next;
        }
    }
}
