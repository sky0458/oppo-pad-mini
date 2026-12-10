package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsPacketReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

/** Native rectangle dispatch and exact wire/decode accounting; no Java canonical surface. */
final class NativeWireRectangles {
    private final NativeFrameSession session;
    private final NativeWireGeometry geometry;
    private final NativeLosslessReader lossless;
    private final DecodeContext context;
    private final boolean apple;
    private final NativeReaderTiming timing;

    NativeWireRectangles(NativeFrameSession session, NativeWireGeometry geometry, NativeLosslessReader lossless,
                         DecodeContext context, boolean apple, NativeReaderTiming timing) {
        this.session = session;
        this.geometry = geometry;
        this.lossless = lossless;
        this.context = context;
        this.apple = apple;
        this.timing = timing;
    }

    DecodeResult decode(DataInputStream in, RectangleHeader h) throws IOException {
        ByteBuffer wire = geometry.buffer();
        if (h.encodingId() == EncodingId.ARD_MVS && apple) return mvs(in, h, wire);
        geometry.validate(h);
        return switch (h.encodingId()) {
            case EncodingId.RAW -> lossless.raw(in, h, wire);
            case EncodingId.ZLIB -> lossless.compressed(in, h, false);
            case EncodingId.ZRLE -> lossless.zrle(in, h, wire);
            case EncodingId.COPY_RECT -> copy(in, h);
            case EncodingId.ARD_THOUSANDS -> {
                if (!apple) throw unsupported(h);
                yield lossless.compressed(in, h, true);
            }
            default -> throw unsupported(h);
        };
    }

    private DecodeResult copy(DataInputStream in, RectangleHeader h) throws IOException {
        var progress = context.progress();
        long started = context.nowNanos();
        progress.onRectangleStart(h.encodingId(), h.width(), h.height(), 4, started);
        int sourceX = in.readUnsignedShort();
        int sourceY = in.readUnsignedShort();
        long readDone = context.nowNanos();
        progress.onPayloadConsumed(4, readDone);
        progress.onPayloadCompleted(readDone);
        session.copyRect(sourceX, sourceY, h.x(), h.y(), h.width(), h.height());
        long done = context.nowNanos();
        progress.onDecodeProgress(0, (long) h.width() * h.height(), done);
        return new DecodeResult(h.encodingId(), h.x(), h.y(), h.width(), h.height(),
                4, Math.max(0, readDone - started), Math.max(0, done - readDone), 0);
    }

    private DecodeResult mvs(DataInputStream in, RectangleHeader h, ByteBuffer wire) throws IOException {
        timing.startRead();
        long started = context.nowNanos();
        long length = Integer.toUnsignedLong(in.readInt());
        if (length < 1 || length > MvsPacketReader.maxPayloadBytes(h.width(), h.height())
                || length > wire.capacity())
            throw new DecodeException(DecodeException.Reason.INVALID_LENGTH, h.encodingId(), "Invalid MVS payload");
        var progress = context.progress();
        progress.onRectangleStart(h.encodingId(), h.width(), h.height(), length, context.nowNanos());
        NativeLosslessReader.readDirect(in, wire, (int) length, context);
        timing.endRead();
        long readDone = context.nowNanos();
        progress.onPayloadCompleted(readDone);
        int type = wire.get(0) & 255;
        boolean quant = type == MvsPacketReader.UPDATE_QUANTIZATION;
        if (!quant) geometry.validate(h);
        int tiles = quant ? 0 : ((h.width() + 7) / 8) * ((h.height() + 7) / 8);
        timing.startDecode();
        long changed = session.mvs(h.x(), h.y(), h.width(), h.height(), wire, (int) length);
        timing.endDecode(type, length, tiles);
        long done = context.nowNanos();
        progress.onDecodeProgress(length, tiles, done);
        DecodeEffect effect = quant ? DecodeEffect.STATE_UPDATE
                : changed == 0 ? DecodeEffect.NO_PIXEL_CHANGE : DecodeEffect.PIXEL_UPDATE;
        // MVS affected positions are not color equality or exact changed-tile counts.
        return new DecodeResult(h.encodingId(), effect, h.x(), h.y(), h.width(), h.height(),
                length + 4, Math.max(0, readDone - started), Math.max(0, done - readDone),
                0, changed, List.of(), tiles, 0);
    }

    private static DecodeException unsupported(RectangleHeader h) {
        return new DecodeException(DecodeException.Reason.UNKNOWN_ENCODING, h.encodingId(), "Unsupported native pixel encoding");
    }
}
