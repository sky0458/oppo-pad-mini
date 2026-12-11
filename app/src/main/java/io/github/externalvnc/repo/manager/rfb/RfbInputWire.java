package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.InputDiagnostics;
import io.github.externalvnc.common.SessionMetrics;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

/** Writer-owned RFB input encoding and successfully flushed held state. */
final class RfbInputWire {
    private static final int POINTER_BYTES = 6;
    private static final int PULSE_BYTES = 2 * POINTER_BYTES;
    // Exclusively owned by the single outbound writer. Never exposed or retained by callers.
    private final byte[] packet = new byte[OutboundScheduler.WHEEL_BATCH * PULSE_BYTES];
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
