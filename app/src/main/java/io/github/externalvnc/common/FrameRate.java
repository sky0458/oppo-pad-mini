package io.github.externalvnc.common;

public final class FrameRate {
    public static final int DEFAULT = 30;
    private static final int[] VALUES = {5, 10, 15, 20, 30, 60, 90};

    private FrameRate() { }

    public static int[] values() { return VALUES.clone(); }
    public static boolean supports(int fps) {
        return java.util.Arrays.binarySearch(VALUES, fps) >= 0;
    }
    public static int normalize(int fps) { return supports(fps) ? fps : DEFAULT; }
}
