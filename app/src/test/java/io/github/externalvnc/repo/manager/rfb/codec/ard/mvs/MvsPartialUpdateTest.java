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
import static io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsFullUpdateAndCacheTest.buildFullPacket;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import java.util.Arrays;
import org.junit.Test;

/** Unit tests for MVS Partial Update (0x01) covering UT-22..UT-34. */
public class MvsPartialUpdateTest {
    private static final String EOB = "1010";
    private static final int GRAY = MvsTables.packArgb(148, 148, 148);
    private static final int REDDISH = MvsTables.packArgb(151, 147, 148);

    static byte[] buildPartialPacket(int crLimit, int cbLimit, byte[] body) {
        byte[] out = new byte[3 + body.length];
        out[0] = MvsPacketReader.UPDATE_PARTIAL;
        out[1] = (byte) crLimit;
        out[2] = (byte) cbLimit;
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    @Test
    public void partialDctAlwaysDecodesAgainstFullBaselineAndNeverOverwritesIt() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(16, 8);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(16, 8);
        MvsTileCache cache = new MvsTileCache();
        MvsDecoderState state = new MvsDecoderState();
        MvsFullUpdateDecoder full = new MvsFullUpdateDecoder();
        MvsPartialUpdateDecoder partial = new MvsPartialUpdateDecoder();

        // Full update with Y DC = 10, Y AC[1] = +2, tile 1 repeats
        byte[] fullAc = buildFullPacket(15, 25,
                bits("0", "101 1 0000", markerBits("m")),
                bits("0 0 0", "00", "00", "1110 010 1", "0 10", "0 01 0", "1", markerBits("m")));
        full.decode(fullAc, fullAc.length, 0, 0, 16, 8, fb, quant, baseline, cache);
        int[] fullTile0 = extractTile(fb, 0, 0);

        // Partial 1: step Y AC[1] up by 1 (relative to Full) -> pixels change & cache slot 1 written
        byte[] step1 = buildPartialPacket(14, 19,
                bits("01", "000001", "1", "0", EOB, "0", EOB, "00", markerBits("mvs")));
        MvsPartialUpdateDecoder.Outcome out1 =
                partial.decode(step1, step1.length, 0, 0, 16, 8, fb, quant, baseline, cache, state);
        assertEquals(2, out1.totalTiles());
        assertEquals(1, out1.changedTiles());
        assertEquals(1, out1.dctTiles());
        assertEquals(64L, out1.changedPixels());
        assertEquals(1, out1.dirtyRects().size());
        assertEquals(new DecodeResult.DirtyRect(0, 0, 8, 8), out1.dirtyRects().get(0));
        int[] steppedTile0 = extractTile(fb, 0, 0);
        assertFalse(Arrays.equals(fullTile0, steppedTile0));
        assertEquals(1, cache.populatedSlots());

        // Partial 2: delta 0 (relative to Full, NOT Partial 1!) -> MUST restore exact Full pixels!
        byte[] step0 = buildPartialPacket(14, 19,
                bits("01", "000001", "0", "0", EOB, "0", EOB, "00", markerBits("mvs")));
        partial.decode(step0, step0.length, 0, 0, 16, 8, fb, quant, baseline, cache, state);
        assertArrayEquals(fullTile0, extractTile(fb, 0, 0));
        assertEquals(2, cache.populatedSlots());

        // Partial 3: load cache slot 1 into tile 1 -> matches steppedTile0, then cache next -> matches fullTile0
        byte[] load1 = buildPartialPacket(14, 19,
                bits("00", "11 0 0000000000000001", markerBits("mvs")));
        partial.decode(load1, load1.length, 0, 0, 16, 8, fb, quant, baseline, cache, state);
        assertArrayEquals(steppedTile0, extractTile(fb, 8, 0));

        byte[] loadNext = buildPartialPacket(14, 19,
                bits("00", "11 1", markerBits("mvs")));
        partial.decode(loadNext, loadNext.length, 0, 0, 16, 8, fb, quant, baseline, cache, state);
        assertArrayEquals(fullTile0, extractTile(fb, 8, 0));
    }

