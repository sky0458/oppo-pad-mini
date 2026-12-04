package io.github.externalvnc.domain;

import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.DisplayScopeStatus.ScopeMode;
import io.github.externalvnc.common.RemoteDisplay;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java domain controller for FR-07 remote display scope narrowing and verification.
 *
 * <p>Core invariants:
 * <ul>
 *   <li>Only real server-side {@code SetDisplay (0x0d)} geometry reduction counts as traffic
 *       reduction; local View cropping is never counted.</li>
 *   <li>Auto-narrowing picks the remote display containing the last meaningful interaction
 *       coordinate, falling back to primary or Display 1 when unavailable/ambiguous.</li>
 *   <li>Never auto-reverts to {@code ALL_DISPLAYS} on network recovery; instead marks
 *       {@code autoNarrowed} so the UI exposes a one-tap "Restore All Displays" button.</li>
 * </ul>
 */
public final class DisplayScopeController {
    static final long DEFAULT_VERIFY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(8);
    /** Require at least 10% real server pixel area reduction to confirm SetDisplay reduced scope. */
    static final double MIN_AREA_REDUCTION_RATIO = 0.10;

    public enum VerifyResult {
        NOT_VERIFYING,
        PENDING,
        EFFECTIVE,
        IGNORED_BY_SERVER
    }

    private final long verifyTimeoutNs;

    private List<RemoteDisplay> displays = Collections.emptyList();
    private boolean serverSwitchSupported;
    private ScopeMode mode = ScopeMode.ALL_DISPLAYS;
    private Long activeDisplayId;
    private Long requestedDisplayId;
    private boolean autoNarrowed;
    private boolean localCropOnly;
    private long serverAreaPixels;
    private long baselineAllDisplaysAreaPixels;
    private boolean serverReducedArea;
    private boolean verifying;
    private boolean serverIgnoredSwitch;
    private long verifyStartNs;

    private boolean hasInteractionCoord;
    private int lastInteractionX;
    private int lastInteractionY;

    public DisplayScopeController() {
        this(DEFAULT_VERIFY_TIMEOUT_NS);
    }

    public DisplayScopeController(long verifyTimeoutNs) {
        this.verifyTimeoutNs = Math.max(TimeUnit.MILLISECONDS.toNanos(500), verifyTimeoutNs);
    }

    public synchronized void reset() {
        displays = Collections.emptyList();
        serverSwitchSupported = false;
        mode = ScopeMode.ALL_DISPLAYS;
        activeDisplayId = null;
        requestedDisplayId = null;
        autoNarrowed = false;
        localCropOnly = false;
        serverAreaPixels = 0L;
        baselineAllDisplaysAreaPixels = 0L;
        serverReducedArea = false;
        verifying = false;
        serverIgnoredSwitch = false;
        verifyStartNs = 0L;
        hasInteractionCoord = false;
        lastInteractionX = 0;
        lastInteractionY = 0;
    }

    /** Records coordinates of a meaningful pointer interaction in remote desktop coordinates. */
    public synchronized void recordInteractionCoordinate(int x, int y) {
        if (x < 0 || y < 0) return;
        hasInteractionCoord = true;
        lastInteractionX = x;
        lastInteractionY = y;
    }

    /** Marks whether the local viewer is only applying client-side crop (never server traffic reduction). */
    public synchronized void setLocalCropActive(boolean active) {
        localCropOnly = active;
        if (active && mode == ScopeMode.ALL_DISPLAYS) {
            serverReducedArea = false;
        }
    }

