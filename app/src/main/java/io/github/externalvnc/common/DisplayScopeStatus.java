package io.github.externalvnc.common;

/**
 * Pure-Java immutable snapshot of remote display scope and genuine server-side geometry reduction
 * (FR-07).
 *
 * <p>Strictly distinguishes genuine server-side framebuffer reduction (via Apple {@code SetDisplay}
 * or remote resize) from client-side local cropping, which never reduces server network traffic.
 */
public record DisplayScopeStatus(
        ScopeMode mode,
        Long activeDisplayId,
        int activeDisplayIndex,
        int totalDisplays,
        boolean serverSwitchSupported,
        boolean autoNarrowed,
        boolean localCropOnly,
        long serverAreaPixels,
        long baselineAllDisplaysAreaPixels,
        boolean serverReducedArea,
        boolean verifying,
        boolean serverIgnoredSwitch) {

    public enum ScopeMode {
        ALL_DISPLAYS,
        SINGLE_DISPLAY,
        REGION_SUBSCRIPTION
    }

    public DisplayScopeStatus {
        mode = mode == null ? ScopeMode.ALL_DISPLAYS : mode;
        totalDisplays = Math.max(0, totalDisplays);
        activeDisplayIndex = Math.max(0, activeDisplayIndex);
        serverAreaPixels = Math.max(0L, serverAreaPixels);
        baselineAllDisplaysAreaPixels = Math.max(0L, baselineAllDisplaysAreaPixels);
    }

    public static DisplayScopeStatus initial() {
        return new DisplayScopeStatus(ScopeMode.ALL_DISPLAYS, null, 0, 0, false,
                false, false, 0L, 0L, false, false, false);
    }

    /** True only when user can tap the one-click "Restore All Displays" action in the UI. */
    public boolean canRestoreAllDisplays() {
        return autoNarrowed && serverSwitchSupported && totalDisplays > 1 && mode == ScopeMode.SINGLE_DISPLAY;
    }

    /** Genuine server pixel area reduction percentage (0.0 if local crop only or unverified). */
    public double areaReductionPercent() {
        if (!serverReducedArea || localCropOnly || baselineAllDisplaysAreaPixels <= 0L
                || serverAreaPixels <= 0L || serverAreaPixels >= baselineAllDisplaysAreaPixels) {
            return 0.0;
        }
        return (baselineAllDisplaysAreaPixels - serverAreaPixels) * 100.0 / baselineAllDisplaysAreaPixels;
    }
}
