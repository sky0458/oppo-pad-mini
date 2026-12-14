package io.github.externalvnc.common;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Thread-safe, per-transport-epoch end-to-end progress record across the frame pipeline (FR-01).
 *
 * <p>All timestamps use a monotonic nanosecond clock ({@code 0} means not yet observed / inactive).
 * Sequence comparisons are always scoped to the active {@code (epoch, generation)} pair so stale
 * transport or layout callbacks can never contaminate current health evaluation.
 *
 * <p>Note: {@code drawnSequence} records completion of the Android View {@code onDraw} callback,
 * not physical display scan-out.
 */
public final class FramePipelineProgress {
    public enum OutputType { PAD, HDMI }

    /** Controlled meaningful input categories; never records keysym, character, or payload text. */
    public enum InputKind { NONE, KEY, CLICK, BUTTON, WHEEL, DRAG, TOUCHPAD_WHEEL }

    public record Snapshot(
            long epoch,
            long generation,
            boolean serverPush,
            // 5.1 Network & protocol
            long lastNetReadNs,
            long lastNetWriteNs,
            long lastProtocolMsgNs,
            long currentMsgStartNs,
            long readBlockedSinceNs,
            long writeBlockedSinceNs,
            long lastRefreshSentNs,
            long lastAppleSubscribeSentNs,
            // 5.2 Decode & framebuffer
            long lastValidPixelDecodeNs,
            long lastActualPixelChangeNs,
            long lastFramebufferUpdateNs,
            long latestValidFrameSequence,
            long lastCompleteSeedNs,
            boolean framebufferComplete,
            long lastMvsStateUpdateNs,
            long lastMvsPixelUpdateNs,
            String observedEncoding,
            // 5.3 Frame publish & render
            long publishedSequence,
            long lastPublishedNs,
            long publishLagSinceNs,
            long enqueuedSequence,
            long lastEnqueuedNs,
            long applyLagSinceNs,
            long appliedSequence,
            long lastAppliedNs,
            long drawLagSinceNs,
            long drawnSequence,
            long lastDrawnNs,
            int renderQueueDepth,
            long oldestRenderQueuedNs,
            OutputType outputType,
            long outputGeneration,
            boolean outputVisible,
            boolean outputSwitching,
            long outputChangedNs,
            // 5.4 Input
            long lastMeaningfulInputAcceptedNs,
            long lastMeaningfulInputSentNs,
            InputKind lastMeaningfulInputKind,
            int inputQueueDepth,
            long oldestInputQueuedNs,
            // 5.5 Active rectangle receive & decode progress (FR-03 / FIX-05)
            RectangleProgress.Snapshot rectangle,
            // Snapshot clock
            long capturedAtNs,
            long presentationDueNs,
            long pendingPixelsSinceNs,
            int pendingDirtyPixels,
            long nativePixelCommitSourceSequence,
            long nativePixelCommitFrameSequence,
            long nativePixelCommitDecodedNs,
            long nativePixelCommitNs,
            long oldestUnansweredInputNs) {

        public long ageMs(long timestampNs) {
            return timestampNs <= 0 || capturedAtNs < timestampNs
                    ? -1L : TimeUnit.NANOSECONDS.toMillis(capturedAtNs - timestampNs);
        }

        public long renderWaitMs() {
            return renderQueueDepth <= 0 ? 0L : Math.max(0L, ageMs(oldestRenderQueuedNs));
        }

        public long inputWaitMs() {
            return inputQueueDepth <= 0 ? 0L : Math.max(0L, ageMs(oldestInputQueuedNs));
        }
    }

    private final long epoch;
    private final LongSupplier clock;
    private final RectangleProgress rectangleProgress = new RectangleProgress();
    private final InputFeedbackProbe inputFeedback = new InputFeedbackProbe();
    private final InputBurst inputBurst = new InputBurst();

    /** Monitor-owned bounded evidence, not a claim of remote input causality.
     * Repeated writes in a burst must not postpone the observation deadline. */
    private static final class InputBurst {
        private static final long QUIET_NS = TimeUnit.SECONDS.toNanos(5);
        private long since;

        void sent(long now, long previous, long lastPixel, boolean visible, boolean switching) {
            if (!visible || switching) { clear(); return; }
            if (now < previous) return;
            if (since == 0 || lastPixel >= since || now - previous >= QUIET_NS) since = now;
        }

        long oldest(long lastPixel, long latest) {
            if (since == 0 || latest <= lastPixel) return 0;
            return since > lastPixel ? since : latest;
        }

        void clear() { since = 0; }
    }

