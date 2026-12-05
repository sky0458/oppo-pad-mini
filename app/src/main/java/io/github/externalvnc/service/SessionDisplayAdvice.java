package io.github.externalvnc.service;

import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RemoteDisplayAdvice;
import io.github.externalvnc.domain.RemoteSession;
import java.util.Comparator;
import java.util.function.Predicate;

/** Tracks the original screen only after the user accepts a lower-pixel display. */
final class SessionDisplayAdvice {
    private static final double MAX_RECOMMENDED_AREA_RATIO = .65;
    private RemoteDisplay original;
    private Target suggested;

    RemoteDisplayAdvice offerWhenReady(SessionDisplayController.Host host, RemoteSession session,
                                       DisplaySelection selection, boolean pressured, boolean stable) {
        if (!host.connected() || !host.synchronizedOutput()) return null;
        return offer(selection, host.identity(0), session.frameWidth(), session.frameHeight(), pressured, stable);
    }

    RemoteDisplayAdvice offer(DisplaySelection selection, OperationIdentity identity, int width, int height,
                              boolean sustainedNetworkPressure, boolean stable) {
        if (!selection.selectedOnServer() || selection.pending() != null) return null;
        long area = (long) width * height;
        if (area <= 0) return null;
        boolean restore = stable && original != null && selection.selected().equals(suggested);
        RemoteDisplay candidate = restore ? find(selection, original.id)
                : sustainedNetworkPressure ? smallerDisplay(selection, area) : null;
        return candidate == null ? null : new RemoteDisplayAdvice(identity.session(),
                identity.frame().frameGeneration(), selection.selected(), candidate, width, height, restore);
    }

    void accepted(RemoteDisplayAdvice offer, DisplaySelection selection) {
        original = offer.restore() ? null : find(selection, offer.current().displayId());
        suggested = new Target(offer.target().id);
    }

    boolean accept(RemoteDisplayAdvice expected, RemoteDisplayAdvice current, DisplaySelection selection,
                   Predicate<Target> select) {
        if (expected == null || !expected.equals(current) || !select.test(new Target(expected.target().id))) {
            return false;
        }
        accepted(expected, selection);
        return true;
    }

    void cancel() {
        original = null;
        suggested = null;
    }

    private static RemoteDisplay smallerDisplay(DisplaySelection selection, long area) {
        return selection.screens().stream()
                .filter(display -> !new Target(display.id).equals(selection.selected()))
                .filter(display -> pixels(display) <= MAX_RECOMMENDED_AREA_RATIO * area)
                .min(Comparator.comparingLong(SessionDisplayAdvice::pixels)).orElse(null);
    }

    private static RemoteDisplay find(DisplaySelection selection, Long id) {
        return selection.screens().stream().filter(display -> java.util.Objects.equals(id, display.id))
                .findFirst().orElse(null);
    }

    private static long pixels(RemoteDisplay display) { return (long) display.width * display.height; }
}
