package io.github.externalvnc.repo.manager.mediacodec;

import android.content.res.Resources;
import android.graphics.ImageFormat;
import android.media.Image;
import io.github.externalvnc.repo.VideoProofDevice;
import java.io.IOException;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;
import java.util.concurrent.TimeUnit;

/** Diagnostic-only route. Its only source is the packaged, hash-verified synthetic asset. */
public final class AndroidCodecProofDevice implements VideoProofDevice {
    private final PackagedAvcFixture fixture;
    private final AndroidVideoDecoder decoder = new AndroidVideoDecoder(PackagedAvcFixture.FILE_BYTES);

    private AndroidCodecProofDevice(PackagedAvcFixture fixture) {
        this.fixture = fixture;
    }

    public static VideoProofDevice open(Resources resources) throws Failure {
        return new AndroidCodecProofDevice(PackagedAvcFixture.load(resources));
    }

    @Override public Segment decode(long generation, int first, int last, long retired,
                                    BooleanSupplier cancelled) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        checkActive(cancelled, deadline);
        if (last < first || !fixture.sample(first).sync()) throw new Failure(Fault.FIXTURE);
        long endUs = fixture.sample(last).presentationUs() + PackagedAvcFixture.STEP_US;
        String name = restart(generation);
        boolean staleRejected = retired != 0 && rejectsRetired(retired);
        if (retired != 0 && !staleRejected) throw new Failure(Fault.GENERATION);
        var frames = new ArrayList<Frame>(last - first + 1);
        AndroidVideoDecoder.FrameSink observe = (presentationUs, image) -> {
            if (frames.size() >= last - first + 1) throw new Failure(Fault.CONTENT);
            frames.add(readMarker(presentationUs, image));
        };
        decodeUntilEnd(generation, first, last, endUs, cancelled, deadline, observe);
        return new Segment(name, generation, staleRejected, frames);
    }

    private String restart(long generation) throws Failure {
        try {
            return decoder.restart(generation, fixture.decoderFormat());
        } catch (IOException | RuntimeException failure) {
            throw new Failure(Fault.CONFIGURATION, failure);
        }
    }

    private boolean rejectsRetired(long retired) throws Failure {
        var skipped = fixture.sample(3);
        try {
            return decoder.submit(retired, skipped.encoded(), skipped.presentationUs(), false) == AndroidVideoDecoder.Input.STALE
                    && decoder.poll(retired, (pts, image) -> { throw new Failure(Fault.GENERATION); }) == AndroidVideoDecoder.Output.STALE;
        } catch (IOException | RuntimeException failure) {
            throw new Failure(Fault.GENERATION, failure);
        }
    }

    private void decodeUntilEnd(long generation, int first, int last, long endUs, BooleanSupplier cancelled,
                                long deadline, AndroidVideoDecoder.FrameSink observe) throws Failure {
        int next = first;
        boolean endQueued = false;
        while (true) {
            checkActive(cancelled, deadline);
            if (!endQueued && submit(generation, next, last, endUs)) {
                if (next > last) endQueued = true;
                else next++;
            }
            AndroidVideoDecoder.Output output = poll(generation, observe);
            if (output == AndroidVideoDecoder.Output.STALE) throw new Failure(Fault.GENERATION);
            if (output == AndroidVideoDecoder.Output.END) {
                if (!endQueued) throw new Failure(Fault.OUTPUT);
                checkActive(cancelled, deadline);
                return;
            }
        }
    }

    private boolean submit(long generation, int ordinal, int last, long endUs) throws Failure {
        AndroidVideoDecoder.Input input;
        try {
            var sample = ordinal <= last ? fixture.sample(ordinal) : null;
            input = sample == null ? decoder.end(generation, endUs)
                    : decoder.submit(generation, sample.encoded(), sample.presentationUs(), sample.sync());
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new Failure(Fault.INPUT, failure);
        }
        if (input == AndroidVideoDecoder.Input.STALE) throw new Failure(Fault.GENERATION);
        return input == AndroidVideoDecoder.Input.ACCEPTED;
    }

    private AndroidVideoDecoder.Output poll(long generation, AndroidVideoDecoder.FrameSink observe) throws Failure {
        try {
            return decoder.poll(generation, observe);
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new Failure(Fault.OUTPUT, failure);
        }
    }

    private static void checkActive(BooleanSupplier cancelled, long deadline) throws Failure {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new Failure(Fault.CANCELLED);
        if (System.nanoTime() - deadline >= 0) throw new Failure(Fault.TIMEOUT);
    }

    private static Frame readMarker(long presentationUs, Image image) throws Failure {
        var crop = image.getCropRect();
        if (image.getFormat() != ImageFormat.YUV_420_888 || crop.width() != PackagedAvcFixture.SIDE
                || crop.height() != PackagedAvcFixture.SIDE || image.getPlanes().length == 0)
            throw new Failure(Fault.OUTPUT);
        Image.Plane luma = image.getPlanes()[0];
        int marker = LumaFrameMarker.read(luma.getBuffer(), luma.getRowStride(), luma.getPixelStride(), crop.left, crop.top);
        return new Frame(presentationUs, crop.width(), crop.height(), marker);
    }

    @Override public void close() { decoder.close(); }
}
