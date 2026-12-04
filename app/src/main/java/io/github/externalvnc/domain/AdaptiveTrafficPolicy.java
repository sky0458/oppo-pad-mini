package io.github.externalvnc.domain;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficAction.Kind;
import io.github.externalvnc.common.TrafficAction.Result;
import io.github.externalvnc.common.TrafficControlMode.ApplePushCapability;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Type;
import java.util.Arrays;

import io.github.externalvnc.common.EncodingCapabilities.VerificationLevel;
import io.github.externalvnc.common.EncodingStatistics;

/**
 * Pure-Java decision policy for adaptive traffic control (FR-07, FR-08, FR-09, BUG-05).
 *
 * <p>Selects at most ONE control action per adjustment step, strictly obeying user authorizations,
 * explicit capability verification boundaries, and red-line safeguards:
 * <ul>
 *   <li>Never downgrades an efficient encoding on ordinary network pressure.</li>
 *   <li>Never selects an unverified encoding (e.g., MVS merely because {@code !failed}) for
 *       automatic encoding upgrades; requires local support, server compatibility, user
 *       authorization, and {@link VerificationLevel#DEVICE_VERIFIED} (or live
 *       {@link VerificationLevel#SESSION_OBSERVED} with healthy metrics under explicit experimental
 *       switch).</li>
 *   <li>Emits strongly typed {@link TrafficAction.ApplePushCommand} actions with zero string
 *       parsing.</li>
 * </ul>
 */
public final class AdaptiveTrafficPolicy {
    private static final int[] RATES = FrameRate.values();
    private static final long HEALTHY_DECODE_P95_MS = 80L;

    public record Input(
            QualitySettings quality,
            TrafficControlPreferences preferences,
            TrafficPressure pressure,
            TrafficEstimate traffic,
            boolean softBudgetConfirmed,
            ApplePushStatus applePush,
            boolean appleIntervalRejected,
            boolean appleRequestPacedRejected,
            DisplayScopeStatus displayScope,
            Long candidateSingleDisplayId,
            EncodingCapabilities encodingCapabilities,
            EncodingStatistics encodingStats,
            EncodingMode currentEncodingMode,
            int currentTargetFps,
            boolean canAdjustNormal,
            boolean canAdjustEncoding,
            long actionToken,
            long nowNs) {

        public Input(QualitySettings quality, TrafficControlPreferences preferences,
                     TrafficPressure pressure, TrafficEstimate traffic,
                     boolean softBudgetConfirmed, ApplePushStatus applePush,
                     boolean appleIntervalRejected, boolean appleRequestPacedRejected,
                     DisplayScopeStatus displayScope, Long candidateSingleDisplayId,
                     EncodingCapabilities encodingCapabilities, EncodingMode currentEncodingMode,
                     int currentTargetFps, boolean canAdjustNormal, boolean canAdjustEncoding,
                     long actionToken, long nowNs) {
            this(quality, preferences, pressure, traffic, softBudgetConfirmed, applePush,
                    appleIntervalRejected, appleRequestPacedRejected, displayScope,
                    candidateSingleDisplayId, encodingCapabilities, null, currentEncodingMode,
                    currentTargetFps, canAdjustNormal, canAdjustEncoding, actionToken, nowNs);
        }
    }

    public record Plan(TrafficAction action, boolean serverLimitsFurtherOptimization,
                       boolean softBudgetUnreachable) {
        public static Plan none(boolean serverLimited, boolean budgetUnreachable) {
            return new Plan(TrafficAction.none(), serverLimited, budgetUnreachable);
        }
    }

