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

/**
 * Pure-Java decision policy for v0.15.0 adaptive traffic control (FR-08, FR-09).
 *
 * <p>Selects at most ONE control action per adjustment step, strictly obeying user authorizations,
 * capability verification boundaries, and red-line safeguards:
 * <ul>
 *   <li>Never downgrades an efficient encoding on ordinary network pressure.</li>
 *   <li>Never mutates Apple Push fields unless {@code experimentalApplePushControl} is ON.</li>
 *   <li>Never auto-narrows display scope unless {@code weakNetSingleDisplay} is ON and server
 *       {@code SetDisplay} is supported.</li>
 *   <li>Never switches runtime encoding unless {@code autoEncoding} AND
 *       {@code experimentalRuntimeEncodingSwitch} are ON.</li>
 * </ul>
 */
public final class AdaptiveTrafficPolicy {
    private static final int[] RATES = FrameRate.values();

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
            EncodingMode currentEncodingMode,
            int currentTargetFps,
            boolean canAdjustNormal,
            boolean canAdjustEncoding,
            long actionToken,
            long nowNs) { }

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
                    return new Plan(new TrafficAction(in.actionToken(), Kind.ADJUST_APPLE_PUSH, Result.PENDING,
                            "THROTTLED_PUSH:" + intervalMs, in.currentTargetFps(), in.currentTargetFps(),
                            null, null, in.nowNs()), false, false);
                }
                if (!in.appleRequestPacedRejected) {
                    return new Plan(new TrafficAction(in.actionToken(), Kind.ADJUST_APPLE_PUSH, Result.PENDING,
                            "REQUEST_PACED", in.currentTargetFps(), in.currentTargetFps(),
                            null, null, in.nowNs()), false, false);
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

        // 4. Automatic runtime encoding switch (ONLY if BOTH autoEncoding & experimentalRuntimeEncodingSwitch ON)
        if (prefs.autoEncoding() && prefs.experimentalRuntimeEncodingSwitch() && in.canAdjustEncoding()) {
            EncodingMode target = null;
            String detail = "";
            if (decoderOnly) {
                // Pure CPU decode bottleneck on heavy MVS -> lighten decoder to ZRLE
                if (in.currentEncodingMode() == EncodingMode.ARD_MVS_PREFERRED
                        || (in.encodingCapabilities() != null && in.encodingCapabilities().observedArdMvs())) {
                    target = EncodingMode.ZRLE_PREFERRED;
                    detail = "decoder_pressure_to_zrle";
                }
            } else if (networkOrMixed || softBudgetExceeded) {
                // Network / soft-budget pressure: ONLY upgrade compression efficiency, NEVER downgrade!
                target = higherCompressionMode(in.currentEncodingMode(), isApple, in.encodingCapabilities());
                if (target != null) {
                    detail = "network_upgrade_to_" + target.name();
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
                && higherCompressionMode(in.currentEncodingMode(), isApple, in.encodingCapabilities()) != null;
    }

    private static EncodingMode higherCompressionMode(EncodingMode current, boolean appleServer,
                                                      EncodingCapabilities caps) {
        EncodingMode mode = current == null ? EncodingMode.AUTO : current;
        boolean mvsFailed = caps != null && caps.failed().contains(EncodingCapabilities.ENCODING_ARD_MVS);
        boolean zrleFailed = caps != null && caps.failed().contains(EncodingCapabilities.ENCODING_ZRLE);
        if (mode == EncodingMode.COMPATIBLE) {
            if (appleServer && !mvsFailed) return EncodingMode.ARD_MVS_PREFERRED;
            if (!zrleFailed) return EncodingMode.ZRLE_PREFERRED;
            return null;
        }
        if ((mode == EncodingMode.ZRLE_PREFERRED || mode == EncodingMode.ARD_THOUSANDS_PREFERRED)
                && appleServer && !mvsFailed) {
            return EncodingMode.ARD_MVS_PREFERRED;
        }
        // AUTO and ARD_MVS_PREFERRED already prioritize highest available compression: never downgrade!
        return null;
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
