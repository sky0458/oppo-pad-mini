package io.github.externalvnc.domain;

import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.SessionMetrics.Sample;
import io.github.externalvnc.common.TransportProgress;
import org.junit.Test;
import static org.junit.Assert.*;
import static io.github.externalvnc.domain.AdaptiveQualityController.Reason.*;
import static io.github.externalvnc.domain.AdaptiveQualityController.Stage.*;

public class AdaptiveQualityControllerTest {
    private static final long SECOND = 1_000_000_000L;

    private static Sample sample(int frames, int renderDepth, int collapsed, long age, long decode, long apply,
                                 int peak, long wait) {
        return new Sample(2 * SECOND, frames * 160L, 30, frames, frames, frames, frames, 0,
                collapsed, 10, 5, peak, renderDepth, age, peak, 0, -1, decode, apply, wait, -1, -1,
                renderDepth, age, -1, -1, -1, -1, -1);
    }

    private static final Sample STABLE = sample(48, 0, 0, 0, 10, 4, 0, -1);
    private static final Sample RENDER = sample(48, 3, 0, 180, 10, 4, 0, -1);
    private static final Sample IDLE_SAMPLE = sample(0, 0, 0, 0, -1, -1, 0, -1);

    @Test public void sevenRatesAndFixedPolicyDoNotAdapt() {
        assertArrayEquals(new int[]{5, 10, 15, 20, 30, 60, 90}, FrameRate.values());
        assertEquals(30, FrameRate.normalize(200));
        for (int rate : FrameRate.values()) {
            var settings = new QualitySettings(QualityMode.WEAK_NETWORK, rate, 90, null, true);
            assertEquals(15, settings.cap());
            assertEquals(rate, settings.reconnectFps(5));
            var decision = new AdaptiveQualityController(settings, 5).evaluate(RENDER, null, 2 * SECOND);
            assertEquals(rate, decision.fps());
            assertEquals(FIXED, decision.stage());
        }
        assertEquals(30, QualitySettings.DEFAULT.initialFps());
        assertEquals(60, new QualitySettings(QualityMode.HIGH, 0, 0, null, true).cap());
        assertEquals(20, new QualitySettings(QualityMode.BALANCED, 0, 0, null, true).initialFps());
        assertEquals(10, new QualitySettings(QualityMode.WEAK_NETWORK, 0, 0, null, true).initialFps());
        assertEquals(90, new QualitySettings(QualityMode.AUTO, 0, 90, null, true).cap());
    }

    @Test public void localRenderPressureRequiresTwoValidWindowsAndNeverTreatsIdleAsPressure() {
        var controller = new AdaptiveQualityController(QualitySettings.DEFAULT, 30);
        assertEquals(30, controller.evaluate(RENDER, null, 2 * SECOND).fps());
        for (int t = 4; t < 60; t += 2) {
            var decision = controller.evaluate(IDLE_SAMPLE, null, t * SECOND);
            assertEquals(30, decision.fps());
            assertEquals(IDLE, decision.stage());
        }
        var down = controller.evaluate(RENDER, null, 60 * SECOND);
        assertEquals(20, down.fps());
        assertEquals(LOCAL_RENDER_PRESSURE, down.reason());
        assertEquals(20, controller.evaluate(RENDER, null, 62 * SECOND).fps());
        assertEquals(15, controller.evaluate(RENDER, null, 64 * SECOND).fps());
    }

    @Test public void failedRecoveryProbeRevertsAndBlocksTheSameUpgradeForThirtySeconds() {
        var controller = new AdaptiveQualityController(QualitySettings.DEFAULT, 30);
        controller.evaluate(RENDER, null, 2 * SECOND);
        assertEquals(20, controller.evaluate(RENDER, null, 4 * SECOND).fps());
        for (int t = 6; t <= 18; t += 2)
            assertEquals(20, controller.evaluate(STABLE, null, t * SECOND).fps());
        assertEquals(RECOVERY_PROBE, controller.evaluate(STABLE, null, 20 * SECOND).reason());
        assertEquals(30, controller.evaluate(RENDER, null, 22 * SECOND).fps());
        var reverted = controller.evaluate(RENDER, null, 24 * SECOND);
        assertEquals(20, reverted.fps());
        assertEquals(PROBE_REVERTED, reverted.reason());
        for (int t = 26; t < 54; t += 2)
            assertEquals(20, controller.evaluate(STABLE, null, t * SECOND).fps());
        assertEquals(30, controller.evaluate(STABLE, null, 54 * SECOND).fps());
    }

    @Test public void slowMovingFrameAndSustainedInputPressureHaveDistinctCauses() {
        var controller = new AdaptiveQualityController(QualitySettings.DEFAULT, 30);
        var longFrame = new TransportProgress(1, 6000, -1, 6001, 1, -1);
        var reading = new Sample(2 * SECOND, 50_000, 10, 0, 0, 0, 0, 0, 0, -1,
                0, 0, 0, 0, 0, 0, -1, -1, -1, -1, -1, -1,
                0, 0, -1, -1, -1, -1, -1);
        controller.evaluate(reading, longFrame, 2 * SECOND);
        assertEquals(RECEIVE_DECODE_PRESSURE, controller.evaluate(reading, longFrame, 4 * SECOND).reason());

        var crowded = sample(48, 0, 0, 0, 10, 4, 70, 175);
        controller = new AdaptiveQualityController(QualitySettings.DEFAULT, 30);
        controller.evaluate(crowded, null, 2 * SECOND);
        var decision = controller.evaluate(crowded, null, 4 * SECOND);
        assertEquals(INPUT_BACKLOG, decision.reason());
        assertEquals(15, decision.fps());
    }
}
