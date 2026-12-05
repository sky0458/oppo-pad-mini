package io.github.externalvnc.service;

import static org.junit.Assert.*;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Crop;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.repo.RemoteConnection;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class SessionDisplayControllerTest implements SessionDisplayController.Host {
    private static final RemoteDisplay ONE = new RemoteDisplay(1, 0, 0, 400, 400, true);
    private static final RemoteDisplay TWO = new RemoteDisplay(2, 400, 0, 400, 400, false);
    private static final RemoteDisplay THREE = new RemoteDisplay(3, 800, 0, 400, 400, false);
    private static final Target FIRST = new Target(1L), SECOND = new Target(2L), THIRD = new Target(3L);

    private final Desktop server = new Desktop();
    private final List<Runnable> timers = new ArrayList<>();
    private final List<Long> durations = new ArrayList<>();
    private final SessionDisplayController controller;
    private boolean connected = true, synced = true, push, automatic;
    private long generation = 1;
    private Crop viewport;
    private DisplaySelection displayed;
    private int failures;
    private int manualPreparations;

    public SessionDisplayControllerTest() {
        RemoteSession remote = new RemoteSession((profile, user, password, auth, events) -> server);
        var profile = new ConnectionProfile("p", "Test", "127.0.0.1", 5900, "", AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
        remote.start(profile, "", "", AuthMode.AUTO, 30, false, null);
        remote.connected();
        controller = new SessionDisplayController(remote, this, (delay, work) -> {
            timers.add(work);
            durations.add(delay);
            return () -> { };
        });
        controller.newSession();
        controller.newTransport();
    }

    @Test public void provisionalCropUpgradesToVerifiedServerSelection() {
        controller.initialize(true);
        push = true;
        controller.baselineApplied(generation);
        controller.layouts(List.of(ONE, TWO), false);
        assertEquals(new Crop(0, 0, 400, 400), viewport);
        server.apple = true;
        controller.layouts(List.of(ONE, TWO), true);
        assertEquals(List.of(1L), server.writes);
        assertEquals(FIRST, displayed.pending());
        assertFalse(controller.request(SECOND, true)); // An automatic action cannot overtake a user selection.
        controller.observe(1, 1L);
        controller.baselineApplied(1);
        assertTrue(controller.pending());
        generation = 2;
        controller.observe(2, 1L);
        assertEquals(List.of(8_000L, 60_000L), durations);
        timers.get(0).run(); // The geometry acknowledgement retired this timeout.
        controller.baselineApplied(2);
        assertTrue(displayed.selectedOnServer());
        assertNull(viewport);
        assertEquals(FIRST, displayed.selected());
        assertTrue(controller.request(FIRST, false));
        assertEquals(List.of(1L), server.writes);
    }

    @Test public void appleLayoutStartsSelectionBeforeTheFirstTrustedFrame() {
        server.apple = true;
        synced = false;
        controller.initialize(true);
        controller.layouts(List.of(ONE, TWO), true);
        assertEquals(List.of(1L), server.writes);
        assertEquals(FIRST, displayed.pending());
        assertEquals(Target.ALL, displayed.selected());

        controller.layouts(List.of(ONE, TWO), true);
        controller.baselineApplied(generation);
        assertEquals(List.of(1L), server.writes);
        assertTrue(controller.pending());

        generation = 2;
        controller.observe(generation, 1L);
        synced = true;
        controller.baselineApplied(generation);
        assertEquals(FIRST, displayed.selected());
        assertFalse(controller.pending());
    }

    @Test public void advertisedActiveFirstScreenWaitsForItsFrameWithoutAnotherRequest() {
        server.apple = true;
        synced = false;
        controller.initialize(true);
        controller.observe(generation, 1L);
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(server.writes.isEmpty());
        assertEquals(Target.ALL, displayed.selected());
        assertFalse(controller.pending());

        synced = true;
        controller.baselineApplied(generation);
        assertTrue(server.writes.isEmpty());
        assertEquals(FIRST, displayed.selected());
        assertTrue(displayed.selectedOnServer());
    }

    @Test public void newestTargetWaitsForTrustedFrameAndStaleDeadlineIsHarmless() {
        server.apple = true;
        controller.layouts(List.of(ONE, TWO, THREE), true);
        assertFalse(controller.request(FIRST, true));
        assertTrue(controller.request(FIRST, false));
        assertTrue(controller.step(1));
        assertTrue(controller.step(1));
        generation = 2;
        controller.observe(generation, 1L);
        controller.baselineApplied(generation);
        assertEquals(List.of(1L, 3L), server.writes);
        assertEquals(THIRD, displayed.pending());
        timers.get(0).run();
        timers.get(1).run();
        assertEquals(0, failures);
        timers.get(2).run();
        assertEquals(1, failures);
        assertTrue(displayed.unconfirmed());
        assertFalse(controller.pending());

        automatic = true;
        assertTrue(controller.request(SECOND, true));
        controller.layouts(List.of(ONE, THREE), true);
        assertEquals(2, failures);
        assertFalse(controller.pending());
        assertEquals(2, manualPreparations);
    }

    @Test public void respectsReadinessAndRevalidatesCropWhenFramebufferChanges() {
        assertFalse(controller.step(1));
        connected = false;
        assertFalse(controller.request(Target.ALL, false));
        assertFalse(controller.crop(new Crop(0, 0, 200, 200)));
        connected = true;
        controller.layouts(List.of(ONE, TWO, THREE), false);
        assertFalse(controller.request(new Target(99L), false));
        synced = false;
        assertFalse(controller.request(FIRST, false));
        synced = true;
        assertFalse(controller.request(THIRD, false));
        assertTrue(controller.request(SECOND, false));
        assertEquals(new Crop(400, 0, 400, 400), viewport);
        assertTrue(controller.crop(new Crop(100, 0, 600, 400)));
        server.width = 400;
        controller.baselineApplied(generation);
        assertNull(viewport);
        assertFalse(controller.crop(new Crop(-1, 0, 10, 10)));
        server.apple = true;
        controller.layouts(List.of(ONE, TWO), true);
        server.acceptSelection = false;
        assertFalse(controller.request(SECOND, false));
        server.acceptSelection = true;
        server.resize = new RemoteResolution(RemoteResolution.Phase.WAITING_GEOMETRY, null, null);
        assertFalse(controller.request(SECOND, false));
    }

    @Test public void onlyScreenAndRetiredTransportAreHandledWithoutProtocolSpam() {
        server.apple = true;
        controller.initialize(true);
        controller.layouts(List.of(ONE), true);
        assertFalse(controller.step(1));
        assertTrue(server.writes.isEmpty());
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(controller.request(SECOND, false));
        assertFalse(controller.crop(new Crop(0, 0, 10, 10)));
        controller.newTransport();
        timers.get(0).run();
        assertFalse(controller.pending());
        assertEquals(0, failures);
        assertEquals(List.of(2L), server.writes);
    }

    @Test public void equivalentQueuedTargetAvoidsAnotherWriteAndRemovedSelectionFallsBack() {
        server.apple = true;
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(controller.request(FIRST, false));
        assertTrue(controller.step(1));
        assertTrue(controller.step(-1));
        generation = 2;
        controller.observe(generation, 1L);
        controller.baselineApplied(generation);
        assertEquals(FIRST, displayed.selected());
        assertEquals(List.of(1L), server.writes);
        controller.layouts(List.of(TWO), true);
        assertEquals(Target.ALL, displayed.selected());
        assertNull(viewport);
        assertFalse(controller.pending());
    }

    @Override public boolean connected() { return connected; }
    @Override public boolean synchronizedOutput() { return synced; }
    @Override public boolean serverPush() { return push; }
    @Override public boolean automaticAllowed() { return automatic; }
    @Override public long generation() { return generation; }
    @Override public void prepareManualSelection() { manualPreparations++; }
    @Override public void selectionStarted(Long id, boolean fromAutomation) { }
    @Override public void viewport(Crop crop) { viewport = crop; }
    @Override public void publish(DisplaySelection selection) { displayed = selection; }
    @Override public void unconfirmed() { failures++; }

    private static final class Desktop implements RemoteConnection {
        final List<Long> writes = new ArrayList<>();
        boolean apple, acceptSelection = true;
        int width = 800;
        RemoteResolution resize = RemoteResolution.unavailable();

        @Override public void runBlocking() { }
        @Override public void setFastColor(boolean enabled) { }
        @Override public void setTargetFps(int fps) { }
        @Override public int getFramebufferWidth() { return width; }
        @Override public int getFramebufferHeight() { return 400; }
        @Override public int getInteractionWidth() { return width; }
        @Override public int getInteractionHeight() { return 400; }
        @Override public List<RemoteDisplay> getRemoteDisplays() { return List.of(ONE, TWO); }
        @Override public boolean supportsDisplaySwitch() { return apple; }
        @Override public boolean supportsRemoteResize() { return false; }
        @Override public RemoteResolution resolution() { return resize; }
        @Override public boolean selectAppleDisplay(Long id) {
            if (!acceptSelection) return false;
            writes.add(id);
            return true;
        }
        @Override public boolean requestDesktopResize(int w, int h) { return false; }
        @Override public boolean requestFullRefresh() { return false; }
        @Override public void setPointerViewport(int x, int y, int w, int h) { }
        @Override public InputResult sendAbsoluteMove(int x, int y) { return InputResult.CLOSED; }
        @Override public InputResult sendRelativeMove(float x, float y) { return InputResult.CLOSED; }
        @Override public InputResult setButtons(int mask) { return InputResult.CLOSED; }
        @Override public InputResult click(int button) { return InputResult.CLOSED; }
        @Override public InputResult scrollSteps(boolean up, int steps) { return InputResult.CLOSED; }
        @Override public InputResult sendKey(int key, boolean pressed) { return InputResult.CLOSED; }
        @Override public void releaseInput() { }
        @Override public void closeAfterInput() { }
        @Override public void close() { }
    }
}
