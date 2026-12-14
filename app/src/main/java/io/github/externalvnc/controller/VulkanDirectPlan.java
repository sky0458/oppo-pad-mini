package io.github.externalvnc.controller;

/** Direct mapped draw proof, independent of worker scheduling. */
final class VulkanDirectPlan {
    static final int LENGTH = 6;

    private VulkanDirectPlan() { }

    static boolean valid(int kind, long[] plan, int width, int height) {
        return switch (kind) {
            case 0 -> emptyBounds(plan);
            case 1 -> plan[0] > 0 && versionAdvanced(plan) && withinCrop(plan, width, height);
            case 2 -> plan[0] == 0 && versionAdvanced(plan) && fullCrop(plan, width, height);
            default -> false;
        };
    }

    private static boolean emptyBounds(long[] plan) {
        return plan[2] == 0 && plan[3] == 0 && plan[4] == 0 && plan[5] == 0;
    }

    private static boolean versionAdvanced(long[] plan) {
        return plan[1] > plan[0];
    }

    private static boolean withinCrop(long[] plan, int width, int height) {
        return plan[2] >= 0 && plan[3] >= 0 && plan[4] > plan[2] && plan[5] > plan[3]
                && plan[4] <= width && plan[5] <= height;
    }

    private static boolean fullCrop(long[] plan, int width, int height) {
        return width > 0 && height > 0 && plan[2] == 0 && plan[3] == 0
                && plan[4] == width && plan[5] == height;
    }
}
