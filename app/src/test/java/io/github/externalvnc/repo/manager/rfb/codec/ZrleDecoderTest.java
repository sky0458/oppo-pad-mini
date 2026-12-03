package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Arrays;
import java.util.zip.Deflater;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Covers UT-13..UT-25 and UT-29: every RFC 6143 §7.7.6 ZRLE subencoding, edge tiles,
 * persistent stream, invalid/malicious inputs, Raw equivalence, and Inflater isolation.
 */
public class ZrleDecoderTest {
    private static byte[] wrapZlib(Deflater deflater, byte[] uncompressed) throws Exception {
        deflater.setInput(uncompressed);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        byte[] tmp = new byte[Math.max(1024, uncompressed.length + 128)];
        while (true) {
            int n = deflater.deflate(tmp, 0, tmp.length, Deflater.SYNC_FLUSH);
            if (n > 0) compressed.write(tmp, 0, n);
            if (n < tmp.length) break;
        }
        byte[] payload = compressed.toByteArray();
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(wire);
        dos.writeInt(payload.length);
        dos.write(payload);
        return wire.toByteArray();
    }

    private static byte[] cpixel565(int rgb565) {
        return new byte[]{(byte) rgb565, (byte) (rgb565 >>> 8)};
    }

    private static byte[] cpixel888Le(int rgb) {
        return new byte[]{(byte) (rgb & 0xff), (byte) ((rgb >>> 8) & 0xff), (byte) ((rgb >>> 16) & 0xff)};
    }

