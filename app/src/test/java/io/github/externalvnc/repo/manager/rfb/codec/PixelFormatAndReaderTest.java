package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.Random;
import org.junit.Test;
import static org.junit.Assert.*;

/** Covers UT-04, UT-05, UT-06 and UT-07: PixelFormat validation, RGB565/RGB888/RGB555 and ZRLE CPIXEL. */
public class PixelFormatAndReaderTest {
    @Test public void rgb565DecodesPrimariesGrayAndRandomColors() {
        assertEquals(0xff000000, PixelReader.decodeRgb565(0x0000));
        assertEquals(0xffffffff, PixelReader.decodeRgb565(0xffff));
        assertEquals(0xffff0000, PixelReader.decodeRgb565(0xf800));
        assertEquals(0xff00ff00, PixelReader.decodeRgb565(0x07e0));
        assertEquals(0xff0000ff, PixelReader.decodeRgb565(0x001f));
        assertEquals(0xff7b7d7b, PixelReader.decodeRgb565(0x7bef));

        PixelFormat rgb565Be = new PixelFormat(16, 16, true, true, 31, 63, 31, 11, 5, 0);
        Random random = new Random(13001L);
        byte[] le = new byte[2];
        byte[] be = new byte[2];
        for (int i = 0; i < 200; i++) {
            int raw = random.nextInt(1 << 16);
            le[0] = (byte) raw;
            le[1] = (byte) (raw >>> 8);
            be[0] = (byte) (raw >>> 8);
            be[1] = (byte) raw;
            int expected = PixelReader.decodeRgb565(raw);
            assertEquals(0xff000000, expected & 0xff000000);
            assertEquals(expected, PixelReader.readPixel(le, 0, PixelFormat.RGB565_LE));
            assertEquals(expected, PixelReader.readPixel(be, 0, rgb565Be));
            assertEquals(expected, PixelReader.readCpixel(le, 0, PixelFormat.RGB565_LE));
            assertEquals(expected, PixelReader.readCpixel(be, 0, rgb565Be));
        }
    }

    @Test public void rgb888DecodesLittleAndBigEndianWithOpaqueAlpha() {
        PixelFormat rgb888Be = new PixelFormat(32, 24, true, true, 255, 255, 255, 16, 8, 0);
        int[] samples = {0x000000, 0xffffff, 0xff0000, 0x00ff00, 0x0000ff, 0x808080, 0x123456, 0xabcdef};
        for (int rgb : samples) {
            int r = (rgb >>> 16) & 0xff, g = (rgb >>> 8) & 0xff, b = rgb & 0xff;
            byte[] le = {(byte) b, (byte) g, (byte) r, 0x55};
            byte[] be = {0x77, (byte) r, (byte) g, (byte) b};
            assertEquals(0xff000000 | rgb, PixelReader.readPixel(le, 0, PixelFormat.RGB888_LE));
            assertEquals(0xff000000 | rgb, PixelReader.readPixel(be, 0, rgb888Be));
        }
        int[] row = new int[3];
        byte[] wire = {
                0x33, 0x22, 0x11, 0,
                (byte) 0xff, 0, 0, 0x12,
                0, (byte) 0xff, (byte) 0xff, (byte) 0x99
        };
        PixelReader.decodeRow(wire, 0, row, 0, 3, PixelFormat.RGB888_LE);
        assertArrayEquals(new int[]{0xff112233, 0xff0000ff, 0xffffff00}, row);
    }

    @Test public void rgb555BigEndianDistinguishesBitLayoutFromRgb565() {
        // Bit 15 unused (must be ignored), bits 14..10 R, bits 9..5 G, bits 4..0 B.
        assertEquals(0xff000000, PixelReader.readRgb555BigEndian(new byte[]{0x00, 0x00}, 0));
        assertEquals(0xff000000, PixelReader.readRgb555BigEndian(new byte[]{(byte) 0x80, 0x00}, 0));
        assertEquals(0xffffffff, PixelReader.readRgb555BigEndian(new byte[]{0x7f, (byte) 0xff}, 0));
        assertEquals(0xffffffff, PixelReader.readRgb555BigEndian(new byte[]{(byte) 0xff, (byte) 0xff}, 0));
        assertEquals(0xffff0000, PixelReader.readRgb555BigEndian(new byte[]{0x7c, 0x00}, 0));
        assertEquals(0xff00ff00, PixelReader.readRgb555BigEndian(new byte[]{0x03, (byte) 0xe0}, 0));
        assertEquals(0xff0000ff, PixelReader.readRgb555BigEndian(new byte[]{0x00, 0x1f}, 0));
        // Gray (16, 16, 16): (16 << 3) | (16 >>> 2) = 132 = 0x84.
        int gray555 = (16 << 10) | (16 << 5) | 16;
        assertEquals(0xff848484, PixelReader.decodeRgb555(gray555));
        // Same 16-bit value interpreted as RGB565 vs RGB555 yields different colors.
        assertNotEquals(PixelReader.decodeRgb565(0x7c00), PixelReader.decodeRgb555(0x7c00));
        assertNotEquals(PixelReader.decodeRgb565(0x03e0), PixelReader.decodeRgb555(0x03e0));
    }