    private long generation;
    private boolean serverPush;

    // 5.1 Network & protocol
    private long lastNetReadNs;
    private long lastNetWriteNs;
    private long lastProtocolMsgNs;
    private long currentMsgStartNs;
    private long readBlockedSinceNs;
    private long writeBlockedSinceNs;
    private long lastRefreshSentNs;
    private long lastAppleSubscribeSentNs;

    // 5.2 Decode & framebuffer
    private long lastValidPixelDecodeNs;
    private long lastActualPixelChangeNs;
    private long lastFramebufferUpdateNs;
    private long latestValidFrameSequence;
    private long presentationDueNs, pendingPixelsSinceNs;
    private int pendingDirtyPixels;
    private long lastCompleteSeedNs;
    // Historical pixel-bearing Native commit evidence, not a publication or output sequence.
    private final NativeCommitEvidence nativeCommit = new NativeCommitEvidence();

    /** All access is protected by the owning progress monitor. */
    private static final class NativeCommitEvidence {
        private long sourceSequence, frameSequence, decodedNs, committedNs;

        void clear() {
            sourceSequence = frameSequence = decodedNs = committedNs = 0L;
        }

        void record(FrameMetadata metadata, long source, boolean pixelDelivery) {
            if (!pixelDelivery || source <= sourceSequence) return;
            sourceSequence = source;
            frameSequence = metadata.frameSequence();
            decodedNs = metadata.decodedAtNs();
            committedNs = metadata.publishedAtNs();
        }

        boolean maySkip(boolean push, boolean visible, boolean switching, boolean complete,
                        long refreshNs, long drawnNs, long drawnSequence) {
            // A Post that started before the refresh must not clear the
            // recovery exclusion merely by returning after the refresh.
            return push && visible && !switching && complete
                    && (refreshNs == 0L || (refreshNs <= drawnNs && refreshNs <= decodedNs
                    && frameSequence <= drawnSequence));
        }
    }
    private boolean framebufferComplete;
    private long lastMvsStateUpdateNs;
    private long lastMvsPixelUpdateNs;
    private String observedEncoding = "none";

    // 5.3 Publish & render
    private long publishedSequence;
    private long lastPublishedNs;
    private long publishLagSinceNs;
    private long enqueuedSequence;
    private long lastEnqueuedNs;
    private long applyLagSinceNs;
    private long appliedSequence;
    private long lastAppliedNs;
    private long drawLagSinceNs;
    private long drawnSequence;
    private long lastDrawnNs;
    private int renderQueueDepth;
    private long oldestRenderQueuedNs;
    private OutputType outputType = OutputType.PAD;
    private long outputGeneration;
    private boolean outputVisible;
    private boolean outputSwitching;
    private long outputChangedNs;

    // 5.4 Input
    private long lastMeaningfulInputAcceptedNs;
    private long lastMeaningfulInputSentNs;
    private InputKind lastMeaningfulInputKind = InputKind.NONE;
    private int inputQueueDepth;
    private long oldestInputQueuedNs;

    public FramePipelineProgress(long epoch, LongSupplier clock) {
        this.epoch = epoch;
        this.clock = clock == null ? System::nanoTime : clock;
    }

    /** Returns the current monotonic timestamp on this pipeline's clock. */
    public long nowNs() {
        return clock.getAsLong();
    }

    public long epoch() { return epoch; }

    public synchronized void setServerPush(boolean push) {
        this.serverPush = push;
    }

    // --- 5.1 Network & protocol ---

    public synchronized void recordSocketState(long lastReadNs, long lastWriteNs,
                                               long readingSinceNs, long writingSinceNs) {
        this.lastNetReadNs = Math.max(this.lastNetReadNs, lastReadNs);
        this.lastNetWriteNs = Math.max(this.lastNetWriteNs, lastWriteNs);
        this.readBlockedSinceNs = readingSinceNs;
        this.writeBlockedSinceNs = writingSinceNs;
    }

    public synchronized void recordMessageStarted(long nowNs) {
        this.currentMsgStartNs = nowNs;
    }

    public synchronized void recordProtocolMessageCompleted(long nowNs, boolean isFramebufferUpdate) {
        this.lastProtocolMsgNs = Math.max(this.lastProtocolMsgNs, nowNs);
        this.currentMsgStartNs = 0L;
        if (isFramebufferUpdate) this.lastFramebufferUpdateNs = Math.max(this.lastFramebufferUpdateNs, nowNs);
    }

    public synchronized void recordRefreshSent(long nowNs) {
        this.lastRefreshSentNs = Math.max(this.lastRefreshSentNs, nowNs);
        this.lastNetWriteNs = Math.max(this.lastNetWriteNs, nowNs);
    }

