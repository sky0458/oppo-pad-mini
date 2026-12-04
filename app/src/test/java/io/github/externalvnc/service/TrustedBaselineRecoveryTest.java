package io.github.externalvnc.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.ViewerSettings;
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
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Regression tests for FR-04 / BUG-04 (Scenarios A, B, C, D & RT-11, RT-12, RT-13):
 * trusted complete framebuffer baseline promotion on partial updates vs strict rejection of
 * tainted/incomplete framebuffers.
 */
public class TrustedBaselineRecoveryTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    @Test public void rt11_scenarioA_partialDirtyRectWithTrustedCompleteFramebufferPromotesToBaselineAndRecovers() {
        Harness h = new Harness();
        h.connectAndSeed(16, 16, 0xff112233);

        // Trigger render recovery -> enters DESYNCED + suppressUntrustedDeltas = true
        assertTrue(h.svc.recoverFrame());
        assertTrue(h.svc.isSuppressingUntrustedDeltas());
        assertEquals(FrameSyncState.DESYNCED, h.svc.frameSync());

        // Server sends ONLY a 2x2 local dirty rect (NOT full screen!), while Reader's FramebufferState
        // is complete and untainted (framebufferCompleteTrusted == true).
        int[] readerFb = new int[16 * 16];
        Arrays.fill(readerFb, 0xff445566);
        List<FrameRegion> tinyPatch = Collections.singletonList(
                new FrameRegion(2, 2, 2, 2, new int[]{0xffabcdef, 0xffabcdef, 0xffabcdef, 0xffabcdef}));
        FrameMetadata meta = FrameMetadata.trusted(
                1L, 1L, 2L, h.clock.addAndGet(SEC), h.clock.get(), true, false, true, 0L);

        h.events.onValidatedFrame(meta, 16, 16, tinyPatch, readerFb, false);
        h.drainUi();

