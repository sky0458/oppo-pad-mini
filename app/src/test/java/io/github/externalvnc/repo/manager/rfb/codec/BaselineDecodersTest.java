package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.util.Random;
import java.util.zip.Deflater;
import org.junit.Test;
import static org.junit.Assert.*;

/** Covers UT-08, UT-09, UT-10, UT-11, UT-12, UT-30 and UT-35 for extracted Raw/CopyRect/Zlib decoders. */
public class BaselineDecodersTest {
    private static int legacyDecodeRgb565(byte lo, byte hi) {
        int value = (lo & 255) | ((hi & 255) << 8);
        int r = (value >>> 11) & 31, g = (value >>> 5) & 63, b = value & 31;
        return 0xff000000 | (((r << 3) | (r >>> 2)) << 16)
                | (((g << 2) | (g >>> 4)) << 8) | ((b << 3) | (b >>> 2));
    }

    private static int legacyDecodeRgb888(byte b, byte g, byte r) {
        return 0xff000000 | ((r & 255) << 16) | ((g & 255) << 8) | (b & 255);
    }

    @Test public void rawDecoderMatchesLegacyPixelsForRgb565AndRgb888SubRectangles() throws Exception {
        Random random = new Random(13008L);
        // RGB565
        FramebufferState fb16 = new FramebufferState();
        fb16.resize(7, 5);
        DecodeContext ctx16 = new DecodeContext(PixelFormat.RGB565_LE, fb16, System::nanoTime, false);
        byte[] raw16 = new byte[4 * 3 * 2];
        random.nextBytes(raw16);
        try (RawDecoder decoder = new RawDecoder()) {
            DecodeResult res = decoder.decode(new DataInputStream(new ByteArrayInputStream(raw16)),
                    new RectangleHeader(2, 1, 4, 3, EncodingId.RAW), ctx16);
            assertEquals(raw16.length, res.payloadBytes());
            assertEquals(raw16.length, res.rawReferenceBytes());
            assertEquals(12L, res.pixelCount());
        }
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 4; col++) {
                int p = (row * 4 + col) * 2;
                assertEquals(legacyDecodeRgb565(raw16[p], raw16[p + 1]), fb16.pixels()[(1 + row) * 7 + (2 + col)]);
            }
        }
        assertFalse(fb16.isComplete());

        // RGB888 full frame
        FramebufferState fb32 = new FramebufferState();
        fb32.resize(5, 4);
        DecodeContext ctx32 = new DecodeContext(PixelFormat.RGB888_LE, fb32, System::nanoTime, false);
        byte[] raw32 = new byte[5 * 4 * 4];
        random.nextBytes(raw32);
        try (RawDecoder decoder = new RawDecoder()) {
            DecodeResult res = decoder.decode(new DataInputStream(new ByteArrayInputStream(raw32)),
                    new RectangleHeader(0, 0, 5, 4, EncodingId.RAW), ctx32);
            assertEquals(raw32.length, res.payloadBytes());
        }
        assertTrue(fb32.isComplete());
        for (int i = 0; i < 20; i++) {
            assertEquals(legacyDecodeRgb888(raw32[i * 4], raw32[i * 4 + 1], raw32[i * 4 + 2]), fb32.pixels()[i]);
        }
    }

    @Test public void copyRectHandlesOverlappingRegionsAndPropagatesCoverage() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(4, 4);
        int[] pixels = fb.pixels();
        for (int i = 0; i < pixels.length; i++) pixels[i] = 0xff000000 | (i + 1);
        fb.markValid(0, 0, 4, 4);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, false);
        CopyRectDecoder decoder = new CopyRectDecoder();

        // Overlap downward & rightward: copy (0,0)-(3x3) -> (1,1).
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        new DataOutputStream(wire).writeShort(0);
        new DataOutputStream(wire).writeShort(0);
        DecodeResult res = decoder.decode(new DataInputStream(new ByteArrayInputStream(wire.toByteArray())),
                new RectangleHeader(1, 1, 3, 3, EncodingId.COPY_RECT), ctx);
        assertEquals(4L, res.payloadBytes());
        assertEquals(0L, res.rawReferenceBytes());
        assertEquals(0xff000001, pixels[1 * 4 + 1]);
        assertEquals(0xff000002, pixels[1 * 4 + 2]);
        assertEquals(0xff000005, pixels[2 * 4 + 1]);
        assertEquals(0xff00000b, pixels[3 * 4 + 3]);

        // Overlap upward & leftward: copy (1,1)-(3x3) -> (0,0).
        wire.reset();
        new DataOutputStream(wire).writeShort(1);
        new DataOutputStream(wire).writeShort(1);
        decoder.decode(new DataInputStream(new ByteArrayInputStream(wire.toByteArray())),
                new RectangleHeader(0, 0, 3, 3, EncodingId.COPY_RECT), ctx);
        assertEquals(0xff000001, pixels[0]);
        assertEquals(0xff00000b, pixels[2 * 4 + 2]);

        // Coverage propagation: copying from unknown source must NOT make destination valid.
        FramebufferState partial = new FramebufferState();
        partial.resize(4, 1);
        partial.pixels()[0] = 0xffff0000;
        partial.markValid(0, 0, 1, 1);
        DecodeContext partialCtx = new DecodeContext(PixelFormat.RGB565_LE, partial, System::nanoTime, false);
        wire.reset();
        new DataOutputStream(wire).writeShort(0);
        new DataOutputStream(wire).writeShort(0);
        decoder.decode(new DataInputStream(new ByteArrayInputStream(wire.toByteArray())),
                new RectangleHeader(1, 0, 3, 1, EncodingId.COPY_RECT), partialCtx);
        assertFalse(partial.isComplete());

        // Out-of-bounds source throws DecodeException(INVALID_BOUNDS).
        wire.reset();
        new DataOutputStream(wire).writeShort(2);
        new DataOutputStream(wire).writeShort(0);
        DecodeException err = assertThrows(DecodeException.class, () ->
                decoder.decode(new DataInputStream(new ByteArrayInputStream(wire.toByteArray())),
                        new RectangleHeader(0, 0, 3, 1, EncodingId.COPY_RECT), partialCtx));
        assertEquals(DecodeException.Reason.INVALID_BOUNDS, err.reason());
    }

    @Test public void zlibDecoderHandlesPersistentStreamAcrossMultipleRectangles() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(4, 2);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, false);
        byte[] topRow = {0x00, (byte) 0xf8, (byte) 0xe0, 0x07, 0x1f, 0x00, (byte) 0xff, (byte) 0xff};
        byte[] bottomRow = {0x1f, 0x00, 0x00, (byte) 0xf8, (byte) 0xe0, 0x07, 0x00, 0x00};

        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (ZlibDecoder decoder = new ZlibDecoder()) {
            byte[] rect1 = deflateSync(deflater, topRow);
            byte[] rect2 = deflateSync(deflater, bottomRow);
            DecodeResult r1 = decoder.decode(new DataInputStream(new ByteArrayInputStream(rect1)),
                    new RectangleHeader(0, 0, 4, 1, EncodingId.ZLIB), ctx);
            assertEquals(rect1.length, r1.payloadBytes());
            assertEquals(topRow.length, r1.rawReferenceBytes());
            assertFalse(fb.isComplete());

            DecodeResult r2 = decoder.decode(new DataInputStream(new ByteArrayInputStream(rect2)),
                    new RectangleHeader(0, 1, 4, 1, EncodingId.ZLIB), ctx);
            assertEquals(rect2.length, r2.payloadBytes());
            assertTrue(fb.isComplete());
            assertArrayEquals(new int[]{
                    0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffffff,
                    0xff0000ff, 0xffff0000, 0xff00ff00, 0xff000000
            }, fb.pixels());
        } finally {
            deflater.end();
        }
    }

    @Test public void zlibDecoderRejectsInvalidLengthTruncatedCorruptAndExtraData() throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(2, 2);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, false);

        // 1. Invalid compressed length (0 or negative or absurdly large)
        try (ZlibDecoder decoder = new ZlibDecoder()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            new DataOutputStream(out).writeInt(0);
            DecodeException err = assertThrows(DecodeException.class, () ->
                    decoder.decode(new DataInputStream(new ByteArrayInputStream(out.toByteArray())),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ZLIB), ctx));
            assertEquals(DecodeException.Reason.INVALID_LENGTH, err.reason());
            assertFalse(fb.isComplete());
        }

        // 2. Corrupt compressed stream
        try (ZlibDecoder decoder = new ZlibDecoder()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(out);
            dos.writeInt(6);
            dos.write(new byte[]{0x12, 0x34, 0x56, 0x78, 0x11, 0x22});
            DecodeException err = assertThrows(DecodeException.class, () ->
                    decoder.decode(new DataInputStream(new ByteArrayInputStream(out.toByteArray())),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ZLIB), ctx));
            assertEquals(DecodeException.Reason.CORRUPT_STREAM, err.reason());
            assertFalse(fb.isComplete());
        }

        // 3. Valid zlib stream containing fewer bytes than rectangle requires
        Deflater shortDef = new Deflater();
        try (ZlibDecoder decoder = new ZlibDecoder()) {
            byte[] tooShort = deflateSync(shortDef, new byte[4]); // needs 8 bytes for 2x2 RGB565
            DecodeException err = assertThrows(DecodeException.class, () ->
                    decoder.decode(new DataInputStream(new ByteArrayInputStream(tooShort)),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ZLIB), ctx));
            assertEquals(DecodeException.Reason.TRUNCATED_STREAM, err.reason());
        } finally {
            shortDef.end();
        }

        // 4. Valid zlib stream containing EXTRA decompressed bytes
        Deflater extraDef = new Deflater();
        try (ZlibDecoder decoder = new ZlibDecoder()) {
            byte[] tooLong = deflateSync(extraDef, new byte[12]); // needs 8 bytes
            DecodeException err = assertThrows(DecodeException.class, () ->
                    decoder.decode(new DataInputStream(new ByteArrayInputStream(tooLong)),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ZLIB), ctx));
            assertEquals(DecodeException.Reason.INVALID_DATA, err.reason());
        } finally {
            extraDef.end();
        }

        // 5. Truncated network packet throws EOFException (transport I/O, not codec format)
        try (ZlibDecoder decoder = new ZlibDecoder()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(out);
            dos.writeInt(20);
            dos.write(new byte[5]);
            assertThrows(EOFException.class, () ->
                    decoder.decode(new DataInputStream(new ByteArrayInputStream(out.toByteArray())),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ZLIB), ctx));
        }
    }

    @Test public void mixedDecodersStreamLargeMultiChunkPayloadsSharingFixedScratchWithoutPollutingInflaters()
            throws Exception {
        // P2 Issue 4 regression: 192x192 RGB888 random payloads exceed 32 KiB both compressed and uncompressed,
        // exercising multi-chunk ZlibChunkedReader streaming across Zlib, ZRLE, ARD Thousands, and Raw
        // on one shared DecodeContext while keeping every decoder's Inflater isolated.
        int w = 192, h = 192;
        FramebufferState fb = new FramebufferState();
        fb.resize(w, h);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB888_LE, fb, System::nanoTime, true);
        assertEquals(DecodeContext.STREAM_CHUNK_BYTES, ctx.compressedChunk().length);
        assertEquals(DecodeContext.STREAM_CHUNK_BYTES, ctx.inflateChunk().length);

        java.util.Random rng = new java.util.Random(20261304L);
        byte[] raw888 = new byte[w * h * 4];
        int[] expected888 = new int[w * h];
        for (int i = 0; i < w * h; i++) {
            int b = rng.nextInt(256), g = rng.nextInt(256), r = rng.nextInt(256);
            raw888[i * 4] = (byte) b;
            raw888[i * 4 + 1] = (byte) g;
            raw888[i * 4 + 2] = (byte) r;
            expected888[i] = 0xff000000 | (r << 16) | (g << 8) | b;
        }
        // Build multi-tile ZRLE raw payload (3x3 tiles of 64x64 CPIXEL 3-byte LE) -> ~110 KiB compressed.
        ByteArrayOutputStream zrleRaw = new ByteArrayOutputStream(w * h * 3 + 16);
        for (int ty = 0; ty < h; ty += 64) {
            for (int tx = 0; tx < w; tx += 64) {
                zrleRaw.write(0); // Raw tile
                for (int ry = 0; ry < 64; ry++) {
                    for (int rx = 0; rx < 64; rx++) {
                        int p = expected888[(ty + ry) * w + (tx + rx)];
                        zrleRaw.write(p & 0xff);
                        zrleRaw.write((p >>> 8) & 0xff);
                        zrleRaw.write((p >>> 16) & 0xff);
                    }
                }
            }
        }
        // Build ARD Thousands big-endian RGB555 payload (73,728 bytes raw, > 64 KiB random compressed).
        byte[] ardRaw = new byte[w * h * 2];
        int[] expected555 = new int[w * h];
        for (int i = 0; i < w * h; i++) {
            int word = rng.nextInt(32768);
            ardRaw[i * 2] = (byte) (word >>> 8);
            ardRaw[i * 2 + 1] = (byte) word;
            expected555[i] = PixelReader.decodeRgb555(word);
        }

        Deflater zDef = new Deflater(Deflater.BEST_SPEED);
        Deflater zrleDef = new Deflater(Deflater.BEST_SPEED);
        Deflater ardDef = new Deflater(Deflater.BEST_SPEED);
        try (ZlibDecoder zlib = new ZlibDecoder();
             ZrleDecoder zrle = new ZrleDecoder();
             io.github.externalvnc.repo.manager.rfb.codec.ard.ArdThousandsDecoder ard =
                     new io.github.externalvnc.repo.manager.rfb.codec.ard.ArdThousandsDecoder();
             RawDecoder raw = new RawDecoder()) {
            // 1. Zlib (> 32 KiB compressed & > 140 KiB decompressed)
            byte[] zWire = deflateSync(zDef, raw888);
            assertTrue("Test requires multi-chunk compressed stream", zWire.length > DecodeContext.STREAM_CHUNK_BYTES);
            zlib.decode(new DataInputStream(new ByteArrayInputStream(zWire)),
                    new RectangleHeader(0, 0, w, h, EncodingId.ZLIB), ctx);
            assertArrayEquals(expected888, fb.pixels());

            // 2. ARD Thousands (> 32 KiB compressed & > 70 KiB decompressed)
            byte[] ardWire = deflateSync(ardDef, ardRaw);
            assertTrue("Test requires multi-chunk compressed stream", ardWire.length > DecodeContext.STREAM_CHUNK_BYTES);
            ard.decode(new DataInputStream(new ByteArrayInputStream(ardWire)),
                    new RectangleHeader(0, 0, w, h, EncodingId.ARD_THOUSANDS), ctx);
            assertArrayEquals(expected555, fb.pixels());

            // 3. ZRLE (> 32 KiB compressed & > 110 KiB decompressed)
            byte[] zrleWire = deflateSync(zrleDef, zrleRaw.toByteArray());
            assertTrue("Test requires multi-chunk compressed stream", zrleWire.length > DecodeContext.STREAM_CHUNK_BYTES);
            zrle.decode(new DataInputStream(new ByteArrayInputStream(zrleWire)),
                    new RectangleHeader(0, 0, w, h, EncodingId.ZRLE), ctx);
            assertArrayEquals(expected888, fb.pixels());

            // 4. Second Zlib rectangle proves persistent Zlib Inflater survived interleaved ARD & ZRLE sharing DecodeContext.
            byte[] zWire2 = deflateSync(zDef, raw888);
            zlib.decode(new DataInputStream(new ByteArrayInputStream(zWire2)),
                    new RectangleHeader(0, 0, w, h, EncodingId.ZLIB), ctx);
            assertArrayEquals(expected888, fb.pixels());

            // 5. Raw shares the same stripBuffer cleanly.
            raw.decode(new DataInputStream(new ByteArrayInputStream(raw888)),
                    new RectangleHeader(0, 0, w, h, EncodingId.RAW), ctx);
            assertArrayEquals(expected888, fb.pixels());
        } finally {
            zDef.end();
            zrleDef.end();
            ardDef.end();
        }
    }

    private static byte[] deflateSync(Deflater deflater, byte[] raw) throws Exception {
        deflater.setInput(raw);
        byte[] buffer = new byte[Math.max(128, raw.length * 2 + 64)];
        int count = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeInt(count);
        dos.write(buffer, 0, count);
        return out.toByteArray();
    }
}
