package io.github.externalvnc.repo.manager.mediacodec;

import android.content.res.AssetFileDescriptor;
import android.content.res.Resources;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import io.github.externalvnc.R;
import io.github.externalvnc.repo.VideoProofDevice.Failure;
import io.github.externalvnc.repo.VideoProofDevice.Fault;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Reads only the exact self-generated, bundled two-GOP test clip. */
final class PackagedAvcFixture {
    static final int SIDE = 64;
    static final long STEP_US = 125_000;
    static final int FILE_BYTES = 1690;
    private static final int FRAMES = 8;
    private static final String SHA256 = "975b2320f695737b9346757bf9768751f1cbe768e959fe2515546c5ee94cfa42";
    private final Sample[] samples;
    private final byte[] csd0, csd1;

    private PackagedAvcFixture(Sample[] samples, byte[] csd0, byte[] csd1) {
        this.samples = samples;
        this.csd0 = csd0;
        this.csd1 = csd1;
    }

    record Sample(long presentationUs, boolean sync, ByteBuffer encoded) {
        @Override public ByteBuffer encoded() { return encoded.asReadOnlyBuffer(); }
    }

    static PackagedAvcFixture load(Resources resources) throws Failure {
        try {
            verifyDigest(resources);
            try (AssetFileDescriptor descriptor = resources.openRawResourceFd(R.raw.hp_codec_proof)) {
                if (descriptor == null || descriptor.getLength() != FILE_BYTES) throw new Failure(Fault.FIXTURE);
                return extract(descriptor);
            }
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | NoSuchAlgorithmException | RuntimeException failure) {
            throw new Failure(Fault.FIXTURE, failure);
        }
    }

    private static void verifyDigest(Resources resources) throws IOException, NoSuchAlgorithmException {
        var digest = MessageDigest.getInstance("SHA-256");
        int total = 0;
        byte[] buffer = new byte[512];
        try (var input = resources.openRawResource(R.raw.hp_codec_proof)) {
            for (int count; (count = input.read(buffer)) != -1;) {
                total += count;
                if (count == 0 || total > FILE_BYTES) throw new Failure(Fault.FIXTURE);
                digest.update(buffer, 0, count);
            }
        }
        byte[] expected = new byte[32];
        for (int i = 0; i < expected.length; i++)
            expected[i] = (byte) Integer.parseInt(SHA256.substring(i * 2, i * 2 + 2), 16);
        if (total != FILE_BYTES || !MessageDigest.isEqual(expected, digest.digest())) throw new Failure(Fault.FIXTURE);
    }

    private static PackagedAvcFixture extract(AssetFileDescriptor fd) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
            if (extractor.getTrackCount() != 1) throw new Failure(Fault.FIXTURE);
            MediaFormat format = extractor.getTrackFormat(0);
            if (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(format.getString(MediaFormat.KEY_MIME))
                    || format.getInteger(MediaFormat.KEY_WIDTH) != SIDE || format.getInteger(MediaFormat.KEY_HEIGHT) != SIDE)
                throw new Failure(Fault.FIXTURE);
            byte[] csd0 = codecData(format, "csd-0");
            byte[] csd1 = codecData(format, "csd-1");
            if (csd0 == null) throw new Failure(Fault.FIXTURE);
            extractor.selectTrack(0);
            return new PackagedAvcFixture(samples(extractor), csd0, csd1);
        } finally {
            extractor.release();
        }
    }

    private static Sample[] samples(MediaExtractor extractor) throws Failure {
        var samples = new Sample[FRAMES];
        ByteBuffer scratch = ByteBuffer.allocateDirect(FILE_BYTES);
        for (int index = 0; index < FRAMES; index++) {
            long pts = extractor.getSampleTime();
            int flags = extractor.getSampleFlags();
            boolean sync = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
            if (pts != index * STEP_US || sync != (index == 0 || index == 4)
                    || (flags & ~MediaExtractor.SAMPLE_FLAG_SYNC) != 0) throw new Failure(Fault.FIXTURE);
            scratch.clear();
            int size = extractor.readSampleData(scratch, 0);
            if (size <= 0 || size > FILE_BYTES) throw new Failure(Fault.FIXTURE);
            scratch.position(0);
            scratch.limit(size);
            byte[] data = new byte[size];
            scratch.get(data);
            samples[index] = new Sample(pts, sync, ByteBuffer.wrap(data).asReadOnlyBuffer());
            if (extractor.advance() != (index + 1 < FRAMES)) throw new Failure(Fault.FIXTURE);
        }
        return samples;
    }

    private static byte[] codecData(MediaFormat source, String field) throws Failure {
        ByteBuffer buffer = source.getByteBuffer(field);
        if (buffer == null) return null;
        var view = buffer.duplicate();
        if (!view.hasRemaining() || view.remaining() > FILE_BYTES) throw new Failure(Fault.FIXTURE);
        byte[] data = new byte[view.remaining()];
        view.get(data);
        return data;
    }

    Sample sample(int ordinal) throws Failure {
        if (ordinal <= 0 || ordinal > FRAMES) throw new Failure(Fault.FIXTURE);
        return samples[ordinal - 1];
    }

    MediaFormat decoderFormat() {
        var format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, SIDE, SIDE);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0.clone()));
        if (csd1 != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(csd1.clone()));
        return format;
    }
}
