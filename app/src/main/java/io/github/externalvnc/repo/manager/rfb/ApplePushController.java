package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.TrafficControlMode.ApplePushCapability;
import io.github.externalvnc.common.TrafficControlMode.ApplePushStatus;
import io.github.externalvnc.common.TrafficControlMode.CapabilityVerificationLevel;
import io.github.externalvnc.common.TrafficControlMode.PushMode;
import io.github.externalvnc.common.TrafficControlMode.VerificationPhase;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;

/** Owns AutoFBUpdate transactions for one authenticated RFB transport. */
final class ApplePushController {
    static final long DEFAULT_MIN_VERIFY_NS = TimeUnit.SECONDS.toNanos(4);
    static final long DEFAULT_VERIFY_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    static final long DEFAULT_SEND_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(5);
    static final long DEFAULT_ROLLBACK_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(10);
    private static final long MIN_MEASURABLE_BASELINE_BPS = 16_000L;
    private static final double MIN_REDUCTION_RATIO = 0.20;
    private static final Subscription DEFAULT = new Subscription(PushMode.DEFAULT_PUSH, 0, null);

    /** A queued rollback can be posted only by the caller that created it. */
    record Change(boolean changed, long rollbackToken) {
        static final Change NONE = new Change(false, 0);
        static final Change STATUS = new Change(true, 0);
    }

    private final long minVerifyNs, verifyTimeoutNs;
    private final boolean appleServer;
    private final EnumSet<ApplePushCapability> rejected = EnumSet.noneOf(ApplePushCapability.class);
    private Subscription sent, pending;
    private ApplePushCapability capability;
    private VerificationPhase phase = VerificationPhase.IDLE;
    private long token, revision, deadline, verifyStart, rollbackUnconfirmedAt;
    private long baselineBps;
    private double baselineFps;
    private CapabilityVerificationLevel observation = CapabilityVerificationLevel.UNKNOWN;
    private String detail = "";

    ApplePushController(boolean appleServer) {
        this(appleServer, DEFAULT_MIN_VERIFY_NS, DEFAULT_VERIFY_TIMEOUT_NS);
    }

    ApplePushController(boolean appleServer, long minVerifyNs, long verifyTimeoutNs) {
        this.appleServer = appleServer;
        this.minVerifyNs = minVerifyNs;
        this.verifyTimeoutNs = Math.max(minVerifyNs, verifyTimeoutNs);
        sent = appleServer ? DEFAULT : new Subscription(PushMode.STANDARD_RFB, 0, null);
        pending = sent;
    }

    synchronized long requestThrottledPush(int intervalMs, long bps, double fps, long now) {
        ApplePushCapability next = ApplePushCapability.INTERVAL_CONTROL_VERIFIED;
        if (!canStart(next)) return 0;
        int interval = Math.max(50, Math.min(2000, intervalMs));
        return stageTarget(new Subscription(PushMode.THROTTLED_PUSH, interval, null), next, bps, fps, now);
    }

    synchronized long requestRequestPaced(long bps, double fps, long now) {
        ApplePushCapability next = ApplePushCapability.REQUEST_PACING_VERIFIED;
        if (!canStart(next)) return 0;
        return stageTarget(new Subscription(PushMode.REQUEST_PACED, 0, null), next, bps, fps, now);
    }

    synchronized long requestRegionRestriction(int x, int y, int w, int h, int fbWidth, int fbHeight,
                                               long bps, double fps, long now) {
        ApplePushCapability next = ApplePushCapability.REGION_CONTROL_VERIFIED;
        if (!canStart(next)) return 0;
        Region region = Region.clipped(x, y, w, h, fbWidth, fbHeight);
        if (region == null) return 0;
        return stageTarget(new Subscription(PushMode.DEFAULT_PUSH, 0, region), next, bps, fps, now);
    }

    private boolean canStart(ApplePushCapability next) {
        return appleServer && !rejected.contains(next) && sent.equals(DEFAULT)
                && !phase.applePushInFlight() && !phase.applePushUncertain();
    }

    private long stageTarget(Subscription target, ApplePushCapability next, long bps, double fps, long now) {
        pending = target;
        capability = next;
        observation = CapabilityVerificationLevel.IMPLEMENTED;
        baselineBps = bps;
        baselineFps = fps;
        deadline = now + DEFAULT_SEND_TIMEOUT_NS;
        advance(VerificationPhase.WAITING_SEND, "");
        return ++token;
    }

