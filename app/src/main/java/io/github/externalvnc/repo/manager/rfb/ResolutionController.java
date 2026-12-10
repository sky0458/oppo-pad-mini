package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.RemoteResolution.Phase;
import io.github.externalvnc.common.RemoteResolution.Size;
import java.util.concurrent.TimeUnit;

/** One SetDesktopSize transaction per transport. Only a matching response and applied seed settle it. */
final class ResolutionController {
    private static final long SEND_NS = TimeUnit.SECONDS.toNanos(5);
    private static final long GEOMETRY_NS = TimeUnit.SECONDS.toNanos(10);
    private static final long BASELINE_NS = TimeUnit.SECONDS.toNanos(60);

    record Command(OperationIdentity identity, Size size, int screen, int flags) { }

    private Command command;
    private Size original;
    private Phase phase = Phase.IDLE;
    private long token, deadline, sendDeadline, confirmGeneration;
    private boolean flushed, applied;

    synchronized Command queue(OperationIdentity.SessionIdentity session, long generation, Size current,
                               Size requested, int screen, int flags, long now) {
        if (phase.pending() || phase == Phase.UNCONFIRMED || current.equals(requested)) return null;
        if (original == null) original = current;
        var identity = new OperationIdentity(session, new OperationIdentity.FrameIdentity(generation, 0),
                null, ++token, OperationIdentity.OperationType.REMOTE_RESOLUTION);
        command = new Command(identity, requested, screen, flags);
        phase = Phase.QUEUED;
        sendDeadline = deadline = now + SEND_NS;
        confirmGeneration = 0;
        applied = flushed = false;
        return command;
    }

    synchronized Size restorable(long generation) {
        return phase == Phase.EFFECTIVE && generation == confirmGeneration
                && !command.size().equals(original) ? original : null;
    }

    synchronized boolean claim(Command request, long generation, long now) {
        if (command != request || phase != Phase.QUEUED || now >= deadline) return false;
        if (generation != request.identity().frame().frameGeneration()) {
            phase = Phase.REJECTED;
            return false;
        }
        phase = Phase.SENDING;
        return true;
    }

    synchronized void rejected(Command request) {
        if (command == request && phase == Phase.QUEUED) phase = Phase.REJECTED;
    }

    synchronized boolean flushed(Command request, long now) {
        if (command != request || !phase.pending()) return false;
        if (now >= sendDeadline && !flushed) {
            phase = Phase.UNCONFIRMED;
            return true;
        }
        flushed = true;
        if (phase == Phase.SENDING) {
            phase = Phase.WAITING_GEOMETRY;
            deadline = now + GEOMETRY_NS;
        }
        confirmIfReady();
        return false;
    }

    synchronized void response(int reason, int status, Size size, int screen, long generation, long now) {
        if (reason != 1) {
            independentGeometry(generation);
            return;
        }
        if (phase != Phase.SENDING && phase != Phase.WAITING_GEOMETRY) return;
        if (status == 4) return; // The server may still send a definitive response.
        if (status != 0) {
            phase = Phase.REJECTED;
        } else if (!command.size().equals(size) || command.screen() != screen
                || command.identity().frame().frameGeneration() == generation) {
            phase = Phase.UNCONFIRMED;
        } else {
            phase = Phase.WAITING_BASELINE;
            confirmGeneration = generation;
            deadline = now + BASELINE_NS;
        }
    }

    synchronized void independentGeometry(long actualGeneration) {
        if (phase.pending() && command.identity().frame().frameGeneration() != actualGeneration
                && confirmGeneration != actualGeneration) invalidateLayout();
        if (phase == Phase.EFFECTIVE && actualGeneration != confirmGeneration) {
            invalidateLayout();
        }
    }

    synchronized void invalidateLayout() {
        original = null;
        if (phase == Phase.EFFECTIVE) phase = Phase.IDLE;
        else if (phase.pending()) phase = phase == Phase.QUEUED ? Phase.REJECTED : Phase.UNCONFIRMED;
    }

    synchronized boolean applied(long generation, Size size) {
        if (phase != Phase.WAITING_BASELINE || confirmGeneration != generation
                || !command.size().equals(size)) return false;
        applied = true;
        confirmIfReady();
        return phase == Phase.EFFECTIVE;
    }

    private void confirmIfReady() {
        if (phase == Phase.WAITING_BASELINE && flushed && applied) phase = Phase.EFFECTIVE;
    }

    synchronized boolean expire(long now) {
        boolean framingUncertain = phase == Phase.SENDING || (phase == Phase.WAITING_BASELINE && !flushed);
        if (!phase.pending() || now < (framingUncertain ? sendDeadline : deadline)) return false;
        phase = phase == Phase.QUEUED ? Phase.REJECTED : Phase.UNCONFIRMED;
        return framingUncertain;
    }

    synchronized RemoteResolution status() {
        return new RemoteResolution(phase, command == null ? null : command.size(), original);
    }
}
