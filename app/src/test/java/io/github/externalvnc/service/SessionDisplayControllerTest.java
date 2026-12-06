package io.github.externalvnc.service;

import static org.junit.Assert.*;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Crop;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.DisplaySwitchCommand;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.OperationIdentity;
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
    private final List<Runnable> sentEvents = new ArrayList<>();
    private final List<Long> durations = new ArrayList<>();
    private final SessionDisplayController controller;
    private boolean connected = true, synced = true, push, automatic;
    private long generation = 1, nowNs;
    private Crop viewport;
    private DisplaySelection displayed;
    private int failures, recoveries;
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
        }, () -> nowNs, sentEvents::add, (level, category, message) -> { });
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

    @Test public void initialSelectionCompletesWhenLayoutEvidenceIsDispatchedAfterTheAppliedBaseline() {
        server.apple = true;
        synced = false;
        controller.initialize(true);
        controller.layouts(List.of(ONE, TWO), true);
        assertEquals(List.of(1L), server.writes);
        sentEvents.remove(0).run();

        controller.baselineApplied(++generation);
        assertEquals(FIRST, displayed.pending());
        controller.observe(generation, 1L);

        assertEquals(FIRST, displayed.selected());
        assertTrue(displayed.selectedOnServer());
        assertFalse(controller.pending());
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

    @Test public void swipeStartsFromTheScreenInTheLatestAppliedAppleLayout() {
        server.apple = true;
        controller.initialize(true);
        controller.observe(generation, 1L);
        controller.layouts(List.of(ONE, TWO, THREE), true);
        assertEquals(FIRST, displayed.selected());

        controller.observe(++generation, 2L);
        controller.baselineApplied(generation - 1);
        assertEquals(FIRST, displayed.selected());
        controller.baselineApplied(generation);
        assertEquals(SECOND, displayed.selected());
        assertTrue(displayed.selectedOnServer());
        assertTrue(controller.step(1));
        assertEquals(THIRD, displayed.pending());
        assertEquals(List.of(3L), server.writes);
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
        assertTrue(controller.pending());
        assertNull(displayed.pending());

        automatic = true;
        assertFalse(controller.request(SECOND, true));
        generation = 3;
        controller.observe(generation, 3L);
        controller.baselineApplied(generation);
        assertEquals(THIRD, displayed.selected());
        assertFalse(controller.pending());
        assertTrue(controller.request(SECOND, true));
        controller.layouts(List.of(ONE, THREE), true);
        assertEquals(2, failures);
        assertTrue(controller.pending());
        assertEquals(2, manualPreparations);
    }

    @Test public void expiredOrReboundQueueCannotWriteAndLeavesPreviousSelectionUsable() {
        server.apple = true;
        server.delayWrite = true;
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(controller.request(FIRST, false));
        assertEquals(List.of(2_000L), durations);
        DisplaySwitchCommand expired = server.command;
        timers.get(0).run();
        assertFalse(server.claim(expired));
        assertFalse(controller.pending());
        assertFalse(displayed.unconfirmed());

        assertTrue(controller.request(SECOND, false));
        DisplaySwitchCommand rebound = server.command;
        controller.outputChanged();
        assertFalse(server.claim(rebound));
        assertFalse(controller.pending());
        assertTrue(server.writes.isEmpty());
    }

    @Test public void claimedWriteFinishesAcrossOutputChangeAndDuplicateLayoutsDoNotExtendDeadline() {
        server.apple = true;
        server.delayWrite = true;
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(controller.request(SECOND, false));
        assertTrue(server.claim(server.command));
        controller.outputChanged();
        assertTrue(controller.pending());
        nowNs = 2_000_000_000L;
        timers.get(0).run();
        assertEquals(3_000L, (long) durations.get(1));
        assertTrue(server.command.flushed(nowNs));
        nowNs = 5_000_000_000L;
        timers.get(1).run();
        assertEquals(5_000L, (long) durations.get(2));
        controller.observe(++generation, 2L);
        controller.observe(generation, 2L);
        controller.observe(++generation, 2L);
        assertEquals(List.of(2_000L, 3_000L, 5_000L, 60_000L), durations);
        timers.get(3).run();
        assertTrue(displayed.unconfirmed());
        timers.get(4).run();
        assertEquals(1, recoveries);
        controller.baselineApplied(generation);
        assertEquals(SECOND, displayed.selected());
        assertFalse(controller.pending());
    }

    @Test public void pixelsArrivingBeforeFlushDoNotReleaseTheNextSwitch() {
        server.apple = true;
        server.delayWrite = true;
        controller.layouts(List.of(ONE, TWO, THREE), true);
        assertTrue(controller.request(SECOND, false));
        DisplaySwitchCommand command = server.command;
        assertTrue(server.claim(command));
        assertTrue(controller.step(1));
        controller.observe(++generation, 2L);
        controller.baselineApplied(generation);
        assertTrue(controller.pending());
        assertEquals(SECOND, displayed.pending());
        assertSame(command, server.command);
        assertTrue(sentEvents.isEmpty());

        assertTrue(command.flushed(nowNs));
        assertTrue(controller.pending());
        sentEvents.remove(0).run();
        assertEquals(SECOND, displayed.selected());
        assertEquals(THIRD, displayed.pending());
        assertNotSame(command, server.command);
    }

    @Test public void lateWireNotificationCannotAdvanceARetiredTransport() {
        server.apple = true;
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(controller.request(SECOND, false));
        assertEquals(1, sentEvents.size());
        controller.newTransport();
        sentEvents.remove(0).run();
        assertFalse(controller.pending());
    }

    @Test public void flushCannotReusePixelsAppliedToTheRetiredOutput() {
        server.apple = true;
        server.delayWrite = true;
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(controller.request(SECOND, false));
        assertTrue(server.claim(server.command));
        controller.observe(++generation, 2L);
        controller.baselineApplied(generation);
        controller.outputChanged();
        assertTrue(server.command.flushed(nowNs));
        sentEvents.remove(0).run();
        assertTrue(controller.pending());
        controller.baselineApplied(generation);
        assertEquals(SECOND, displayed.selected());
        assertFalse(controller.pending());
    }

    @Test public void uncertainSendRetainsInputFenceUntilTransportRetires() {
        server.apple = true;
        server.delayWrite = true;
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(controller.request(SECOND, false));
        assertTrue(server.claim(server.command));
        timers.get(0).run();
        assertTrue(server.command.sendUncertain());
        timers.get(1).run();
        assertTrue(controller.pending());
        assertFalse(controller.crop(new Crop(0, 0, 10, 10)));
        controller.observe(generation, 1L);
        controller.baselineApplied(generation);
        assertTrue(controller.pending());

        controller.observe(++generation, 1L);
        controller.baselineApplied(generation);
        assertTrue(controller.pending());
        assertFalse(controller.step(1));
        controller.newTransport();
        assertFalse(controller.pending());
    }

    @Test public void writerFailureCanPrecedeTheQueueDeadline() {
        server.apple = true;
        server.delayWrite = true;
        controller.layouts(List.of(ONE, TWO), true);
        assertTrue(controller.request(SECOND, false));
        assertTrue(server.claim(server.command));
        assertTrue(server.command.sendUncertain());
        timers.get(0).run();
        assertNull(displayed.pending());
        assertTrue(displayed.unconfirmed());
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

    @Test public void adviceDoesNotSendWithoutConfirmationAndRejectsRetiredGeometry() {
        server.apple = true;
        RemoteDisplay smaller = new RemoteDisplay(2, 400, 0, 100, 100, false);
        controller.layouts(List.of(ONE, smaller), true);
        controller.observe(generation, 1L);
        assertTrue(controller.request(FIRST, false));
        var offer = controller.advice(true, false);
        assertEquals(smaller.id, offer.target().id);
        assertTrue(server.writes.isEmpty());
        connected = false;
        assertNull(controller.advice(true, false));
        connected = true;
        synced = false;
        assertNull(controller.advice(true, false));
        synced = true;
        assertFalse(controller.acceptAdvice(null, offer));
        controller.observe(++generation, 1L);
        assertFalse(controller.acceptAdvice(offer, controller.advice(true, false)));
        var current = controller.advice(true, false);
        server.acceptSelection = false;
        assertFalse(controller.acceptAdvice(current, current));
        server.acceptSelection = true;
        assertTrue(controller.acceptAdvice(current, controller.advice(true, false)));
        assertEquals(List.of(2L), server.writes);
    }

    @Override public boolean connected() { return connected; }
    @Override public boolean synchronizedOutput() { return synced; }
    @Override public boolean serverPush() { return push; }
    @Override public boolean automaticAllowed() { return automatic; }
    @Override public long generation() { return generation; }
    @Override public OperationIdentity identity(long token) {
        return OperationIdentity.of(1, 1, generation, 0, 1, token, OperationIdentity.OperationType.DISPLAY_SCOPE_SWITCH);
    }
    @Override public void prepareManualSelection() { manualPreparations++; }
    @Override public void selectionStarted(Long id, boolean fromAutomation) { }
    @Override public void viewport(Crop crop) { viewport = crop; }
    @Override public void publish(DisplaySelection selection) { displayed = selection; }
    @Override public void unconfirmed(boolean mayHaveChanged) { failures++; }
    @Override public void recoverUnconfirmed() { recoveries++; }

    private static final class Desktop implements RemoteConnection {
        final List<Long> writes = new ArrayList<>();
        boolean apple, acceptSelection = true, delayWrite;
        DisplaySwitchCommand command;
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
            writes.add(id);
            return true;
        }
        @Override public boolean submitDisplaySwitch(DisplaySwitchCommand next) {
            if (!acceptSelection) return false;
            command = next;
            return delayWrite || (claim(next) && next.flushed(next.wire().sinceNs()));
        }
        private boolean claim(DisplaySwitchCommand next) {
            var identity = next.identity();
            return next.claim(identity.session(), identity.frame().frameGeneration(), identity.output().outputGeneration(),
                    next.wire().sinceNs()) && selectAppleDisplay(next.displayId());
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
