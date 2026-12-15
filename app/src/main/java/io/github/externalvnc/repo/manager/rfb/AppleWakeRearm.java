package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FrameMetadata;
import java.util.concurrent.TimeUnit;

/** Writer-owned, bounded subscription-only wake admission; never a periodic keepalive. */
final class AppleWakeRearm {
    private static final long LONG_IDLE = TimeUnit.SECONDS.toNanos(30);
    private static final long STARTUP_WINDOW = TimeUnit.SECONDS.toNanos(60);
    private static final long STARTUP_QUIET = TimeUnit.SECONDS.toNanos(1);
    private record Seed(long generation, long atNs) { }

    /** Reader publishes this once a new geometry has a trusted baseline. */
    private volatile Seed lastTrustedSeed;
    private long lastStartupGeneration = -1;
    private long lastLoginSubmitGeneration = -1;
    private long lastRearmNs;

    void observeBaseline(FrameMetadata meta, boolean waitingForSeed, long now) {
        if (waitingForSeed && meta.framebufferCompleteTrusted()) lastTrustedSeed = new Seed(meta.frameGeneration(), now);
    }

    boolean rearmForInput(long now, long inbound, long generation, boolean key, long pixelAt) {
        Seed seed = lastTrustedSeed;
        return seed != null && seed.generation() == generation
                && shouldRearm(now, inbound, seed.atNs(), generation, key, pixelAt);
    }

    boolean rearmForLoginSubmit(long now, long generation) {
        Seed seed = lastTrustedSeed;
        return seed != null && seed.generation() == generation && shouldRearmAfterLoginSubmit(now, seed.atNs(), generation);
    }

    boolean shouldRearm(long now, long inbound, long seed, long generation, boolean key, long pixelAt) {
        if (inbound <= 0 || now < inbound || seed <= 0 || now < seed) return false;
        if (lastRearmNs != 0 && now - lastRearmNs < LONG_IDLE) return false;
        boolean startup = key && generation != lastStartupGeneration
                && now - seed < STARTUP_WINDOW && now - inbound >= STARTUP_QUIET;
        // Keepalives and state-only packets do not prove a live desktop.
        // A new geometry always starts a fresh quiet interval.
        long lastChange = Math.max(seed, pixelAt);
        if (!startup && now - inbound < LONG_IDLE && now - lastChange < LONG_IDLE) return false;
        if (startup) lastStartupGeneration = generation;
        lastRearmNs = now;
        return true;
    }

    // A quiet-key rearm may have happened before login submission. Allow one
    // additional subscription after Enter release within this same startup
    // window, without assuming the remote screen's actual state.
    boolean shouldRearmAfterLoginSubmit(long now, long seed, long generation) {
        if (seed <= 0 || now < seed || now - seed >= STARTUP_WINDOW
                || generation == lastLoginSubmitGeneration) return false;
        lastLoginSubmitGeneration = generation;
        lastStartupGeneration = generation;
        lastRearmNs = now;
        return true;
    }
}
