package io.github.externalvnc.repo.manager.rfb.codec;

/**
 * Coarse-grained (≥32 KiB chunk) progress callback invoked serially on the RFB reader thread
 * while receiving and decoding large rectangles (FR-03, FIX-05). Kept inside {@code codec/} so
 * standalone decoder benchmarks remain self-contained with zero extra compilation dependencies.
 */
public interface DecodeProgressObserver {
    DecodeProgressObserver NONE = new DecodeProgressObserver() { };

    default void onRectangleStart(int encodingId, int width, int height, long totalPayloadBytes, long nowNs) { }

    default void onPayloadConsumed(long totalConsumedBytes, long nowNs) { }

    default void onPayloadCompleted(long nowNs) { }

    default void onDecodeProgress(long totalDecompressedBytes, long totalDecodedUnits, long nowNs) { }

    default void onRectangleEnd() { }
}
