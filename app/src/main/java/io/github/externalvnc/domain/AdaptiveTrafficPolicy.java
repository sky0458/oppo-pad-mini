package io.github.externalvnc.domain;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficAction.Kind;
import io.github.externalvnc.common.TrafficAction.Result;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressure.Type;
import java.util.Arrays;

import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.EncodingCapabilities.VerificationLevel;

/**
 * Pure-Java decision policy for adaptive traffic control (FR-07, FR-08, FR-09, BUG-05).
 *
 * <p>Selects at most ONE control action per adjustment step, strictly obeying user authorizations,
 * explicit capability verification boundaries, and red-line safeguards:
 * <ul>
 *   <li>Never downgrades an efficient encoding on ordinary network pressure.</li>
 *   <li>Never selects an unverified encoding (e.g., MVS merely because {@code !failed}) for
 *       automatic encoding upgrades; requires local support, server compatibility, user
 *       authorization, and {@link VerificationLevel#DEVICE_VERIFIED} with comparable healthy metrics.</li>
 *   <li>Emits strongly typed {@link TrafficAction.ApplePushCommand} actions with zero string
 *       parsing.</li>
 * </ul>
 */
public final class AdaptiveTrafficPolicy {
    private static final int[] RATES = FrameRate.values();
    private static final EncodingMode[] COMPRESSION_CANDIDATES = {
            EncodingMode.ZRLE_PREFERRED, EncodingMode.ARD_THOUSANDS_PREFERRED
    };
    private static final long HEALTHY_DECODE_P95_MS = 80L;
    private static final int MIN_ENCODING_SAMPLES = 3;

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
                target = lighterDecodeMode(in.currentEncodingMode(), in.encodingCapabilities(), in.encodingStats());
                if (target != null) {
                    detail = "decoder_pressure_to_" + target.name();
                }
            } else if (networkOrMixed || softBudgetExceeded) {
                target = selectVerifiedCompressionUpgrade(
                        in.currentEncodingMode(), isApple, in.encodingCapabilities(),
                        in.encodingStats());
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
                in.encodingCapabilities(), in.encodingStats()) != null;
    }

    private static EncodingMode lighterDecodeMode(EncodingMode current, EncodingCapabilities caps,
                                                EncodingStatistics stats) {
        if (caps == null || !caps.policyConfirmed() || stats == null || current == null
                || stats.overallDecodeP95Ms() < 0) return null;
        EncodingStatistics.Entry prior = sample(stats, primary(current));
        if (prior == null || prior.rectangleCount() < MIN_ENCODING_SAMPLES || prior.decodeP95Ms() < 0) return null;
        if (fasterCandidate(caps, stats, prior, EncodingCapabilities.ENCODING_ZRLE)) {
            return EncodingMode.ZRLE_PREFERRED;
        }
        return fasterCandidate(caps, stats, prior, EncodingCapabilities.ENCODING_ZLIB)
                ? EncodingMode.COMPATIBLE : null;
    }

    private static boolean fasterCandidate(EncodingCapabilities caps, EncodingStatistics stats,
                                           EncodingStatistics.Entry prior, int id) {
        if (prior.encodingId() == id || !caps.clientSupported().contains(id) || !caps.isDeviceVerified(id)) return false;
        EncodingStatistics.Entry trial = sample(stats, id);
        return healthy(trial) && sameSampleSize(prior, trial) && trial.decodeP95Ms() < prior.decodeP95Ms();
    }

    /**
     * Capability-verified, non-hardcoded compression upgrade selector (FR-07 / BUG-05 / RT-20..21).
     *
     * <p>Never assumes {@code MVS > Thousands > ZRLE > Zlib} unconditionally and NEVER selects an
     * encoding merely because {@code !failed}. Only candidates with explicit
     * {@link VerificationLevel#DEVICE_VERIFIED} and comparable healthy sample evidence are eligible.
     */
    private static EncodingMode selectVerifiedCompressionUpgrade(EncodingMode current,
                                                                 boolean appleServer,
                                                                 EncodingCapabilities caps,
                                                                 EncodingStatistics stats) {
        if (caps == null || !caps.policyConfirmed() || stats == null
                || stats.overallDecodeP95Ms() < 0 || stats.overallDecodeP95Ms() > HEALTHY_DECODE_P95_MS) return null;
        EncodingMode mode = current == null ? EncodingMode.COMPATIBLE : current.resolveDefault();
        EncodingStatistics.Entry prior = sample(stats, primary(mode));
        if (!healthy(prior)) return null;
        EncodingMode best = null;
        long lowestBytes = prior.payloadBytes();
        for (EncodingMode candidate : COMPRESSION_CANDIDATES) {
            if (candidate == mode || !serverSupports(candidate, appleServer, caps)) continue;
            int id = primary(candidate);
            if (!caps.clientSupported().contains(id) || !caps.isDeviceVerified(id)) continue;
            EncodingStatistics.Entry trial = sample(stats, id);
            if (healthy(trial) && sameSampleSize(prior, trial) && trial.payloadBytes() < lowestBytes) {
                best = candidate;
                lowestBytes = trial.payloadBytes();
            }
        }
        return best;
    }

    private static boolean serverSupports(EncodingMode target, boolean appleServer, EncodingCapabilities caps) {
        return !target.isExperimental() || (appleServer && caps.appleServer());
    }

    private static int primary(EncodingMode mode) {
        return switch (mode) {
            case AUTO, COMPATIBLE -> EncodingCapabilities.ENCODING_ZLIB;
            case ZRLE_PREFERRED -> EncodingCapabilities.ENCODING_ZRLE;
            case ARD_THOUSANDS_PREFERRED -> EncodingCapabilities.ENCODING_ARD_THOUSANDS;
            case ARD_MVS_PREFERRED -> EncodingCapabilities.ENCODING_ARD_MVS;
        };
    }

    private static EncodingStatistics.Entry sample(EncodingStatistics stats, int id) {
        for (EncodingStatistics.Entry candidate : stats.entries()) {
            if (candidate.encodingId() == id) return candidate;
        }
        return null;
    }

    private static boolean healthy(EncodingStatistics.Entry sample) {
        return sample != null && sample.rectangleCount() >= MIN_ENCODING_SAMPLES
                && sample.decodeErrors() == 0 && sample.decodeP95Ms() >= 0
                && sample.decodeP95Ms() <= HEALTHY_DECODE_P95_MS && sample.comparableCompression();
    }

    private static boolean sameSampleSize(EncodingStatistics.Entry prior, EncodingStatistics.Entry trial) {
        // Comparing matched observations is conservative. A ranking derived from codec names
        // cannot establish a traffic benefit. Stateful MVS needs a separate device benchmark.
        return trial.rawReferenceBytes() == prior.rawReferenceBytes()
                && trial.pixelCount() == prior.pixelCount()
                && trial.rectangleCount() == prior.rectangleCount();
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
