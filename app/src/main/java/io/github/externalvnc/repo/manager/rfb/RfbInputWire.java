package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.TrackpadPinchAction;
import io.github.externalvnc.common.TrackpadSwipe;

import io.github.externalvnc.common.InputDiagnostics;
import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Kind;
import io.github.externalvnc.repo.manager.rfb.OutboundScheduler.Work;
import io.github.externalvnc.common.SessionMetrics;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** Writer-owned RFB input encoding and successfully flushed held state. */
final class RfbInputWire {
    private static final int POINTER_BYTES = 6;
    private static final int PULSE_BYTES = 2 * POINTER_BYTES;
    // Exclusively owned by the single outbound writer. Never exposed or retained by callers.
    private final byte[] packet = new byte[16 + OutboundScheduler.WHEEL_BATCH * PULSE_BYTES];
    private final Supplier<DataOutputStream> stream;
    private final SessionMetrics metrics;
    private final InputDiagnostics interaction;
    private final Set<Integer> keys = new LinkedHashSet<>();
    private int buttons;
    private volatile boolean held;

    RfbInputWire(Supplier<DataOutputStream> stream, SessionMetrics metrics) {
        this.stream = stream;
        this.metrics = metrics;
        interaction = metrics.interaction();
    }

    boolean held() { return held; }

    void started(long waitNs) {
        metrics.inputStarted(waitNs);
        interaction.timing(InputDiagnostics.Stage.WRITER_WAIT, waitNs);
    }

    void sent(long writeNs, int wheelSteps) {
        metrics.inputSent(writeNs);
        interaction.timing(InputDiagnostics.Stage.WRITE, writeNs);
        if (wheelSteps > 0) interaction.count(InputDiagnostics.Event.WHEEL_SENT, wheelSteps);
    }

    private void pointerPacket(int at, int x, int y, int mask) {
        packet[at] = 5;
        packet[at + 1] = (byte) mask;
        packet[at + 2] = (byte) (x >>> 8);
        packet[at + 3] = (byte) x;
        packet[at + 4] = (byte) (y >>> 8);
        packet[at + 5] = (byte) y;
    }

    void pointer(int x, int y, int mask) throws IOException {
        DataOutputStream out = stream.get();
        pointerPacket(0, x, y, mask);
        out.write(packet, 0, POINTER_BYTES);
        flush(out);
        buttons = mask;
        updateHeld();
    }

    void pulses(int x, int y, int mask, int pulse, int count) throws IOException {
        DataOutputStream out = stream.get();
        // All pulses in one work item use identical coordinates and masks.
        // Encode once, then duplicate the fixed 12-byte pair into the bounded buffer.
        // The scheduler normally passes at most WHEEL_BATCH; larger callers still
        // retain exact wire order and one final flush without allocating.
        pointerPacket(0, x, y, mask | pulse);
        pointerPacket(POINTER_BYTES, x, y, mask);
        int prepared = Math.min(count, OutboundScheduler.WHEEL_BATCH);
        for (int index = 1; index < prepared; index++) {
            System.arraycopy(packet, 0, packet, index * PULSE_BYTES, PULSE_BYTES);
        }
        for (int remaining = count; remaining > 0; remaining -= prepared) {
            out.write(packet, 0, Math.min(remaining, prepared) * PULSE_BYTES);
        }
        flush(out);
    }

    Work keyWork(int keysym, boolean pressed, boolean pulse, Runnable loginRearm) {
        return new Work(Kind.INPUT, 0, 0, 0, 0, 1, true, InputKind.KEY, ignored -> {
            key(keysym, pressed, pulse);
            if (!pressed && keysym == 0xff0d) loginRearm.run();
        });
    }

    Work releaseWork(int x, int y, int mask, List<Integer> heldKeys, Runnable close) {
        return new Work(close == null ? Kind.CONTROL : Kind.CLEANUP, x, y, mask, 0, 1, false, ignored -> {
            if (mask != 0) pointer(x, y, 0);
            for (int key : heldKeys) key(key, false);
            if (close != null) close.run();
        });
    }

