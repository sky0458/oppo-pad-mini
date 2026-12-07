package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.Deflater;

public final class NativeZlibStreamCheck {
    public static void main(String[] args) throws Exception {
        var pixels = new NativePixelBridge();
        if (!pixels.prepare()) throw new AssertionError("Native scratch unavailable");
        var fb = new FramebufferState();
        fb.resize(16, 16);
        var context = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, false);
        var def = new Deflater(Deflater.NO_COMPRESSION);
        try (var stream = open(pixels)) {
            Random rng = new Random(184);
            for (int size : new int[]{32750, 32768, 32790, 65600, 262144, 270001}) {
                byte[] input = new byte[size];
                rng.nextBytes(input);
                var reader = reader(sync(def, input), stream, context);
                byte[] output = new byte[size];
                reader.inflateFully(output, size);
                reader.finishAndVerifyBoundary();
                if (!Arrays.equals(input, output)) throw new AssertionError("persistent stream mismatch");
            }
        } finally { def.end(); }
        byte[] pending = {0x78, (byte) 0xda, 0x62, 0x60, 0x18, 0x05};
        try (var stream = open(pixels)) {
            var reader = reader(pending, stream, context);
            reader.inflateFully(new byte[200], 200);
            reject(reader::finishAndVerifyBoundary, DecodeException.Reason.INVALID_DATA);
        }
        try (var stream = open(pixels)) {
            byte[] dict = {0x78, (byte) 0xbb, 0, 0, 0, 1};
            var reader = reader(dict, stream, context);
            reject(() -> reader.inflateFully(new byte[4], 4), DecodeException.Reason.CORRUPT_STREAM);
        }
        var shortDef = new Deflater();
        try (var stream = open(pixels)) {
            var reader = reader(sync(shortDef, new byte[]{1,2,3,4}), stream, context);
            reject(() -> reader.inflateFully(new byte[8], 8), DecodeException.Reason.TRUNCATED_STREAM);
        } finally { shortDef.end(); }
        var fin = new Deflater();
        try (var stream = open(pixels)) {
            fin.setInput(new byte[]{1,2,3,4});
            fin.finish();
            byte[] buf = new byte[64];
            int n = fin.deflate(buf);
            var reader = reader(Arrays.copyOf(buf, n + 4), stream, context);
            reader.inflateFully(new byte[4], 4);
            reject(reader::finishAndVerifyBoundary, DecodeException.Reason.CORRUPT_STREAM);
        } finally { fin.end(); }
        pixels.close();
        System.out.println("PASS native persistent zlib: chunk edges, pending output, dictionary, truncation, trailing input");
    }

    private static NativeZlibInflater open(NativePixelBridge pixels) {
        var stream = NativeZlibInflater.create(pixels, PixelFormat.RGB565_LE);
        if (stream == null) throw new AssertionError("native zlib unavailable");
        return stream;
    }

    private static ZlibChunkedReader reader(byte[] data, NativeZlibInflater stream, DecodeContext context)
            throws Exception {
        return new ZlibChunkedReader(new DataInputStream(new ByteArrayInputStream(data)), stream,
                context, EncodingId.ZLIB, data.length, 0, 0);
    }
    private static byte[] sync(Deflater def, byte[] input) {
        def.setInput(input);
        var out = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        do {
            n = def.deflate(chunk, 0, chunk.length, Deflater.SYNC_FLUSH);
            out.write(chunk, 0, n);
        } while (n == chunk.length);
        return out.toByteArray();
    }
    @FunctionalInterface private interface Check { void run() throws Exception; }
    private static void reject(Check check, DecodeException.Reason expected) throws Exception {
        try {
            check.run();
            throw new AssertionError("accepted invalid stream");
        } catch (DecodeException error) {
            if (error.reason() != expected) throw error;
        }
    }
}
