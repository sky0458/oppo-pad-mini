package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.AdaptiveTrafficController;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.TrafficEstimator;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.repo.ViewerSettingsStore;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Real call-chain regression tests for FR-01 / BUG-01 (soft traffic budget, 2-window confirmation,
 * anti-oscillation softBudgetFpsCap, fixed FPS guard, control-transient exclusion) and FR-08
 * TrafficEstimator bounded epoch dedup (RT-01, RT-02, RT-03, RT-27, RT-28, Scenario 4).
 */
public class SoftBudgetRegressionTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    private static SessionMetrics.Sample smoothSample(int rxPer2s) {
        return new SessionMetrics.Sample(2 * SEC, 40_000L, 1_000L, rxPer2s, rxPer2s, rxPer2s,
                rxPer2s, 0, 0, 15, 0, 0, 0, 0, 0, 0, 5, 5, 5, 2, 2, 2, 0, 0, 5, 5, 5, 5, 2);
    }

    private static TrafficEstimate activeTraffic(double mbPerMin) {
        long windowRx = (long) (mbPerMin * 1_000_000.0 / 6.0);
        return new TrafficEstimate(TrafficEstimate.State.ACTIVE, 10_000L, windowRx, 0L,
                mbPerMin * 8.0 / 60.0, 0.0, mbPerMin, mbPerMin * 60.0, 10_000_000L, 0L);
    }

    @Test public void rt01_realSessionServiceUpdateQualityActivatesSoftBudgetAndStepsDownFps() throws InterruptedException {
        AtomicLong clock = new AtomicLong(10 * SEC);
        Queue<Runnable> ui = new ArrayDeque<>();
        List<Runnable> scheduled = new ArrayList<>();
        AtomicReference<DesktopEvents> eventsRef = new AtomicReference<>();
        AtomicInteger lastFps = new AtomicInteger(30);
        List<Integer> fpsHistory = new ArrayList<>();
        CountDownLatch legacyCapture = new CountDownLatch(1);

        RemoteConnection stub = new StubConn() {
            @Override public void setTargetFps(int fps) {
                lastFps.set(fps);
                fpsHistory.add(fps);
            }
            @Override public FrameCapture captureFrame(long generation, boolean baseline) {
                legacyCapture.countDown();
                return null;
            }
        };
        ConnectionProfile profile = new ConnectionProfile("p1", "Mac", "127.0.0.1", 5900, "",
                AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
        QualitySettings q = new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true);
        TrafficControlPreferences tc = TrafficControlPreferences.defaults().withSoftBudgetMbPerMin(5.0);
        ViewerSettings vs = new ViewerSettings(true, true, q, EncodingMode.COMPATIBLE, tc, 1f, 2f, 2.5f, 4f, .5f);

        SessionService svc = new SessionService(
                new RemoteSession((p, u, pw, m, ev) -> { eventsRef.set(ev); return stub; }),
                singleProfile(profile), emptyPasswords(), fixedPrefs(vs),
                task -> {}, ui::add, (l, c, msg) -> {}, err -> {},
                clock::get, () -> 0.5, (delay, task) -> { scheduled.add(task); return () -> scheduled.remove(task); });

        svc.attach(noopObserver(svc));
        svc.setOutputState(io.github.externalvnc.common.FramePipelineProgress.OutputType.PAD, 1L, true, false);
        svc.start("p1", null);
        DesktopEvents ev = eventsRef.get();
        ev.onNegotiated(AuthMode.AUTO, true, false);
        ev.onConnected("Mac", 16, 16);
        ev.onFrameGeneration(1L);
        ev.onValidatedFrame(1L, 1L, 16, 16, null, new int[256]);
        drainUi(ui);
        assertEquals(FrameSyncState.SYNCED, svc.frameSync());
        assertFalse("Callback delivery scheduled a deferred capture",
                legacyCapture.await(200, TimeUnit.MILLISECONDS));

        long expectedBytes = 0;
        // Under 5s the estimate is still collecting.
        for (int s = 0; s < 4; s++) {
            expectedBytes += budgetSample(ev, lastFps.get());
            clock.addAndGet(SEC);
            runScheduled(scheduled, ui);
        }
        assertEquals("Must not trigger soft budget before 5s valid window", 30, lastFps.get());

        // The budget controller also needs three comparable active request windows.
        for (int s = 0; s < 10; s++) {
            expectedBytes += budgetSample(ev, lastFps.get());
            clock.addAndGet(SEC);
            runScheduled(scheduled, ui);
        }
        assertTrue("RT-01: Real SessionService.updateQuality() must lower FPS below 30 under 30 MB/min vs 5 MB/min budget; history="
                + fpsHistory + " tc=" + svc.transportStatus().trafficControl()
                + " recovery=" + svc.recoveryStatus()
                + " traffic=" + svc.transportStatus().traffic(),
                lastFps.get() < 30);

        // Verify NO immediate snap-back oscillation over the next 20s while smooth & still above budget!
        int fpsAfterStep = lastFps.get();
        for (int s = 0; s < 20; s++) {
            expectedBytes += budgetSample(ev, lastFps.get());
            clock.addAndGet(SEC);
            runScheduled(scheduled, ui);
            assertTrue("RT-02: FPS must never oscillate back upward while soft budget cap is active; got "
                    + lastFps.get() + " > " + fpsAfterStep, lastFps.get() <= fpsAfterStep);
        }
        assertEquals(expectedBytes, svc.transportStatus().traffic().sessionRxBytes());
    }

    private static long budgetSample(DesktopEvents events, int responses) {
        var metrics = events.metrics();
        metrics.inputStarted(2_000_000L);
        metrics.inputStarted(2_000_000L);
        for (int i = 0; i < responses; i++) {
            metrics.requested(false);
            metrics.read(17_000);
            metrics.received(3_000_000L, 3_000_000L, 10);
            metrics.applied(2_000_000L);
            metrics.decodedRectangle(0, 256, 17_000, 512, 1_000_000L, 2_000_000L);
            metrics.timings().recordStage(SessionMetrics.Stage.DECODE_TO_DRAW, 4_000_000L);
        }
        return responses * 17_000L;
    }

    @Test public void rt02_softBudgetFpsCapBlocksRecoveryProbeUntilSustainedUnderBudgetOrUserChange() {
        QualitySettings q = new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true);
        TrafficControlPreferences prefs = TrafficControlPreferences.defaults().withSoftBudgetMbPerMin(10.0);
        AdaptiveTrafficController ctrl = new AdaptiveTrafficController(q, 30, prefs);

        // 2 consecutive windows above 10 MB/min -> lowers 30 -> 20 and sets softBudgetFpsCap = 20
        var w1 = ctrl.evaluate(smoothSample(60), null, null, null, activeTraffic(24.0),
                ApplePushStatus.standardRfb(), false, false, DisplayScopeStatus.initial(),
                null, null, EncodingMode.COMPATIBLE, 30, false, 10 * SEC);
        assertEquals("Single over-budget window must not trigger yet", TrafficAction.Kind.NONE, w1.additionalAction().kind());

        var w2 = ctrl.evaluate(smoothSample(60), null, null, null, activeTraffic(24.0),
                ApplePushStatus.standardRfb(), false, false, DisplayScopeStatus.initial(),
                null, null, EncodingMode.COMPATIBLE, 30, false, 12 * SEC);
        assertEquals(TrafficAction.Kind.ADJUST_FPS, w2.additionalAction().kind());
        assertEquals(20, w2.additionalAction().toFps());
        assertEquals(0, ctrl.softBudgetFpsCap());
        ctrl.budgetApplied(w2.additionalAction().token(), 20, 12 * SEC);
        ctrl.recordActionOutcome(w2.additionalAction().token(), TrafficAction.Result.EFFECTIVE, "observed", 14 * SEC);
        assertEquals(20, ctrl.softBudgetFpsCap());

        // Now feed 15 completely smooth windows at 9.2 MB/min (under 10 MB/min, but ABOVE 85% hysteresis = 8.5)
        // AdaptiveQualityController MUST NOT probe back to 30!
        long t = 14 * SEC;
        for (int i = 0; i < 15; i++) {
            var eval = ctrl.evaluate(smoothSample(40), null, null, null, activeTraffic(9.2),
                    ApplePushStatus.standardRfb(), false, false, DisplayScopeStatus.initial(),
                    null, null, EncodingMode.COMPATIBLE, 20, false, t);
            assertEquals("RT-02: Must hold 20 FPS without oscillation while above 85% hysteresis",
                    20, eval.fpsDecision().fps());
            t += 2 * SEC;
        }
        assertEquals(20, ctrl.softBudgetFpsCap());

        // Now drop traffic to 4.0 MB/min (<= 85% of 10 MB/min) for >= 40s (>= 5 windows) -> cap lifts smoothly
        for (int i = 0; i < 22; i++) {
            ctrl.evaluate(smoothSample(40), null, null, null, activeTraffic(4.0),
                    ApplePushStatus.standardRfb(), false, false, DisplayScopeStatus.initial(),
                    null, null, EncodingMode.COMPATIBLE, 20, false, t);
            t += 2 * SEC;
        }
        assertTrue("Cap should lift or clear after >=40s sustained stability below 85% budget; cap="
                + ctrl.softBudgetFpsCap(), ctrl.softBudgetFpsCap() == 0 || ctrl.softBudgetFpsCap() > 20);

        // Disabling soft budget clears any active cap immediately
        ctrl.updatePreferences(prefs.withSoftBudgetMbPerMin(0.0));
        assertEquals(0, ctrl.softBudgetFpsCap());
    }

    @Test public void rt03_fixedFpsIsNeverOverriddenBySoftBudget() {
        QualitySettings fixed = new QualitySettings(QualityMode.AUTO, 30, 0, QualitySettings.Color.RGB565, true);
        TrafficControlPreferences prefs = TrafficControlPreferences.defaults().withSoftBudgetMbPerMin(5.0);
        AdaptiveTrafficController ctrl = new AdaptiveTrafficController(fixed, 30, prefs);

        ctrl.evaluate(smoothSample(60), null, null, null, activeTraffic(30.0),
                ApplePushStatus.standardRfb(), false, false, DisplayScopeStatus.initial(),
                null, null, EncodingMode.COMPATIBLE, 30, false, 10 * SEC);
        var w2 = ctrl.evaluate(smoothSample(60), null, null, null, activeTraffic(30.0),
                ApplePushStatus.standardRfb(), false, false, DisplayScopeStatus.initial(),
                null, null, EncodingMode.COMPATIBLE, 30, false, 12 * SEC);
        assertEquals("Fixed FPS must stay at 30", 30, w2.fpsDecision().fps());
        assertEquals("With no other levers enabled, must honestly report SOFT_BUDGET_UNREACHABLE",
                TrafficAction.Kind.SOFT_BUDGET_UNREACHABLE, w2.additionalAction().kind());
        assertEquals(0, ctrl.softBudgetFpsCap());
    }

    @Test public void rt27AndRt28_trafficEstimatorBoundedEpochRingAndLogicalSessionIsolation() {
        TrafficEstimator est = new TrafficEstimator();
        est.resetForNewLogicalSession(100L);

        // Simulate 200 reconnects in one logical session
        for (long epoch = 1; epoch <= 200; epoch++) {
            est.commitTransportTotals(100L, epoch, 10_000L, 1_000L);
        }
        assertEquals(2_000_000L, est.committedRxBytes());
        assertEquals(200_000L, est.committedTxBytes());
        assertTrue("RT-27: committed epoch tracking set must stay bounded <= " + TrafficEstimator.MAX_TRACKED_EPOCHS,
                est.trackedEpochCount() <= TrafficEstimator.MAX_TRACKED_EPOCHS);

        // Duplicate late callback for an already-evicted old epoch (epoch 5) MUST still be ignored!
        est.commitTransportTotals(100L, 5L, 999_999L, 999_999L);
        // Duplicate callback for a recent epoch (epoch 200) MUST still be ignored!
        est.commitTransportTotals(100L, 200L, 999_999L, 999_999L);
        assertEquals(2_000_000L, est.committedRxBytes());
        assertEquals(200_000L, est.committedTxBytes());

        // Start a brand new logical session 101 -> stale callbacks from logical session 100 MUST be rejected!
        est.resetForNewLogicalSession(101L);
        est.commitTransportTotals(100L, 201L, 5_000_000L, 500_000L);
        assertEquals("RT-28: Stale logical session commit must never leak into new logical session",
                0L, est.committedRxBytes());
        assertEquals(0L, est.committedTxBytes());
    }

    private static void runScheduled(List<Runnable> scheduled, Queue<Runnable> ui) {
        List<Runnable> copy = new ArrayList<>(scheduled);
        scheduled.clear();
        for (Runnable r : copy) r.run();
        drainUi(ui);
    }

    private static void drainUi(Queue<Runnable> ui) {
        while (!ui.isEmpty()) ui.poll().run();
    }

    private static SessionService.Observer noopObserver(SessionService svc) {
        return new SessionService.Observer() {
            @Override public void onState(SessionService.State state) { }
            @Override public void onFrame(SessionService.Frame frame) {
                svc.frameApplied(frame, 1_000_000L);
                svc.frameDrawn(frame.epoch, frame.generation, frame.sequence);
            }
            @Override public void onCursor(int x, int y) { }
            @Override public void onDisplaysChanged() { }
        };
    }

    private static SavedProfiles singleProfile(ConnectionProfile p) {
        return new SavedProfiles(new ProfileStore() {
            @Override public List<ConnectionProfile> list() { return List.of(p); }
            @Override public ConnectionProfile find(String id) { return p; }
            @Override public String defaultId() { return p.id; }
            @Override public void upsert(ConnectionProfile v) { }
            @Override public void makeDefault(String id) { }
            @Override public void remove(String id) { }
        });
    }

    private static SavedPasswords emptyPasswords() {
        return new SavedPasswords(new PasswordStore() {
            @Override public boolean hasSavedPassword(String id) { return false; }
            @Override public String load(String id) { return null; }
            @Override public void save(String id, String pw) { }
            @Override public void remove(String id) { }
        });
    }

    private static ViewerPreferences fixedPrefs(ViewerSettings vs) {
        AtomicReference<ViewerSettings> ref = new AtomicReference<>(vs);
        return new ViewerPreferences(new ViewerSettingsStore() {
            @Override public ViewerSettings read(ViewerSettings defaults) { return ref.get(); }
            @Override public void save(ViewerSettings settings) { ref.set(settings); }
        });
    }

    private static class StubConn implements RemoteConnection {
        @Override public void runBlocking() { }
        @Override public void setFastColor(boolean enabled) { }
        @Override public void setTargetFps(int fps) { }
        @Override public int getFramebufferWidth() { return 16; }
        @Override public int getFramebufferHeight() { return 16; }
        @Override public int getInteractionWidth() { return 16; }
        @Override public int getInteractionHeight() { return 16; }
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
