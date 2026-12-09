package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;

/** Transport-frozen candidate selection before pixel negotiation. No midstream policy change. */
enum NativeStorePolicy {
    FULL_64X64(64, false),
    INCREMENTAL_64X32(32, true);

    final int height;
    final boolean incremental;

    NativeStorePolicy(int height, boolean incremental) {
        this.height = height;
        this.incremental = incremental;
    }

    static NativeStorePolicy select(int width, int height, int stride, long budget) {
        var requested = valueOf(System.getProperty("externalvnc.nativeStore", "INCREMENTAL_64X32"));
        long required = NativeWireSession.requiredBytes(width, height, 64, requested.height, stride,
                requested.incremental);
        // No allocation or protocol state yet. Preserve original supported geometry
        // on devices/budgets where the candidate is not eligible.
        return required > 0 && required <= budget ? requested : FULL_64X64;
    }
}
