package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSwipe;
import io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Kind;
import io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Work;

/** Called under the client input lock. Each queued write captures the pointer state at enqueue time. */
final class RfbPointerInput {
    private final RfbInputWire wire;
    private float remainderX, remainderY;

    RfbPointerInput(RfbInputWire wire) { this.wire = wire; }

    int accumulateX(float dx) {
        remainderX += dx;
        int whole = Math.round(remainderX);
        remainderX -= whole;
        return whole;
    }

    int accumulateY(float dy) {
        remainderY += dy;
        int whole = Math.round(remainderY);
        remainderY -= whole;
        return whole;
    }

    void reset() { remainderX = remainderY = 0; }

    Work buttons(int x, int y, int previous, int buttons) {
        boolean changed = previous != buttons;
        return pointer(Kind.INPUT, x, y, buttons, changed, changed ? InputKind.BUTTON : InputKind.NONE);
    }

    Work move(int x, int y, int buttons) {
        boolean dragging = buttons != 0;
        return pointer(Kind.MOVE, x, y, buttons, dragging, dragging ? InputKind.DRAG : InputKind.NONE);
    }

    private Work pointer(Kind kind, int x, int y, int buttons, boolean meaningful, InputKind inputKind) {
        return new Work(kind, x, y, buttons, 0, 1, meaningful, inputKind,
                ignored -> wire.pointer(x, y, buttons));
    }

    Work click(int x, int y, int buttons, int button) {
        return new Work(Kind.INPUT, x, y, buttons, 0, 1, true, InputKind.CLICK,
                ignored -> wire.pulses(x, y, buttons, button, 1));
    }

    Work scroll(Kind kind, int x, int y, int buttons, boolean up, int count) {
        int wheel = up ? 8 : 16;
        return new Work(kind, x, y, buttons, wheel, count, true,
                kind == Kind.TOUCHPAD_WHEEL ? InputKind.TOUCHPAD_WHEEL : InputKind.WHEEL,
                merged -> wire.pulses(x, y, buttons, wheel, merged));
    }

    Work swipe(TrackpadSwipe swipe, boolean appleServer) {
        if (!appleServer || swipe == null) return null;
        return new Work(Kind.INPUT, 0, 0, 0, 0, 1, true, InputKind.KEY,
                ignored -> wire.swipe(swipe));
    }

    Work horizontal(int x, int y, boolean left, int count, boolean appleServer) {
        if (!appleServer || count <= 0) return null;
        // Distinct merge keys keep Shift+wheel separate from unmodified vertical scroll.
        return new Work(Kind.TOUCHPAD_WHEEL, x, y, 0, left ? 32 : 64, count, true,
                InputKind.TOUCHPAD_WHEEL, merged -> wire.horizontal(x, y, left, merged));
    }

    Work pinchZoom(int x, int y, boolean zoomIn, TrackpadPinchAction action, boolean appleServer) {
        if (action == null || action == TrackpadPinchAction.NONE) return null;
        if (action == TrackpadPinchAction.COMMAND_ZOOM && !appleServer) return null;
        return new Work(Kind.INPUT, x, y, 0, 0, 1, true, InputKind.KEY,
                ignored -> wire.pinchZoom(x, y, zoomIn, action));
    }
}
