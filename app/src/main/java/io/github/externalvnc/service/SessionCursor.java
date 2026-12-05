package io.github.externalvnc.service;

import io.github.externalvnc.service.SessionService.Observer;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Keeps only the most recent cursor position while an output callback is queued. */
final class SessionCursor {
    record Position(int x, int y) { }
    private final Executor ui;
    private final Supplier<Observer> subscriber;
    private int x, y;
    private boolean scheduled;

    SessionCursor(Executor ui, Supplier<Observer> subscriber) {
        this.ui = ui;
        this.subscriber = subscriber;
    }

    synchronized Position position() { return new Position(x, y); }

    synchronized void move(int x, int y) {
        this.x = x;
        this.y = y;
        if (scheduled || subscriber.get() == null) return;
        scheduled = true;
        ui.execute(this::deliver);
    }

    synchronized void deliver() {
        scheduled = false;
        Observer observer = subscriber.get();
        if (observer != null) observer.onCursor(x, y);
    }
}
