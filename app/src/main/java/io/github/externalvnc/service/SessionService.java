package io.github.externalvnc.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionCredentials;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;

/** Owns one connection per process. Public commands and observer callbacks run on the UI thread. */
public final class SessionService {
    public enum State { IDLE, CONNECTING, CONNECTED, DISCONNECTED, FAILED }

    public record Status(long id, String profileId, State state, long connectedAt,
                         BusinessException failure) { }

    public interface Observer {
        void onState(State state);
        void onFrame(Frame frame);
        void onCursor(int x, int y);
        void onDisplaysChanged();
        void onPerformance(float fps, long waitMs, long decodeMs);
        default void onFrameRefreshState(FrameRefreshState state) { }
    }

    /** A complete seed or ordered immutable dirty regions from a single reader update. */
    public static final class Frame {
        public final long sequence;
        public final int width, height;
        public final int[] pixels;
        public final List<FrameRegion> regions;

        private Frame(long sequence, int width, int height, int[] pixels, List<FrameRegion> regions) {
            this.sequence = sequence;
            this.width = width;
            this.height = height;
            this.pixels = pixels;
            this.regions = regions;
        }
    }

    private final RemoteSession session;
    private final SavedProfiles profiles;
    private final SavedPasswords passwords;
    private final ViewerPreferences preferences;
    private final List<Consumer<Status>> stateObservers = new ArrayList<>();
    private final Executor reader, ui;
    private final BiConsumer<LogLevel, String> log;
    private final Consumer<BusinessException> logFailure;
    private volatile Events current;
    private volatile Subscription output;
    private State state = State.IDLE;
    private boolean keyboardFilterEnabled;
    private String profileId, desktop;
    private long id, connectedAt;
    private BusinessException failure;
    private ViewerSettings sessionSettings;
    private ConnectionMode connectionMode;
    private EndpointFamily endpointFamily;
    private FrameRefreshState frameRefreshState = FrameRefreshState.CURRENT;

    public SessionService(RemoteSession session, SavedProfiles profiles, SavedPasswords passwords,
                          ViewerPreferences preferences, Executor reader, Executor ui,
                          BiConsumer<LogLevel, String> log, Consumer<BusinessException> logFailure) {
        this.session = session;
        this.profiles = profiles;
        this.passwords = passwords;
        this.preferences = preferences;
        this.reader = reader;
        this.ui = ui;
        this.log = log;
        this.logFailure = logFailure;
    }

    public long start(String profileId, ConnectionCredentials credentials) {
        if (active()) throw new BusinessException(BusinessException.Code.SESSION_BUSY);
        long attempt = ++id;
        this.profileId = profileId;
        desktop = null;
        failure = null;
        connectedAt = 0;
        connectionMode = null;
        endpointFamily = null;
        frameRefreshState = FrameRefreshState.CURRENT;
        resetOutput();
        try {
            ConnectionProfile profile = profiles.find(profileId);
            if (profile == null || profile.host.trim().isEmpty())
                throw new BusinessException(BusinessException.Code.INVALID_PROFILE);
            connectionMode = profile.connectionMode;
            AuthMode mode = profile.authMode;
            if (mode == AuthMode.AUTO && credentials != null && credentials.mode != null)
                mode = credentials.mode;
            String username = credentials != null && credentials.username != null
                    ? credentials.username.trim() : profile.username.trim();
            if (mode == AuthMode.VNC_PASSWORD) username = "";
            String password = passwords.forConnection(profileId, credentials == null ? null : credentials.password);
            sessionSettings = preferences.read();
            Events events = new Events();
            Runnable run = session.start(profile, username, password, mode,
                    sessionSettings.targetFps, sessionSettings.fastColor, events);
            current = events;
            log.accept(LogLevel.DEBUG, "TCP dial mode=" + connectionMode);
            publish(State.CONNECTING);
            reader.execute(run);
        } catch (BusinessException error) {
            fail(error);
        } catch (RuntimeException error) {
            current = null;
            session.end();
            fail(new BusinessException(BusinessException.Code.INTERNAL_ERROR, error));
        }
        return attempt;
    }

