package io.github.externalvnc.domain;

import static org.junit.Assert.*;

import io.github.externalvnc.common.DisplaySelection.Crop;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.RemoteDisplay;
import java.util.List;
import org.junit.Test;

public class RemoteDisplayNavigationTest {
    private static final RemoteDisplay LEFT = new RemoteDisplay(11, 0, 0, 1920, 1080, false);
    private static final RemoteDisplay RIGHT = new RemoteDisplay(22, 1920, 0, 1920, 1080, true);
    private static final RemoteDisplay THIRD = new RemoteDisplay(33, 3840, 0, 1920, 1080, false);
    private static final Target FIRST = new Target(LEFT.id), SECOND = new Target(RIGHT.id), LAST = new Target(THIRD.id);

    @Test public void keepsOrderExcludesAllAndWrapsUsingNewestPendingTarget() {
        var navigation = new RemoteDisplayNavigation();
        navigation.newSession();
        assertNull(navigation.initialTarget());
        assertNull(navigation.step(1));
        navigation.layout(List.of(LEFT, RIGHT, THIRD, LEFT,
                new RemoteDisplay(44, 0, 0, 0, 1080, false), new RemoteDisplay(55, 0, 0, 1, 0, false)), true);
        assertEquals(List.of(LEFT, RIGHT, THIRD), navigation.snapshot().screens());
        assertEquals(FIRST, navigation.initialTarget());
        assertEquals(FIRST, navigation.step(1));
        assertEquals(LAST, navigation.step(-1));
        assertNull(navigation.step(0));
        navigation.begin(FIRST, 3);
        assertTrue(navigation.pending());
        assertEquals(SECOND, navigation.step(1));
        navigation.queue(SECOND);
        assertEquals(LAST, navigation.step(1));
        navigation.queue(LAST);
        assertEquals(FIRST, navigation.step(1));
        navigation.layout(List.of(THIRD, RIGHT, LEFT), true);
        assertEquals(List.of(LEFT, RIGHT, THIRD), navigation.snapshot().screens());
        navigation.layout(List.of(THIRD), true);
        assertFalse(navigation.valid(FIRST));
        assertTrue(navigation.valid(Target.ALL));
        navigation.select(LAST, null, true);
        assertNull(navigation.step(-1));
    }

    @Test public void sameSizeTargetsRequireIdentityNewGenerationAndTrustedApply() {
        var navigation = new RemoteDisplayNavigation();
        navigation.layout(List.of(LEFT, RIGHT, THIRD), true);
        navigation.observe(FIRST, 10);
        assertTrue(navigation.observed(FIRST, 10));
        assertFalse(navigation.observed(FIRST, 9));
        assertFalse(navigation.observed(SECOND, 10));
        navigation.select(FIRST, null, true);
        navigation.begin(SECOND, 10);
        navigation.queue(LAST);
        assertFalse(navigation.observe(FIRST, 11));
        assertFalse(navigation.observe(SECOND, 10));
        assertNull(navigation.complete(10));
        assertTrue(navigation.observe(SECOND, 11));
        assertFalse(navigation.observe(SECOND, 11));
        assertFalse(navigation.confirmedBy(10));
        assertTrue(navigation.confirmedBy(11));
        assertEquals(LAST, navigation.complete(11));
        assertEquals(SECOND, navigation.snapshot().selected());
        assertFalse(navigation.pending());

        navigation.begin(LAST, 11);
        assertTrue(navigation.observe(LAST, 12));
        assertFalse(navigation.observe(FIRST, 13));
        assertFalse(navigation.confirmedBy(12));
        navigation.fail();
        assertTrue(navigation.snapshot().unconfirmed());
        assertFalse(navigation.pending());
        navigation.newTransport();
        navigation.layout(List.of(RIGHT, LEFT), false);
        assertEquals(SECOND, navigation.initialTarget());
        assertEquals(Target.ALL, navigation.snapshot().selected());
        assertFalse(navigation.snapshot().unconfirmed());
        navigation.layout(List.of(LEFT, THIRD), false);
        assertEquals(FIRST, navigation.initialTarget());
        navigation.layout(List.of(LEFT), false);
        assertNull(navigation.initialTarget());
    }

    @Test public void explicitAllAndLocalCropStayDistinctFromServerSelection() {
        var navigation = new RemoteDisplayNavigation();
        var crop = new Crop(1920, 0, 1920, 1080);
        navigation.layout(List.of(LEFT, RIGHT), false);
        navigation.select(SECOND, crop, false);
        assertEquals(crop, navigation.snapshot().crop());
        assertEquals(FIRST, navigation.initialTarget());
        navigation.select(Target.ALL, null, true);
        assertEquals(Target.ALL, navigation.initialTarget());
        assertNull(navigation.snapshot().crop());
    }
}
