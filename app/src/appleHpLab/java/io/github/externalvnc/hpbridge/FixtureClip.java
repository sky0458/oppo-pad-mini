// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import io.github.externalvnc.R;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Exactly the pre-existing repository-generated AVC fixture, not a remote feed. */
final class FixtureClip implements AutoCloseable {
    private static final int SAMPLE_LIMIT = 65_536;
    private static final byte[] START = {0, 0, 0, 1};
    private final byte[] sps, pps;
    private final ByteBuffer[] annex;
    private int position;
    private int generation = 1;
    private int restarts;
    private long nextAt;

    private FixtureClip(byte[] sps, byte[] pps, ByteBuffer[] annex) {
        this.sps = sps;
        this.pps = pps;
        this.annex = annex;
    }

    static FixtureClip open(Context context) throws IOException {
        MediaExtractor media = new MediaExtractor();
        try (var afd = context.getResources().openRawResourceFd(R.raw.hp_codec_proof)) {
            if (afd == null) throw new IOException("Fixture not packaged as a raw resource");
            media.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            if (media.getTrackCount() != 1) throw new IOException("Fixture track count");
            MediaFormat format = media.getTrackFormat(0);
            if (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(format.getString(MediaFormat.KEY_MIME))
                    || format.getInteger(MediaFormat.KEY_WIDTH) != 64
                    || format.getInteger(MediaFormat.KEY_HEIGHT) != 64)
                throw new IOException("Fixture format");
            byte[] sps = nal(format.getByteBuffer("csd-0"), 7);
            byte[] pps = nal(format.getByteBuffer("csd-1"), 8);
            media.selectTrack(0);
            ByteBuffer raw = ByteBuffer.allocateDirect(SAMPLE_LIMIT);
            ByteBuffer[] samples = new ByteBuffer[8];
            for (int i = 0; i < samples.length; i++) {
                raw.clear();
                int n = media.readSampleData(raw, 0);
                if (n <= 0 || n > SAMPLE_LIMIT || media.getSampleTime() != i * 125_000L
                        || ((media.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) != (i % 4 == 0)) {
                    throw new IOException("Fixture sample sequence");
                }
                raw.position(0).limit(n);
                samples[i] = annexB(raw);
                media.advance();
            }
            if (media.getSampleTime() != -1) throw new IOException("Extra fixture sample");
            return new FixtureClip(sps, pps, samples);
        } finally {
            media.release();
        }
    }

    byte[] sps() { return sps; }
    byte[] pps() { return pps; }

    int generation() { return generation; }

    void advanceGeneration() {
        if (generation != 1) return;
        position = 4; // New, independently decodable GOP; frames 3/4 deliberately not fed.
        generation = 2;
        restarts = 0;
        nextAt = 0;
    }

    void pump(long attempt, boolean notYetBound) throws IOException {
        int end = generation == 1 ? 2 : 8;
        long now = SystemClock.uptimeMillis();
        if (now < nextAt) return;
        if (position >= end) {
            if (generation == 2 || !notYetBound || restarts++ >= 3) return;
            // An initial hardware configure may have outlived its first AU.
            // No motion or credentials here: this is explicitly local data.
            position = 0;
        }
        ByteBuffer sample = annex[position];
        int result = HpNative.feedFixture(attempt, sample, sample.limit(),
                125_000L * position, position % 4 == 0, generation);
        if (result == HpNative.WAIT && restarts++ < 3) {
            position = generation == 1 ? 0 : 4;
            nextAt = now + 20;
            return;
        }
        if (result != HpNative.OK) throw new IOException("Fixture native queue rejected a known complete sample");
        position++;
        nextAt = now + 125;
    }

    static int marker(long pts, int generation) {
        if (pts < 0 || pts % 125_000 != 0) return -1;
        long n = pts / 125_000 + 1;
        if ((generation == 1 && n >= 1 && n <= 2) || (generation == 2 && n >= 5 && n <= 8)) return (int)n;
        return -1;
    }

    private static byte[] nal(ByteBuffer raw, int type) throws IOException {
        if (raw == null || raw.remaining() < 5 || raw.remaining() > 16_384) throw new IOException("Fixture CSD");
        ByteBuffer v = raw.duplicate();
        if (v.get() != 0 || v.get() != 0) throw new IOException("Fixture CSD prefix");
        byte c = v.get();
        if (c != 1 && (c != 0 || v.get() != 1)) throw new IOException("Fixture CSD start");
        if ((v.get(v.position()) & 31) != type) throw new IOException("Fixture CSD type");
        byte[] bytes = new byte[v.remaining()];
        v.get(bytes);
        return bytes;
    }

    private static ByteBuffer annexB(ByteBuffer input) throws IOException {
        if (input.remaining() < 5) throw new IOException("Fixture AU too small");
        ByteBuffer target = ByteBuffer.allocateDirect(input.remaining());
        if (input.getInt(0) == 1) {
            target.put(input);
        } else if (input.get(0) == 0 && input.get(1) == 0 && input.get(2) == 1) {
            target = ByteBuffer.allocateDirect(input.remaining() + 1);
            target.put((byte)0).put(input);
        } else {
            while (input.remaining() > 4) {
                int n = input.getInt();
                if (n <= 0 || n > input.remaining()) throw new IOException("Fixture NAL size");
                int end = input.position() + n;
                int limit = input.limit();
                input.limit(end);
                target.put(START).put(input);
                input.limit(limit);
            }
            if (input.hasRemaining()) throw new IOException("Fixture leftover bytes");
        }
        target.flip();
        return target;
    }

    @Override public void close() {
        // MediaExtractor was retired before publication. Direct buffers are
        // bounded by the eight known samples and released with this object.
    }
}