    public Plan chooseAdditionalAction(Input in) {
        TrafficControlPreferences prefs = in.preferences() == null
                ? TrafficControlPreferences.defaults() : in.preferences();
        // NFR-03: when all v0.15.0 extensions are OFF, zero extra actions are emitted.
        if (!prefs.hasAnyExtensionsEnabled()) {
            boolean appleDefaultLimited = in.applePush() != null
                    && in.applePush().mode() == PushMode.DEFAULT_PUSH
                    && in.pressure().isStressed()
                    && in.currentTargetFps() <= in.quality().mode().minimumFps;
            return Plan.none(appleDefaultLimited, false);
        }

        boolean softBudgetExceeded = prefs.hasSoftBudget()
                && in.softBudgetConfirmed()
                && in.traffic() != null
                && in.traffic().isValidSample()
                && in.traffic().estimatedMbPerMin() > prefs.softBudgetMbPerMin();

        boolean networkOrMixed = in.pressure().degradeConfirmed()
                && (in.pressure().type() == Type.NETWORK_PRESSURE
                || (in.pressure().type() == Type.MIXED_PRESSURE && in.pressure().networkStressed()));
        boolean decoderOnly = in.pressure().degradeConfirmed()
                && in.pressure().type() == Type.DECODER_PRESSURE
                && !in.pressure().networkStressed();
        boolean inputStressed = in.pressure().degradeConfirmed()
                && in.pressure().type() == Type.INPUT_PRESSURE;

        if (!softBudgetExceeded && !networkOrMixed && !decoderOnly && !inputStressed) {
            return Plan.none(false, false);
        }

        if (!in.canAdjustNormal()) {
            return Plan.none(false, softBudgetExceeded && !hasAnyServerTrafficLever(in, prefs));
        }

        boolean isApple = in.applePush() != null && in.applePush().isApplePush();

        // 1. Soft budget on Standard RFB: step down target FPS first (if adaptive & above min)
        if (softBudgetExceeded && !isApple && in.quality().fixedFps() == 0
                && in.currentTargetFps() > in.quality().mode().minimumFps) {
            int nextFps = lowerFps(in.currentTargetFps(), in.quality().mode().minimumFps);
            if (nextFps < in.currentTargetFps()) {
                return new Plan(new TrafficAction(in.actionToken(), Kind.ADJUST_FPS, Result.PENDING,
                        "soft_budget_fps_step", in.currentTargetFps(), nextFps, null, null, in.nowNs()),
                        false, false);
            }
        }

        // 2. Experimental Apple Push throttling / request pacing (ONLY if user authorized)
        if (isApple && prefs.experimentalApplePushControl()
                && (softBudgetExceeded || networkOrMixed || inputStressed)) {
            if (in.applePush().mode() == PushMode.DEFAULT_PUSH) {
                if (!in.appleIntervalRejected) {
                    int intervalMs = recommendedIntervalMs(in.currentTargetFps());
                    return new Plan(TrafficAction.applePushThrottle(
                            in.actionToken(), intervalMs, in.currentTargetFps(), in.nowNs()),
                            false, false);
                }
                if (!in.appleRequestPacedRejected) {
                    return new Plan(TrafficAction.applePushRequestPaced(
                            in.actionToken(), in.currentTargetFps(), in.nowNs()),
                            false, false);
                }
            }
        }

        // 3. Server single-display narrowing (ONLY if user authorized and ALL_DISPLAYS with SetDisplay)
        if (prefs.weakNetSingleDisplay()
                && (softBudgetExceeded || networkOrMixed)
                && in.displayScope() != null
                && in.displayScope().mode() == DisplayScopeStatus.ScopeMode.ALL_DISPLAYS
                && in.displayScope().serverSwitchSupported()
                && in.displayScope().totalDisplays() > 1
                && !in.displayScope().verifying()
                && !in.displayScope().serverIgnoredSwitch()
                && in.candidateSingleDisplayId() != null) {
            return new Plan(new TrafficAction(in.actionToken(), Kind.SWITCH_DISPLAY_SCOPE, Result.PENDING,
                    "single_display:" + in.candidateSingleDisplayId(),
                    in.currentTargetFps(), in.currentTargetFps(), in.candidateSingleDisplayId(), null, in.nowNs()),
                    false, false);
        }

        // 4. Automatic runtime encoding switch (strictly capability-verified & user-authorized, FR-07)
        if (prefs.autoEncoding() && prefs.experimentalRuntimeEncodingSwitch() && in.canAdjustEncoding()) {
            EncodingMode target = null;
            String detail = "";
            if (decoderOnly) {
                target = lighterDecodeMode(in.currentEncodingMode(), in.encodingCapabilities());
                if (target != null) {
                    detail = "decoder_pressure_to_" + target.name();
                }
            } else if (networkOrMixed || softBudgetExceeded) {
                target = selectVerifiedCompressionUpgrade(
                        in.currentEncodingMode(), isApple, in.encodingCapabilities(),
                        in.encodingStats(), prefs.experimentalRuntimeEncodingSwitch());
                if (target != null) {
                    detail = "verified_network_upgrade_to_" + target.name();
                }
            }
            if (target != null && target != in.currentEncodingMode()) {
                return new Plan(new TrafficAction(in.actionToken(), Kind.SWITCH_ENCODING, Result.PENDING,
                        detail, in.currentTargetFps(), in.currentTargetFps(), null, target, in.nowNs()),
                        false, false);
            }
        }

        // 5. No further authorized server-side lever available -> report truthful server limit / budget status
        boolean serverLimited = isApple && !in.applePush().isEffectiveAppleControl();
        if (softBudgetExceeded) {
            return new Plan(new TrafficAction(in.actionToken(), Kind.SOFT_BUDGET_UNREACHABLE,
                    Result.UNSUPPORTED, "server_limits_traffic_reduction",
                    in.currentTargetFps(), in.currentTargetFps(), null, null, in.nowNs()),
                    true, true);
        }
        return Plan.none(serverLimited, false);
    }