    public synchronized void recordAppleSubscribeSent(long nowNs) {
        this.lastAppleSubscribeSentNs = Math.max(this.lastAppleSubscribeSentNs, nowNs);
        this.lastNetWriteNs = Math.max(this.lastNetWriteNs, nowNs);
    }

    // --- 5.2 Decode & framebuffer ---

    public synchronized void recordGenerationChanged(long nextGeneration, long nowNs) {
        if (nextGeneration == this.generation && nextGeneration != 0) return;
        this.generation = nextGeneration;
        inputFeedback.invalidate();
        inputBurst.clear();
        this.framebufferComplete = false;
        this.lastCompleteSeedNs = 0L;
        this.latestValidFrameSequence = 0L;
        nativeCommit.clear();
        this.publishedSequence = 0L;
        this.lastPublishedNs = 0L;
        this.publishLagSinceNs = 0L;
        this.enqueuedSequence = 0L;
        this.lastEnqueuedNs = 0L;
        this.applyLagSinceNs = 0L;
        this.appliedSequence = 0L;
        this.lastAppliedNs = 0L;
        this.drawLagSinceNs = 0L;
        this.drawnSequence = 0L;
        this.lastDrawnNs = 0L;
        this.renderQueueDepth = 0;
        this.oldestRenderQueuedNs = 0L;
        presentationDueNs = pendingPixelsSinceNs = 0L;
        pendingDirtyPixels = 0;
    }

    public synchronized void recordObservedEncoding(String encodingName) {
        if (encodingName != null && !encodingName.isEmpty()) {
            this.observedEncoding = encodingName;
        }
    }

    /** Read just the pixel watermark on the writer without allocating a full snapshot. */
    public synchronized long lastActualPixelChangeNs() { return lastActualPixelChangeNs; }

    public synchronized void recordMvsStateUpdate(long nowNs) {
        this.lastMvsStateUpdateNs = Math.max(this.lastMvsStateUpdateNs, nowNs);
    }

    public synchronized void recordValidPixelDecoded(long nowNs, boolean actualChange, boolean isMvs) {
        this.lastValidPixelDecodeNs = Math.max(this.lastValidPixelDecodeNs, nowNs);
        if (actualChange) {
            this.lastActualPixelChangeNs = Math.max(this.lastActualPixelChangeNs, nowNs);
        }
        if (isMvs && actualChange) {
            this.lastMvsPixelUpdateNs = Math.max(this.lastMvsPixelUpdateNs, nowNs);
        }
    }

    public synchronized void recordTrustedFrameDecoded(long frameGeneration, long sequence,
                                                       boolean complete, long nowNs) {
        if (frameGeneration != this.generation) return;
        recordTrustedFrameLocked(sequence, complete, nowNs);
    }

    /** Called only after a validated Native transaction finishes, before any presentation delivery. */
    public synchronized void recordNativeFrameCommitted(FrameMetadata metadata, long sourceSequence) {
        recordNativeFrameCommitted(metadata, sourceSequence, metadata.pixelUpdateObserved());
    }

    public synchronized void recordNativeFrameCommitted(FrameMetadata metadata, long sourceSequence, boolean pixelDelivery) {
        if (metadata.transportEpoch() != epoch || metadata.frameGeneration() != generation) return;
        recordTrustedFrameLocked(metadata.frameSequence(), metadata.framebufferCompleteTrusted(), metadata.publishedAtNs());
        nativeCommit.record(metadata, sourceSequence, pixelDelivery);
    }

    private void recordTrustedFrameLocked(long sequence, boolean complete, long nowNs) {
        if (complete && !this.framebufferComplete) {
            this.framebufferComplete = true;
            this.lastCompleteSeedNs = nowNs;
        }
        this.latestValidFrameSequence = Math.max(this.latestValidFrameSequence, sequence);
    }

    public synchronized void recordValidatedFramePublished(long frameGeneration, long sequence,
                                                           boolean complete, long nowNs) {
        if (frameGeneration != this.generation) return;
        recordTrustedFrameLocked(sequence, complete, nowNs);
        if (sequence > this.publishedSequence) {
            if (this.publishedSequence <= this.enqueuedSequence && sequence > this.enqueuedSequence) {
                this.publishLagSinceNs = nowNs;
            }
            this.publishedSequence = sequence;
            this.lastPublishedNs = nowNs;
        }
    }

