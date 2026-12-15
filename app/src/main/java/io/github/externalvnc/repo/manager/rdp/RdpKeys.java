package io.github.externalvnc.repo.manager.rdp;

import java.util.ArrayList;
import java.util.List;

/** Adapter-only X11 intent to Windows Set-1 scancode or explicit Unicode events. */
final class RdpKeys {
    static final int POINTER = 1, SCANCODE = 2, UNICODE = 3;
    private static final int[] LETTERS = {0x1e,0x30,0x2e,0x20,0x12,0x21,0x22,0x23,0x17,0x24,0x25,0x26,0x32,
            0x31,0x18,0x19,0x10,0x13,0x1f,0x14,0x16,0x2f,0x11,0x2d,0x15,0x2c};
    record Packet(int kind, int code, int x, int y) { }

    private RdpKeys() { }

    static List<Packet> edge(int sym, boolean down, boolean repeat) {
        int code = scancode(sym);
        if (code != 0) return List.of(new Packet(SCANCODE, code, down ? 1 : 0, repeat ? 1 : 0));
        code = codepoint(sym);
        if (code == 0) return List.of();
        if (code <= Character.MAX_VALUE) return List.of(new Packet(UNICODE, code, down ? 1 : 0, 0));
        var result = new ArrayList<Packet>(2);
        for (char unit : Character.toChars(code)) result.add(new Packet(UNICODE, unit, down ? 1 : 0, 0));
        return result;
    }

    static boolean repeatable(int sym) {
        return !(sym >= 0xffe1 && sym <= 0xffee) && sym != 0xff7f && sym != 0xff14;
    }

    private static int codepoint(int sym) {
        if (sym >= 0x20 && sym < 0xff00 && !Character.isISOControl(sym)) return sym;
        if ((sym >>> 24) != 1) return 0;
        int code = sym & 0x00ffffff;
        return Character.isValidCodePoint(code) && !Character.isISOControl(code)
                && !(code >= Character.MIN_SURROGATE && code <= Character.MAX_SURROGATE) ? code : 0;
    }

    private static final int[] ASCII = new int[128], X11 = new int[256];

    static {
        System.arraycopy(LETTERS, 0, ASCII, 'a', LETTERS.length);
        for (int n = '1'; n <= '9'; n++) ASCII[n] = n - '1' + 2;
        for (int key = 0xbe; key <= 0xc7; key++) X11[key] = key - 0xbe + 0x3b; // F1–F10
        ASCII['0'] = 0x0b;
        ASCII[' '] = 0x39;
        ASCII['-'] = 0x0c;
        ASCII['='] = 0x0d;
        ASCII['['] = 0x1a;
        ASCII[']'] = 0x1b;
        ASCII['\\'] = 0x2b;
        ASCII[';'] = 0x27;
        ASCII['\''] = 0x28;
        ASCII[','] = 0x33;
        ASCII['.'] = 0x34;
        ASCII['/'] = 0x35;
        ASCII['`'] = 0x29;
        X11[0x08] = 0x0e;
        X11[0x09] = 0x0f;
        X11[0x0d] = 0x1c;
        X11[0x1b] = 0x01;
        X11[0x50] = 0x147;
        X11[0x51] = 0x14b;
        X11[0x52] = 0x148;
        X11[0x53] = 0x14d;
        X11[0x54] = 0x150;
        X11[0x55] = 0x149;
        X11[0x56] = 0x151;
        X11[0x57] = 0x14f;
        X11[0x63] = 0x152;
        X11[0x67] = 0x15d;
        X11[0x7f] = 0x45;
        X11[0x14] = 0x46;
        X11[0xff] = 0x153;
        X11[0xc8] = 0x57;
        X11[0xc9] = 0x58;
        X11[0xe1] = 0x2a;
        X11[0xe2] = 0x36;
        X11[0xe3] = 0x1d;
        X11[0xe4] = 0x11d;
        X11[0xe5] = 0x3a;
        X11[0xe7] = 0x15b;
        X11[0xeb] = 0x15b;
        X11[0xe8] = 0x15c;
        X11[0xec] = 0x15c;
        X11[0xe9] = 0x38;
        X11[0xea] = 0x138;
    }

    static int scancode(int sym) {
        if (sym >= 0 && sym < ASCII.length) return ASCII[sym];
        return (sym >>> 8) == 0xff ? X11[sym & 0xff] : 0;
    }
}
