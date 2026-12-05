package io.github.externalvnc.controller;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import io.github.externalvnc.R;
import io.github.externalvnc.app.VncApplication;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlMode.ApplePushCapability;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.fixture.LoopbackDesktop;
import io.github.externalvnc.service.SessionService;
import java.util.Collections;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

/**
 * RT-30: Truthful UI status rendering in {@link ViewerActivity} for every Apple Push verification
 * phase ({@code WAITING_SEND}, {@code WAITING_VERIFY}, {@code ROLLING_BACK}, {@code INCONCLUSIVE},
 * {@code UNSUPPORTED}, {@code EFFECTIVE}), {@code SOFT_BUDGET_UNREACHABLE}, and
 * {@code PAUSED_BY_RECOVERY}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ViewerTrafficStatusTruthfulnessTest {

    private static void idleUntil(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(8);
        }
        assertTrue("Timed out waiting for viewer/session condition", condition.getAsBoolean());
    }

    private static Button findButton(View view, String label) {
        if (view instanceof Button && ((Button) view).getText().toString().equals(label)) return (Button) view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                Button match = findButton(group.getChildAt(i), label);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static SessionService.TransportStatus withTraffic(SessionService.TransportStatus base,
                                                              TrafficControlStatus tc) {
        return new SessionService.TransportStatus(
                base.epoch(), base.sync(), base.health(), true, base.fastColor(), base.targetFps(),
                base.awaitingRefresh(), base.inputCongested(), base.retryAttempt(), base.retrySeconds(),
                base.sample(), base.degraded(), base.lastAdjustment(), base.previousFps(),
                base.progress(), base.encoding(), base.encodingStats(), base.pipeline(),
                base.recovery(), base.traffic(), tc);
    }

    @Test public void rt30_viewerActivityTruthfullyRendersAllTrafficAndApplePushPhases() throws Exception {
        VncApplication app = (VncApplication) RuntimeEnvironment.getApplication();
        try (LoopbackDesktop server = LoopbackDesktop.appleServer()) {
            ConnectionProfile profile = app.profiles().save(null, "TruthfulMac", "127.0.0.1",
                    Integer.toString(server.port()), "", AuthMode.AUTO, ConnectionMode.DIRECT, "", false);
            long sessionId = app.sessions().start(profile.id, null);
            idleUntil(() -> app.sessions().state() == SessionService.State.CONNECTED);
            Intent intent = ViewerActivity.sessionIntent(app, sessionId);

            try (ActivityController<ViewerActivity> window = Robolectric
                    .buildActivity(ViewerActivity.class, intent).setup().windowFocusChanged(true)) {
                ViewerActivity activity = window.get();
                idleUntil(() -> app.sessions().frameSync() == FrameSyncState.SYNCED);

                // Open sidebar and expanded diagnostics panel
                assertTrue(activity.findViewById(R.id.session_tools).performClick());
                assertTrue(activity.findViewById(R.id.tools_quality).performClick());
                shadowOf(Looper.getMainLooper()).idle();
                Button showDiag = findButton(activity.getWindow().getDecorView(),
                        activity.getString(R.string.quality_show_diagnostics));
                assertTrue(showDiag != null && showDiag.performClick());
                shadowOf(Looper.getMainLooper()).idle();

                TextView fpsStatus = ReflectionHelpers.getField(activity, "fpsStatus");
                TextView advStats = ReflectionHelpers.getField(activity, "advancedStats");
                SessionService.TransportStatus base = app.sessions().transportStatus();

                // 1) WAITING_SEND must NEVER show throttled/effective
                ApplePushStatus waitingSend = new ApplePushStatus(
                        PushMode.DEFAULT_PUSH, false, 0, 0, 0, 8, 4,
                        EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY), false, false,
                        "queued", VerificationPhase.WAITING_SEND);
                TrafficAction pendingAction = TrafficAction.applePushThrottle(1L, 120, 10, 1L);
                activity.onTransportStatus(withTraffic(base, new TrafficControlStatus(
                        TrafficControlStatus.State.ADJUSTING, TrafficPressure.initial(), waitingSend,
                        DisplayScopeStatus.initial(), pendingAction, 0.0, false,
                        false, false, true, false, false)));
                String s1 = fpsStatus.getText().toString();
                assertTrue(s1, s1.contains(activity.getString(R.string.traffic_sidebar_apple_push_waiting_send)));
                assertTrue(s1, s1.contains(activity.getString(R.string.traffic_sidebar_action_pending)));
                assertFalse(s1, s1.contains("实验节流"));
                assertTrue(advStats.getText().toString().contains("DEFAULT_PUSH/WAITING_SEND"));

                // 2) WAITING_VERIFY must show verifying, never falsely effective
                ApplePushStatus verifying = new ApplePushStatus(
                        PushMode.THROTTLED_PUSH, false, 120, 0, 0, 8, 4,
                        EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY), true, false,
                        "verifying", VerificationPhase.WAITING_VERIFY);
                activity.onTransportStatus(withTraffic(base, new TrafficControlStatus(
                        TrafficControlStatus.State.VERIFYING, TrafficPressure.initial(), verifying,
                        DisplayScopeStatus.initial(),
                        pendingAction.withResult(TrafficAction.Result.VERIFYING, "verifying", 2L),
                        0.0, false, false, false, true, false, false)));
                String s2 = fpsStatus.getText().toString();
                assertTrue(s2, s2.contains(activity.getString(R.string.traffic_sidebar_apple_push_verifying)));
                assertTrue(s2, s2.contains(activity.getString(R.string.traffic_sidebar_action_verifying)));
                assertFalse(s2, s2.contains("实验节流"));
                assertTrue(advStats.getText().toString().contains("THROTTLED_PUSH/WAITING_VERIFY"));

                // 3) ROLLING_BACK must show rolling back truthfully
                ApplePushStatus rollingBack = new ApplePushStatus(
                        PushMode.DEFAULT_PUSH, false, 0, 0, 0, 8, 4,
                        EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY), false, false,
                        "rollback_pending", VerificationPhase.ROLLING_BACK);
                activity.onTransportStatus(withTraffic(base, new TrafficControlStatus(
                        TrafficControlStatus.State.ROLLING_BACK, TrafficPressure.initial(), rollingBack,
                        DisplayScopeStatus.initial(),
                        pendingAction.withResult(TrafficAction.Result.ROLLED_BACK, "rollback", 3L),
                        0.0, false, false, false, true, false, false)));
                String s3 = fpsStatus.getText().toString();
                assertTrue(s3, s3.contains(activity.getString(R.string.traffic_sidebar_apple_push_rolling_back)));
                assertFalse(s3, s3.contains("实验节流"));
                assertTrue(advStats.getText().toString().contains("DEFAULT_PUSH/ROLLING_BACK"));

                // 4) INCONCLUSIVE (idle desktop drop) must NOT claim effective or unsupported
                ApplePushStatus inconclusive = new ApplePushStatus(
                        PushMode.DEFAULT_PUSH, false, 0, 0, 0, 8, 4,
                        EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY), false, false,
                        "idle_screen", VerificationPhase.INCONCLUSIVE);
                activity.onTransportStatus(withTraffic(base, new TrafficControlStatus(
                        TrafficControlStatus.State.COOLDOWN, TrafficPressure.initial(), inconclusive,
                        DisplayScopeStatus.initial(), TrafficAction.none(),
                        0.0, false, false, false, true, false, false)));
                String s4 = fpsStatus.getText().toString();
                assertTrue(s4, s4.contains(activity.getString(R.string.traffic_sidebar_apple_push_inconclusive)));
                assertFalse(s4, s4.contains("实验节流"));
                assertFalse(s4, s4.contains("服务端不支持"));
                assertTrue(advStats.getText().toString().contains("DEFAULT_PUSH/INCONCLUSIVE"));

                // 5) UNSUPPORTED + SOFT_BUDGET_UNREACHABLE
                ApplePushStatus unsupported = new ApplePushStatus(
                        PushMode.DEFAULT_PUSH, false, 0, 0, 0, 8, 4,
                        EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY, ApplePushCapability.UNSUPPORTED),
                        false, true, "server_ignored", VerificationPhase.UNSUPPORTED);
                activity.onTransportStatus(withTraffic(base, new TrafficControlStatus(
                        TrafficControlStatus.State.STABLE, TrafficPressure.initial(), unsupported,
                        DisplayScopeStatus.initial(),
                        pendingAction.withResult(TrafficAction.Result.UNSUPPORTED, "unsupported", 4L),
                        5.0, true, false, false, true, false, true)));
                String s5 = fpsStatus.getText().toString();
                assertTrue(s5, s5.contains(activity.getString(R.string.traffic_sidebar_apple_push_unsupported)));
                assertTrue(s5, s5.contains(activity.getString(R.string.traffic_sidebar_budget_unreachable, 5.0)));
                assertTrue(s5, s5.contains(activity.getString(R.string.traffic_sidebar_action_unsupported,
                        TrafficAction.Kind.ADJUST_APPLE_PUSH.name())));
                assertFalse(s5, s5.contains("实验节流"));

                // 6) PAUSED_BY_RECOVERY truthfully reports paused status
                activity.onTransportStatus(withTraffic(base, new TrafficControlStatus(
                        TrafficControlStatus.State.PAUSED_BY_RECOVERY, TrafficPressure.initial(),
                        ApplePushStatus.defaultPush(8, 4), DisplayScopeStatus.initial(),
                        TrafficAction.none(), 0.0, false, false, false, false, false, false)));
                String s6 = fpsStatus.getText().toString();
                assertTrue(s6, s6.contains(activity.getString(R.string.traffic_sidebar_paused_recovery)));

                // 7) Verified EFFECTIVE THROTTLED_PUSH renders throttled status truthfully
                ApplePushStatus effective = new ApplePushStatus(
                        PushMode.THROTTLED_PUSH, false, 120, 0, 0, 8, 4,
                        EnumSet.of(ApplePushCapability.INTERVAL_CONTROL_VERIFIED),
                        false, false, "verified", VerificationPhase.EFFECTIVE);
                activity.onTransportStatus(withTraffic(base, new TrafficControlStatus(
                        TrafficControlStatus.State.STABLE, TrafficPressure.initial(), effective,
                        DisplayScopeStatus.initial(),
                        pendingAction.withResult(TrafficAction.Result.EFFECTIVE, "verified", 5L),
                        0.0, false, false, false, true, false, false)));
                String s7 = fpsStatus.getText().toString();
                assertTrue(s7, s7.contains(activity.getString(R.string.traffic_sidebar_apple_push_throttled, 120)));
                assertTrue(s7, s7.contains(activity.getString(R.string.traffic_sidebar_action_effective,
                        TrafficAction.Kind.ADJUST_APPLE_PUSH.name())));
                assertTrue(advStats.getText().toString().contains("THROTTLED_PUSH/EFFECTIVE"));

                // Unverified THROTTLED_PUSH without capability must NEVER render as throttled
                ApplePushStatus unverifiedClaim = new ApplePushStatus(
                        PushMode.THROTTLED_PUSH, false, 120, 0, 0, 8, 4,
                        Collections.emptySet(), false, false, "unverified", VerificationPhase.IDLE);
                activity.onTransportStatus(withTraffic(base, new TrafficControlStatus(
                        TrafficControlStatus.State.STABLE, TrafficPressure.initial(), unverifiedClaim,
                        DisplayScopeStatus.initial(), TrafficAction.none(),
                        0.0, false, false, false, true, false, false)));
                String s8 = fpsStatus.getText().toString();
                assertTrue(s8, s8.contains(activity.getString(R.string.traffic_sidebar_apple_push_default)));
                assertFalse(s8, s8.contains("实验节流"));
            }
        }
    }
}