    /** Suppress only ordinary Apple push no-damage updates. Recovery, pull
     * requests and output transitions keep the conservative delivery path. */
    public synchronized boolean maySkipNativeNoDamage() {
        return nativeCommit.maySkip(serverPush, outputVisible, outputSwitching, framebufferComplete,
                lastRefreshSentNs, lastDrawnNs, drawnSequence);
    }

    public synchronized void recordPresentationDue(long dueNs) { presentationDueNs = dueNs; }

    public synchronized void recordPendingPixels(long frameGeneration, int pixels, long sinceNs) {
        if (frameGeneration != generation) return;
        pendingDirtyPixels = pixels;
        pendingPixelsSinceNs = sinceNs;
    }

    public synchronized boolean hasTrustedFramebuffer() { return framebufferComplete; }

    public synchronized void recordFramebufferTainted() {
        this.framebufferComplete = false;
    }

    // --- 5.3 Frame publish & render ---

    public synchronized void recordFrameEnqueued(long frameGeneration, long sequence,
                                                 int queueDepth, long oldestQueuedNs, long nowNs) {
        if (frameGeneration != this.generation) return;
        if (sequence > this.enqueuedSequence) {
            if (this.enqueuedSequence <= this.appliedSequence && sequence > this.appliedSequence) {
                this.applyLagSinceNs = nowNs;
            }
            this.enqueuedSequence = sequence;
            this.lastEnqueuedNs = nowNs;
            if (this.enqueuedSequence >= this.publishedSequence) {
                this.publishLagSinceNs = 0L;
            }
        }
        this.renderQueueDepth = Math.max(0, queueDepth);
        this.oldestRenderQueuedNs = queueDepth > 0 ? oldestQueuedNs : 0L;
    }

    public synchronized void recordRenderQueueState(int queueDepth, long oldestQueuedNs) {
        this.renderQueueDepth = Math.max(0, queueDepth);
        this.oldestRenderQueuedNs = queueDepth > 0 ? oldestQueuedNs : 0L;
    }

    public synchronized void recordFrameApplied(long frameGeneration, long sequence, long nowNs) {
        if (frameGeneration != this.generation) return;
        if (sequence > this.enqueuedSequence) {
            this.enqueuedSequence = sequence;
            this.lastEnqueuedNs = nowNs;
            if (this.enqueuedSequence >= this.publishedSequence) {
                this.publishLagSinceNs = 0L;
            }
        }
        if (sequence > this.appliedSequence) {
            if (this.appliedSequence <= this.drawnSequence && sequence > this.drawnSequence) {
                this.drawLagSinceNs = nowNs;
            }
            this.appliedSequence = sequence;
            this.lastAppliedNs = nowNs;
            if (this.appliedSequence >= this.enqueuedSequence) {
                this.applyLagSinceNs = 0L;
            }
        }
    }

    public synchronized void recordFrameDrawn(long frameGeneration, long sequence, long nowNs) {
        if (frameGeneration != this.generation) return;
        // Applying and drawing share the same monotonic progress transition.
        recordFrameApplied(frameGeneration, sequence, nowNs);
        if (sequence > this.drawnSequence) {
            this.drawnSequence = sequence;
            this.lastDrawnNs = nowNs;
            if (this.drawnSequence >= this.appliedSequence) {
                this.drawLagSinceNs = 0L;
            }
        }
    }

    /** After an exact acknowledged lease: Native Post/logical progress, not compositor presentation.
     * Output revision and generation are checked under the progress monitor. */
    public synchronized boolean recordNativePost(long frameGeneration, long outputRevision, long sequence, long nowNs,
                                                  long decodedAtNs, long postReturnedAtNs, PresentOutcome outcome) {
        if (frameGeneration != generation || outputRevision != outputGeneration || !outputVisible
                || sequence <= appliedSequence) return false;
        recordFrameDrawn(frameGeneration, sequence, nowNs);
        inputFeedback.post(frameGeneration, outputRevision, decodedAtNs, postReturnedAtNs, outcome);
        return true;
    }

    public synchronized void resetOutputSequences(long nowNs) {
        inputFeedback.invalidate();
        inputBurst.clear();
        this.enqueuedSequence = 0L;
        this.lastEnqueuedNs = 0L;
        this.applyLagSinceNs = 0L;
        this.appliedSequence = 0L;
        this.lastAppliedNs = 0L;
        this.drawLagSinceNs = 0L;
        this.drawnSequence = 0L;
        this.lastDrawnNs = 0L;
        this.publishLagSinceNs = this.publishedSequence > 0L ? nowNs : 0L;
        this.renderQueueDepth = 0;
        this.oldestRenderQueuedNs = 0L;
        this.outputChangedNs = nowNs;
    }

