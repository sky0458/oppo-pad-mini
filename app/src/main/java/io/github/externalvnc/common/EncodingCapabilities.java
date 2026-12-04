package io.github.externalvnc.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Distinguishes client-supported, initial-advertised, currently-advertised, bounded historical
 * wire-advertised, active transition-allowed, actually observed, verified, and failed RFB encodings
 * for one physical transport, plus per-encoding {@link VerificationLevel} and logical-session
 * fallback metadata (FR-02, FR-07, FR-10, UT-32).
 */
public final class EncodingCapabilities {
    /** Hard bound on retained historical advertised pixel encodings per physical transport. */
    public static final int MAX_HISTORICAL_ENCODINGS = 16;

    public enum FallbackReason {
        NONE,
        DECODE_ERROR,
        UNKNOWN_ENCODING,
        UNADVERTISED_ENCODING,
        FIRST_FRAME_TIMEOUT,
        SERVER_REJECTED
    }

    /** Distinguishes code/CI verification from live session observation and real-device acceptance. */
    public enum VerificationLevel {
        UNKNOWN,
        IMPLEMENTED,
        AUTOMATION_VERIFIED,
        SESSION_OBSERVED,
        DEVICE_VERIFIED,
        UNSUPPORTED,
        FAILED
    }

    public static final int ENCODING_RAW = 0;
    public static final int ENCODING_COPY_RECT = 1;
    public static final int ENCODING_ZLIB = 6;
    public static final int ENCODING_ZRLE = 16;
    public static final int ENCODING_ARD_THOUSANDS = 1002;
    public static final int ENCODING_ARD_MVS = 1011;

    private final EncodingMode configuredMode;
    private final EncodingMode effectiveMode;
    private final EncodingMode pendingTargetMode;
    private final boolean appleServer;
    private final String basePixelFormat;
    private final Set<Integer> clientSupported;
    private final List<Integer> initialAdvertised;
    private final List<Integer> advertised;
    private final Set<Integer> historicallyAdvertised;
    private final Set<Integer> transitionAllowed;
    private final Set<Integer> observed;
    private final Set<Integer> verified;
    private final Set<Integer> failed;
    private final Map<Integer, VerificationLevel> verificationLevels;
    private final int fallbackCount;
    private final FallbackReason fallbackReason;
    private final boolean policyConfirmed;

    public EncodingCapabilities(EncodingMode configuredMode, EncodingMode effectiveMode,
                                boolean appleServer, String basePixelFormat,
                                Set<Integer> clientSupported, List<Integer> advertised,
                                Set<Integer> observed, Set<Integer> verified, Set<Integer> failed,
                                int fallbackCount, FallbackReason fallbackReason) {
        this(configuredMode, effectiveMode, null, appleServer, basePixelFormat, clientSupported,
                advertised, advertised, null, Collections.emptySet(), observed, verified, failed,
                null, fallbackCount, fallbackReason, true);
    }

    public EncodingCapabilities(EncodingMode configuredMode, EncodingMode effectiveMode,
                                boolean appleServer, String basePixelFormat,
                                Set<Integer> clientSupported,
                                List<Integer> initialAdvertised,
                                List<Integer> advertised,
                                Set<Integer> transitionAllowed,
                                Set<Integer> observed, Set<Integer> verified, Set<Integer> failed,
                                int fallbackCount, FallbackReason fallbackReason) {
        this(configuredMode, effectiveMode, null, appleServer, basePixelFormat, clientSupported,
                initialAdvertised, advertised, null, transitionAllowed, observed, verified, failed,
                null, fallbackCount, fallbackReason, true);
    }

