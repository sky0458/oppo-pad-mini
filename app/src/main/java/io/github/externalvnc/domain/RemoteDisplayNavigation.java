package io.github.externalvnc.domain;

import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Crop;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.RemoteDisplay;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Stable screen order and the current transport's selection evidence. */
public final class RemoteDisplayNavigation {
    private List<RemoteDisplay> screens = List.of();
    private List<Long> order = List.of();
    private Target preferred, selected = Target.ALL, pending, queued, observed;
    private Crop crop;
    private boolean serverSelection, unconfirmed, requireNewTransport;
    private long submittedGeneration, evidenceGeneration, observedGeneration, uncertainGeneration;

    public DisplaySelection snapshot() {
        return new DisplaySelection(screens, serverSelection, selected, crop, pending, unconfirmed,
                serverSelection && crop == null && selected.equals(observed) && !unconfirmed);
    }

    public boolean hasScreens() { return !screens.isEmpty(); }
    public boolean serverSelection() { return serverSelection; }
    public Crop crop() { return crop; }

    public void newSession() {
        preferred = null;
        order = List.of();
        newTransport();
    }

    public void newTransport() {
        screens = List.of();
        selected = Target.ALL;
        observed = null;
        observedGeneration = 0;
        crop = null;
        serverSelection = false;
        unconfirmed = false;
        requireNewTransport = false;
        clearPending();
    }

    public void layout(List<RemoteDisplay> next, boolean canSwitch) {
        Map<Long, RemoteDisplay> reported = new LinkedHashMap<>();
        for (RemoteDisplay display : next) {
            if (display.width > 0 && display.height > 0) reported.putIfAbsent(display.id, display);
        }
        List<RemoteDisplay> ordered = new ArrayList<>();
        for (long id : order) {
            RemoteDisplay display = reported.remove(id);
            if (display != null) ordered.add(display);
        }
        ordered.addAll(reported.values());
        screens = List.copyOf(ordered);
        order = screens.stream().map(screen -> screen.id).collect(Collectors.toList());
        serverSelection = canSwitch;
    }

    public boolean valid(Target target) {
        return target.displayId() == null || find(target.displayId()) != null;
    }

    public RemoteDisplay find(Long id) {
        for (RemoteDisplay screen : screens) {
            if (Objects.equals(screen.id, id)) return screen;
        }
        return null;
    }

    public Target initialTarget() {
        if (!hasScreens()) return null;
        if (preferred != null && valid(preferred)) return preferred;
        return screens.size() > 1 ? new Target(screens.get(0).id) : null;
    }

    public Target step(int direction) {
        if (screens.isEmpty() || direction == 0) return null;
        Target base = queued != null ? queued : pending != null ? pending : selected;
        int index = base.displayId() == null ? -1 : order.indexOf(base.displayId());
        if (screens.size() == 1 && index == 0) return null;
        int next = index < 0 ? (direction > 0 ? 0 : screens.size() - 1)
                : Math.floorMod(index + Integer.signum(direction), screens.size());
        return new Target(screens.get(next).id);
    }

    public boolean pending() { return pending != null; }
    public boolean unconfirmed() { return unconfirmed; }

    public boolean observed(Target target, long generation) {
        return target.equals(observed) && generation == observedGeneration;
    }

    public void begin(Target target, long generation) {
        pending = target;
        submittedGeneration = generation;
        evidenceGeneration = 0;
        unconfirmed = false;
    }

    public void queue(Target target) { queued = target; }

    public boolean observe(Target target, long generation) {
        observed = target;
        observedGeneration = generation;
        if (pending == null || generation <= submittedGeneration || !pending.equals(target)) {
            if (pending != null && generation >= evidenceGeneration) evidenceGeneration = 0;
            return false;
        }
        if (evidenceGeneration == generation) return false;
        evidenceGeneration = generation;
        return true;
    }

    public boolean confirmedBy(long generation) {
        return awaitingBaseline() && generation == evidenceGeneration;
    }

    public boolean awaitingBaseline() { return pending != null && evidenceGeneration > submittedGeneration; }

    public Target complete(long generation) {
        if (!confirmedBy(generation)) return null;
        Target next = pending.equals(queued) ? null : queued;
        select(pending, null, true);
        clearPending();
        return next;
    }

    public void select(Target target, Crop viewport, boolean remember) {
        selected = target;
        crop = viewport;
        unconfirmed = false;
        if (remember) preferred = target;
    }

    public void fail() {
        fail(true);
    }

    public void fail(boolean safelySent) {
        uncertainGeneration = submittedGeneration;
        cancel();
        unconfirmed = true;
        requireNewTransport = !safelySent;
    }

    public void cancel() { clearPending(); }

    public boolean reconcile(long generation, boolean followServer) {
        if (requireNewTransport || observed == null || generation != observedGeneration || !valid(observed)) return false;
        if (unconfirmed ? generation <= uncertainGeneration
                : !followServer || !serverSelection || pending != null || crop != null || selected.equals(observed)) {
            return false;
        }
        select(observed, null, false);
        return true;
    }

    private void clearPending() {
        pending = queued = null;
        evidenceGeneration = 0;
        submittedGeneration = 0;
    }
}
