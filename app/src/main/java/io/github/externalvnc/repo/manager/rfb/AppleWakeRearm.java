package io.github.externalvnc.repo.manager.rfb;

import java.util.concurrent.TimeUnit;

/** Writer-owned, bounded subscription-only wake admission; never a periodic keepalive. */
final class AppleWakeRearm {
    private static final long LONG_IDLE = TimeUnit.SECONDS.toNanos(30);
    private static final long STARTUP_WINDOW = TimeUnit.SECONDS.toNanos(60);
    private static final long STARTUP_QUIET = TimeUnit.SECONDS.toNanos(1);
    private long lastStartupGeneration = -1;
    private long lastRearmNs;

    boolean shouldRearm(long now, long inbound, long seed, long generation, boolean key) {
        if (inbound <= 0 || now < inbound || seed <= 0 || now < seed) return false;
        if (lastRearmNs != 0 && now - lastRearmNs < LONG_IDLE) return false;
        boolean startup = key && generation != lastStartupGeneration
                && now - seed < STARTUP_WINDOW && now - inbound >= STARTUP_QUIET;
        if (!startup && now - inbound < LONG_IDLE) return false;
        if (startup) lastStartupGeneration = generation;
        lastRearmNs = now;
        return true;
    }
}
