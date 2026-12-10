package io.github.externalvnc.service;

import static org.junit.Assert.*;

import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RemoteDisplay;
import java.util.List;
import org.junit.Test;

public class SessionDisplayAdviceTest {
    private static final RemoteDisplay FIRST = new RemoteDisplay(1, 0, 0, 3840, 2160, true);
    private static final RemoteDisplay SMALL = new RemoteDisplay(2, 3840, 0, 900, 1440, false);
    private static final RemoteDisplay SAME_SIZE = new RemoteDisplay(3, 0, 0, 3840, 2160, false);
    private static final OperationIdentity SCOPE = OperationIdentity.of(1, 2, 3, 4, 5, 0,
            OperationIdentity.OperationType.DISPLAY_SCOPE_SWITCH);

    @Test public void onlyTrustedServerLayoutCanRecommendAnotherDisplay() {
        var advice = new SessionDisplayAdvice();
        var choice = selected(FIRST, null, true);
        assertNull(advice.offer(choice, SCOPE, 3840, 2160, false, false));
        assertNull(advice.offer(selected(FIRST, new Target(SMALL.id), true), SCOPE, 3840, 2160, true, false));
        assertNull(advice.offer(selected(FIRST, null, false), SCOPE, 3840, 2160, true, false));
        assertNull(advice.offer(choice, SCOPE, 0, 2160, true, false));
        assertNull(advice.offer(selected(SMALL, null, true), SCOPE, 900, 1440, true, false));
        var offer = advice.offer(choice, SCOPE, 3840, 2160, true, false);
        assertEquals(SMALL, offer.target());
        assertEquals(SCOPE.session(), offer.session());
        assertEquals(84.375, offer.pixelReductionPercent(), .001);
        assertFalse(offer.restore());
    }

    @Test public void restorationIsAnOfferAfterTheAcceptedDisplayAndStability() {
        var advice = new SessionDisplayAdvice();
        var original = selected(FIRST, null, true);
        var smaller = selected(SMALL, null, true);
        advice.accepted(advice.offer(original, SCOPE, 3840, 2160, true, false), original);
        assertNull(advice.offer(original, SCOPE, 3840, 2160, false, true));
        assertNull(advice.offer(smaller, SCOPE, 900, 1440, false, false));
        var restore = advice.offer(smaller, SCOPE, 900, 1440, false, true);
        assertTrue(restore.restore());
        assertEquals(FIRST, restore.target());
        advice.accepted(restore, smaller);
        assertNull(advice.offer(smaller, SCOPE, 900, 1440, false, true));
        advice.cancel();
        assertNull(advice.offer(smaller, SCOPE, 900, 1440, false, true));
    }

    private static DisplaySelection selected(RemoteDisplay screen, Target pending, boolean verified) {
        return new DisplaySelection(List.of(FIRST, SMALL, SAME_SIZE), true, new Target(screen.id),
                null, pending, false, verified);
    }
}
