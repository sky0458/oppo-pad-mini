package io.github.externalvnc.common;

/** Renderer evidence, not compositor scan-out. Measured bytes never decide visibility or pacing. */
public record PresentOutcome(State state, long bytes) {
    public enum State { DRAW_ACCEPTED, UNCHANGED, STALE, RETRY, FAILED }

    public static final PresentOutcome STALE = new PresentOutcome(State.STALE, 0);
    public static final PresentOutcome RETRY = new PresentOutcome(State.RETRY, 0);
    public static final PresentOutcome FAILED = new PresentOutcome(State.FAILED, 0);
    public static final PresentOutcome UNCHANGED = new PresentOutcome(State.UNCHANGED, 0);
    private static final PresentOutcome DIRECT_DRAW = new PresentOutcome(State.DRAW_ACCEPTED, 0);

    public PresentOutcome {
        if (state == null || bytes < 0 || state != State.DRAW_ACCEPTED && bytes != 0)
            throw new IllegalArgumentException("Invalid presentation outcome");
    }

    public boolean accepted() { return changed() || state == State.UNCHANGED; }
    public boolean changed() { return state == State.DRAW_ACCEPTED; }

    public static PresentOutcome draw(long bytes) {
        return bytes == 0 ? DIRECT_DRAW : new PresentOutcome(State.DRAW_ACCEPTED, bytes);
    }

    /** Only the NativeWindow ABI encodes proof and damage in a single scalar. */
    public static PresentOutcome nativeWindow(long result) {
        if (result > 0) return draw(result);
        if (result == 0) return UNCHANGED;
        return result == -2 ? RETRY : STALE;
    }
}