    @Test
    public void partialDctHandlesLowThresholdPhase1AndPhase2AndNegativeBaseline() throws Exception {
        // threshold1 = 4 (< 15): phase 1 uses 3-bit deltas (pos 1..3), phase 2 uses 4-bit deltas (pos 4..end)
        FramebufferState fb = new FramebufferState();
        fb.resize(8, 8);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(8, 8);
        MvsTileCache cache = new MvsTileCache();
        MvsDecoderState state = new MvsDecoderState();
        MvsFullUpdateDecoder full = new MvsFullUpdateDecoder();
        MvsPartialUpdateDecoder partial = new MvsPartialUpdateDecoder();

        // Full DCT: threshold1=4, Y DC=10, Y AC[1]=+8 (0 10), Y AC[2]=-8 (0 11), pos 3..63 = 0 (EOB)
        byte[] fullLowT = buildFullPacket(4, 25,
                bits("0", "101 0", markerBits("m")),
                bits("0 0 0", "00", "00", "1110 010 1", "0 10", "0 11", "0 01 0", markerBits("m")));
        full.decode(fullLowT, fullLowT.length, 0, 0, 8, 8, fb, quant, baseline, cache);
        MvsTileBaseline.PhaseSlab slab = baseline.findSlabFor(0, 0);
        assertEquals(4, slab.threshold(0));
        assertEquals(8, slab.yCoeffs()[1]);
        assertEquals(-8, slab.yCoeffs()[2]);
        assertEquals(0, slab.yCoeffs()[3]);
        assertEquals(0, slab.yCoeffs()[4]);

        // Partial DCT with acCount = 4 (positions 1..4):
        // pos 1 (prev=+8): 3-bit delta=3 -> +11
        // pos 2 (prev=-8): 3-bit delta=2 -> -10 (negative moves away from zero!)
        // pos 3 (prev=0): DC Rice = +1 ("0 1 0")
        // pos 4 (pos >= threshold=4, prev=0): DC Rice = -1 ("0 1 1")
        // Cr DC baseline=0 -> "1 0" (+1), Cr AC = EOB
        // Cb DC baseline=0 -> "1 1" (-1), Cb AC = EOB
        byte[] pLowT = buildPartialPacket(14, 19,
                bits("01", "000100",
                        "011", "010", "0 1 0", "0 1 1",
                        "1 0", EOB,
                        "1 1", EOB,
                        markerBits("mvs")));
        MvsPartialUpdateDecoder.Outcome out =
                partial.decode(pLowT, pLowT.length, 0, 0, 8, 8, fb, quant, baseline, cache, state);
        assertEquals(1, out.changedTiles());

        // Verify exact coefficients landed in cache slot 1 by rendering directly from cache
        short[] verify = new short[192];
        int[] expectedTile = new int[64];
        verify[0] = 10;
        verify[1] = 11;
        verify[2] = -10;
        verify[3] = 1;
        verify[4] = -1;
        verify[MvsQuantizationTables.CR_OFFSET] = 1;
        verify[MvsQuantizationTables.CB_OFFSET] = -1;
        quant.dequantizeAndRender(verify, expectedTile);
        assertArrayEquals(expectedTile, extractTile(fb, 0, 0));

        // Baseline must remain untouched!
        assertEquals(8, slab.yCoeffs()[1]);
        assertEquals(-8, slab.yCoeffs()[2]);
    }

    @Test
    public void partialSkipReturnsZeroChangedAndDoesNotMarkInvalidTilesValid() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(16, 8);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(16, 8);
        MvsTileCache cache = new MvsTileCache();
        MvsDecoderState state = new MvsDecoderState();
        MvsPartialUpdateDecoder partial = new MvsPartialUpdateDecoder();

