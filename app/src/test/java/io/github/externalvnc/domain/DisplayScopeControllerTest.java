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

    @Test public void anonymousGeometryMustMatchOnlyTheRequestedDisplayAndReduceArea() {
        var ctrl = new DisplayScopeController();
        var main = new RemoteDisplay(1, 0, 0, 1920, 1080, true);
        var equal = new RemoteDisplay(2, 1920, 0, 1920, 1080, false);
        var smaller = new RemoteDisplay(2, 1920, 0, 1280, 720, false);
        ctrl.onRemoteDisplaysChanged(List.of(main, equal), true);
        ctrl.onServerGeometry(3840, 1080, null);
        ctrl.onSwitchRequested(1L, true, 10 * SEC);
        assertFalse(ctrl.canAutoNarrowToSingleDisplay(true));
        assertFalse(ctrl.onServerGeometry(1920, 1080, null));
        assertFalse(ctrl.onServerGeometry(1920, 1080, 2L));
        assertFalse(ctrl.onServerGeometry(0, 1080, 1L));
        assertFalse(ctrl.onServerGeometry(1920, 0, 1L));
        assertTrue(ctrl.status().verifying());
        ctrl.onRemoteDisplaysChanged(List.of(main, smaller), true);
        assertFalse(ctrl.onServerGeometry(1280, 720, null));
        assertTrue(ctrl.onServerGeometry(1920, 1080, null));
        assertEquals(Long.valueOf(1L), ctrl.status().activeDisplayId());
        assertTrue(ctrl.status().serverReducedArea());
        assertFalse(ctrl.canAutoNarrowToSingleDisplay(true));

        ctrl.onRemoteDisplaysChanged(List.of(smaller), false);
        assertEquals(ScopeMode.ALL_DISPLAYS, ctrl.status().mode());
        assertEquals(Long.valueOf(2L), ctrl.status().activeDisplayId());
        assertFalse(ctrl.canAutoNarrowToSingleDisplay(true));
        assertEquals(smaller, ctrl.pickAutoTargetDisplay());
        ctrl.onRemoteDisplaysChanged(null, false);
        assertNull(ctrl.pickAutoTargetDisplay());
    }

    @Test public void attachedDisplayIdentityRemainsKnownEvenWithoutPriorAreaMeasurement() {
        var ctrl = new DisplayScopeController();
        var first = new RemoteDisplay(1, 0, 0, 1920, 1080, true);
        var second = new RemoteDisplay(2, 1920, 0, 1280, 720, false);
        ctrl.onRemoteDisplaysChanged(List.of(first, second), true);
        ctrl.recordInteractionCoordinate(-1, 10);
        ctrl.recordInteractionCoordinate(10, -1);
        assertEquals(first, ctrl.pickAutoTargetDisplay());
        ctrl.onSwitchRequested(2L, false, 10 * SEC);
        assertFalse(ctrl.onServerGeometry(1280, 720, null));
        assertTrue(ctrl.onServerGeometry(1280, 720, 2L));
        assertFalse(ctrl.status().serverReducedArea());
        ctrl.onRemoteDisplaysChanged(List.of(first, new RemoteDisplay(3, 1920, 0, 1920, 1080, false)), true);
        assertEquals(ScopeMode.ALL_DISPLAYS, ctrl.status().mode());
        assertNull(ctrl.status().activeDisplayId());
    }

    @Test public void absentLayoutsAndSecondaryHotUnplugNeverApplyStaleRequestedDisplay() {
        var control = new DisplayScopeController();
        var left = new RemoteDisplay(1, 0, 0, 1920, 1080, true);
        var right = new RemoteDisplay(2, 1920, 0, 1600, 900, false);
        var projector = new RemoteDisplay(3, 1920, 0, 1280, 720, false);
        control.onRemoteDisplaysChanged(null, true);
        assertNull(control.pickAutoTargetDisplay());
        control.onRemoteDisplaysChanged(List.of(left, right), true);
        control.onSwitchRequested(2L, false, SEC);
        assertFalse(control.onServerGeometry(1600, 900, 1L));
        control.onRemoteDisplaysChanged(List.of(left, projector), true);
        assertFalse(control.onServerGeometry(1600, 900, 2L));
        assertEquals(VerifyResult.IGNORED_BY_SERVER, control.evaluateVerification(30 * SEC));
        control.onServerGeometry(1280, 720, 3L);
        assertEquals(Long.valueOf(3), control.status().activeDisplayId());
        assertFalse(control.status().serverReducedArea());
        control.setLocalCropActive(true);
        assertFalse(control.status().serverReducedArea());
        control.onRemoteDisplaysChanged(List.of(left, right), true);
        assertNull(control.status().activeDisplayId());
        assertEquals(ScopeMode.ALL_DISPLAYS, control.status().mode());
    }

    @Test public void explicitDisplayConfirmationRequiresMatchedDimensionsOrSmallerArea() {
        var control = new DisplayScopeController();
        var first = new RemoteDisplay(51, 0, 0, 1920, 1080, true);
        var second = new RemoteDisplay(52, 1920, 0, 1280, 720, false);
        control.onRemoteDisplaysChanged(List.of(first, second), true);
        control.onSwitchRequested(52L, false, SEC);
        assertFalse(control.onServerGeometry(3200, 1080, 52L));
        assertFalse(control.onServerGeometry(1280, 720, 51L));
        assertTrue(control.onServerGeometry(1280, 720, 52L));
        assertFalse(control.status().serverReducedArea());
        assertEquals(second, DisplayScopeController.selectPreferredSingleDisplay(List.of(first, second),
                true, 2100, 600));
        assertEquals(first, DisplayScopeController.selectPreferredSingleDisplay(List.of(first, second),
                true, 2100, -1));
        assertNull(DisplayScopeController.selectPreferredSingleDisplay(null, false, 0, 0));
    }
}
