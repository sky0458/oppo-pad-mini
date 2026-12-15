package io.github.externalvnc.repo.manager.media;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Writes four-byte length-prefixed compressed NAL units directly into a codec input. */
final class CodecAccessUnit {
    private static final int MAX_NALS = 4096;
    private static final byte[] START = {0, 0, 0, 1};

    private CodecAccessUnit() { }

    /**
     * Replaces each length with an Annex B start code in the mandatory codec copy. No staging
     * AU or per-NAL objects. The source remains unchanged. A rejected destination is unqueued:
     * its position is restored, but bytes previously written into it are unspecified.
     */
    static boolean write(ByteBuffer source, ByteBuffer target) {
        int size = source.remaining();
        if (size <= Integer.BYTES || size > EncodedVideoQueue.MAX_BYTES || size > target.remaining()
                || target.isReadOnly()) return false;
        var reader = source.duplicate().order(ByteOrder.BIG_ENDIAN);
        int targetStart = target.position(), sourceEnd = reader.limit();
        int nalCount = 0;
        while (reader.hasRemaining()) {
            int length = (++nalCount <= MAX_NALS && reader.remaining() >= Integer.BYTES) ? reader.getInt() : 0;
            if (length <= 0 || length > reader.remaining()) {
                target.position(targetStart);
                return false;
            }
            reader.limit(reader.position() + length);
            target.put(START).put(reader);
            reader.limit(sourceEnd);
        }
        return true;
    }
}
