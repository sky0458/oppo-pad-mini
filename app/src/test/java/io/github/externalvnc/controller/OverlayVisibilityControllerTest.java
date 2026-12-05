package io.github.externalvnc.controller;

import static org.junit.Assert.*;
import static io.github.externalvnc.controller.OverlayVisibilityController.Hold.*;
import static io.github.externalvnc.controller.OverlayVisibilityController.Phase.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class OverlayVisibilityControllerTest {
    private final List<Runnable> callbacks = new ArrayList<>();
    private final List<Runnable> animations = new ArrayList<>();
    private int cancelled;
    private final OverlayVisibilityController controller = new OverlayVisibilityController((delay, task) -> {
        assertEquals(5_000, delay);
        callbacks.add(task);
        return () -> cancelled++;
    }, (opening, completion) -> animations.add(completion));

    @Test public void waitsForAnimationThenRenewsIdleOnInteraction() {
        assertEquals(COLLAPSED, controller.phase());
        controller.setOpen(false);
        controller.setOpen(true);
        controller.setOpen(true);
        assertEquals(EXPANDING, controller.phase());
        assertTrue(controller.openOrOpening());
        assertTrue(callbacks.isEmpty());
        animations.get(0).run();
        assertEquals(EXPANDED, controller.phase());
        controller.interacted();
        assertEquals(1, cancelled);
        callbacks.get(0).run(); // Cancelled work still arriving from the dispatcher.
        assertEquals(EXPANDED, controller.phase());
        callbacks.get(1).run();
        assertEquals(COLLAPSING, controller.phase());
        animations.get(1).run();
        assertEquals(COLLAPSED, controller.phase());
        assertFalse(controller.openOrOpening());
    }

    @Test public void allInteractionsMustFinishBeforeIdleRestarts() {
        controller.setOpen(true);
        controller.hold(TOUCH, true);
        animations.get(0).run();
        controller.hold(WINDOW, true);
        controller.hold(ACCESSIBILITY, true);
        controller.hold(TOUCH, false);
        assertTrue(callbacks.isEmpty());
        controller.hold(WINDOW, false);
        assertTrue(callbacks.isEmpty());
        controller.hold(ACCESSIBILITY, false);
        assertEquals(1, callbacks.size());
        controller.hold(ACCESSIBILITY, false);
        assertEquals(1, callbacks.size());
    }

    @Test public void rapidReversalAndDestructionInvalidateAnimationsAndTimers() {
        controller.setOpen(true);
        controller.setOpen(false);
        controller.setOpen(true);
        animations.get(0).run();
        animations.get(1).run();
        assertEquals(EXPANDING, controller.phase());
        animations.get(2).run();
        assertEquals(EXPANDED, controller.phase());
        controller.reset();
        callbacks.get(0).run();
        assertEquals(COLLAPSED, controller.phase());
        controller.setOpen(true);
        controller.reset();
        animations.get(3).run();
        assertEquals(COLLAPSED, controller.phase());
    }

    @Test public void railDistinguishesTapDiagonalCancelAndOneVerticalDirection() {
        var rail = new DisplayRailGesture(8, 48);
        rail.begin(20, 100);
        assertFalse(rail.consume(22, 105, false));
        assertTrue(rail.consume(20, 85, false));
        assertEquals(0, rail.direction(20, 85));
        assertEquals(1, rail.direction(22, 51));
        assertEquals(-1, rail.direction(21, 149));
        assertEquals(0, rail.direction(64, 50));
        assertTrue(rail.consume(20, 100, true));
        assertEquals(0, rail.direction(20, 0));
        rail.begin(20, 100);
        assertEquals(1, rail.direction(20, 0));
    }
}