        // All-Skip partial on completely empty framebuffer: 0 changed, nothing marked valid!
        byte[] allSkip = buildPartialPacket(14, 19, bits("00", "00", markerBits("mvs")));
        MvsPartialUpdateDecoder.Outcome out =
                partial.decode(allSkip, allSkip.length, 0, 0, 16, 8, fb, quant, baseline, cache, state);
        assertEquals(0, out.changedTiles());
        assertEquals(0L, out.changedPixels());
        assertTrue(out.dirtyRects().isEmpty());
        assertFalse(fb.isValid(0, 0, 8, 8));
        assertFalse(fb.isValid(8, 0, 8, 8));
    }

    @Test
    public void partialMatchCopiesLivePixelsAndRejectsMissingBaselineOrInvalidRef() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(16, 8);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(16, 8);
        MvsTileCache cache = new MvsTileCache();
        MvsDecoderState state = new MvsDecoderState();
        MvsFullUpdateDecoder full = new MvsFullUpdateDecoder();
        MvsPartialUpdateDecoder partial = new MvsPartialUpdateDecoder();

        // Partial DCT before any Full Update -> throws DecodeException and increments baselineMissing
        byte[] crUp = buildPartialPacket(14, 19,
                bits("01", "000000", "1 0", EOB, "0", EOB, "00", markerBits("mvs")));
        assertThrows(DecodeException.class,
                () -> partial.decode(crUp, crUp.length, 0, 0, 16, 8, fb, quant, baseline, cache, state));
        assertEquals(1, state.snapshot(cache, baseline, quant, new MvsPacketReader()).baselineMissing());

        // Full Update: tile 0 = DCT (GRAY), tile 1 = Match Prev (copies tile 0)
        byte[] fullWithMatch = buildFullPacket(15, 25,
                bits("0", "101 0", "001 0", markerBits("m")),
                bits("0 0 0", "00", "00", "1110 010 1", "0 01 0", markerBits("m")));
        full.decode(fullWithMatch, fullWithMatch.length, 0, 0, 16, 8, fb, quant, baseline, cache);
        assertEquals(GRAY, fb.pixels()[0]);
        assertEquals(GRAY, fb.pixels()[8]);

        // Partial Update: tile 0 = Partial DCT (REDDISH), tile 1 = Partial Match (copies tile 0 -> REDDISH!)
        byte[] partialDctAndMatch = buildPartialPacket(14, 19,
                bits("01", "000000", "1 0", EOB, "0", EOB, "10", markerBits("mvs")));
        MvsPartialUpdateDecoder.Outcome out = partial.decode(
                partialDctAndMatch, partialDctAndMatch.length, 0, 0, 16, 8, fb, quant, baseline, cache, state);
        assertEquals(2, out.changedTiles());
        // Adjacent changed tiles on row 0 merge into a single 16x8 dirty strip!
        assertEquals(1, out.dirtyRects().size());
        assertEquals(new DecodeResult.DirtyRect(0, 0, 16, 8), out.dirtyRects().get(0));
        assertEquals(REDDISH, fb.pixels()[0]);
        assertEquals(REDDISH, fb.pixels()[8]);

        // Stale Match guard: smaller Full Update overwrites ONLY tile 0 -> bumps frameSeq[0] != frameSeq[1]
        byte[] subFull = buildFullPacket(15, 25,
                bits("0", "000 0", markerBits("m")), // tile 0 = white
                bits(markerBits("m")));
        full.decode(subFull, subFull.length, 0, 0, 8, 8, fb, quant, baseline, cache);
        assertEquals(0xffffffff, fb.pixels()[0]);
        // Partial Match on tile 1 sees frameSeq mismatch -> skips copy safely, tile 1 remains REDDISH
        byte[] staleMatch = buildPartialPacket(14, 19, bits("00", "10", markerBits("mvs")));
        MvsPartialUpdateDecoder.Outcome staleOut = partial.decode(
                staleMatch, staleMatch.length, 0, 0, 16, 8, fb, quant, baseline, cache, state);
        assertEquals(0, staleOut.changedTiles());
        assertEquals(REDDISH, fb.pixels()[8]);
    }

    @Test
    public void partialDirtyStripOverflowCollapsesToBoundingBoxWhilePreservingSkipValidity() throws Exception {
        // 16 tiles wide x 10 tiles high = 160 tiles; alternating Skip/Cache creates 80 disjoint strips (> 64!)
        int w = 128, h = 80;
        FramebufferState fb = new FramebufferState();
        fb.resize(w, h);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(w, h);
        MvsTileCache cache = new MvsTileCache();
        byte[] slot1 = new byte[MvsTileCache.ENTRY_SIZE];
        slot1[0] = 10;
        cache.insert(slot1);
        MvsDecoderState state = new MvsDecoderState();
        MvsPartialUpdateDecoder partial = new MvsPartialUpdateDecoder();

        StringBuilder sb = new StringBuilder();
        for (int row = 0; row < 10; row++) {
            for (int col = 0; col < 16; col++) {
                if ((col & 1) == 0) {
                    sb.append("11 0 0000000000000001"); // Cache slot 1 (changed)
                } else {
                    sb.append("00"); // Skip (unchanged, MUST NOT be marked valid!)
                }
            }
        }
        sb.append(markerBits("mvs"));
        byte[] pkt = buildPartialPacket(14, 19, bits(sb.toString()));

        MvsPartialUpdateDecoder.Outcome out =
                partial.decode(pkt, pkt.length, 0, 0, w, h, fb, quant, baseline, cache, state);
        assertEquals(80, out.changedTiles());
        // >64 strips collapses returned render patch list to 1 bounding box covering cols 0..14 (x=0..120)
        assertEquals(1, out.dirtyRects().size());
        assertEquals(new DecodeResult.DirtyRect(0, 0, 120, 80), out.dirtyRects().get(0));
        // FrameCoverage MUST ONLY mark even columns valid — odd Skip columns remain INVALID!
        assertTrue(fb.isValid(0, 0, 8, 8));
        assertFalse(fb.isValid(8, 0, 8, 8));
        assertTrue(fb.isValid(16, 0, 8, 8));
        assertFalse(fb.isValid(120, 0, 8, 8));
        assertFalse(fb.isComplete());
    }

    @Test
    public void partialStrictlyRejectsBadEndMarkerAndInvalidCacheSlot() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(16, 8);
        MvsQuantizationTables quant = new MvsQuantizationTables();
        MvsTileBaseline baseline = new MvsTileBaseline();
        baseline.ensureFramebufferSize(16, 8);
        MvsTileCache cache = new MvsTileCache();
        MvsDecoderState state = new MvsDecoderState();
        MvsPartialUpdateDecoder partial = new MvsPartialUpdateDecoder();

        // Wrong end marker ("mvx")
        byte[] badMarker = buildPartialPacket(14, 19, bits("00", "00", markerBits("mvx")));
        assertThrows(DecodeException.class,
                () -> partial.decode(badMarker, badMarker.length, 0, 0, 16, 8, fb, quant, baseline, cache, state));

        // Unwritten cache slot 1
        byte[] badCache = buildPartialPacket(14, 19, bits("00", "11 0 0000000000000001", markerBits("mvs")));
        assertThrows(DecodeException.class,
                () -> partial.decode(badCache, badCache.length, 0, 0, 16, 8, fb, quant, baseline, cache, state));
        assertEquals(1, cache.invalidCacheRefs());
        assertNotEquals(GRAY, fb.pixels()[8]);
    }

    private static int[] extractTile(FramebufferState fb, int tx, int ty) {
        int[] out = new int[64];
        int[] pixels = fb.pixels();
        int w = fb.width();
        for (int r = 0; r < 8; r++) {
            System.arraycopy(pixels, (ty + r) * w + tx, out, r * 8, 8);
        }
        return out;
    }
}
