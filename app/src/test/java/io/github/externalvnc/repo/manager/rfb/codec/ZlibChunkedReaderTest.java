package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.RfbClient;
import io.github.externalvnc.repo.manager.rfb.codec.ard.ArdThousandsDecoder;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Regression suite for FR-01 (ZlibChunkedReader boundary checking):
 * covers exact output exhaustion, needsInput()==true with pending buffered output, extra pixels,
 * truncated streams, preset dictionaries, consecutive rectangles, 32 KiB chunk boundaries,
 * mixed Zlib/ZRLE/ARD Thousands decoding, and frame publication isolation on abnormal rects.
 */
public class ZlibChunkedReaderTest {
    private static DecodeContext contextFor(int w, int h, PixelFormat format) throws DecodeException {
        FramebufferState fb = new FramebufferState();
        fb.resize(w, h);
        return new DecodeContext(format, fb, System::nanoTime, true);
    }

    private static byte[] deflateSync(Deflater def, byte[] raw) {
        def.setInput(raw);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(128, raw.length / 2 + 64));
        byte[] tmp = new byte[8192];
        while (true) {
            int n = def.deflate(tmp, 0, tmp.length, Deflater.SYNC_FLUSH);
            if (n > 0) out.write(tmp, 0, n);
            if (n < tmp.length) break;
        }
        return out.toByteArray();
    }

    @Test public void detectsPendingInternalOutputEvenWhenInflaterNeedsInputIsTrue() throws Exception {
        // Real 6-byte zlib stream (header 78 DA + literal 0x00 + LZ77 259-byte zero match):
        // inflating 200 bytes consumes ALL 6 compressed bytes (so remainingCompressed == 0 AND
        // inflater.needsInput() == true) while 60 more decompressed bytes remain buffered inside Inflater!
        byte[] compressed = {0x78, (byte) 0xda, 0x62, 0x60, 0x18, 0x05};
        Inflater inf = new Inflater();
        try {
            // Place a sentinel byte AFTER compressedLength to also prove reader never reads past declared length.
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            wire.write(compressed);
            wire.write(0xAA);
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(wire.toByteArray()));

            ZlibChunkedReader reader = new ZlibChunkedReader(
                    in, inf, contextFor(16, 16, PixelFormat.RGB565_LE), EncodingId.ZLIB, compressed.length);
            byte[] part = new byte[200];
            reader.inflateFully(part, 200);
            // Confirm we reproduced the exact FR-01 condition: needsInput() == true yet 60 bytes remain buffered!
            assertTrue("Inflater must report needsInput() after consuming all 6 compressed bytes", inf.needsInput());
            assertEquals(0, inf.getRemaining());

            DecodeException err = assertThrows(DecodeException.class, reader::finishAndVerifyBoundary);
            assertEquals(DecodeException.Reason.INVALID_DATA, err.reason());
            assertEquals("Reader must not consume bytes past declared compressedLength", 0xAA, in.readUnsignedByte());
        } finally {
            inf.end();
        }
    }

    @Test public void rejectsPresetDictionaryTruncatedAndFinishedTrailingStreamsWithoutResettingOnCleanRuns()
            throws Exception {
        DecodeContext ctx = contextFor(8, 8, PixelFormat.RGB565_LE);

        // 1. Preset dictionary (Zlib header with FDICT=1: 0x78 0xBB + 4-byte Adler32 dict id).
        Inflater dictInf = new Inflater();
        try {
            byte[] fdict = {0x78, (byte) 0xbb, 0x00, 0x00, 0x00, 0x01};
            ZlibChunkedReader reader = new ZlibChunkedReader(
                    new DataInputStream(new ByteArrayInputStream(fdict)), dictInf, ctx, EncodingId.ZLIB, fdict.length);
            DecodeException err = assertThrows(DecodeException.class, () -> reader.inflateFully(new byte[4], 4));
            assertEquals(DecodeException.Reason.CORRUPT_STREAM, err.reason());
        } finally {
            dictInf.end();
        }

        // 2. Truncated stream (compressed stream ends cleanly with fewer bytes than requested).
        Deflater shortDef = new Deflater();
        Inflater shortInf = new Inflater();
        try {
            byte[] comp = deflateSync(shortDef, new byte[]{1, 2, 3, 4});
            ZlibChunkedReader reader = new ZlibChunkedReader(
                    new DataInputStream(new ByteArrayInputStream(comp)), shortInf, ctx, EncodingId.ZLIB, comp.length);
            DecodeException err = assertThrows(DecodeException.class, () -> reader.inflateFully(new byte[8], 8));
            assertEquals(DecodeException.Reason.TRUNCATED_STREAM, err.reason());
        } finally {
            shortDef.end();
            shortInf.end();
        }

        // 3. Finished stream followed by trailing compressed bytes.
        Deflater finDef = new Deflater();
        Inflater finInf = new Inflater();
        try {
            finDef.setInput(new byte[]{1, 2, 3, 4});
            finDef.finish();
            byte[] buf = new byte[64];
            int n = finDef.deflate(buf);
            byte[] withTrailing = Arrays.copyOf(buf, n + 4);
            withTrailing[n] = 0x11;
            ZlibChunkedReader reader = new ZlibChunkedReader(
                    new DataInputStream(new ByteArrayInputStream(withTrailing)), finInf, ctx,
                    EncodingId.ZLIB, withTrailing.length);
            reader.inflateFully(new byte[4], 4);
            DecodeException err = assertThrows(DecodeException.class, reader::finishAndVerifyBoundary);
            assertEquals(DecodeException.Reason.CORRUPT_STREAM, err.reason());
        } finally {
            finDef.end();
            finInf.end();
        }

        // 4. Clean consecutive rectangles on a single persistent Inflater (exact output exhaustion).
        Deflater persDef = new Deflater(Deflater.BEST_SPEED);
        Inflater persInf = new Inflater();
        try {
            byte[] r1 = new byte[64];
            byte[] r2 = new byte[64];
            Arrays.fill(r1, (byte) 0x2a);
            Arrays.fill(r2, (byte) 0x5c);
            byte[] c1 = deflateSync(persDef, r1);
            byte[] c2 = deflateSync(persDef, r2);
            ByteArrayOutputStream combined = new ByteArrayOutputStream();
            combined.write(c1);
            combined.write(c2);
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(combined.toByteArray()));

            ZlibChunkedReader reader1 = new ZlibChunkedReader(in, persInf, ctx, EncodingId.ZLIB, c1.length);
            byte[] out1 = new byte[64];
            reader1.inflateFully(out1, 64);
            reader1.finishAndVerifyBoundary();
            assertArrayEquals(r1, out1);

            ZlibChunkedReader reader2 = new ZlibChunkedReader(in, persInf, ctx, EncodingId.ZLIB, c2.length);
            byte[] out2 = new byte[64];
            reader2.inflateFully(out2, 64);
            reader2.finishAndVerifyBoundary();
            assertArrayEquals(r2, out2);
        } finally {
            persDef.end();
            persInf.end();
        }
    }

    @Test public void handlesExact32KiBChunkBoundariesAndMixedEncodings() throws Exception {
        // Test exact chunk sizes: 32767, 32768, 32769 compressed bytes + mixed Zlib/ZRLE/ARD Thousands.
        int[] targetRawSizes = {32750, 32768, 32790, 65600};
        Random rng = new Random(140101L);
        DecodeContext ctx = contextFor(256, 128, PixelFormat.RGB565_LE);
        Deflater def = new Deflater(Deflater.NO_COMPRESSION); // Predictable ~1:1 size crossing 32 KiB boundaries.
        Inflater inf = new Inflater();
        try {
            for (int size : targetRawSizes) {
                byte[] src = new byte[size];
                rng.nextBytes(src);
                byte[] comp = deflateSync(def, src);
                ZlibChunkedReader reader = new ZlibChunkedReader(
                        new DataInputStream(new ByteArrayInputStream(comp)), inf, ctx, EncodingId.ZLIB, comp.length);
                byte[] dst = new byte[size];
                reader.inflateFully(dst, size);
                reader.finishAndVerifyBoundary();
                assertArrayEquals("Mismatch for size=" + size, src, dst);
            }
        } finally {
            def.end();
            inf.end();
        }

        // Mixed Zlib + ZRLE + ARD Thousands on same DecodeContext with extra-data rejection on ARD Thousands.
        FramebufferState fb = new FramebufferState();
        fb.resize(16, 16);
        DecodeContext mixedCtx = new DecodeContext(PixelFormat.RGB565_LE, fb, System::nanoTime, true);
        Deflater zDef = new Deflater(Deflater.BEST_COMPRESSION);
        Deflater zrleDef = new Deflater(Deflater.BEST_COMPRESSION);
        Deflater ardDef = new Deflater(Deflater.BEST_COMPRESSION);
        try (ZlibDecoder zlib = new ZlibDecoder();
             ZrleDecoder zrle = new ZrleDecoder();
             ArdThousandsDecoder ard = new ArdThousandsDecoder()) {
            byte[] zComp = deflateSync(zDef, new byte[16 * 8 * 2]);
            ByteArrayOutputStream zw = new ByteArrayOutputStream();
            new DataOutputStream(zw).writeInt(zComp.length);
            zw.write(zComp);
            zlib.decode(new DataInputStream(new ByteArrayInputStream(zw.toByteArray())),
                    new RectangleHeader(0, 0, 16, 8, EncodingId.ZLIB), mixedCtx);

            byte[] zrComp = deflateSync(zrleDef, new byte[]{1, 0x00, (byte) 0xf8});
            ByteArrayOutputStream zrw = new ByteArrayOutputStream();
            new DataOutputStream(zrw).writeInt(zrComp.length);
            zrw.write(zrComp);
            zrle.decode(new DataInputStream(new ByteArrayInputStream(zrw.toByteArray())),
                    new RectangleHeader(0, 8, 8, 8, EncodingId.ZRLE), mixedCtx);

            // ARD Thousands with extra compressed zeros (needsInput()==true with pending internal bytes) -> MUST fail!
            byte[] ardExtra = deflateSync(ardDef, new byte[8 * 8 * 2 + 64]);
            ByteArrayOutputStream aw = new ByteArrayOutputStream();
            new DataOutputStream(aw).writeInt(ardExtra.length);
            aw.write(ardExtra);
            DecodeException err = assertThrows(DecodeException.class, () ->
                    ard.decode(new DataInputStream(new ByteArrayInputStream(aw.toByteArray())),
                            new RectangleHeader(8, 8, 8, 8, EncodingId.ARD_THOUSANDS), mixedCtx));
            assertEquals(DecodeException.Reason.INVALID_DATA, err.reason());
        } finally {
            zDef.end();
            zrleDef.end();
            ardDef.end();
        }
    }

    @Test public void rfbClientIsolatesAndNeverPublishesFrameWhenExtraDecompressedOutputOccurs() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Future<?> peer = threads.submit(() -> {
                Deflater def = new Deflater(Deflater.BEST_COMPRESSION);
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                    out.writeBytes("RFB 003.008\n"); out.flush();
                    in.readFully(new byte[12]);
                    out.writeByte(1); out.writeByte(1); out.flush();
                    assertEquals(1, in.readUnsignedByte());
                    out.writeInt(0); out.flush();
                    assertEquals(1, in.readUnsignedByte());
                    out.writeShort(16); out.writeShort(16); out.write(new byte[16]);
                    out.writeInt(4); out.writeBytes("Test"); out.flush();
                    in.readFully(new byte[20]); // SetPixelFormat
                    assertEquals(2, in.readUnsignedByte()); in.readUnsignedByte();
                    int encCount = in.readUnsignedShort();
                    for (int i = 0; i < encCount; i++) in.readInt();
                    assertEquals(3, in.readUnsignedByte()); in.readFully(new byte[9]); // FBU req

                    // Send 16x16 Zlib rect whose compressed stream decompresses to 1024 bytes instead of 512 bytes!
                    // Compressed size is ~18 bytes, so needsInput() becomes true while 512 extra bytes remain buffered!
                    byte[] badZlib = deflateSync(def, new byte[1024]);
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    out.writeShort(0); out.writeShort(0); out.writeShort(16); out.writeShort(16);
                    out.writeInt(EncodingId.ZLIB);
                    out.writeInt(badZlib.length);
                    out.write(badZlib);
                    out.flush();
                    in.read();
                    return null;
                } finally {
                    def.end();
                }
            });

            AtomicInteger publishedFrames = new AtomicInteger();
            AtomicReference<BusinessException> failure = new AtomicReference<>();
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String n, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] px) { publishedFrames.incrementAndGet(); }
                @Override public void onError(BusinessException e) { failure.set(e); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel l, String m) { }
            })) {
                client.setEncodingMode(EncodingMode.COMPATIBLE);
                client.runBlocking();
            }
            peer.get(5, TimeUnit.SECONDS);
            assertEquals("Abnormal extra-output rect must not publish tainted framebuffer", 0, publishedFrames.get());
            assertNotNull(failure.get());
            assertEquals(BusinessException.Code.PROTOCOL_ERROR, failure.get().code());
            assertNotNull(failure.get().encodingFailure());
            assertEquals("INVALID_DATA", failure.get().encodingFailure().reason);
        } finally {
            threads.shutdownNow();
        }
    }
}
