// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

public final class OfflineListenerAuditTest {
    private static final int A = OfflineListenerAudit.AFTER_A;
    private static final int B = OfflineListenerAudit.AFTER_B;
    private static final int REG = OfflineListenerAudit.LISTENER;

    public static void main(String[] args) {
        liveHandlerWithoutListenerEntry();
        pendingRejectedAndLateAreDifferent();
        staleBindingAndOtherAttemptStaySeparate();
        markersAndAuditNeverSupplyReceipt();
        categoriesAreBounded();
        System.out.println("Offline listener observations: 5 host checks passed; no Android callbacks fabricated");
    }

    private static void liveHandlerWithoutListenerEntry() {
        var probe = new OfflineSurfaceProbe();
        var audit = probe.listener();
        audit.posted(REG, true);
        probe.listenerPulseRan(REG, true, 4, 1000);
        publishPair(probe);
        for (int phase : new int[]{A, B}) {
            audit.posted(phase, true);
            probe.listenerPulseRan(phase, true, 20, 1000);
        }
        has(audit, "listenerPulseTimely=7");
        has(audit, "listenerRaw=0");
        has(audit, "listenerAZero=1");
    }

    private static void pendingRejectedAndLateAreDifferent() {
        var probe = new OfflineSurfaceProbe();
        var audit = probe.listener();
        has(audit, "listenerAZero=-1");
        audit.posted(REG, false);
        audit.posted(A, true);
        audit.posted(B, true);
        publishPair(probe);
        probe.listenerPulseRan(B, true, 905, 1000); // equal to A's absolute deadline
        has(audit, "listenerPulseRequest=7");
        has(audit, "listenerPulseAccepted=6");
        has(audit, "listenerPulseRan=4");
        has(audit, "listenerPulseTimely=0");
        has(audit, "listenerPulseStale=0");
        probe.listenerPulseRan(A, false, 904, 1000);
        has(audit, "listenerPulseStale=2");
        has(audit, "listenerPulseTimely=0");
    }

    private static void staleBindingAndOtherAttemptStaySeparate() {
        var attempt = new OfflineListenerAudit.Attempt();
        var old = new OfflineSurfaceProbe(attempt);
        var current = new OfflineSurfaceProbe(attempt);
        var other = new OfflineSurfaceProbe();
        old.observeListenerEntry(0, 10, OfflineListenerAudit.WRONG_OWNER | OfflineListenerAudit.WRONG_PUBLICATION
                | OfflineListenerAudit.WRONG_TARGET | OfflineListenerAudit.DETACHED);
        has(old.listener(), "listenerGateMask=29");
        has(old.listener(), "listenerRawUnreleased=1");
        has(current.listener(), "listenerRaw=0");
        has(current.listener(), "listenerAttemptNoncurrent=1");
        has(other.listener(), "listenerAttemptNoncurrent=0");
        current.observeListenerEntry(0, 11, OfflineListenerAudit.WRONG_CODEC | OfflineListenerAudit.INACTIVE);
        has(current.listener(), "listenerGateMask=34");
        has(current.listener(), "listenerEligible=0");
    }

    private static void markersAndAuditNeverSupplyReceipt() {
        var probe = new OfflineSurfaceProbe();
        var next = publishPair(probe);
        probe.observeListenerEntry(33333, 16, 0);
        probe.listener().passedExistingGuards();
        probe.observeListenerEntry(33333000, 17, 0);
        probe.observeListenerEntry(0, 906, 0);
        has(probe.listener(), "listenerAZero=1");
        has(probe.listener(), "listenerRawA=1");
        has(probe.listener(), "listenerRawB=1");
        has(probe.listener(), "listenerRawOther=1");
        has(probe.listener(), "listenerRawAfterDeadline=1");
        require(probe.callbackSubject(33333, 16) == null);
        require(!probe.authorizes(next.sample(), 1, 2, 16));
        require(probe.callbackSubject(0, 906) == null);
        require(!probe.canTakeOutput(16)); // A/B cap unchanged by telemetry.
    }

    private static OfflineSurfaceProbe.Proposal publishPair(OfflineSurfaceProbe probe) {
        probe.observeSubmission(0, 5);
        var first = probe.propose(0, 100, 10, 1000);
        require(probe.released(first, 1, 10));
        first.sample().mark(OfflineSurfaceProbe.OWN_MARKER);
        probe.observeSubmission(33333, 12);
        var next = probe.propose(33333, 200, 15, 1000);
        require(probe.released(next, 2, 15));
        next.sample().mark(OfflineSurfaceProbe.OWN_MARKER);
        return next;
    }

    private static void categoriesAreBounded() {
        var probe = new OfflineSurfaceProbe();
        for (int i = 0; i < 500; i++)
            probe.observeListenerEntry(i, i, OfflineListenerAudit.WRONG_LOOPER);
        has(probe.listener(), "listenerGateMask=64");
        has(probe.listener(), "listenerRaw=255");
        has(probe.listener(), "listenerRawUnreleased=255");
    }

    private static void has(OfflineListenerAudit audit, String expected) {
        require((" " + audit.summary() + " ").contains(" " + expected + " "));
    }

    private static void require(boolean truth) {
        if (!truth) throw new AssertionError("Listener diagnostic contract not satisfied");
    }
}
