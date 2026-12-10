package io.github.externalvnc.service;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BinaryOperator;
import java.util.function.Consumer;

/** At most one queued UI wake and one replaceable status. No lease ownership. */
final class NativeStatusMailbox<T> {
    private final Executor ui;
    private final BinaryOperator<T> merge;
    private final Consumer<T> deliver;
    private T latest;
    private boolean scheduled;

    NativeStatusMailbox(Executor ui, BinaryOperator<T> merge, Consumer<T> deliver) {
        this.ui = ui;
        this.merge = merge;
        this.deliver = deliver;
    }

    void publish(T status) {
        synchronized (this) {
            latest = latest == null ? status : merge.apply(latest, status);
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
        T status;
        synchronized (this) {
            status = latest;
            latest = null;
        }
        try {
            if (status != null) deliver.accept(status);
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
