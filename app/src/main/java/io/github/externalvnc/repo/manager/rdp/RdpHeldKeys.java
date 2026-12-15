package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.repo.manager.rdp.RdpKeys.Packet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;

/** Accepted logical keys and their shared scancode ownership; called under the input monitor. */
final class RdpHeldKeys {
    static final int MAX_KEYS = 64;
    private final LinkedHashSet<Integer> held = new LinkedHashSet<>();

    record Edge(InputResult disposition, List<Packet> packets, boolean remapOnly) { }

    Edge edge(int sym, boolean down, boolean physical, boolean repeat) {
        InputResult disposition = qualify(sym, down, physical, repeat);
        if (disposition != InputResult.ACCEPTED) return new Edge(disposition, List.of(), false);
        if (otherOwner(sym)) return new Edge(InputResult.COALESCED, List.of(), !repeat);
        List<Packet> packets = RdpKeys.edge(sym, down, repeat);
        return new Edge(packets.isEmpty() ? InputResult.IGNORED : InputResult.ACCEPTED, packets, false);
    }

    private boolean otherOwner(int sym) {
        int wire = RdpKeys.scancode(sym);
        if (wire == 0) return false;
        for (int pressed : held) if (pressed != sym && RdpKeys.scancode(pressed) == wire) return true;
        return false;
    }

    private InputResult qualify(int sym, boolean down, boolean physical, boolean repeat) {
        boolean present = held.contains(sym);
        if (!down) return present && !repeat ? InputResult.ACCEPTED : InputResult.IGNORED;
        if (repeat) return present && RdpKeys.repeatable(sym) ? InputResult.ACCEPTED : InputResult.IGNORED;
        return newPress(physical, present);
    }

    private InputResult newPress(boolean physical, boolean present) {
        if (present) return physical ? InputResult.COALESCED : InputResult.ACCEPTED;
        return held.size() >= MAX_KEYS ? InputResult.REJECTED : InputResult.ACCEPTED;
    }

    void record(int key, boolean down) {
        if (down) held.add(key);
        else held.remove(key);
    }

    void releases(List<Packet> into) {
        var releasedScancodes = new HashSet<Integer>();
        for (int sym : held) {
            int wire = RdpKeys.scancode(sym);
            if (wire == 0 || releasedScancodes.add(wire)) into.addAll(RdpKeys.edge(sym, false, false));
        }
    }

    void clear() { held.clear(); }
}