    /** Writer claim and deadline check share one linearization point. */
    synchronized Subscription claim(long currentToken, long now) {
        if (!owns(currentToken) || now >= deadline) return null;
        switch (phase) {
            case WAITING_SEND -> advance(VerificationPhase.SENDING, "");
            case ROLLING_BACK -> advance(VerificationPhase.ROLLBACK_SENDING, detail);
            default -> { return null; }
        }
        return pending;
    }

    Change writeClaimed(long currentToken, DataOutputStream output, int w, int h) throws IOException {
        Subscription subscription = claim(currentToken, System.nanoTime());
        if (subscription == null) return Change.NONE;
        subscription.write(output, w, h);
        output.flush();
        return flushed(currentToken, System.nanoTime());
    }

    synchronized Change flushed(long currentToken, long now) {
        if (!owns(currentToken)) return Change.NONE;
        if (now >= deadline && sending()) return checkDeadline(now);
        return switch (phase) {
            case SENDING -> {
                sent = pending;
                verifyStart = now;
                deadline = now + verifyTimeoutNs;
                advance(VerificationPhase.WAITING_VERIFY, "");
                yield Change.STATUS;
            }
            case CANCEL_PENDING -> {
                sent = pending;
                yield stageRollback(now, detail);
            }
            case ROLLBACK_SENDING -> {
                sent = DEFAULT;
                yield unconfirmed(now, detail);
            }
            default -> Change.NONE;
        };
    }

    synchronized Change writeFailed(long currentToken) {
        if (!owns(currentToken) || !sending()) return Change.NONE;
        advance(VerificationPhase.SEND_OUTCOME_UNKNOWN, "write_failed");
        return Change.STATUS;
    }

    synchronized Change enqueueFailed(long currentToken, long now) {
        if (!owns(currentToken)) return Change.NONE;
        return rejectQueued(now, "enqueue_rejected");
    }

    synchronized Change cancel(String reason, long now) {
        return switch (phase) {
            case WAITING_SEND -> {
                pending = sent;
                advance(VerificationPhase.CANCELLED, reason);
                yield Change.STATUS;
            }
            case SENDING -> {
                advance(VerificationPhase.CANCEL_PENDING, reason);
                yield Change.STATUS;
            }
            case WAITING_VERIFY -> stageRollback(now, reason);
            default -> Change.NONE;
        };
    }

    synchronized Change checkDeadline(long now) {
        if (now < deadline) return Change.NONE;
        if (sending()) {
            advance(VerificationPhase.SEND_OUTCOME_UNKNOWN, "send_timeout");
            return Change.STATUS;
        }
        if (phase == VerificationPhase.WAITING_VERIFY) {
            return stageRollback(now, "workload_inconclusive");
        }
        return rejectQueued(now, "queue_timeout");
    }

    synchronized Change observe(long bps, double fps, int frames, boolean pixels, boolean outside, long now) {
        if (phase != VerificationPhase.WAITING_VERIFY) return Change.NONE;
        if (capability == ApplePushCapability.REGION_CONTROL_VERIFIED && outside) {
            rejected.add(capability);
            observation = CapabilityVerificationLevel.UNSUPPORTED;
            return stageRollback(now, "server_ignored_region");
        }
        if (now >= deadline) return stageRollback(now, "workload_inconclusive");
        if (now - verifyStart < minVerifyNs || !pixels || frames < 3 || fps < 1.0) return Change.NONE;
        // Similar throughput or FPS cannot establish a comparable desktop workload.
        if (consistentWithReduction(bps, fps)) observation = CapabilityVerificationLevel.SESSION_OBSERVED;
        return Change.NONE;
    }

    private boolean consistentWithReduction(long bps, double fps) {
        if (baselineBps >= MIN_MEASURABLE_BASELINE_BPS) {
            return bps >= 0 && bps <= baselineBps * (1.0 - MIN_REDUCTION_RATIO);
        }
        return baselineFps >= 4.0 && fps <= baselineFps * (1.0 - MIN_REDUCTION_RATIO);
    }

    synchronized CapabilityVerificationLevel verificationLevel(ApplePushCapability requested) {
        if (requested == ApplePushCapability.DEFAULT_PUSH_ONLY && appleServer) {
            return CapabilityVerificationLevel.DEVICE_VERIFIED;
        }
        if (rejected.contains(requested)) return CapabilityVerificationLevel.UNSUPPORTED;
        return requested == capability ? observation : CapabilityVerificationLevel.UNKNOWN;
    }

