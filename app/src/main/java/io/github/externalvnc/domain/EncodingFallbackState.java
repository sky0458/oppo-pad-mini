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
     * Evaluates a transport termination and advances to the next safer encoding strategy if
     * the failure is attributable to an experimental encoding.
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
        if (codecError != null) {
            failedEncodings.add(codecError.encodingId);
            FallbackReason reason = "UNKNOWN_ENCODING".equals(codecError.reason)
                    ? FallbackReason.UNKNOWN_ENCODING : FallbackReason.DECODE_ERROR;
            return stepDown(currentResolved, appleServer, reason);
        }

        // First valid frame never established under an experimental encoding.
        if (!receivedFirstValidFrame && (code == Code.TRANSPORT_STALLED || code == Code.PROTOCOL_ERROR)) {
            FallbackReason reason = code == Code.TRANSPORT_STALLED
                    ? FallbackReason.FIRST_FRAME_TIMEOUT : FallbackReason.SERVER_REJECTED;
            return stepDown(currentResolved, appleServer, reason);
        }

        // Ordinary network errors after initial sync must not trigger encoding fallback.
        return false;
    }

    private boolean stepDown(EncodingMode currentResolved, boolean appleServer, FallbackReason reason) {
        EncodingMode candidate = nextCandidate(currentResolved, appleServer);
        while (candidate != null && triedModes.contains(candidate)) {
            candidate = nextCandidate(candidate, appleServer);
        }
        if (candidate == null) return false;
        effectiveMode = candidate;
        triedModes.add(candidate);
        fallbackCount++;
        lastReason = reason;
        return true;
    }

    private static EncodingMode nextCandidate(EncodingMode current, boolean appleServer) {
        return switch (current) {
            case ARD_THOUSANDS_PREFERRED -> appleServer ? EncodingMode.ZRLE_PREFERRED : EncodingMode.COMPATIBLE;
            case ZRLE_PREFERRED -> EncodingMode.COMPATIBLE;
            case AUTO, COMPATIBLE -> null;
        };
    }
}