        // Must promote immediately to an owned complete baseline frame and restore SYNCED!
        assertNotNull(h.lastFrame.get());
        assertNotNull("RT-11: Trusted complete framebuffer must promote to full baseline pixels", h.lastFrame.get().pixels);
        assertNull("Promoted baseline must deliver pixels (not partial regions)", h.lastFrame.get().regions);
        assertTrue(h.lastFrame.get().completeBaseline);
        assertEquals(0xff445566, h.lastFrame.get().pixels[0]);
        assertEquals(FrameSyncState.SYNCED, h.svc.frameSync());
        assertFalse(h.svc.isSuppressingUntrustedDeltas());
    }

    @Test public void rt12_scenarioB_recoveryExhaustedStillRecoversImmediatelyOnTrustedCompletePartialUpdate() {
        Harness h = new Harness();
        h.connectAndSeed(16, 16, 0xff111111);

        // Exhaust the 2-per-30s recovery budget -> autoRecoveryExhausted = true, suppressUntrustedDeltas = true
        assertTrue(h.svc.recoverFrame());
        assertTrue(h.svc.recoverFrame());
        assertFalse("3rd recoverFrame within 30s exhausts budget", h.svc.recoverFrame());
        assertTrue(h.svc.isAutoRecoveryExhausted());
        assertTrue(h.svc.isSuppressingUntrustedDeltas());
        assertEquals(FrameSyncState.DESYNCED, h.svc.frameSync());

        // Server sends only a 4x4 local update while Reader framebuffer is complete & untainted
        int[] readerFb = new int[16 * 16];
        Arrays.fill(readerFb, 0xff778899);
        List<FrameRegion> localPatch = Collections.singletonList(new FrameRegion(0, 0, 4, 4, new int[16]));
        FrameMetadata meta = FrameMetadata.trusted(
                1L, 1L, 5L, h.clock.addAndGet(SEC), h.clock.get(), true, false, true, 0L);

        h.events.onValidatedFrame(meta, 16, 16, localPatch, readerFb, false);
        h.drainUi();

        assertEquals("RT-12: Exhausted state must recover immediately on trusted complete baseline promotion",
                FrameSyncState.SYNCED, h.svc.frameSync());
        assertFalse(h.svc.isAutoRecoveryExhausted());
        assertFalse(h.svc.isSuppressingUntrustedDeltas());
        assertEquals(0xff778899, h.lastFrame.get().pixels[0]);
    }

    @Test public void rt13_scenarioC_taintedOrIncompleteFramebufferStrictlyRejectedEvenWithFullArray() {
        Harness h = new Harness();
        h.connectAndSeed(16, 16, 0xff111111);
        assertTrue(h.svc.recoverFrame());
        assertEquals(FrameSyncState.DESYNCED, h.svc.frameSync());
        int deliveredBefore = h.deliveredFrames.size();

        int[] taintedFb = new int[16 * 16];
        Arrays.fill(taintedFb, 0xffff0000);
        // 1. Tainted framebuffer -> STRICTLY REJECTED even when regions == null!
        FrameMetadata taintedMeta = new FrameMetadata(
                1L, 1L, 3L, h.clock.addAndGet(SEC), h.clock.get(), false, true, true, 0L);
        h.events.onValidatedFrame(taintedMeta, 16, 16, null, taintedFb, false);
        h.drainUi();
        assertEquals("RT-13: Tainted framebuffer must NEVER be delivered to UI",
                deliveredBefore, h.deliveredFrames.size());
        assertEquals(FrameSyncState.DESYNCED, h.svc.frameSync());

        // 2. Untainted but INCOMPLETE framebuffer with partial patch -> STRICTLY REJECTED!
        FrameMetadata incompleteMeta = new FrameMetadata(
                1L, 1L, 4L, h.clock.addAndGet(SEC), h.clock.get(), false, false, true, 0L);
        List<FrameRegion> patch = Collections.singletonList(new FrameRegion(0, 0, 4, 4, new int[16]));
        h.events.onValidatedFrame(incompleteMeta, 16, 16, patch, taintedFb, false);
        h.drainUi();
        assertEquals("Incomplete framebuffer partial delta must remain rejected while suppressing deltas",
                deliveredBefore, h.deliveredFrames.size());
        assertEquals(FrameSyncState.DESYNCED, h.svc.frameSync());
    }

    @Test public void scenarioD_multiRectFullCoveragePromotesToBaselineCleanly() {
        Harness h = new Harness();
        h.connectAndSeed(16, 16, 0xff111111);
        assertTrue(h.svc.recoverFrame());

        int[] fb = new int[16 * 16];
        Arrays.fill(fb, 0xff22aa44);
        // Two 8x16 vertical halves covering 100% of 16x16
        List<FrameRegion> halves = Arrays.asList(
                new FrameRegion(0, 0, 8, 16, new int[128]),
                new FrameRegion(8, 0, 8, 16, new int[128]));
        h.events.onValidatedFrame(1L, 3L, 16, 16, halves, fb);
        h.drainUi();

        assertEquals(FrameSyncState.SYNCED, h.svc.frameSync());
        assertNotNull(h.lastFrame.get().pixels);
        assertEquals(0xff22aa44, h.lastFrame.get().pixels[0]);
    }

    private static final class Harness {
        final AtomicLong clock = new AtomicLong(10 * SEC);
        final Queue<Runnable> ui = new ArrayDeque<>();
        final List<SessionService.Frame> deliveredFrames = new ArrayList<>();
        final AtomicReference<SessionService.Frame> lastFrame = new AtomicReference<>();
        final SessionService svc;
        DesktopEvents events;

        Harness() {
            AtomicReference<DesktopEvents> evRef = new AtomicReference<>();
            ConnectionProfile p = new ConnectionProfile("p1", "Mac", "127.0.0.1", 5900, "",
                    AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
            QualitySettings q = new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true);
            ViewerSettings vs = new ViewerSettings(true, true, q, EncodingMode.COMPATIBLE,
                    TrafficControlPreferences.defaults(), 1f, 2f, 2.5f, 4f, .5f);
            svc = new SessionService(
                    new RemoteSession((prof, u, pw, m, ev) -> { evRef.set(ev); return new StubConn(); }),
                    new SavedProfiles(new ProfileStore() {
                        @Override public List<ConnectionProfile> list() { return List.of(p); }
                        @Override public ConnectionProfile find(String id) { return p; }
                        @Override public String defaultId() { return p.id; }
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
                        @Override public ViewerSettings read(ViewerSettings d) { return vs; }
                        @Override public void save(ViewerSettings s) { }
                    }),
                    task -> {}, ui::add, (l, c, m) -> {}, e -> {}, clock::get, () -> 0.5,
                    (delay, task) -> () -> {});
            svc.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onFrame(SessionService.Frame frame) {
                    deliveredFrames.add(frame);
                    lastFrame.set(frame);
                    svc.frameApplied(frame, 1_000_000L);
                    svc.frameDrawn(frame.epoch, frame.generation, frame.sequence);
                }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }
            });
            svc.start("p1", null);
            events = evRef.get();
        }

        void connectAndSeed(int w, int h, int color) {
            events.onConnected("Mac", w, h);
            events.onFrameGeneration(1L);
            int[] seed = new int[w * h];
            Arrays.fill(seed, color);
            events.onValidatedFrame(FrameMetadata.trusted(
                    1L, 1L, 1L, clock.get(), clock.get(), true, false, true, 0L),
                    w, h, null, seed, false);
            drainUi();
            assertEquals(FrameSyncState.SYNCED, svc.frameSync());
        }

        void drainUi() {
            while (!ui.isEmpty()) ui.poll().run();
        }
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
