package io.github.externalvnc.repo.manager.rfb.codec.ard;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import io.github.externalvnc.repo.manager.rfb.codec.ZlibDecoder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.util.zip.Deflater;
import org.junit.Test;
import static org.junit.Assert.*;

/** Covers UT-26, UT-27, UT-28 and UT-29 for Apple ARD Thousands (encoding 1002). */
public class ArdThousandsDecoderTest {
    private static byte[] rgb555Words(int... words) {
        byte[] bytes = new byte[words.length * 2];
        for (int i = 0; i < words.length; i++) {
            bytes[i * 2] = (byte) (words[i] >>> 8);
            bytes[i * 2 + 1] = (byte) words[i];
        }
        return bytes;
    }

    private static byte[] wrapZlib(Deflater deflater, byte[] raw) throws Exception {
        deflater.setInput(raw);
        byte[] buf = new byte[Math.max(128, raw.length * 2 + 64)];
        int count = deflater.deflate(buf, 0, buf.length, Deflater.SYNC_FLUSH);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(wire);
        dos.writeInt(count);
        dos.write(buf, 0, count);
        return wire.toByteArray();
    }

    @Test public void decodesBigEndianRgb555IndependentlyOfSessionPixelFormat() throws Exception {
        // UT-26: Even when session PixelFormat is 32bpp RGB888, ARD Thousands still decodes RGB555.
        FramebufferState fb = new FramebufferState();
        fb.resize(4, 2);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB888_LE, fb, System::nanoTime, true);
        int red = 31 << 10;
        int green = 31 << 5;
        int blue = 31;
        int whiteWithBit15 = 0xffff;
        int blackWithBit15 = 0x8000;
        int gray16 = (16 << 10) | (16 << 5) | 16;
        int yellow = (31 << 10) | (31 << 5);
        int cyan = (31 << 5) | 31;

