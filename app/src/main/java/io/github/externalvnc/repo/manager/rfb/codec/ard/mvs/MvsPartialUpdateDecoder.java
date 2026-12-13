/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.TileWrites;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Decodes Apple ARD MVS Partial Update (UpdateType 0x01) packets across all 4 tile types:
 * Skip (0), Partial DCT (1, read-only against Full baseline, inserts into tile cache),
 * Partial Match (2, verified against Full baseline frameSeq and framebuffer validity),
 * and Partial Cache (3, explicit 16-bit slot or Cache Next).
 */
public final class MvsPartialUpdateDecoder {
    public static final int MAX_DIRTY_STRIPS = 64;

    private final MvsBitStream bs = new MvsBitStream();
    private final short[] coeffs = new short[192];
    private final byte[] cacheEntry = new byte[MvsTileCache.ENTRY_SIZE];
    private final int[] tileArgb = new int[64];
    private final int[] stripScratch = new int[MAX_DIRTY_STRIPS * 4];
    private int stripCount;
    private long[] changedBits = new long[0];

    public record Outcome(int totalTiles, int changedTiles, int dctTiles,
                          long changedPixels, List<DecodeResult.DirtyRect> dirtyRects, TileWrites tileWrites) { }

    public Outcome decode(byte[] data, int length, int x, int y, int width, int height,
                          FramebufferState framebuffer, MvsQuantizationTables quant,
                          MvsTileBaseline baseline, MvsTileCache cache, MvsDecoderState state)
            throws DecodeException {
        int crACLimit = Math.min(data[1] & 0xff, 64);
        int cbACLimit = Math.min(data[2] & 0xff, 64);

        bs.reset(data, 3, length - 3);

        int tilesX = (width + 7) >> 3;
        int tilesY = (height + 7) >> 3;
        int totalTiles = tilesX * tilesY;

        int words = (totalTiles + 63) >>> 6;
        if (changedBits.length < words) {
            changedBits = new long[words];
        } else {
            Arrays.fill(changedBits, 0, words, 0L);
        }

        MvsTileBaseline.PhaseSlab slab = baseline.findSlabFor(x, y);
        int activeLayoutGen = baseline.activeLayoutGen();
        int[] fbPixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        int fbHeight = framebuffer.height();

        stripCount = 0;
        boolean stripOverflow = false;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        int changedTiles = 0;
        int dctTiles = 0;
        long changedPixels = 0L;

        for (int tileRow = 0; tileRow < tilesY; tileRow++) {
            int tileY = y + (tileRow << 3);
            int tileH = Math.min(8, y + height - tileY);
            int stripStartX = -1;
            int stripEndX = -1;

            for (int tileCol = 0; tileCol < tilesX; tileCol++) {
                int tileIdx = tileRow * tilesX + tileCol;
                int tileX = x + (tileCol << 3);
                int tileW = Math.min(8, x + width - tileX);
                boolean changed = false;
                int tileType = bs.readTileType();
                switch (tileType) {
                    case 0 -> {
                        // Skip: leave framebuffer untouched and do not mark valid
                    }
                    case 1 -> {
                        int slot = slot(slab, tileX, tileY);
                        if (slab == null || !slab.hasDctBaseline(slot, activeLayoutGen)) {
                            state.recordBaselineMissing();
                            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                                    "Partial DCT for tile without valid Full Update baseline at ("
                                            + tileX + "," + tileY + ")");
                        }
                        decodePartialDct(slab, slot, crACLimit, cbACLimit, quant, cache);
                        MvsFullUpdateDecoder.putTile(fbPixels, fbWidth, tileX, tileY, tileW, tileH, tileArgb);
                        changed = true;
                        dctTiles++;
                    }
                    case 2 -> {
                        int slot = slot(slab, tileX, tileY);
                        if (slab == null || !slab.hasValidLayout(slot, activeLayoutGen)) {
                            state.recordBaselineMissing();
                            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                                    "Partial Match for tile without valid Full Update baseline at ("
                                            + tileX + "," + tileY + ")");
                        }
                        if (!slab.hasMatchBaseline(slot, activeLayoutGen)) {
                            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                                    "Partial Match for non-match baseline tile at ("
                                            + tileX + "," + tileY + ")");
                        }
                        int refSlot = slab.refSlot(slot);
                        if (refSlot >= 0 && refSlot < slab.totalTiles
                                && slab.frameSeq(slot) == slab.frameSeq(refSlot)) {
                            int srcX = slab.matchX(slot);
                            int srcY = slab.matchY(slot);
                            int copyW = Math.min(tileW, fbWidth - srcX);
                            int copyH = Math.min(tileH, fbHeight - srcY);
                            if (srcX < 0 || srcY < 0 || copyW <= 0 || copyH <= 0
                                    || !framebuffer.isValid(srcX, srcY, copyW, copyH)) {
                                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                                        "Partial Match references invalid or uninitialized pixels at ("
                                                + srcX + "," + srcY + ")");
                            }
                            MvsFullUpdateDecoder.copyTile(fbPixels, fbWidth, fbHeight,
                                    srcX, srcY, tileX, tileY, tileW, tileH);
                            changed = true;
                        }
                    }
                    case 3 -> {
                        int cacheIdx = bs.readBit() != 0 ? cache.nextCacheIndex() : bs.readBits(16);
                        cache.loadAndRender(cacheIdx, quant, coeffs, tileArgb);
                        MvsFullUpdateDecoder.putTile(fbPixels, fbWidth, tileX, tileY, tileW, tileH, tileArgb);
                        changed = true;
                    }
                    default -> throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                            "Unknown MVS partial tile type " + tileType);
                }

                if (changed) {
                    changedTiles++;
                    changedPixels += (long) tileW * tileH;
                    changedBits[tileIdx >>> 6] |= 1L << (tileIdx & 63);
                    if (tileX < minX) minX = tileX;
                    if (tileY < minY) minY = tileY;
                    if (tileX + tileW > maxX) maxX = tileX + tileW;
                    if (tileY + tileH > maxY) maxY = tileY + tileH;

                    if (!stripOverflow) {
                        if (stripStartX < 0) {
                            stripStartX = tileX;
                            stripEndX = tileX + tileW;
                        } else {
                            stripEndX = tileX + tileW;
                        }
                    }
                } else if (!stripOverflow && stripStartX >= 0) {
                    stripOverflow = emitStrip(stripStartX, tileY, stripEndX - stripStartX, tileH);
                    stripStartX = -1;
                }
            }

            if (!stripOverflow && stripStartX >= 0) {
                stripOverflow = emitStrip(stripStartX, tileY, stripEndX - stripStartX, tileH);
            }
        }

        // Partial update must end with unaligned "mvs" (0x6d, 0x76, 0x73)
        bs.verifyEndMarker3(0x6d, 0x76, 0x73, "partial");

        if (changedTiles == 0) {
            return new Outcome(totalTiles, 0, 0, 0L, Collections.emptyList(), null);
        }

        if (!stripOverflow) {
            return new Outcome(totalTiles, changedTiles, dctTiles, changedPixels, completedStrips(framebuffer), null);
        }
        var tileWrites = new TileWrites(x, y, width, height, changedBits);
        if (!framebuffer.isComplete()) tileWrites.forEachRun(framebuffer::markValid);
        var dirtyRects = Collections.singletonList(new DecodeResult.DirtyRect(minX, minY, maxX - minX, maxY - minY));
        return new Outcome(totalTiles, changedTiles, dctTiles, changedPixels, dirtyRects, tileWrites);
    }

    private static int slot(MvsTileBaseline.PhaseSlab slab, int x, int y) {
        return slab == null ? -1 : slab.slotFor(x, y);
    }

    private List<DecodeResult.DirtyRect> completedStrips(FramebufferState framebuffer) {
        boolean needCoverage = !framebuffer.isComplete();
        var strips = new ArrayList<DecodeResult.DirtyRect>(stripCount);
        for (int index = 0; index < stripCount * 4; index += 4) {
            var strip = new DecodeResult.DirtyRect(stripScratch[index], stripScratch[index + 1],
                    stripScratch[index + 2], stripScratch[index + 3]);
            if (needCoverage) framebuffer.markValid(strip.x(), strip.y(), strip.width(), strip.height());
            strips.add(strip);
        }
        return strips;
    }

    private boolean emitStrip(int sx, int sy, int sw, int sh) {
        if (stripCount == MAX_DIRTY_STRIPS) return true;
        int index = stripCount++ * 4;
        stripScratch[index] = sx;
        stripScratch[index + 1] = sy;
        stripScratch[index + 2] = sw;
        stripScratch[index + 3] = sh;
        return false;
    }

    private void decodePartialDct(MvsTileBaseline.PhaseSlab slab, int slot,
                                  int crACLimit, int cbACLimit,
                                  MvsQuantizationTables quant, MvsTileCache cache)
            throws DecodeException {
        Arrays.fill(coeffs, (short) 0);
        Arrays.fill(cacheEntry, (byte) 0);

        int threshold = slab.threshold(slot);
        byte[] descY = slab.yCoeffs();
        int descBase = slot * 64;
        int descEnd = descBase + 64;

        // Y DC is taken directly from the Full Update baseline unchanged
        byte yDc = descY[descBase];
        coeffs[0] = yDc;
        cacheEntry[0] = yDc;

        int acCount = bs.readBits(6);
        int end = acCount + 1;

        int descPos = descBase + 1;
        int entryPos = 1;

        // Phase 1: positions 1 .. min(end, threshold) - 1
        int phase1End = Math.min(end, threshold);
        if (threshold < 15) {
            for (int pos = 1; pos < phase1End; pos++) {
                int prev = descPos < descEnd ? descY[descPos] : 0;
                descPos++;
                byte value;
                if (prev == 0) {
                    value = (byte) MvsRiceDecoder.decodeDCRice(bs);
                } else {
                    int delta = bs.readBits(3);
                    value = (byte) (prev >= 0 ? prev + delta : prev - delta);
                }
                coeffs[pos] = value;
                if (entryPos < MvsTileCache.ENTRY_Y) cacheEntry[entryPos++] = value;
            }
        } else {
            for (int pos = 1; pos < phase1End; pos++) {
                int prev = descPos < descEnd ? descY[descPos] : 0;
                descPos++;
                byte value = 0;
                if (prev == 0) {
                    if (bs.readBit() != 0) {
                        value = (byte) (bs.readBit() != 0 ? -1 : 1);
                    }
                } else {
                    int delta = bs.readBit();
                    value = (byte) (prev >= 0 ? prev + delta : prev - delta);
                }
                coeffs[pos] = value;
                if (entryPos < MvsTileCache.ENTRY_Y) cacheEntry[entryPos++] = value;
            }
        }

        // Phase 2: positions threshold .. end - 1
        if (acCount >= threshold) {
            int deltaBits = threshold < 15 ? 4 : 3;
            for (int pos = threshold; pos < end; pos++) {
                int prev = descPos < descEnd ? descY[descPos] : 0;
                descPos++;
                byte value;
                if (prev == 0) {
                    value = (byte) MvsRiceDecoder.decodeDCRice(bs);
                } else {
                    int delta = bs.readBits(deltaBits);
                    value = (byte) (prev >= 0 ? prev + delta : prev - delta);
                }
                coeffs[pos] = value;
                if (entryPos < MvsTileCache.ENTRY_Y) cacheEntry[entryPos++] = value;
            }
        }

        // Cr, then Cb: DC one-step delta against Full Update baseline + K.5 Huffman AC
        coeffs[MvsQuantizationTables.CR_OFFSET] = decodeChromaDcDelta(bs, slab.crDc(slot));
        int crLast = MvsHuffmanDecoder.decodeHuffmanAC(bs, coeffs, MvsQuantizationTables.CR_OFFSET, crACLimit);
        for (int i = 0; i < MvsTileCache.ENTRY_CR; i++) {
            cacheEntry[MvsTileCache.ENTRY_Y + i] = (byte) coeffs[MvsQuantizationTables.CR_OFFSET + i];
        }

        coeffs[MvsQuantizationTables.CB_OFFSET] = decodeChromaDcDelta(bs, slab.cbDc(slot));
        int cbLast = MvsHuffmanDecoder.decodeHuffmanAC(bs, coeffs, MvsQuantizationTables.CB_OFFSET, cbACLimit);
        for (int i = 0; i < MvsTileCache.ENTRY_CB; i++) {
            cacheEntry[MvsTileCache.ENTRY_Y + MvsTileCache.ENTRY_CR + i] =
                    (byte) coeffs[MvsQuantizationTables.CB_OFFSET + i];
        }

        // The cleared coefficient scratch contains no writes beyond these
        // parser-proven prefixes, including clamped chroma run overshoot.
        quant.dequantizeAndRenderPrefixes(coeffs, tileArgb, acCount, cbLast, crLast);

        // Only Partial DCT inserts into the ring cache; Full baseline descriptor is NEVER overwritten!
        cache.insert(cacheEntry);
    }

    private static short decodeChromaDcDelta(MvsBitStream bs, byte baseline) throws DecodeException {
        int bit = bs.readBit();
        if (baseline != 0) {
            return (byte) (baseline >= 0 ? baseline + bit : baseline - bit);
        }
        if (bit != 0) {
            return (short) (bs.readBit() != 0 ? -1 : 1);
        }
        return 0;
    }

    public void release() {
        stripCount = 0;
        changedBits = new long[0];
    }
}
