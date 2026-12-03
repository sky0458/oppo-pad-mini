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
 * Apple ARD MVS transport-scoped tile cache:
 * <ul>
 *   <li>Mandatory protocol coefficient ring buffer: 65,000 slots (valid indices {@code 1..64999},
 *       slot {@code 0} unused), 99 int8 bytes/slot ({@code Y[64] + Cr[15] + Cb[20]}),
 *       never evicted and preserved across resize/display switches until transport close.</li>
 *   <li>Optional bounded local rendered-pixel cache: 16,384 direct-mapped ARGB8888 slots (~4.13 MiB),
 *       lazily allocated on first cache reference and validated by {@code (slotIdx, quantGen)}.</li>
 * </ul>
 */
public final class MvsTileCache {
    public static final int CACHE_SIZE = 65000;
    public static final int MAX_VALID_SLOT = CACHE_SIZE - 1; // 64999
    public static final int ENTRY_Y = 64;
    public static final int ENTRY_CR = 15;
    public static final int ENTRY_CB = 20;
    public static final int ENTRY_SIZE = ENTRY_Y + ENTRY_CR + ENTRY_CB; // 99 bytes

    /** Bounded direct-mapped local rendered-pixel cache (power of 2; ~4.13 MiB when allocated). */
    public static final int RENDER_CACHE_SLOTS = 16384;
    private static final int RENDER_CACHE_MASK = RENDER_CACHE_SLOTS - 1;

    private byte[] coeffCache;      // lazily allocated: CACHE_SIZE * ENTRY_SIZE (~6.14 MiB)
    private int writeIdx;           // most recently written slot (0 = none yet, 1..64999)
    private int lastLoadedIdx;      // most recently loaded slot (0 = none yet, 1..64999)
    private long insertCount;       // total Partial DCT insertions in this transport

    private int[] renderPixels;     // lazily allocated: RENDER_CACHE_SLOTS * 64 ints (4.00 MiB)
    private int[] renderSlotTag;    // protocol slot index stored in each line (0 = empty)
    private int[] renderQuantGen;   // quantization generation of rendered pixels

    private long protocolCacheRefs;
    private long renderCacheHits;
    private long renderCacheMisses;
    private long invalidCacheRefs;

    /** Inserts one 99-byte Partial DCT coefficient entry into the ring buffer (slots 1..64999). */
    public int insert(byte[] entry99) {
        if (coeffCache == null) {
            coeffCache = new byte[CACHE_SIZE * ENTRY_SIZE];
        }
        writeIdx++;
        if (writeIdx >= CACHE_SIZE) {
            writeIdx = 1;
        }
        insertCount++;
        System.arraycopy(entry99, 0, coeffCache, writeIdx * ENTRY_SIZE, ENTRY_SIZE);
        if (renderSlotTag != null) {
            int line = writeIdx & RENDER_CACHE_MASK;
            if (renderSlotTag[line] == writeIdx) {
                renderSlotTag[line] = 0;
                renderQuantGen[line] = 0;
            }
        }
        return writeIdx;
    }

    /** Returns the next sequential cache slot after the most recently loaded slot, wrapping 64999 -> 1. */
    public int nextCacheIndex() {
        return lastLoadedIdx >= MAX_VALID_SLOT ? 1 : lastLoadedIdx + 1;
    }

    /**
     * Loads and renders protocol cache slot {@code idx} into {@code argbTileOut[0..63]}.
     * Throws {@link DecodeException} if {@code idx} is outside {@code 1..64999} or has never been written.
     */
    public void loadAndRender(int idx, MvsQuantizationTables quant, short[] scratchCoeffs, int[] argbTileOut)
            throws DecodeException {
        if (idx < 1 || idx >= CACHE_SIZE || idx > insertCount || coeffCache == null) {
            invalidCacheRefs++;
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                    "Invalid MVS cache slot " + idx + " (inserted=" + insertCount + ")");
        }
        protocolCacheRefs++;

        if (renderPixels == null) {
            renderPixels = new int[RENDER_CACHE_SLOTS * 64];
            renderSlotTag = new int[RENDER_CACHE_SLOTS];
            renderQuantGen = new int[RENDER_CACHE_SLOTS];
        }

        int line = idx & RENDER_CACHE_MASK;
        int quantGen = quant.generation();
        if (renderSlotTag[line] == idx && renderQuantGen[line] == quantGen) {
            renderCacheHits++;
            System.arraycopy(renderPixels, line * 64, argbTileOut, 0, 64);
        } else {
            renderCacheMisses++;
            Arrays.fill(scratchCoeffs, (short) 0);
            int base = idx * ENTRY_SIZE;
            for (int i = 0; i < ENTRY_Y; i++) {
                scratchCoeffs[i] = coeffCache[base + i];
            }
            for (int i = 0; i < ENTRY_CR; i++) {
                scratchCoeffs[MvsQuantizationTables.CR_OFFSET + i] = coeffCache[base + ENTRY_Y + i];
            }
            for (int i = 0; i < ENTRY_CB; i++) {
                scratchCoeffs[MvsQuantizationTables.CB_OFFSET + i] = coeffCache[base + ENTRY_Y + ENTRY_CR + i];
            }
            quant.dequantizeAndRender(scratchCoeffs, argbTileOut);
            System.arraycopy(argbTileOut, 0, renderPixels, line * 64, 64);
            renderSlotTag[line] = idx;
            renderQuantGen[line] = quantGen;
        }
        lastLoadedIdx = idx;
    }

    public int writeIdx() { return writeIdx; }
    public int lastLoadedIdx() { return lastLoadedIdx; }
    public long insertCount() { return insertCount; }
    public int populatedSlots() { return (int) Math.min(insertCount, MAX_VALID_SLOT); }
    public long protocolCacheRefs() { return protocolCacheRefs; }
    public long renderCacheHits() { return renderCacheHits; }
    public long renderCacheMisses() { return renderCacheMisses; }
    public long invalidCacheRefs() { return invalidCacheRefs; }

    public long estimatedBytes() {
        long total = 0L;
        if (coeffCache != null) total += coeffCache.length;
        if (renderPixels != null) {
            total += (long) renderPixels.length * 4L
                    + (long) renderSlotTag.length * 4L
                    + (long) renderQuantGen.length * 4L;
        }
        return total;
    }

    public void release() {
        coeffCache = null;
        renderPixels = null;
        renderSlotTag = null;
        renderQuantGen = null;
        writeIdx = 0;
        lastLoadedIdx = 0;
        insertCount = 0;
    }
}
