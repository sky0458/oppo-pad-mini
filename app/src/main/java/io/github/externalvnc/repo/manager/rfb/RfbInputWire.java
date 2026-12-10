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

    private static void pointerPacket(DataOutputStream out, int x, int y, int buttons) throws IOException {
        out.writeByte(5);
        out.writeByte(buttons);
        out.writeShort(x);
        out.writeShort(y);
    }

    void pointer(int x, int y, int mask) throws IOException {
        DataOutputStream out = stream.get();
        pointerPacket(out, x, y, mask);
        flush(out);
        buttons = mask;
        updateHeld();
    }

    void pulses(int x, int y, int mask, int pulse, int count) throws IOException {
        DataOutputStream out = stream.get();
        for (int index = 0; index < count; index++) {
            pointerPacket(out, x, y, mask | pulse);
            pointerPacket(out, x, y, mask);
        }
        flush(out);
    }

    void key(int keysym, boolean pressed) throws IOException {
        DataOutputStream out = stream.get();
        out.writeByte(4);
        out.writeByte(pressed ? 1 : 0);
        out.writeShort(0);
        out.writeInt(keysym);
        flush(out);
        if (pressed) keys.add(keysym);
        else keys.remove(keysym);
        updateHeld();
    }

    private void updateHeld() { held = buttons != 0 || !keys.isEmpty(); }

    private void flush(DataOutputStream out) throws IOException {
        long start = System.nanoTime();
        out.flush();
        interaction.timing(InputDiagnostics.Stage.FLUSH, System.nanoTime() - start);
    }
}
