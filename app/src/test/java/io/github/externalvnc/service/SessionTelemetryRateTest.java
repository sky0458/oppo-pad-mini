package io.github.externalvnc.service;

import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class SessionTelemetryRateTest {
    @Test public void automaticConfigurationDoesNotMasqueradeAsMeasuredOrEffectiveRate() {
        assertEquals(" configuredPresentationFixedFps=0 configuredPresentationMaximumFps=0"
                        + " configuredPresentationAutoCapFps=60 presentationTargetFps=45"
                        + " sampledEffectivePresentationLimitFps=30",
                SessionTelemetry.presentationRateReport(QualitySettings.DEFAULT, 45, 30));
    }

    @Test public void fixedRateAndOutputConstrainedLimitRemainIndependent() {
        var fixed = new QualitySettings(QualityMode.HIGH, 60, 90, QualitySettings.Color.MODE_DEFAULT, true);
        assertEquals(" configuredPresentationFixedFps=60 configuredPresentationMaximumFps=90"
                        + " configuredPresentationAutoCapFps=90 presentationTargetFps=60"
                        + " sampledEffectivePresentationLimitFps=50",
                SessionTelemetry.presentationRateReport(fixed, 60, 50));
    }
}