    private EncodingCapabilities(EncodingMode configuredMode, EncodingMode effectiveMode,
                                 EncodingMode pendingTargetMode,
                                 boolean appleServer, String basePixelFormat,
                                 Set<Integer> clientSupported,
                                 List<Integer> initialAdvertised,
                                 List<Integer> advertised,
                                 Set<Integer> historicallyAdvertised,
                                 Set<Integer> transitionAllowed,
                                 Set<Integer> observed, Set<Integer> verified, Set<Integer> failed,
                                 Map<Integer, VerificationLevel> verificationLevels,
                                 int fallbackCount, FallbackReason fallbackReason, boolean policyConfirmed) {
        this.configuredMode = configuredMode == null ? EncodingMode.AUTO : configuredMode;
        this.effectiveMode = effectiveMode == null ? EncodingMode.COMPATIBLE : effectiveMode;
        this.pendingTargetMode = pendingTargetMode;
        this.appleServer = appleServer;
        this.basePixelFormat = basePixelFormat == null ? "RGB565" : basePixelFormat;
        this.clientSupported = Collections.unmodifiableSet(new LinkedHashSet<>(clientSupported));
        this.initialAdvertised = Collections.unmodifiableList(new ArrayList<>(
                initialAdvertised == null ? advertised : initialAdvertised));
        this.advertised = Collections.unmodifiableList(new ArrayList<>(advertised));
        this.observed = Collections.unmodifiableSet(new LinkedHashSet<>(observed));
        this.verified = Collections.unmodifiableSet(new LinkedHashSet<>(verified));
        this.failed = Collections.unmodifiableSet(new LinkedHashSet<>(failed));

        Set<Integer> hist = new LinkedHashSet<>();
        if (historicallyAdvertised != null) {
            for (int id : historicallyAdvertised) addHistoricalPixel(hist, id, this.failed);
        }
        for (int id : this.initialAdvertised) addHistoricalPixel(hist, id, this.failed);
        for (int id : this.advertised) addHistoricalPixel(hist, id, this.failed);
        this.historicallyAdvertised = Collections.unmodifiableSet(hist);

        Set<Integer> trans = new LinkedHashSet<>();
        if (transitionAllowed != null) {
            for (int id : transitionAllowed) {
                if (isPixelEncoding(id) && !this.failed.contains(id)) trans.add(id);
            }
        }
        this.transitionAllowed = Collections.unmodifiableSet(trans);

        this.verificationLevels = Collections.unmodifiableMap(
                buildVerificationLevels(verificationLevels, this.clientSupported, this.observed,
                        this.verified, this.failed));
        this.policyConfirmed = policyConfirmed;
        this.fallbackCount = Math.max(0, fallbackCount);
        this.fallbackReason = fallbackReason == null ? FallbackReason.NONE : fallbackReason;
    }

    private static void addHistoricalPixel(Set<Integer> target, int id, Set<Integer> failedSet) {
        if (!isPixelEncoding(id) || failedSet.contains(id)) return;
        if (target.size() >= MAX_HISTORICAL_ENCODINGS && !target.contains(id)) return;
        target.add(id);
    }

    private static Map<Integer, VerificationLevel> buildVerificationLevels(
            Map<Integer, VerificationLevel> existing,
            Set<Integer> supported,
            Set<Integer> observedSet,
            Set<Integer> verifiedSet,
            Set<Integer> failedSet) {
        Map<Integer, VerificationLevel> levels = new LinkedHashMap<>();
        if (existing != null) levels.putAll(existing);
        for (int id : supported) {
            if (isPixelEncoding(id)) levels.putIfAbsent(id, VerificationLevel.IMPLEMENTED);
        }
        for (int id : verifiedSet) {
            if (isCompatibilityBaseline(id) && levels.get(id) != VerificationLevel.UNSUPPORTED) {
                levels.put(id, VerificationLevel.DEVICE_VERIFIED);
            } else {
                recordSessionObservation(levels, id);
            }
        }
        for (int id : observedSet) recordSessionObservation(levels, id);
        for (int id : failedSet) {
            levels.put(id, VerificationLevel.FAILED);
        }
        return levels;
    }

    private static void recordSessionObservation(Map<Integer, VerificationLevel> levels, int id) {
        if (!isPixelEncoding(id)) return;
        levels.compute(id, (encoding, level) -> {
            if (level == null) return VerificationLevel.SESSION_OBSERVED;
            return switch (level) {
                case UNKNOWN, IMPLEMENTED, AUTOMATION_VERIFIED -> VerificationLevel.SESSION_OBSERVED;
                default -> level;
            };
        });
    }

    public EncodingMode configuredMode() { return configuredMode; }
    public EncodingMode effectiveMode() { return effectiveMode; }
    /** Non-null only while a mid-session runtime encoding switch is in flight. */
    public EncodingMode pendingTargetMode() { return pendingTargetMode; }
    public boolean appleServer() { return appleServer; }
    public String basePixelFormat() { return basePixelFormat; }
    public Set<Integer> clientSupported() { return clientSupported; }
    public List<Integer> initialAdvertised() { return initialAdvertised; }
    public List<Integer> advertised() { return advertised; }
    /** Bounded set of pixel encodings legitimately advertised on the wire during this transport. */
    public Set<Integer> historicallyAdvertised() { return historicallyAdvertised; }
    /** Bounded set of previously-advertised pixel encodings active during an in-flight switch. */
    public Set<Integer> transitionAllowed() { return transitionAllowed; }
    public Set<Integer> observed() { return observed; }
    public Set<Integer> verified() { return verified; }
    public Set<Integer> failed() { return failed; }
    public Map<Integer, VerificationLevel> verificationLevels() { return verificationLevels; }
    public int fallbackCount() { return fallbackCount; }
    public FallbackReason fallbackReason() { return fallbackReason; }
    public boolean policyConfirmed() { return policyConfirmed; }

