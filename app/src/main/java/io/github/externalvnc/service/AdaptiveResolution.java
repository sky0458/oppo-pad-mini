package io.github.externalvnc.service;

import io.github.externalvnc.common.QualifiedResolution;
import io.github.externalvnc.common.ResolutionQualification;
import io.github.externalvnc.common.RemoteResolution.Phase;
import io.github.externalvnc.common.SessionMetrics;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Session-scoped opt-in. The transport owns all mode, screen and resize proof checks. */
public final class AdaptiveResolution {
    private static final int DOWN_WINDOWS = 3, UP_WINDOWS = 30;
    private static final long COOLDOWN = TimeUnit.SECONDS.toNanos(30);
    public record Controls(BooleanSupplier enabled, BooleanSupplier smooth, Supplier<String> exportProof,
                           Predicate<String> enable, Runnable stop) { }

    private final Controls controls = new Controls(this::enabled, this::smooth, this::exportProof, this::enable, this::stop);
    private final Supplier<QualifiedResolution> current;
    private final BooleanSupplier ready, smooth;
    private QualifiedResolution owner;
    private boolean enabled, restoring;
    private int bad, good;
    private long window, nextAt;

    AdaptiveResolution(Supplier<QualifiedResolution> current, BooleanSupplier ready, BooleanSupplier smooth) {
        this.current = current;
        this.ready = ready;
        this.smooth = smooth;
    }

    public Controls controls() { return controls; }

    boolean enabled() { return enabled && owner == current.get(); }
    boolean smooth() { return smooth.getAsBoolean(); }
    String exportProof() { return current.get().exportProof(); }

    boolean enable(String encoded) {
        if (!smooth() || !ready.getAsBoolean()) return false;
        var proof = ResolutionQualification.parse(encoded);
        var access = current.get();
        if (proof == null || !access.enable(proof)) return false;
        discard();
        owner = access;
        enabled = true;
        return true;
    }

    void stop() {
        enabled = false;
        restoring = owner != null;
    }

    void update(long now, SessionMetrics metrics) {
        if (!ownsCurrent()) return;
        var status = owner.status();
        if (terminal(status.phase())) {
            discard();
            return;
        }
        if (!ready.getAsBoolean() || status.phase().pending()) {
            clearEvidence(metrics);
            return;
        }
        if (enabled && !smooth()) stop();
        if (restoring) {
            if (status.canRestore()) owner.change(false, true);
            else discard();
        } else {
            evaluate(now, metrics);
        }
    }

    private boolean ownsCurrent() {
        if (owner == null) return false;
        if (owner == current.get()) return true;
        discard();
        return false;
    }

    private static boolean terminal(Phase phase) {
        return phase == Phase.REJECTED || phase == Phase.UNCONFIRMED || phase == Phase.UNAVAILABLE;
    }

    private void evaluate(long now, SessionMetrics metrics) {
        var sample = metrics.controlWindowAfter(window);
        if (sample == null) return;
        window = sample.number();
        count(sample);
        if (now >= nextAt && change()) {
            bad = good = 0;
            nextAt = now + COOLDOWN;
        }
    }

    private void count(SessionMetrics.ControlWindow sample) {
        if (!video(sample.rates())) {
            bad = good = 0;
            return;
        }
        var times = sample.stages();
        boolean pressured = pressured(times);
        bad = pressured ? bad + 1 : 0;
        good = !pressured && sample.rates().drawFps() >= times.presentation().targetFps() * 5f / 6f
                ? good + 1 : 0;
    }

    private static boolean video(SessionMetrics.Sample rates) {
        return rates.received() >= 40 && rates.drawn() >= 16 && rates.dirtyPercent() >= 10;
    }

    private static boolean pressured(SessionMetrics.Performance times) {
        return times.payloadP95Ms() >= 18 || times.decodeP95Ms() >= 18 || times.presentation().intervalP95Ms() >= 40;
    }

    private boolean change() {
        if (bad >= DOWN_WINDOWS) return owner.change(true, false);
        return good >= UP_WINDOWS && owner.change(false, false);
    }

    private void clearEvidence(SessionMetrics metrics) {
        window = metrics.completedWindows();
        bad = good = 0;
    }

    private void discard() {
        owner = null;
        enabled = restoring = false;
        bad = good = 0;
        nextAt = window = 0;
    }
}
