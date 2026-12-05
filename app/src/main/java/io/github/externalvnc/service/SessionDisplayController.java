package io.github.externalvnc.service;

import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Crop;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.domain.RemoteDisplayNavigation;
import io.github.externalvnc.domain.RemoteSession;
import java.util.List;

/** Serializes remote selection on the owning session's UI dispatcher. */
final class SessionDisplayController {
    interface Host {
        boolean connected();
        boolean synchronizedOutput();
        boolean serverPush();
        boolean automaticAllowed();
        long generation();
        void prepareManualSelection();
        void selectionStarted(Long id, boolean automatic);
        void viewport(Crop crop);
        void publish(DisplaySelection selection);
        void unconfirmed();
    }

    private final RemoteDisplayNavigation navigation = new RemoteDisplayNavigation();
    private final RemoteSession session;
    private final Host host;
    private final SessionService.DelayScheduler delays;
    private Runnable cancelDeadline;
    private long deadlineToken;
    private boolean initialPending, initialize;

    SessionDisplayController(RemoteSession session, Host host, SessionService.DelayScheduler delays) {
        this.session = session;
        this.host = host;
        this.delays = delays;
    }

    void initialize(boolean enabled) {
        initialize = enabled;
        selectInitial();
    }
    void newSession() { navigation.newSession(); }
    boolean pending() { return navigation.pending(); }
    DisplaySelection snapshot() { return navigation.snapshot(); }

    void newTransport() {
        stopDeadline();
        navigation.newTransport();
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
        if (pending()) {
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

    private boolean admitted(Target target) {
        return host.connected() && navigation.valid(target) && !session.resolution().phase().pending();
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
        long generation = host.generation();
        session.releaseInput();
        if (!session.selectDisplay(target.displayId())) return false;
        navigation.begin(target, generation);
        initialPending = false;
        armDeadline(8_000);
        host.selectionStarted(target.displayId(), automatic);
        publish();
        return true;
    }

    void layouts(List<RemoteDisplay> displays, boolean canSwitch) {
        navigation.layout(displays, canSwitch);
        var selection = snapshot();
        if (selection.pending() != null && !navigation.valid(selection.pending())) failSwitch();
        if (!navigation.valid(selection.selected())) select(Target.ALL, null, false);
        selectInitial();
        publish();
    }

    void observe(long generation, Long active) {
        if (navigation.observe(new Target(active), generation)) armDeadline(60_000);
    }

    void baselineApplied(long generation) {
        if (navigation.confirmedBy(generation)) {
            Target queued = navigation.complete(generation);
            stopDeadline();
            apply();
            if (queued != null && !queued.equals(snapshot().selected())) request(queued, false);
        } else {
            selectInitial();
        }
        Crop crop = navigation.crop();
        if (crop != null && !crop.fits(session.frameWidth(), session.frameHeight())) select(Target.ALL, null, false);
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

    private void failSwitch() {
        stopDeadline();
        navigation.fail();
        host.unconfirmed();
        publish();
    }

    private void armDeadline(long delayMillis) {
        stopDeadline();
        long token = deadlineToken;
        cancelDeadline = delays.schedule(delayMillis, () -> {
            if (token == deadlineToken && pending()) failSwitch();
        });
    }

    private void stopDeadline() {
        ++deadlineToken;
        if (cancelDeadline != null) cancelDeadline.run();
        cancelDeadline = null;
    }
}
