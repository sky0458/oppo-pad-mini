package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryLevel;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.TrafficControlPreferences;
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
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * End-to-end async identity & frame metadata fencing regression tests for FR-05 / BUG-07
 * (RT-14, RT-15, RT-16, RT-29).
 */
public class OperationIdentityFencingTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    @Test public void rt14_olderFrameAppliedNeverBorrowsNewerGlobalDecodeTimestampToConfirmL3Recovery() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        Queue<Runnable> ui = new ArrayDeque<>();
        AtomicReference<DesktopEvents> evRef = new AtomicReference<>();
        List<SessionService.Frame> queuedFrames = new ArrayList<>();

        ConnectionProfile p = new ConnectionProfile("p1", "Mac", "127.0.0.1", 5900, "",
                AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
        ViewerSettings vs = new ViewerSettings(true, true,
                new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true),
                EncodingMode.COMPATIBLE, TrafficControlPreferences.defaults(), 1f, 2f, 2.5f, 4f, .5f);
        SessionService svc = new SessionService(
                new RemoteSession((prof, u, pw, m, ev) -> {
                    evRef.set(ev);
                    return new StubConn() {
                        @Override public boolean requestRefresh(RefreshReason reason, OperationIdentity identity) {
                            long now = clock.get();
                            ev.onRecoveryRefreshEvent(new RecoveryRefreshEvent(
                                    identity, reason, RecoveryRefreshEvent.Phase.SENDING, now, false));
                            ev.onRecoveryRefreshEvent(new RecoveryRefreshEvent(
                                    identity, reason, RecoveryRefreshEvent.Phase.FLUSHED, now, false));
                            return true;
                        }
                    };
                }),
                singleProfile(p), emptyPasswords(), fixedPrefs(vs),
                task -> {}, ui::add, (l, c, m) -> {}, e -> {}, clock::get, () -> 0.5, (d, t) -> () -> {});

        svc.attach(new SessionService.Observer() {
            @Override public void onState(SessionService.State state) { }
            @Override public void onFrame(SessionService.Frame frame) { queuedFrames.add(frame); }
            @Override public void onCursor(int x, int y) { }
            @Override public void onDisplaysChanged() { }
        });
        svc.start("p1", null);
        DesktopEvents ev = evRef.get();
        ev.onConnected("Mac", 8, 8);
        ev.onFrameGeneration(1L);

        // Initial seed applied at t=10s (seq=1)
        ev.pipelineProgress().recordValidPixelDecoded(10 * SEC, true, false);
        ev.onValidatedFrame(FrameMetadata.trusted(1L, 1L, 1L, 10 * SEC, 10 * SEC, true, false, true, 0L),
                8, 8, null, new int[64], false);
        drainUi(ui);
        svc.frameApplied(queuedFrames.get(0), 1_000_000L);

        // Frame seq=2 decoded at t=12s BEFORE manual refresh, sitting in UI queue un-applied!
        clock.set(12 * SEC);
        ev.pipelineProgress().recordValidPixelDecoded(12 * SEC, true, false);
        ev.onValidatedFrame(FrameMetadata.trusted(1L, 1L, 2L, 12 * SEC, 12 * SEC, true, false, true, 0L),
                8, 8, null, new int[64], false);
        drainUi(ui);
        SessionService.Frame oldFrameSeq2 = queuedFrames.get(1);

        // User triggers manual L3 refresh at t=15s (priorPixelChangeNs = 12s)
        clock.set(15 * SEC);
        assertTrue(svc.refreshAndRebuild());
        assertTrue(svc.recoveryStatus().recovering());

        // Meanwhile Reader decodes brand-new frame seq=3 at t=16s -> updates GLOBAL pipeline.lastActualPixelChangeNs = 16s!
        clock.set(16 * SEC);
        ev.pipelineProgress().recordValidPixelDecoded(16 * SEC, true, false);
        ev.onValidatedFrame(FrameMetadata.trusted(1L, 1L, 3L, 16 * SEC, 16 * SEC, true, false, true, 0L),
                8, 8, null, new int[64], false);
        drainUi(ui);
        SessionService.Frame newFrameSeq3 = queuedFrames.get(queuedFrames.size() - 1);

        // UI now applies OLD frame seq=2 (decoded at 12s <= 12s priorPixelChangeNs)!
        // RT-14: MUST NOT borrow global 16s timestamp to falsely confirm L3 recovery!
        svc.frameApplied(oldFrameSeq2, 1_000_000L);
        assertEquals("RT-14: Applying old frame seq=2 must NOT falsely succeed L3 recovery",
                FrameRecoveryStatus.Phase.RECOVERING, svc.recoveryStatus().phase());

        svc.frameDrawn(1, 1, 2);
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, svc.recoveryStatus().phase());
        // The new frame must be both applied and drawn by the current output.
        svc.frameApplied(newFrameSeq3, 1_000_000L);
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, svc.recoveryStatus().phase());
        svc.frameDrawn(1, 1, 3);
        assertEquals(FrameRecoveryStatus.Phase.SUCCEEDED, svc.recoveryStatus().phase());
    }

    @Test public void rt15_staleRefreshFlushedOrTimedOutFromWrongReasonGenerationOrTimestampIsIgnored() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        FrameRecoveryController ctrl = new FrameRecoveryController(
                new FrameHealthMonitor(), new FrameRecoveryPolicy(), new FrameRecoveryBudget(),
                clock::get, new FrameRecoveryActions() {
            @Override public void triggerLocalRedraw(long e, long g, boolean r) { }
            @Override public boolean triggerLocalSnapshot(long e, long g, FrameSnapshotCoordinator.Callback c) { return false; }
            @Override public boolean triggerRemoteRefresh(long e, long g, RefreshReason r) { return true; }
            @Override public void cancelRemoteRefresh() { }
            @Override public boolean triggerTransportReconnect(long e, String r) { return false; }
            @Override public void setDeltaSuppression(boolean s, boolean ex) { }
            @Override public void onStatusChanged(FrameRecoveryStatus s) { }
            @Override public void log(LogLevel l, String c, String m) { }
        });
        ctrl.onTransportStarted(1L, 10 * SEC);
        FramePipelineProgress pipe = new FramePipelineProgress(1L, clock::get);
        pipe.recordGenerationChanged(2L, 10 * SEC);
        pipe.recordValidatedFramePublished(2L, 1L, true, 10 * SEC);

        // Start manual USER_REFRESH on gen=2 at t=20s
        clock.set(20 * SEC);
        assertTrue(ctrl.startManualRefresh(20 * SEC, pipe.snapshot(20 * SEC)));
        assertEquals(FrameRecoveryLevel.L3_REMOTE_REFRESH, ctrl.status().activeLevel());

        // 1. Stale flush from wrong reason (HEALTH_PROBE) or earlier timestamp (18s < 20s) or wrong gen (1) -> IGNORED!
        ctrl.onRefreshFlushed(1L, 2L, RefreshReason.HEALTH_PROBE, 20 * SEC, false);
        ctrl.onRefreshFlushed(1L, 1L, RefreshReason.USER_REFRESH, 21 * SEC, false);
        ctrl.onRefreshFlushed(1L, 2L, RefreshReason.USER_REFRESH, 18 * SEC, false);

        // Timeout before matching flush -> MUST be ignored!
        ctrl.onRefreshTimedOut(1L, 2L, RefreshReason.USER_REFRESH, 18 * SEC, pipe.snapshot(22 * SEC), true, true);
        assertEquals("RT-15: Stale timeout must not abort active manual refresh",
                FrameRecoveryStatus.Phase.RECOVERING, ctrl.status().phase());

        // Matching flush at t=21s on gen=2 with USER_REFRESH
        ctrl.onRefreshFlushed(1L, 2L, RefreshReason.USER_REFRESH, 21 * SEC, false);

        // Stale timeout with wrong flushedAtNs (19s != 21s) or wrong reason -> IGNORED!
        ctrl.onRefreshTimedOut(1L, 2L, RefreshReason.USER_REFRESH, 19 * SEC, pipe.snapshot(22 * SEC), true, true);
        ctrl.onRefreshTimedOut(1L, 2L, RefreshReason.HEALTH_PROBE, 21 * SEC, pipe.snapshot(22 * SEC), true, true);
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, ctrl.status().phase());

        // Exact matching timeout (gen=2, USER_REFRESH, flushedAt=21s) transitions cleanly to FAILED
        ctrl.onRefreshTimedOut(1L, 2L, RefreshReason.USER_REFRESH, 21 * SEC, pipe.snapshot(32 * SEC), true, true);
        assertEquals(FrameRecoveryStatus.Phase.FAILED, ctrl.status().phase());
    }

    @Test public void rt42_retiredTimeoutCannotCompleteOrExhaustNewSameGenerationRecovery() {
        AtomicLong time = new AtomicLong(10 * SEC);
        AtomicReference<OperationIdentity> sent = new AtomicReference<>();
        List<OperationIdentity> retired = new ArrayList<>();
        FrameRecoveryController ctrl = new FrameRecoveryController(
                new FrameHealthMonitor(), new FrameRecoveryPolicy(), new FrameRecoveryBudget(),
                time::get, new FrameRecoveryActions() {
            @Override public void triggerLocalRedraw(long e, long g, boolean r) { }
            @Override public boolean triggerLocalSnapshot(long e, long g, FrameSnapshotCoordinator.Callback c) { return false; }
            @Override public boolean triggerRemoteRefresh(long e, long g, RefreshReason r) { return false; }
            @Override public boolean triggerRemoteRefresh(OperationIdentity identity, RefreshReason reason) {
                sent.set(identity);
                return true;
            }
            @Override public void cancelRemoteRefresh() { }
            @Override public void cancelRemoteRefresh(OperationIdentity identity) { retired.add(identity); }
            @Override public boolean triggerTransportReconnect(long e, String r) { return false; }
            @Override public void setDeltaSuppression(boolean s, boolean ex) { }
            @Override public void onStatusChanged(FrameRecoveryStatus s) { }
            @Override public void log(LogLevel l, String c, String m) { }
        });
        ctrl.onTransportStarted(7L, 3L, time.get());
        FramePipelineProgress pipe = new FramePipelineProgress(3L, time::get);
        pipe.recordGenerationChanged(2L, time.get());
        assertTrue(ctrl.startManualRefresh(time.get(), pipe.snapshot()));
        var older = sent.get();
        deliverRefresh(ctrl, pipe, older, RecoveryRefreshEvent.Phase.FLUSHED, time.get());
        deliverRefresh(ctrl, pipe, older, RecoveryRefreshEvent.Phase.TIMED_OUT, time.get());
        time.addAndGet(SEC);
        assertTrue(ctrl.startManualRefresh(time.get(), pipe.snapshot()));
        var newer = sent.get();
        assertEquals(older.frame(), newer.frame());
        assertEquals(List.of(older), retired);
        deliverRefresh(ctrl, pipe, newer, RecoveryRefreshEvent.Phase.SENDING, time.get());
        deliverRefresh(ctrl, pipe, newer, RecoveryRefreshEvent.Phase.FLUSHED, time.get());

        deliverRefresh(ctrl, pipe, older, RecoveryRefreshEvent.Phase.TIMED_OUT, time.get());
        assertTrue(ctrl.isCurrentOperation(newer));
        assertEquals(FrameRecoveryStatus.Phase.RECOVERING, ctrl.status().phase());
        ctrl.onFrameApplied(3L, 2L, 1L, true, time.get() + SEC, time.get() + SEC);
        assertEquals(FrameRecoveryStatus.Phase.SUCCEEDED, ctrl.status().phase());
        assertEquals(List.of(older, newer), retired);
    }

    private static void deliverRefresh(FrameRecoveryController controller, FramePipelineProgress pipe,
                                       OperationIdentity identity, RecoveryRefreshEvent.Phase phase, long stamp) {
        controller.onRemoteRefreshEvent(new RecoveryRefreshEvent(
                identity, RefreshReason.USER_REFRESH, phase, stamp, false), pipe.snapshot(), false, false);
    }

    @Test public void rt16_staleGenerationSnapshotTaskRejectedBeforeExecutingOnWorker() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        Queue<Runnable> ui = new ArrayDeque<>();
        AtomicReference<DesktopEvents> evRef = new AtomicReference<>();
        AtomicInteger snapshotCalls = new AtomicInteger();
        AtomicLong lastSnapshotExpectedGen = new AtomicLong(-1L);

        RemoteConnection conn = new StubConn() {
            @Override public boolean requestLocalFrameSnapshot(long expectedGeneration) {
                snapshotCalls.incrementAndGet();
                lastSnapshotExpectedGen.set(expectedGeneration);
                return expectedGeneration == 1L;
            }
        };
        ConnectionProfile p = new ConnectionProfile("p1", "Mac", "127.0.0.1", 5900, "",
                AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
        ViewerSettings vs = new ViewerSettings(true, true,
                new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true),
                EncodingMode.COMPATIBLE, TrafficControlPreferences.defaults(), 1f, 2f, 2.5f, 4f, .5f);
        SessionService svc = new SessionService(
                new RemoteSession((prof, u, pw, m, ev) -> { evRef.set(ev); return conn; }),
                singleProfile(p), emptyPasswords(), fixedPrefs(vs),
                task -> {}, ui::add, (l, c, m) -> {}, e -> {}, clock::get, () -> 0.5, (d, t) -> () -> {});

        svc.attach(new SessionService.Observer() {
            @Override public void onState(SessionService.State state) { }
            @Override public void onFrame(SessionService.Frame frame) { }
            @Override public void onCursor(int x, int y) { }
            @Override public void onDisplaysChanged() { }
        });
        svc.start("p1", null);
        DesktopEvents ev = evRef.get();
        ev.onConnected("Mac", 8, 8);
        ev.onFrameGeneration(1L);
        ev.onValidatedFrame(FrameMetadata.trusted(1L, 1L, 1L, 10 * SEC, 10 * SEC, true, false, true, 0L),
                8, 8, null, new int[64], false);
        drainUi(ui);

        // Immediately bump generation to 2 before requesting manual refresh
        ev.onFrameGeneration(2L);
        drainUi(ui);
        assertTrue(svc.refreshAndRebuild());
        // Because framebuffer on gen 2 is NOT complete yet, local snapshot is not falsely taken for gen 1
        assertFalse("RT-16: Must never take snapshot for superseded generation 1",
                lastSnapshotExpectedGen.get() == 1L);
    }

    @Test public void rt29_displayScopeToleratesExpectedGenerationBumpWhileEncodingSwitchRemainsStrictlyFenced() {
        TrafficActionCoordinator coord = new TrafficActionCoordinator();

        // 1. DISPLAY_SCOPE_SWITCH started on (session=1, epoch=2, frameGen=3, outGen=4)
        var displayTok = coord.beginAction(1L, 2L, 3L, 4L, 101L, OperationType.DISPLAY_SCOPE_SWITCH);
        // Server SetDisplay intentionally bumps frameGen 3 -> 4 -> MUST still match!
        assertTrue("RT-29: DisplayScopeSwitch must tolerate its own expected frameGeneration bump",
                coord.matchesCurrent(displayTok, 1L, 2L, 4L, 4L));
        // A new transport retires the action. A local output rebind leaves it in flight.
        assertFalse("Epoch mismatch must still fail", coord.matchesCurrent(displayTok, 1L, 3L, 4L, 4L));
        assertTrue("Local output does not own remote display verification",
                coord.matchesCurrent(displayTok, 1L, 2L, 4L, 5L));
        assertFalse("Logical session mismatch must still fail", coord.matchesCurrent(displayTok, 2L, 2L, 4L, 4L));

        // 2. ENCODING_SWITCH started on (session=1, epoch=2, frameGen=4, outGen=4)
        var encTok = coord.beginAction(1L, 2L, 4L, 4L, 102L, OperationType.ENCODING_SWITCH);
        assertTrue(coord.matchesCurrent(encTok, 1L, 2L, 4L, 4L));
        assertFalse("ENCODING_SWITCH must strictly reject any frameGeneration mismatch",
                coord.matchesCurrent(encTok, 1L, 2L, 5L, 4L));
        assertFalse("Superseded displayTok must no longer match",
                coord.matchesCurrent(displayTok, 1L, 2L, 4L, 4L));
    }

    private static void drainUi(Queue<Runnable> ui) {
        while (!ui.isEmpty()) ui.poll().run();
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

    @Test public void trafficActionCoordinatorPauseAndTokenFencingBranches() {
        TrafficActionCoordinator coord = new TrafficActionCoordinator();
        assertFalse(coord.hasActiveAction());
        assertEquals(null, coord.activeToken());
        assertEquals(0L, coord.currentEncodingSwitchGeneration());
        assertFalse(coord.matchesCurrent(null, 1L, 1L, 1L, 1L));
        var tok = coord.beginAction(1L, 2L, 3L, 4L, 55L, OperationType.DISPLAY_SCOPE_SWITCH);
        assertTrue(coord.hasActiveAction());
        assertEquals(tok, coord.activeToken());
        assertEquals(55L, tok.trafficActionToken());
        assertEquals(1L, tok.sessionId());
        assertEquals(2L, tok.transportEpoch());
        assertEquals(3L, tok.frameGeneration());
        assertEquals(4L, tok.outputGeneration());
        assertTrue(coord.matchesCurrent(tok, 1L, 2L, 4L, 4L));
        assertFalse(coord.matchesCurrent(tok, 1L, 2L, 2L, 4L));
        assertFalse(coord.matchesCurrent(tok, 9L, 2L, 4L, 4L));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                false, false, false, io.github.externalvnc.common.FrameSyncState.SYNCED,
                FrameRecoveryStatus.initial()));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, true, false, io.github.externalvnc.common.FrameSyncState.SYNCED,
                FrameRecoveryStatus.initial()));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, true, io.github.externalvnc.common.FrameSyncState.SYNCED,
                FrameRecoveryStatus.initial()));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, io.github.externalvnc.common.FrameSyncState.DESYNCED,
                FrameRecoveryStatus.initial()));
        FrameRecoveryStatus healthy = new FrameRecoveryStatus(
                io.github.externalvnc.common.FrameHealthState.CURRENT,
                io.github.externalvnc.common.FrameHealthReason.NONE,
                FrameRecoveryStatus.Phase.IDLE,
                FrameRecoveryLevel.NONE,
                FrameRecoveryStatus.Result.NONE,
                FrameRecoveryLevel.NONE, 0, 0, 0L, false);
        assertFalse(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, io.github.externalvnc.common.FrameSyncState.SYNCED, healthy));
        assertTrue(TrafficActionCoordinator.shouldPauseAutoTraffic(
                true, false, false, io.github.externalvnc.common.FrameSyncState.SYNCED,
                FrameRecoveryStatus.initial())); // WAITING_SEED pauses auto traffic
        coord.resetForNewTransport();
        assertFalse(coord.hasActiveAction());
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
        return new ViewerPreferences(new ViewerSettingsStore() {
            @Override public ViewerSettings read(ViewerSettings defaults) { return vs; }
            @Override public void save(ViewerSettings settings) { }
        });
    }

    private static class StubConn implements RemoteConnection {
        @Override public void runBlocking() { }
        @Override public void setFastColor(boolean enabled) { }
        @Override public void setTargetFps(int fps) { }
        @Override public int getFramebufferWidth() { return 8; }
        @Override public int getFramebufferHeight() { return 8; }
        @Override public int getInteractionWidth() { return 8; }
        @Override public int getInteractionHeight() { return 8; }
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
