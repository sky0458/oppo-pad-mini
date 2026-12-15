package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.repo.RemoteConnection;

/** Admits and translates app input without owning a socket, a Surface or authentication. */
abstract class RdpInputAdapter implements RemoteConnection {
    private record Crop(int x, int y, int width, int height) { }
    private Crop crop;
    final RdpInputs input = new RdpInputs(System::nanoTime);

    abstract boolean inputOpen();
    abstract void writerWake();
    abstract void pointerChanged(int x, int y);
    abstract void inputAccepted(InputKind kind);
    abstract void inputCongested();

    final synchronized void resetInputGeometry(int width, int height) {
        crop = null;
        input.resetGeometry(width, height);
        releaseInput();
    }

    @Override public synchronized void setPointerViewport(int x, int y, int width, int height) {
        var requestedCrop = new Crop(x, y, width, height);
        if (requestedCrop.equals(crop)) return;
        releaseInput();
        input.bounds(x, y, width, height);
        crop = requestedCrop;
    }

    @Override public synchronized InputResult sendAbsoluteMove(int x, int y) {
        return inputOpen() ? motion(input.move(x, y)) : InputResult.CLOSED;
    }

    @Override public synchronized InputResult sendRelativeMove(float x, float y) {
        return inputOpen() ? motion(input.relative(x, y)) : InputResult.CLOSED;
    }

    private InputResult motion(InputResult result) {
        if (result != InputResult.IGNORED) pointerChanged(input.x(), input.y());
        boolean dragging = input.dragging();
        return wake(result, dragging, dragging ? InputKind.DRAG : InputKind.NONE);
    }

    @Override public void resetPointerMotion() { input.resetMotion(); }

    @Override public synchronized InputResult setButtons(int mask) {
        return inputOpen() ? wake(input.buttons(mask), true, InputKind.BUTTON) : InputResult.CLOSED;
    }

    @Override public synchronized InputResult click(int button) {
        return inputOpen() ? wake(input.click(button), true, InputKind.CLICK) : InputResult.CLOSED;
    }

    @Override public synchronized InputResult scrollSteps(boolean up, int count) { return wheel(up, count, false, false); }
    @Override public synchronized InputResult touchpadScrollSteps(boolean up, int count) { return wheel(up, count, true, false); }
    @Override public synchronized InputResult horizontalScroll(boolean left, int count) { return wheel(!left, count, true, true); }

    private InputResult wheel(boolean direction, int count, boolean touch, boolean horizontal) {
        return inputOpen() ? wake(input.wheel(direction, count, touch, horizontal), false,
                touch ? InputKind.TOUCHPAD_WHEEL : InputKind.WHEEL) : InputResult.CLOSED;
    }

    @Override public void discardScroll(boolean touchpad) { input.discardWheels(touchpad); }

    @Override public synchronized InputResult sendKey(int keysym, boolean pressed) {
        return inputOpen() ? wake(input.key(keysym, pressed, false, false), true, InputKind.KEY) : InputResult.CLOSED;
    }

    @Override public synchronized InputResult sendHardwareKey(int keysym, boolean pressed, boolean repeat) {
        return inputOpen() ? wake(input.key(keysym, pressed, true, repeat), true, InputKind.KEY) : InputResult.CLOSED;
    }

    private InputResult wake(InputResult result, boolean semantic, InputKind kind) {
        if (result.accepted()) {
            inputAccepted(kind);
            writerWake();
        } else if (semantic && result == InputResult.REJECTED) {
            inputCongested();
        }
        return result;
    }

    @Override public synchronized void releaseInput() {
        if (!inputOpen()) return;
        if (input.release(false)) writerWake();
        else closeAfterInput();
    }

}
