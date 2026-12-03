/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD MVS wire format specifications
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import static io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsCoreComponentsTest.bits;
import static io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsCoreComponentsTest.markerBits;
import static io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsFullUpdateAndCacheTest.buildFullPacket;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import org.junit.Test;

/**
 * Bounded deterministic fuzz tests for ArdMvsDecoder (IT-20).
 * Verifies malformed packets never trigger unchecked exceptions, OOM or runaway loops.
 */
public class MvsFuzzTest {

    @Test
    public void fuzzRandomAndAdversarialPayloadsAlwaysThrowStructuredExceptions() throws Exception {
        Random rng = new Random(0x0014_5653L);
        FramebufferState fb = new FramebufferState();
        fb.resize(64, 48);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB888_LE, fb, System::nanoTime, true);

        byte[] validFull = buildFullPacket(15, 25,
                bits("0", "101 1 1111 00011111", markerBits("m")), // 31 + 17 = 48 tiles (8x6)
                buildValid48DctBody());

        long deadlineNs = System.nanoTime() + 10_000_000_000L;
        int iterations = 1200;

        for (int i = 0; i < iterations; i++) {
            assertTrue("Fuzz test exceeded time budget", System.nanoTime() < deadlineNs);
            try (ArdMvsDecoder decoder = new ArdMvsDecoder()) {
                // On even iterations, first establish a valid baseline so Partial DCT/Match/Cache paths get fuzzed deeply
                if ((i & 1) == 0) {
                    decodeFramed(decoder, ctx, 0, 0, 64, 48, validFull);
                }

                byte[] wire;
                int x = 0, y = 0, w = 64, h = 48;
                int kind = i % 10;
                switch (kind) {
                    case 0 -> { // Random declared PayloadLength (including 0, huge, 0xFFFFFFFF)
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        DataOutputStream dos = new DataOutputStream(baos);
                        int badLen = switch (rng.nextInt(4)) {
                            case 0 -> 0;
                            case 1 -> 0x7fffffff;
                            case 2 -> -1;
                            default -> MvsPacketReader.MAX_PAYLOAD_CAP + 1;
                        };
                        dos.writeInt(badLen);
                        dos.write(new byte[rng.nextInt(16)]);
                        wire = baos.toByteArray();
                    }
                    case 1 -> { // Truncated Full Update (random prefix of valid Full Update)
                        int cut = rng.nextInt(Math.max(1, validFull.length - 1));
                        wire = frame(Arrays.copyOf(validFull, cut));
                    }
                    case 2 -> { // Full Update with all-ones runaway Rice / RLE payload
                        byte[] ones = new byte[64 + rng.nextInt(256)];
                        Arrays.fill(ones, (byte) 0xff);
                        ones[0] = MvsPacketReader.UPDATE_FULL;
                        ones[1] = (byte) rng.nextInt(32);
                        ones[2] = (byte) rng.nextInt(32);
                        int bo = 6 + rng.nextInt(Math.max(1, ones.length - 6));
                        ones[3] = (byte) ((bo >>> 16) & 0xff);
                        ones[4] = (byte) ((bo >>> 8) & 0xff);
                        ones[5] = (byte) (bo & 0xff);
                        wire = frame(ones);
                    }
                    case 3 -> { // Random Partial Update (tests Skip, Partial DCT, Match, Cache, Huffman, markers)
                        byte[] partial = new byte[6 + rng.nextInt(300)];
                        rng.nextBytes(partial);
                        partial[0] = MvsPacketReader.UPDATE_PARTIAL;
                        partial[1] = (byte) rng.nextInt(96);
                        partial[2] = (byte) rng.nextInt(96);
                        wire = frame(partial);
                    }
                    case 4 -> { // Random Full Update with valid bodyOffset and random header/body
                        byte[] full = new byte[10 + rng.nextInt(300)];
                        rng.nextBytes(full);
                        full[0] = MvsPacketReader.UPDATE_FULL;
                        full[1] = (byte) rng.nextInt(64);
                        full[2] = (byte) rng.nextInt(64);
                        int bo = 6 + rng.nextInt(full.length - 6);
                        full[3] = (byte) ((bo >>> 16) & 0xff);
                        full[4] = (byte) ((bo >>> 8) & 0xff);
                        full[5] = (byte) (bo & 0xff);
                        wire = frame(full);
                    }
                    case 5 -> { // Malformed Quantization Update lengths
                        int len = rng.nextBoolean() ? 128 : (rng.nextBoolean() ? 130 : rng.nextInt(256));
                        byte[] q = new byte[Math.max(1, len)];
                        rng.nextBytes(q);
                        q[0] = MvsPacketReader.UPDATE_QUANTIZATION;
                        w = 0; h = 0;
                        wire = frame(q);
                    }
                    case 6 -> { // Random out-of-bounds or zero-size pixel rects
                        x = rng.nextInt(128);
                        y = rng.nextInt(96);
                        w = rng.nextInt(96);
                        h = rng.nextInt(96);
                        byte[] payload = new byte[16];
                        rng.nextBytes(payload);
                        payload[0] = (byte) (rng.nextBoolean()
                                ? MvsPacketReader.UPDATE_FULL : MvsPacketReader.UPDATE_PARTIAL);
                        wire = frame(payload);
                    }
                    case 7 -> { // Bit-flipped valid Full Update
                        byte[] mutated = validFull.clone();
                        int pos = rng.nextInt(mutated.length);
                        mutated[pos] ^= (byte) (1 << rng.nextInt(8));
                        wire = frame(mutated);
                    }
                    case 8 -> { // Unknown UpdateType
                        byte[] unk = new byte[16 + rng.nextInt(32)];
                        rng.nextBytes(unk);
                        unk[0] = (byte) (3 + rng.nextInt(250));
                        wire = frame(unk);
                    }
                    default -> { // Truncated wire stream (declared length > actual bytes on stream)
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        DataOutputStream dos = new DataOutputStream(baos);
                        int declared = 20 + rng.nextInt(200);
                        dos.writeInt(declared);
                        byte[] shortBody = new byte[rng.nextInt(declared)];
                        rng.nextBytes(shortBody);
                        if (shortBody.length > 0) shortBody[0] = MvsPacketReader.UPDATE_PARTIAL;
                        dos.write(shortBody);
                        wire = baos.toByteArray();
                    }
                }

                try {
                    decoder.decode(new DataInputStream(new ByteArrayInputStream(wire)),
                            new RectangleHeader(x, y, w, h, EncodingId.ARD_MVS), ctx);
                } catch (DecodeException | EOFException expected) {
                    // Expected structured failure
                } catch (Throwable unexpected) {
                    fail("Unexpected throwable on fuzz iteration " + i + " (kind=" + kind + "): " + unexpected);
                }
            }
        }
    }

    private static byte[] buildValid48DctBody() {
        StringBuilder sb = new StringBuilder();
        sb.append("0 0 0 00 00 1110 010 1 0 01 0"); // tile 0 DCT
        for (int i = 1; i < 48; i++) sb.append('1'); // tiles 1..47 repeat
        sb.append(markerBits("m"));
        return bits(sb.toString());
    }

    private static byte[] frame(byte[] payload) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(payload.length + 4);
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeInt(payload.length);
        dos.write(payload);
        return baos.toByteArray();
    }

    private static void decodeFramed(ArdMvsDecoder decoder, DecodeContext ctx,
                                     int x, int y, int w, int h, byte[] payload) throws IOException {
        decoder.decode(new DataInputStream(new ByteArrayInputStream(frame(payload))),
                new RectangleHeader(x, y, w, h, EncodingId.ARD_MVS), ctx);
    }
}
