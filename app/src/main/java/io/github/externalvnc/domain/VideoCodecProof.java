package io.github.externalvnc.domain;

import io.github.externalvnc.repo.VideoProofDevice;
import io.github.externalvnc.repo.VideoProofDevice.Failure;
import io.github.externalvnc.repo.VideoProofDevice.Fault;
import io.github.externalvnc.repo.VideoProofDevice.Segment;
import java.io.IOException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Acceptance for the eight-frame, two-GOP generated test video. */
public final class VideoCodecProof {
    private static final int SIDE = 64;
    private static final long INTERVAL_US = 125_000;
    private final VideoProofDevice.Factory devices;

    public VideoCodecProof(VideoProofDevice.Factory devices) {
        this.devices = Objects.requireNonNull(devices);
    }

    public String verify(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) throw new Failure(Fault.CANCELLED);
        try (VideoProofDevice device = devices.open()) {
            Segment initial = device.decode(1, 1, 2, 0, cancelled);
            requireFrames(initial, 1, 1, 2);
            // Omit the two dependent units in the first GOP, then restart at the next sync unit.
            Segment recovery = device.decode(2, 5, 8, 1, cancelled);
            requireFrames(recovery, 2, 5, 8);
            if (!recovery.retiredRejected()) throw new Failure(Fault.GENERATION);
            return "codec.first=" + decoderName(initial.decoder()) + " codec.recovery=" + decoderName(recovery.decoder())
                    + "\nsize=64x64 original=1,2 recovery=5,6,7,8 skipped=3,4"
                    + "\nreset=recreate retired-input=blocked retired-output=blocked";
        }
    }

    private static void requireFrames(Segment result, long generation, int first, int last) throws Failure {
        if (result.generation() != generation) throw new Failure(Fault.GENERATION);
        if (result.frames().size() != last - first + 1) throw new Failure(Fault.CONTENT);
        for (int ordinal = first; ordinal <= last; ordinal++) {
            var frame = result.frames().get(ordinal - first);
            if (frame.width() != SIDE || frame.height() != SIDE || frame.marker() != ordinal
                    || frame.presentationUs() != (ordinal - 1) * INTERVAL_US) throw new Failure(Fault.CONTENT);
        }
    }

    private static String decoderName(String reported) {
        if (reported == null) return "unknown";
        return reported.substring(0, Math.min(reported.length(), 100)).replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
