package io.github.externalvnc.common;

import java.util.concurrent.atomic.AtomicReference;

/** Process-local logical-session-scoped sampling request, polled by the reader. */
public final class NativeProfilingControl {
    private record Window(long session, long started, long duration) { }
    private static final AtomicReference<Window> REQUEST = new AtomicReference<>();
    private NativeProfilingControl() { }

    public static void start(long session, long now, long duration) {
        REQUEST.set(new Window(session, now, duration));
    }

    public static void stop(long session) {
        Window current = REQUEST.get();
        if (current != null && current.session() == session) REQUEST.compareAndSet(current, null);
    }

    public static boolean active(OperationIdentity.SessionIdentity identity, long now) {
        Window current = REQUEST.get();
        if (current == null || identity == null || identity.logicalSessionId() != current.session()) return false;
        long elapsed = now - current.started();
        return elapsed >= 0 && elapsed < current.duration();
    }
}
