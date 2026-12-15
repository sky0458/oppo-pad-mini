package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.repo.manager.rdp.RdpKeys.Packet;
import java.util.function.BooleanSupplier;

/** Fairly interleaves ordered input and protocol reads on the single native owner. */
final class RdpWirePump {
    private static final int INPUT_BATCHES_PER_TURN = 64;

    interface Bridge {
        boolean send(long handle, Packet packet);
        void wake(long handle);
        int await(long handle);
    }

    static final Bridge NATIVE = new Bridge() {
        @Override public boolean send(long handle, Packet packet) {
            return RdpNativeBridge.nativeInput(handle, packet.kind(), packet.code(), packet.x(), packet.y());
        }

        @Override public void wake(long handle) { RdpNativeBridge.nativeWake(handle); }

        @Override public int await(long handle) { return RdpNativeBridge.nativeAwait(handle); }
    };

    private final long handle;
    private final RdpInputs input;
    private final BooleanSupplier closing;
    private final Runnable frameAvailable;
    private final Bridge bridge;

    RdpWirePump(long handle, RdpInputs input, BooleanSupplier closing, Runnable frameAvailable, Bridge bridge) {
        this.handle = handle;
        this.input = input;
        this.closing = closing;
        this.frameAvailable = frameAvailable;
        this.bridge = bridge;
    }

    void run() {
        while (drain()) {
            int result = bridge.await(handle);
            if (result < 0) {
                if (!closing.getAsBoolean()) throw RdpFailures.receive(result);
                return;
            }
            if (result > 0) frameAvailable.run();
        }
        if (!closing.getAsBoolean()) throw new BusinessException(Code.CONNECTION_FAILED);
    }

    private boolean drain() {
        for (int jobs = 0; jobs < INPUT_BATCHES_PER_TURN; jobs++) {
            var batch = input.poll();
            if (batch == null) return !closing.getAsBoolean();
            for (Packet packet : batch.packets()) {
                if (!bridge.send(handle, packet)) return false;
            }
            if (batch.close()) return false;
        }
        if (input.pending() > 0) bridge.wake(handle);
        return true;
    }
}
