package io.github.externalvnc.service;

import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Crop;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.DisplaySwitchCommand;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RemoteDisplayAdvice;
import io.github.externalvnc.domain.RemoteDisplayNavigation;
import io.github.externalvnc.domain.RemoteSession;
import java.util.List;
import java.util.function.LongSupplier;

/** Serializes remote selection on the owning session's UI dispatcher. */
final class SessionDisplayController {
    private static final long BASELINE_TIMEOUT_MS = 60_000;

    interface Host {
        boolean connected();
        boolean synchronizedOutput();
        boolean serverPush();
        boolean automaticAllowed();
        long generation();
        OperationIdentity identity(long token);
        void prepareManualSelection();
        void selectionStarted(Long id, boolean automatic);
        void viewport(Crop crop);
        void publish(DisplaySelection selection);
        void unconfirmed(boolean mayHaveChanged);
        void recoverUnconfirmed();
    }

    private final RemoteDisplayNavigation navigation = new RemoteDisplayNavigation();
    private final SessionDisplayAdvice advice = new SessionDisplayAdvice();
    private final RemoteSession session;
    private final Host host;
    private final DisplaySwitchDeadline deadline;
    private final LongSupplier clock;
    private DisplaySwitchCommand command;
    private long nextCommand, lastApplied;
    private boolean initialPending, initialize, waitingForBaseline;

    SessionDisplayController(RemoteSession session, Host host, SessionService.DelayScheduler delays, LongSupplier clock) {
        this.session = session;
        this.host = host;
        deadline = new DisplaySwitchDeadline(delays, clock);
        this.clock = clock;
    }

    void initialize(boolean enabled) {
        initialize = enabled;
        selectInitial();
    }
    void newSession() { navigation.newSession(); }
    boolean pending() { return navigation.pending() || navigation.unconfirmed(); }
    DisplaySelection snapshot() { return navigation.snapshot(); }

    void newTransport() {
        if (command != null) command.cancelQueued();
        retireCommand();
        navigation.newTransport();
        advice.cancel();
        lastApplied = 0;
        initialPending = true;
    }

    boolean step(int direction) {
        Target target = navigation.step(direction);
        return target != null && request(target, false);
    }

    boolean crop(Crop crop) {
        if (!host.connected() || pending() || !crop.fits(session.frameWidth(), session.frameHeight())) return false;
        select(Target.ALL, crop, true);
        return true;
    }

    boolean request(Target target, boolean automatic) {
        if (!admitted(target)) return false;
        if (navigation.pending()) {
            if (!automatic) navigation.queue(target);
            return !automatic;
        }
        if (!canSwitchOnServer()) return selectLocal(target);
        if (navigation.observed(target, host.generation()) && host.synchronizedOutput()) {
            select(target, null, !automatic);
            return true;
        }
        return startSwitch(target, automatic);
    }

    RemoteDisplayAdvice advice(boolean pressured, boolean stable) {
        return advice.offerWhenReady(host, session, snapshot(), pressured, stable);
    }

    boolean acceptAdvice(RemoteDisplayAdvice expected, RemoteDisplayAdvice current) {
        return advice.accept(expected, current, snapshot(), target -> request(target, false));
    }

    private boolean admitted(Target target) {
        return host.connected() && navigation.valid(target) && !navigation.unconfirmed()
                && !session.resolution().phase().pending();
    }

    private boolean canSwitchOnServer() {
        return navigation.serverSelection() && session.canSwitch();
    }

    private boolean selectLocal(Target target) {
        RemoteDisplay screen = navigation.find(target.displayId());
        Crop crop = screen == null ? null : new Crop(screen.x, screen.y, screen.width, screen.height);
        if (crop != null && (!crop.fits(session.frameWidth(), session.frameHeight()) || !host.synchronizedOutput()))
            return false;
        select(target, crop, true);
        return true;
    }

    private boolean startSwitch(Target target, boolean automatic) {
        if (automatic && !host.automaticAllowed()) return false;
        if (!automatic) host.prepareManualSelection();
        var next = new DisplaySwitchCommand(host.identity(++nextCommand), target.displayId(), clock.getAsLong());
        session.releaseInput();
        if (!session.submitDisplaySwitch(next)) return false;
        advice.cancel();
        command = next;
        navigation.begin(target, next.identity().frame().frameGeneration());
        initialPending = false;
        host.selectionStarted(target.displayId(), automatic);
        deadline.watch(next, this::failSwitch);
        publish();
        return true;
    }

    void layouts(List<RemoteDisplay> displays, boolean canSwitch) {
        navigation.layout(displays, canSwitch);
        var selection = snapshot();
        if (selection.pending() != null && !navigation.valid(selection.pending())) abandonTarget();
        if (!pending() && !navigation.valid(selection.selected())) select(Target.ALL, null, false);
        selectInitial();
        publish();
    }

    void observe(long generation, Long active) {
        if (navigation.observe(new Target(active), generation) && mayHaveSent() && !waitingForBaseline) {
            waitingForBaseline = true;
            deadline.arm(BASELINE_TIMEOUT_MS, () -> failSwitch(true));
        }
    }

    void baselineApplied(long generation) {
        lastApplied = generation;
        if (navigation.confirmedBy(generation) && mayHaveSent()) {
            Target queued = navigation.complete(generation);
            retireCommand();
            apply();
            if (queued != null && !queued.equals(snapshot().selected())) request(queued, false);
        } else if (navigation.reconcile(generation, !initialPending)) {
            deadline.stop();
            advice.cancel();
            apply();
        } else {
            selectInitial();
        }
        Crop crop = navigation.crop();
        if (!pending() && crop != null && !crop.fits(session.frameWidth(), session.frameHeight()))
            select(Target.ALL, null, false);
    }

    private void selectInitial() {
        if (!initialize || !initialPending || !host.connected() || !navigation.hasScreens()) return;
        Target target = navigation.initialTarget();
        if (target != null && canSwitchOnServer()) {
            // Apple may only supply a complete baseline after the server selects one display.
            if (!navigation.observed(target, host.generation()) || host.synchronizedOutput()) request(target, false);
        } else if (host.synchronizedOutput()) {
            if (target == null) select(new Target(snapshot().screens().get(0).id), null, false);
            else if (navigation.crop() == null && request(target, false)) {
                initialPending = host.serverPush() && target.displayId() != null;
            }
        }
    }

    private void select(Target target, Crop crop, boolean remember) {
        initialPending = false;
        navigation.select(target, crop, remember);
        apply();
    }

    private void apply() {
        session.releaseInput();
        host.viewport(navigation.crop());
        publish();
    }

    private void publish() { host.publish(snapshot()); }

    void outputChanged() {
        if (command != null && command.cancelQueued()) failSwitch(false);
    }

    private void abandonTarget() {
        command.cancelQueued();
        failSwitch(mayHaveSent());
    }

    private boolean mayHaveSent() {
        return command != null && command.mayHaveReachedServer();
    }

    private void failSwitch(boolean mayHaveChanged) {
        retireCommand();
        if (mayHaveChanged) {
            navigation.fail();
            if (host.synchronizedOutput() && navigation.reconcile(lastApplied, false)) apply();
            else deadline.arm(BASELINE_TIMEOUT_MS, host::recoverUnconfirmed);
        } else {
            navigation.cancel();
        }
        host.unconfirmed(mayHaveChanged);
        publish();
    }

    private void retireCommand() {
        deadline.stop();
        command = null;
        waitingForBaseline = false;
    }

}