    synchronized Change onFramebufferResized(long now) {
        if (pending.region == null && sent.region == null) return Change.NONE;
        return cancel("geometry_changed", now);
    }

    synchronized boolean isOutsideRestrictedRegion(int x, int y, int w, int h) {
        Region region = sending() ? pending.region : sent.region;
        return region != null && region.excludes(x, y, w, h);
    }

    private Change rejectQueued(long now, String reason) {
        return switch (phase) {
            case WAITING_SEND -> {
                pending = sent;
                advance(VerificationPhase.FAILED, reason);
                yield Change.STATUS;
            }
            case ROLLING_BACK -> unconfirmed(now, reason);
            default -> Change.NONE;
        };
    }

    private Change stageRollback(long now, String reason) {
        pending = DEFAULT;
        deadline = now + DEFAULT_ROLLBACK_TIMEOUT_NS;
        advance(VerificationPhase.ROLLING_BACK, reason);
        return new Change(true, ++token);
    }

    private Change unconfirmed(long now, String reason) {
        rollbackUnconfirmedAt = now;
        advance(VerificationPhase.ROLLBACK_UNCONFIRMED, reason);
        return Change.STATUS;
    }

    private void advance(VerificationPhase next, String reason) {
        phase = next;
        detail = reason;
        revision++;
    }

    private boolean owns(long currentToken) {
        return currentToken > 0 && currentToken == token;
    }

    private boolean sending() {
        return switch (phase) {
            case SENDING, CANCEL_PENDING, ROLLBACK_SENDING -> true;
            default -> false;
        };
    }

    synchronized long rollbackUnconfirmedAt() { return rollbackUnconfirmedAt; }

    synchronized boolean allowsPrivateControl() {
        return appleServer && !blocksConflictingControls();
    }

    synchronized boolean blocksConflictingControls() {
        return phase.applePushInFlight() || phase.applePushUncertain();
    }

    /** Ordinary re-arms can only repeat the stable, default Apple subscription. */
    boolean writeDefaultSubscription(DataOutputStream output, int w, int h) throws IOException {
        if (!allowsPrivateControl()) return false;
        DEFAULT.write(output, w, h);
        return true;
    }

    synchronized ApplePushStatus status(int w, int h) {
        if (!appleServer) return ApplePushStatus.standardRfb();
        Region region = sent.region;
        PushMode confirmed = switch (phase) {
            case IDLE, WAITING_SEND, FAILED, CANCELLED -> PushMode.DEFAULT_PUSH;
            default -> null;
        };
        return new ApplePushStatus(sent.mode, region != null, sent.intervalMs,
                region == null ? 0 : region.x, region == null ? 0 : region.y,
                region == null ? w : region.width, region == null ? h : region.height,
                EnumSet.of(ApplePushCapability.DEFAULT_PUSH_ONLY), phase.applePushInFlight(),
                false, detail, phase, confirmed, revision);
    }

    private record Region(int x, int y, int width, int height) {
        static Region clipped(int x, int y, int w, int h, int fbWidth, int fbHeight) {
            if (w <= 0 || h <= 0 || fbWidth <= 0 || fbHeight <= 0) return null;
            int left = Math.max(0, Math.min(x, fbWidth - 1));
            int top = Math.max(0, Math.min(y, fbHeight - 1));
            int width = Math.min(w, fbWidth - left);
            int height = Math.min(h, fbHeight - top);
            if (width == fbWidth && height == fbHeight) return null;
            return new Region(left, top, width, height);
        }

        boolean excludes(int rx, int ry, int rw, int rh) {
            return rx < x || ry < y || (long) rx + rw > (long) x + width
                    || (long) ry + rh > (long) y + height;
        }
    }

    record Subscription(PushMode mode, int intervalMs, Region region) {
        void write(DataOutputStream output, int fbWidth, int fbHeight) throws IOException {
            // A region whose layout changed after claim must never wrap an unsigned coordinate.
            Region bounds = region == null ? new Region(0, 0, fbWidth, fbHeight) : region;
            output.writeByte(0x09);
            output.writeByte(0);
            output.writeShort(mode == PushMode.REQUEST_PACED ? 0 : 1);
            output.writeInt(intervalMs);
            output.writeShort(bounds.x);
            output.writeShort(bounds.y);
            output.writeShort(bounds.width);
            output.writeShort(bounds.height);
        }
    }
}
