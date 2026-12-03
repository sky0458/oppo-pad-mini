package io.github.externalvnc.repo.manager.rfb.codec;

/**
 * Distinguishes how a successfully decoded RFB rectangle affects the framebuffer and UI pipeline.
 */
public enum DecodeEffect {
    /** Decoded pixels changed the framebuffer; updates coverage, pixel FPS and UI patches. */
    PIXEL_UPDATE,
    /** Decoder state updated (e.g. MVS quantization tables) without modifying framebuffer pixels. */
    STATE_UPDATE,
    /** Valid pixel-rectangle packet where all tiles/pixels were skipped with zero pixel changes. */
    NO_PIXEL_CHANGE
}
