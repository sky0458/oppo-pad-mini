package io.github.externalvnc.repo.manager.mediacodec;

import io.github.externalvnc.repo.VideoProofDevice.Failure;
import io.github.externalvnc.repo.VideoProofDevice.Fault;
import java.nio.ByteBuffer;

/** Four well-separated luma samples in the generated 64x64 picture, bounds-checked against its plane. */
final class LumaFrameMarker {
    private LumaFrameMarker() { }

    static int read(ByteBuffer plane, int rowStride, int pixelStride, int left, int top) throws Failure {
        if (rowStride <= 0 || pixelStride <= 0 || left < 0 || top < 0) throw new Failure(Fault.OUTPUT);
        int marker = 0;
        for (int bit = 0; bit < 4; bit++) {
            long x = (long) left + 16 + (bit & 1) * 32;
            long y = (long) top + 16 + (bit >> 1) * 32;
            long column = x * pixelStride;
            if (column >= rowStride) throw new Failure(Fault.OUTPUT);
            long index = plane.position() + y * rowStride + column;
            if (index < plane.position() || index >= plane.limit()) throw new Failure(Fault.OUTPUT);
            int sample = plane.get((int) index) & 255;
            if (sample >= 160) marker |= 1 << bit;
            else if (sample > 96) throw new Failure(Fault.CONTENT);
        }
        return marker;
    }
}
