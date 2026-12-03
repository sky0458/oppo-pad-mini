package io.github.externalvnc.common;

/** Connection-time encoding preference, independent of runtime FPS QualityMode. */
public enum EncodingMode {
    AUTO,
    COMPATIBLE,
    ZRLE_PREFERRED,
    ARD_THOUSANDS_PREFERRED;

    /**
     * In v0.13.0, AUTO maps to the verified compatible encoding strategy until new encodings
     * pass real macOS compatibility and traffic validation.
     */
    public EncodingMode resolveDefault() {
        return this == AUTO ? COMPATIBLE : this;
    }

    public boolean isExperimental() {
        return this == ARD_THOUSANDS_PREFERRED;
    }
}