    private void fail(BusinessException error) {
        failure = error;
        logFailure.accept(error);
        publish(State.FAILED);
    }

    public Status status() { return new Status(id, profileId, state, connectedAt, failure); }

    public void observeState(Consumer<Status> observer) { stateObservers.add(observer); }

    public void stopObservingState(Consumer<Status> observer) { stateObservers.remove(observer); }

    public ViewerSettings viewerSettings() {
        return active() ? sessionSettings : preferences.read();
    }

    public void disconnect() {
        if (!active()) return;
        current = null;
        session.end();
        resetOutput();
        publish(State.DISCONNECTED);
    }

    public void attach(Observer observer) {
        if (output != null) releaseInput();
        session.focus(false);
        output = new Subscription(observer);
        observer.onState(state);
        if (state == State.CONNECTED && attachedTo(observer)) {
            observer.onFrameRefreshState(frameRefreshState);
            current.deliverCursor();
            session.redraw();
        }
    }

    public void detach(Observer observer) {
        if (attachedTo(observer)) {
            session.focus(false);
            output = null;
        }
    }

    private void resetOutput() {
        if (output != null) output = new Subscription(output.observer);
    }

    private void publish(State next) {
        state = next;
        Status update = status();
        if (output != null) output.observer.onState(next);
        for (Consumer<Status> observer : new ArrayList<>(stateObservers)) observer.accept(update);
    }

    public boolean keyboardFilterEnabled() { return keyboardFilterEnabled; }
    public void setKeyboardFilterEnabled(boolean enabled) {
        if (keyboardFilterEnabled && !enabled) session.releaseInput();
        keyboardFilterEnabled = enabled;
    }

    public boolean active() { return state == State.CONNECTING || state == State.CONNECTED; }
    public State state() { return state; }
    public String profileId() { return profileId; }
    public String desktop() { return desktop; }
    public ConnectionMode connectionMode() { return connectionMode; }
    public EndpointFamily endpointFamily() { return endpointFamily; }
    public long id() { return id; }
    public long connectedAt() { return connectedAt; }
    public BusinessException failure() { return failure; }
    public boolean attachedTo(Observer observer) { return output != null && output.observer == observer; }
    public boolean acceptsInput() { return session.acceptsInput(); }
    public void focus(boolean value) { session.focus(value); }
    public boolean recoverFrame() {
        if (state != State.CONNECTED) return false;
        resetOutput();
        return session.redraw();
    }

    public void releaseInput() { session.releaseInput(); }
    public boolean key(int sym, boolean down) { return session.key(sym, down); }
    public void move(int x, int y) { session.move(x, y); }
    public void sendRelativeMove(float dx, float dy) { session.moveRelative(dx, dy); }
    public void setButtons(int mask) { session.buttons(mask); }
    public void click(int button) { session.click(button); }
    public void scrollSteps(boolean up, int steps) { session.scroll(up, steps); }
    public int getFramebufferWidth() { return session.frameWidth(); }
    public int getFramebufferHeight() { return session.frameHeight(); }
    public int getInteractionWidth() { return session.interactionWidth(); }
    public int getInteractionHeight() { return session.interactionHeight(); }
    public void setPointerViewport(int x, int y, int w, int h) { session.viewport(x, y, w, h); }
    public boolean requestFullRefresh() { return session.redraw(); }
    public boolean requestDesktopResize(int w, int h) { return session.resize(w, h); }
    public boolean supportsRemoteResize() { return session.canResize(); }
    public boolean supportsDisplaySwitch() { return session.canSwitch(); }
    public boolean selectAppleDisplay(Long id) { return session.selectDisplay(id); }
    public List<RemoteDisplay> getRemoteDisplays() { return session.displays(); }
    public void setTargetFps(int fps) { session.setTargetFps(fps); }

    private final class Subscription {
        final Observer observer;
        final ArrayDeque<Frame> frames = new ArrayDeque<>(4);
        boolean scheduled;
        int width, height;

        Subscription(Observer observer) { this.observer = observer; }

