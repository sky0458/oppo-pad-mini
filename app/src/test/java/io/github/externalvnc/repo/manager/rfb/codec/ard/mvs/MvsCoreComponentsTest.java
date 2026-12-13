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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;
import org.junit.Test;

/** Unit tests for MVS core components (UT-01 through UT-12). */
public class MvsCoreComponentsTest {

    static byte[] bits(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c == '0' || c == '1') sb.append(c);
            }
        }
        int len = (sb.length() + 7) / 8;
        byte[] out = new byte[len];
        for (int i = 0; i < sb.length(); i++) {
            if (sb.charAt(i) == '1') {
                out[i >> 3] |= (byte) (0x80 >>> (i & 7));
            }
        }
        return out;
    }

    static String markerBits(String text) {
        StringBuilder sb = new StringBuilder(text.length() * 8);
        for (int i = 0; i < text.length(); i++) {
            int b = text.charAt(i) & 0xff;
            for (int bit = 7; bit >= 0; bit--) {
                sb.append(((b >>> bit) & 1) == 1 ? '1' : '0');
            }
        }
        return sb.toString();
    }

    @Test
    public void bitstreamReadsMsbFirstAndEnforcesMarkersAndPadding() throws Exception {
        byte[] data = new byte[]{(byte) 0b10110100, (byte) 0b01101101, 0x00, 0x00};
        MvsBitStream bs = new MvsBitStream(data, 0, data.length);
        assertEquals(32, bs.remainingBits());
        assertEquals(1, bs.readBit());
        assertEquals(0b011, bs.readBits(3));
        assertEquals(0b0100, bs.readBits(4));
        // Unaligned vs aligned 'm' (0x6d) followed by 2 zero alignment bytes
        bs.verifyEndMarker(0x6d, "header");
        assertEquals(0, bs.remainingBits());

        // Unaligned "mvs" with 3 zero pad bits and 3 trailing 0x00 alignment bytes
        byte[] rawMvs = bits("10101", markerBits("mvs"));
        byte[] padded = Arrays.copyOf(rawMvs, rawMvs.length + 3);
        MvsBitStream bs2 = new MvsBitStream(padded, 0, padded.length);
        assertEquals(0b10101, bs2.readBits(5));
        bs2.verifyEndMarker3(0x6d, 0x76, 0x73, "partial");

        // Rejects 4 trailing 0x00 alignment bytes (> 3)
        byte[] overPadded = Arrays.copyOf(rawMvs, rawMvs.length + 4);
        MvsBitStream bs3 = new MvsBitStream(overPadded, 0, overPadded.length);
        bs3.readBits(5);
        DecodeException tooMany = assertThrows(DecodeException.class,
                () -> bs3.verifyEndMarker3(0x6d, 0x76, 0x73, "partial"));
        assertEquals(DecodeException.Reason.INVALID_DATA, tooMany.reason());

        // Rejects non-zero trailing padding bit inside the final marker byte
        byte[] badPadBit = bits("1", markerBits("m"), "0000001");
        MvsBitStream bs4 = new MvsBitStream(badPadBit, 0, badPadBit.length);
        bs4.readBit();
        assertThrows(DecodeException.class, () -> bs4.verifyEndMarker(0x6d, "header"));

        // Rejects non-zero trailing alignment byte
        byte[] badAlign = new byte[]{0x6d, 0x00, 0x01};
        MvsBitStream bs5 = new MvsBitStream(badAlign, 0, badAlign.length);
        assertThrows(DecodeException.class, () -> bs5.verifyEndMarker(0x6d, "body"));

        // Rejects EOF
        MvsBitStream bs6 = new MvsBitStream(new byte[]{0x55}, 0, 1);
        assertEquals(0x55, bs6.readByte());
        DecodeException eof = assertThrows(DecodeException.class, bs6::readBit);
        assertEquals(DecodeException.Reason.TRUNCATED_STREAM, eof.reason());
    }

    @Test
    public void fastTileTypeReadMatchesTheGeneralReadAtEveryBitOffset() throws Exception {
        byte[] packet = {(byte) 0x7b, (byte) 0x8d, (byte) 0xb0, (byte) 0xff};
        for (int bit = 0; bit < 15; bit++) {
            MvsBitStream reference = new MvsBitStream(packet, 1, 2);
            MvsBitStream fast = new MvsBitStream(packet, 1, 2);
            reference.readBits(bit);
            fast.readBits(bit);
            assertEquals(reference.readBits(2), fast.readTileType());
            assertEquals(reference.remainingBits(), fast.remainingBits());
        }
        MvsBitStream lastBit = new MvsBitStream(packet, 1, 1);
        lastBit.readBits(7);
        assertEquals(DecodeException.Reason.TRUNCATED_STREAM,
                assertThrows(DecodeException.class, lastBit::readTileType).reason());
        lastBit.readBit();
        assertEquals(DecodeException.Reason.TRUNCATED_STREAM,
                assertThrows(DecodeException.class, lastBit::readTileType).reason());
    }

    @Test
    public void reservoirMatchesIndependentBitLoopAtEveryWidthAndTruncation() throws Exception {
        byte[] data = new byte[19];
        new java.util.Random(190).nextBytes(data);
        for (int length = 1; length <= 17; length++) {
            for (int offset = 0; offset < length * 8; offset++) {
                for (int width = 0; width <= 31; width++) {
                    var bs = new MvsBitStream(data, 1, length);
                    for (int k = 0; k < offset; k++) bs.readBit();
                    int remaining = length * 8 - offset;
                    final int count = width;
                    if (width > remaining) {
                        assertEquals(DecodeException.Reason.TRUNCATED_STREAM,
                                assertThrows(DecodeException.class, () -> bs.readBits(count)).reason());
                        assertEquals(remaining, bs.remainingBits());
                    } else {
                        int expected = 0;
                        for (int k = offset; k < offset + width; k++) {
                            expected = (expected << 1) | ((data[1 + k / 8] >>> (7 - k % 8)) & 1);
                        }
                        assertEquals(expected, bs.peekBits(width));
                        assertEquals(remaining, bs.remainingBits());
                        assertEquals(expected, bs.readBits(width));
                        assertEquals(remaining - width, bs.remainingBits());
                    }
                }
            }
        }
    }

    @Test
    public void unaryPrefixSpanningRefillsPreservesTerminatorAndLimits() throws Exception {
        byte[] data = new byte[10];
        Arrays.fill(data, (byte) 0xff);
        data[8] = (byte) 0x80;
        var bs = new MvsBitStream(data, 0, data.length);
        assertEquals(65, bs.readLeadingOnes(100));
        assertEquals(14, bs.remainingBits());
        assertEquals(0, bs.readBits(6));
        assertEquals(255, bs.readByte());
        var over = new MvsBitStream(data, 0, data.length);
        assertEquals(DecodeException.Reason.INVALID_DATA,
                assertThrows(DecodeException.class, () -> over.readLeadingOnes(64)).reason());
        var truncated = new MvsBitStream(data, 0, 8);
        assertEquals(DecodeException.Reason.TRUNCATED_STREAM,
                assertThrows(DecodeException.class, () -> truncated.readLeadingOnes(100)).reason());
    }

    @Test
    public void dcAndAcRiceDecodingMatchesReferenceSpec() throws Exception {
        // DC Rice: 0, +1, -1, +2, -3, +4, -7, +8, -10
        MvsBitStream bs = new MvsBitStream(bits(
                "0 0",            // 0
                "0 1 0",          // +1
                "0 1 1",          // -1
                "10 0 0",         // +2
                "10 1 1",         // -3
                "110 00 0",       // +4
                "110 11 1",       // -7
                "1110 000 0",     // N=3: (24|0)-16 = +8
                "1110 010 1"      // N=3: (24|2)-16 = -10 (same as test.mvs.js)
        ), 0, 6);
        assertEquals(0, MvsRiceDecoder.decodeDCRice(bs));
        assertEquals(1, MvsRiceDecoder.decodeDCRice(bs));
        assertEquals(-1, MvsRiceDecoder.decodeDCRice(bs));
        assertEquals(2, MvsRiceDecoder.decodeDCRice(bs));
        assertEquals(-3, MvsRiceDecoder.decodeDCRice(bs));
        assertEquals(4, MvsRiceDecoder.decodeDCRice(bs));
        assertEquals(-7, MvsRiceDecoder.decodeDCRice(bs));
        assertEquals(8, MvsRiceDecoder.decodeDCRice(bs));
        assertEquals(-10, MvsRiceDecoder.decodeDCRice(bs));

        // AC Rice Near-DC (pos 1..5): N=0..3 (k=2), N=4 (k=3)
        byte[] nearBytes = bits(
                "0 00 0",       // 2+0+0 = +2
                "1110 11 1",    // N=3: 2+12+3 = -17
                "11110 000 0",  // N=4: 18+0+0 = +18
                "111110 111 1"  // N=5: 18+8+7 = -33
        );
        MvsBitStream nearBs = new MvsBitStream(nearBytes, 0, nearBytes.length);
        assertEquals(2, MvsRiceDecoder.decodeACRiceNearDC(nearBs));
        assertEquals(-17, MvsRiceDecoder.decodeACRiceNearDC(nearBs));
        assertEquals(18, MvsRiceDecoder.decodeACRiceNearDC(nearBs));
        assertEquals(-33, MvsRiceDecoder.decodeACRiceNearDC(nearBs));

        // AC Rice Standard (pos 6..63): N=0 (k=1), N=1 (k=2), N=2 (k=3)
        byte[] stdBytes = bits(
                "0 0 0",      // +2
                "0 1 1",      // -3
                "10 00 0",    // +4
                "10 11 1",    // -7
                "110 000 0",  // (16|0)-8 = +8
                "110 111 1"   // (16|7)-8 = -15
        );
        MvsBitStream stdBs = new MvsBitStream(stdBytes, 0, stdBytes.length);
        assertEquals(2, MvsRiceDecoder.decodeACRiceStandard(stdBs));
        assertEquals(-3, MvsRiceDecoder.decodeACRiceStandard(stdBs));
        assertEquals(4, MvsRiceDecoder.decodeACRiceStandard(stdBs));
        assertEquals(-7, MvsRiceDecoder.decodeACRiceStandard(stdBs));
        assertEquals(8, MvsRiceDecoder.decodeACRiceStandard(stdBs));
        assertEquals(-15, MvsRiceDecoder.decodeACRiceStandard(stdBs));
    }

    @Test
    public void quantStepAndAcSpecialCodesCoverAllBranches() throws Exception {
        // Boundary checks for getQuantStep
        assertEquals(2, MvsRiceDecoder.getQuantStep(1, 15));
        assertEquals(2, MvsRiceDecoder.getQuantStep(5, 15));
        assertEquals(8, MvsRiceDecoder.getQuantStep(1, 14));
        assertEquals(16, MvsRiceDecoder.getQuantStep(5, 5));
        assertEquals(2, MvsRiceDecoder.getQuantStep(6, 15));
        assertEquals(8, MvsRiceDecoder.getQuantStep(15, 15));
        assertEquals(8, MvsRiceDecoder.getQuantStep(6, 14));
        assertEquals(16, MvsRiceDecoder.getQuantStep(14, 14));

        byte[] acBytes = bits(
                "0 00",              // explicit zero
                "0 10",              // +step
                "0 11",              // -step
                "0 01 1 00",         // skip 3
                "0 01 1 10",         // skip 5
                "0 01 1 11 111 010", // extended skip: 6 + 7 + 2 = 15
                "1 0 00 0",          // Rice near-DC (+2) * step(2) = +4
                "0 01 0"             // EOB
        );
        MvsBitStream bs = new MvsBitStream(acBytes, 0, acBytes.length);
        MvsRiceDecoder.AcResult res = new MvsRiceDecoder.AcResult();

        MvsRiceDecoder.decodeACCoefficient(bs, 1, 15, res);
        assertFalse(res.eob);
        assertEquals(0, res.skip);
        assertEquals(0, res.value);

        MvsRiceDecoder.decodeACCoefficient(bs, 1, 15, res);
        assertEquals(2, res.value);

        MvsRiceDecoder.decodeACCoefficient(bs, 6, 14, res);
        assertEquals(-8, res.value);

        MvsRiceDecoder.decodeACCoefficient(bs, 2, 15, res);
        assertEquals(3, res.skip);

        MvsRiceDecoder.decodeACCoefficient(bs, 2, 15, res);
        assertEquals(5, res.skip);

        MvsRiceDecoder.decodeACCoefficient(bs, 10, 15, res);
        assertEquals(15, res.skip);

        MvsRiceDecoder.decodeACCoefficient(bs, 1, 15, res);
        assertEquals(4, res.value);

        MvsRiceDecoder.decodeACCoefficient(bs, 2, 15, res);
        assertTrue(res.eob);
    }

    @Test
    public void huffmanK5DecodesRunsZrlCategoriesAndRejectsInvalidCode() throws Exception {
        // JPEG K.5 codes:
        // 0x01 (run=0, bits=1) -> '00'
        // 0x11 (run=1, bits=1) -> '1100'
        // 0xF0 (ZRL, 16 zeros) -> '11111111001' (11 bits)
        // 0x02 (run=0, bits=2) -> '01'
        // 0x00 (EOB)           -> '1010'
        byte[] stream = bits(
                "00 1",            // pos 1 = +1 (k=0 -> k=1)
                "1100 0",          // skip 1, pos 3 = -1 (k=1+1=2 -> pos 3, k=3)
                "11111111001",     // ZRL: k += 16 -> k=19
                "01 01",           // pos 20 = -2 (2-bit raw=01 < 2 -> 1 - 4 + 1 = -2)
                "1010"             // EOB
        );
        short[] coeffs = new short[192];
        MvsBitStream bs = new MvsBitStream(stream, 0, stream.length);
        assertEquals(20, MvsHuffmanDecoder.decodeHuffmanAC(bs, coeffs, 128, 30));
        assertEquals(1, coeffs[128 + 1]);
        assertEquals(0, coeffs[128 + 2]);
        assertEquals(-1, coeffs[128 + 3]);
        assertEquals(-2, coeffs[128 + 20]);

        // Run crossing limit still consumes value bits and clamps index > 63 to 63
        byte[] overshoot = bits("11111111001", "11111111001", "11111111001", "11111111001", "00 1");
        short[] c2 = new short[192];
        MvsBitStream bs2 = new MvsBitStream(overshoot, 0, overshoot.length);
        assertEquals(63, MvsHuffmanDecoder.decodeHuffmanAC(bs2, c2, 64, 65));
        assertEquals(1, c2[64 + 63]);

        byte[] eob = bits("1010");
        MvsBitStream empty = new MvsBitStream(eob, 0, eob.length);
        assertEquals(0, MvsHuffmanDecoder.decodeHuffmanAC(empty, new short[192], 64, 20));

        // 16 consecutive 1-bits is not a valid K.5 code -> DecodeException
        MvsBitStream invalid = new MvsBitStream(new byte[]{(byte) 0xff, (byte) 0xff}, 0, 2);
        DecodeException ex = assertThrows(DecodeException.class, () -> MvsHuffmanDecoder.decodeSymbol(invalid));
        assertEquals(DecodeException.Reason.INVALID_DATA, ex.reason());
    }

    @Test
    public void idctFlatMatchesFullIdct8x8AcrossFullDcRange() {
        MvsIdct idct = new MvsIdct();
        int[] block = new int[64];
        int[] samples = new int[64];
        for (int dc = -40000; dc <= 40000; dc++) {
            block[0] = dc;
            idct.idct8x8(block, samples);
            int flat = MvsIdct.idctFlat(dc);
            assertEquals("Mismatch at dc=" + dc + " [0]", flat, samples[0]);
            assertEquals("Mismatch at dc=" + dc + " [63]", flat, samples[63]);
        }
    }

    @Test
    public void quantizationAndRenderMatchesReferenceRgbAndChannelOrder() throws Exception {
        MvsQuantizationTables quant = new MvsQuantizationTables();
        assertEquals(1, quant.generation());

        // Y DC = 10, default lumaQuant[0]=16 -> 10*16/8 = +20 above 128 => [148, 148, 148]
        short[] coeffs = new short[192];
        int[] tile = new int[64];
        coeffs[0] = 10;
        quant.dequantizeAndRender(coeffs, tile);
        assertEquals(0xff949494, tile[0]);
        assertEquals(0xff949494, tile[63]);

        // Cr DC = 1 -> reddish [151, 147, 148] = 0xff979394 (matches test.mvs.js REDDISH)
        coeffs[MvsQuantizationTables.CR_OFFSET] = 1;
        quant.dequantizeAndRender(coeffs, tile);
        assertEquals(MvsTables.packArgb(151, 147, 148), tile[0]);

        // Quantization update (0x02) with all 8s -> Y DC 10 * 8 / 8 = 10 -> [138, 138, 138]
        byte[] packet = new byte[129];
        Arrays.fill(packet, (byte) 8);
        packet[0] = MvsPacketReader.UPDATE_QUANTIZATION;
        quant.applyUpdate(packet, 129);
        assertEquals(2, quant.generation());
        coeffs[MvsQuantizationTables.CR_OFFSET] = 0;
        quant.dequantizeAndRender(coeffs, tile);
        assertEquals(MvsTables.packArgb(138, 138, 138), tile[0]);

        // Invalid length rejected
        assertThrows(DecodeException.class, () -> quant.applyUpdate(new byte[128], 128));
    }

    @Test
    public void parserProvenPrefixesMatchFullRenderAcrossQuantizationAndReusedScratch() throws Exception {
        var reference = new MvsQuantizationTables();
        var candidate = new MvsQuantizationTables();
        var random = new java.util.Random(0x4f52ac81L);
        int[] bounds = {0, 1, 2, 14, 19, 31, 63};
        short[] coeffs = new short[192];
        int[] expected = new int[64];
        int[] actual = new int[64];
        for (int trial = 0; trial < 4096; trial++) {
            if (trial % 31 == 0) {
                byte[] packet = new byte[129];
                random.nextBytes(packet);
                packet[0] = MvsPacketReader.UPDATE_QUANTIZATION;
                reference.applyUpdate(packet, packet.length);
                candidate.applyUpdate(packet, packet.length);
            }
            Arrays.fill(coeffs, (short) 0);
            int yLast = bounds[trial % bounds.length];
            int cbLast = bounds[random.nextInt(bounds.length)];
            int crLast = trial % 2 == 0 ? 63 : random.nextInt(64);
            for (int plane = 0; plane < 3; plane++) {
                int last = plane == 0 ? yLast : plane == 1 ? cbLast : crLast;
                for (int i = 0; i <= last; i++) {
                    if (i == 0 || random.nextBoolean())
                        coeffs[plane * 64 + i] = (short) (random.nextInt(256) - 128);
                }
            }
            reference.dequantizeAndRender(coeffs, expected);
            candidate.dequantizeAndRenderPrefixes(coeffs, actual, yLast, cbLast, crLast);
            assertArrayEquals("trial " + trial, expected, actual);
        }
    }

    @Test
    public void packetReaderEnforcesBoundsTypesAndBufferTrimming() throws Exception {
        assertEquals(MvsPacketReader.MIN_PAYLOAD_CAP, MvsPacketReader.maxPayloadBytes(0, 0));
        assertEquals(MvsPacketReader.MIN_PAYLOAD_CAP, MvsPacketReader.maxPayloadBytes(16, 8));
        assertEquals(1920 * 1080 * 4 + MvsPacketReader.PAYLOAD_OVERHEAD,
                MvsPacketReader.maxPayloadBytes(1920, 1080));
        assertEquals(MvsPacketReader.MAX_PAYLOAD_CAP, MvsPacketReader.maxPayloadBytes(3840, 2160));

        MvsPacketReader reader = new MvsPacketReader();

        // Valid 129-byte quantization packet
        byte[] quantPayload = new byte[129];
        quantPayload[0] = MvsPacketReader.UPDATE_QUANTIZATION;
        MvsPacketReader.Packet pkt = reader.readPacket(
                frame(quantPayload), new RectangleHeader(0, 0, 0, 0, EncodingId.ARD_MVS));
        assertEquals(MvsPacketReader.UPDATE_QUANTIZATION, pkt.updateType());
        assertEquals(129, pkt.length());
        assertEquals(133L, pkt.wireBytes());

        // Zero length rejected
        DecodeException zeroEx = assertThrows(DecodeException.class,
                () -> reader.readPacket(frameWithLength(0, new byte[0]),
                        new RectangleHeader(0, 0, 16, 8, EncodingId.ARD_MVS)));
        assertEquals(DecodeException.Reason.INVALID_LENGTH, zeroEx.reason());

        // Exceeds dynamic cap rejected
        DecodeException bigEx = assertThrows(DecodeException.class,
                () -> reader.readPacket(frameWithLength(MvsPacketReader.MIN_PAYLOAD_CAP + 1, new byte[0]),
                        new RectangleHeader(0, 0, 16, 8, EncodingId.ARD_MVS)));
        assertEquals(DecodeException.Reason.INVALID_LENGTH, bigEx.reason());

        // Unknown update type rejected
        DecodeException unknownEx = assertThrows(DecodeException.class,
                () -> reader.readPacket(frame(new byte[]{0x03, 0, 0, 0, 0, 0, 0, 0}),
                        new RectangleHeader(0, 0, 16, 8, EncodingId.ARD_MVS)));
        assertEquals(DecodeException.Reason.INVALID_DATA, unknownEx.reason());

        // Truncated stream throws EOFException
        assertThrows(EOFException.class,
                () -> reader.readPacket(frameWithLength(129, new byte[]{0x02, 1, 2, 3}),
                        new RectangleHeader(0, 0, 0, 0, EncodingId.ARD_MVS)));

        // Large valid full update buffer shrinks back after trimAfterDecode()
        byte[] large = new byte[MvsPacketReader.RETAIN_BUFFER_LIMIT + 1024];
        large[0] = MvsPacketReader.UPDATE_FULL;
        reader.readPacket(frame(large), new RectangleHeader(0, 0, 1920, 1080, EncodingId.ARD_MVS));
        assertTrue(reader.retainedBufferBytes() > MvsPacketReader.RETAIN_BUFFER_LIMIT);
        reader.trimAfterDecode();
        assertEquals(0, reader.retainedBufferBytes());
    }

    private static DataInputStream frame(byte[] payload) throws IOException {
        return frameWithLength(payload.length, payload);
    }

    private static DataInputStream frameWithLength(int declaredLen, byte[] body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeInt(declaredLen);
        dos.write(body);
        return new DataInputStream(new ByteArrayInputStream(out.toByteArray()));
    }
}
