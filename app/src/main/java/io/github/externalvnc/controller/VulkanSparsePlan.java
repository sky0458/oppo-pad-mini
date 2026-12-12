package io.github.externalvnc.controller;

/** V2 metadata only; the Native worker retains region descriptors and coverage proof. */
final class VulkanSparsePlan {
    static final int LENGTH = 5, BYTES = 2;
    private static final int MAX_REGIONS = 32;
    private static final long MAX_PIXELS = 16_777_216L;

    private VulkanSparsePlan() { }

    static boolean valid(int kind, long[] p, int width, int height) {
        long pixels = (long) width * height;
        if (width <= 0 || height <= 0 || pixels > MAX_PIXELS || !validMetadata(p, pixels * 4)) return false;
        return switch (kind) {
            case 0 -> p[0] > 0 && p[2] == 0 && p[3] == 0 && p[4] == 0;
            case 1 -> p[0] > 0 && changed(p);
            case 2 -> p[0] == 0 && changed(p) && p[2] == pixels * 4 && p[3] == 1 && p[4] == p[2];
            default -> false;
        };
    }

    private static boolean validMetadata(long[] p, long full) {
        return p != null && p.length == LENGTH && p[0] >= 0 && p[1] > 0 && p[1] >= p[0]
                && p[2] >= 0 && p[3] >= 0 && p[3] <= MAX_REGIONS
                && p[4] >= p[2] && p[4] <= full && (p[2] & 3) == 0 && (p[4] & 3) == 0;
    }

    private static boolean changed(long[] p) {
        return p[1] > p[0] && p[2] > 0 && p[3] > 0;
    }
}
