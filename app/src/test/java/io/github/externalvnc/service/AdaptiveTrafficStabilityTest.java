package io.github.externalvnc.service;

import static io.github.externalvnc.EncodingPolicySamples.observation;
import static io.github.externalvnc.EncodingPolicySamples.samples;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingCapabilities.VerificationLevel;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TrafficPressure;
import io.github.externalvnc.common.TrafficPressureReason;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.AdaptiveTrafficController;
import io.github.externalvnc.domain.AdaptiveTrafficPolicy;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.TrafficAdjustmentBudget;
import io.github.externalvnc.domain.TrafficPressureEvaluator;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.repo.ViewerSettingsStore;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Regression suite covering FR-07, FR-08, FR-09, FR-10 (BUG-05, BUG-08, BUG-09, BUG-10):
 * RT-20, RT-21, RT-22, RT-23, RT-24, RT-25, RT-26.
 */
public class AdaptiveTrafficStabilityTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    @Test public void rt20AndRt21AndRt48AndRt49_policyRequiresDeviceEvidenceAndMeasuredSamples() {
        AdaptiveTrafficPolicy policy = new AdaptiveTrafficPolicy();
        EncodingCapabilities unverified = new EncodingCapabilities(
                EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, true, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16, 1002, 1011)),
                Arrays.asList(6, 1, 0), Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                0, EncodingCapabilities.FallbackReason.NONE);
        TrafficPressure netSevere = new TrafficPressure(
                TrafficPressure.Type.NETWORK_PRESSURE, TrafficPressure.Level.SEVERE,
                TrafficPressureReason.SLOW_NETWORK_PROGRESS,
                true, false, false, false, 3, 0, true, false, 10 * SEC);
        TrafficEstimate est = new TrafficEstimate(TrafficEstimate.State.ACTIVE, 10_000L, 4_000_000L, 0L,
                3.2, 0.0, 24.0, 1440.0, 4_000_000L, 0L);
        TrafficControlPreferences prefs = new TrafficControlPreferences(true, false, 0.0, false, true);
        var measured = samples(10L,
                observation(EncodingCapabilities.ENCODING_ZLIB, 2000L, 12L),
                observation(EncodingCapabilities.ENCODING_ZRLE, 1000L, 14L));

        // RT-20: Unverified MVS/ZRLE/Thousands (only IMPLEMENTED, NOT DEVICE_VERIFIED) must NOT be selected!
        var planUnverified = policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, QualitySettings.Color.RGB565, true),
                prefs, netSevere, est, false, ApplePushStatus.defaultPush(1920, 1080),
                false, false, DisplayScopeStatus.initial(), null,
                unverified.withObserved(EncodingCapabilities.ENCODING_ZRLE), measured,
                EncodingMode.COMPATIBLE, 5, true, true, 1L, 10 * SEC));
        assertEquals("RT-20: Unverified encodings must NOT be auto-selected purely because !failed",
                TrafficAction.Kind.NONE, planUnverified.action().kind());

        // RT-21: Explicitly DEVICE_VERIFIED ZRLE is cleanly eligible, while unverified MVS is still excluded!
        EncodingCapabilities zrleVerified = unverified.withVerificationLevel(
                EncodingCapabilities.ENCODING_ZRLE, VerificationLevel.DEVICE_VERIFIED);
        assertEquals(TrafficAction.Kind.NONE, policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, QualitySettings.Color.RGB565, true),
                prefs, netSevere, est, false, ApplePushStatus.defaultPush(1920, 1080),
                false, false, DisplayScopeStatus.initial(), null, zrleVerified, null,
                EncodingMode.COMPATIBLE, 5, true, true, 2L, 10 * SEC)).action().kind());
        assertEquals(TrafficAction.Kind.NONE, policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, QualitySettings.Color.RGB565, true),
                prefs, netSevere, est, false, ApplePushStatus.defaultPush(1920, 1080),
                false, false, DisplayScopeStatus.initial(), null, zrleVerified,
                samples(-1L, observation(EncodingCapabilities.ENCODING_ZLIB, 1000L, -1L)),
                EncodingMode.COMPATIBLE, 5, true, true, 2L, 10 * SEC)).action().kind());
        var planZrle = policy.chooseAdditionalAction(new AdaptiveTrafficPolicy.Input(
                new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, QualitySettings.Color.RGB565, true),
                prefs, netSevere, est, false, ApplePushStatus.defaultPush(1920, 1080),
                false, false, DisplayScopeStatus.initial(), null, zrleVerified, measured,
                EncodingMode.COMPATIBLE, 5, true, true, 2L, 10 * SEC));
        assertEquals(TrafficAction.Kind.SWITCH_ENCODING, planZrle.action().kind());
        assertEquals(EncodingMode.ZRLE_PREFERRED, planZrle.action().targetEncoding());
    }

    @Test public void automaticCompressionRequiresAComparableHealthyObservedGain() {
        int zlib = EncodingCapabilities.ENCODING_ZLIB, zrle = EncodingCapabilities.ENCODING_ZRLE;
        EncodingCapabilities verified = new EncodingCapabilities(
                EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, false, "RGB565",
                Set.of(0, 1, zlib, zrle), List.of(zlib, 1, 0), Set.of(), Set.of(zlib), Set.of(), 0, null)
                .withVerificationLevel(zrle, VerificationLevel.DEVICE_VERIFIED);
        var previous = observation(zlib, 2000L, 12L);
        var matching = observation(zrle, 1000L, 14L);
        for (var trial : List.of(observation(zrle, 2000L, 14L), observation(zrle, 1000L, -1L),
                observation(zrle, 1000L, 90L),
                new EncodingStatistics.Entry(zrle, "ZRLE", 5, 4096, 1000, 16_384, 1, 2, 10, 13, 0, 0, 0, 0),
                new EncodingStatistics.Entry(zrle, "ZRLE", 5, 8192, 1000, 8192, 1, 2, 10, 13, 0, 0, 0, 0),
                new EncodingStatistics.Entry(zrle, "ZRLE", 4, 4096, 1000, 8192, 1, 2, 10, 13, 0, 0, 0, 0),
                new EncodingStatistics.Entry(zrle, "ZRLE", 2, 4096, 1000, 8192, 1, 2, 10, 13, 1, 0, 0, 0),
                new EncodingStatistics.Entry(zrle, "ZRLE", 5, 4096, 1000, 8192, 1, 2, 10, 13, 1, 0, 0, 0))) {
            assertEquals(trial.toString(), TrafficAction.Kind.NONE,
                    compressionDecision(verified, samples(16L, previous, trial)).kind());
        }
        assertEquals(TrafficAction.Kind.NONE, compressionDecision(verified, samples(16L, matching)).kind());
        assertEquals(TrafficAction.Kind.NONE, compressionDecision(verified, samples(81L, previous, matching)).kind());
        assertEquals(TrafficAction.Kind.NONE, compressionDecision(
                verified.withUnconfirmedPolicy(verified.advertised()), samples(16L, previous, matching)).kind());
        assertEquals(TrafficAction.Kind.NONE, compressionDecision(
                verified.withVerificationLevel(zrle, VerificationLevel.FAILED), samples(16L, previous, matching)).kind());
        assertEquals(EncodingMode.ZRLE_PREFERRED,
                compressionDecision(verified, samples(16L, previous, matching)).targetEncoding());
    }

    private static TrafficAction compressionDecision(EncodingCapabilities caps, EncodingStatistics stats) {
        var pressure = new TrafficPressure(TrafficPressure.Type.MIXED_PRESSURE, TrafficPressure.Level.SEVERE,
                TrafficPressureReason.SLOW_NETWORK_PROGRESS, true, true, false, false, 3, 0, true, false, 10 * SEC);
        var input = new AdaptiveTrafficPolicy.Input(
                new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, QualitySettings.Color.RGB565, true),
                new TrafficControlPreferences(true, false, 0.0, false, true), pressure,
                TrafficEstimate.paused(0, 0), false, ApplePushStatus.standardRfb(), false, false,
                DisplayScopeStatus.initial(), null, caps, stats, EncodingMode.COMPATIBLE, 5, true, true, 1, 10 * SEC);
        return new AdaptiveTrafficPolicy().chooseAdditionalAction(input).action();
    }

    @Test public void rt22_currentRuntimeEncodingModeUsesEncodingCapabilitiesSingleSourceOfTruth() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        Queue<Runnable> ui = new ArrayDeque<>();
        AtomicReference<DesktopEvents> evRef = new AtomicReference<>();
        ConnectionProfile p = new ConnectionProfile("p1", "Mac", "127.0.0.1", 5900, "",
                AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
        ViewerSettings vs = new ViewerSettings(true, true,
                new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true),
                EncodingMode.COMPATIBLE, TrafficControlPreferences.defaults(), 1f, 2f, 2.5f, 4f, .5f);
        AtomicReference<ViewerSettings> savedRef = new AtomicReference<>(vs);

        SessionService svc = new SessionService(
                new RemoteSession((prof, u, pw, m, ev) -> { evRef.set(ev); return new StubConn(); }),
                singleProfile(p), emptyPasswords(),
                new ViewerPreferences(new ViewerSettingsStore() {
                    @Override public ViewerSettings read(ViewerSettings d) { return savedRef.get(); }
                    @Override public void save(ViewerSettings s) { savedRef.set(s); }
                }),
                task -> {}, ui::add, (l, c, m) -> {}, e -> {}, clock::get, () -> 0.5, (d, t) -> () -> {});
        svc.attach(new SessionService.Observer() {
            @Override public void onState(SessionService.State state) { }
            @Override public void onFrame(SessionService.Frame frame) { }
            @Override public void onCursor(int x, int y) { }
            @Override public void onDisplaysChanged() { }
        });
        svc.start("p1", null);
        DesktopEvents ev = evRef.get();
        ev.onConnected("Mac", 16, 16);

        // Runtime switch commits ZRLE_PREFERRED on EncodingCapabilities while ViewerSettings stays COMPATIBLE!
        EncodingCapabilities switched = new EncodingCapabilities(
                EncodingMode.COMPATIBLE, EncodingMode.COMPATIBLE, false, "RGB565",
                new LinkedHashSet<>(Arrays.asList(0, 1, 6, 16)),
                Arrays.asList(6, 1, 0), Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                0, EncodingCapabilities.FallbackReason.NONE)
                .withRuntimeSwitchFlushed(EncodingMode.ZRLE_PREFERRED, Arrays.asList(16, 6, 1, 0))
                .withRuntimeSwitchCommitted(EncodingCapabilities.ENCODING_ZRLE);
        ev.onEncodingCapabilities(switched);
        drainUi(ui);

        assertEquals("RT-22: Runtime effective encoding must reflect EncodingCapabilities, not stale fallback",
                EncodingMode.ZRLE_PREFERRED, svc.currentRuntimeEncodingMode());
        assertEquals("User persisted ViewerSettings must never be silently overwritten by runtime switch",
                EncodingMode.COMPATIBLE, savedRef.get().encodingMode);
    }

    @Test public void rt23_verificationBlocksBaselineFpsSteppingUntilVerificationCompletes() {
        AdaptiveTrafficController ctrl = new AdaptiveTrafficController(
                new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true),
                30, new TrafficControlPreferences(true, true, 0.0, true, true));
        ApplePushStatus verifyingPush = new ApplePushStatus(
                PushMode.THROTTLED_PUSH, false, 200, 0, 0, 1920, 1080,
                Collections.emptySet(), true, false, "verifying", VerificationPhase.WAITING_VERIFY);
        SessionMetrics.Sample stressed = new SessionMetrics.Sample(2 * SEC, 200_000L, 0L, 6, 6, 6, 6, 0, 2,
                50, 0, 1, 4, 250, 0, 0, 5, 10, 80, 5, 5, 2, 4, 250, 10, 10, 80, 80, 5);

        var e1 = ctrl.evaluate(stressed, null, null, null, null, verifyingPush, false, false,
                DisplayScopeStatus.initial(), null, null, EncodingMode.COMPATIBLE, 30, false, 10 * SEC);
        var e2 = ctrl.evaluate(stressed, null, null, null, null, verifyingPush, false, false,
                DisplayScopeStatus.initial(), null, null, EncodingMode.COMPATIBLE, 30, false, 12 * SEC);
        assertEquals("RT-23: FPS must NEVER step down while Apple Push verification is active",
                30, e1.fpsDecision().fps());
        assertEquals("RT-23: FPS must remain held throughout active verification",
                30, e2.fpsDecision().fps());
        assertEquals(TrafficAction.Kind.NONE, e2.additionalAction().kind());
    }

    @Test public void rt24_togglingExperimentalFlagsOffCancelsInFlightSwitchAndPushImmediately() {
        AtomicLong clock = new AtomicLong(10 * SEC);
        Queue<Runnable> ui = new ArrayDeque<>();
        AtomicReference<DesktopEvents> evRef = new AtomicReference<>();
        AtomicInteger cancelSwitchCalls = new AtomicInteger();
        AtomicInteger rollbackPushCalls = new AtomicInteger();

        RemoteConnection stub = new StubConn() {
            @Override public void cancelRuntimeEncodingSwitch(String reason) { cancelSwitchCalls.incrementAndGet(); }
            @Override public boolean rollbackApplePush(String reason) { rollbackPushCalls.incrementAndGet(); return true; }
        };
        ConnectionProfile p = new ConnectionProfile("p1", "Mac", "127.0.0.1", 5900, "",
                AuthMode.AUTO, ConnectionMode.DIRECT, 0, 0);
        TrafficControlPreferences expOn = new TrafficControlPreferences(true, false, 0.0, true, true);
        ViewerSettings vs = new ViewerSettings(true, true,
                new QualitySettings(QualityMode.AUTO, 0, 0, QualitySettings.Color.RGB565, true),
                EncodingMode.COMPATIBLE, expOn, 1f, 2f, 2.5f, 4f, .5f);
        AtomicReference<ViewerSettings> savedRef = new AtomicReference<>(vs);

        SessionService svc = new SessionService(
                new RemoteSession((prof, u, pw, m, ev) -> { evRef.set(ev); return stub; }),
                singleProfile(p), emptyPasswords(),
                new ViewerPreferences(new ViewerSettingsStore() {
                    @Override public ViewerSettings read(ViewerSettings d) { return savedRef.get(); }
                    @Override public void save(ViewerSettings s) { savedRef.set(s); }
                }),
                task -> {}, ui::add, (l, c, m) -> {}, e -> {}, clock::get, () -> 0.5, (d, t) -> () -> {});
        svc.attach(new SessionService.Observer() {
            @Override public void onState(SessionService.State state) { }
            @Override public void onFrame(SessionService.Frame frame) { }
            @Override public void onCursor(int x, int y) { }
            @Override public void onDisplaysChanged() { }
        });
        svc.start("p1", null);
        DesktopEvents ev = evRef.get();
        ev.onNegotiated(AuthMode.AUTO, true, true);
        ev.onConnected("Mac", 16, 16);
        drainUi(ui);

        // User turns OFF both experimental toggles -> immediate cancellation & rollback!
        svc.changeTrafficPreferences(new TrafficControlPreferences(true, false, 0.0, false, false));
        assertEquals("RT-24: Turning off experimentalRuntimeEncodingSwitch must cancel immediately",
                1, cancelSwitchCalls.get());
        assertEquals("RT-24: Turning off experimentalApplePushControl must rollback immediately",
                1, rollbackPushCalls.get());
    }

    @Test public void rt25_postPayloadCpuDecodeClassifiesPureDecoderPressureNeverNetworkAndNoPercentileSubtraction() {
        TrafficPressureEvaluator eval = new TrafficPressureEvaluator();

        // 1. Missing pure decode metrics: NEVER fabricate DECODER_PRESSURE via decodeP95 - firstByteP90!
        SessionMetrics.Sample noStatsSample = new SessionMetrics.Sample(2 * SEC, 200_000L, 0L, 10, 10, 10, 10, 0, 0, 50,
                0, 1, 1, 5, 0, 0, 10, 180, 5, 2, 3, 2, 1, 5, 180, 180, 5, 5, 2);
        TrafficPressure pNoStats = eval.evaluate(noStatsSample, null,
                new TransportProgress(10, 10, 10, -1, -1, -1), null, 30, 10 * SEC);
        assertFalse("BUG-10: Must NOT fabricate decoder pressure from decodeP95 - firstByteP90",
                pNoStats.decoderStressed());

        // 2. Payload read completed in 10ms, followed by 260ms pure CPU decoding -> strictly DECODER_PRESSURE!
        AtomicLong now = new AtomicLong(10 * SEC);
        FramePipelineProgress pipe = new FramePipelineProgress(1L, now::get);
        pipe.rectangleProgress().start(EncodingCapabilities.ENCODING_ARD_MVS, 3840, 2160, 500_000L, now.get());
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
        pipe.rectangleProgress().payloadConsumed(500_000L, now.get());
        pipe.rectangleProgress().markPayloadCompleted(now.get());
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(260));
        pipe.rectangleProgress().decodeProgress(500_000L, 100L, now.get());

        SessionMetrics.Sample decodeSample = new SessionMetrics.Sample(2 * SEC, 500_000L, 0L, 4, 4, 4, 4, 0, 0, 50,
                0, 1, 1, 5, 0, 0, 10, 270, 5, 2, 3, 2, 1, 5, 270, 270, 5, 5, 2);
        TrafficPressure pPureCpu = eval.evaluate(decodeSample, null,
                new TransportProgress(260, 270, 270, 270, -1, -1), pipe.snapshot(now.get()), 20, now.get());
        assertEquals("RT-25: Post-payload slow CPU decode must classify strictly as DECODER_PRESSURE",
                TrafficPressure.Type.DECODER_PRESSURE, pPureCpu.type());
        assertTrue(pPureCpu.decoderStressed());
        assertFalse("RT-25: Must NOT misclassify post-payload CPU decode as NETWORK_PRESSURE",
                pPureCpu.networkStressed());
    }

    @Test public void rt26_syncAwareControlTransientHoldsAcrossSlowRefreshAndCapsAtHardCeiling() {
        TrafficAdjustmentBudget budget = new TrafficAdjustmentBudget();
        budget.beginSyncAwareControlTransient(10 * SEC);
        // Slow weak-net full refresh taking 9s (> legacy 6s window) MUST still be excluded!
        assertTrue("RT-26: Must stay excluded while slow refresh is still syncing (9s)",
                budget.isInControlTransient(19 * SEC));
        // Once baseline syncs at 19s -> holds brief 2s settle, then releases cleanly at 21s!
        budget.onTransientFrameSynced(19 * SEC);
        assertTrue(budget.isInControlTransient(20 * SEC));
        assertFalse("RT-26: Must release after post-sync settle completes",
                budget.isInControlTransient(21 * SEC));

        // If frame NEVER syncs -> hard 15s ceiling prevents infinite suppression!
        budget.beginSyncAwareControlTransient(30 * SEC);
        assertTrue(budget.isInControlTransient(44 * SEC));
        assertFalse("RT-26: Must terminate at hard 15s ceiling even without sync",
                budget.isInControlTransient(45 * SEC));
    }

    private static void drainUi(Queue<Runnable> ui) {
        while (!ui.isEmpty()) ui.poll().run();
    }

    private static SavedProfiles singleProfile(ConnectionProfile p) {
        return new SavedProfiles(new ProfileStore() {
            @Override public List<ConnectionProfile> list() { return List.of(p); }
            @Override public ConnectionProfile find(String id) { return p; }
            @Override public String defaultId() { return p.id; }
            @Override public void upsert(ConnectionProfile v) { }
            @Override public void makeDefault(String id) { }
            @Override public void remove(String id) { }
        });
    }

    private static SavedPasswords emptyPasswords() {
        return new SavedPasswords(new PasswordStore() {
            @Override public boolean hasSavedPassword(String id) { return false; }
            @Override public String load(String id) { return null; }
            @Override public void save(String id, String pw) { }
            @Override public void remove(String id) { }
        });
    }

    private static class StubConn implements RemoteConnection {
        @Override public void runBlocking() { }
        @Override public void setFastColor(boolean enabled) { }
        @Override public void setTargetFps(int fps) { }
        @Override public int getFramebufferWidth() { return 16; }
        @Override public int getFramebufferHeight() { return 16; }
        @Override public int getInteractionWidth() { return 16; }
        @Override public int getInteractionHeight() { return 16; }
        @Override public List<RemoteDisplay> getRemoteDisplays() { return Collections.emptyList(); }
        @Override public boolean supportsDisplaySwitch() { return false; }
        @Override public boolean supportsRemoteResize() { return false; }
        @Override public boolean selectAppleDisplay(Long id) { return false; }
        @Override public boolean requestDesktopResize(int width, int height) { return false; }
        @Override public boolean requestFullRefresh() { return true; }
        @Override public void setPointerViewport(int x, int y, int width, int height) { }
        @Override public InputResult sendAbsoluteMove(int x, int y) { return InputResult.ACCEPTED; }
        @Override public InputResult sendRelativeMove(float dx, float dy) { return InputResult.ACCEPTED; }
        @Override public InputResult setButtons(int mask) { return InputResult.ACCEPTED; }
        @Override public InputResult click(int button) { return InputResult.ACCEPTED; }
        @Override public InputResult scrollSteps(boolean up, int count) { return InputResult.ACCEPTED; }
        @Override public InputResult sendKey(int keysym, boolean pressed) { return InputResult.ACCEPTED; }
        @Override public void releaseInput() { }
        @Override public void closeAfterInput() { }
        @Override public void close() { }
    }
}
