package io.github.externalvnc.common;

/** Connection-time encoding preference, independent of runtime FPS QualityMode. */
public enum EncodingMode {
    AUTO,
    COMPATIBLE,
    ZRLE_PREFERRED,
    ARD_THOUSANDS_PREFERRED,
    ARD_MVS_PREFERRED;

    /**
     * AUTO remains mapped to the verified compatible encoding strategy until experimental
     * encodings pass real macOS compatibility and weak-network acceptance.
     */
    public EncodingMode resolveDefault() {
        return this == AUTO ? COMPATIBLE : this;
    }

    public boolean isExperimental() {
        return this == ARD_THOUSANDS_PREFERRED || this == ARD_MVS_PREFERRED;
    }
}