    void key(int keysym, boolean pressed) throws IOException {
        key(keysym, pressed, false);
    }

    /** Apple servers may treat duplicate downs as held state, not auto-repeat.
     * A real repeated down becomes one ordered up/down pair; never release modifiers. */
    void key(int keysym, boolean pressed, boolean repeatPulse) throws IOException {
        DataOutputStream out = stream.get();
        boolean pulse = repeatPulse && pressed && keys.contains(keysym);
        if (pulse) keyPacket(0, keysym, false);
        keyPacket(pulse ? 8 : 0, keysym, pressed);
        out.write(packet, 0, pulse ? 16 : 8);
        flush(out);
        if (pressed) keys.add(keysym);
        else keys.remove(keysym);
        updateHeld();
    }

    /** A whole shortcut occupies one writer item. Never release a key held by the user. */
    void swipe(TrackpadSwipe swipe) throws IOException {
        if (held) return;
        int modifier = swipe == TrackpadSwipe.NAV_BACK || swipe == TrackpadSwipe.NAV_FORWARD ? 0xffeb : 0xffe3;
        int key = switch (swipe) {
            case NEXT_SPACE -> 0xff53;
            case PREVIOUS_SPACE -> 0xff51;
            case MISSION_CONTROL -> 0xff52;
            case APP_WINDOWS -> 0xff54;
            case NAV_BACK -> '[';
            case NAV_FORWARD -> ']';
        };
        keyPacket(0, modifier, true);
        keyPacket(8, key, true);
        keyPacket(16, key, false);
        keyPacket(24, modifier, false);
        DataOutputStream out = stream.get();
        out.write(packet, 0, 32);
        flush(out);
    }

    /** Single writer transaction for configured pinch zoom; leaves held keys untouched. */
    void pinchZoom(int x, int y, boolean zoomIn, TrackpadPinchAction action) throws IOException {
        if (held || action == null || action == TrackpadPinchAction.NONE) return;
        DataOutputStream out = stream.get();
        if (action == TrackpadPinchAction.COMMAND_ZOOM) {
            int key = zoomIn ? '=' : '-';
            keyPacket(0, 0xffeb, true);
            keyPacket(8, key, true);
            keyPacket(16, key, false);
            keyPacket(24, 0xffeb, false);
            out.write(packet, 0, 32);
        } else {
            keyPacket(0, 0xffe3, true);
            pointerPacket(8, x, y, zoomIn ? 8 : 16);
            pointerPacket(14, x, y, 0);
            keyPacket(20, 0xffe3, false);
            out.write(packet, 0, 28);
        }
        flush(out);
    }

    void horizontal(int x, int y, boolean left, int count) throws IOException {
        if (held || count <= 0 || count > OutboundScheduler.WHEEL_BATCH) return;
        DataOutputStream out = stream.get();
        keyPacket(0, 0xffe1, true);
        int offset = 8;
        for (int i = 0; i < count; i++) {
            pointerPacket(offset, x, y, left ? 8 : 16);
            pointerPacket(offset + POINTER_BYTES, x, y, 0);
            offset += PULSE_BYTES;
        }
        keyPacket(offset, 0xffe1, false);
        out.write(packet, 0, offset + 8);
        flush(out);
    }

    private void keyPacket(int at, int keysym, boolean pressed) {
        packet[at] = 4;
        packet[at + 1] = (byte) (pressed ? 1 : 0);
        packet[at + 2] = 0;
        packet[at + 3] = 0;
        packet[at + 4] = (byte) (keysym >>> 24);
        packet[at + 5] = (byte) (keysym >>> 16);
        packet[at + 6] = (byte) (keysym >>> 8);
        packet[at + 7] = (byte) keysym;
    }

    private void updateHeld() { held = buttons != 0 || !keys.isEmpty(); }

    private void flush(DataOutputStream out) throws IOException {
        long start = System.nanoTime();
        out.flush();
        interaction.timing(InputDiagnostics.Stage.FLUSH, System.nanoTime() - start);
    }
}
