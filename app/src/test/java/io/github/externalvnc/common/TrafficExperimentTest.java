package io.github.externalvnc.common;

import static org.junit.Assert.*;

import java.util.EnumSet;
import org.junit.Test;

public class TrafficExperimentTest {
    @Test public void savedAuthorizationCannotEnableUnverifiedRemoteControl() {
        var saved = new TrafficControlPreferences(true, true, 8, true, true, false);
        var release = TrafficExperiment.admit(saved, TrafficExperiment::available);
        assertFalse(release.autoEncoding());
        assertFalse(release.weakNetSingleDisplay());
        assertFalse(release.experimentalApplePushControl());
        assertFalse(release.experimentalRuntimeEncodingSwitch());
        assertFalse(release.recommendSmallerDisplay());
        assertEquals(8d, release.softBudgetMbPerMin(), 0);
    }

    @Test public void encoderNeedsBothCapabilitiesAndPushAcceptsEitherVerifiedControl() {
        var saved = new TrafficControlPreferences(true, true, 8, true, true);
        var verified = EnumSet.of(TrafficExperiment.RUNTIME_ENCODING, TrafficExperiment.APPLE_REQUEST_PACING);
        assertFalse(TrafficExperiment.admit(saved, verified::contains).autoEncoding());
        assertTrue(TrafficExperiment.admit(saved, verified::contains).experimentalApplePushControl());
        verified.add(TrafficExperiment.AUTOMATIC_ENCODING);
        verified.add(TrafficExperiment.AUTOMATIC_DISPLAY);
        verified.add(TrafficExperiment.APPLE_INTERVAL);
        assertEquals(saved, TrafficExperiment.admit(saved, verified::contains));
        assertEquals(TrafficControlPreferences.defaults(), TrafficExperiment.admit(null, verified::contains));
    }
}
