package io.github.externalvnc.common;

/** Appearance of the floating remote keyboard. */
public record KeyboardAppearance(float opacity, float scale) {
    public static final float MIN_OPACITY = .2f;
    public static final float MIN_SCALE = .6f;
    public static final KeyboardAppearance DEFAULT = new KeyboardAppearance(.7f, .85f);
}
