package io.github.externalvnc.repo.manager.rfb.codec;

/** Completed rectangle geometry and per-encoding timing/payload accounting. */
public record DecodeResult(int encodingId, int x, int y, int width, int height,
                           long payloadBytes, long readNs, long decodeNs, long rawReferenceBytes) {
    public long pixelCount() { return (long) width * height; }
}
