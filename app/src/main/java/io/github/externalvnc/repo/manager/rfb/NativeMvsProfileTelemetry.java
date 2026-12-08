package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.NativeProfilingControl;
import io.github.externalvnc.repo.manager.rfb.codec.NativeWireSession;

/** Reader-owned; no additional thread, pixel allocation or per-tile JNI. */
final class NativeMvsProfileTelemetry {
    private static final String[] HEAD = {"schemaVersion", "profileEnabled", "profilePacketStride", "profileTileStride",
            "storeWrittenBytes", "storeCowBytes", "storeChangedBlocks", "profileEligiblePackets",
            "profileSelectedTiles", "profileSelectedPackets"};
    private static final String[] STAGES = {"fullPacket", "partialPacket", "quantPacket", "invalidPacket",
            "coeffDecode", "dctRender", "cacheLoad", "cacheInsert", "storeWrite", "storeCopy"};
    private final long epoch;
    private final long[] values = new long[40];
    private boolean enabled;

    NativeMvsProfileTelemetry(long epoch) { this.epoch = epoch; }

    void report(DesktopEvents listener, NativeWireSession wire, long generation, long now, boolean terminal) {
        boolean wanted = Boolean.getBoolean("externalvnc.native.mvsProfile")
                || NativeProfilingControl.active(listener.sessionIdentity(), now);
        if (!terminal && wanted != enabled && wire.setMvsProfiling(wanted)) enabled = wanted;
        boolean available = wire.mvsProfileStats(values);
        listener.onDiagnostic(LogLevel.INFO, "NATIVE_MVS_PROFILE", format(available, generation, now, terminal));
    }

    String format(boolean available, long generation, long now, boolean terminal) {
        var line = new StringBuilder(900).append("transportEpoch=").append(epoch).append(" frameGeneration=").append(generation)
                .append(" sampledAtNs=").append(now).append(" counterScope=transport finalReport=").append(terminal)
                .append(" statsAvailable=").append(available)
                .append(" timingScope=sampledCalls clock=wall storeTrafficScope=allCodecsIncludingAbortedWrites");
        if (available) appendSnapshot(line);
        return line.toString();
    }

    private void appendSnapshot(StringBuilder line) {
        for (int i = 0; i < HEAD.length; i++) line.append(' ').append(HEAD[i]).append('=').append(values[i]);
        for (int i = 0; i < STAGES.length; i++) {
            int at = HEAD.length + i * 3;
            String key = STAGES[i];
            line.append(' ').append(key).append("Samples=").append(values[at]);
            if (values[at] == 0) continue;
            line.append(' ').append(key).append("SampleNs=").append(values[at + 1])
                    .append(' ').append(key).append("SampleMaxNs=").append(values[at + 2]);
        }
    }
}