    /** A Writer owns a send. Its potential encodings are decodable while advertised stays truthful. */
    public EncodingCapabilities withRuntimeSendStarted(List<Integer> possible) {
        Set<Integer> eligible = new LinkedHashSet<>(transitionAllowed);
        eligible.addAll(possible);
        return new EncodingCapabilities(configuredMode, effectiveMode, pendingTargetMode, appleServer,
                basePixelFormat, clientSupported, initialAdvertised, advertised, historicallyAdvertised,
                eligible, observed, verified, failed, verificationLevels, fallbackCount, fallbackReason,
                policyConfirmed);
    }

    /** The last complete declaration is known locally. The server's effective policy is uncertain. */
    public EncodingCapabilities withUnconfirmedPolicy(List<Integer> lastFlushed) {
        return new EncodingCapabilities(configuredMode, effectiveMode, null, appleServer, basePixelFormat,
                clientSupported, initialAdvertised, lastFlushed, historicallyAdvertised, transitionAllowed,
                observed, verified, failed, verificationLevels, fallbackCount, fallbackReason, false);
    }

    public VerificationLevel verificationLevel(int encodingId) {
        if (failed.contains(encodingId)) return VerificationLevel.FAILED;
        return verificationLevels.getOrDefault(encodingId, VerificationLevel.UNKNOWN);
    }

    public boolean isDeviceVerified(int encodingId) {
        return verificationLevel(encodingId) == VerificationLevel.DEVICE_VERIFIED;
    }

    public boolean observedArdThousands() {
        return observed.contains(ENCODING_ARD_THOUSANDS);
    }

    public boolean observedArdMvs() {
        return observed.contains(ENCODING_ARD_MVS);
    }

