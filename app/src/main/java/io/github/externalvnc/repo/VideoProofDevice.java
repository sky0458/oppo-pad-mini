package io.github.externalvnc.repo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Device access for the one bundled, generated AVC proof. No network or remote format parameters. */
public interface VideoProofDevice extends AutoCloseable {
    @FunctionalInterface
    interface Factory { VideoProofDevice open() throws IOException; }

    record Frame(long presentationUs, int width, int height, int marker) { }

    record Segment(String decoder, long generation, boolean retiredRejected, List<Frame> frames) {
        public Segment {
            frames = Collections.unmodifiableList(new ArrayList<>(frames));
        }
    }

    enum Fault { FIXTURE, CONFIGURATION, INPUT, OUTPUT, CANCELLED, TIMEOUT, GENERATION, CONTENT }

    final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        private final Fault fault;

        public Failure(Fault fault) { this(fault, null); }

        public Failure(Fault fault, Throwable cause) {
            super(fault.name(), cause);
            this.fault = fault;
        }

        public Fault fault() { return fault; }
    }

    /** One-based ordinals, inclusive bounds; a new generation must begin at a verified sync sample. */
    Segment decode(long generation, int first, int last, long retired, BooleanSupplier cancelled) throws IOException;

    @Override void close();
}
