package io.github.externalvnc.domain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.DisplayScopeStatus.ScopeMode;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.domain.DisplayScopeController.VerifyResult;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/**
 * Unit tests for FR-07 DisplayScopeController (UT-23).
 */
public class DisplayScopeControllerTest {
    private static final long SEC = TimeUnit.SECONDS.toNanos(1);

    @Test public void ut23_autoSingleDisplayPicksLastInteractionDisplayOrPrimaryAndCountsRealServerAreaOnly() {
        DisplayScopeController ctrl = new DisplayScopeController();
        // Dual Mac displays: 2560x1440 primary at x=0, 2180x2160 secondary at x=2560 (total 4740x2160)
        RemoteDisplay d1 = new RemoteDisplay(101L, 0, 0, 2560, 1440, true);
        RemoteDisplay d2 = new RemoteDisplay(202L, 2560, 0, 2180, 2160, false);
        List<RemoteDisplay> layout = Arrays.asList(d1, d2);

        ctrl.onRemoteDisplaysChanged(layout, true);
        ctrl.onServerGeometry(4740, 2160, null);
        assertFalse("Must not auto-narrow without user authorization",
                ctrl.canAutoNarrowToSingleDisplay(false));
        assertTrue(ctrl.canAutoNarrowToSingleDisplay(true));

        // No interaction yet -> picks primary display (d1)
        assertEquals(101L, ctrl.pickAutoTargetDisplay().id);

        // User interacted on Display 2 -> picks Display 2!
        ctrl.recordInteractionCoordinate(3200, 900);
        RemoteDisplay target = ctrl.pickAutoTargetDisplay();
        assertNotNull(target);
        assertEquals(202L, target.id);

        // Local client-side crop NEVER counts as server traffic reduction
        ctrl.setLocalCropActive(true);
        DisplayScopeStatus cropped = ctrl.status();
        assertTrue(cropped.localCropOnly());
        assertFalse(cropped.serverReducedArea());
        assertEquals(0.0, cropped.areaReductionPercent(), 1e-6);
        ctrl.setLocalCropActive(false);

        // Request server SetDisplay to Display 2 -> verify genuine server geometry shrink
        ctrl.onSwitchRequested(202L, true, 10 * SEC);
        assertTrue(ctrl.status().verifying());
        assertTrue(ctrl.onServerGeometry(2180, 2160, 202L));

        DisplayScopeStatus narrowed = ctrl.status();
        assertEquals(ScopeMode.SINGLE_DISPLAY, narrowed.mode());
        assertEquals(Long.valueOf(202L), narrowed.activeDisplayId());
        assertEquals(2, narrowed.activeDisplayIndex());
        assertTrue(narrowed.autoNarrowed());
        assertTrue(narrowed.serverReducedArea());
        assertTrue("4740x2160 -> 2180x2160 must report >50% area reduction",
                narrowed.areaReductionPercent() > 50.0);
        assertTrue("UI must offer one-tap Restore All Displays", narrowed.canRestoreAllDisplays());

        // Manual restore to ALL_DISPLAYS resets autoNarrowed
        ctrl.onSwitchRequested(null, false, 30 * SEC);
        ctrl.onServerGeometry(4740, 2160, null);
        DisplayScopeStatus restored = ctrl.status();
        assertEquals(ScopeMode.ALL_DISPLAYS, restored.mode());
        assertNull(restored.activeDisplayId());
        assertFalse(restored.autoNarrowed());
        assertFalse(restored.canRestoreAllDisplays());
    }

    @Test public void ut23b_handlesNegativeMacOsSecondaryOffsetsAndFallbackWhenAmbiguous() {
        // Secondary display on the left has negative X (-1920..0), primary at (0..2560)
        RemoteDisplay leftSecondary = new RemoteDisplay(11L, -1920, 0, 1920, 1080, false);
        RemoteDisplay rightPrimary = new RemoteDisplay(22L, 0, 0, 2560, 1440, true);
        List<RemoteDisplay> macLayout = Arrays.asList(leftSecondary, rightPrimary);

        // In combined VNC framebuffer [0..4480), x=500 hits leftSecondary, x=2500 hits rightPrimary
        assertEquals(11L, DisplayScopeController.selectPreferredSingleDisplay(macLayout, true, 500, 500).id);
        assertEquals(22L, DisplayScopeController.selectPreferredSingleDisplay(macLayout, true, 2500, 500).id);
        // Out of bounds coordinate -> falls back to primary (22L)
        assertEquals(22L, DisplayScopeController.selectPreferredSingleDisplay(macLayout, true, 9999, 9999).id);

        // Legacy DisplayInfo 1101 with x=0,y=0 for all displays -> ambiguous -> falls back to primary
        List<RemoteDisplay> ambiguous = Arrays.asList(
                new RemoteDisplay(1L, 0, 0, 1920, 1080, false),
                new RemoteDisplay(2L, 0, 0, 2560, 1440, true));
        assertEquals(2L, DisplayScopeController.selectPreferredSingleDisplay(ambiguous, true, 100, 100).id);
    }

    @Test public void ut23c_serverIgnoringSetDisplayMarksIgnoredAndNeverClaimsReduction() {
        DisplayScopeController ctrl = new DisplayScopeController();
        RemoteDisplay d1 = new RemoteDisplay(101L, 0, 0, 1920, 1080, true);
        RemoteDisplay d2 = new RemoteDisplay(202L, 1920, 0, 1920, 1080, false);
        ctrl.onRemoteDisplaysChanged(Arrays.asList(d1, d2), true);
        ctrl.onServerGeometry(3840, 1080, null);

        ctrl.onSwitchRequested(101L, true, 10 * SEC);
        assertEquals(VerifyResult.PENDING, ctrl.evaluateVerification(13 * SEC));
        // Server keeps sending 3840x1080 without shrinking -> times out as IGNORED_BY_SERVER
        assertFalse(ctrl.onServerGeometry(3840, 1080, null));
        assertEquals(VerifyResult.IGNORED_BY_SERVER, ctrl.evaluateVerification(20 * SEC));

        DisplayScopeStatus st = ctrl.status();
        assertTrue(st.serverIgnoredSwitch());
        assertFalse(st.serverReducedArea());
        assertFalse(st.autoNarrowed());
        assertFalse(ctrl.canAutoNarrowToSingleDisplay(true));
    }
}
