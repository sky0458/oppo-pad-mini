package io.github.externalvnc.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Distinguishes client-supported, initial-advertised, currently-advertised, bounded transition-allowed,
 * actually observed, verified, and failed RFB encodings for one physical transport, plus any active
 * logical-session fallback metadata (FR-10, UT-32).
 */
public final class EncodingCapabilities {
    public enum FallbackReason {
        NONE,
        DECODE_ERROR,
        UNKNOWN_ENCODING,
        UNADVERTISED_ENCODING,
        FIRST_FRAME_TIMEOUT,
        SERVER_REJECTED
    }

    public static final int ENCODING_RAW = 0;
    public static final int ENCODING_COPY_RECT = 1;
    public static final int ENCODING_ZLIB = 6;
    public static final int ENCODING_ZRLE = 16;
    public static final int ENCODING_ARD_THOUSANDS = 1002;
    public static final int ENCODING_ARD_MVS = 1011;

    private final EncodingMode configuredMode;
    private final EncodingMode effectiveMode;
    private final boolean appleServer;
    private final String basePixelFormat;
    private final Set<Integer> clientSupported;
    private final List<Integer> initialAdvertised;
    private final List<Integer> advertised;
    private final Set<Integer> transitionAllowed;
    private final Set<Integer> observed;
    private final Set<Integer> verified;
    private final Set<Integer> failed;
    private final int fallbackCount;
    private final FallbackReason fallbackReason;

    public EncodingCapabilities(EncodingMode configuredMode, EncodingMode effectiveMode,
                                boolean appleServer, String basePixelFormat,
                                Set<Integer> clientSupported, List<Integer> advertised,
                                Set<Integer> observed, Set<Integer> verified, Set<Integer> failed,
                                int fallbackCount, FallbackReason fallbackReason) {
        this(configuredMode, effectiveMode, appleServer, basePixelFormat, clientSupported,
                advertised, advertised, Collections.emptySet(), observed, verified, failed,
                fallbackCount, fallbackReason);
    }

