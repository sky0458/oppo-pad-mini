package io.github.externalvnc.domain;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.EncodingCapabilities.FallbackReason;
import io.github.externalvnc.common.EncodingMode;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Bounded per-logical-session encoding fallback state machine.
 * Never mutates the user's saved EncodingMode, tries each fallback tier at most once,
 * and never blames authentication failures or post-seed network drops on encoding incompatibility.
 */
public final class EncodingFallbackState {
    private EncodingMode configuredMode = EncodingMode.AUTO;
    private EncodingMode effectiveMode = EncodingMode.AUTO;
    private final EnumSet<EncodingMode> triedModes = EnumSet.noneOf(EncodingMode.class);
    private final Set<Integer> failedEncodings = new LinkedHashSet<>();
    private int fallbackCount;
    private FallbackReason lastReason = FallbackReason.NONE;

    public void reset(EncodingMode configured) {
        configuredMode = configured == null ? EncodingMode.AUTO : configured;
        effectiveMode = configuredMode;
        triedModes.clear();
        triedModes.add(effectiveMode.resolveDefault());
        failedEncodings.clear();
        fallbackCount = 0;
        lastReason = FallbackReason.NONE;
    }

    public EncodingMode configuredMode() { return configuredMode; }
    public EncodingMode effectiveMode() { return effectiveMode; }
    public int fallbackCount() { return fallbackCount; }
    public FallbackReason lastReason() { return lastReason; }
    public Set<Integer> failedEncodings() { return Collections.unmodifiableSet(failedEncodings); }

    /**
     * Evaluates a transport termination and advances to the next safer encoding strategy ONLY when
     * the failure is explicitly attributable to an experimental encoding (ARD Thousands 1002, ZRLE 16,
     * or an unknown/unadvertised encoding received while an experimental strategy is active).
     * Baseline encoding errors (Raw/CopyRect/Zlib), authentication failures, network drops,
     * TRANSPORT_STALLED and generic PROTOCOL_ERROR do not trigger encoding fallback.
     */
    public boolean evaluateFailure(BusinessException error, boolean appleServer, boolean receivedFirstValidFrame) {
        if (error == null) return false;
        EncodingMode currentResolved = effectiveMode.resolveDefault();
        if (currentResolved == EncodingMode.COMPATIBLE) return false;

        // Authentication and profile errors must never trigger encoding fallback.
        Code code = error.code();
        if (code == Code.AUTH_REQUIRED || code == Code.AUTH_REJECTED || code == Code.AUTH_UNSUPPORTED
                || code == Code.CREDENTIAL_READ || code == Code.CREDENTIAL_WRITE
                || code == Code.INVALID_PROFILE || code == Code.INVALID_PORT) {
            return false;
        }

        BusinessException.EncodingFailure codecError = error.encodingFailure();
        if (codecError == null) {
            // Network drops, weak-network TRANSPORT_STALLED, and generic protocol errors
            // must preserve the active encoding strategy rather than misattributing to codecs.
            return false;
        }

        int failedId = codecError.encodingId;
        if ("UNKNOWN_ENCODING".equals(codecError.reason)) {
            failedEncodings.add(failedId);
            return stepTo(EncodingMode.COMPATIBLE, FallbackReason.UNKNOWN_ENCODING);
        }
        if ("UNADVERTISED_ENCODING".equals(codecError.reason)) {
            failedEncodings.add(failedId);
            return stepTo(EncodingMode.COMPATIBLE, FallbackReason.UNADVERTISED_ENCODING);
        }

        if (failedId == io.github.externalvnc.common.EncodingCapabilities.ENCODING_ARD_MVS) {
            if (currentResolved != EncodingMode.ARD_MVS_PREFERRED) return false;
            failedEncodings.add(failedId);
            EncodingMode target = appleServer ? EncodingMode.ARD_THOUSANDS_PREFERRED : EncodingMode.COMPATIBLE;
            return stepTo(target, FallbackReason.DECODE_ERROR);
        }
        if (failedId == io.github.externalvnc.common.EncodingCapabilities.ENCODING_ARD_THOUSANDS) {
            if (currentResolved != EncodingMode.ARD_THOUSANDS_PREFERRED
                    && currentResolved != EncodingMode.ARD_MVS_PREFERRED) return false;
            failedEncodings.add(failedId);
            // Jump-step past ARD_THOUSANDS_PREFERRED even when failure occurred under ARD_MVS_PREFERRED.
            EncodingMode target = appleServer ? EncodingMode.ZRLE_PREFERRED : EncodingMode.COMPATIBLE;
            return stepTo(target, FallbackReason.DECODE_ERROR);
        }
        if (failedId == io.github.externalvnc.common.EncodingCapabilities.ENCODING_ZRLE) {
            // ZRLE failure skips ZRLE_PREFERRED and jumps directly to COMPATIBLE from any higher tier.
            failedEncodings.add(failedId);
            return stepTo(EncodingMode.COMPATIBLE, FallbackReason.DECODE_ERROR);
        }

        // Baseline encodings (Raw 0, CopyRect 1, Zlib 6) remain present in every fallback tier,
        // so blaming or stepping down experimental strategies would not isolate the faulty codec.
        return false;
    }

    private boolean stepTo(EncodingMode target, FallbackReason reason) {
        if (target == null || triedModes.contains(target)) return false;
        effectiveMode = target;
        triedModes.add(target);
        fallbackCount++;
        lastReason = reason;
        return true;
    }
}
