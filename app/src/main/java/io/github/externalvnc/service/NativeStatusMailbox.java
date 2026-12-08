package io.github.externalvnc.service;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** At most one queued UI wake and one replaceable status. No lease ownership. */
final class NativeStatusMailbox {
    private final Executor ui;
    private Runnable latest;
    private boolean scheduled;

    NativeStatusMailbox(Executor ui) { this.ui = ui; }

    void publish(Runnable status) {
        synchronized (this) {
            latest = status;
            if (scheduled) return;
            scheduled = true;
        }
        submit();
    }

    private void submit() {
        try {
            ui.execute(this::drain);
        } catch (RejectedExecutionException rejected) {
            synchronized (this) {
                latest = null;
                scheduled = false;
            }
        }
    }

    private void drain() {
        Runnable status;
        synchronized (this) {
            status = latest;
            latest = null;
        }
        try {
            if (status != null) status.run();
        } finally {
            if (needsWake()) submit();
        }
    }

    private synchronized boolean needsWake() {
        if (latest != null) return true;
        scheduled = false;
        return false;
    }
}
