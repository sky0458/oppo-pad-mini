package io.github.externalvnc.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Distinguishes client-supported, advertised, actually observed, verified and failed RFB encodings
 * for one physical transport, plus any active logical-session fallback metadata.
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
    private final List<Integer> advertised;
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
        this.configuredMode = configuredMode == null ? EncodingMode.AUTO : configuredMode;
        this.effectiveMode = effectiveMode == null ? EncodingMode.COMPATIBLE : effectiveMode;
        this.appleServer = appleServer;
        this.basePixelFormat = basePixelFormat == null ? "RGB565" : basePixelFormat;
        this.clientSupported = Collections.unmodifiableSet(new LinkedHashSet<>(clientSupported));
        this.advertised = Collections.unmodifiableList(new ArrayList<>(advertised));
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
    public List<Integer> advertised() { return advertised; }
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
     * Per RFC 6143 §7.5.4, servers may always fall back to Raw (0), while all other pixel
     * encodings must have been advertised by this transport's SetEncodings message.
     */
    public boolean isAllowedEncoding(int encodingId) {
        return encodingId == ENCODING_RAW || advertised.contains(encodingId);
    }

    public List<Integer> advertisedPixelEncodings() {
        List<Integer> pixels = new ArrayList<>();
        for (int id : advertised) {
            if (isPixelEncoding(id)) pixels.add(id);
        }
        return Collections.unmodifiableList(pixels);
    }

    public EncodingCapabilities withObserved(int encodingId) {
        if (observed.contains(encodingId)) return this;
        Set<Integer> next = new LinkedHashSet<>(observed);
        next.add(encodingId);
        return new EncodingCapabilities(configuredMode, effectiveMode, appleServer, basePixelFormat,
                clientSupported, advertised, next, verified, failed, fallbackCount, fallbackReason);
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
                appleServer, basePixelFormat, clientSupported, advertised, observed,
                verified, mergedFailed, count, reason);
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
