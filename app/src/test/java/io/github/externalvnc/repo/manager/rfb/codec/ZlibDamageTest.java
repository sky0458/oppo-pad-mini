package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;
import org.junit.Test;
import static org.junit.Assert.*;

public class ZlibDamageTest {
    @Test public void rgb888And565PreservePixelsAndConservativeDamageAcrossPersistentRectangles() throws Exception {
        for (PixelFormat format : List.of(PixelFormat.RGB888_LE, PixelFormat.RGB565_LE)) verify(format);
    }

    private static void verify(PixelFormat format) throws Exception {
        int width = 641, height = 371, x = 7, y = 9, w = 620, h = 350;
        var fb = new FramebufferState();
        fb.resize(width, height);
        var context = new DecodeContext(format, fb, System::nanoTime, true);
        var def = new Deflater(Deflater.BEST_SPEED);
        byte[] raw = new byte[w * h * format.bytesPerPixel()];
        try (var decoder = new ZlibDecoder()) {
            var header = new RectangleHeader(x, y, w, h, EncodingId.ZLIB);
            var first = decode(decoder, def, context, header, raw);
            assertEquals((long) w * h, first.pixelCount());
            assertFalse(fb.isComplete());
            fb.markValid(0, 0, width, height);
            for (int row = 103; row < 107; row++)
                for (int col = 317; col < 323; col++)
                    Arrays.fill(raw, (row * w + col) * format.bytesPerPixel(),
                            (row * w + col + 1) * format.bytesPerPixel(), (byte) 0xff);
            var sparse = decode(decoder, def, context, header, raw);
            assertEquals(List.of(new DecodeResult.DirtyRect(x + 317, y + 103, 6, 4)), sparse.dirtyRects());
            assertEquals(24, sparse.pixelCount());
            assertEquals(raw.length, sparse.rawReferenceBytes());
            assertPixels(fb, format, x, y, w, h, raw);
            var unchanged = decode(decoder, def, context, header, raw);
            assertEquals((long) w * h, unchanged.pixelCount());
            Arrays.fill(raw, (byte) 0x55);
            var dense = decode(decoder, def, context, header, raw);
            assertEquals((long) w * h, dense.pixelCount());
            assertPixels(fb, format, x, y, w, h, raw);
            Arrays.fill(raw, (byte) 0x55);
            Arrays.fill(raw, (w * (h - 1) + w - 1) * format.bytesPerPixel(), raw.length, (byte) 0);
            var last = decode(decoder, def, context, header, raw);
            assertEquals(List.of(new DecodeResult.DirtyRect(x + w - 1, y + h - 1, 1, 1)), last.dirtyRects());
            assertPixels(fb, format, x, y, w, h, raw);
        } finally {
            def.end();
        }
    }

    private static DecodeResult decode(ZlibDecoder decoder, Deflater def, DecodeContext context,
                                       RectangleHeader header, byte[] raw) throws Exception {
        def.setInput(raw);
        var compressed = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int count;
        do {
            count = def.deflate(chunk, 0, chunk.length, Deflater.SYNC_FLUSH);
            compressed.write(chunk, 0, count);
        } while (count == chunk.length);
        var wire = new ByteArrayOutputStream();
        var out = new DataOutputStream(wire);
        out.writeInt(compressed.size());
        compressed.writeTo(out);
        return decoder.decode(new DataInputStream(new ByteArrayInputStream(wire.toByteArray())), header, context);
    }

    private static void assertPixels(FramebufferState fb, PixelFormat format, int x, int y,
                                     int w, int h, byte[] raw) {
        int stride = format.bytesPerPixel();
        for (int row = 0; row < h; row++)
            for (int col = 0; col < w; col++)
                assertEquals(PixelReader.readPixel(raw, (row * w + col) * stride, format),
                        fb.pixels()[(y + row) * fb.width() + x + col]);
    }
}
