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
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.Arrays;

/**
 * Decodes Apple ARD MVS Full Update (UpdateType 0x00) packets across all 8 tile types (0..7),
 * updating {@link MvsTileBaseline} descriptors and writing directly to {@link FramebufferState}.
 */
public final class MvsFullUpdateDecoder {
    private static final int WHITE_ARGB = 0xffffffff;
    private static final int BLACK_ARGB = 0xff000000;
    private static final int INITIAL_TWO_COLOR_B = MvsTables.packArgb(181, 213, 254);

    private final MvsBitStream headerBits = new MvsBitStream();
    private final MvsBitStream bodyBits = new MvsBitStream();
    private final short[] coeffs = new short[192];
    private final short[] dpcmState = new short[192];
    private final MvsRiceDecoder.AcResult acResult = new MvsRiceDecoder.AcResult();
    private final int[] tileArgb = new int[64];
    private final int[] lastDctArgb = new int[64];

    private int solidColor;
    private int twoColorA;
    private int twoColorB;

    public record Outcome(int totalTiles, int dctTiles) { }

    /**
     * Decodes a Full Update packet for rectangle {@code (x, y, width, height)}.
     * Marks ONLY {@code (x, y, width, height)} valid in {@code framebuffer} after both header and
     * body {@code 'm'} end-markers pass validation.
     */
    public Outcome decode(byte[] data, int length, int x, int y, int width, int height,
                          FramebufferState framebuffer, MvsQuantizationTables quant,
                          MvsTileBaseline baseline, MvsTileCache cache) throws DecodeException {
        int threshold1 = data[1] & 0xff;
        int threshold2 = data[2] & 0xff;
        int bodyOffset = ((data[3] & 0xff) << 16) | ((data[4] & 0xff) << 8) | (data[5] & 0xff);
        if (bodyOffset < 6 || bodyOffset > length) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Invalid MVS full update bodyOffset=" + bodyOffset + " length=" + length);
        }

        headerBits.reset(data, 6, bodyOffset - 6);
        bodyBits.reset(data, bodyOffset, length - bodyOffset);

        // Leading bit ignored by Apple viewer
        headerBits.readBit();

        int tilesX = (width + 7) >> 3;
        int tilesY = (height + 7) >> 3;
        int totalTiles = tilesX * tilesY;

        MvsTileBaseline.PhaseSlab slab = baseline.acquireSlabFor(x, y);
        int activeLayoutGen = baseline.activeLayoutGen();
        int frameSeq = baseline.nextFrameSeq();

        Arrays.fill(dpcmState, (short) 0);
        solidColor = BLACK_ARGB;
        twoColorA = WHITE_ARGB;
        twoColorB = INITIAL_TWO_COLOR_B;

        int[] fbPixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        int fbHeight = framebuffer.height();

        int prevDctSlot = -1;
        int prevTileX = x;
        int prevTileY = y;
        int prevTileSlot = -1;
        int dctTiles = 0;

