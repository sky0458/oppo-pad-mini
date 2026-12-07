package io.github.externalvnc.service;

import io.github.externalvnc.common.InputDiagnostics;
import io.github.externalvnc.service.SessionService.Observer;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Keeps only the most recent cursor position while an output callback is queued. */
final class SessionCursor {
    record Position(int x, int y) { }
    private final Executor ui;
    private final Supplier<Observer> subscriber;
    private final InputDiagnostics metrics;
    private final LongSupplier clock;
    private int x, y;
    private long movedAt;
    private boolean scheduled;

    SessionCursor(Executor ui, Supplier<Observer> subscriber, InputDiagnostics metrics, LongSupplier clock) {
        this.ui = ui;
        this.subscriber = subscriber;
        this.metrics = metrics;
        this.clock = clock;
    }

    synchronized Position position() { return new Position(x, y); }

    void move(int x, int y) {
        synchronized (this) {
            this.x = x;
            this.y = y;
            if (scheduled || subscriber.get() == null) return;
            movedAt = clock.getAsLong();
            scheduled = true;
        }
        ui.execute(this::deliverPending);
    }

    /** Rebinding an output must not consume a pending move or record input latency. */
    void publishCurrent() {
        Position position = position();
        Observer observer = subscriber.get();
        if (observer != null) observer.onCursor(position.x(), position.y());
    }

    private void deliverPending() {
        int nextX, nextY;
        long start;
        synchronized (this) {
            scheduled = false;
            nextX = x;
            nextY = y;
            start = movedAt;
        }
        Observer observer = subscriber.get();
        if (observer != null) {
            observer.onCursor(nextX, nextY);
            metrics.timing(InputDiagnostics.Stage.CURSOR_CALLBACK, clock.getAsLong() - start);
        }
    }
}
