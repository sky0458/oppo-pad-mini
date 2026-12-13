package io.github.externalvnc.controller;

import java.util.concurrent.atomic.AtomicReference;

/** Process-wide GPU reservation. A ticket can only be released by its own
 * proven Native close; uncertain open/close intentionally retains admission. */
final class VulkanSurfaceAdmission {
    private final AtomicReference<Ticket> active = new AtomicReference<>();

    Ticket tryClaim() {
        Ticket candidate = new Ticket();
        return active.compareAndSet(null, candidate) ? candidate : null;
    }

    final class Ticket {
        private Ticket() { }
        boolean releaseProven() { return active.compareAndSet(this, null); }
    }
}
