package io.github.externalvnc.controller;

/** V1 bounding rectangle proof, independent of worker scheduling. */
final class VulkanBandPlan {
    private VulkanBandPlan() { }

    static boolean valid(int kind, long[] plan, int width, int height) {
        if (plan[0] < 0 || plan[1] <= plan[0] || plan[2] < 0 || plan[3] < 0
                || plan[4] <= plan[2] || plan[5] <= plan[3]
                || plan[4] > width || plan[5] > height) return false;
        return kind == 2
                ? plan[0] == 0 && plan[2] == 0 && plan[3] == 0
                    && plan[4] == width && plan[5] == height
                : plan[0] > 0;
    }

}
