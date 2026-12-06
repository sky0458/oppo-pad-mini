package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Completed rectangle outcome, dirty regions, tile counts and per-encoding timing/payload accounting.
 * Preserves the legacy 9-argument constructor for full-rectangle PIXEL_UPDATE decoders while
 * supporting STATE_UPDATE, NO_PIXEL_CHANGE and sparse dirty regions for stateful codecs such as MVS.
 */
public record DecodeResult(int encodingId, DecodeEffect effect, int x, int y, int width, int height,
                           long payloadBytes, long readNs, long decodeNs, long rawReferenceBytes,
                           long affectedPixels, List<DirtyRect> dirtyRects,
                           int tilesDecoded, int tilesChanged, TileWrites tileWrites) {
    /** Bounding box of one contiguous changed pixel sub-region inside the framebuffer. */
    public record DirtyRect(int x, int y, int width, int height) { }

    public DecodeResult {
        Objects.requireNonNull(effect, "effect");
        if (dirtyRects == null || dirtyRects.isEmpty()) {
            dirtyRects = Collections.emptyList();
        } else if (dirtyRects.size() == 1) {
            dirtyRects = Collections.singletonList(Objects.requireNonNull(dirtyRects.get(0)));
        } else {
            List<DirtyRect> copy = new ArrayList<>(dirtyRects.size());
            for (DirtyRect rect : dirtyRects) copy.add(Objects.requireNonNull(rect));
            dirtyRects = Collections.unmodifiableList(copy);
        }
    }

    public DecodeResult(int encodingId, DecodeEffect effect, int x, int y, int width, int height,
                        long payloadBytes, long readNs, long decodeNs, long rawReferenceBytes,
                        long affectedPixels, List<DirtyRect> dirtyRects, int tilesDecoded, int tilesChanged) {
        this(encodingId, effect, x, y, width, height, payloadBytes, readNs, decodeNs, rawReferenceBytes,
                affectedPixels, dirtyRects, tilesDecoded, tilesChanged, null);
    }

    /** Legacy full-rectangle PIXEL_UPDATE constructor used by Raw, CopyRect, Zlib, ZRLE and ARD Thousands. */
    public DecodeResult(int encodingId, int x, int y, int width, int height,
                        long payloadBytes, long readNs, long decodeNs, long rawReferenceBytes) {
        this(encodingId, DecodeEffect.PIXEL_UPDATE, x, y, width, height,
                payloadBytes, readNs, decodeNs, rawReferenceBytes,
                (long) width * height,
                width > 0 && height > 0
                        ? Collections.singletonList(new DirtyRect(x, y, width, height)) : Collections.emptyList(),
                0, 0);
    }

    /** Creates a non-pixel STATE_UPDATE outcome (e.g. MVS quantization table update). */
    public static DecodeResult stateUpdate(int encodingId, long payloadBytes, long readNs, long decodeNs) {
        return new DecodeResult(encodingId, DecodeEffect.STATE_UPDATE, 0, 0, 0, 0,
                payloadBytes, readNs, decodeNs, 0L, 0L, Collections.emptyList(), 0, 0);
    }

    /** Creates a valid pixel-rectangle packet outcome where no pixels changed (e.g. all-Skip MVS partial). */
    public static DecodeResult noPixelChange(int encodingId, int x, int y, int width, int height,
                                             long payloadBytes, long readNs, long decodeNs, int tilesDecoded) {
        return new DecodeResult(encodingId, DecodeEffect.NO_PIXEL_CHANGE, x, y, width, height,
                payloadBytes, readNs, decodeNs, 0L, 0L, Collections.emptyList(), tilesDecoded, 0);
    }

    /** Creates a PIXEL_UPDATE outcome with explicit changed pixel count, tile stats and merged dirty regions. */
    public static DecodeResult partialPixelUpdate(int encodingId, int x, int y, int width, int height,
                                                  long payloadBytes, long readNs, long decodeNs,
                                                  long rawReferenceBytes, long affectedPixels,
                                                  List<DirtyRect> dirtyRects, int tilesDecoded, int tilesChanged) {
        return new DecodeResult(encodingId, DecodeEffect.PIXEL_UPDATE, x, y, width, height,
                payloadBytes, readNs, decodeNs, rawReferenceBytes, affectedPixels, dirtyRects,
                tilesDecoded, tilesChanged);
    }

    /** Number of pixels actually written (0 for STATE_UPDATE and NO_PIXEL_CHANGE). */
    public long pixelCount() { return effect == DecodeEffect.PIXEL_UPDATE ? affectedPixels : 0L; }

    public boolean updatesPixels() { return effect == DecodeEffect.PIXEL_UPDATE && affectedPixels > 0; }
}
