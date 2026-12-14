package io.github.externalvnc.service;

import io.github.externalvnc.common.PresentationContinuation;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import io.github.externalvnc.service.SessionService.Frame;

/** Native output admission and status dispatch; legacy UI queue stays separate. */
final class NativeOutputDelivery {
    private final SessionService.Observer observer;
    private final Executor ui;
    private final NativeStatusMailbox<Progress> nativeStatus;

    /** Metadata only: no native delivery, owner, pixel array or batch retained by the UI queue. */
    record Progress(Frame frame, long revision, long atNs, long pixelChangeNs, Predicate<Progress> admit) {
        static Progress from(Frame source, long revision, long atNs, Predicate<Progress> admit) {
            var status = new Frame(source.epoch, source.generation, source.sequence, source.width, source.height,
                    null, null, source.queuedAt(), 0, source.decodedAtNs, source.publishedAtNs,
                    false, source.pixelUpdateObserved, 0, null);
            boolean changed = source.pixelUpdateObserved
                    && (source.nativeDelivery == null || !source.nativeDelivery.noVisibleChange());
            return new Progress(status, revision, atNs, changed ? source.decodedAtNs : 0, admit);
        }

        Progress merge(Progress next) {
            if (revision != next.revision || frame.epoch != next.frame.epoch
                    || frame.generation != next.frame.generation) return replacement(next);
            if (next.frame.sequence < frame.sequence) return this;
            long evidence = Math.max(pixelChangeNs, next.pixelChangeNs);
            return evidence == next.pixelChangeNs ? next
                    : new Progress(next.frame, next.revision, next.atNs, evidence, next.admit);
        }

        /** A delayed old identity cannot evict pending current UI evidence. Never
         * merge pixel evidence across transport, geometry or output boundaries. */
        private Progress replacement(Progress next) {
            if (next.frame.epoch != frame.epoch) {
                return next.frame.epoch > frame.epoch ? next : this;
            }
            return next.revision >= revision && next.frame.generation >= frame.generation ? next : this;
        }
    }

    NativeOutputDelivery(SessionService.Observer observer, Executor ui) {
        this.observer = observer;
        this.ui = ui;
        nativeStatus = new NativeStatusMailbox<>(ui, Progress::merge, this::deliverProgress);
    }

    boolean workerReady(long revision) { return observer.nativeWorkerReady(revision); }

    boolean continuationReady(long revision) { return observer.nativeContinuationReady(revision); }

    PresentationContinuation continueWorker(Frame frame, long revision, BooleanSupplier current) {
        return observer.onNativeFrameContinuation(frame, revision, current);
    }

    long postWorker(SessionService.Frame frame, long revision, BooleanSupplier current) {
        return observer.onNativeFrameWorker(frame, revision, current);
    }

    boolean prepareNative(SessionService.Frame frame, long revision, Executor worker, BooleanSupplier current,
                          java.util.function.Consumer<NativePostResult> done) {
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

    void publishWorkerStatus(Frame frame, long revision, long atNs, Predicate<Progress> admit) {
        nativeStatus.publish(Progress.from(frame, revision, atNs, admit));
    }

    private void deliverProgress(Progress status) {
        if (status.admit().test(status)) observer.onNativeFrameStatus(status.frame(), status.revision(), status.atNs());
    }

}
