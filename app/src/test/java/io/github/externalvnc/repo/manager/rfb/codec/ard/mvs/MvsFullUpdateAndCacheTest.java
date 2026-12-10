/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Includes test cases adapted from noVNC-ARD (ard/tests/test.mvs.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import static io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsCoreComponentsTest.bits;
import static io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsCoreComponentsTest.markerBits;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import java.util.Arrays;
import org.junit.Test;

/** Unit tests for MVS Full Update (0x00), phase-partitioned baseline and tile cache (UT-13..UT-21). */
public class MvsFullUpdateAndCacheTest {

    static byte[] buildFullPacket(int t1, int t2, byte[] header, byte[] body) {
        int bodyOffset = 6 + header.length;
        byte[] out = new byte[bodyOffset + body.length];
        out[0] = MvsPacketReader.UPDATE_FULL;
        out[1] = (byte) t1;
        out[2] = (byte) t2;
        out[3] = (byte) ((bodyOffset >>> 16) & 0xff);
        out[4] = (byte) ((bodyOffset >>> 8) & 0xff);
        out[5] = (byte) (bodyOffset & 0xff);
        System.arraycopy(header, 0, out, 6, header.length);
        System.arraycopy(body, 0, out, bodyOffset, body.length);
        return out;
    }

    @Test
    public void fullUpdateDecodesDctAndRepeatAndPopulatesBaseline() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(16, 8);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(16, 8);
        MvsTileCache cache = new MvsTileCache();
        MvsFullUpdateDecoder decoder = new MvsFullUpdateDecoder();

        byte[] pkt = buildFullPacket(15, 25,
                bits("0", "101 1 0000", markerBits("m")),
                bits("0 0 0", "00", "00", "1110 010 1", "0 01 0", "1", markerBits("m")));

        MvsFullUpdateDecoder.Outcome outcome =
                decoder.decode(pkt, pkt.length, 0, 0, 16, 8, fb, quant, baseline, cache);
        assertEquals(2, outcome.totalTiles());
        assertEquals(2, outcome.dctTiles());
        assertTrue(fb.isComplete());

        int gray = MvsTables.packArgb(148, 148, 148);
        assertEquals(gray, fb.pixels()[0]);
        assertEquals(gray, fb.pixels()[8]);

        MvsTileBaseline.PhaseSlab slab = baseline.findSlabFor(0, 0);
        assertTrue(slab.hasDctBaseline(0, baseline.activeLayoutGen()));
        assertTrue(slab.hasDctBaseline(1, baseline.activeLayoutGen()));
        assertEquals(15, slab.threshold(0));
        assertEquals(15, slab.threshold(1));
        assertEquals(10, slab.yCoeffs()[0]);
        assertEquals(10, slab.yCoeffs()[64]);
    }

    @Test
    public void fullUpdateCoversWhiteMatchBwSolidTwoColorAndCacheTypes() throws Exception {
        // 32x16 = 4x2 = 8 tiles:
        // Row 0: [0] White, [1] Solid reuse (initial black 0,0,0), [2] Match Prev (black), [3] B/W bitmap
        // Row 1: [4] 2-color reuse (initial white + RGB(181,213,254)), [5] Match Above (black from [1]),
        //        [6] Cache index 1, [7] Cache next (slot 2)
        FramebufferState fb = new FramebufferState();
        fb.resize(32, 16);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(32, 16);
        MvsTileCache cache = new MvsTileCache();

        byte[] entry1 = new byte[MvsTileCache.ENTRY_SIZE];
        entry1[0] = 10; // GRAY (148, 148, 148)
        cache.insert(entry1);
        byte[] entry2 = new byte[MvsTileCache.ENTRY_SIZE];
        entry2[0] = 10;
        entry2[MvsTileCache.ENTRY_Y] = 1; // Cr DC = 1 -> REDDISH (151, 147, 148)
        cache.insert(entry2);

        byte[] header = bits(
                "0",
                "000 0", // tile 0: type 0 (white)
                "100 0", // tile 1: type 4 (solid/2color)
                "001 0", // tile 2: type 1 (match prev)
                "011 0", // tile 3: type 3 (B/W)
                "100 0", // tile 4: type 4 (2-color reuse)
                "010 0", // tile 5: type 2 (match above)
                "110 0", // tile 6: type 6 (cache idx)
                "111 0", // tile 7: type 7 (cache next)
                markerBits("m"));

        byte[] body = bits(
                "0 1",                             // tile 1: solid, reuse (black)
                "11111110 10101010",               // tile 3: rows 0..6 white, row 7 alternating W/B
                "1 1 01111111 00000000",           // tile 4: 2-color, reuse; row 0 all colorB, rows 1..7 colorA
                "0000000000000001",                // tile 6: cache slot 1
                markerBits("m"));

        byte[] pkt = buildFullPacket(15, 25, header, body);
        MvsFullUpdateDecoder decoder = new MvsFullUpdateDecoder();
        MvsFullUpdateDecoder.Outcome outcome =
                decoder.decode(pkt, pkt.length, 0, 0, 32, 16, fb, quant, baseline, cache);
        assertEquals(8, outcome.totalTiles());
        assertEquals(0, outcome.dctTiles());

        int[] p = fb.pixels();
        assertEquals(0xffffffff, p[0]);                                       // tile 0 white
        assertEquals(0xff000000, p[8]);                                       // tile 1 initial solid black
        assertEquals(0xff000000, p[16]);                                      // tile 2 match prev
        assertEquals(0xffffffff, p[24]);                                      // tile 3 row 0 white
        assertEquals(0xffffffff, p[7 * 32 + 24]);                             // tile 3 row 7 col 0 white
        assertEquals(0xff000000, p[7 * 32 + 25]);                             // tile 3 row 7 col 1 black
        assertEquals(MvsTables.packArgb(181, 213, 254), p[8 * 32]);           // tile 4 row 0 initial colorB
        assertEquals(0xffffffff, p[9 * 32]);                                  // tile 4 row 1 initial colorA
        assertEquals(0xff000000, p[8 * 32 + 8]);                              // tile 5 match above (tile 1)
        assertEquals(MvsTables.packArgb(148, 148, 148), p[8 * 32 + 16]);      // tile 6 cache slot 1
        assertEquals(MvsTables.packArgb(151, 147, 148), p[8 * 32 + 24]);      // tile 7 cache next (slot 2)
    }

    @Test
    public void fullUpdateRleVarintAndPartialRectCoverageAndNonAlignedOrigin() throws Exception {
        // 32x16 framebuffer, decode a 16x8 rect at non-aligned (16, 3)
        FramebufferState fb = new FramebufferState();
        fb.resize(32, 16);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(32, 16);
        MvsTileCache cache = new MvsTileCache();
        MvsFullUpdateDecoder decoder = new MvsFullUpdateDecoder();

        byte[] pkt = buildFullPacket(15, 25,
                bits("0", "101 1 0000", markerBits("m")),
                bits("0 0 0", "00", "00", "1110 010 1", "0 01 0", "1", markerBits("m")));
        decoder.decode(pkt, pkt.length, 16, 3, 16, 8, fb, quant, baseline, cache);

        // Partial-rect Full Update must NOT mark entire framebuffer complete!
        assertFalse(fb.isComplete());
        assertTrue(fb.isValid(16, 3, 16, 8));
        assertFalse(fb.isValid(0, 0, 16, 8));
        int gray = MvsTables.packArgb(148, 148, 148);
        assertEquals(gray, fb.pixels()[3 * 32 + 16]);
        assertEquals(gray, fb.pixels()[10 * 32 + 31]);
        assertEquals(0, fb.pixels()[2 * 32 + 16]); // untouched outside rect

        // Verify large RLE varint (1-byte varint: 17 + 13 = 30 white tiles in a 240x8 rect)
        FramebufferState fb2 = new FramebufferState();
        fb2.resize(240, 8);
        MvsTileBaseline bl2 = new MvsTileBaseline();
        bl2.ensureFramebufferSize(240, 8);
        // v4=15 ('1111'), byte1=13 ('00001101') -> count = 13 + 17 = 30
        byte[] rlePkt = buildFullPacket(15, 25,
                bits("0", "000 1 1111 00001101", markerBits("m")),
                bits(markerBits("m")));
        MvsFullUpdateDecoder.Outcome rleOut =
                decoder.decode(rlePkt, rlePkt.length, 0, 0, 240, 8, fb2, quant, bl2, cache);
        assertEquals(30, rleOut.totalTiles());
        assertEquals(0xffffffff, fb2.pixels()[0]);
        assertEquals(0xffffffff, fb2.pixels()[239]);
    }

    @Test
    public void fullUpdateStrictlyRejectsRleOvershootRepeatWithoutPrevDctBadMatchAndBadMarker() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(16, 8);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(16, 8);
        MvsTileCache cache = new MvsTileCache();
        MvsFullUpdateDecoder decoder = new MvsFullUpdateDecoder();

        // 1. RLE overshoot: run of 3 tiles for a 2-tile rect
        byte[] overshoot = buildFullPacket(15, 25,
                bits("0", "000 1 0001", markerBits("m")), // count = 1 + 2 = 3 > 2
                bits(markerBits("m")));
        assertThrows(DecodeException.class,
                () -> decoder.decode(overshoot, overshoot.length, 0, 0, 16, 8, fb, quant, baseline, cache));

        // 2. DCT repeat bit on first tile (prevDctSlot < 0)
        byte[] badRepeat = buildFullPacket(15, 25,
                bits("0", "101 1 0000", markerBits("m")),
                bits("1", "1", markerBits("m")));
        assertThrows(DecodeException.class,
                () -> decoder.decode(badRepeat, badRepeat.length, 0, 0, 16, 8, fb, quant, baseline, cache));

        // 3. Match Prev on tile 0
        byte[] badMatchPrev = buildFullPacket(15, 25,
                bits("0", "001 1 0000", markerBits("m")),
                bits(markerBits("m")));
        assertThrows(DecodeException.class,
                () -> decoder.decode(badMatchPrev, badMatchPrev.length, 0, 0, 16, 8, fb, quant, baseline, cache));

        // 4. Match Above on top row (y = 0)
        byte[] badMatchAbove = buildFullPacket(15, 25,
                bits("0", "010 1 0000", markerBits("m")),
                bits(markerBits("m")));
        assertThrows(DecodeException.class,
                () -> decoder.decode(badMatchAbove, badMatchAbove.length, 0, 0, 16, 8, fb, quant, baseline, cache));

        // 5. Wrong body end marker ('x' instead of 'm')
        byte[] badMarker = buildFullPacket(15, 25,
                bits("0", "000 1 0000", markerBits("m")),
                bits(markerBits("x")));
        assertThrows(DecodeException.class,
                () -> decoder.decode(badMarker, badMarker.length, 0, 0, 16, 8, fb, quant, baseline, cache));
    }

    @Test
    public void tileCacheWraps64999To1InvalidatesRenderCacheOnQuantChangeAndRejectsInvalidSlots() throws Exception {
        MvsTileCache cache = new MvsTileCache();
        MvsQuantizationTables quant = new MvsQuantizationTables();
        short[] scratch = new short[192];
        int[] tile = new int[64];

        // Empty cache rejects slot 0, 1, 65000
        assertThrows(DecodeException.class, () -> cache.loadAndRender(0, quant, scratch, tile));
        assertThrows(DecodeException.class, () -> cache.loadAndRender(1, quant, scratch, tile));
        assertThrows(DecodeException.class, () -> cache.loadAndRender(65000, quant, scratch, tile));
        assertEquals(3, cache.invalidCacheRefs());

        // Fill all 64,999 valid slots, then insert 1 more to wrap 64999 -> 1
        byte[] entry = new byte[MvsTileCache.ENTRY_SIZE];
        for (int i = 1; i <= MvsTileCache.MAX_VALID_SLOT; i++) {
            entry[0] = (byte) (i == MvsTileCache.MAX_VALID_SLOT ? 12 : 10);
            assertEquals(i, cache.insert(entry));
        }
        assertEquals(64999, cache.populatedSlots());

        // Load slot 64999 (miss), then load again (render cache hit)
        cache.loadAndRender(64999, quant, scratch, tile);
        int expected64999 = MvsTables.packArgb(152, 152, 152); // 128 + 12*16/8 = 152
        assertEquals(expected64999, tile[0]);
        assertEquals(1, cache.renderCacheMisses());
        assertEquals(0, cache.renderCacheHits());

        cache.loadAndRender(64999, quant, scratch, tile);
        assertEquals(expected64999, tile[0]);
        assertEquals(1, cache.renderCacheHits());

        // Cache Next after 64999 MUST wrap to 1 (never 65000!)
        assertEquals(1, cache.nextCacheIndex());
        assertThrows(DecodeException.class, () -> cache.loadAndRender(65000, quant, scratch, tile));

        // Insert 65000th tile -> wraps writeIdx to slot 1 with DC = 5
        entry[0] = 5;
        assertEquals(1, cache.insert(entry));
        assertEquals(65000L, cache.insertCount());

        // Load slot 1 via nextCacheIndex() -> sees updated DC = 5 (128 + 10 = 138)
        cache.loadAndRender(cache.nextCacheIndex(), quant, scratch, tile);
        assertEquals(MvsTables.packArgb(138, 138, 138), tile[0]);

        // Quantization update invalidates local render cache WITHOUT losing protocol coeffs
        byte[] qPkt = new byte[129];
        Arrays.fill(qPkt, (byte) 8);
        qPkt[0] = MvsPacketReader.UPDATE_QUANTIZATION;
        quant.applyUpdate(qPkt, 129);
        long missesBefore = cache.renderCacheMisses();
        cache.loadAndRender(1, quant, scratch, tile);
        assertEquals(missesBefore + 1, cache.renderCacheMisses());
        assertEquals(MvsTables.packArgb(133, 133, 133), tile[0]); // 128 + 5*8/8 = 133
        assertNotEquals(MvsTables.packArgb(138, 138, 138), tile[0]);

        // Bounded memory: ~6.14 MiB coeff + ~4.13 MiB render = ~10.27 MiB (< 11 MiB)
        assertTrue(cache.estimatedBytes() < 11L * 1024L * 1024L);
    }
}
