package io.github.externalvnc.service;

import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Native output admission and status dispatch; legacy UI queue stays separate. */
final class NativeOutputDelivery {
    private final SessionService.Observer observer;
    private final Executor ui;
    private final NativeStatusMailbox nativeStatus;

    NativeOutputDelivery(SessionService.Observer observer, Executor ui) {
        this.observer = observer;
        this.ui = ui;
        nativeStatus = new NativeStatusMailbox(ui);
    }

    boolean workerReady(long revision) { return observer.nativeWorkerReady(revision); }

    long postWorker(SessionService.Frame frame, long revision, BooleanSupplier current) {
        return observer.onNativeFrameWorker(frame, revision, current);
    }

    boolean prepareNative(SessionService.Frame frame, long revision, Executor worker, BooleanSupplier current,
                          java.util.function.Consumer<SessionService.NativePostResult> done) {
        return observer.prepareNativeFrame(frame, revision, worker, current, done);
    }

    void dispatchSpecialStatus(Runnable status, Runnable complete) {
        try {
            ui.execute(() -> {
                try { status.run(); } finally { complete.run(); }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            complete.run();
        }
    }

    void publishWorkerStatus(SessionService.Frame frame, long revision, long atNs, BooleanSupplier admit) {
        nativeStatus.publish(() -> {
            if (admit.getAsBoolean()) observer.onNativeFrameStatus(frame, revision, atNs);
        });
    }

}