    private static boolean hasAnyServerTrafficLever(Input in, TrafficControlPreferences prefs) {
        boolean isApple = in.applePush() != null && in.applePush().isApplePush();
        if (!isApple && in.quality().fixedFps() == 0 && in.currentTargetFps() > in.quality().mode().minimumFps) {
            return true;
        }
        if (isApple && prefs.experimentalApplePushControl()
                && in.applePush().mode() == PushMode.DEFAULT_PUSH
                && (!in.appleIntervalRejected || !in.appleRequestPacedRejected)) {
            return true;
        }
        if (prefs.weakNetSingleDisplay() && in.displayScope() != null
                && in.displayScope().mode() == DisplayScopeStatus.ScopeMode.ALL_DISPLAYS
                && in.displayScope().serverSwitchSupported()
                && in.displayScope().totalDisplays() > 1
                && !in.displayScope().serverIgnoredSwitch()) {
            return true;
        }
        return prefs.autoEncoding() && prefs.experimentalRuntimeEncodingSwitch()
                && selectVerifiedCompressionUpgrade(in.currentEncodingMode(), isApple,
                in.encodingCapabilities(), in.encodingStats(), true) != null;
    }

    private static EncodingMode lighterDecodeMode(EncodingMode current, EncodingCapabilities caps) {
        if (caps == null) return null;
        boolean onMvs = current == EncodingMode.ARD_MVS_PREFERRED || caps.observedArdMvs();
        if (!onMvs) return null;
        if (isLocallyUsable(caps, EncodingCapabilities.ENCODING_ZRLE)) {
            return EncodingMode.ZRLE_PREFERRED;
        }
        if (isLocallyUsable(caps, EncodingCapabilities.ENCODING_ZLIB)) {
            return EncodingMode.COMPATIBLE;
        }
        return null;
    }

