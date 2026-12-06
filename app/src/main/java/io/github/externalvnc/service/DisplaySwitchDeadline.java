package io.github.externalvnc.service;

import io.github.externalvnc.common.DisplaySwitchCommand;
import io.github.externalvnc.common.DisplaySwitchCommand.Phase;
import io.github.externalvnc.common.DisplaySwitchCommand.WireState;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Bounded UI deadlines for the current display operation's wire and layout stages. */
final class DisplaySwitchDeadline {
    private static final long LAYOUT_TIMEOUT_MS = 8_000;
    private final SessionService.DelayScheduler scheduler;
    private final LongSupplier clock;
    private Runnable cancel;
    private long revision;
    private boolean waitingForBaseline;

    DisplaySwitchDeadline(SessionService.DelayScheduler scheduler, LongSupplier clock) {
        this.scheduler = scheduler;
        this.clock = clock;
    }

    void watch(DisplaySwitchCommand command, Consumer<Boolean> failed) {
        WireState wire = command.wire();
        switch (wire.phase()) {
            case QUEUED -> arm(remaining(wire, DisplaySwitchCommand.QUEUE_TIMEOUT_MS), () -> {
                command.cancelQueued();
                watch(command, failed);
            });
            case SENDING -> arm(remaining(wire, DisplaySwitchCommand.SEND_TIMEOUT_MS), () -> {
                if (command.wire().phase() == Phase.SENT) watch(command, failed);
                else failed.accept(true);
            });
            case SENT -> arm(remaining(wire, LAYOUT_TIMEOUT_MS), () -> failed.accept(true));
            case CANCELLED -> failed.accept(false);
            case SEND_UNCERTAIN -> failed.accept(true);
        }
    }

    void arm(long delayMs, Runnable expired) {
        stop();
        long token = revision;
        cancel = scheduler.schedule(delayMs, () -> {
            if (token == revision) expired.run();
        });
    }

    static boolean safelySent(DisplaySwitchCommand command) {
        return command != null && command.wire().phase() == Phase.SENT;
    }

    void waitForBaseline(DisplaySwitchCommand command, boolean layoutObserved, long timeoutMs, Runnable expired) {
        if (waitingForBaseline || !layoutObserved || !safelySent(command)) return;
        waitingForBaseline = true;
        arm(timeoutMs, expired);
    }

    void reset() {
        stop();
        waitingForBaseline = false;
    }

    void stop() {
        ++revision;
        if (cancel != null) cancel.run();
        cancel = null;
    }

    private long remaining(WireState wire, long durationMs) {
        return Math.max(0, durationMs - TimeUnit.NANOSECONDS.toMillis(clock.getAsLong() - wire.sinceNs()));
    }
}
