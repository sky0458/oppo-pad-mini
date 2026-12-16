package io.github.externalvnc.service;

import io.github.externalvnc.domain.VideoCodecProof;
import io.github.externalvnc.repo.VideoProofDevice.Failure;
import java.io.IOException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Runs on the diagnostic worker, returning only the sanctioned evidence fields. */
public final class VideoCodecDiagnosticService {
    public record Report(boolean passed, String detail) { }

    private final VideoCodecProof proof;

    public VideoCodecDiagnosticService(VideoCodecProof proof) {
        this.proof = Objects.requireNonNull(proof);
    }

    public Report run(BooleanSupplier cancelled) {
        try {
            return new Report(true, proof.verify(cancelled));
        } catch (Failure failure) {
            Throwable cause = failure.getCause();
            return new Report(false, "stage=" + failure.fault()
                    + (cause == null ? "" : " cause=" + cause.getClass().getSimpleName()));
        } catch (IOException | RuntimeException failure) {
            return new Report(false, "stage=INTERNAL_ERROR cause=" + failure.getClass().getSimpleName());
        }
    }
}
