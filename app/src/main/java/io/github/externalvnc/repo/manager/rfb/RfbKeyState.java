package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.InputResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Transport-owned accepted key identity. Accessed under the existing RfbClient input monitor. */
final class RfbKeyState {
    private static final int SHIFT_LEFT = 0xffe1, SHIFT_RIGHT = 0xffe2;
    private static final String BASE = "`1234567890-=[]\\;',./";
    private static final String SHIFTED = "~!@#$%^&*()_+{}|:\"<>?";
    private final Map<Integer, Integer> held = new LinkedHashMap<>();

    interface Sender { InputResult send(int wire, boolean down); }

    InputResult send(int raw, boolean down, Sender sender) {
        if (raw == 0) return InputResult.IGNORED;
        Integer previous = held.get(raw);
        if (!down && previous == null) return InputResult.IGNORED;
        int wire = previous != null ? previous : shifted(raw);
        // Distinct raw symbols can collapse to one wire identity (e.g. Shift+a and A).
        // Keep the wire key held until its last accepted raw owner releases.
        if (!down && hasOtherOwner(raw, wire)) {
            held.remove(raw);
            return InputResult.COALESCED;
        }
        InputResult result = sender.send(wire, down);
        if (result.accepted()) {
            if (down) held.put(raw, wire);
            else held.remove(raw);
        }
        return result;
    }

    private boolean hasOtherOwner(int raw, int wire) {
        for (var entry : held.entrySet()) {
            if (entry.getKey() != raw && entry.getValue() == wire) return true;
        }
        return false;
    }

    private int shifted(int raw) {
        if (!held.containsKey(SHIFT_LEFT) && !held.containsKey(SHIFT_RIGHT)) return raw;
        if (raw >= 'a' && raw <= 'z') return raw - 'a' + 'A';
        int index = BASE.indexOf(raw);
        return index < 0 ? raw : SHIFTED.charAt(index);
    }

    List<Integer> snapshot() { return new ArrayList<>(new LinkedHashSet<>(held.values())); }
    boolean isEmpty() { return held.isEmpty(); }
    void clear() { held.clear(); }
}