    @Test public void rawAndSolidTilesMatchRawDecoderForRgb565AndRgb888() throws Exception {
        // UT-13 (Raw tile) & UT-14 (Solid tile) on 32bpp RGB888 (3-byte CPIXEL)
        FramebufferState zrleFb = new FramebufferState();
        zrleFb.resize(68, 4);
        FramebufferState rawFb = new FramebufferState();
        rawFb.resize(68, 4);

        // Build 2 tiles: tile 0 (64x4) Solid 0x112233, tile 1 (4x4) Raw gradient.
        ByteArrayOutputStream zrleUncompressed = new ByteArrayOutputStream();
        zrleUncompressed.write(1); // Solid
        zrleUncompressed.write(cpixel888Le(0x112233));

        zrleUncompressed.write(0); // Raw tile (4x4)
        for (int i = 0; i < 16; i++) {
            zrleUncompressed.write(cpixel888Le(0x010203 * (i + 1)));
        }

        // Build matching Raw 32bpp framebuffer bytes for exact pixel comparison.
        ByteArrayOutputStream rawWire = new ByteArrayOutputStream();
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 68; x++) {
                int rgb = x < 64 ? 0x112233 : 0x010203 * (y * 4 + (x - 64) + 1);
                rawWire.write(rgb & 0xff);
                rawWire.write((rgb >>> 8) & 0xff);
                rawWire.write((rgb >>> 16) & 0xff);
                rawWire.write(0);
            }
        }

        Deflater def = new Deflater();
        try (ZrleDecoder zrle = new ZrleDecoder(); RawDecoder raw = new RawDecoder()) {
            byte[] wire = wrapZlib(def, zrleUncompressed.toByteArray());
            DecodeResult zr = zrle.decode(new DataInputStream(new ByteArrayInputStream(wire)),
                    new RectangleHeader(0, 0, 68, 4, EncodingId.ZRLE),
                    new DecodeContext(PixelFormat.RGB888_LE, zrleFb, System::nanoTime, false));
            raw.decode(new DataInputStream(new ByteArrayInputStream(rawWire.toByteArray())),
                    new RectangleHeader(0, 0, 68, 4, EncodingId.RAW),
                    new DecodeContext(PixelFormat.RGB888_LE, rawFb, System::nanoTime, false));
            assertEquals(68L * 4 * 4, zr.rawReferenceBytes());
            assertTrue(zrleFb.isComplete());
            assertArrayEquals(rawFb.pixels(), zrleFb.pixels());
        } finally {
            def.end();
        }
    }

    @Test public void packedPaletteSupports1Bit2BitAnd4BitWithRowPadding() throws Exception {
        // UT-15 (1-bit), UT-16 (2-bit), UT-17 (4-bit) with non-multiple-of-8 width (5x2)
        // 1-bit packed palette (paletteSize=2): row0 = [0,1,0,1,1] -> 0b01011_000 = 0x58; row1 = [1,0,0,0,1] -> 0x88
        ByteArrayOutputStream t1 = new ByteArrayOutputStream();
        t1.write(2);
        t1.write(cpixel565(0xf800)); // 0: red
        t1.write(cpixel565(0x001f)); // 1: blue
        t1.write(0x58);
        t1.write(0x88);
        int[] p1 = decodeSingleRect(5, 2, PixelFormat.RGB565_LE, t1.toByteArray());
        int R = 0xffff0000, G = 0xff00ff00, B = 0xff0000ff, W = 0xffffffff, K = 0xff000000;
        assertArrayEquals(new int[]{R, B, R, B, B, B, R, R, R, B}, p1);

        // 2-bit packed palette (paletteSize=3): 5 pixels/row -> 2 bytes/row.
        // row0 = [0,1,2,1,0] -> byte0=0b00_01_10_01=0x19, byte1=0b00_000000=0x00
        // row1 = [2,2,0,1,2] -> byte0=0b10_10_00_01=0xa1, byte1=0b10_000000=0x80
        ByteArrayOutputStream t2 = new ByteArrayOutputStream();
        t2.write(3);
        t2.write(cpixel565(0xf800)); // 0: R
        t2.write(cpixel565(0x07e0)); // 1: G
        t2.write(cpixel565(0x001f)); // 2: B
        t2.write(0x19); t2.write(0x00);
        t2.write(0xa1); t2.write(0x80);
        int[] p2 = decodeSingleRect(5, 2, PixelFormat.RGB565_LE, t2.toByteArray());
        assertArrayEquals(new int[]{R, G, B, G, R, B, B, R, G, B}, p2);

        // 4-bit packed palette (paletteSize=5): 5 pixels/row -> 3 bytes/row.
        // row0 = [0,1,2,3,4] -> 0x01, 0x23, 0x40
        // row1 = [4,3,2,1,0] -> 0x43, 0x21, 0x00
        ByteArrayOutputStream t4 = new ByteArrayOutputStream();
        t4.write(5);
        t4.write(cpixel565(0xf800)); // 0: R
        t4.write(cpixel565(0x07e0)); // 1: G
        t4.write(cpixel565(0x001f)); // 2: B
        t4.write(cpixel565(0xffff)); // 3: W
        t4.write(cpixel565(0x0000)); // 4: K
        t4.write(0x01); t4.write(0x23); t4.write(0x40);
        t4.write(0x43); t4.write(0x21); t4.write(0x00);
        int[] p4 = decodeSingleRect(5, 2, PixelFormat.RGB565_LE, t4.toByteArray());
        assertArrayEquals(new int[]{R, G, B, W, K, K, W, B, G, R}, p4);
    }

    @Test public void plainRleAndPaletteRleHandleMultiByteLengthsAbove255() throws Exception {
        // UT-18: Plain RLE on 30x20 = 600 pixels: run of 300 red (255 + 44) + run of 300 green (255 + 44)
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        plain.write(128);
        plain.write(cpixel565(0xf800));
        plain.write(255); plain.write(44); // 1 + 255 + 44 = 300
        plain.write(cpixel565(0x07e0));
        plain.write(255); plain.write(44); // 1 + 255 + 44 = 300
        int[] outPlain = decodeSingleRect(30, 20, PixelFormat.RGB565_LE, plain.toByteArray());
        for (int i = 0; i < 300; i++) assertEquals(0xffff0000, outPlain[i]);
        for (int i = 300; i < 600; i++) assertEquals(0xff00ff00, outPlain[i]);

        // UT-19: Palette RLE (sub=131 => paletteSize=3) on 64x10 = 640 pixels:
        // single pixel idx 0 (1 px) + run idx 1 of 512 px (255 + 255 + 1) + run idx 2 of 127 px (126)
        ByteArrayOutputStream palRle = new ByteArrayOutputStream();
        palRle.write(131);
        palRle.write(cpixel565(0xf800)); // 0: R
        palRle.write(cpixel565(0x07e0)); // 1: G
        palRle.write(cpixel565(0x001f)); // 2: B
        palRle.write(0);                         // single pixel idx 0
        palRle.write(0x80 | 1); palRle.write(255); palRle.write(255); palRle.write(1); // 1+255+255+1 = 512
        palRle.write(0x80 | 2); palRle.write(126); // 1+126 = 127
        int[] outPal = decodeSingleRect(64, 10, PixelFormat.RGB565_LE, palRle.toByteArray());
        assertEquals(0xffff0000, outPal[0]);
        for (int i = 1; i < 513; i++) assertEquals(0xff00ff00, outPal[i]);
        for (int i = 513; i < 640; i++) assertEquals(0xff0000ff, outPal[i]);
    }

    @Test public void edgeTilesAndPersistentMultiRectStreamDecodeAccurately() throws Exception {
        // UT-20 (non-64 multiple edge tiles 67x65) & UT-21 (persistent zlib stream across 2 rectangles)
        FramebufferState fb = new FramebufferState();
        fb.resize(67, 65);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, false);

        // Rect 1: (0,0) 67x64 -> 2 tiles: (64x64 solid R) + (3x64 solid G)
        ByteArrayOutputStream r1 = new ByteArrayOutputStream();
        r1.write(1); r1.write(cpixel565(0xf800));
        r1.write(1); r1.write(cpixel565(0x07e0));

        // Rect 2: (0,64) 67x1 -> 2 tiles: (64x1 solid B) + (3x1 solid W)
        ByteArrayOutputStream r2 = new ByteArrayOutputStream();
        r2.write(1); r2.write(cpixel565(0x001f));
        r2.write(1); r2.write(cpixel565(0xffff));

        Deflater def = new Deflater(Deflater.BEST_SPEED);
        try (ZrleDecoder zrle = new ZrleDecoder()) {
            byte[] w1 = wrapZlib(def, r1.toByteArray());
            byte[] w2 = wrapZlib(def, r2.toByteArray());
            zrle.decode(new DataInputStream(new ByteArrayInputStream(w1)),
                    new RectangleHeader(0, 0, 67, 64, EncodingId.ZRLE), ctx);
            assertFalse(fb.isComplete());
            zrle.decode(new DataInputStream(new ByteArrayInputStream(w2)),
                    new RectangleHeader(0, 64, 67, 1, EncodingId.ZRLE), ctx);
            assertTrue(fb.isComplete());
            assertEquals(0xffff0000, fb.pixels()[0]);
            assertEquals(0xff00ff00, fb.pixels()[64]);
            assertEquals(0xff0000ff, fb.pixels()[64 * 67]);
            assertEquals(0xffffffff, fb.pixels()[64 * 67 + 66]);
        } finally {
            def.end();
        }
    }

    @Test public void rejectsInvalidSubencodingPaletteBoundsRleOverflowAndStreamErrors() throws Exception {
        // UT-22: unused subencodings 17, 127, 129
        for (int badSub : new int[]{17, 127, 129}) {
            DecodeException err = assertDecodeError(2, 2, new byte[]{(byte) badSub});
            assertEquals(DecodeException.Reason.INVALID_DATA, err.reason());
        }

        // UT-23: packed palette index out of range (paletteSize=3, index=3)
        ByteArrayOutputStream badPacked = new ByteArrayOutputStream();
        badPacked.write(3);
        badPacked.write(cpixel565(0xf800));
        badPacked.write(cpixel565(0x07e0));
        badPacked.write(cpixel565(0x001f));
        badPacked.write(0xc0); // index 3 in top 2 bits
        assertEquals(DecodeException.Reason.INVALID_DATA, assertDecodeError(2, 1, badPacked.toByteArray()).reason());

        // UT-23: palette RLE index out of range (paletteSize=2, index=2)
        ByteArrayOutputStream badPalRle = new ByteArrayOutputStream();
        badPalRle.write(130);
        badPalRle.write(cpixel565(0xf800));
        badPalRle.write(cpixel565(0x07e0));
        badPalRle.write(2);
        assertEquals(DecodeException.Reason.INVALID_DATA, assertDecodeError(2, 1, badPalRle.toByteArray()).reason());

        // UT-24: RLE run exceeds tile size (tile has 4 pixels, run is 5)
        ByteArrayOutputStream badRle = new ByteArrayOutputStream();
        badRle.write(128);
        badRle.write(cpixel565(0xf800));
        badRle.write(4); // run = 1 + 4 = 5 > 4
        assertEquals(DecodeException.Reason.INVALID_DATA, assertDecodeError(2, 2, badRle.toByteArray()).reason());

        // UT-25: truncated decompressed stream (solid tile missing 1 byte of CPIXEL)
        assertEquals(DecodeException.Reason.TRUNCATED_STREAM, assertDecodeError(2, 2, new byte[]{1, 0x00}).reason());

        // UT-25: extra decompressed bytes after solid tile
        ByteArrayOutputStream extra = new ByteArrayOutputStream();
        extra.write(1); extra.write(cpixel565(0xf800)); extra.write(0x99);
        assertEquals(DecodeException.Reason.INVALID_DATA, assertDecodeError(2, 2, extra.toByteArray()).reason());

        // UT-25: decompression bomb exceeding derived upper bound
        byte[] bomb = new byte[100_000];
        Arrays.fill(bomb, (byte) 0x01);
        assertEquals(DecodeException.Reason.INVALID_LENGTH, assertDecodeError(2, 2, bomb).reason());
    }

    @Test public void zlibAndZrleMaintainIndependentInflaterStreams() throws Exception {
        // UT-29: Interleaved Zlib and ZRLE rectangles on the same transport must not interfere.
        FramebufferState fb = new FramebufferState();
        fb.resize(4, 2);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, false);
        Deflater zlibDef = new Deflater(Deflater.BEST_SPEED);
        Deflater zrleDef = new Deflater(Deflater.BEST_SPEED);
        try (ZlibDecoder zlib = new ZlibDecoder(); ZrleDecoder zrle = new ZrleDecoder()) {
            byte[] row0Zlib = wrapZlib(zlibDef, new byte[]{0x00, (byte) 0xf8, 0x00, (byte) 0xf8, 0x00, (byte) 0xf8, 0x00, (byte) 0xf8});
            byte[] row1Zrle = wrapZlib(zrleDef, new byte[]{1, (byte) 0xe0, 0x07});
            byte[] row0Zlib2 = wrapZlib(zlibDef, new byte[]{0x1f, 0x00, 0x1f, 0x00, 0x1f, 0x00, 0x1f, 0x00});
            byte[] row1Zrle2 = wrapZlib(zrleDef, new byte[]{1, (byte) 0xff, (byte) 0xff});

            zlib.decode(new DataInputStream(new ByteArrayInputStream(row0Zlib)),
                    new RectangleHeader(0, 0, 4, 1, EncodingId.ZLIB), ctx);
            zrle.decode(new DataInputStream(new ByteArrayInputStream(row1Zrle)),
                    new RectangleHeader(0, 1, 4, 1, EncodingId.ZRLE), ctx);
            assertEquals(0xffff0000, fb.pixels()[0]);
            assertEquals(0xff00ff00, fb.pixels()[4]);

            zlib.decode(new DataInputStream(new ByteArrayInputStream(row0Zlib2)),
                    new RectangleHeader(0, 0, 4, 1, EncodingId.ZLIB), ctx);
            zrle.decode(new DataInputStream(new ByteArrayInputStream(row1Zrle2)),
                    new RectangleHeader(0, 1, 4, 1, EncodingId.ZRLE), ctx);
            assertEquals(0xff0000ff, fb.pixels()[0]);
            assertEquals(0xffffffff, fb.pixels()[4]);
        } finally {
            zlibDef.end();
            zrleDef.end();
        }
    }

    private static int[] decodeSingleRect(int w, int h, PixelFormat format, byte[] uncompressed) throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(w, h);
        Deflater def = new Deflater();
        try (ZrleDecoder decoder = new ZrleDecoder()) {
            byte[] wire = wrapZlib(def, uncompressed);
            decoder.decode(new DataInputStream(new ByteArrayInputStream(wire)),
                    new RectangleHeader(0, 0, w, h, EncodingId.ZRLE),
                    new DecodeContext(format, fb, System::nanoTime, false));
            assertTrue(fb.isComplete());
            return fb.pixels();
        } finally {
            def.end();
        }
    }

    private static DecodeException assertDecodeError(int w, int h, byte[] uncompressed) throws Exception {
        FramebufferState fb = new FramebufferState();
        fb.resize(w, h);
        Deflater def = new Deflater();
        try (ZrleDecoder decoder = new ZrleDecoder()) {
            byte[] wire = wrapZlib(def, uncompressed);
            DecodeException err = assertThrows(DecodeException.class, () ->
                    decoder.decode(new DataInputStream(new ByteArrayInputStream(wire)),
                            new RectangleHeader(0, 0, w, h, EncodingId.ZRLE),
                            new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, false)));
            assertFalse(fb.isComplete());
            return err;
        } finally {
            def.end();
        }
    }
}
