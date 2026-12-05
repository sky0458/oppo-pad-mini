package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.RemoteResolution.Phase;
import io.github.externalvnc.common.RemoteResolution.Size;
import io.github.externalvnc.repo.manager.rfb.AppleDisplayProtocol.ExtendedDesktopSizePayload;
import java.util.function.BooleanSupplier;

/** Binds standard resize authorization and advertised screen layout to a single RFB transport. */
final class RfbResolution {
    private record Binding(long generation, ExtendedDesktopSizePayload layout) { }

    private final ResolutionController transactions = new ResolutionController();
    private final SessionIdentity session;
    private final DesktopEvents listener;
    private final BooleanSupplier enabled;
    private volatile Binding binding;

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

    private static boolean validSize(int w, int h) {
        return w > 0 && h > 0 && w <= 65535 && h <= 65535 && (long) w * h <= FramebufferState.MAX_PIXELS;
    }

    void onEnqueued(ResolutionController.Command command, boolean enqueued) {
        if (!enqueued) transactions.rejected(command);
        listener.onResolutionChanged();
    }

    boolean claim(ResolutionController.Command command, long generation, long now) {
        boolean claimed = transactions.claim(command, generation, now);
        if (!claimed) listener.onResolutionChanged();
        return claimed;
    }

    boolean flushed(ResolutionController.Command command, long now) {
        boolean uncertain = transactions.flushed(command, now);
        listener.onResolutionChanged();
        return uncertain;
    }

    void response(int reason, int status, ExtendedDesktopSizePayload layout, int w, int h, long generation, long now) {
        Binding previous = binding;
        boolean wasSupported = permitted(previous);
        if (status == 0) {
            if (reason != 1 && previous != null && !sameLayout(previous.layout(), layout))
                transactions.invalidateLayout();
            binding = new Binding(generation, layout);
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

    void independentGeometry(long generation) {
        transactions.independentGeometry(generation);
        binding = null;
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
}
