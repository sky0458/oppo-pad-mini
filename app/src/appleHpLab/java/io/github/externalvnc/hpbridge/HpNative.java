// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

import android.media.MediaCodec;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;

/** No exported Android component or Intent reaches these native operations. */
final class HpNative {
    static final int OK = 1;
    static final int WAIT = 0;
    static final int STALE = -1;
    static final int FAILED = -2;
    static final int CLOSED = -3;
    static final int STARTING = 1;
    static final int SHARED = 1;
    static final int OWN = 2;
    static final int CHOICE_PREFIX = 10;
    static final int VIDEO = 20;
    static final int TERMINAL = 100;
    static final int CSD_BYTES = 66 * 1024;
    static final boolean LOADED;

    static {
        boolean loaded;
        try {
            System.loadLibrary("pad_apple_hp");
            loaded = true;
        } catch (UnsatisfiedLinkError e) {
            loaded = false;
        }
        LOADED = loaded;
    }

    private HpNative() {}

    static native long open(byte[] endpoint, byte[] pin, byte[] account, byte[] password, int codecs);
    static native int status(long attempt);
    static native int choose(long attempt, int choice);
    static native void cancel(long attempt);
    static native int retire(long attempt);
    static native int poll(long attempt, long[] offer);
    static native int csd(long attempt, long lease, int part, ByteBuffer dst);
    static native long bind(long attempt, long lease);
    static native int submit(long attempt, long binding, long lease, MediaCodec codec, int slot, ByteBuffer dst,
                             long mediaPtsUs, long codecPtsUs);
    static native long releaseOutput(long attempt, long binding, long pts, MediaCodec codec, int slot,
                                     long surfaceNs, long consumedFirst);
    static native long rendered(long attempt, long binding, long pts, long localRelease);
    static native int reveal(long attempt, long binding, long receipt, long visibleRelease, BooleanSupplier commit);
    static native int current(long attempt, long binding);
    static native int retireCodec(long attempt, long binding);
    static native int badFormat(long attempt, long lease);

    static native long openFixture(byte[] sps, byte[] pps);
    static native int feedFixture(long attempt, ByteBuffer data, int len, long pts, boolean sync, long generation);
}