    @Test public void cpixelFollowsRfc6143ByteGroupsAndEndianness() {
        // RGB888_LE: bits in low 3 bytes -> 3-byte CPIXEL [B, G, R].
        assertEquals(3, PixelFormat.RGB888_LE.cpixelBytes());
        assertEquals(PixelFormat.CpixelLayout.LOW_3_BYTES, PixelFormat.RGB888_LE.cpixelLayout());
        assertEquals(0xff112233, PixelReader.readCpixel(new byte[]{0x33, 0x22, 0x11}, 0, PixelFormat.RGB888_LE));

        // RGB888_BE: bits in low 3 bytes -> 3-byte CPIXEL [R, G, B].
        PixelFormat lowBe = new PixelFormat(32, 24, true, true, 255, 255, 255, 16, 8, 0);
        assertEquals(3, lowBe.cpixelBytes());
        assertEquals(PixelFormat.CpixelLayout.LOW_3_BYTES, lowBe.cpixelLayout());
        assertEquals(0xff112233, PixelReader.readCpixel(new byte[]{0x11, 0x22, 0x33}, 0, lowBe));

        // RGBX8888_BE: bits in high 3 bytes (shifts 24, 16, 8) -> 3-byte CPIXEL [R, G, B].
        PixelFormat highBe = new PixelFormat(32, 24, true, true, 255, 255, 255, 24, 16, 8);
        assertEquals(3, highBe.cpixelBytes());
        assertEquals(PixelFormat.CpixelLayout.HIGH_3_BYTES, highBe.cpixelLayout());
        assertEquals(0xff112233, PixelReader.readCpixel(new byte[]{0x11, 0x22, 0x33}, 0, highBe));

        // XRGB8888_LE: bits in high 3 bytes (shifts 8, 16, 24) -> 3-byte CPIXEL [R, G, B].
        PixelFormat highLe = new PixelFormat(32, 24, false, true, 255, 255, 255, 8, 16, 24);
        assertEquals(3, highLe.cpixelBytes());
        assertEquals(PixelFormat.CpixelLayout.HIGH_3_BYTES, highLe.cpixelLayout());
        assertEquals(0xff112233, PixelReader.readCpixel(new byte[]{0x11, 0x22, 0x33}, 0, highLe));

        // 32bpp with depth 30 (10-10-10) does not fit in 3 bytes -> 4-byte CPIXEL.
        PixelFormat rgb10 = new PixelFormat(32, 30, false, true, 1023, 1023, 1023, 20, 10, 0);
        assertEquals(4, rgb10.cpixelBytes());
        assertEquals(PixelFormat.CpixelLayout.FULL_PIXEL, rgb10.cpixelLayout());
        int fullRed10 = 1023 << 20;
        byte[] raw10 = {(byte) fullRed10, (byte) (fullRed10 >>> 8), (byte) (fullRed10 >>> 16), (byte) (fullRed10 >>> 24)};
        assertEquals(0xffff0000, PixelReader.readCpixel(raw10, 0, rgb10));

        // 16bpp always keeps 2-byte CPIXEL.
        assertEquals(2, PixelFormat.RGB565_LE.cpixelBytes());
        assertEquals(PixelFormat.CpixelLayout.FULL_PIXEL, PixelFormat.RGB565_LE.cpixelLayout());
    }

    @Test public void pixelFormatRejectsInvalidConfigurationsAndSerializesWireMessage() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(24, 24, false, true, 255, 255, 255, 16, 8, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(16, 24, false, true, 31, 63, 31, 11, 5, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(16, 16, false, false, 31, 63, 31, 11, 5, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(16, 16, false, true, 31, 63, 31, 12, 5, 0));

        // P2 Issue 5: non-contiguous max values (not 2^k - 1).
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(16, 16, false, true, 10, 63, 31, 11, 5, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(32, 24, false, true, 255, 200, 255, 16, 8, 0));

        // P2 Issue 5: overlapping RGB channel bit masks (red bits 10..14 overlap green bits 5..10).
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(16, 16, false, true, 31, 63, 31, 10, 5, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(32, 24, false, true, 255, 255, 255, 12, 8, 0));

        // P2 Issue 5: total RGB effective bits exceed declared depth.
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(16, 15, false, true, 31, 63, 31, 11, 5, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new PixelFormat(32, 16, false, true, 255, 255, 255, 16, 8, 0));

        // Valid RGB555 (5+5+5 = 15 <= depth 15) must still be accepted cleanly.
        PixelFormat rgb555 = new PixelFormat(16, 15, true, true, 31, 31, 31, 10, 5, 0);
        assertEquals(2, rgb555.bytesPerPixel());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PixelFormat.RGB565_LE.writeSetPixelFormat(new DataOutputStream(out));
        byte[] wire = out.toByteArray();
        assertEquals(20, wire.length);
        assertEquals(0, wire[0]);
        assertEquals(16, wire[4]);
        assertEquals(16, wire[5]);
        assertEquals(0, wire[6]);
        assertEquals(1, wire[7]);
    }
}
