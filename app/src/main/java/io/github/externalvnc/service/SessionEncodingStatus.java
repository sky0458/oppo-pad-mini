package io.github.externalvnc.service;

import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.domain.EncodingFallbackState;

/** Orders capability publications within the active transport and reports the next encoding fallback. */
final class SessionEncodingStatus {
    private final EncodingFallbackState fallback;
    private EncodingCapabilities capabilities;
    private long revision;

    SessionEncodingStatus(EncodingFallbackState fallback) { this.fallback = fallback; }

    void reset() {
        capabilities = null;
        revision = 0;
    }

    EncodingCapabilities capabilities() { return capabilities; }

    EncodingMode effectiveMode() {
        return capabilities == null ? fallback.effectiveMode() : capabilities.effectiveMode();
    }

    boolean publish(long next, EncodingCapabilities offered) {
        if (offered == null || (next > 0 && next <= revision)) return false;
        revision = Math.max(revision, next);
        capabilities = offered.withSessionFallback(fallback.configuredMode(),
                fallback.fallbackCount(), fallback.lastReason(), fallback.failedEncodings());
        return true;
    }

    void pendingFallback(boolean autoReconnect, SessionTelemetry.Logger logger) {
        if (capabilities != null) capabilities = capabilities.withPendingFallback(fallback.configuredMode(),
                fallback.effectiveMode(), fallback.fallbackCount(), fallback.lastReason(), fallback.failedEncodings());
        String detail = " effective=" + fallback.effectiveMode() + " reason=" + fallback.lastReason()
                + " count=" + fallback.fallbackCount();
        logger.log(LogLevel.INFO, "CODEC", "Encoding fallback" + detail + " autoReconnect=" + autoReconnect);
        if (fallback.failedEncodings().contains(EncodingCapabilities.ENCODING_ARD_MVS)
                || fallback.configuredMode() == EncodingMode.ARD_MVS_PREFERRED)
            logger.log(LogLevel.INFO, "MVS", "MVS fallback" + detail);
    }
}
