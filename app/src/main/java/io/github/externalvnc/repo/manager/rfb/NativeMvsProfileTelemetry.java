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
            "coeffDecode", "dctRender", "cacheLoad", "cacheInsert", "storeWrite", "storeCopy",
            "fullCoeffDecode", "fullDctRender", "partialCoeffDecode", "partialDctRender"};
    private final long epoch;
    private final long[] values = new long[HEAD.length + 3 * STAGES.length + 6];
    private final long[] store = new long[26];
    private boolean storeAvailable;
    private boolean enabled;

    NativeMvsProfileTelemetry(long epoch) { this.epoch = epoch; }

    void report(DesktopEvents listener, NativeWireSession wire, long generation, long now, boolean terminal) {
        boolean wanted = Boolean.getBoolean("externalvnc.native.mvsProfile")
                || NativeProfilingControl.active(listener.sessionIdentity(), now);
        if (!terminal && wanted != enabled && wire.setMvsProfiling(wanted)) enabled = wanted;
        boolean available = wire.mvsProfileStats(values);
        storeAvailable = wire.storeStats(store);
        listener.onDiagnostic(LogLevel.INFO, "NATIVE_MVS_PROFILE", format(available, generation, now, terminal));
    }

    String format(boolean available, long generation, long now, boolean terminal) {
        var line = new StringBuilder(1600).append("transportEpoch=").append(epoch).append(" frameGeneration=").append(generation)
                .append(" sampledAtNs=").append(now).append(" counterScope=transport finalReport=").append(terminal)
                .append(" statsAvailable=").append(available)
                .append(" timingScope=sampledCalls clock=wall storeTrafficScope=allCodecsIncludingAbortedWrites");
        if (available) appendSnapshot(line);
        appendStore(line);
        return line.toString();
    }

    private void appendStore(StringBuilder line) {
        if (!storeAvailable) return;
        line.append(" storeScope=geometry storeV=").append(store[0])
                .append(" incremental=").append(store[1])
                .append(" tile=").append(store[2]).append('x').append(store[3])
                .append(" blocks=").append(store[4]).append(" storeReserve=").append(store[5])
                .append(" storeBegins=").append(store[6]).append(" storeCommits=").append(store[7])
                .append(" storeAborts=").append(store[8]).append(" refreshes=").append(store[9])
                .append(" scanEntries=").append(store[10]).append(" replaceEntries=").append(store[11])
                .append(" seedEntries=").append(store[12]).append(" fullRefresh=").append(store[13])
                .append(" incrementalRefresh=").append(store[14]).append(" denseFallback=").append(store[15]);
        if (store[0] >= 2) {
            appendDispatch(line, "mvsDispatch", 16);
            appendDispatch(line, "stagingDispatch", 21);
        }
    }

    private void appendDispatch(StringBuilder line, String key, int offset) {
        line.append(' ').append(key).append("Eligible=").append(store[offset])
                .append(' ').append(key).append("Parallel=").append(store[offset + 1])
                .append(' ').append(key).append("BusyInline=").append(store[offset + 2])
                .append(' ').append(key).append("ParallelWallNs=").append(store[offset + 3])
                .append(' ').append(key).append("BusyInlineWallNs=").append(store[offset + 4]);
    }

    private void appendSnapshot(StringBuilder line) {
        line.append(" largeFullTiles=").append(values[52]).append(" blockTiles=").append(values[53])
                 .append(" mixedBlockTiles=").append(values[54]).append(" blockBatches=").append(values[55])
                .append(" overlappingStripPairs=").append(values[56]).append(" inlineStripPairs=").append(values[57]);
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