    public EncodingCapabilities(EncodingMode configuredMode, EncodingMode effectiveMode,
                                boolean appleServer, String basePixelFormat,
                                Set<Integer> clientSupported,
                                List<Integer> initialAdvertised,
                                List<Integer> advertised,
                                Set<Integer> transitionAllowed,
                                Set<Integer> observed, Set<Integer> verified, Set<Integer> failed,
                                int fallbackCount, FallbackReason fallbackReason) {
        this.configuredMode = configuredMode == null ? EncodingMode.AUTO : configuredMode;
        this.effectiveMode = effectiveMode == null ? EncodingMode.COMPATIBLE : effectiveMode;
        this.appleServer = appleServer;
        this.basePixelFormat = basePixelFormat == null ? "RGB565" : basePixelFormat;
        this.clientSupported = Collections.unmodifiableSet(new LinkedHashSet<>(clientSupported));
        this.initialAdvertised = Collections.unmodifiableList(new ArrayList<>(
                initialAdvertised == null ? advertised : initialAdvertised));
        this.advertised = Collections.unmodifiableList(new ArrayList<>(advertised));
        this.transitionAllowed = transitionAllowed == null || transitionAllowed.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(transitionAllowed));
        this.observed = Collections.unmodifiableSet(new LinkedHashSet<>(observed));
        this.verified = Collections.unmodifiableSet(new LinkedHashSet<>(verified));
        this.failed = Collections.unmodifiableSet(new LinkedHashSet<>(failed));
        this.fallbackCount = Math.max(0, fallbackCount);
        this.fallbackReason = fallbackReason == null ? FallbackReason.NONE : fallbackReason;
    }

    public EncodingMode configuredMode() { return configuredMode; }
    public EncodingMode effectiveMode() { return effectiveMode; }
    public boolean appleServer() { return appleServer; }
    public String basePixelFormat() { return basePixelFormat; }
    public Set<Integer> clientSupported() { return clientSupported; }
    public List<Integer> initialAdvertised() { return initialAdvertised; }
    public List<Integer> advertised() { return advertised; }
    /** Bounded set of previously-advertised pixel encodings temporarily allowed during mid-session switch. */
    public Set<Integer> transitionAllowed() { return transitionAllowed; }
    public Set<Integer> observed() { return observed; }
    public Set<Integer> verified() { return verified; }
    public Set<Integer> failed() { return failed; }
    public int fallbackCount() { return fallbackCount; }
    public FallbackReason fallbackReason() { return fallbackReason; }

    public boolean observedArdThousands() {
        return observed.contains(ENCODING_ARD_THOUSANDS);
    }

    public boolean observedArdMvs() {
        return observed.contains(ENCODING_ARD_MVS);
    }

    /**
     * Per RFC 6143 §7.5.4, servers may always fall back to Raw (0). All other pixel encodings must
     * be currently advertised or within the bounded {@link #transitionAllowed()} set from the prior
     * advertisement during an in-flight mid-session SetEncodings transition. Unadvertised encodings
     * are strictly rejected (UT-32).
     */
    public boolean isAllowedEncoding(int encodingId) {
        return encodingId == ENCODING_RAW
                || advertised.contains(encodingId)
                || transitionAllowed.contains(encodingId);
    }

    public List<Integer> advertisedPixelEncodings() {
        List<Integer> pixels = new ArrayList<>();
        for (int id : advertised) {
            if (isPixelEncoding(id)) pixels.add(id);
        }
        return Collections.unmodifiableList(pixels);
    }

    /**
     * Begins a mid-session SetEncodings transition: switches {@code advertised} to {@code nextAdvertised}
     * while keeping ONLY the previously-advertised pixel encodings in {@code transitionAllowed} so
     * in-flight packets already queued by the server decode cleanly without opening unadvertised IDs.
     */
    public EncodingCapabilities withRuntimeSwitchPending(EncodingMode targetEffective,
                                                         List<Integer> nextAdvertised) {
        Set<Integer> nextSet = new LinkedHashSet<>(nextAdvertised);
        Set<Integer> transition = new LinkedHashSet<>();
        for (int oldId : advertised) {
            if (isPixelEncoding(oldId) && !nextSet.contains(oldId)) {
                transition.add(oldId);
            }
        }
        return new EncodingCapabilities(
                configuredMode,
                targetEffective == null ? effectiveMode : targetEffective,
                appleServer, basePixelFormat, clientSupported,
                initialAdvertised, nextAdvertised, transition,
                observed, verified, failed, fallbackCount, fallbackReason);
    }

    /** Commits a verified mid-session encoding switch, closing the bounded transition allowance. */
    public EncodingCapabilities withRuntimeSwitchCommitted(int verifiedEncodingId) {
        Set<Integer> nextVerified = new LinkedHashSet<>(verified);
        if (isPixelEncoding(verifiedEncodingId)) nextVerified.add(verifiedEncodingId);
        return new EncodingCapabilities(
                configuredMode, effectiveMode, appleServer, basePixelFormat, clientSupported,
                initialAdvertised, advertised, Collections.emptySet(),
                observed, nextVerified, failed, fallbackCount, fallbackReason);
    }

    /** Rolls back a failed or ignored mid-session switch to the prior mode and advertised list. */
    public EncodingCapabilities withRuntimeSwitchRolledBack(EncodingMode priorEffective,
                                                            List<Integer> priorAdvertised) {
        return new EncodingCapabilities(
                configuredMode,
                priorEffective == null ? effectiveMode : priorEffective,
                appleServer, basePixelFormat, clientSupported,
                initialAdvertised,
                priorAdvertised == null ? initialAdvertised : priorAdvertised,
                Collections.emptySet(),
                observed, verified, failed, fallbackCount, fallbackReason);
    }

    public EncodingCapabilities withObserved(int encodingId) {
        if (observed.contains(encodingId)) return this;
        Set<Integer> next = new LinkedHashSet<>(observed);
        next.add(encodingId);
        return new EncodingCapabilities(configuredMode, effectiveMode, appleServer, basePixelFormat,
                clientSupported, initialAdvertised, advertised, transitionAllowed,
                next, verified, failed, fallbackCount, fallbackReason);
    }

    public EncodingCapabilities withSessionFallback(EncodingMode userConfiguredMode,
                                                    int count, FallbackReason reason,
                                                    Set<Integer> failedEncodings) {
        return withPendingFallback(userConfiguredMode, effectiveMode, count, reason, failedEncodings);
    }

    public EncodingCapabilities withPendingFallback(EncodingMode userConfiguredMode,
                                                    EncodingMode nextEffectiveMode,
                                                    int count, FallbackReason reason,
                                                    Set<Integer> failedEncodings) {
        Set<Integer> mergedFailed = new LinkedHashSet<>(failed);
        if (failedEncodings != null) mergedFailed.addAll(failedEncodings);
        return new EncodingCapabilities(
                userConfiguredMode == null ? configuredMode : userConfiguredMode,
                nextEffectiveMode == null ? effectiveMode : nextEffectiveMode,
                appleServer, basePixelFormat, clientSupported,
                initialAdvertised, advertised, transitionAllowed,
                observed, verified, mergedFailed, count, reason);
    }

    public List<String> observedNames() {
        List<String> names = new ArrayList<>(observed.size());
        for (int id : observed) names.add(encodingName(id));
        return Collections.unmodifiableList(names);
    }

    public static boolean isPixelEncoding(int id) {
        return id == ENCODING_RAW || id == ENCODING_COPY_RECT || id == ENCODING_ZLIB
                || id == ENCODING_ZRLE || id == 1000 || id == 1001
                || id == ENCODING_ARD_THOUSANDS || id == ENCODING_ARD_MVS;
    }

    public static String encodingName(int id) {
        return switch (id) {
            case ENCODING_RAW -> "Raw";
            case ENCODING_COPY_RECT -> "CopyRect";
            case ENCODING_ZLIB -> "Zlib";
            case ENCODING_ZRLE -> "ZRLE";
            case 1000 -> "ARD Halftone";
            case 1001 -> "ARD Gray16";
            case ENCODING_ARD_THOUSANDS -> "ARD Thousands";
            case ENCODING_ARD_MVS -> "ARD MVS";
            default -> "Encoding(" + id + ")";
        };
    }
}