        synchronized void enqueue(long sequence, int w, int h, List<FrameRegion> regions, int[] framebuffer) {
            if (output != this) return;
            if (regions == null || w != width || h != height || frames.size() >= 4) {
                frames.clear();
                FrameRegion only = regions != null && regions.size() == 1 ? regions.get(0) : null;
                int[] seed = only != null && only.x == 0 && only.y == 0 && only.width == w && only.height == h
                        ? only.argb : framebuffer.clone();
                frames.add(new Frame(sequence, w, h, seed, null));
            } else {
                frames.add(new Frame(sequence, w, h, null, regions));
            }
            width = w;
            height = h;
            if (!scheduled) {
                scheduled = true;
                ui.execute(this::drain);
            }
        }

        private void drain() {
            for (int i = 0; i < 2; i++) {
                Frame frame;
                synchronized (this) {
                    if (output != this) return;
                    frame = frames.poll();
                    if (frame == null) {
                        scheduled = false;
                        return;
                    }
                }
                observer.onFrame(frame);
            }
            ui.execute(this::drain);
        }
    }

    private final class Events implements DesktopEvents {
        private int cursorX, cursorY;
        private boolean cursorPending;
        private long periodStart = System.nanoTime(), waitMs, decodeMs;
        private long frameSequence;
        private int frames;
        private BusinessException error;

        @Override public void onTcpConnected(EndpointFamily family) {
            ui.execute(() -> {
                if (current == this) endpointFamily = family;
            });
        }

        @Override public void onConnected(String name, int width, int height) {
            ui.execute(() -> {
                if (current != this) return;
                session.connected();
                connectedAt = System.currentTimeMillis();
                desktop = name;
                publish(State.CONNECTED);
            });
        }

        @Override public boolean usesFrameRegions() { return current == this && output != null; }

        @Override public void onFrame(int w, int h, int[] pixels) {
            onFrameRegions(w, h, null, pixels);
        }

        @Override public void onFrameRegions(int w, int h, List<FrameRegion> regions, int[] pixels) {
            if (current != this) return;
            long sequence = ++frameSequence;
            Subscription target = output;
            if (target == null) return;
            target.enqueue(sequence, w, h, regions, pixels);
            frames++;
            long now = System.nanoTime();
            if (now - periodStart >= 2_000_000_000L) {
                float fps = frames * 1_000_000_000f / (now - periodStart);
                long wait = waitMs, decode = decodeMs;
                ui.execute(() -> {
                    if (current == this && output == target)
                        target.observer.onPerformance(fps, wait, decode);
                });
                log.accept(LogLevel.DEBUG, "Frame decoded=" + sequence + " wait=" + wait + "ms decode=" + decode + "ms");
                frames = 0;
                periodStart = now;
            }
        }

        @Override public void onFrameTiming(long wait, long decode, int count) {
            waitMs = wait;
            decodeMs = decode;
        }

        @Override public void onFrameRefreshState(FrameRefreshState next) {
            ui.execute(() -> {
                if (current != this || state != State.CONNECTED) return;
                frameRefreshState = next;
                if (output != null) output.observer.onFrameRefreshState(next);
            });
        }

        @Override public synchronized void onPointerMoved(int x, int y, int w, int h) {
            cursorX = x;
            cursorY = y;
            if (current == this && output != null && !cursorPending) {
                cursorPending = true;
                ui.execute(this::deliverCursor);
            }
        }

        private synchronized void deliverCursor() {
            cursorPending = false;
            if (current == this && output != null) output.observer.onCursor(cursorX, cursorY);
        }

        @Override public void onRemoteDisplaysChanged(List<RemoteDisplay> displays, boolean canSwitch) {
            ui.execute(() -> {
                if (current == this && output != null) output.observer.onDisplaysChanged();
            });
        }

        @Override public void onError(BusinessException problem) { error = problem; }
        @Override public void onDisconnected() {
            ui.execute(() -> {
                if (current != this) return;
                current = null;
                session.end();
                resetOutput();
                if (error == null) publish(State.DISCONNECTED);
                else fail(error);
            });
        }
        @Override public void onDiagnostic(LogLevel level, String message) { log.accept(level, message); }
    }
}