    /**
     * Capability-verified, non-hardcoded compression upgrade selector (FR-07 / BUG-05 / RT-20..21).
     *
     * <p>Never assumes {@code MVS > Thousands > ZRLE > Zlib} unconditionally and NEVER selects an
     * encoding merely because {@code !failed}. Only candidates with explicit
     * {@link VerificationLevel#DEVICE_VERIFIED} (or live {@link VerificationLevel#SESSION_OBSERVED}
     * with healthy decode latency under experimental authorization) are eligible.
     */
    private static EncodingMode selectVerifiedCompressionUpgrade(EncodingMode current,
                                                                 boolean appleServer,
                                                                 EncodingCapabilities caps,
                                                                 EncodingStatistics stats,
                                                                 boolean experimentalAuthorized) {
        if (caps == null) return null;
        EncodingMode mode = current == null ? EncodingMode.AUTO : current;
        if (mode == EncodingMode.AUTO || mode == EncodingMode.ARD_MVS_PREFERRED) {
            return null; // Already prioritizing highest verified compression: never downgrade on network stress.
        }
        boolean allowSessionObserved = experimentalAuthorized;
        boolean decodeHealthy = stats == null || stats.overallDecodeP95Ms() < 0L
                || stats.overallDecodeP95Ms() <= HEALTHY_DECODE_P95_MS;

        EncodingMode bestMode = null;
        double bestScore = -1.0;

        // Evaluate eligible candidates based on verification level & observed metrics (no blind hardcoded MVS jump!)
        if (mode != EncodingMode.ZRLE_PREFERRED
                && isEligibleUpgrade(caps, EncodingCapabilities.ENCODING_ZRLE, false, appleServer,
                allowSessionObserved && decodeHealthy)) {
            double score = candidateScore(EncodingCapabilities.ENCODING_ZRLE, caps, stats);
            if (score > bestScore) {
                bestScore = score;
                bestMode = EncodingMode.ZRLE_PREFERRED;
            }
        }
        if (appleServer && mode != EncodingMode.ARD_THOUSANDS_PREFERRED
                && isEligibleUpgrade(caps, EncodingCapabilities.ENCODING_ARD_THOUSANDS, true, appleServer,
                allowSessionObserved && decodeHealthy)) {
            double score = candidateScore(EncodingCapabilities.ENCODING_ARD_THOUSANDS, caps, stats);
            if (score > bestScore) {
                bestScore = score;
                bestMode = EncodingMode.ARD_THOUSANDS_PREFERRED;
            }
        }
        if (appleServer
                && isEligibleUpgrade(caps, EncodingCapabilities.ENCODING_ARD_MVS, true, appleServer,
                allowSessionObserved && decodeHealthy)) {
            double score = candidateScore(EncodingCapabilities.ENCODING_ARD_MVS, caps, stats);
            if (score > bestScore) {
                bestScore = score;
                bestMode = EncodingMode.ARD_MVS_PREFERRED;
            }
        }
        return bestMode;
    }

    private static boolean isLocallyUsable(EncodingCapabilities caps, int encodingId) {
        if (!caps.clientSupported().contains(encodingId)) return false;
        VerificationLevel lvl = caps.verificationLevel(encodingId);
        return lvl != VerificationLevel.FAILED && lvl != VerificationLevel.UNSUPPORTED
                && !caps.failed().contains(encodingId);
    }

    private static boolean isEligibleUpgrade(EncodingCapabilities caps, int encodingId,
                                             boolean requiresAppleServer, boolean appleServer,
                                             boolean allowSessionObserved) {
        if (requiresAppleServer && (!appleServer || !caps.appleServer())) return false;
        if (!isLocallyUsable(caps, encodingId)) return false;
        VerificationLevel level = caps.verificationLevel(encodingId);
        if (level == VerificationLevel.DEVICE_VERIFIED) return true;
        return allowSessionObserved && level == VerificationLevel.SESSION_OBSERVED;
    }

    private static double candidateScore(int encodingId, EncodingCapabilities caps, EncodingStatistics stats) {
        // Prefer DEVICE_VERIFIED over SESSION_OBSERVED; incorporate measured savings & decode cost when observed.
        double score = caps.verificationLevel(encodingId) == VerificationLevel.DEVICE_VERIFIED ? 100.0 : 50.0;
        if (stats != null && stats.entries() != null) {
            for (EncodingStatistics.Entry e : stats.entries()) {
                if (e.encodingId() == encodingId && e.rectangleCount() > 0L) {
                    if (e.rawReferenceBytes() > 0L && e.payloadBytes() > 0L) {
                        double savings = 1.0 - ((double) e.payloadBytes() / (double) e.rawReferenceBytes());
                        score += Math.max(0.0, Math.min(1.0, savings)) * 30.0;
                    }
                    if (e.decodeP95Ms() > HEALTHY_DECODE_P95_MS) {
                        score -= 40.0;
                    }
                    return score;
                }
            }
        }
        return score;
    }

    private static int lowerFps(int current, int minFps) {
        int idx = Arrays.binarySearch(RATES, FrameRate.normalize(current));
        if (idx <= 0) return Math.max(minFps, RATES[0]);
        return Math.max(minFps, RATES[idx - 1]);
    }

    private static int recommendedIntervalMs(int targetFps) {
        int clampedFps = Math.max(2, Math.min(15, targetFps));
        return Math.max(100, Math.min(1000, 1000 / clampedFps));
    }
}