        byte[] raw = rgb555Words(red, green, blue, whiteWithBit15, blackWithBit15, gray16, yellow, cyan);
        Deflater def = new Deflater();
        try (ArdThousandsDecoder decoder = new ArdThousandsDecoder()) {
            byte[] wire = wrapZlib(def, raw);
            // Deliver 1 byte at a time to verify fragmented reads.
            InputStream trickle = new ByteArrayInputStream(wire) {
                @Override public int read(byte[] b, int off, int len) {
                    return super.read(b, off, Math.min(1, len));
                }
            };
            DecodeResult res = decoder.decode(new DataInputStream(trickle),
                    new RectangleHeader(0, 0, 4, 2, EncodingId.ARD_THOUSANDS), ctx);
            assertEquals(wire.length, res.payloadBytes());
            assertEquals(16L, res.rawReferenceBytes());
            assertTrue(fb.isComplete());
            assertArrayEquals(new int[]{
                    0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffffff,
                    0xff000000, 0xff848484, 0xffffff00, 0xff00ffff
            }, fb.pixels());
        } finally {
            def.end();
        }
    }

    @Test public void maintainsPersistentStreamAcrossRectanglesAndIsolatesFromZlib() throws Exception {
        // UT-27 & UT-29: Consecutive ARD Thousands rectangles share one persistent Inflater,
        // while remaining completely isolated from ZlibDecoder.
        FramebufferState fb = new FramebufferState();
        fb.resize(4, 2);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, true);
        Deflater ardDef = new Deflater(Deflater.BEST_SPEED);
        Deflater zlibDef = new Deflater(Deflater.BEST_SPEED);
        try (ArdThousandsDecoder ard = new ArdThousandsDecoder(); ZlibDecoder zlib = new ZlibDecoder()) {
            byte[] ardTop = wrapZlib(ardDef, rgb555Words(0x7c00, 0x03e0, 0x001f, 0x7fff));
            byte[] zlibBottom = wrapZlib(zlibDef, new byte[]{0x00, (byte) 0xf8, (byte) 0xe0, 0x07, 0x1f, 0x00, 0x00, 0x00});
            byte[] ardBottom = wrapZlib(ardDef, rgb555Words(0x001f, 0x7c00, 0x03e0, 0x0000));

            ard.decode(new DataInputStream(new ByteArrayInputStream(ardTop)),
                    new RectangleHeader(0, 0, 4, 1, EncodingId.ARD_THOUSANDS), ctx);
            assertFalse(fb.isComplete());

            zlib.decode(new DataInputStream(new ByteArrayInputStream(zlibBottom)),
                    new RectangleHeader(0, 1, 4, 1, EncodingId.ZLIB), ctx);
            assertTrue(fb.isComplete());
            assertEquals(0xffff0000, fb.pixels()[4]);

            ard.decode(new DataInputStream(new ByteArrayInputStream(ardBottom)),
                    new RectangleHeader(0, 1, 4, 1, EncodingId.ARD_THOUSANDS), ctx);
            assertArrayEquals(new int[]{
                    0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffffff,
                    0xff0000ff, 0xffff0000, 0xff00ff00, 0xff000000
            }, fb.pixels());
        } finally {
            ardDef.end();
            zlibDef.end();
        }
    }

    @Test public void rejectsInvalidLengthCorruptTruncatedAndExtraCompressedPayloads() throws Exception {
        // UT-28
        FramebufferState fb = new FramebufferState();
        fb.resize(2, 2);
        DecodeContext ctx = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, true);

        // Zero compressed length
        try (ArdThousandsDecoder dec = new ArdThousandsDecoder()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            new DataOutputStream(out).writeInt(0);
            DecodeException err = assertThrows(DecodeException.class, () ->
                    dec.decode(new DataInputStream(new ByteArrayInputStream(out.toByteArray())),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ARD_THOUSANDS), ctx));
            assertEquals(DecodeException.Reason.INVALID_LENGTH, err.reason());
        }

        // Corrupt zlib bytes
        try (ArdThousandsDecoder dec = new ArdThousandsDecoder()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(out);
            dos.writeInt(5);
            dos.write(new byte[]{1, 2, 3, 4, 5});
            DecodeException err = assertThrows(DecodeException.class, () ->
                    dec.decode(new DataInputStream(new ByteArrayInputStream(out.toByteArray())),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ARD_THOUSANDS), ctx));
            assertEquals(DecodeException.Reason.CORRUPT_STREAM, err.reason());
        }

        // Truncated decompressed bytes (2 pixels instead of 4)
        Deflater shortDef = new Deflater();
        try (ArdThousandsDecoder dec = new ArdThousandsDecoder()) {
            byte[] wire = wrapZlib(shortDef, rgb555Words(0x7c00, 0x03e0));
            DecodeException err = assertThrows(DecodeException.class, () ->
                    dec.decode(new DataInputStream(new ByteArrayInputStream(wire)),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ARD_THOUSANDS), ctx));
            assertEquals(DecodeException.Reason.TRUNCATED_STREAM, err.reason());
        } finally {
            shortDef.end();
        }

        // Extra decompressed bytes (5 pixels instead of 4)
        Deflater extraDef = new Deflater();
        try (ArdThousandsDecoder dec = new ArdThousandsDecoder()) {
            byte[] wire = wrapZlib(extraDef, rgb555Words(1, 2, 3, 4, 5));
            DecodeException err = assertThrows(DecodeException.class, () ->
                    dec.decode(new DataInputStream(new ByteArrayInputStream(wire)),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ARD_THOUSANDS), ctx));
            assertEquals(DecodeException.Reason.INVALID_DATA, err.reason());
        } finally {
            extraDef.end();
        }

        // Truncated TCP stream
        try (ArdThousandsDecoder dec = new ArdThousandsDecoder()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(out);
            dos.writeInt(40);
            dos.write(new byte[4]);
            assertThrows(EOFException.class, () ->
                    dec.decode(new DataInputStream(new ByteArrayInputStream(out.toByteArray())),
                            new RectangleHeader(0, 0, 2, 2, EncodingId.ARD_THOUSANDS), ctx));
        }
        assertFalse(fb.isComplete());
    }
}
