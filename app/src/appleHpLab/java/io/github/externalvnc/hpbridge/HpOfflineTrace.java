// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/** One explicit local verification attempt; no media, credentials or exception text. */
final class HpOfflineTrace {
    private static final String TAG = "HPOfflineQA";
    private static final int NO_RETURN = Integer.MIN_VALUE;

    enum Stage {
        START("A00"), ASSET("A01"), NATIVE_OPEN("A02"),
        FEED("Q01"), POLL("Q02"), OFFER("Q03"), CSD("Q04"), ANCHOR_TIMEOUT("Q05"),
        CAPABILITIES("C01"), CREATE("C02"), CONFIGURE("C03"), CODEC_START("C04"),
        BIND("C05"), LISTENER("C06"), RETIRE("C07"),
        INPUT_DEQUEUE("I01"), INPUT_BUFFER("I02"), SUBMIT("I03"), SUBMIT_LIMIT("I04"),
        OUTPUT_DEQUEUE("O01"), OUTPUT_GEOMETRY("O02"), OUTPUT_RELEASE("O03"),
        SURFACE_DEADLINE("S01");

        final String code;
        Stage(String code) { this.code = code; }
    }

    static final int OUTPUT_FORMAT = 1;
    static final int OUTPUT_BUFFER = 2;
    static final int SURFACE_RELEASE = 4;
    static final int MATCHED_RENDER_CALLBACK = 8;
    static final int MATCHED_TEXTURE_TIME = 16;
    static final int LOCAL_BITMAP = 32;
    static final int VERIFIED_FIXTURE_MARKER = OfflineSurfaceProbe.OWN_MARKER;
    static final int CURRENT_REVEAL = 128;

    static final class NativeStatus extends IOException {
        private final int result;
        NativeStatus(int result) { this.result = result; }
    }

    private final long startMs;
    private Stage at = Stage.START;
    private int nativeReturn = NO_RETURN;
    private Stage retryStage;
    private int retryReturn;
    private int hardwareAvc, supportedSize, supportedSizeRate;
    private int minWidth = Integer.MAX_VALUE, minHeight = Integer.MAX_VALUE;
    private boolean reported;
    final OfflineListenerAudit.Attempt listenerAttempt = new OfflineListenerAudit.Attempt();

    HpOfflineTrace(long startMs) { this.startMs = startMs; }

    void at(Stage value) { at = value; nativeReturn = NO_RETURN; }
    void nativeReturn(int value) { nativeReturn = value; }
    void retry(int value) { retryStage = at; retryReturn = value; }
    void nextGeneration() { retryStage = null; }
    String code() { return at.code; }

    void clearCapabilities() {
        hardwareAvc = supportedSize = supportedSizeRate = 0;
        minWidth = minHeight = Integer.MAX_VALUE;
    }

    void capabilities(MediaCodecInfo.VideoCapabilities caps, int w, int h, boolean eligible) {
        hardwareAvc++;
        if (caps.isSizeSupported(w, h)) supportedSize++;
        if (eligible) supportedSizeRate++;
        minWidth = Math.min(minWidth, caps.getSupportedWidths().getLower());
        minHeight = Math.min(minHeight, caps.getSupportedHeights().getLower());
    }

    static void mark(AtomicInteger evidence, int flag) {
        if (evidence != null && (evidence.get() & flag) == 0) {
            evidence.getAndAccumulate(flag, (old, add) -> old | add);
        }
    }

    void fail(int generation, int evidence, Exception error) {
        fail(generation, evidence, null, error);
    }

    void fail(int generation, int evidence, OfflineSurfaceProbe probe, Exception error) {
        if (reported) return;
        reported = true;
        int result = error instanceof NativeStatus e ? e.result : nativeReturn;
        String codec = error instanceof MediaCodec.CodecException e
                ? " codecError=" + e.getErrorCode() + " transient=" + e.isTransient()
                    + " recoverable=" + e.isRecoverable() : "";
        Log.w(TAG, "result=FAIL code=" + at.code + " stage=" + at.name()
                + " generation=" + generation + " elapsedMs=" + (SystemClock.uptimeMillis() - startMs)
                + " java=" + (error == null ? "none" : error.getClass().getSimpleName())
                + (result == NO_RETURN ? "" : " native=" + result)
                + (retryStage == null ? "" : " lastRetry=" + retryStage.code + ":" + retryReturn)
                + " sdk=" + Build.VERSION.SDK_INT + " hw=" + hardwareAvc
                + " size=" + supportedSize + " sizeRate=" + supportedSizeRate
                + " minWidth=" + (minWidth == Integer.MAX_VALUE ? -1 : minWidth)
                + " minHeight=" + (minHeight == Integer.MAX_VALUE ? -1 : minHeight)
                + " evidence=" + evidence + (probe == null ? "" :
                    " surfaceTrace=" + probe.bits() + " firstFrameEvidence=" + probe.firstFrameBits()
                    + " lastFrameEvidence=" + probe.lastFrameBits()
                    + " " + probe.callbackSummary() + " " + probe.listener().summary()) + codec);
    }

    void passTwoGenerations(int evidence, int successorMask) {
        if (reported) return;
        reported = true;
        Log.i(TAG, "result=PASS generation=2 elapsedMs=" + (SystemClock.uptimeMillis() - startMs)
                + " evidence=" + evidence + " g1Ack=A g1Visible=" + ((successorMask & 1) != 0 ? "B" : "A")
                + " g2Ack=A g2Visible=" + ((successorMask & 2) != 0 ? "B" : "A")
                + " pairedGenerations=" + Integer.bitCount(successorMask));
    }
}