        int tileIdx = 0;
        while (tileIdx < totalTiles) {
            int tileType = headerBits.readBits(3);
            int count = readRunLength(headerBits);
            if (count <= 0 || tileIdx + (long) count > totalTiles) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                        "MVS full update RLE run exceeds totalTiles: tileIdx=" + tileIdx
                                + " count=" + count + " total=" + totalTiles);
            }

            for (int r = 0; r < count; r++, tileIdx++) {
                int tileCol = tileIdx % tilesX;
                int tileRow = tileIdx / tilesX;
                int tileX = x + (tileCol << 3);
                int tileY = y + (tileRow << 3);
                int tileW = Math.min(8, x + width - tileX);
                int tileH = Math.min(8, y + height - tileY);
                int slot = slab.slotFor(tileX, tileY);
                if (slot < 0) {
                    throw new DecodeException(DecodeException.Reason.INVALID_BOUNDS, EncodingId.ARD_MVS,
                            "MVS tile slot out of bounds at (" + tileX + "," + tileY + ")");
                }

                slab.beginFullTile(slot, frameSeq, activeLayoutGen);
                boolean rendered = true;

                switch (tileType) {
                    case 0 -> Arrays.fill(tileArgb, WHITE_ARGB);
                    case 1 -> {
                        if (tileIdx == 0 || prevTileSlot < 0) {
                            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                                    "MVS full update match-prev on first tile");
                        }
                        slab.recordMatch(slot, prevTileSlot, prevTileX, prevTileY);
                        copyTile(fbPixels, fbWidth, fbHeight, prevTileX, prevTileY, tileX, tileY, tileW, tileH);
                        rendered = false;
                    }
                    case 2 -> {
                        int srcY = tileY - 8;
                        if (srcY < 0) {
                            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                                    "MVS full update match-above out of bounds at y=" + tileY);
                        }
                        if (tileRow == 0 && !framebuffer.isValid(tileX, srcY, tileW, Math.min(tileH, fbHeight - srcY))) {
                            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                                    "MVS full update match-above references uninitialized pixels");
                        }
                        int aboveSlot = slab.slotFor(tileX, srcY);
                        slab.recordMatch(slot, aboveSlot, tileX, srcY);
                        copyTile(fbPixels, fbWidth, fbHeight, tileX, srcY, tileX, tileY, tileW, tileH);
                        rendered = false;
                    }
                    case 3 -> decodeTwoColorBW(bodyBits);
                    case 4 -> decodeSolidOrTwoColor(bodyBits);
                    case 5 -> {
                        decodeDctTile(bodyBits, threshold1, threshold2, slab, slot, prevDctSlot, quant);
                        prevDctSlot = slot;
                        dctTiles++;
                    }
                    case 6 -> {
                        int idx = bodyBits.readBits(16);
                        cache.loadAndRender(idx, quant, coeffs, tileArgb);
                    }
                    case 7 -> {
                        int idx = cache.nextCacheIndex();
                        cache.loadAndRender(idx, quant, coeffs, tileArgb);
                    }
                    default -> throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                            "Unknown MVS full tile type " + tileType);
                }

                if (rendered) {
                    putTile(fbPixels, fbWidth, tileX, tileY, tileW, tileH, tileArgb);
                }

                prevTileX = tileX;
                prevTileY = tileY;
                prevTileSlot = slot;
            }
        }

        headerBits.verifyEndMarker(0x6d, "full header");
        bodyBits.verifyEndMarker(0x6d, "full body");

        framebuffer.markValid(x, y, width, height);
        return new Outcome(totalTiles, dctTiles);
    }

    private static int readRunLength(MvsBitStream headerBits) throws DecodeException {
        if (headerBits.readBit() == 0) return 1;
        int v4 = headerBits.readBits(4);
        if (v4 < 15) return v4 + 2;
        int byte1 = headerBits.readBits(8);
        int varint;
        if ((byte1 & 0x80) == 0) {
            varint = byte1;
        } else {
            int byte2 = headerBits.readBits(8);
            if ((byte2 & 0x80) == 0) {
                varint = (byte2 << 7) | (byte1 & 0x7f);
            } else {
                int byte3 = headerBits.readBits(8);
                varint = (byte3 << 14) | ((byte2 & 0x7f) << 7) | (byte1 & 0x7f);
            }
        }
        return varint + 17;
    }

    private void decodeTwoColorBW(MvsBitStream bs) throws DecodeException {
        int rowSelector = bs.readBits(8);
        for (int row = 0; row < 8; row++) {
            int rowBase = row << 3;
            if (((rowSelector >>> (7 - row)) & 1) != 0) {
                Arrays.fill(tileArgb, rowBase, rowBase + 8, WHITE_ARGB);
            } else {
                int pixelBits = bs.readBits(8);
                for (int col = 0; col < 8; col++) {
                    tileArgb[rowBase + col] = ((pixelBits >>> (7 - col)) & 1) != 0 ? WHITE_ARGB : BLACK_ARGB;
                }
            }
        }
    }

    private void decodeSolidOrTwoColor(MvsBitStream bs) throws DecodeException {
        int twoColor = bs.readBit();
        int reuse = bs.readBit();
        if (twoColor == 0) {
            if (reuse == 0) {
                solidColor = readYCbCr20(bs);
            }
            Arrays.fill(tileArgb, solidColor);
        } else {
            if (reuse == 0) {
                twoColorA = readYCbCr20(bs);
                twoColorB = readYCbCr20(bs);
            }
            renderTwoColorBitmap(bs, twoColorA, twoColorB);
        }
    }

    private static int readYCbCr20(MvsBitStream bs) throws DecodeException {
        int y = bs.readBits(8);
        int cb = bs.readBits(6) << 2;
        int cr = bs.readBits(6) << 2;
        return MvsTables.yCbCrToArgb(y, cb, cr);
    }

    private void renderTwoColorBitmap(MvsBitStream bs, int colorA, int colorB) throws DecodeException {
        int rowSelector = bs.readBits(8);
        for (int row = 0; row < 8; row++) {
            int rowBase = row << 3;
            if (((rowSelector >>> (7 - row)) & 1) != 0) {
                Arrays.fill(tileArgb, rowBase, rowBase + 8, colorA);
            } else {
                int pixelBits = bs.readBits(8);
                for (int col = 0; col < 8; col++) {
                    tileArgb[rowBase + col] = ((pixelBits >>> (7 - col)) & 1) != 0 ? colorA : colorB;
                }
            }
        }
    }

    private void decodeDctTile(MvsBitStream bs, int threshold1, int threshold2,
                               MvsTileBaseline.PhaseSlab slab, int slot, int prevDctSlot,
                               MvsQuantizationTables quant) throws DecodeException {
        if (bs.readBit() != 0) {
            if (prevDctSlot < 0) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                        "MVS full DCT repeat tile without prior DCT tile");
            }
            slab.copyDescriptor(prevDctSlot, slot);
            // Quantization is constant within a Full packet. DPCM remains unchanged.
            System.arraycopy(lastDctArgb, 0, tileArgb, 0, 64);
            return;
        } else {
            Arrays.fill(coeffs, (short) 0);
            int dcMode = bs.readBit();
            int threshold = bs.readBit() != 0 ? threshold2 : threshold1;

            if (dcMode == 0) {
                int cbRice = MvsRiceDecoder.decodeDCRice(bs);
                int prevCb = dpcmState[MvsQuantizationTables.CB_OFFSET];
                int cbHalf = (prevCb + (prevCb < 0 ? 1 : 0)) >> 1;
                coeffs[MvsQuantizationTables.CB_OFFSET] = (short) ((cbHalf - cbRice) * 2);

                int crRice = MvsRiceDecoder.decodeDCRice(bs);
                int prevCr = dpcmState[MvsQuantizationTables.CR_OFFSET];
                int crHalf = (prevCr + (prevCr < 0 ? 1 : 0)) >> 1;
                coeffs[MvsQuantizationTables.CR_OFFSET] = (short) ((crHalf - crRice) * 2);
            } else {
                coeffs[MvsQuantizationTables.CB_OFFSET] = dpcmState[MvsQuantizationTables.CB_OFFSET];
                coeffs[MvsQuantizationTables.CR_OFFSET] = dpcmState[MvsQuantizationTables.CR_OFFSET];
            }
            coeffs[0] = (short) (dpcmState[0] - MvsRiceDecoder.decodeDCRice(bs));

            int pos = 1;
            while (pos < 64) {
                MvsRiceDecoder.decodeACCoefficient(bs, pos, threshold, acResult);
                if (acResult.eob) break;
                if (acResult.skip > 0) {
                    pos += acResult.skip;
                } else {
                    coeffs[pos] = (short) acResult.value;
                    pos++;
                }
            }

            slab.recordDct(slot, threshold, coeffs);
        }

        System.arraycopy(coeffs, 0, dpcmState, 0, 192);
        quant.dequantizeAndRender(coeffs, tileArgb);
        System.arraycopy(tileArgb, 0, lastDctArgb, 0, 64);
    }

    static void putTile(int[] fbPixels, int fbWidth, int tileX, int tileY, int tileW, int tileH,
                        int[] tileArgb) {
        int dst = tileY * fbWidth + tileX;
        for (int row = 0; row < tileH; row++) {
            System.arraycopy(tileArgb, row << 3, fbPixels, dst, tileW);
            dst += fbWidth;
        }
    }

    static void copyTile(int[] fbPixels, int fbWidth, int fbHeight,
                         int srcX, int srcY, int dstX, int dstY, int tileW, int tileH) {
        int copyW = Math.min(tileW, fbWidth - srcX);
        int copyH = Math.min(tileH, fbHeight - srcY);
        if (copyW <= 0 || copyH <= 0) return;
        int src = srcY * fbWidth + srcX;
        int dst = dstY * fbWidth + dstX;
        for (int row = 0; row < copyH; row++) {
            System.arraycopy(fbPixels, src, fbPixels, dst, copyW);
            src += fbWidth;
            dst += fbWidth;
        }
    }
}
