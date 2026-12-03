package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Independent pure-Java RFB ZRLE decoder implementing RFC 6143 §7.7.6 (encoding 16).
 * Uses a dedicated persistent zlib Inflater and bounded streaming decompression with reusable
 * tile scratch buffers to avoid full-rectangle decompressed allocations.
 */
public final class ZrleDecoder implements RectangleDecoder {
    private static final int TILE_SIZE = 64;
    private static final int INFLATE_CHUNK_BYTES = 32 * 1024;
    private static final long MAX_COMPRESSED_OVERHEAD = 65536L;
    private static final long MAX_COMPRESSED_BYTES = 128L * 1024 * 1024;

    private Inflater inflater;
    private byte[] compressedScratch = new byte[0];
    private final byte[] inflateBuffer = new byte[INFLATE_CHUNK_BYTES];
    private final int[] tilePixels = new int[TILE_SIZE * TILE_SIZE];
    private final int[] palette = new int[128];
    private final byte[] packedRowScratch = new byte[TILE_SIZE];
    private final byte[] flushScratch = new byte[32];
    private boolean closed;

    private int bufPos;
    private int bufLimit;
    private long inflatedBytes;
    private long maxInflatedBytes;

    @Override public int encodingId() { return EncodingId.ZRLE; }

    @Override public DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context)
            throws IOException {
        if (closed) throw new IllegalStateException("ZrleDecoder is closed");
        context.validateBounds(header);
        PixelFormat format = context.pixelFormat();
        FramebufferState framebuffer = context.framebuffer();
        int x = header.x(), y = header.y(), w = header.width(), h = header.height();
        int cpixelBytes = format.cpixelBytes();

        long tilesX = (w + (long) TILE_SIZE - 1) / TILE_SIZE;
        long tilesY = (h + (long) TILE_SIZE - 1) / TILE_SIZE;
        long tileCount = tilesX * tilesY;
        long totalPixels = (long) w * h;
        // Worst-case legal RFC 6143 uncompressed size per tile covers Raw, Plain RLE and Palette RLE.
        long derivedMaxInflated = tileCount * (1L + 127L * cpixelBytes) + totalPixels * (cpixelBytes + 2L);
        long maxCompressed = Math.min(MAX_COMPRESSED_BYTES, derivedMaxInflated + MAX_COMPRESSED_OVERHEAD);

        long startNs = context.nowNanos();
        long compressedLenLong = Integer.toUnsignedLong(in.readInt());
        if (compressedLenLong < 1 || compressedLenLong > maxCompressed) {
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ZRLE,
                    "Invalid ZRLE compressed length=" + compressedLenLong);
        }
        int compressedLen = (int) compressedLenLong;
        if (compressedScratch.length < compressedLen) {
            compressedScratch = new byte[compressedLen];
        }
        in.readFully(compressedScratch, 0, compressedLen);
        long readDoneNs = context.nowNanos();

        if (inflater == null) {
            inflater = new Inflater();
        }
        if (!inflater.needsInput()) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ZRLE,
                    "Previous ZRLE rectangle has trailing compressed input");
        }
        inflater.setInput(compressedScratch, 0, compressedLen);
        bufPos = 0;
        bufLimit = 0;
        inflatedBytes = 0;
        maxInflatedBytes = derivedMaxInflated;

        int[] fbPixels = framebuffer.pixels();
        int fbWidth = framebuffer.width();
        try {
            for (int ty = 0; ty < h; ty += TILE_SIZE) {
                int th = Math.min(TILE_SIZE, h - ty);
                for (int tx = 0; tx < w; tx += TILE_SIZE) {
                    int tw = Math.min(TILE_SIZE, w - tx);
                    decodeTile(tw, th, format, cpixelBytes);
                    for (int row = 0; row < th; row++) {
                        System.arraycopy(tilePixels, row * tw, fbPixels, (y + ty + row) * fbWidth + (x + tx), tw);
                    }
                }
            }
            verifyStreamBoundary();
        } catch (DataFormatException error) {
            throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ZRLE,
                    "Invalid ZRLE zlib stream", error);
        }

        long doneNs = context.nowNanos();
        framebuffer.markValid(x, y, w, h);
        long rawReferenceBytes = totalPixels * format.bytesPerPixel();
        return new DecodeResult(EncodingId.ZRLE, x, y, w, h, 4L + compressedLen,
                Math.max(0L, readDoneNs - startNs), Math.max(0L, doneNs - readDoneNs), rawReferenceBytes);
    }

    private void decodeTile(int tw, int th, PixelFormat format, int cpixelBytes)
            throws DecodeException, DataFormatException {
        int area = tw * th;
        int sub = readUnsignedByte();
        if (sub == 0) {
            // Raw tile
            for (int i = 0; i < area; i++) {
                tilePixels[i] = readCpixel(format, cpixelBytes);
            }
            return;
        }
        if (sub == 1) {
            // Solid color tile
            int color = readCpixel(format, cpixelBytes);
            Arrays.fill(tilePixels, 0, area, color);
            return;
        }
        if (sub >= 2 && sub <= 16) {
            decodePackedPaletteTile(sub, tw, th, format, cpixelBytes);
            return;
        }
        if (sub == 128) {
            decodePlainRleTile(area, format, cpixelBytes);
            return;
        }
        if (sub >= 130) {
            decodePaletteRleTile(sub - 128, area, format, cpixelBytes);
            return;
        }
        // Subencodings 17..127 and 129 are explicitly unused in RFC 6143 §7.7.6.
        throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ZRLE,
                "Invalid ZRLE subencoding=" + sub);
    }

    private void decodePackedPaletteTile(int paletteSize, int tw, int th,
                                         PixelFormat format, int cpixelBytes)
            throws DecodeException, DataFormatException {
        for (int i = 0; i < paletteSize; i++) {
            palette[i] = readCpixel(format, cpixelBytes);
        }
        if (paletteSize == 2) {
            int rowBytes = (tw + 7) >>> 3;
            for (int ry = 0; ry < th; ry++) {
                readBytes(packedRowScratch, rowBytes);
                int rowOffset = ry * tw;
                for (int rx = 0; rx < tw; rx++) {
                    int b = packedRowScratch[rx >>> 3] & 0xff;
                    int index = (b >>> (7 - (rx & 7))) & 1;
                    tilePixels[rowOffset + rx] = palette[index];
                }
            }
        } else if (paletteSize <= 4) {
            int rowBytes = (tw + 3) >>> 2;
            for (int ry = 0; ry < th; ry++) {
                readBytes(packedRowScratch, rowBytes);
                int rowOffset = ry * tw;
                for (int rx = 0; rx < tw; rx++) {
                    int b = packedRowScratch[rx >>> 2] & 0xff;
                    int index = (b >>> (6 - ((rx & 3) << 1))) & 3;
                    if (index >= paletteSize) {
                        throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ZRLE,
                                "ZRLE 2-bit palette index out of bounds: " + index + " >= " + paletteSize);
                    }
                    tilePixels[rowOffset + rx] = palette[index];
                }
            }
        } else {
            int rowBytes = (tw + 1) >>> 1;
            for (int ry = 0; ry < th; ry++) {
                readBytes(packedRowScratch, rowBytes);
                int rowOffset = ry * tw;
                for (int rx = 0; rx < tw; rx++) {
                    int b = packedRowScratch[rx >>> 1] & 0xff;
                    int index = ((rx & 1) == 0 ? (b >>> 4) : b) & 0x0f;
                    if (index >= paletteSize) {
                        throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ZRLE,
                                "ZRLE 4-bit palette index out of bounds: " + index + " >= " + paletteSize);
                    }
                    tilePixels[rowOffset + rx] = palette[index];
                }
            }
        }
    }

    private void decodePlainRleTile(int area, PixelFormat format, int cpixelBytes)
            throws DecodeException, DataFormatException {
        int pos = 0;
        while (pos < area) {
            int color = readCpixel(format, cpixelBytes);
            int run = readRleRunLength(area - pos);
            Arrays.fill(tilePixels, pos, pos + run, color);
            pos += run;
        }
    }

    private void decodePaletteRleTile(int paletteSize, int area, PixelFormat format, int cpixelBytes)
            throws DecodeException, DataFormatException {
        for (int i = 0; i < paletteSize; i++) {
            palette[i] = readCpixel(format, cpixelBytes);
        }
        int pos = 0;
        while (pos < area) {
            int b = readUnsignedByte();
            int index = b & 0x7f;
            if (index >= paletteSize) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ZRLE,
                        "ZRLE RLE palette index out of bounds: " + index + " >= " + paletteSize);
            }
            int run = (b & 0x80) == 0 ? 1 : readRleRunLength(area - pos);
            int color = palette[index];
            if (run == 1) {
                tilePixels[pos++] = color;
            } else {
                Arrays.fill(tilePixels, pos, pos + run, color);
                pos += run;
            }
        }
    }

    private int readRleRunLength(int remainingPixels) throws DecodeException, DataFormatException {
        int run = 1;
        int b;
        do {
            b = readUnsignedByte();
            run += b;
            if (run > remainingPixels) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ZRLE,
                        "ZRLE RLE run exceeds tile boundary: " + run + " > " + remainingPixels);
            }
        } while (b == 255);
        return run;
    }

    private int readUnsignedByte() throws DecodeException, DataFormatException {
        ensureAvailable(1);
        return inflateBuffer[bufPos++] & 0xff;
    }

    private int readCpixel(PixelFormat format, int cpixelBytes) throws DecodeException, DataFormatException {
        ensureAvailable(cpixelBytes);
        int argb = PixelReader.readCpixel(inflateBuffer, bufPos, format);
        bufPos += cpixelBytes;
        return argb;
    }

    private void readBytes(byte[] dst, int length) throws DecodeException, DataFormatException {
        int offset = 0;
        while (offset < length) {
            if (bufPos == bufLimit) ensureAvailable(1);
            int chunk = Math.min(length - offset, bufLimit - bufPos);
            System.arraycopy(inflateBuffer, bufPos, dst, offset, chunk);
            bufPos += chunk;
            offset += chunk;
        }
    }

    private void ensureAvailable(int needed) throws DecodeException, DataFormatException {
        if (bufLimit - bufPos >= needed) return;
        int remaining = bufLimit - bufPos;
        if (remaining > 0) {
            System.arraycopy(inflateBuffer, bufPos, inflateBuffer, 0, remaining);
        }
        bufPos = 0;
        bufLimit = remaining;
        while (bufLimit < needed) {
            int count = inflater.inflate(inflateBuffer, bufLimit, inflateBuffer.length - bufLimit);
            if (count == 0) {
                throw new DecodeException(DecodeException.Reason.TRUNCATED_STREAM, EncodingId.ZRLE,
                        "Truncated ZRLE compressed payload");
            }
            inflatedBytes += count;
            if (inflatedBytes > maxInflatedBytes) {
                throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, EncodingId.ZRLE,
                        "ZRLE decompressed size exceeded bound=" + maxInflatedBytes);
            }
            bufLimit += count;
        }
    }

    private void verifyStreamBoundary() throws DecodeException, DataFormatException {
        if (bufPos < bufLimit) {
            throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ZRLE,
                    "Extra decompressed ZRLE bytes=" + (bufLimit - bufPos));
        }
        while (!inflater.needsInput()) {
            int before = inflater.getRemaining();
            int count = inflater.inflate(flushScratch);
            if (count != 0) {
                throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ZRLE,
                        "Extra decompressed ZRLE data after final tile");
            }
            if (!inflater.needsInput() && before == inflater.getRemaining()) {
                throw new DecodeException(DecodeException.Reason.CORRUPT_STREAM, EncodingId.ZRLE,
                        "Invalid ZRLE zlib stream boundary");
            }
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (inflater != null) {
            inflater.end();
            inflater = null;
        }
        compressedScratch = new byte[0];
    }
}
