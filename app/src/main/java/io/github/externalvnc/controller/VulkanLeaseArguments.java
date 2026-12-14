package io.github.externalvnc.controller;

import java.nio.ByteBuffer;

/** Shared scalar validation before crossing the worker-only JNI boundary.
 * Native still independently validates capture identity, geometry and ownership. */
final class VulkanLeaseArguments {
    private VulkanLeaseArguments() { }

    static boolean upload(ByteBuffer pixels, int length) {
        return pixels != null && pixels.isDirect() && pixels.position() == 0
                && length > 0 && length <= pixels.remaining();
    }

    static boolean plan(long capture, int x, int y, int width, int height, long[] destination, int fields) {
        return geometry(capture, x, y, width, height)
                && destination != null && destination.length == fields;
    }

    static boolean band(long capture, int sourceX, int sourceY, int x, int y, int width, int height) {
        return sourceX >= 0 && sourceY >= 0 && geometry(capture, x, y, width, height);
    }

    private static boolean geometry(long capture, int x, int y, int width, int height) {
        return capture > 0 && x >= 0 && y >= 0 && width > 0 && height > 0;
    }
}
