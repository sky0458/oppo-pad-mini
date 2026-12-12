package io.github.externalvnc.controller;

import android.view.Display;

/** Output display rotation is independent of Pad orientation and buffer size. */
record VulkanDisplayIdentity(int displayId, int rotation) {
    static VulkanDisplayIdentity capture(Display display) {
        return display == null ? new VulkanDisplayIdentity(-1, -1)
                : new VulkanDisplayIdentity(display.getDisplayId(), display.getRotation());
    }

    boolean differs(Display display) {
        return display != null && differs(display.getDisplayId(), display.getRotation());
    }

    boolean differs(int id, int nextRotation) {
        return id != displayId || nextRotation != rotation;
    }
}
