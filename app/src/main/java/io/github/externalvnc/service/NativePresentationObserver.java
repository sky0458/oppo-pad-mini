package io.github.externalvnc.service;

import io.github.externalvnc.common.PresentationContinuation;
import io.github.externalvnc.service.SessionService.Frame;
import io.github.externalvnc.service.SessionService.NativePostResult;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Optional native presentation capability, independent of legacy frame observers. */
public interface NativePresentationObserver {
    /** Opt-in prepared native route, called on UI; completion is owned by the worker. */
    default boolean prepareNativeFrame(Frame frame, long revision, Executor worker,
                                       java.util.function.BooleanSupplier current,
                                       Consumer<NativePostResult> done) { return false; }
    default boolean nativeWorkerReady(long revision) { return false; }
    /** Optional ordinary-worker GPU route; false preserves the existing CPU hot path. */
    default boolean nativeContinuationReady(long revision) { return false; }
    default PresentationContinuation onNativeFrameContinuation(Frame frame, long revision,
            java.util.function.BooleanSupplier current) { return null; }
    default long onNativeFrameWorker(Frame frame, long revision, java.util.function.BooleanSupplier current) { return -1; }
    default void onNativeFrameStatus(Frame frame, long revision, long atNs) { }
}
