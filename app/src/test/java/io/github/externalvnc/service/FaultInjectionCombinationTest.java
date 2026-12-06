package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingCapabilities.VerificationLevel;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.FrameHealthReason;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlMode.ApplePushCapability;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.TrafficEstimator;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.repo.ViewerSettingsStore;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.quality.EncodingSwitchCoordinator;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Mandatory 6 combination fault-injection scenarios (§7.3) verifying cross-component interactions
 * across traffic control, Apple Push, runtime encoding switch, frame recovery, operation identity
 * fencing, Pad/HDMI output switching, multi-reconnect accounting, and display scope narrowing.
 */
public class FaultInjectionCombinationTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    // -------------------------------------------------------------------------
    // Combo 1: Soft traffic budget + Apple Push control + weak-net delay +
    //          user disables experimental toggle mid-flight
    // -------------------------------------------------------------------------
    @Test public void combo1_softBudgetPlusApplePushWeakNetAndExperimentalToggleOffMidFlight() {
        Harness h = new Harness(
                new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true),
                new TrafficControlPreferences(false, false, 5.0, true, false));
        AtomicReference<ApplePushStatus> pushStatus = new AtomicReference<>(ApplePushStatus.defaultPush(1920, 1080));
        AtomicInteger rollbackCalls = new AtomicInteger();
        AtomicInteger lastFps = new AtomicInteger(30);
        List<Integer> fpsHistory = new ArrayList<>();

        h.conn = new StubConn() {
            @Override public void setTargetFps(int fps) {
                lastFps.set(fps);
                fpsHistory.add(fps);
            }
            @Override public boolean requestApplePushThrottle(int intervalMs, boolean auth,
                                                              long baselineBps, double baselineFps) {
                if (!auth) return false;
                pushStatus.set(new ApplePushStatus(PushMode.THROTTLED_PUSH, false, intervalMs,
                        0, 0, 1920, 1080, EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY),
                        true, false, "verifying", VerificationPhase.WAITING_VERIFY));
                h.events.onApplePushStatusChanged(pushStatus.get());
                return true;
            }
            @Override public boolean rollbackApplePush(String reason) {
                rollbackCalls.incrementAndGet();
                pushStatus.set(ApplePushStatus.defaultPush(1920, 1080));
                h.events.onApplePushStatusChanged(pushStatus.get());
                return true;
            }
            @Override public ApplePushStatus evaluateApplePushVerification(
                    long observedBps, double observedFps, int receivedFrames) {
                return pushStatus.get();
            }
            @Override public ApplePushStatus applePushStatus() {
                return pushStatus.get();
            }
        };

        h.connectAndSeed(64, 64, true);
        // Prime an active Apple Push verification while traffic is 30 MB/min (> 5 MB/min soft budget)
        h.conn.requestApplePushThrottle(120, true, 500_000L, 10.0);
        h.drainUi();
        int fpsBeforeVerify = lastFps.get();
        for (int i = 0; i < 6; i++) {
            h.advance(2 * SEC);
            h.recordRxBytes(1_000_000L); // 30 MB/min sustained
            h.runTick();
        }
        assertEquals("Combo 1: FPS must NOT step down during active Apple Push verification",
                fpsBeforeVerify, lastFps.get());

        // User disables experimental Apple Push toggle mid-flight!
        h.svc.changeTrafficPreferences(new TrafficControlPreferences(false, false, 5.0, false, false));
        h.drainUi();
        assertTrue("Combo 1: Disabling experimental toggle must immediately trigger Apple Push rollback",
                rollbackCalls.get() >= 1);
        assertFalse("Combo 1: Push must no longer be verifying after toggle-off",
                h.svc.trafficControlStatus().applePush().isTransitionInFlight());

        // After disabling experimental Apple Push on Apple DEFAULT_PUSH under sustained 30 MB/min > 5 MB/min:
        // Must NEVER issue new experimental Apple Push requests and must truthfully report
        // softBudgetExceededUnreachable + serverLimitsFurtherOptimization without oscillating FPS!
        int rollbackCountAfterToggle = rollbackCalls.get();
        for (int i = 0; i < 12; i++) {
            h.advance(2 * SEC);
            h.recordRxBytes(1_000_000L); // 30 MB/min sustained (> 5 MB/min)
            h.runTick();
        }
        TrafficControlStatus afterToggle = h.svc.trafficControlStatus();
        assertTrue("Combo 1: Apple DEFAULT_PUSH with experimental toggle OFF must truthfully report softBudgetExceededUnreachable; status="
                + afterToggle + " traffic=" + h.svc.transportStatus().traffic(),
                afterToggle.softBudgetExceededUnreachable());
        assertTrue("Combo 1: Must truthfully report serverLimitsFurtherOptimization",
                afterToggle.serverLimitsFurtherOptimization());
        assertEquals("Combo 1: Must not re-attempt experimental Apple Push or repeat rollbacks",
                rollbackCountAfterToggle, rollbackCalls.get());
        assertEquals("Combo 1: Must not falsely oscillate local FPS on Apple DEFAULT_PUSH",
                fpsBeforeVerify, lastFps.get());
    }

    // -------------------------------------------------------------------------
    // Combo 2: Runtime encoding switch + delayed historical encoding rect +
    //          large-frame reception + outbound queue rejection
    // -------------------------------------------------------------------------
    @Test public void combo2_encodingSwitchDelayedHistoricalRectLargeFrameAndEnqueueRejection() {
        List<Integer> mvsList = Arrays.asList(1011, 1002, 16, 6, 1, 0, -223, -308, 1101, 1105);
        List<Integer> zrleList = Arrays.asList(16, 6, 1, 0, -223, -308, 1101, 1105);
        List<Integer> compatList = Arrays.asList(6, 1, 0, -223, -308, 1101, 1105);

        EncodingCapabilities initial = new EncodingCapabilities(
                EncodingMode.ARD_MVS_PREFERRED, EncodingMode.ARD_MVS_PREFERRED, true, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16, 1002, 1011)),
                mvsList, Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                0, EncodingCapabilities.FallbackReason.NONE);

        // Phase A: MVS -> ZRLE switch completes cleanly, then delayed historical MVS arrives
        EncodingSwitchCoordinator coord = new EncodingSwitchCoordinator();
        long t = 10 * SEC;
        EncodingSwitchCoordinator.Plan plan1 = coord.requestSwitch(
                EncodingMode.ARD_MVS_PREFERRED, EncodingMode.ZRLE_PREFERRED,
                mvsList, zrleList, true, true, 1L, t);
        assertNotNull(plan1);
        assertNotNull(coord.takeReadyForBoundaryFlush(t));
        assertTrue(coord.beginSending(plan1.switchGeneration(), t));
        assertTrue(coord.markFlushed(plan1.switchGeneration(), t + SEC));
        EncodingCapabilities flushed = initial.withRuntimeSwitchFlushed(EncodingMode.ZRLE_PREFERRED, zrleList);
        assertTrue(coord.onDecodedRectangle(EncodingId.ZRLE, true));
        assertTrue(coord.onTargetFramePublished(2L, 10L, t + SEC));
        assertTrue(coord.onFrameApplied(2L, 10L));
        assertEquals(EncodingSwitchCoordinator.State.EFFECTIVE, coord.snapshot().state());
        EncodingCapabilities committed = flushed.withRuntimeSwitchCommitted(EncodingId.ZRLE);
        assertTrue("Combo 2: Delayed historical MVS rect must still be decodable post-commit",
                committed.isAllowedEncoding(EncodingId.ARD_MVS));
        assertFalse("Combo 2: Never-advertised invalid encoding must stay rejected",
                committed.isAllowedEncoding(9999));

        // Phase B: Large frame starts reading while second switch waits for boundary, then enqueue rejects
        FramePipelineProgress pipe = new FramePipelineProgress(1L, () -> 20 * SEC);
        pipe.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, 10 * SEC);
        pipe.recordGenerationChanged(2L, 11 * SEC);
        pipe.recordValidatedFramePublished(2L, 10L, true, 12 * SEC);
        pipe.recordFrameEnqueued(2L, 10L, 0, 0L, 12 * SEC);
        pipe.recordFrameApplied(2L, 10L, 12 * SEC);
        pipe.recordFrameDrawn(2L, 10L, 12 * SEC);
        pipe.recordMessageStarted(15 * SEC);
        pipe.recordSocketState(19 * SEC, 19 * SEC, 18 * SEC, 0L);

        FrameHealthMonitor monitor = new FrameHealthMonitor();
        FrameHealthMonitor.Assessment assess = monitor.evaluate(20 * SEC,
                new FrameHealthMonitor.Observation(pipe.snapshot(20 * SEC), true, false, false, false,
                        false, 0L, 0L, 0L, 0L));
        assertEquals("Combo 2: Active large message must stay protected as LARGE_MESSAGE_READING",
                FrameHealthState.CURRENT, assess.state());
        assertEquals(FrameHealthReason.LARGE_MESSAGE_READING, assess.reason());

        EncodingSwitchCoordinator.Plan plan2 = coord.requestSwitch(
                EncodingMode.ZRLE_PREFERRED, EncodingMode.COMPATIBLE,
                zrleList, compatList, true, true, 2L, 20 * SEC);
        assertNotNull(plan2);
        assertNotNull(coord.takeReadyForBoundaryFlush(20 * SEC));
        assertNotNull("Combo 2: Enqueue rejection must return failed plan immediately",
                coord.onEnqueueFailed(plan2.switchGeneration(), 21 * SEC));
        EncodingSwitchEvent failEvent = coord.toEvent();
        assertEquals(EncodingSwitchEvent.Phase.FAILED, failEvent.phase());
        assertEquals(EncodingSwitchCoordinator.State.FAILED, coord.snapshot().state());
        assertFalse("Combo 2: No switch left hanging after outbound rejection", coord.isInFlight());
    }

    // -------------------------------------------------------------------------
    // Combo 3: Frame recovery (L2 -> L3) + FrameGeneration resize +
    //          Pad/HDMI outputGeneration switch + local snapshot mid-resize
    // -------------------------------------------------------------------------
    @Test public void combo3_frameRecoveryResizePadHdmiSwitchAndMidResizeSnapshotFencing() {
        Harness h = new Harness(
                new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true),
                TrafficControlPreferences.defaults());
        AtomicInteger snapshotGen1Calls = new AtomicInteger();
        AtomicInteger queuedStaleExecutions = new AtomicInteger();
        AtomicLong activeGen = new AtomicLong(1L);
        Queue<Runnable> queuedSnapshotWorker = new ArrayDeque<>();

        h.conn = new StubConn() {
            @Override public boolean requestLocalFrameSnapshot(long expectedGeneration) {
                if (expectedGeneration == 1L) snapshotGen1Calls.incrementAndGet();
                return expectedGeneration == activeGen.get();
            }
        };
        h.connectAndSeed(64, 64, true);
        long padGeneration = h.svc.pipelineSnapshot().outputGeneration();

        // Start manual refresh (L2 local snapshot + L3 remote refresh) on gen=1, PAD outGen=1
        assertTrue(h.svc.refreshAndRebuild());
        assertTrue("Combo 3: Recovery should be active", h.svc.recoveryStatus().recovering());

        // Also queue a deterministic gen=1 local snapshot task that sits pending while resize hits
        FrameSnapshotCoordinator fencedSnap = new FrameSnapshotCoordinator(
                queuedSnapshotWorker::add, (d, t) -> () -> { });
        assertTrue(fencedSnap.request(1L, 1L, () -> {
            if (activeGen.get() != 1L) return false;
            queuedStaleExecutions.incrementAndGet();
            return true;
        }, new FrameSnapshotCoordinator.Callback() {
            @Override public void onUnavailable(long epoch, long generation) { }
            @Override public void onTimedOut(long epoch, long generation) { }
        }));
        assertFalse("Combo 3: Queued snapshot task must await worker", queuedSnapshotWorker.isEmpty());

        // Switch Pad -> HDMI (outputGeneration 1 -> 2) AND resize desktop (frameGeneration 1 -> 2)
        h.svc.setOutputState(FramePipelineProgress.OutputType.HDMI, 2L, true, false);
        // Stale gen=1 draw callback must be ignored!
        h.svc.frameDrawn(1L, 1L, 1L);
        activeGen.set(2L);
        fencedSnap.cancel();
        h.events.onFrameGeneration(2L);
        h.drainUi();

        // Execute the queued gen=1 snapshot task AFTER resize: fencing must prevent stale execution!
        while (!queuedSnapshotWorker.isEmpty()) queuedSnapshotWorker.poll().run();
        h.drainUi();
        assertEquals("Combo 3: Queued gen=1 snapshot must NEVER execute after resize to gen=2",
                0, queuedStaleExecutions.get());
        assertFalse("Combo 3: Old gen=1 recovery must be cancelled on resize",
                h.svc.recoveryStatus().recovering());

        // A refresh triggered during incomplete gen=2 must NOT snapshot superseded gen=1!
        int gen1Before = snapshotGen1Calls.get();
        assertTrue(h.svc.refreshAndRebuild());
        h.drainUi();
        assertEquals("Combo 3: Incomplete gen=2 refresh must never invoke gen=1 snapshot",
                gen1Before, snapshotGen1Calls.get());

        // Deliver gen=2 full seed on HDMI outputGeneration=2 -> cleanly SYNCED!
        FrameMetadata gen2Seed = FrameMetadata.trusted(
                1L, 2L, 1L, h.clock.addAndGet(SEC), h.clock.get(), true, false, true, 0L);
        h.events.onValidatedFrame(gen2Seed, 128, 128, null, new int[128 * 128], true);
        h.drainUi();
        assertEquals(FrameSyncState.SYNCED, h.svc.frameSync());
        assertEquals(FramePipelineProgress.OutputType.HDMI, h.svc.pipelineSnapshot().outputType());
        assertTrue(h.svc.pipelineSnapshot().outputGeneration() > padGeneration);
    }

    // -------------------------------------------------------------------------
    // Combo 4: Recovery budget exhausted + trusted complete 10x10 local dirty rect
    //          (must recover!) vs tainted framebuffer (must strictly reject!)
    // -------------------------------------------------------------------------
    @Test public void combo4_recoveryExhaustedTrustedCompleteLocalDirtyRectRecoversVsTaintedRejected() {
        Harness h = new Harness(
                new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true),
                TrafficControlPreferences.defaults());
        h.connectAndSeed(32, 32, true);

        // Exhaust 2-per-30s render recovery budget
        assertTrue(h.svc.recoverFrame());
        assertTrue(h.svc.recoverFrame());
        assertFalse(h.svc.recoverFrame());
        assertTrue(h.svc.isAutoRecoveryExhausted());
        assertTrue(h.svc.isSuppressingUntrustedDeltas());
        assertEquals(FrameSyncState.DESYNCED, h.svc.frameSync());

        // Part A: Tainted framebuffer with 10x10 local dirty rect MUST be strictly rejected!
        int[] taintedBuf = new int[32 * 32];
        Arrays.fill(taintedBuf, 0xff990000);
        List<FrameRegion> patch10x10 = Collections.singletonList(new FrameRegion(4, 4, 10, 10, new int[100]));
        h.lastDeliveredFrame.set(null);
        FrameMetadata taintedMeta = new FrameMetadata(
                1L, 1L, 3L, h.clock.addAndGet(SEC), h.clock.get(),
                false, true, true, 0L);
        h.events.onValidatedFrame(taintedMeta, 32, 32, patch10x10, taintedBuf, false);
        h.drainUi();
        assertNull("Combo 4A: Tainted framebuffer must NEVER be delivered to UI", h.lastDeliveredFrame.get());
        assertEquals("Combo 4A: Must remain DESYNCED on tainted framebuffer",
                FrameSyncState.DESYNCED, h.svc.frameSync());
        assertTrue("Combo 4A: Untrusted delta suppression must remain active",
                h.svc.isSuppressingUntrustedDeltas());

        // Part B: Trusted complete framebuffer with ONLY 10x10 local dirty rect MUST promote & recover!
        int[] trustedBuf = new int[32 * 32];
        Arrays.fill(trustedBuf, 0xff00aa44);
        FrameMetadata trustedMeta = FrameMetadata.trusted(
                1L, 1L, 4L, h.clock.addAndGet(SEC), h.clock.get(), true, false, true, 0L);
        h.events.onValidatedFrame(trustedMeta, 32, 32, patch10x10, trustedBuf, false);
        h.drainUi();
        assertNotNull("Combo 4B: Trusted complete 10x10 update must deliver promoted full baseline",
                h.lastDeliveredFrame.get());
        assertNotNull(h.lastDeliveredFrame.get().pixels);
        assertNull(h.lastDeliveredFrame.get().regions);
        assertEquals(0xff00aa44, h.lastDeliveredFrame.get().pixels[0]);
        assertEquals("Combo 4B: Exhausted recovery must return to SYNCED immediately",
                FrameSyncState.SYNCED, h.svc.frameSync());
        assertFalse(h.svc.isSuppressingUntrustedDeltas());
    }

    // -------------------------------------------------------------------------
    // Combo 5: Active encoding switch verification + frame pressure stress +
    //          manual refresh preemption (zero FPS step mid-verify & clean cancel)
    // -------------------------------------------------------------------------
    @Test public void combo5_activeEncodingSwitchVerificationUnderPressurePreemptedByManualRefresh() {
        Harness h = new Harness(
                new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, QualitySettings.Color.RGB565, true),
                new TrafficControlPreferences(true, false, 5.0, false, true));
        AtomicBoolean switchActive = new AtomicBoolean();
        AtomicInteger cancelSwitchCalls = new AtomicInteger();
        AtomicInteger redrawCalls = new AtomicInteger();
        AtomicInteger lastFps = new AtomicInteger(10);

        h.conn = new StubConn() {
            @Override public void setTargetFps(int fps) { lastFps.set(fps); }
            @Override public boolean requestAutomaticEncodingSwitch(EncodingMode target, long token) {
                assertEquals(EncodingMode.ZRLE_PREFERRED, target);
                switchActive.set(true);
                return true;
            }
            @Override public void cancelRuntimeEncodingSwitch(long token, String reason) {
                if (switchActive.getAndSet(false)) {
                    cancelSwitchCalls.incrementAndGet();
                    h.events.onEncodingSwitchEvent(new EncodingSwitchEvent(token, 1L,
                            EncodingSwitchEvent.Phase.CANCELLED, EncodingMode.COMPATIBLE,
                            EncodingMode.ZRLE_PREFERRED, false, false,
                            EncodingSwitchEvent.Reason.ROLLBACK_OBSERVED));
                }
            }
            @Override public boolean requestRefresh(RefreshReason reason, OperationIdentity identity) {
                redrawCalls.incrementAndGet();
                long now = h.clock.get();
                h.events.onRecoveryRefreshEvent(new RecoveryRefreshEvent(
                        identity, reason, RecoveryRefreshEvent.Phase.SENDING, now, true));
                h.events.onRecoveryRefreshEvent(new RecoveryRefreshEvent(
                        identity, reason, RecoveryRefreshEvent.Phase.FLUSHED, now, true));
                return true;
            }
        };

        h.connectAndSeed(64, 64, true);
        // Advertise DEVICE_VERIFIED ZRLE so policy triggers an encoding switch under severe pressure
        EncodingCapabilities caps = new EncodingCapabilities(
                EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, true, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16)),
                Arrays.asList(6, 1, 0), Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                0, EncodingCapabilities.FallbackReason.NONE)
                .withVerificationLevel(EncodingId.ZRLE, VerificationLevel.DEVICE_VERIFIED);
        h.events.onEncodingCapabilities(caps);
        h.drainUi();

        // Feed sustained severe network/budget pressure until encoding switch launches
        for (int i = 0; i < 12 && !switchActive.get(); i++) h.encodingWindow();
        assertTrue(switchActive.get());
        int fpsWhileVerifying = lastFps.get();
        for (int i = 0; i < 4; i++) {
            h.advance(2 * SEC);
            h.recordRxBytes(1_000_000L);
            h.runTick();
        }
        assertEquals("Combo 5: FPS must NOT step during active encoding switch verification",
                fpsWhileVerifying, lastFps.get());

        // Manual refresh preempts active verification immediately
        assertTrue(h.svc.refreshAndRebuild());
        h.drainUi();
        assertTrue("Combo 5: Manual refresh must immediately cancel in-flight encoding switch",
                cancelSwitchCalls.get() >= 1);
        assertFalse(switchActive.get());
        assertEquals("Combo 5: Exactly one manual refresh sent without storm", 1, redrawCalls.get());
        assertEquals("Combo 5: Traffic controller must report PAUSED_BY_RECOVERY",
                TrafficControlStatus.State.PAUSED_BY_RECOVERY, h.svc.trafficControlStatus().state());

        // Remote full frame completes manual refresh -> SYNCED
        FrameMetadata fresh = FrameMetadata.trusted(
                1L, 1L, 20L, h.clock.addAndGet(SEC), h.clock.get(), true, false, true, 0L);
        h.events.onValidatedFrame(fresh, 64, 64, null, new int[64 * 64], true);
        h.drainUi();
        assertEquals(FrameRecoveryStatus.Result.SUCCEEDED, h.svc.recoveryStatus().lastResult());
    }

    @Test public void rt45AndRt50_localRebindPreservesEncodingOwnerUntilExperimentSafelyEnds() {
        Harness h = new Harness(new QualitySettings(QualityMode.WEAK_NETWORK, 5, 0, QualitySettings.Color.RGB565, true),
                new TrafficControlPreferences(true, false, 5.0, false, true));
        AtomicLong submitted = new AtomicLong();
        List<Long> cancelled = new ArrayList<>();
        h.conn = new StubConn() {
            @Override public boolean requestAutomaticEncodingSwitch(EncodingMode target, long token) {
                assertEquals(EncodingMode.ZRLE_PREFERRED, target);
                assertEquals(0L, submitted.getAndSet(token));
                return true;
            }
            @Override public void cancelRuntimeEncodingSwitch(long token, String reason) { cancelled.add(token); }
        };
        h.connectAndSeed(64, 64, true);
        h.events.onEncodingCapabilities(new EncodingCapabilities(
                EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, true, "RGB565",
                Set.of(0, 1, 6, 16), List.of(6, 1, 0), Set.of(), Set.of(6), Set.of(), 0, null)
                .withVerificationLevel(EncodingId.ZRLE, VerificationLevel.DEVICE_VERIFIED));
        h.drainUi();
        for (int i = 0; i < 12 && submitted.get() == 0; i++) h.encodingWindow();
        long owner = submitted.get();
        assertTrue(owner > 0);

        h.svc.setOutputState(FramePipelineProgress.OutputType.HDMI, 2L, true, true);
        h.svc.defaultNetworkChanged();
        h.encodingWindow();
        assertTrue(cancelled.isEmpty());
        assertEquals(owner, h.svc.trafficControlStatus().lastAction().token());
        assertEquals(TrafficAction.Result.VERIFYING, h.svc.trafficControlStatus().lastAction().result());

        h.svc.changeTrafficPreferences(new TrafficControlPreferences(true, false, 5.0, false, false));
        assertEquals(List.of(owner), cancelled);
        h.events.onEncodingSwitchEvent(encodingEvent(owner, EncodingSwitchEvent.Phase.CANCEL_PENDING,
                EncodingSwitchEvent.Reason.CANCELLED_USER));
        h.drainUi();
        assertEquals(TrafficAction.Result.VERIFYING, h.svc.trafficControlStatus().lastAction().result());
        h.events.onEncodingSwitchEvent(encodingEvent(owner, EncodingSwitchEvent.Phase.ROLLBACK_UNCONFIRMED,
                EncodingSwitchEvent.Reason.ROLLBACK_TIMEOUT));
        h.drainUi();
        assertEquals(TrafficAction.Result.UNCONFIRMED, h.svc.trafficControlStatus().lastAction().result());
        assertEquals(SessionService.State.CONNECTED, h.svc.state());
    }

    @Test public void rt46_applePushVerificationCompletesWhileLocalOutputSwitchIsInProgress() {
        Harness h = new Harness(new QualitySettings(QualityMode.WEAK_NETWORK, 5, 0, QualitySettings.Color.RGB565, true),
                new TrafficControlPreferences(false, false, 5.0, true, false));
        AtomicReference<ApplePushStatus> push = new AtomicReference<>(ApplePushStatus.defaultPush(64, 64));
        AtomicInteger commands = new AtomicInteger(), rollbacks = new AtomicInteger();
        h.conn = new StubConn() {
            @Override public ApplePushStatus applePushStatus() { return push.get(); }
            @Override public ApplePushStatus evaluateApplePushVerification(long bps, double fps, int received) {
                return push.get();
            }
            @Override public boolean requestApplePushThrottle(int intervalMs, boolean authorized, long bps, double fps) {
                assertTrue(authorized);
                commands.incrementAndGet();
                push.set(pushStatus(VerificationPhase.WAITING_VERIFY));
                return true;
            }
            @Override public boolean rollbackApplePush(String reason) { rollbacks.incrementAndGet(); return true; }
        };
        h.connectAndSeed(64, 64, true);
        for (int i = 0; i < 12 && commands.get() == 0; i++) h.trafficWindow();
        assertEquals(1, commands.get());
        long token = h.svc.trafficControlStatus().lastAction().token();
        h.svc.setOutputState(FramePipelineProgress.OutputType.HDMI, 2L, true, true);
        h.trafficWindow();
        assertEquals(TrafficAction.Result.VERIFYING, h.svc.trafficControlStatus().lastAction().result());
        push.set(pushStatus(VerificationPhase.EFFECTIVE));
        h.trafficWindow();
        assertEquals(token, h.svc.trafficControlStatus().lastAction().token());
        assertEquals(TrafficAction.Result.EFFECTIVE, h.svc.trafficControlStatus().lastAction().result());
        assertEquals(0, rollbacks.get());
        assertEquals(1, commands.get());
    }

    @Test public void rt47_remoteGeometryConfirmsAutomaticDisplayAcrossActivityRecreation() {
        Harness h = new Harness(new QualitySettings(QualityMode.WEAK_NETWORK, 5, 0, QualitySettings.Color.RGB565, true),
                new TrafficControlPreferences(false, true, 5.0, false, false));
        List<RemoteDisplay> screens = List.of(new RemoteDisplay(7L, 0, 0, 64, 64, true),
                new RemoteDisplay(8L, 64, 0, 32, 64, false));
        List<Long> wireSelections = new ArrayList<>();
        h.conn = new StubConn() {
            @Override public List<RemoteDisplay> getRemoteDisplays() { return screens; }
            @Override public boolean supportsDisplaySwitch() { return true; }
            @Override public boolean submitDisplaySwitch(io.github.externalvnc.common.DisplaySwitchCommand command) {
                var identity = command.identity();
                long now = command.wire().sinceNs();
                if (!command.claim(identity.session(), identity.frame().frameGeneration(),
                        identity.output().outputGeneration(), now)) return false;
                wireSelections.add(command.displayId());
                return command.flushed(now);
            }
        };
        h.connectAndSeed(96, 64, true);
        h.events.onRemoteDisplaysChanged(screens, true);
        h.events.onFramebufferGeometryChanged(96, 64, null);
        h.drainUi();
        for (int i = 0; i < 12 && wireSelections.isEmpty(); i++) h.trafficWindow();
        assertEquals(List.of(7L), wireSelections);
        long token = h.svc.trafficControlStatus().lastAction().token();
        assertTrue(h.svc.displayScopeStatus().verifying());
        long outputGeneration = h.svc.pipelineSnapshot().outputGeneration();
        h.svc.detach(h.observer);
        h.attachObserver();
        assertTrue(h.svc.pipelineSnapshot().outputGeneration() > outputGeneration);

        h.events.onFramebufferGeometryChanged(32, 64, 8L);
        h.drainUi();
        assertTrue(h.svc.displayScopeStatus().verifying());
        h.events.onFrameGeneration(2L);
        h.events.onFramebufferGeometryChanged(64, 64, 7L);
        h.drainUi();
        assertEquals(Long.valueOf(7L), h.svc.displayScopeStatus().activeDisplayId());
        assertTrue(h.svc.displayScopeStatus().serverReducedArea());
        assertEquals(token, h.svc.trafficControlStatus().lastAction().token());
        assertEquals(TrafficAction.Result.EFFECTIVE, h.svc.trafficControlStatus().lastAction().result());
        assertEquals(List.of(7L), wireSelections);
    }

    @Test public void rt52_incompleteEncodingSendRespectsReconnectPreferenceWithoutFallback() {
        for (boolean autoReconnect : new boolean[]{false, true}) {
            Harness h = new Harness(
                    new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, autoReconnect),
                    TrafficControlPreferences.defaults());
            Queue<Runnable> readers = new ArrayDeque<>();
            h.backgroundExec = readers::add;
            List<EncodingMode> attemptedModes = new ArrayList<>();
            h.conn = new StubConn() {
                @Override public void setEncodingMode(EncodingMode mode) { attemptedModes.add(mode); }
                @Override public void runBlocking() {
                    h.events.onError(new BusinessException(BusinessException.Code.ENCODING_SWITCH_UNCERTAIN));
                }
            };
            h.connectAndSeed(64, 64, false);
            readers.remove().run();
            h.drainUi();
            assertEquals(BusinessException.Code.ENCODING_SWITCH_UNCERTAIN, h.svc.status().failure().code());
            assertEquals(autoReconnect ? SessionService.State.RECONNECT_WAIT : SessionService.State.FAILED,
                    h.svc.state());
            h.advance(3 * SEC);
            h.runTick();
            assertEquals(autoReconnect ? List.of(EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE)
                    : List.of(EncodingMode.COMPATIBLE), attemptedModes);
            assertEquals(autoReconnect ? 1 : 0, readers.size());
        }
    }

    private static EncodingSwitchEvent encodingEvent(long token, EncodingSwitchEvent.Phase phase,
                                                      EncodingSwitchEvent.Reason reason) {
        return new EncodingSwitchEvent(token, 1L, phase, EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED,
                false, false, reason);
    }

    private static ApplePushStatus pushStatus(VerificationPhase phase) {
        return new ApplePushStatus(PushMode.THROTTLED_PUSH, false, 200, 0, 0, 64, 64,
                Set.of(ApplePushCapability.INTERVAL_CONTROL_VERIFIED), phase == VerificationPhase.WAITING_VERIFY,
                false, phase.name(), phase);
    }

    // -------------------------------------------------------------------------
    // Combo 6: 100 reconnects + stale logical session teardown callbacks +
    //          display scope narrowing + restore all displays
    // -------------------------------------------------------------------------
    @Test public void combo6_hundredReconnectsStaleLogicalTeardownAndDisplayScopeNarrowRestore() {
        TrafficEstimator est = new TrafficEstimator();
        long session1 = 100L;
        est.resetForNewLogicalSession(session1);

        // Simulate 100 reconnect epochs with monotonic byte commits and duplicate teardown retries
        for (long epoch = 1L; epoch <= 100L; epoch++) {
            est.commitTransportTotals(session1, epoch, 50_000L, 2_000L);
            // Duplicate teardown callback for same epoch must be idempotent
            est.commitTransportTotals(session1, epoch, 50_000L, 2_000L);
            assertTrue("Combo 6: Tracked epoch ring must remain strictly bounded <= 64",
                    est.trackedEpochCount() <= TrafficEstimator.MAX_TRACKED_EPOCHS);
        }
        SessionMetrics.Sample empty = new SessionMetrics(System::nanoTime).snapshot(false);
        var s1Total = est.estimate(true, 101L, empty, 0L, 0L);
        assertEquals("Combo 6: Exact cumulative RX across 100 reconnect epochs",
                5_000_000L, s1Total.sessionRxBytes());
        assertEquals("Combo 6: Exact cumulative TX across 100 reconnect epochs",
                200_000L, s1Total.sessionTxBytes());

        // Start a brand-new logical session #2 -> stale teardown from logical session #1 MUST be dropped!
        long session2 = 200L;
        est.resetForNewLogicalSession(session2);
        est.commitTransportTotals(session1, 101L, 9_999_999L, 888_888L);
        est.commitTransportTotals(session2, 1L, 12_345L, 678L);
        var s2Total = est.estimate(true, 2L, empty, 0L, 0L);
        assertEquals("Combo 6: Zero byte leak from stale logical session #1",
                12_345L, s2Total.sessionRxBytes());
        assertEquals(678L, s2Total.sessionTxBytes());

        // Dual-display scope narrowing (4740x2160 -> single 1920x1080) & one-tap restore all displays
        DisplayScopeController scope = new DisplayScopeController();
        RemoteDisplay d1 = new RemoteDisplay(1L, 0, 0, 1920, 1080, true);
        RemoteDisplay d2 = new RemoteDisplay(2L, 1920, 0, 2820, 2160, false);
        scope.onRemoteDisplaysChanged(Arrays.asList(d1, d2), true);
        scope.onServerGeometry(4740, 2160, null);
        scope.recordInteractionCoordinate(400, 300);
        assertTrue(scope.canAutoNarrowToSingleDisplay(true));

        RemoteDisplay picked = scope.pickAutoTargetDisplay();
        assertNotNull(picked);
        assertEquals(1L, picked.id);

        scope.onSwitchRequested(1L, true, 40 * SEC);
        assertTrue("Combo 6: Server shrinking 4740x2160 -> 1920x1080 must confirm real area reduction",
                scope.onServerGeometry(1920, 1080, 1L));
        DisplayScopeStatus narrowed = scope.status();
        assertEquals(DisplayScopeStatus.ScopeMode.SINGLE_DISPLAY, narrowed.mode());
        assertTrue(narrowed.serverReducedArea());
        assertTrue("Combo 6: Area reduction should exceed 50%", narrowed.areaReductionPercent() > 50.0);
        assertTrue("Combo 6: Auto-narrowed state must expose Restore All Displays",
                narrowed.canRestoreAllDisplays());

        // User taps Restore All Displays
        scope.onSwitchRequested(null, false, 50 * SEC);
        scope.onServerGeometry(4740, 2160, null);
        DisplayScopeStatus restored = scope.status();
        assertEquals(DisplayScopeStatus.ScopeMode.ALL_DISPLAYS, restored.mode());
        assertFalse(restored.canRestoreAllDisplays());
        assertFalse(restored.serverReducedArea());
    }

    // -------------------------------------------------------------------------
    // Minimal deterministic SessionService harness
    // -------------------------------------------------------------------------
    private static final class Harness {
        final AtomicLong clock = new AtomicLong(10 * SEC);
        final Queue<Runnable> ui = new ArrayDeque<>();
        final List<Runnable> scheduled = new ArrayList<>();
        final AtomicReference<SessionService.Frame> lastDeliveredFrame = new AtomicReference<>();
        java.util.concurrent.Executor backgroundExec = task -> { };
        RemoteConnection conn = new StubConn();
        DesktopEvents events;
        SessionService.Observer observer;
        final SessionService svc;

        Harness(QualitySettings quality, TrafficControlPreferences tc) {
            ConnectionProfile profile = new ConnectionProfile("p1", "Mac", "127.0.0.1", 5900, "",
                    AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            ViewerSettings vs = new ViewerSettings(true, true, quality, EncodingMode.COMPATIBLE,
                    tc, 1f, 2f, 2.5f, 4f, .5f);
            svc = new SessionService(
                    new RemoteSession((p, u, pw, m, ev) -> {
                        events = ev;
                        return conn;
                    }),
                    new SavedProfiles(new ProfileStore() {
                        @Override public List<ConnectionProfile> list() { return List.of(profile); }
                        @Override public ConnectionProfile find(String id) { return profile; }
                        @Override public String defaultId() { return profile.id; }
                        @Override public void upsert(ConnectionProfile v) { }
                        @Override public void makeDefault(String id) { }
                        @Override public void remove(String id) { }
                    }),
                    new SavedPasswords(new PasswordStore() {
                        @Override public boolean hasSavedPassword(String id) { return false; }
                        @Override public String load(String id) { return null; }
                        @Override public void save(String id, String pw) { }
                        @Override public void remove(String id) { }
                    }),
                    new ViewerPreferences(new ViewerSettingsStore() {
                        private ViewerSettings cur = vs;
                        @Override public ViewerSettings read(ViewerSettings defaults) { return cur; }
                        @Override public void save(ViewerSettings settings) { cur = settings; }
                    }),
                    task -> backgroundExec.execute(task),
                    ui::add,
                    (l, c, msg) -> { },
                    err -> { },
                    clock::get,
                    () -> 0.5,
                    (delay, task) -> {
                        scheduled.add(task);
                        return () -> scheduled.remove(task);
                    });
            attachObserver();
        }

        void attachObserver() {
            observer = new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onFrame(SessionService.Frame frame) {
                    lastDeliveredFrame.set(frame);
                    svc.frameApplied(frame, 500_000L);
                    svc.frameDrawn(frame.epoch, frame.generation, frame.sequence);
                }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }
            };
            svc.attach(observer);
            svc.setOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false);
        }

        void connectAndSeed(int w, int h, boolean applePush) {
            svc.start("p1", null);
            drainUi();
            events.onNegotiated(AuthMode.AUTO, true, applePush);
            events.onApplePushStatusChanged(applePush ? ApplePushStatus.defaultPush(w, h) : ApplePushStatus.standardRfb());
            events.onConnected("Mac", w, h);
            drainUi();
            events.onFrameGeneration(1L);
            drainUi();
            FrameMetadata seed = FrameMetadata.trusted(
                    1L, 1L, 1L, clock.get(), clock.get(), true, false, true, 0L);
            events.onValidatedFrame(seed, w, h, null, new int[w * h], true);
            drainUi();
            assertEquals(SessionService.State.CONNECTED, svc.state());
            assertEquals(FrameSyncState.SYNCED, svc.frameSync());
        }

        void advance(long deltaNs) { clock.addAndGet(deltaNs); }

        void recordRxBytes(long bytes) {
            events.metrics().read((int) bytes);
            events.metrics().received(200_000L, 100_000L, 20);
        }

        void trafficWindow() {
            advance(2 * SEC);
            recordRxBytes(1_000_000L);
            runTick();
        }

        void encodingWindow() {
            for (int rect = 0; rect < 5; rect++) {
                events.metrics().decodedRectangle(EncodingId.ZLIB, 4096, 2000, 8192, 200_000L, 500_000L);
                events.metrics().decodedRectangle(EncodingId.ZRLE, 4096, 1000, 8192, 200_000L, 500_000L);
            }
            trafficWindow();
        }

        void runTick() {
            List<Runnable> copy = new ArrayList<>(scheduled);
            for (Runnable r : copy) r.run();
            drainUi();
        }

        void drainUi() {
            while (!ui.isEmpty()) ui.poll().run();
        }
    }

    @Test public void rollbackCallbackFinishesAppActionDuringOutputPauseAndFencesEarlierStatus() {
        var rig = new TrafficRig(new TrafficControlPreferences(false, false, 5, true, false));
        rig.startApple();
        rig.awaitAction(TrafficAction.Kind.ADJUST_APPLE_PUSH);
        long token = rig.traffic.status(false).lastAction().token();
        rig.outputSwitching = true;
        rig.traffic.updatePreferences(rig.prefs, rig.prefs.withExperimentalApplePushControl(false),
                true, true, rig.now, rig.session);
        assertEquals(1, rig.rollbacks);
        var unconfirmed = rig.makeStatus(VerificationPhase.ROLLBACK_UNCONFIRMED, 8);
        rig.traffic.onApplePushStatusChanged(unconfirmed, rig.now);
        rig.traffic.onApplePushStatusChanged(rig.makeStatus(VerificationPhase.SENDING, 7), rig.now);
        assertEquals(token, rig.traffic.status(true).lastAction().token());
        assertEquals(TrafficAction.Result.UNCONFIRMED, rig.traffic.status(true).lastAction().result());
        assertEquals(unconfirmed, rig.traffic.applePushStatus());
        rig.window();
        assertEquals(TrafficControlStatus.State.PAUSED_BY_RECOVERY, rig.traffic.status(true).state());
    }

    @Test public void ignoredIntervalCanOnlySelectPacingWhenBothPolicyAndTransportAllowIt() {
        var rig = new TrafficRig(new TrafficControlPreferences(false, false, 5, true, false));
        rig.startApple();
        rig.awaitAction(TrafficAction.Kind.ADJUST_APPLE_PUSH);
        assertEquals(1, rig.intervals);
        rig.traffic.onApplePushStatusChanged(rig.makeStatus(VerificationPhase.UNSUPPORTED, 8), rig.now);
        assertEquals(TrafficAction.Result.UNSUPPORTED, rig.traffic.status(false).lastAction().result());
        rig.traffic.onTransientFrameSynced(rig.now);
        for (int i = 0; i < 30 && rig.paced == 0; i++) rig.window();
        assertEquals(1, rig.paced);
        rig.traffic.onApplePushStatusChanged(rig.makeStatus(VerificationPhase.UNSUPPORTED, 10), rig.now);
        ineligibleApplePreferencesRemainStored(rig.prefs);
    }

    private static void ineligibleApplePreferencesRemainStored(TrafficControlPreferences stored) {
        var rig = new TrafficRig(stored);
        rig.allowExperiments = false;
        rig.startApple();
        for (int i = 0; i < 8; i++) rig.window();
        assertEquals(0, rig.intervals);
        assertEquals(0, rig.paced);
        assertTrue(stored.experimentalApplePushControl());
        assertFalse(rig.traffic.status(false).experimentalApplePushEnabled());
        assertTrue(rig.traffic.status(false).softBudgetExceededUnreachable());
    }

    @Test public void confirmedAndIgnoredDisplayTransitionsReleaseTheirOwnAction() {
        for (boolean serverApplies : new boolean[]{true, false}) {
            var rig = new TrafficRig(new TrafficControlPreferences(false, true, 5, false, false));
            rig.startApple();
            rig.displays.onRemoteDisplaysChanged(List.of(new RemoteDisplay(1, 0, 0, 64, 64, true),
                    new RemoteDisplay(2, 64, 0, 64, 64, false)), true);
            rig.displays.onServerGeometry(128, 64, null);
            rig.awaitAction(TrafficAction.Kind.SWITCH_DISPLAY_SCOPE);
            assertEquals(1, rig.displayRequests);
            if (serverApplies) {
                assertTrue(rig.displays.onServerGeometry(64, 64, 1L));
                rig.traffic.onDisplayScopeConfirmed(rig.displays.status(), 2, 1, 1, 1, rig.now);
                assertEquals(TrafficAction.Result.VERIFYING, rig.traffic.status(false).lastAction().result());
                rig.traffic.onDisplayScopeConfirmed(rig.displays.status(), 1, 1, 1, 1, rig.now);
                assertEquals(TrafficAction.Result.EFFECTIVE, rig.traffic.status(false).lastAction().result());
            } else {
                rig.now += 45 * SEC;
                rig.window();
                assertEquals(TrafficAction.Result.UNSUPPORTED, rig.traffic.status(false).lastAction().result());
            }
        }
    }

    @Test public void changedTransportAdmissionOrRefusedSelectionIsReportedWithoutLeakingOwnership() {
        var push = new TrafficRig(new TrafficControlPreferences(false, false, 5, true, false));
        push.acceptPush = false;
        push.startApple();
        push.awaitAction(TrafficAction.Kind.ADJUST_APPLE_PUSH);
        assertEquals(TrafficAction.Result.UNSUPPORTED, push.traffic.status(false).lastAction().result());
        assertEquals(1, push.intervals);
        assertEquals(0, push.rollbacks);

        var display = new TrafficRig(new TrafficControlPreferences(false, true, 5, false, false));
        display.acceptDisplay = false;
        display.startApple();
        display.displays.onRemoteDisplaysChanged(List.of(new RemoteDisplay(1, 0, 0, 64, 64, true),
                new RemoteDisplay(2, 64, 0, 64, 64, false)), true);
        display.displays.onServerGeometry(128, 64, null);
        display.awaitAction(TrafficAction.Kind.SWITCH_DISPLAY_SCOPE);
        assertEquals(TrafficAction.Result.UNSUPPORTED, display.traffic.status(false).lastAction().result());
        assertEquals(1, display.displayRequests);

        var pacingOnly = new TrafficRig(new TrafficControlPreferences(false, false, 5, true, false));
        pacingOnly.allowInterval = false;
        pacingOnly.startApple();
        pacingOnly.awaitAction(TrafficAction.Kind.ADJUST_APPLE_PUSH);
        assertEquals(0, pacingOnly.intervals);
        assertEquals(1, pacingOnly.paced);
    }

    @Test public void terminalEncodingStatusRequiresTheOwnedEpochAndFrameGeneration() {
        for (int eventCase = 0; eventCase < 4; eventCase++) {
            var rig = new TrafficRig(new TrafficControlPreferences(true, false, 5, false, true));
            rig.startApple();
            rig.encoding = new EncodingCapabilities(EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, true, "RGB565",
                    Set.of(0, 1, 6, 16), List.of(6, 1, 0), Set.of(), Set.of(6), Set.of(), 0, null)
                    .withVerificationLevel(EncodingId.ZRLE, VerificationLevel.DEVICE_VERIFIED);
            rig.acceptEncoding = eventCase != 3;
            rig.awaitAction(TrafficAction.Kind.SWITCH_ENCODING);
            long token = rig.encodingToken;
            assertTrue(token > 0L);
            if (!rig.acceptEncoding) {
                assertEquals(TrafficAction.Result.UNSUPPORTED, rig.traffic.status(false).lastAction().result());
                continue;
            }
            rig.traffic.onEncodingSwitchEvent(null, 1, 1, 1, rig.now);
            var valid = new EncodingSwitchEvent(token, 1, EncodingSwitchEvent.Phase.EFFECTIVE,
                    EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED, true, false,
                    EncodingSwitchEvent.Reason.VERIFIED_EFFECTIVE);
            rig.traffic.onEncodingSwitchEvent(valid, 1, 2, 1, rig.now);
            rig.traffic.onEncodingSwitchEvent(new EncodingSwitchEvent(token + 1, 1, EncodingSwitchEvent.Phase.FAILED,
                    EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED, false, false,
                    EncodingSwitchEvent.Reason.SEND_REJECTED), 1, 1, 1, rig.now);
            assertEquals(TrafficAction.Result.VERIFYING, rig.traffic.status(false).lastAction().result());
            if (eventCase == 2) {
                rig.traffic.onFrameGenerationChanged(rig.now, true, true, rig.session);
                assertEquals(1, rig.cancelledEncoding);
                valid = new EncodingSwitchEvent(token, 1, EncodingSwitchEvent.Phase.ROLLBACK_FAILED,
                        EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED, false, false,
                        EncodingSwitchEvent.Reason.ROLLBACK_SEND_FAILED);
            }
            rig.traffic.onEncodingSwitchEvent(valid, 1, 1, eventCase == 1 ? 2 : 1, rig.now);
            assertEquals(eventCase == 0 ? TrafficAction.Result.EFFECTIVE
                            : eventCase == 1 ? TrafficAction.Result.UNCONFIRMED : TrafficAction.Result.FAILED,
                    rig.traffic.status(false).lastAction().result());
        }
    }

    @Test public void beforeTransportAttachAndRepeatedPolicyResetHaveNoActiveWorkToCancel() {
        var rig = new TrafficRig(TrafficControlPreferences.defaults());
        rig.traffic.beginSyncAwareControlTransient(rig.now);
        rig.traffic.onTransientFrameSynced(rig.now);
        rig.traffic.updatePreferences(null, rig.prefs, false, false, rig.now, rig.session);
        rig.traffic.preempt(SessionTrafficOrchestrator.PreemptionCause.MANUAL_REFRESH,
                "no transport", rig.now, false, false, rig.session);
        rig.traffic.onEncodingSwitchEvent(new EncodingSwitchEvent(99, 1, EncodingSwitchEvent.Phase.FAILED,
                EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED, false, false,
                EncodingSwitchEvent.Reason.SEND_REJECTED), 1, 1, 1, rig.now);
        rig.traffic.onDisplayScopeConfirmed(rig.displays.status(), 1, 1, 1, 1, rig.now);
        rig.window();
        assertEquals(TrafficAction.Kind.NONE, rig.traffic.status(true).lastAction().kind());
        rig.traffic.reset(QualitySettings.DEFAULT, 10, null, false, 64, 64, 0, true);
        rig.traffic.onFrameGenerationChanged(rig.now, false, false, rig.session);
        assertEquals(TrafficAction.Kind.NONE, rig.traffic.status(false).lastAction().kind());
    }

    @Test public void terminalPushEventsEndOwnershipWithTheObservedResult() {
        var cases = java.util.Map.of(
                VerificationPhase.CANCELLED, TrafficAction.Result.CANCELLED,
                VerificationPhase.INCONCLUSIVE, TrafficAction.Result.ROLLED_BACK,
                VerificationPhase.SEND_OUTCOME_UNKNOWN, TrafficAction.Result.FAILED);
        for (var expected : cases.entrySet()) {
            var rig = new TrafficRig(new TrafficControlPreferences(false, false, 5, true, false));
            rig.startApple();
            rig.awaitAction(TrafficAction.Kind.ADJUST_APPLE_PUSH);
            rig.traffic.onApplePushStatusChanged(null, rig.now);
            rig.traffic.onApplePushStatusChanged(rig.makeStatus(expected.getKey(), 4), rig.now);
            assertEquals(expected.getValue(), rig.traffic.status(false).lastAction().result());
            assertFalse(rig.traffic.applePushStatus().isTransitionInFlight());
        }
    }

    @Test public void manualDisplayChangeCanRetireAutomaticOwnerAfterRecoveryPreemption() {
        var rig = new TrafficRig(new TrafficControlPreferences(false, true, 5, false, false));
        rig.startApple();
        rig.displays.onRemoteDisplaysChanged(List.of(new RemoteDisplay(1, 0, 0, 64, 64, true),
                new RemoteDisplay(2, 64, 0, 64, 64, false)), true);
        rig.displays.onServerGeometry(128, 64, null);
        rig.awaitAction(TrafficAction.Kind.SWITCH_DISPLAY_SCOPE);
        rig.traffic.preempt(SessionTrafficOrchestrator.PreemptionCause.FRAME_RECOVERY,
                "refresh", rig.now, true, true, rig.session);
        assertEquals(TrafficAction.Result.VERIFYING, rig.traffic.status(true).lastAction().result());
        rig.traffic.preempt(SessionTrafficOrchestrator.PreemptionCause.USER_DISPLAY_SWITCH,
                "manual scope", rig.now, true, true, rig.session);
        assertEquals(TrafficAction.Result.CANCELLED, rig.traffic.status(false).lastAction().result());
        rig.traffic.onDisplayScopeConfirmed(rig.displays.status(), 1, 1, 1, 1, rig.now);
        assertEquals(TrafficAction.Result.CANCELLED, rig.traffic.status(false).lastAction().result());
    }

    @Test public void standardSoftBudgetAppliesClientRateWithoutAnyAppleCommand() {
        var rig = new TrafficRig(new TrafficControlPreferences(false, false, 5, false, false));
        rig.target = 30;
        rig.start(false);
        rig.awaitAction(TrafficAction.Kind.ADJUST_FPS);
        assertEquals(20, rig.target);
        assertEquals(TrafficAction.Result.EFFECTIVE, rig.traffic.status(false).lastAction().result());
        assertEquals(0, rig.intervals + rig.paced + rig.rollbacks);
    }

    @Test public void runtimeSwitchPermissionAloneDoesNotAuthorizeAutomaticEncoding() {
        var rig = new TrafficRig(new TrafficControlPreferences(true, false, 5, false, true));
        rig.allowAutomaticEncoding = false;
        rig.startApple();
        rig.traffic.updatePreferences(rig.prefs, rig.prefs, false, true, rig.now, rig.session);
        rig.traffic.onEncodingSwitchEvent(new EncodingSwitchEvent(13, 1, EncodingSwitchEvent.Phase.EFFECTIVE,
                EncodingMode.COMPATIBLE, EncodingMode.ZRLE_PREFERRED, true, false,
                EncodingSwitchEvent.Reason.VERIFIED_EFFECTIVE), 1, 1, 1, rig.now);
        assertFalse(rig.traffic.status(false).autoEncodingEnabled());
        assertTrue(rig.traffic.status(false).experimentalEncodingSwitchEnabled());
        assertEquals(TrafficAction.Kind.NONE, rig.traffic.status(false).lastAction().kind());
    }

    @Test public void measuredRateControlUsesTrafficFencesAndRetainsTheRequestBudgetCap() {
        var rig = new TrafficRig(TrafficControlPreferences.defaults());
        rig.traffic.useMeasuredRates();
        assertEquals(0, rig.traffic.requestBudgetCap());
        assertFalse(rig.traffic.canAdjustRates(rig.now));
        rig.start(false);
        assertEquals(0, rig.traffic.requestBudgetCap());
        assertTrue(rig.traffic.canAdjustRates(rig.now));
        rig.traffic.beginSyncAwareControlTransient(rig.now);
        assertFalse(rig.traffic.canAdjustRates(rig.now));
        assertTrue(rig.traffic.canAdjustRates(rig.now + 60 * SEC));
    }

    @Test public void rejectedRequestBudgetDoesNotStarveLocalPresentation() {
        var rig = new TrafficRig(TrafficControlPreferences.defaults().withSoftBudgetMbPerMin(5));
        rig.target = 30;
        rig.measured = true;
        rig.traffic.useMeasuredRates();
        rig.start(false);
        rig.pipeline.recordOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false, rig.now);
        for (int i = 0; i < 12 && rig.presentation == 30; i++) rig.budgetPressureWindow();
        assertTrue(rig.refusedRequests > 0);
        assertEquals(20, rig.presentation);
        assertEquals(30, rig.target);
        assertEquals(0, rig.traffic.requestBudgetCap());
    }

    private static final class TrafficRig implements SessionTrafficOrchestrator.Host {
        long now = SEC;
        int target = 5, intervals, paced, rollbacks, displayRequests;
        boolean outputSwitching, allowExperiments = true, allowInterval = true, allowAutomaticEncoding = true;
        boolean acceptPush = true, acceptDisplay = true, acceptEncoding = true;
        boolean measured;
        int presentation = 30, refusedRequests;
        long drawSequence;
        EncodingCapabilities encoding;
        long encodingToken;
        int cancelledEncoding;
        ApplePushStatus push = ApplePushStatus.defaultPush(64, 64);
        final TrafficControlPreferences prefs;
        final FramePipelineProgress pipeline = new FramePipelineProgress(1, () -> now);
        final SessionMetrics metrics = new SessionMetrics(() -> now);
        final TrafficEstimator estimator = new TrafficEstimator();
        final DisplayScopeController displays = new DisplayScopeController();
        final RemoteSession session = new RemoteSession((p, u, pw, m, ev) -> new StubConn() {
            @Override public boolean allowsTrafficExperiment(TrafficExperiment experiment) {
                return allowExperiments && (experiment != TrafficExperiment.APPLE_INTERVAL || allowInterval)
                        && (experiment != TrafficExperiment.AUTOMATIC_ENCODING || allowAutomaticEncoding);
            }
            @Override public boolean requestApplePushThrottle(int interval, boolean authorized, long bps, double fps) {
                intervals++;
                push = makeStatus(VerificationPhase.WAITING_SEND, 1);
                return authorized && acceptPush;
            }
            @Override public boolean requestAppleRequestPaced(boolean authorized, long bps, double fps) {
                paced++;
                push = makeStatus(VerificationPhase.SENDING, 9);
                return authorized;
            }
            @Override public boolean requestAutomaticEncodingSwitch(EncodingMode target, long token) {
                encodingToken = token;
                return acceptEncoding;
            }
            @Override public void cancelRuntimeEncodingSwitch(long token, String reason) { cancelledEncoding++; }
            @Override public boolean rollbackApplePush(String reason) {
                rollbacks++;
                return true;
            }
            @Override public ApplePushStatus applePushStatus() { return push; }
            @Override public ApplePushStatus evaluateApplePushVerification(long bps, double fps, int frames) {
                return push;
            }
        });
        final SessionTrafficOrchestrator traffic = new SessionTrafficOrchestrator(this, session::allowsTrafficExperiment);

        TrafficRig(TrafficControlPreferences prefs) { this.prefs = prefs; }

        void startApple() { start(true); }

        void start(boolean apple) {
            var profile = new ConnectionProfile("test", "Peer", "127.0.0.1", 5900, "", AuthMode.AUTO,
                    ConnectionMode.DIRECT, 0, 0);
            session.start(profile, "", "", AuthMode.AUTO, target, true, null);
            session.connected();
            pipeline.setServerPush(apple);
            pipeline.recordGenerationChanged(1, now);
            estimator.resetForNewLogicalSession(1);
            var quality = apple ? new QualitySettings(QualityMode.WEAK_NETWORK, 5, 0, QualitySettings.Color.RGB565, true)
                    : QualitySettings.DEFAULT;
            traffic.reset(quality, target, prefs, apple, 64, 64, metrics.completedWindows(), false);
        }

        void window() {
            metrics.read(2_000_000);
            for (int i = 0; i < 3; i++) {
                metrics.received(TimeUnit.MILLISECONDS.toNanos(2), TimeUnit.MILLISECONDS.toNanos(1800), 50);
                if (encoding != null) {
                    metrics.decodedRectangle(EncodingId.ZLIB, 4096, 4000, 8192, 0, 2_000_000);
                    metrics.decodedRectangle(EncodingId.ZRLE, 4096, 2100, 8192, 0, 3_000_000);
                }
            }
            completeWindow();
        }

        void budgetPressureWindow() {
            metrics.read(2_000_000);
            for (int i = 0; i < 60; i++) {
                metrics.requested(false);
                metrics.received(2_000_000, 2_000_000, 50);
                metrics.decodedRectangle(EncodingId.RAW, 4096, 8192, 8192, 1_000_000, 2_000_000);
                metrics.drawn(1, ++drawSequence);
                metrics.timings().recordLock(24_000_000, 2_000_000, false);
            }
            completeWindow();
        }

        private void completeWindow() {
            now += 2 * SEC;
            traffic.evaluateWindow(now, 1, 1, 1, 1, true, false, outputSwitching,
                    FrameSyncState.SYNCED, null, metrics, pipeline,
                    pipeline.snapshot(now).serverPush() ? new TransportProgress(10, 50, 50, 1500, -1, -1) : null,
                    estimator, displays, encoding, EncodingMode.COMPATIBLE, target, prefs, session);
        }

        void awaitAction(TrafficAction.Kind kind) {
            for (int i = 0; i < 10 && traffic.status(false).lastAction().kind() != kind; i++) window();
            assertEquals(kind, traffic.status(false).lastAction().kind());
        }

        ApplePushStatus makeStatus(VerificationPhase phase, long revision) {
            push = new ApplePushStatus(PushMode.DEFAULT_PUSH, false, 0, 0, 0, 64, 64, Set.of(),
                    phase.applePushInFlight(), false, "", phase, null, revision);
            return push;
        }

        @Override public void applyTargetFps(int fps, Reason reason) { target = fps; }
        @Override public SessionFrameRates.Limits measuredLimits(int requestBudget) {
            return measured ? new SessionFrameRates.Limits(presentation, target, requestBudget) : null;
        }
        @Override public boolean applyMeasuredRate(boolean local, io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment change) {
            if (local && presentation != change.fps()) {
                presentation = change.fps();
                return true;
            }
            if (!local && target != change.fps()) refusedRequests++;
            return false;
        }
        @Override public boolean selectAutoAppleDisplay(Long id) {
            displayRequests++;
            if (acceptDisplay) displays.onSwitchRequested(id, true, now);
            return acceptDisplay;
        }
        @Override public void log(LogLevel level, String category, String message) { }
        @Override public void notifyTransport() { }
    }

    private static class StubConn implements RemoteConnection {
        @Override public boolean allowsTrafficExperiment(io.github.externalvnc.common.TrafficExperiment experiment) {
            return true;
        }

        @Override public void runBlocking() { }
        @Override public void setFastColor(boolean enabled) { }
        @Override public void setTargetFps(int fps) { }
        @Override public int getFramebufferWidth() { return 64; }
        @Override public int getFramebufferHeight() { return 64; }
        @Override public int getInteractionWidth() { return 64; }
        @Override public int getInteractionHeight() { return 64; }
        @Override public List<RemoteDisplay> getRemoteDisplays() { return Collections.emptyList(); }
        @Override public boolean supportsDisplaySwitch() { return false; }
        @Override public boolean supportsRemoteResize() { return false; }
        @Override public boolean selectAppleDisplay(Long id) { return false; }
        @Override public boolean requestDesktopResize(int width, int height) { return false; }
        @Override public boolean requestFullRefresh() { return true; }
        @Override public void setPointerViewport(int x, int y, int width, int height) { }
        @Override public InputResult sendAbsoluteMove(int x, int y) { return InputResult.ACCEPTED; }
        @Override public InputResult sendRelativeMove(float dx, float dy) { return InputResult.ACCEPTED; }
        @Override public InputResult setButtons(int mask) { return InputResult.ACCEPTED; }
        @Override public InputResult click(int button) { return InputResult.ACCEPTED; }
        @Override public InputResult scrollSteps(boolean up, int count) { return InputResult.ACCEPTED; }
        @Override public InputResult sendKey(int keysym, boolean pressed) { return InputResult.ACCEPTED; }
        @Override public void releaseInput() { }
        @Override public void closeAfterInput() { }
        @Override public void close() { }
    }
}