    public synchronized void onRemoteDisplaysChanged(List<RemoteDisplay> screens, boolean canSwitch) {
        displays = screens == null || screens.isEmpty()
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(screens));
        serverSwitchSupported = canSwitch;
        if (displays.size() <= 1) {
            autoNarrowed = false;
            mode = ScopeMode.ALL_DISPLAYS;
            activeDisplayId = displays.size() == 1 ? displays.get(0).id : null;
        } else if (activeDisplayId != null && findDisplay(activeDisplayId) == null) {
            activeDisplayId = null;
            mode = ScopeMode.ALL_DISPLAYS;
            autoNarrowed = false;
            serverReducedArea = false;
        }
    }

    /**
     * Updates observed server framebuffer geometry and active display ID reported by the server.
     * Returns true when an in-progress single-display switch was confirmed with real area reduction.
     */
    public synchronized boolean onServerGeometry(int width, int height, Long reportedActiveId) {
        if (width <= 0 || height <= 0) return false;
        long area = (long) width * height;
        serverAreaPixels = area;

        RemoteDisplay matchedById = reportedActiveId == null ? null : findDisplay(reportedActiveId);
        if (mode == ScopeMode.ALL_DISPLAYS && !verifying && matchedById == null) {
            baselineAllDisplaysAreaPixels = Math.max(baselineAllDisplaysAreaPixels, area);
        }

        if (verifying) {
            if (!matchesRequestedGeometry(width, height, reportedActiveId)) return false;
            verifying = false;
            serverIgnoredSwitch = false;
            mode = ScopeMode.SINGLE_DISPLAY;
            activeDisplayId = requestedDisplayId;
            serverReducedArea = baselineAllDisplaysAreaPixels > 0L && area < baselineAllDisplaysAreaPixels;
            return true;
        }
        if (displays.size() > 1) {
            if (matchedById != null) {
                mode = ScopeMode.SINGLE_DISPLAY;
                activeDisplayId = matchedById.id;
                serverReducedArea = baselineAllDisplaysAreaPixels > 0L && area < baselineAllDisplaysAreaPixels;
            } else if (reportedActiveId != null && activeDisplayId != null) {
                // Server switched back to combined multi-display layout
                mode = ScopeMode.ALL_DISPLAYS;
                activeDisplayId = null;
                autoNarrowed = false;
                serverReducedArea = false;
                baselineAllDisplaysAreaPixels = Math.max(baselineAllDisplaysAreaPixels, area);
            }
        }
        return false;
    }

    private boolean matchesRequestedGeometry(int width, int height, Long reportedActiveId) {
        if (requestedDisplayId == null) return false;
        RemoteDisplay target = findDisplay(requestedDisplayId);
        if (target == null) return false;
        boolean matchesDimensions = target.width == width && target.height == height;
        long area = (long) width * height;
        boolean reduced = baselineAllDisplaysAreaPixels > 0L
                && area <= (long) (baselineAllDisplaysAreaPixels * (1.0 - MIN_AREA_REDUCTION_RATIO));
        if (reportedActiveId != null) return reportedActiveId.equals(requestedDisplayId) && (matchesDimensions || reduced);
        return reduced && matchesDimensions
                && displays.stream().filter(d -> d.width == width && d.height == height).count() == 1;
    }

    /** Returns true when automatic weak-net single-display narrowing is eligible. */
    public synchronized boolean canAutoNarrowToSingleDisplay(boolean userAuthorized) {
        return userAuthorized
                && serverSwitchSupported
                && displays.size() > 1
                && mode == ScopeMode.ALL_DISPLAYS
                && !verifying
                && !serverIgnoredSwitch;
    }

    /**
     * Picks the best target single display for weak-net auto-narrowing:
     * 1) the display containing the last meaningful interaction coordinate (handling negative macOS
     *    offsets normalized into combined framebuffer space),
     * 2) otherwise the primary display,
     * 3) otherwise Display 1.
     */
    public synchronized RemoteDisplay pickAutoTargetDisplay() {
        return selectPreferredSingleDisplay(displays, hasInteractionCoord, lastInteractionX, lastInteractionY);
    }

    /** Pure deterministic display selector (package/public for unit tests). */
    public static RemoteDisplay selectPreferredSingleDisplay(List<RemoteDisplay> screens,
                                                             boolean hasInteraction,
                                                             int interactionX,
                                                             int interactionY) {
        if (screens == null || screens.isEmpty()) return null;
        if (screens.size() == 1) return screens.get(0);

        if (hasInteraction && interactionX >= 0 && interactionY >= 0) {
            // Check whether coordinates are distinct (DisplayInfo2 provides layout geometry; legacy
            // DisplayInfo 1101 reports x=0,y=0 for every screen, making hit-testing ambiguous).
            boolean distinctPositions = false;
            int minX = Integer.MAX_VALUE;
            int minY = Integer.MAX_VALUE;
            for (RemoteDisplay d : screens) {
                if (d.x != 0 || d.y != 0) distinctPositions = true;
                minX = Math.min(minX, d.x);
                minY = Math.min(minY, d.y);
            }
            if (distinctPositions) {
                List<RemoteDisplay> hits = new ArrayList<>();
                for (RemoteDisplay d : screens) {
                    int nx = d.x - minX;
                    int ny = d.y - minY;
                    if (interactionX >= nx && interactionX < nx + d.width
                            && interactionY >= ny && interactionY < ny + d.height) {
                        hits.add(d);
                    }
                }
                if (hits.size() == 1) {
                    return hits.get(0);
                }
            }
        }

        for (RemoteDisplay d : screens) {
            if (d.primary) return d;
        }
        return screens.get(0);
    }

    /** Records that a server {@code SetDisplay (0x0d)} request was issued. */
    public synchronized void onSwitchRequested(Long displayId, boolean automatic, long nowNs) {
        if (displayId == null) {
            mode = ScopeMode.ALL_DISPLAYS;
            activeDisplayId = null;
            requestedDisplayId = null;
            autoNarrowed = false;
            serverReducedArea = false;
            verifying = false;
            serverIgnoredSwitch = false;
            return;
        }
        if (mode == ScopeMode.ALL_DISPLAYS && serverAreaPixels > 0L) {
            baselineAllDisplaysAreaPixels = Math.max(baselineAllDisplaysAreaPixels, serverAreaPixels);
        }
        requestedDisplayId = displayId;
        autoNarrowed = automatic;
        verifying = true;
        serverIgnoredSwitch = false;
        verifyStartNs = nowNs;
    }

    /** Evaluates whether a pending {@code SetDisplay} request timed out without server geometry change. */
    public synchronized VerifyResult evaluateVerification(long nowNs) {
        if (!verifying) return VerifyResult.NOT_VERIFYING;
        if (nowNs - verifyStartNs < verifyTimeoutNs) return VerifyResult.PENDING;
        // Server ignored SetDisplay: framebuffer never shrunk! Do NOT claim traffic reduction.
        verifying = false;
        requestedDisplayId = null;
        autoNarrowed = false;
        serverReducedArea = false;
        serverIgnoredSwitch = true;
        return VerifyResult.IGNORED_BY_SERVER;
    }

    public synchronized DisplayScopeStatus status() {
        int index = 0;
        if (activeDisplayId != null) {
            for (int i = 0; i < displays.size(); i++) {
                if (displays.get(i).id == activeDisplayId) {
                    index = i + 1;
                    break;
                }
            }
        }
        return new DisplayScopeStatus(
                mode,
                activeDisplayId,
                index,
                displays.size(),
                serverSwitchSupported,
                autoNarrowed,
                localCropOnly,
                serverAreaPixels,
                baselineAllDisplaysAreaPixels,
                serverReducedArea,
                verifying,
                serverIgnoredSwitch);
    }

    private RemoteDisplay findDisplay(long id) {
        for (RemoteDisplay d : displays) {
            if (d.id == id) return d;
        }
        return null;
    }
}
