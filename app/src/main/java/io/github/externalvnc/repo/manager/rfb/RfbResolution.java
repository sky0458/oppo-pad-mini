package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.ResolutionQualification;
import io.github.externalvnc.common.RemoteResolution.Phase;
import io.github.externalvnc.common.RemoteResolution.Size;
import io.github.externalvnc.common.ResolutionEvidence.Admission;
import io.github.externalvnc.repo.manager.rfb.AppleDisplayProtocol.ExtendedDesktopSizePayload;
import java.util.function.BooleanSupplier;

/** Binds standard resize authorization and advertised screen layout to a single RFB transport. */
final class RfbResolution {
    private record Binding(long revision, long generation, ExtendedDesktopSizePayload layout) { }
    private record AuthorizedProbe(ResolutionController.Command command, long layoutRevision) { }

    record Evidence(long revision, int screens, boolean observed, Admission layout, int serverStatus) { }
    record LayoutKey(int screen, int flags) { }

    private final ResolutionController transactions = new ResolutionController();
    private final SessionIdentity session;
    private final DesktopEvents listener;
    private final BooleanSupplier enabled;
    private volatile Binding binding;
    private long layoutRevision;
    private boolean observed;
    private int serverStatus = -1;
    private AuthorizedProbe authorizedProbe;

    RfbResolution(SessionIdentity session, DesktopEvents listener, BooleanSupplier enabled) {
        this.session = session;
        this.listener = listener;
        this.enabled = enabled;
    }

    boolean supported() { return permitted(binding); }

    private boolean permitted(Binding binding) {
        return binding != null && binding.layout().screenCount() == 1
                && binding.layout().displays().size() == 1 && enabled.getAsBoolean();
    }

    ResolutionController.Command queue(long generation, int width, int height, int w, int h, long now) {
        Binding previous = binding;
        if (!validSize(w, h) || !permitted(previous) || generation != previous.generation()) return null;
        return transactions.queue(session, generation, new Size(width, height), new Size(w, h),
                previous.layout().primaryScreenId(), previous.layout().primaryScreenFlags(), now);
    }

    synchronized Evidence evidence(long generation, int width, int height) {
        Binding current = binding;
        Admission admission;
        if (!observed) admission = Admission.EXTENDED_UNOBSERVED;
        else if (current == null || current.generation() != generation) admission = Admission.STALE_LAYOUT;
        else admission = fullScreen(current, width, height) ? Admission.READY : Admission.SINGLE_SCREEN_REQUIRED;
        return new Evidence(layoutRevision, current == null ? 0 : current.layout().screenCount(), observed,
                admission, serverStatus);
    }

    private static boolean fullScreen(Binding binding, int width, int height) {
        if (binding.layout().screenCount() != 1 || binding.layout().displays().size() != 1) return false;
        var screen = binding.layout().displays().get(0);
        return screen.x == 0 && screen.y == 0 && screen.width == width && screen.height == height;
    }

    synchronized LayoutKey layoutKey(long generation, int w, int h) {
        var current = binding;
        if (current == null || generation != current.generation() || !fullScreen(current, w, h)) return null;
        return new LayoutKey(current.layout().primaryScreenId(), current.layout().primaryScreenFlags());
    }

    synchronized ResolutionController.Command queueQualified(ResolutionQualification proof, long generation,
                                                              Size current, Size requested, long now) {
        var key = layoutKey(generation, current.width(), current.height());
        if (key == null || key.screen() != proof.screen() || key.flags() != proof.flags()
                || !proof.allows(current) || !proof.allows(requested) || !validSize(requested.width(), requested.height())) return null;
        var command = transactions.queue(session, generation, current, requested, key.screen(), key.flags(), now);
        if (command != null) authorizedProbe = new AuthorizedProbe(command, binding.revision());
        return command;
    }

    synchronized ResolutionController.Command queueProbe(long revision, long generation, int width, int height,
                                                           Size target, boolean restore, long now) {
        var current = binding;
        if (current == null || current.revision() != revision || current.generation() != generation
                || !fullScreen(current, width, height) || !validSize(target.width(), target.height())) return null;
        Size original = transactions.restorable(generation);
        if (restore ? !target.equals(original) : original != null) return null;
        var command = transactions.queue(session, generation, new Size(width, height), target,
                current.layout().primaryScreenId(), current.layout().primaryScreenFlags(), now);
        if (command != null) {
            authorizedProbe = new AuthorizedProbe(command, revision);
            serverStatus = -1;
        }
        return command;
    }

    private static boolean validSize(int w, int h) {
        return w > 0 && h > 0 && w <= 65535 && h <= 65535 && (long) w * h <= FramebufferState.MAX_PIXELS;
    }

    void onEnqueued(ResolutionController.Command command, boolean enqueued) {
        if (!enqueued) transactions.rejected(command);
        listener.onResolutionChanged();
    }

    synchronized boolean claim(ResolutionController.Command command, long generation, long now) {
        if (authorizedProbe != null && authorizedProbe.command() == command
                && (binding == null || binding.revision() != authorizedProbe.layoutRevision())) {
            transactions.rejected(command);
            listener.onResolutionChanged();
            return false;
        }
        boolean claimed = transactions.claim(command, generation, now);
        if (!claimed) listener.onResolutionChanged();
        return claimed;
    }

    boolean flushed(ResolutionController.Command command, long now) {
        boolean uncertain = transactions.flushed(command, now);
        listener.onResolutionChanged();
        return uncertain;
    }

    synchronized void response(int reason, int status, ExtendedDesktopSizePayload layout, int w, int h,
                               long generation, long now) {
        Binding previous = binding;
        boolean wasSupported = permitted(previous);
        observed = true;
        if (reason == 1 && transactions.status().phase().pending()) serverStatus = status;
        if (status == 0) {
            boolean changed = previous == null || !sameLayout(previous.layout(), layout);
            if (reason != 1 && previous != null && changed)
                transactions.invalidateLayout();
            if (changed || previous.generation() != generation) layoutRevision++;
            binding = new Binding(layoutRevision, generation, layout);
        }
        transactions.response(reason, status, new Size(w, h), layout.primaryScreenId(), generation, now);
        boolean supported = supported();
        if (supported != wasSupported) listener.onResizeCapabilityChanged(supported);
        listener.onResolutionChanged();
    }

    private static boolean sameLayout(ExtendedDesktopSizePayload previous, ExtendedDesktopSizePayload next) {
        return previous.screenCount() == next.screenCount()
                && previous.primaryScreenId() == next.primaryScreenId()
                && previous.primaryScreenFlags() == next.primaryScreenFlags()
                && AppleDisplayProtocol.equalDisplays(previous.displays(), next.displays());
    }

    synchronized void independentGeometry(long generation) {
        transactions.independentGeometry(generation);
        binding = null;
        layoutRevision++;
        listener.onResolutionChanged();
    }

    void applied(long generation, int w, int h) {
        if (transactions.applied(generation, new Size(w, h))) listener.onResolutionChanged();
    }

    boolean expire(long now) {
        Phase before = transactions.status().phase();
        boolean uncertain = transactions.expire(now);
        if (before != transactions.status().phase()) listener.onResolutionChanged();
        return uncertain;
    }

    Size restorable(long generation) {
        return supported() ? transactions.restorable(generation) : null;
    }

    RemoteResolution status() {
        if (supported()) return transactions.status();
        return binding == null ? RemoteResolution.unavailable() : new RemoteResolution(Phase.UNVERIFIED, null, null);
    }

    RemoteResolution probeStatus() { return transactions.status(); }

    Size restorableProbe(long generation) { return transactions.restorable(generation); }
}