    /**
     * Per RFC 6143 §7.5.4, servers may always fall back to Raw (0), and any pixel encoding
     * legitimately sent via {@code SetEncodings} on this physical transport (current or bounded
     * historical) may still arrive in-flight after a runtime switch or rollback. Encodings never
     * advertised on this transport or marked {@link #failed()} are strictly rejected (FR-02, RT-04/05).
     */
    public boolean isAllowedEncoding(int encodingId) {
        if (failed.contains(encodingId)) return false;
        return encodingId == ENCODING_RAW
                || advertised.contains(encodingId)
                || historicallyAdvertised.contains(encodingId)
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
     * Marks a mid-session switch as requested before wire transmission: keeps {@code effectiveMode}
     * and {@code advertised} unchanged so no unadvertised encoding is accepted prematurely (FR-02).
     */
    public EncodingCapabilities withRuntimeSwitchRequested(EncodingMode targetMode) {
        return new EncodingCapabilities(
                configuredMode, effectiveMode, targetMode, appleServer, basePixelFormat,
                clientSupported, initialAdvertised, advertised, historicallyAdvertised,
                transitionAllowed, observed, verified, failed, verificationLevels,
                fallbackCount, fallbackReason, policyConfirmed);
    }

    /**
     * Records a flushed mid-session {@code SetEncodings} wire write: updates {@code advertised} to
     * {@code nextAdvertised}, records all legitimately sent pixel encodings in bounded
     * {@code historicallyAdvertised}, keeps prior pixel encodings in {@code transitionAllowed}, and
     * preserves {@code effectiveMode} until target pixels and UI apply confirm (FR-02).
     */
    public EncodingCapabilities withRuntimeSwitchFlushed(EncodingMode targetMode,
                                                         List<Integer> nextAdvertised) {
        Set<Integer> nextSet = new LinkedHashSet<>(nextAdvertised);
        Set<Integer> transition = new LinkedHashSet<>();
        for (int oldId : advertised) {
            if (isPixelEncoding(oldId) && !nextSet.contains(oldId) && !failed.contains(oldId)) {
                transition.add(oldId);
            }
        }
        Set<Integer> nextHistorical = new LinkedHashSet<>(historicallyAdvertised);
        for (int id : advertised) addHistoricalPixel(nextHistorical, id, failed);
        for (int id : nextAdvertised) addHistoricalPixel(nextHistorical, id, failed);
        return new EncodingCapabilities(
                configuredMode,
                effectiveMode,
                targetMode == null ? pendingTargetMode : targetMode,
                appleServer, basePixelFormat, clientSupported,
                initialAdvertised, nextAdvertised, nextHistorical, transition,
                observed, verified, failed, verificationLevels, fallbackCount, fallbackReason, policyConfirmed);
    }

    /** Compatibility alias delegating to {@link #withRuntimeSwitchFlushed(EncodingMode, List)}. */
    public EncodingCapabilities withRuntimeSwitchPending(EncodingMode targetEffective,
                                                         List<Integer> nextAdvertised) {
        return withRuntimeSwitchFlushed(targetEffective, nextAdvertised);
    }

    /**
     * Commits a verified mid-session encoding switch: promotes {@code pendingTargetMode} into
     * {@code effectiveMode}, closes {@code transitionAllowed}, and RETAINS {@code historicallyAdvertised}
     * so legitimate delayed in-flight rectangles from earlier advertisements decode cleanly (FR-02).
     */
    public EncodingCapabilities withRuntimeSwitchCommitted(int verifiedEncodingId) {
        Set<Integer> nextVerified = new LinkedHashSet<>(verified);
        if (isPixelEncoding(verifiedEncodingId) && !failed.contains(verifiedEncodingId)) {
            nextVerified.add(verifiedEncodingId);
        }
        EncodingMode nextEffective = pendingTargetMode != null ? pendingTargetMode : effectiveMode;
        return new EncodingCapabilities(
                configuredMode, nextEffective, null, appleServer, basePixelFormat, clientSupported,
                initialAdvertised, advertised, historicallyAdvertised, Collections.emptySet(),
                observed, nextVerified, failed, verificationLevels, fallbackCount, fallbackReason, policyConfirmed);
    }

    /**
     * Rolls back a failed, ignored, or cancelled mid-session switch to the prior mode and advertised
     * list while preserving {@code historicallyAdvertised} (minus {@code failed}) so delayed server
     * rectangles encoded with the aborted target still decode without tainting the framebuffer.
     */
    public EncodingCapabilities withRuntimeSwitchRolledBack(EncodingMode priorEffective,
                                                            List<Integer> priorAdvertised) {
        List<Integer> restored = priorAdvertised == null ? initialAdvertised : priorAdvertised;
        return new EncodingCapabilities(
                configuredMode,
                priorEffective == null ? effectiveMode : priorEffective,
                null,
                appleServer, basePixelFormat, clientSupported,
                initialAdvertised, restored, historicallyAdvertised, Collections.emptySet(),
                observed, verified, failed, verificationLevels, fallbackCount, fallbackReason, policyConfirmed);
    }

    public EncodingCapabilities withVerificationLevel(int encodingId, VerificationLevel level) {
        if (level == null) return this;
        Map<Integer, VerificationLevel> nextLevels = new LinkedHashMap<>(verificationLevels);
        nextLevels.put(encodingId, level);
        Set<Integer> nextFailed = new LinkedHashSet<>(failed);
        if (level == VerificationLevel.FAILED) nextFailed.add(encodingId);
        return new EncodingCapabilities(
                configuredMode, effectiveMode, pendingTargetMode, appleServer, basePixelFormat,
                clientSupported, initialAdvertised, advertised, historicallyAdvertised,
                transitionAllowed, observed, verified, nextFailed, nextLevels,
                fallbackCount, fallbackReason, policyConfirmed);
    }

    public EncodingCapabilities withObserved(int encodingId) {
        if (observed.contains(encodingId)) return this;
        Set<Integer> next = new LinkedHashSet<>(observed);
        next.add(encodingId);
        return new EncodingCapabilities(configuredMode, effectiveMode, pendingTargetMode,
                appleServer, basePixelFormat, clientSupported, initialAdvertised, advertised,
                historicallyAdvertised, transitionAllowed, next, verified, failed, verificationLevels,
                fallbackCount, fallbackReason, policyConfirmed);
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
                pendingTargetMode,
                appleServer, basePixelFormat, clientSupported,
                initialAdvertised, advertised, historicallyAdvertised, transitionAllowed,
                observed, verified, mergedFailed, verificationLevels, count, reason, policyConfirmed);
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

    public static boolean isCompatibilityBaseline(int id) {
        return id == ENCODING_RAW || id == ENCODING_COPY_RECT || id == ENCODING_ZLIB;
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
