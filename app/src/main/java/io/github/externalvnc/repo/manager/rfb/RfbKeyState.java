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
        if (hasOtherOwner(raw, wire)) return record(raw, wire, down, InputResult.COALESCED);
        // An already-held modifier/lock key is one edge, not a new action.
        if (down && previous != null && modifierOrLock(wire)) return InputResult.COALESCED;
        return record(raw, wire, down, sender.send(wire, down));
    }

    private InputResult record(int raw, int wire, boolean down, InputResult result) {
        if (result.accepted()) {
            if (down) held.put(raw, wire);
            else held.remove(raw);
        }
        return result;
    }

    InputResult hardware(int raw, boolean down, boolean repeat, Sender sendKey) {
        boolean present = held.containsKey(raw);
        if (repeat && (!down || !present)) return InputResult.IGNORED;
        // Accessibility/Activity handoff may deliver the same initial edge
        // twice. An initial duplication isn't an Android auto-repeat.
        if (down && !repeat && present) return InputResult.COALESCED;
        return sendKey.send(raw, down);
    }

    /** A repeated down from the same sole raw owner, never a modifier or alias transition. */
    boolean repeatPulse(int raw) {
        Integer wire = held.get(raw);
        return wire != null && repeatable(wire) && !hasOtherOwner(raw, wire);
    }

    private static boolean modifierOrLock(int sym) {
        return sym >= 0xffe1 && sym <= 0xffee || sym == 0xff7f || sym == 0xff14;
    }

    private static boolean repeatable(int sym) {
        return (sym >= 0x20 && sym <= 0x7e) || (sym >= 0xa0 && sym <= 0xff)
                || (sym >= 0x01000100 && sym <= 0x0110ffff)
                || (sym >= 0xff50 && sym <= 0xff57)
                || sym == 0xff08 || sym == 0xffff || sym == 0xff09 || sym == 0xff0d;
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
