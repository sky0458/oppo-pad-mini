package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameHealthState;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.RectangleProgress;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.FrameRecoveryBudget;
import io.github.externalvnc.domain.FrameRecoveryPolicy;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.repo.ViewerSettingsStore;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Targeted regression tests for v0.15.0 FR-00 (FIX-01 through FIX-08) and FR-03 rectangle progress.
 */
public class RecoveryWrapUpFixesTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    private static final class RecordingActions implements FrameRecoveryActions {
        final List<String> events = new ArrayList<>();
        final List<String> logs = new ArrayList<>();
        final AtomicInteger redraws = new AtomicInteger();
        final AtomicInteger snapshots = new AtomicInteger();
        final AtomicInteger refreshes = new AtomicInteger();
        final AtomicInteger reconnects = new AtomicInteger();

        @Override public void triggerLocalRedraw(long epoch, long generation, boolean rebindOutput) {
            redraws.incrementAndGet();
            events.add("L1:" + epoch + ":" + generation + ":" + rebindOutput);
        }
        @Override public boolean triggerLocalSnapshot(long epoch, long generation,
                                                      FrameSnapshotCoordinator.Callback callback) {
            snapshots.incrementAndGet();
            events.add("L2:" + epoch + ":" + generation);
            return true;
        }
        @Override public boolean triggerRemoteRefresh(long epoch, long generation, RefreshReason reason) {
            refreshes.incrementAndGet();
            events.add("L3:" + epoch + ":" + generation + ":" + reason);
            return true;
        }
        @Override public void cancelRemoteRefresh() { events.add("CANCEL_L3"); }
        @Override public boolean triggerTransportReconnect(long epoch, String reason) {
            reconnects.incrementAndGet();
            events.add("L4:" + epoch + ":" + reason);
            return true;
        }
        @Override public void setDeltaSuppression(boolean suppress, boolean exhausted) { }
        @Override public void onStatusChanged(FrameRecoveryStatus status) { }
        @Override public void log(LogLevel level, String category, String message) {
            logs.add(level + ":" + category + ":" + message);
        }
    }

    @Test public void fix01_l3VerifyingHasIndependentTimeoutWhenUiApplyNeverCompletes() {
        AtomicLong now = new AtomicLong(10 * SEC);
        RecordingActions actions = new RecordingActions();
        FrameRecoveryController ctrl = new FrameRecoveryController(
                new FrameHealthMonitor(), new FrameRecoveryPolicy(), new FrameRecoveryBudget(),
                now::get, actions);
        ctrl.resetForNewLogicalSession(now.get());
        ctrl.onTransportStarted(1L, now.get());

        FramePipelineProgress p = new FramePipelineProgress(1L, now::get);
        p.setServerPush(true);
        p.recordGenerationChanged(1L, now.get());
        p.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, now.get());
        p.recordValidPixelDecoded(now.get(), true, false);
        p.recordValidatedFramePublished(1L, 1L, true, now.get());
        p.recordFrameEnqueued(1L, 1L, 0, 0, now.get());
        p.recordFrameApplied(1L, 1L, now.get());
        p.recordFrameDrawn(1L, 1L, now.get());

        // Trigger L3 via meaningful input (strictly after last pixel change) + 6s silence.
        now.addAndGet(1 * SEC);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.KEY, now.get());
        now.addAndGet(6 * SEC);
        ctrl.evaluate(now.get(), p.snapshot(now.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, ctrl.status().activeLevel());
        assertEquals(1, actions.refreshes.get());
        ctrl.onRefreshFlushed(1L, RefreshReason.HEALTH_PROBE, now.get(), true);

        // New pixel arrives at reader (advancing lastActualPixelChangeNs) -> transitions to VERIFYING,
        // but UI never calls onFrameApplied!
        now.addAndGet(2 * SEC);
        p.recordValidPixelDecoded(now.get(), true, false);
        ctrl.evaluate(now.get(), p.snapshot(now.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryStatus.Phase.VERIFYING, ctrl.status().phase());

        // Advance past L3_VERIFYING_TIMEOUT_MS (6s) -> MUST time out and escalate instead of hanging forever!
        now.addAndGet(7 * SEC);
        ctrl.evaluate(now.get(), p.snapshot(now.get()), true, true, false, true, true);
        assertTrue("Expected L3_VERIFY_TIMED_OUT in logs: " + actions.logs,
                actions.logs.stream().anyMatch(l -> l.contains("L3_VERIFY_TIMED_OUT")));
        assertEquals(2, actions.refreshes.get());
    }

    @Test public void fix04_outputGenerationChangeCancelsOldL1AndFencesStaleDrawCallbacks() {
        AtomicLong now = new AtomicLong(10 * SEC);
        RecordingActions actions = new RecordingActions();
        FrameRecoveryController ctrl = new FrameRecoveryController(
                new FrameHealthMonitor(), new FrameRecoveryPolicy(), new FrameRecoveryBudget(),
                now::get, actions);
        ctrl.resetForNewLogicalSession(now.get());
        ctrl.onTransportStarted(1L, now.get());

        FramePipelineProgress p = new FramePipelineProgress(1L, now::get);
        p.recordGenerationChanged(1L, now.get());
        p.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, now.get());
        p.recordValidPixelDecoded(now.get(), true, false);
        p.recordValidatedFramePublished(1L, 1L, true, now.get());
        p.recordFrameEnqueued(1L, 1L, 0, 0, now.get());
        p.recordFrameApplied(1L, 1L, now.get());
        p.recordFrameDrawn(1L, 1L, now.get());

        // Single undrawn frame on outputGeneration=1 -> DRAW_STALLED -> L1 starts on outGen=1
        p.recordValidatedFramePublished(1L, 2L, true, now.get());
        p.recordFrameEnqueued(1L, 2L, 0, 0, now.get());
        p.recordFrameApplied(1L, 2L, now.get());
        now.addAndGet(4 * SEC);
        ctrl.evaluate(now.get(), p.snapshot(now.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryLevel.L1_LOCAL_REDRAW, ctrl.status().activeLevel());

        // Stale draw callback from outputGeneration=99 (mismatched) MUST be ignored!
        ctrl.onFrameDrawn(1L, 1L, 99L, 2L, now.get());
        assertEquals(FrameRecoveryLevel.L1_LOCAL_REDRAW, ctrl.status().activeLevel());
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, ctrl.status().phase());

        // Switching Pad -> HDMI increments outputGeneration to 2 -> cancels stale L1 cleanly!
        ctrl.onOutputGenerationChanged(2L, now.get());
        assertEquals(FrameRecoveryStatus.Result.CANCELLED, ctrl.status().lastResult());
        assertEquals(FrameRecoveryLevel.NONE, ctrl.status().activeLevel());
    }

    @Test public void fix05And06_rectangleProgressDistinguishesLegitimateSlowReadFromMicroProgressStall() {
        AtomicLong now = new AtomicLong(10 * SEC);
        RecordingActions actions = new RecordingActions();
        FrameRecoveryController ctrl = new FrameRecoveryController(
                new FrameHealthMonitor(), new FrameRecoveryPolicy(), new FrameRecoveryBudget(),
                now::get, actions);
        ctrl.resetForNewLogicalSession(now.get());
        ctrl.onTransportStarted(1L, now.get());

        FramePipelineProgress p = new FramePipelineProgress(1L, now::get);
        p.setServerPush(true);
        p.recordGenerationChanged(1L, now.get());
        p.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, now.get());
        p.recordValidPixelDecoded(now.get(), true, false);
        p.recordValidatedFramePublished(1L, 1L, true, now.get());
        p.recordFrameEnqueued(1L, 1L, 0, 0, now.get());
        p.recordFrameApplied(1L, 1L, now.get());
        p.recordFrameDrawn(1L, 1L, now.get());

        // Start L3 (input strictly after last pixel change)
        now.addAndGet(1 * SEC);
        p.recordMeaningfulInputSent(FramePipelineProgress.InputKind.CLICK, now.get());
        now.addAndGet(6 * SEC);
        ctrl.evaluate(now.get(), p.snapshot(now.get()), true, true, false, true, true);
        ctrl.onRefreshFlushed(1L, RefreshReason.HEALTH_PROBE, now.get(), true);
        assertEquals(1, actions.refreshes.get());

        // Legitimate slow large rectangle: 2 MiB total, 128 KiB received after 2s -> ETA valid & extends L3
        p.recordMessageStarted(now.get());
        p.rectangleProgress().start(16, 2560, 1440, 2L * 1024 * 1024, now.get());
        now.addAndGet(2 * SEC);
        p.rectangleProgress().payloadConsumed(128L * 1024, now.get());
        RectangleProgress.Snapshot rectSnap = p.rectangleProgress().snapshot(now.get());
        assertTrue(rectSnap.active());
        assertEquals(2L * 1024 * 1024 - 128L * 1024, rectSnap.remainingBytes());
        assertTrue("Valid ETA expected, got " + rectSnap.estimatedRemainingMs(),
                rectSnap.estimatedRemainingMs() > 0L);

        // At +11s (> 10s L3 timeout) while still advancing at ~64 KiB/s -> L3 is extended (still 1 refresh)
        now.addAndGet(9 * SEC);
        p.rectangleProgress().payloadConsumed(700L * 1024, now.get());
        ctrl.evaluate(now.get(), p.snapshot(now.get()), true, true, false, true, true);
        assertEquals(1, actions.refreshes.get());

        // FIX-06: Now simulate pathological micro-progress / 16s without payload advance -> bounded stall!
        now.addAndGet(16 * SEC);
        ctrl.evaluate(now.get(), p.snapshot(now.get()), true, true, false, true, true);
        assertEquals("Bounded stall must break L3 extension and escalate to 2nd L3",
                2, actions.refreshes.get());

        // Also test micro-progress (< 512 B/s over 20s) is flagged bounded stalled directly
        RectangleProgress trickle = new RectangleProgress();
        trickle.start(0, 1920, 1080, 4_000_000L, 100 * SEC);
        trickle.payloadConsumed(64L, 118 * SEC); // 64 bytes in 18s -> ~3.5 B/s << 512 B/s!
        assertTrue(trickle.snapshot(120 * SEC).isBoundedStalled(15 * SEC, 60 * SEC, 512L));
    }

    @Test public void fix07_l2DoesNotConfirmOnStaleInFlightFrameAndL3RequiresFullFrameWhenDesynced() {
        AtomicLong now = new AtomicLong(10 * SEC);
        RecordingActions actions = new RecordingActions();
        FrameRecoveryController ctrl = new FrameRecoveryController(
                new FrameHealthMonitor(), new FrameRecoveryPolicy(), new FrameRecoveryBudget(),
                now::get, actions);
        ctrl.resetForNewLogicalSession(now.get());
        ctrl.onTransportStarted(1L, now.get());

        FramePipelineProgress p = new FramePipelineProgress(1L, now::get);
        p.recordGenerationChanged(1L, now.get());
        p.recordOutputState(FramePipelineProgress.OutputType.PAD, 1L, true, false, now.get());
        p.recordValidPixelDecoded(now.get(), true, false);
        p.recordValidatedFramePublished(1L, 5L, true, now.get());
        p.recordFrameEnqueued(1L, 5L, 0, 0, now.get());
        p.recordFrameApplied(1L, 5L, now.get());
        p.recordFrameDrawn(1L, 5L, now.get());

        // Frame 6 enqueued but NOT applied -> APPLY_STALLED -> L2 starts with l2BaselineSequence=5
        p.recordValidatedFramePublished(1L, 6L, true, now.get());
        p.recordFrameEnqueued(1L, 6L, 1, now.get(), now.get());
        now.addAndGet(4 * SEC);
        ctrl.evaluate(now.get(), p.snapshot(now.get()), true, true, false, true, true);
        assertEquals(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, ctrl.status().activeLevel());

        // Stale sequence <= 5 fullFrame callback MUST NOT confirm L2!
        ctrl.onFrameApplied(1L, 1L, 5L, true, now.get(), now.get());
        assertEquals(FrameRecoveryLevel.L2_LOCAL_SNAPSHOT, ctrl.status().activeLevel());

        // New snapshot sequence=7 fullFrame confirms L2 and records lastRecoveredSequence=7!
        ctrl.onFrameApplied(1L, 1L, 7L, true, now.get(), now.get());
        assertEquals(FrameRecoveryStatus.Result.SUCCEEDED, ctrl.status().lastResult());
        assertEquals(7L, ctrl.lastRecoveredSequence());
    }

    @Test public void fix03And08_multiRectFullCoveragePromotesToFullSeedAndOwnedPixelsAvoidSecondClone() {
        // Direct unit check on multi-rect full-screen sweep-line coverage (FIX-03)
        assertTrue(FrameDeliveryCoordinator.isFullScreenRegions(List.of(
                new FrameRegion(0, 0, 4, 2, new int[8]),
                new FrameRegion(0, 2, 4, 2, new int[8])), 4, 4));
        assertTrue(FrameDeliveryCoordinator.isFullScreenRegions(List.of(
                new FrameRegion(0, 0, 2, 4, new int[8]),
                new FrameRegion(2, 0, 2, 4, new int[8])), 4, 4));
        assertFalse("Missing corner must NOT be treated as full screen",
                FrameDeliveryCoordinator.isFullScreenRegions(List.of(
                        new FrameRegion(0, 0, 4, 2, new int[8]),
                        new FrameRegion(0, 2, 3, 2, new int[6])), 4, 4));

        // End-to-end SessionService test: FIX-02/03 exhausted state heals on multi-rect full-screen update,
        // and FIX-08 owned pixel array is adopted without allocating a duplicate clone!
        ArrayDeque<Runnable> ui = new ArrayDeque<>();
        AtomicReference<DesktopEvents> eventsRef = new AtomicReference<>();
        ConnectionProfile profile = new ConnectionProfile("p1", "Mac", "127.0.0.1", 5900, "",
                AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
        RemoteSession domain = new RemoteSession((p, u, pass, mode, listener) -> {
            eventsRef.set(listener);
            return new StubConnection();
        });
        AtomicLong clock = new AtomicLong(10 * SEC);
        SessionService service = new SessionService(
                domain,
                new SavedProfiles(singleProfile(profile)),
                new SavedPasswords(emptyPasswords()),
                new ViewerPreferences(defaultSettings()),
                task -> { },
                ui::add,
                (lvl, cat, msg) -> { },
                err -> { },
                clock::get,
                () -> 0.5,
                (d, t) -> () -> { });

        AtomicReference<SessionService.Frame> lastFrame = new AtomicReference<>();
        service.attach(new SessionService.Observer() {
            @Override public void onState(SessionService.State state) { }
            @Override public void onFrame(SessionService.Frame frame) { lastFrame.set(frame); }
            @Override public void onCursor(int x, int y) { }
            @Override public void onDisplaysChanged() { }
        });
        service.start("p1", null);
        DesktopEvents events = eventsRef.get();
        events.onConnected("Mac", 4, 4);
        while (!ui.isEmpty()) ui.remove().run();

        int[] fb = new int[16];
        Arrays.fill(fb, 0xff112233);
        events.onFrameGeneration(1L);
        events.onValidatedFrame(1L, 1L, 4, 4, null, fb, false);
        while (!ui.isEmpty()) ui.remove().run();
        assertNotSame("Reader-owned framebuffer must be cloned", fb, lastFrame.get().pixels);
        service.frameApplied(lastFrame.get(), 1L);
        service.input().focus(true);

        // FIX-08: Isolated local snapshot (pixelsOwned = true) is adopted directly without 2nd clone!
        int[] ownedSnap = new int[16];
        Arrays.fill(ownedSnap, 0xff223344);
        events.onValidatedFrame(1L, 2L, 4, 4, null, ownedSnap, true);
        while (!ui.isEmpty()) ui.remove().run();
        assertSame("FIX-08: pixelsOwned snapshot must NOT allocate a duplicate full-screen clone",
                ownedSnap, lastFrame.get().pixels);
        service.frameApplied(lastFrame.get(), 1L);

        // Exhaust recovery budget so suppressUntrustedDeltas = true & autoRecoveryExhausted = true
        service.recoverFrame();
        service.recoverFrame();
        assertFalse(service.recoverFrame());
        assertTrue(service.isAutoRecoveryExhausted());
        assertTrue(service.isSuppressingUntrustedDeltas());
        while (!ui.isEmpty()) ui.remove().run();

        // FIX-03: Multi-rectangle update covering full 4x4 screen heals exhausted state into a full seed!
        Arrays.fill(fb, 0xff55aa55);
        List<FrameRegion> twoBands = List.of(
                new FrameRegion(0, 0, 4, 2, Arrays.copyOfRange(fb, 0, 8)),
                new FrameRegion(0, 2, 4, 2, Arrays.copyOfRange(fb, 8, 16)));
        events.onValidatedFrame(1L, 3L, 4, 4, twoBands, fb, false);
        while (!ui.isEmpty()) ui.remove().run();
        assertNotNull("FIX-03: Multi-rect full-screen update must promote to full seed", lastFrame.get().pixels);
        assertEquals(3L, lastFrame.get().sequence);
        assertEquals(0xff55aa55, lastFrame.get().pixels[0]);
        service.frameApplied(lastFrame.get(), 1L);
        assertEquals(FrameSyncState.SYNCED, service.frameSync());
        assertFalse(service.isAutoRecoveryExhausted());
        assertTrue(service.acceptsInput());
    }

    private static final class StubConnection implements RemoteConnection {
        @Override public void runBlocking() { }
        @Override public void setFastColor(boolean enabled) { }
        @Override public void setTargetFps(int fps) { }
        @Override public int getFramebufferWidth() { return 4; }
        @Override public int getFramebufferHeight() { return 4; }
        @Override public int getInteractionWidth() { return 4; }
        @Override public int getInteractionHeight() { return 4; }
        @Override public List<RemoteDisplay> getRemoteDisplays() { return Collections.emptyList(); }
        @Override public boolean supportsDisplaySwitch() { return false; }
        @Override public boolean supportsRemoteResize() { return false; }
        @Override public boolean selectAppleDisplay(Long id) { return false; }
        @Override public boolean requestDesktopResize(int width, int height) { return false; }
        @Override public boolean requestFullRefresh() { return true; }
        @Override public boolean requestRefresh(RefreshReason reason) { return true; }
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

    private static ProfileStore singleProfile(ConnectionProfile p) {
        return new ProfileStore() {
            @Override public List<ConnectionProfile> list() { return List.of(p); }
            @Override public ConnectionProfile find(String id) { return p; }
            @Override public String defaultId() { return p.id; }
            @Override public void upsert(ConnectionProfile v) { }
            @Override public void makeDefault(String id) { }
            @Override public void remove(String id) { }
        };
    }

    private static PasswordStore emptyPasswords() {
        return new PasswordStore() {
            @Override public boolean hasSavedPassword(String id) { return false; }
            @Override public String load(String id) { return null; }
            @Override public void save(String id, String pw) { }
            @Override public void remove(String id) { }
        };
    }

    private static ViewerSettingsStore defaultSettings() {
        AtomicReference<ViewerSettings> ref = new AtomicReference<>();
        return new ViewerSettingsStore() {
            @Override public ViewerSettings read(ViewerSettings defaults) {
                return ref.get() == null ? defaults : ref.get();
            }
            @Override public void save(ViewerSettings settings) { ref.set(settings); }
        };
    }
}
