package io.github.externalvnc.common;

/** Appearance of the floating remote keyboard. */
public record KeyboardAppearance(float opacity, float scale, boolean swapAltCommand) {
    public KeyboardAppearance(float opacity, float scale) { this(opacity, scale, false); }

    public KeyboardAppearance withSwap(boolean swap) { return new KeyboardAppearance(opacity, scale, swap); }

    public int mapKeysym(int sym) {
        if (!swapAltCommand) return sym;
        return switch (sym) {
            case 0xffe9 -> 0xffeb;
            case 0xffea -> 0xffec;
            case 0xffeb -> 0xffe9;
            case 0xffec -> 0xffea;
            default -> sym;
        };
    }
    public static final float MIN_OPACITY = .2f;
    public static final float MIN_SCALE = .6f;
    public static final KeyboardAppearance DEFAULT = new KeyboardAppearance(.7f, .85f);
}