    public synchronized void recordOutputState(OutputType type, long nextOutputGen,
                                               boolean visible, boolean switching, long nowNs) {
        OutputType normalized = type == null ? OutputType.PAD : type;
        boolean changed = normalized != this.outputType || nextOutputGen != this.outputGeneration
                || visible != this.outputVisible || switching != this.outputSwitching;
        this.outputType = normalized;
        if (nextOutputGen >= 0) this.outputGeneration = nextOutputGen;
        this.outputVisible = visible;
        this.outputSwitching = switching;
        if (changed) {
            inputFeedback.invalidate();
            inputBurst.clear();
            this.outputChangedNs = nowNs;
            if (visible && this.lastDrawnNs == 0L) {
                this.lastDrawnNs = nowNs;
            }
        }
    }

    public synchronized void recordOutputVisible(boolean visible, long nowNs) {
        if (this.outputVisible != visible) {
            inputFeedback.invalidate();
            inputBurst.clear();
            this.outputVisible = visible;
            this.outputChangedNs = nowNs;
        }
    }

    // --- 5.4 Input ---

    public synchronized void recordMeaningfulInputAccepted(InputKind kind, long nowNs) {
        if (kind == null || kind == InputKind.NONE) return;
        this.lastMeaningfulInputKind = kind;
        this.lastMeaningfulInputAcceptedNs = Math.max(this.lastMeaningfulInputAcceptedNs, nowNs);
    }

    public synchronized void recordMeaningfulInputSent(InputKind kind, long nowNs) {
        if (kind == null || kind == InputKind.NONE) return;
        this.lastMeaningfulInputKind = kind;
        inputBurst.sent(nowNs, lastMeaningfulInputSentNs, lastActualPixelChangeNs, outputVisible, outputSwitching);
        this.lastMeaningfulInputSentNs = Math.max(this.lastMeaningfulInputSentNs, nowNs);
        this.lastNetWriteNs = Math.max(this.lastNetWriteNs, nowNs);
        inputFeedback.flushed(kind, generation, outputGeneration, outputVisible && !outputSwitching, nowNs);
    }

    public synchronized void recordInputQueueState(int queueDepth, long oldestQueuedNs) {
        this.inputQueueDepth = Math.max(0, queueDepth);
        this.oldestInputQueuedNs = queueDepth > 0 ? oldestQueuedNs : 0L;
    }

    public synchronized long outputGeneration() { return outputGeneration; }

    public String inputFeedbackSummary() { return inputFeedback.summary(clock.getAsLong()); }

    public Snapshot snapshot() {
        return snapshot(clock.getAsLong());
    }

    public synchronized Snapshot snapshot(long nowNs) {
        return new Snapshot(
                epoch,
                generation,
                serverPush,
                lastNetReadNs,
                lastNetWriteNs,
                lastProtocolMsgNs,
                currentMsgStartNs,
                readBlockedSinceNs,
                writeBlockedSinceNs,
                lastRefreshSentNs,
                lastAppleSubscribeSentNs,
                lastValidPixelDecodeNs,
                lastActualPixelChangeNs,
                lastFramebufferUpdateNs,
                latestValidFrameSequence,
                lastCompleteSeedNs,
                framebufferComplete,
                lastMvsStateUpdateNs,
                lastMvsPixelUpdateNs,
                observedEncoding,
                publishedSequence,
                lastPublishedNs,
                publishLagSinceNs,
                enqueuedSequence,
                lastEnqueuedNs,
                applyLagSinceNs,
                appliedSequence,
                lastAppliedNs,
                drawLagSinceNs,
                drawnSequence,
                lastDrawnNs,
                renderQueueDepth,
                oldestRenderQueuedNs,
                outputType,
                outputGeneration,
                outputVisible,
                outputSwitching,
                outputChangedNs,
                lastMeaningfulInputAcceptedNs,
                lastMeaningfulInputSentNs,
                lastMeaningfulInputKind,
                inputQueueDepth,
                oldestInputQueuedNs,
                rectangleProgress.snapshot(nowNs),
                nowNs,
                presentationDueNs,
                pendingPixelsSinceNs,
                pendingDirtyPixels,
                nativeCommit.sourceSequence,
                nativeCommit.frameSequence,
                nativeCommit.decodedNs,
                nativeCommit.committedNs,
                inputBurst.oldest(lastActualPixelChangeNs, lastMeaningfulInputSentNs));
    }

    public RectangleProgress rectangleProgress() {
        return rectangleProgress;
    }
}
