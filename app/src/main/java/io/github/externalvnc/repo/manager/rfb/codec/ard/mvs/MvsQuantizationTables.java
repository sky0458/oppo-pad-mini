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

import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import java.util.Arrays;

/**
 * Holds active MVS luma/chroma quantization tables, tracks quantization generation for
 * local rendered-pixel cache invalidation, and performs dequantization + IDCT + YCbCr->ARGB rendering.
 */
public final class MvsQuantizationTables {
    public static final int QUANT_PACKET_LENGTH = 129;
    public static final int CB_OFFSET = 64;
    public static final int CR_OFFSET = 128;

    private final int[] lumaQuant = new int[64];
    private final int[] chromaQuant = new int[64];
    private final MvsIdct idct = new MvsIdct();
    private final int[] dqBuf = new int[64];
    private final int[] ySpatial = new int[64];
    private final int[] cbSpatial = new int[64];
    private final int[] crSpatial = new int[64];
    private int generation = 1;

    public MvsQuantizationTables() {
        resetDefaults();
    }

    public void resetDefaults() {
        System.arraycopy(MvsTables.DEFAULT_LUMA_QUANT, 0, lumaQuant, 0, 64);
        System.arraycopy(MvsTables.DEFAULT_CHROMA_QUANT, 0, chromaQuant, 0, 64);
        generation = 1;
    }

    public int generation() {
        return generation;
    }

    public int lumaQuant(int naturalIndex) {
        return lumaQuant[naturalIndex];
    }

    public int chromaQuant(int naturalIndex) {
        return chromaQuant[naturalIndex];
    }

    /** Applies a strict 129-byte MVS UpdateType 0x02 quantization table packet. */
    public void applyUpdate(byte[] data, int length) throws DecodeException {
        if (length != QUANT_PACKET_LENGTH || data == null || data.length < QUANT_PACKET_LENGTH) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ARD_MVS,
                    "MVS quantization packet must be 129 bytes, got " + length);
        }
        if ((data[0] & 0xff) != MvsPacketReader.UPDATE_QUANTIZATION) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Expected MVS quantization update type 0x02");
        }
        for (int i = 0; i < 64; i++) {
            lumaQuant[i] = data[1 + i] & 0xff;
            chromaQuant[i] = data[65 + i] & 0xff;
        }
        generation++;
        if (generation == 0) generation = 1; // 0 is reserved for unrendered cache entries
    }

    /**
     * Dequantizes zigzag coefficients {@code coeffs[0..63]=Y, [64..127]=Cb, [128..191]=Cr},
     * runs integer IDCT with DC-only and flat-chroma fast paths, and writes 64 opaque ARGB8888
     * pixels into {@code argbTileOut}.
     */
    public void dequantizeAndRender(short[] coeffs, int[] argbTileOut) {
        dequantizeAndRenderPrefixes(coeffs, argbTileOut, 63, 63, 63);
    }

    /** Internal parser contract: every coefficient past its inclusive zigzag
     * prefix is zero. A zero prefix is DC-only. No per-tile array allocation. */
    void dequantizeAndRenderPrefixes(short[] coeffs, int[] argbTileOut, int yLast, int cbLast, int crLast) {
        int yFlat = transformPlane(coeffs, 0, lumaQuant, ySpatial, yLast);
        int cbFlat = transformPlane(coeffs, CB_OFFSET, chromaQuant, cbSpatial, cbLast);
        int crFlat = transformPlane(coeffs, CR_OFFSET, chromaQuant, crSpatial, crLast);

        if (cbFlat >= 0 && crFlat >= 0) {
            if (yFlat >= 0) {
                Arrays.fill(argbTileOut, MvsTables.yCbCrToArgb(yFlat, cbFlat, crFlat));
            } else {
                renderFlatChroma(cbFlat, crFlat, argbTileOut);
            }
            return;
        }

        if (yFlat >= 0) Arrays.fill(ySpatial, yFlat);
        if (cbFlat >= 0) Arrays.fill(cbSpatial, cbFlat);
        if (crFlat >= 0) Arrays.fill(crSpatial, crFlat);
        for (int i = 0; i < 64; i++) {
            argbTileOut[i] = MvsTables.yCbCrToArgb(ySpatial[i], cbSpatial[i], crSpatial[i]);
        }
    }

    private void renderFlatChroma(int cb, int cr, int[] argbTileOut) {
        int rAdd = MvsTables.CR_R_TAB[cr];
        int gAdd = (MvsTables.CB_G_TAB[cb] + MvsTables.CR_G_TAB[cr]) >> 16;
        int bAdd = MvsTables.CB_B_TAB[cb];
        for (int i = 0; i < 64; i++) {
            int yVal = ySpatial[i];
            int r = MvsTables.clamp255(yVal + rAdd);
            int g = MvsTables.clamp255(yVal + gAdd);
            int b = MvsTables.clamp255(yVal + bAdd);
            argbTileOut[i] = MvsTables.packArgb(r, g, b);
        }
    }

    private int transformPlane(short[] coeffs, int planeOffset, int[] quant, int[] out, int last) {
        int dc = coeffs[planeOffset] * quant[0];
        int first = 1;
        while (first <= last && coeffs[planeOffset + first] == 0) first++;
        if (first > last) return MvsIdct.idctFlat(dc);
        int[] dq = this.dqBuf;
        int[] zigzag = MvsTables.ZIGZAG;
        // The full path overwrites all natural indices; a short prefix must
        // explicitly clear the reused scratch, including previous-plane AC.
        if (last < 63) Arrays.fill(dq, 0);
        for (int i = 1; i <= last; i++) {
            int n = zigzag[i];
            dq[n] = coeffs[planeOffset + i] * quant[n];
        }
        dq[0] = dc;
        idct.idct8x8(dq, out);
        return -1;
    }
}
