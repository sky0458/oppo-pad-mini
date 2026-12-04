package io.github.externalvnc.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionCredentials;
import io.github.externalvnc.common.ConnectionHealth;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingStatistics;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficControlMode;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.domain.AdaptiveQualityController.Stage;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import io.github.externalvnc.domain.AdaptiveTrafficController;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.EncodingFallbackState;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.FrameRecoveryBudget;
import io.github.externalvnc.domain.FrameRecoveryPolicy;
import io.github.externalvnc.domain.TrafficEstimator;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.ReconnectBudget;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;

/** Owns one logical session. Public commands and observer callbacks are serialized on the UI dispatcher. */
public final class SessionService {
    public static final int MAX_RETRIES = ReconnectBudget.MAX_ATTEMPTS;
    public enum State { IDLE, CONNECTING, CONNECTED, RECONNECT_WAIT, RECONNECTING, DISCONNECTED, FAILED }

    public record Status(long id, String profileId, State state, long connectedAt,
                         BusinessException failure) { }

    public record TransportStatus(long epoch, FrameSyncState sync, ConnectionHealth health,
                                  boolean serverPush, boolean fastColor, int targetFps, boolean awaitingRefresh, boolean inputCongested,
                                  int retryAttempt, int retrySeconds, SessionMetrics.Sample sample,
                                  boolean degraded, Reason lastAdjustment, int previousFps,
                                  TransportProgress progress, EncodingCapabilities encoding,
                                  EncodingStatistics encodingStats,
                                  FramePipelineProgress.Snapshot pipeline,
                                  FrameRecoveryStatus recovery,
                                  TrafficEstimate traffic,
                                  TrafficControlStatus trafficControl) { }

    public interface Observer {
        void onState(State state);
        void onFrame(Frame frame);
        void onCursor(int x, int y);
        void onDisplaysChanged();
        default void onPerformance(float fps, long waitMs, long decodeMs) { }
        default void onFrameRefreshState(FrameRefreshState state) { }
        default void onTransportStatus(TransportStatus status) { }
        default void onRenderRecovery() { }
        default void onLocalRedrawRequested(boolean rebindOutput) { }
    }

    /** Complete seed or immutable dirty regions from a validated generation, with per-frame metadata. */
    public static final class Frame {
        public final long epoch, generation, sequence;
        public final int width, height;
        public final int[] pixels;
        public final List<FrameRegion> regions;
        public final long decodedAtNs;
        public final long publishedAtNs;
        public final boolean completeBaseline;
        public final boolean pixelUpdateObserved;
        public final long encodingObservationGeneration;
        private final long queuedAt;
        private final int storedPixels;

        private Frame(long epoch, long generation, long sequence, int width, int height,
                      int[] pixels, List<FrameRegion> regions, long queuedAt, int storedPixels,
                      long decodedAtNs, long publishedAtNs, boolean completeBaseline,
                      boolean pixelUpdateObserved, long encodingObservationGeneration) {
            this.epoch = epoch;
            this.generation = generation;
            this.sequence = sequence;
            this.width = width;
            this.height = height;
            this.pixels = pixels;
            this.regions = regions;
            this.queuedAt = queuedAt;
            this.storedPixels = storedPixels;
            this.decodedAtNs = decodedAtNs;
            this.publishedAtNs = publishedAtNs;
            this.completeBaseline = completeBaseline;
            this.pixelUpdateObserved = pixelUpdateObserved;
            this.encodingObservationGeneration = encodingObservationGeneration;
        }
    }

    @FunctionalInterface public interface DiagnosticLog {
        void accept(LogLevel level, String category, String message);
    }

    @FunctionalInterface public interface DelayScheduler {
        /** Schedules a command on the UI dispatcher and returns its cancellation action. */
        Runnable schedule(long delayMillis, Runnable task);
    }

    private static final long SECOND = 1_000_000_000L;
    private static final ScheduledThreadPoolExecutor TIMERS = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "vnc-session-timers");
        thread.setDaemon(true);
        return thread;
    });
    private static final ExecutorService SNAPSHOT_WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "vnc-frame-snapshot");
        thread.setDaemon(true);
        return thread;
    });
    static { TIMERS.setRemoveOnCancelPolicy(true); }

    private final RemoteSession session;
    private final SavedProfiles profiles;
    private final SavedPasswords passwords;
    private final ViewerPreferences preferences;
    private final List<Consumer<Status>> stateObservers = new ArrayList<>();
    private final Executor reader, ui;
    private final DiagnosticLog log;
    private final Consumer<BusinessException> logFailure;
    private final DelayScheduler delays;
    private final DelayScheduler backgroundDelays;
    private final LongSupplier clock;
    private final ReconnectBudget budget;
    private final EncodingFallbackState encodingFallback = new EncodingFallbackState();
    private final FrameHealthMonitor healthMonitor = new FrameHealthMonitor();
    private final FrameRecoveryPolicy recoveryPolicy = new FrameRecoveryPolicy();
    private final FrameRecoveryBudget recoveryBudget = new FrameRecoveryBudget();
    private final TrafficEstimator trafficEstimator = new TrafficEstimator();
    private final DisplayScopeController displayScope = new DisplayScopeController();
    private final TrafficActionCoordinator trafficCoordinator = new TrafficActionCoordinator();
    private final FrameSnapshotCoordinator snapshotCoordinator;
    private final FrameRecoveryController recoveryController;
    private final MainThreadHeartbeat mainThreadHeartbeat;
    private final ArrayDeque<Long> renderRecoveries = new ArrayDeque<>(2);
    private volatile Events current;
    private volatile Subscription output;
    private volatile boolean recoveryInProgress;
    private volatile boolean suppressUntrustedDeltas;
    private volatile boolean autoRecoveryExhausted;
    private volatile boolean expectDraws;
    private volatile State state = State.IDLE;
    private boolean keyboardFilterEnabled, authenticated, fastColor, serverPush;
    private volatile boolean autoReconnect = true;
    private boolean fallbackRetryAvailable;
    private String profileId, desktop;
    private long id, epoch, connectedAt, synchronizedAt, retryAt, retryToken, tickToken, monitorToken;
    private long appliedGeneration = -1, appliedSequence, drawnSequence, lastDraw;
    private int targetFps, previousFps;
    private long sampledWindow;
    private AdaptiveTrafficController trafficController;
    private TrafficActionCoordinator.TaskToken activeTrafficToken;
    private boolean appleIntervalRejected, appleRequestPacedRejected;
    private volatile TrafficControlMode.ApplePushStatus applePushStatus = TrafficControlMode.ApplePushStatus.standardRfb();
    private volatile TrafficControlStatus trafficControlStatus = TrafficControlStatus.initial();
    private Stage qualityStage = Stage.UNKNOWN;
    private Reason lastAdjustment = Reason.NONE;
    private Runnable cancelTick, cancelRetry, cancelMonitor;
    private BusinessException failure;
    private ConnectionProfile profileSnapshot;
    private ConnectionCredentials credentials;
    private AuthMode effectiveAuth;
    private ViewerSettings sessionSettings;
    private EncodingCapabilities encodingCapabilities;
    private ConnectionMode connectionMode;
    private EndpointFamily endpointFamily;
    private volatile ConnectionHealth health = ConnectionHealth.DISCONNECTED;
    private volatile FrameSyncState sync = FrameSyncState.WAITING_SEED;
    private FrameRefreshState frameRefreshState = FrameRefreshState.CURRENT;
    private FramePipelineProgress.OutputType outputType = FramePipelineProgress.OutputType.PAD;
    private long outputGeneration;
    private boolean outputSwitching;
    private volatile FrameRecoveryStatus recoveryStatus = FrameRecoveryStatus.initial();

    public SessionService(RemoteSession session, SavedProfiles profiles, SavedPasswords passwords,
                          ViewerPreferences preferences, Executor reader, Executor ui,
                          BiConsumer<LogLevel, String> log, Consumer<BusinessException> logFailure) {
        this(session, profiles, passwords, preferences, reader, ui,
                (level, category, message) -> log.accept(level, message), logFailure);
    }

    public SessionService(RemoteSession session, SavedProfiles profiles, SavedPasswords passwords,
                          ViewerPreferences preferences, Executor reader, Executor ui,
                          DiagnosticLog log, Consumer<BusinessException> logFailure) {
        this(session, profiles, passwords, preferences, reader, ui, log, logFailure, System::nanoTime,
                Math::random, (delay, task) -> {
                    var future = TIMERS.schedule(() -> ui.execute(task), delay, TimeUnit.MILLISECONDS);
                    return () -> future.cancel(false);
                }, (delay, task) -> {
                    var future = TIMERS.schedule(task, delay, TimeUnit.MILLISECONDS);
                    return () -> future.cancel(false);
                }, SNAPSHOT_WORKER);
    }

    public SessionService(RemoteSession session, SavedProfiles profiles, SavedPasswords passwords,
                          ViewerPreferences preferences, Executor reader, Executor ui,
                          DiagnosticLog log, Consumer<BusinessException> logFailure,
                          LongSupplier clock, DoubleSupplier jitter, DelayScheduler delays) {
        this(session, profiles, passwords, preferences, reader, ui, log, logFailure, clock, jitter,
                delays, delays, SNAPSHOT_WORKER);
    }

    private SessionService(RemoteSession session, SavedProfiles profiles, SavedPasswords passwords,
                           ViewerPreferences preferences, Executor reader, Executor ui,
                           DiagnosticLog log, Consumer<BusinessException> logFailure,
                           LongSupplier clock, DoubleSupplier jitter,
                           DelayScheduler delays, DelayScheduler backgroundDelays, Executor snapshotWorker) {
        this.session = session;
        this.profiles = profiles;
        this.passwords = passwords;
        this.preferences = preferences;
        this.reader = reader;
        this.ui = ui;
        this.log = log;
        this.logFailure = logFailure;
        this.clock = clock;
        this.delays = delays;
        this.backgroundDelays = backgroundDelays;
        budget = new ReconnectBudget(jitter);
        snapshotCoordinator = new FrameSnapshotCoordinator(snapshotWorker, backgroundDelays);
        mainThreadHeartbeat = new MainThreadHeartbeat(ui, log, clock);
        recoveryController = new FrameRecoveryController(healthMonitor, recoveryPolicy, recoveryBudget,
                clock, new FrameRecoveryController.Actions() {
            @Override public void triggerLocalRedraw(long targetEpoch, long targetGen, boolean rebindOutput) {
                triggerLocalRedraw(targetEpoch, targetGen, 0L, rebindOutput);
            }

            @Override public void triggerLocalRedraw(long targetEpoch, long targetGen,
                                                     long targetOutputGen, boolean rebindOutput) {
                ui.execute(() -> {
                    Events activeEvents = current;
                    Subscription target = output;
                    if (state != State.CONNECTED || activeEvents == null || activeEvents.epoch != targetEpoch
                            || (targetGen > 0L && activeEvents.generation != targetGen)
                            || (targetOutputGen > 0L && outputGeneration != targetOutputGen)
                            || target == null) return;
                    target.observer.onLocalRedrawRequested(rebindOutput);
                });
            }

            @Override public boolean triggerLocalSnapshot(long targetEpoch, long targetGen,
                                                          FrameSnapshotCoordinator.Callback callback) {
                return triggerLocalSnapshot(targetEpoch, targetGen, 0L, callback);
            }

            @Override public boolean triggerLocalSnapshot(long targetEpoch, long targetGen,
                                                          long targetOutputGen,
                                                          FrameSnapshotCoordinator.Callback callback) {
                Events activeEvents = current;
                if (state != State.CONNECTED || activeEvents == null || activeEvents.epoch != targetEpoch
                        || (targetGen > 0L && activeEvents.generation != targetGen)
                        || (targetOutputGen > 0L && outputGeneration != targetOutputGen)) {
                    return false;
                }
                return snapshotCoordinator.request(targetEpoch, targetGen, () -> {
                    Events ev = current;
                    if (state != State.CONNECTED || ev == null || ev.epoch != targetEpoch
                            || (targetGen > 0L && ev.generation != targetGen)
                            || (targetOutputGen > 0L && outputGeneration != targetOutputGen)) {
                        return false;
                    }
                    return session.requestLocalFrameSnapshot(targetGen);
                }, callback);
            }

            @Override public boolean triggerRemoteRefresh(long targetEpoch, long targetGen, RefreshReason reason) {
                Events activeEvents = current;
                if (state != State.CONNECTED || activeEvents == null || activeEvents.epoch != targetEpoch
                        || (targetGen > 0L && activeEvents.generation != targetGen)) {
                    return false;
                }
                return session.redraw(reason);
            }

            @Override public void cancelRemoteRefresh() {
                session.cancelPendingRefresh();
            }

            @Override public boolean triggerTransportReconnect(long targetEpoch, String reason) {
                if (!autoReconnect) return false;
                ui.execute(() -> {
                    Events activeEvents = current;
                    if (state != State.CONNECTED || activeEvents == null || activeEvents.epoch != targetEpoch
                            || !autoReconnect || activeEvents.manualReconnect) return;
                    long now = clock.getAsLong();
                    budget.begin(now);
                    if (!budget.canAttempt(now)) {
                        recoveryController.cancel("RECONNECT_BUDGET_EXHAUSTED");
                        return;
                    }
                    diagnostic(LogLevel.WARN, "FRAME_RECOVERY",
                            "Escalating to L4 transport reconnect reason=" + reason);
                    activeEvents.error = new BusinessException(Code.TRANSPORT_STALLED);
                    resetOutput(FrameSyncState.WAITING_SEED);
                    session.end(false);
                    notifyTransport(false);
                });
                return true;
            }

            @Override public void setDeltaSuppression(boolean suppress, boolean exhausted) {
                suppressUntrustedDeltas = suppress;
                autoRecoveryExhausted = exhausted;
                recoveryInProgress = recoveryController != null && recoveryController.status().recovering();
            }

            @Override public void onStatusChanged(FrameRecoveryStatus status) {
                recoveryStatus = status;
                recoveryInProgress = status.recovering();
                autoRecoveryExhausted = status.exhausted();
                ui.execute(() -> {
                    if (status.recovering()) {
                        preemptAutoTraffic(PreemptionCause.FRAME_RECOVERY,
                                "FRAME_RECOVERY_" + status.healthState());
                    }
                    if (output != null) notifyTransport(false);
                });
            }

            @Override public void log(LogLevel level, String category, String message) {
                diagnostic(level, category, message);
            }
        });
    }

    public long start(String profileId, ConnectionCredentials overrides) {
        if (active()) throw new BusinessException(Code.SESSION_BUSY);
        long attempt = ++id;
        this.profileId = profileId;
        desktop = null;
        failure = null;
        connectedAt = 0;
        connectionMode = null;
        authenticated = false;
        budget.reset();
        session.focus(false);
        renderRecoveries.clear();
        trafficEstimator.resetForNewLogicalSession(attempt);
        recoveryController.resetForNewLogicalSession(clock.getAsLong());
        try {
            profileSnapshot = profiles.find(profileId);
            if (profileSnapshot == null || profileSnapshot.host.trim().isEmpty())
                throw new BusinessException(Code.INVALID_PROFILE);
            connectionMode = profileSnapshot.connectionMode;
            credentials = credentialsFor(profileSnapshot.authMode, overrides);
            effectiveAuth = credentials.mode;
            sessionSettings = preferences.read();
            fastColor = sessionSettings.fastColor;
            targetFps = sessionSettings.targetFps;
            autoReconnect = sessionSettings.quality.autoReconnect();
            encodingFallback.reset(sessionSettings.encodingMode);
            encodingCapabilities = null;
            fallbackRetryAvailable = false;
            startTransport(false);
            if (active()) {
                scheduleTick();
                scheduleMonitor();
            }
        } catch (BusinessException error) {
            fail(error);
        }
        return attempt;
    }

    private ConnectionCredentials credentialsFor(AuthMode configured, ConnectionCredentials overrides) {
        AuthMode mode = configured == AuthMode.AUTO && overrides != null && overrides.mode != null
                ? overrides.mode : configured;
        String username = overrides != null && overrides.username != null
                ? overrides.username.trim() : profileSnapshot.username.trim();
        if (mode == AuthMode.VNC_PASSWORD) username = "";
        return new ConnectionCredentials(mode, username,
                passwords.forConnection(profileId, overrides == null ? null : overrides.password));
    }

    private void startTransport(boolean retrying) {
        snapshotCoordinator.cancel();
        endpointFamily = null;
        encodingCapabilities = null;
        fallbackRetryAvailable = false;
        health = ConnectionHealth.HEALTHY;
        frameRefreshState = FrameRefreshState.CURRENT;
        recoveryInProgress = false;
        suppressUntrustedDeltas = false;
        autoRecoveryExhausted = false;
        resetOutput(FrameSyncState.WAITING_SEED);
        Events events = new Events(++epoch);
        displayScope.reset();
        long now = clock.getAsLong();
        events.pipeline.recordOutputState(outputType, outputGeneration, expectDraws, outputSwitching, now);
        current = events;
        recoveryController.onTransportStarted(epoch, now);
        if (retrying) targetFps = sessionSettings.quality.reconnectFps(targetFps);
        resetQuality();
        if (sessionSettings != null
                && sessionSettings.encodingMode != encodingFallback.configuredMode()) {
            encodingFallback.reset(sessionSettings.encodingMode);
        }
        EncodingMode effectiveEncoding = encodingFallback.effectiveMode();
        try {
            Runnable run = session.start(profileSnapshot, credentials.username, credentials.password,
                    credentials.mode, targetFps, fastColor, effectiveEncoding, events);
            diagnostic(LogLevel.DEBUG, retrying ? "RECONNECT" : "RFB", "TCP dial mode=" + connectionMode
                    + " epoch=" + epoch + " retry=" + budget.attempts() + " encMode=" + effectiveEncoding);
            publish(retrying ? State.RECONNECTING : State.CONNECTING);
            reader.execute(() -> {
                if (current != events) return;
                try {
                    run.run();
                } catch (RuntimeException error) {
                    events.onError(new BusinessException(Code.INTERNAL_ERROR, error));
                } finally {
                    ui.execute(() -> transportEnded(events));
                }
            });
        } catch (BusinessException error) {
            fail(error);
        } catch (RuntimeException error) {
            fail(new BusinessException(Code.INTERNAL_ERROR, error));
        }
    }

    private void transportEnded(Events events) {
        if (current != events) return;
        trafficEstimator.commitTransportTotals(events.logicalId, events.epoch,
                events.metrics.totalRfbRxBytes(), events.metrics.totalRfbTxBytes());
        snapshotCoordinator.cancel();
        current = null;
        session.end(false);
        resetOutput(FrameSyncState.WAITING_SEED);
        health = ConnectionHealth.DISCONNECTED;
        BusinessException error = events.error;
        if (events.manualReconnect && sessionSettings != null
                && sessionSettings.encodingMode != encodingFallback.configuredMode()) {
            encodingFallback.reset(sessionSettings.encodingMode);
        }
        boolean encodingFallbackTriggered = authenticated && !events.manualReconnect
                && recoveryPolicy.shouldTriggerEncodingFallback(
                        error, encodingFallback, events.appleServer, events.validatedFrame);
        if (encodingFallbackTriggered) {
            if (encodingCapabilities != null) {
                encodingCapabilities = encodingCapabilities.withPendingFallback(
                        encodingFallback.configuredMode(),
                        encodingFallback.effectiveMode(),
                        encodingFallback.fallbackCount(),
                        encodingFallback.lastReason(),
                        encodingFallback.failedEncodings());
            }
            diagnostic(LogLevel.INFO, "CODEC", "Encoding fallback effective=" + encodingFallback.effectiveMode()
                    + " reason=" + encodingFallback.lastReason()
                    + " count=" + encodingFallback.fallbackCount()
                    + " autoReconnect=" + autoReconnect);
            if (encodingFallback.failedEncodings().contains(EncodingCapabilities.ENCODING_ARD_MVS)
                    || encodingFallback.configuredMode() == EncodingMode.ARD_MVS_PREFERRED) {
                diagnostic(LogLevel.INFO, "MVS", "MVS fallback effective=" + encodingFallback.effectiveMode()
                        + " reason=" + encodingFallback.lastReason()
                        + " count=" + encodingFallback.fallbackCount());
            }
        }
        if (!authenticated || (!encodingFallbackTriggered && error != null && !retryable(error.code()))) {
            fail(error == null ? new BusinessException(Code.CONNECTION_FAILED) : error);
            return;
        }
        if (!autoReconnect && !events.manualReconnect) {
            fallbackRetryAvailable = encodingFallbackTriggered;
            fail(error == null ? new BusinessException(Code.CONNECTION_FAILED) : error);
            return;
        }
        if (error != null) {
            logFailure.accept(error);
            failure = error;
        }
        budget.begin(clock.getAsLong());
        queueRetry(events.manualReconnect || encodingFallbackTriggered);
    }

    private void queueRetry(boolean immediate) {
        long now = clock.getAsLong();
        long delay = budget.nextDelay(now);
        if (delay < 0) {
            fail(new BusinessException(Code.RECONNECT_EXHAUSTED));
            return;
        }
        cancelRetry();
        retryAt = now + (immediate ? 0 : delay);
        long token = retryToken;
        diagnostic(LogLevel.INFO, "RECONNECT", "Waiting attempt=" + (budget.attempts() + 1)
                + " delayMs=" + (immediate ? 0 : delay / 1_000_000)
                + " reason=" + (failure == null ? "MANUAL" : failure.code()));
        publish(State.RECONNECT_WAIT);
        if (state != State.RECONNECT_WAIT || token != retryToken) return;
        cancelRetry = delays.schedule(Math.max(0, (retryAt - now + 999_999L) / 1_000_000L),
                () -> retryWhenReady(token));
    }

    private void retryWhenReady(long token) {
        if (token != retryToken || state != State.RECONNECT_WAIT) return;
        cancelRetry();
        if (!budget.canAttempt(clock.getAsLong())) {
            fail(new BusinessException(Code.RECONNECT_EXHAUSTED));
            return;
        }
        budget.attempted();
        startTransport(true);
    }

    private void cancelRetry() {
        retryToken++;
        if (cancelRetry != null) cancelRetry.run();
        cancelRetry = null;
        retryAt = 0;
    }

    public boolean canRetry() {
        return authenticated && (state == State.CONNECTED || state == State.RECONNECT_WAIT
                || (state == State.FAILED && failure != null
                        && (retryable(failure.code()) || fallbackRetryAvailable)));
    }

    public boolean retryNow() {
        if (!canRetry()) return false;
        snapshotCoordinator.cancel();
        recoveryController.cancel("MANUAL_RECONNECT");
        if (state == State.RECONNECT_WAIT) {
            retryWhenReady(retryToken);
        } else if (state == State.CONNECTED) {
            current.manualReconnect = true;
            resetOutput(FrameSyncState.WAITING_SEED);
            session.end(true);
            notifyTransport(false);
        } else {
            try {
                if (sessionSettings != null
                        && sessionSettings.encodingMode != encodingFallback.configuredMode()) {
                    encodingFallback.reset(sessionSettings.encodingMode);
                }
                credentials = credentialsFor(effectiveAuth, null);
                failure = null;
                budget.reset();
                budget.begin(clock.getAsLong());
                queueRetry(true);
                if (active()) {
                    scheduleTick();
                    scheduleMonitor();
                }
            } catch (BusinessException error) {
                fail(error);
            }
        }
        return true;
    }

    private static boolean retryable(Code code) {
        return switch (code) {
            case CONNECTION_FAILED, TRANSPORT_STALLED, INPUT_BACKLOG, RECONNECT_EXHAUSTED,
                    TAILNET_VPN_UNAVAILABLE, TAILNET_DNS_FAILED, TAILNET_ROUTE_UNAVAILABLE,
                    TAILNET_TCP_FAILED -> true;
            default -> false;
        };
    }

    private void fail(BusinessException error) {
        Events ending = current;
        if (ending != null) {
            trafficEstimator.commitTransportTotals(ending.logicalId, ending.epoch,
                    ending.metrics.totalRfbRxBytes(), ending.metrics.totalRfbTxBytes());
        }
        current = null;
        session.end(false);
        clearRecovery();
        health = ConnectionHealth.DISCONNECTED;
        resetOutput(FrameSyncState.WAITING_SEED);
        failure = error;
        logFailure.accept(error);
        publish(State.FAILED);
    }

    private void clearRecovery() {
        credentials = null;
        cancelRetry();
        tickToken++;
        if (cancelTick != null) cancelTick.run();
        cancelTick = null;
        cancelMonitorTask();
        mainThreadHeartbeat.reset();
        snapshotCoordinator.cancel();
        recoveryController.cancel("SESSION_ENDED");
        synchronizedAt = 0;
    }

    private synchronized void scheduleMonitor() {
        if (cancelMonitor != null) return;
        long token = ++monitorToken;
        long intervalMs = TimeUnit.NANOSECONDS.toMillis(healthMonitor.config().checkIntervalNs());
        cancelMonitor = backgroundDelays.schedule(intervalMs, () -> {
            synchronized (SessionService.this) {
                if (monitorToken != token || !active()) return;
                cancelMonitor = null;
            }
            evaluateFrameHealthBackground();
            if (active()) scheduleMonitor();
        });
    }

    private synchronized void cancelMonitorTask() {
        monitorToken++;
        if (cancelMonitor != null) cancelMonitor.run();
        cancelMonitor = null;
    }

    /** Executes independent frame health & recovery timeout evaluation off the Android UI main thread. */
    private void evaluateFrameHealthBackground() {
        Events activeEvents = current;
        if (state != State.CONNECTED || activeEvents == null || activeEvents.manualReconnect) return;
        long now = clock.getAsLong();
        mainThreadHeartbeat.poll(now, expectDraws && output != null);
        boolean reconnectAvail = !budget.running() || budget.canAttempt(now);
        recoveryController.evaluate(
                now,
                activeEvents.pipeline.snapshot(now),
                true,
                sync == FrameSyncState.SYNCED,
                health == ConnectionHealth.STALLED,
                autoReconnect,
                reconnectAvail);
    }

    private void scheduleTick() {
        if (cancelTick != null) return;
        long token = ++tickToken;
        cancelTick = delays.schedule(1000, () -> {
            if (tickToken != token || !active()) return;
            cancelTick = null;
            tick();
            if (active()) scheduleTick();
        });
    }

    private void tick() {
        long now = clock.getAsLong();
        boolean waitingForNetwork = state == State.RECONNECTING || state == State.RECONNECT_WAIT;
        boolean waitingForRemoteSeed = state == State.CONNECTED && current != null && !current.validatedFrame;
        if (budget.expired(now) && (waitingForNetwork || (waitingForRemoteSeed && !current.readingWithProgress()))) {
            fail(new BusinessException(Code.RECONNECT_EXHAUSTED));
            return;
        }
        if (budget.running() && sync == FrameSyncState.SYNCED && now - synchronizedAt >= 60 * SECOND)
            budget.reset();
        if (state == State.CONNECTED && current != null) updateQuality(now);
        notifyTransport(true);
    }

    public Status status() { return new Status(id, profileId, state, connectedAt, failure); }
    public FrameSyncState frameSync() { return sync; }
    public TransportStatus transportStatus() {
        int seconds = (int) Math.max(0, (retryAt - clock.getAsLong() + SECOND - 1) / SECOND);
        Events activeEvents = current;
        if (activeEvents != null) activeEvents.metrics.setEncodingFallbackCount(encodingFallback.fallbackCount());
        SessionMetrics.Sample sample = activeEvents == null ? null : activeEvents.metrics.snapshot(false);
        TrafficEstimate traffic = trafficEstimator.estimate(
                state == State.CONNECTED && activeEvents != null,
                activeEvents == null ? 0L : activeEvents.epoch,
                sample,
                activeEvents == null ? 0L : activeEvents.metrics.totalRfbRxBytes(),
                activeEvents == null ? 0L : activeEvents.metrics.totalRfbTxBytes());
        TrafficControlStatus tc = trafficControlStatus();
        return new TransportStatus(epoch, sync, health, serverPush, fastColor, targetFps,
                frameRefreshState == FrameRefreshState.REFRESHING || (activeEvents != null && activeEvents.manualReconnect),
                activeEvents != null && activeEvents.inputCongested,
                budget.attempts(), seconds, sample,
                qualityStage == Stage.DEGRADED, lastAdjustment, previousFps, activeEvents == null ? null : activeEvents.progress,
                encodingCapabilities, activeEvents == null ? null : activeEvents.metrics.encodingSnapshot(false),
                activeEvents == null ? null : activeEvents.pipeline.snapshot(),
                recoveryStatus,
                traffic,
                tc);
    }

    public TrafficControlStatus trafficControlStatus() {
        Events activeEvents = current;
        boolean paused = TrafficActionCoordinator.shouldPauseAutoTraffic(
                state == State.CONNECTED && activeEvents != null,
                activeEvents != null && activeEvents.manualReconnect,
                outputSwitching, sync, recoveryStatus);
        if (trafficController != null) {
            return trafficController.status(paused);
        }
        return trafficControlStatus.withPausedByRecovery(paused);
    }

    private void notifyTransport(boolean periodic) {
        Subscription target = output;
        if (target == null) return;
        TransportStatus info = transportStatus();
        target.observer.onTransportStatus(info);
        if (periodic && info.sample() != null) {
            SessionMetrics.Sample sample = info.sample();
            EncodingStatistics enc = info.encodingStats();
            target.observer.onPerformance(sample.receiveFps(), sample.firstByteP90Ms(), sample.decodeP90Ms());
            if (clock.getAsLong() - target.lastLog >= 2 * SECOND) {
                target.lastLog = clock.getAsLong();
                String ratio = enc == null || Double.isNaN(enc.overallCompressionRatio())
                        ? "n/a" : String.format(java.util.Locale.ROOT, "%.2f", enc.overallCompressionRatio());
                diagnostic(LogLevel.DEBUG, "QUALITY", "Sample mode=" + sessionSettings.quality.mode()
                        + " health=" + health + " sync=" + sync
                        + " target=" + targetFps + " rxFps=" + sample.receiveFps()
                        + " applyFps=" + sample.applyFps() + " drawFps=" + sample.drawFps()
                        + " rxMbps=" + sample.rxMbps() + " txMbps=" + sample.txMbps()
                        + " ordinary=" + sample.requests() + " full=" + sample.fullRequests()
                        + " firstByteP90Ms=" + sample.firstByteP90Ms() + " decodeP90Ms=" + sample.decodeP90Ms()
                        + " renderDepth=" + sample.renderDepth() + " renderPeak=" + sample.renderPeak()
                        + " renderAgeMs=" + sample.renderAgeMs()
                        + " dirtyPct=" + sample.dirtyPercent() + " collapsed=" + sample.collapsedFrames()
                        + " applyP90Ms=" + sample.applyP90Ms()
                        + " inputDepth=" + sample.inputDepth() + " inputAgeMs=" + sample.inputAgeMs()
                        + " inputPeak=" + sample.inputPeak() + " inputP90Ms=" + sample.inputWaitP90Ms()
                        + " inputP95Ms=" + sample.inputWaitP95Ms() + " sendP90Ms=" + sample.sendP90Ms()
                        + " decodeP50Ms=" + sample.decodeP50Ms() + " decodeP95Ms=" + sample.decodeP95Ms()
                        + " applyP50Ms=" + sample.applyP50Ms() + " applyP95Ms=" + sample.applyP95Ms()
                        + " inputP50Ms=" + sample.inputWaitP50Ms()
                        + " encEffective=" + currentRuntimeEncodingMode()
                        + " encActive=" + (enc == null || enc.activeEncodingName() == null ? "none" : enc.activeEncodingName())
                        + " encRatio=" + ratio
                        + " rectDecodeP95Ms=" + (enc == null ? -1 : enc.overallDecodeP95Ms())
                        + " rfbRxTotal=" + (enc == null ? 0 : enc.totalRfbRxBytes())
                        + " encFallback=" + encodingFallback.fallbackCount()
                        + " retries=" + budget.attempts() + " progress=" + info.progress());
                TrafficEstimate traffic = info.traffic();
                if (traffic != null && traffic.isValidSample()) {
                    diagnostic(LogLevel.DEBUG, "TRAFFIC", String.format(java.util.Locale.ROOT,
                            "rxMbps=%.3f txMbps=%.3f estMBMin=%.2f estMBHour=%.1f windowMs=%d sessionRx=%d sessionTx=%d",
                            traffic.rxMbps(), traffic.txMbps(), traffic.estimatedMbPerMin(),
                            traffic.estimatedMbPerHour(), traffic.windowMs(),
                            traffic.sessionRxBytes(), traffic.sessionTxBytes()));
                }
                TrafficControlStatus tcStatus = info.trafficControl();
                if (tcStatus != null) {
                    var pr = tcStatus.pressure();
                    diagnostic(LogLevel.DEBUG, "TRAFFIC_PRESSURE",
                            "state=" + tcStatus.state() + " type=" + pr.type() + " level=" + pr.level()
                                    + " reason=" + pr.primaryReason()
                                    + " net=" + pr.networkStressed() + " dec=" + pr.decoderStressed()
                                    + " ren=" + pr.renderStressed() + " inp=" + pr.inputStressed()
                                    + " pushMode=" + tcStatus.applePush().mode()
                                    + " displayScope=" + tcStatus.displayScope().mode());
                }
            }
        }
    }

    public void observeState(Consumer<Status> observer) { stateObservers.add(observer); }
    public void stopObservingState(Consumer<Status> observer) { stateObservers.remove(observer); }
    public ViewerSettings viewerSettings() { return active() || canRetry() ? sessionSettings : preferences.read(); }

    public void changeQuality(QualitySettings next) {
        preferences.save(preferences.read().withQuality(next));
        if (!active() && !canRetry()) return;
        QualitySettings previous = sessionSettings.quality;
        sessionSettings = sessionSettings.withQuality(next);
        autoReconnect = next.autoReconnect();
        if (previous.mode() != next.mode() || previous.fixedFps() != next.fixedFps()
                || previous.maximumFps() != next.maximumFps()) {
            preemptAutoTraffic(PreemptionCause.USER_QUALITY_CHANGED, "USER_QUALITY_CHANGED");
            int old = targetFps;
            setTargetFps(next.initialFps());
            resetQualityForPolicyChange();
            recordAdjustment(old, Reason.USER_CHANGED);
        }
        if (!autoReconnect && (state == State.RECONNECT_WAIT || state == State.RECONNECTING)) {
            BusinessException reason = failure == null ? new BusinessException(Code.CONNECTION_FAILED) : failure;
            fallbackRetryAvailable = encodingFallback.fallbackCount() > 0 && reason.encodingFailure() != null;
            fail(reason);
        } else notifyTransport(false);
    }

    /** Persists a new connection-time encoding mode without silently disconnecting the active desktop. */
    public void changeEncodingMode(EncodingMode next) {
        EncodingMode normalized = next == null ? EncodingMode.AUTO : next;
        preferences.save(preferences.read().withEncodingMode(normalized));
        if (!active() && !canRetry()) return;
        sessionSettings = sessionSettings.withEncodingMode(normalized);
        notifyTransport(false);
    }

    /** Persists advanced adaptive traffic control preferences and applies live policy updates immediately. */
    public void changeTrafficPreferences(TrafficControlPreferences next) {
        TrafficControlPreferences normalized = next == null ? TrafficControlPreferences.defaults() : next;
        preferences.save(preferences.read().withTrafficControl(normalized));
        if (!active() && !canRetry()) return;
        TrafficControlPreferences previous = sessionSettings.trafficControl;
        sessionSettings = sessionSettings.withTrafficControl(normalized);
        if (trafficController != null) {
            trafficController.updatePreferences(normalized);
        }
        // RT-24: Toggling experimental features OFF immediately cancels any active in-flight task!
        if (previous != null && previous.experimentalApplePushControl()
                && !normalized.experimentalApplePushControl()
                && state == State.CONNECTED) {
            if (activeTrafficToken != null
                    && activeTrafficToken.operationType()
                    == io.github.externalvnc.common.OperationIdentity.OperationType.APPLE_PUSH_CHANGE) {
                preemptAutoTraffic(PreemptionCause.USER_DISABLED_EXPERIMENTAL_PUSH,
                        "user_disabled_experimental_push");
            } else {
                session.rollbackApplePush("user_disabled_experimental_push");
            }
        }
        if (previous != null && previous.experimentalRuntimeEncodingSwitch()
                && !normalized.experimentalRuntimeEncodingSwitch()
                && state == State.CONNECTED) {
            if (activeTrafficToken != null
                    && activeTrafficToken.operationType()
                    == io.github.externalvnc.common.OperationIdentity.OperationType.ENCODING_SWITCH) {
                preemptAutoTraffic(PreemptionCause.USER_DISABLED_EXPERIMENTAL_SWITCH,
                        "user_disabled_experimental_encoding_switch");
            } else {
                session.cancelRuntimeEncodingSwitch("user_disabled_experimental_encoding_switch");
            }
        }
        diagnostic(LogLevel.INFO, "TRAFFIC_CONTROL",
                "prefs autoEnc=" + normalized.autoEncoding()
                        + " weakSingleDisplay=" + normalized.weakNetSingleDisplay()
                        + " softBudgetMBMin=" + normalized.softBudgetMbPerMin()
                        + " expPush=" + normalized.experimentalApplePushControl()
                        + " expEncSwitch=" + normalized.experimentalRuntimeEncodingSwitch());
        notifyTransport(false);
    }

    /** Single source of truth for the active transport's current runtime encoding mode (FR-08 / BUG-08). */
    EncodingMode currentRuntimeEncodingMode() {
        return encodingCapabilities != null
                ? encodingCapabilities.effectiveMode()
                : encodingFallback.effectiveMode();
    }

    private enum PreemptionCause {
        FRAME_RECOVERY,
        MANUAL_REFRESH,
        USER_DISPLAY_SWITCH,
        USER_QUALITY_CHANGED,
        USER_DISABLED_EXPERIMENTAL_SWITCH,
        USER_DISABLED_EXPERIMENTAL_PUSH,
        FRAME_GENERATION_CHANGED
    }

    private void resetQuality() {
        TrafficControlPreferences tcPrefs = sessionSettings == null
                ? TrafficControlPreferences.defaults() : sessionSettings.trafficControl;
        trafficController = new AdaptiveTrafficController(sessionSettings.quality, targetFps, tcPrefs);
        trafficCoordinator.resetForNewTransport();
        activeTrafficToken = null;
        appleIntervalRejected = false;
        appleRequestPacedRejected = false;
        applePushStatus = serverPush ? TrafficControlMode.ApplePushStatus.defaultPush(
                session.frameWidth(), session.frameHeight())
                : TrafficControlMode.ApplePushStatus.standardRfb();
        trafficControlStatus = trafficController.status(false);
        qualityStage = sessionSettings.quality.fixedFps() == 0 ? Stage.WARMING_UP : Stage.FIXED;
        lastAdjustment = Reason.NONE;
        previousFps = targetFps;
        sampledWindow = current == null ? 0 : current.metrics.completedWindows();
    }

    private void resetQualityForPolicyChange() {
        resetQuality();
        if (current != null) sampledWindow++;
    }

    public void defaultNetworkChanged() {
        // Default Android network changes also occur while a VPN socket remains healthy.
        if (state == State.CONNECTED) resetQualityForPolicyChange();
    }

    private void preemptAutoTraffic(PreemptionCause cause, String detail) {
        long now = clock.getAsLong();
        TrafficActionCoordinator.TaskToken cleared = trafficCoordinator.clearActive();
        activeTrafficToken = null;
        if (trafficController != null) {
            trafficController.cancelPendingForPreemption(detail, now);
            trafficControlStatus = trafficController.status(cause == PreemptionCause.FRAME_RECOVERY);
        }
        if (cleared != null) {
            diagnostic(LogLevel.INFO, "TRAFFIC_CONTROL",
                    "action=PREEMPTED cause=" + cause + " detail=" + detail
                            + " token=" + cleared.trafficActionToken());
            if (state == State.CONNECTED
                    && (cleared.operationType()
                    == io.github.externalvnc.common.OperationIdentity.OperationType.ENCODING_SWITCH
                    || cause == PreemptionCause.USER_DISABLED_EXPERIMENTAL_SWITCH)) {
                session.cancelRuntimeEncodingSwitch(detail);
            }
        }
        boolean rollbackPush = cause == PreemptionCause.FRAME_RECOVERY
                || cause == PreemptionCause.MANUAL_REFRESH
                || cause == PreemptionCause.USER_DISABLED_EXPERIMENTAL_PUSH;
        if (state == State.CONNECTED && serverPush
                && applePushStatus != null
                && (applePushStatus.mode() != TrafficControlMode.PushMode.DEFAULT_PUSH
                || applePushStatus.isTransitionInFlight())
                && rollbackPush) {
            session.rollbackApplePush(detail);
        }
    }

    private void updateQuality(long now) {
        Events activeEvents = current;
        if (activeEvents == null || trafficController == null) return;
        long window = activeEvents.metrics.completedWindows();
        if (window <= sampledWindow) return;
        sampledWindow = window;

        SessionMetrics.Sample pressureSample = activeEvents.metrics.snapshot(true);
        SessionMetrics.Sample trafficSample = activeEvents.metrics.snapshot(false);
        EncodingStatistics encStats = activeEvents.metrics.encodingSnapshot(false);
        FramePipelineProgress.Snapshot pipeSnap = activeEvents.pipeline.snapshot(now);
        TrafficEstimate traffic = trafficEstimator.estimate(true, activeEvents.epoch, trafficSample,
                activeEvents.metrics.totalRfbRxBytes(), activeEvents.metrics.totalRfbTxBytes());
        SessionMetrics.Sample sample = pressureSample;
        boolean pausedByRecovery = TrafficActionCoordinator.shouldPauseAutoTraffic(
                state == State.CONNECTED, activeEvents.manualReconnect, outputSwitching, sync, recoveryStatus);

        // Verify any in-flight experimental Apple Push or Display Scope transition before deciding next action.
        if (!pausedByRecovery) {
            long observedBps = sample.elapsedNs() > 0L
                    ? (long) (sample.rxBytes() * 1_000_000_000.0 / sample.elapsedNs()) : 0L;
            if (applePushStatus != null && applePushStatus.isTransitionInFlight()) {
                TrafficControlMode.ApplePushStatus nextPush =
                        session.evaluateApplePushVerification(observedBps, sample.receiveFps(), sample.received());
                applePushStatus = nextPush;
                if (!nextPush.isTransitionInFlight() && activeTrafficToken != null
                        && activeTrafficToken.operationType()
                        == io.github.externalvnc.common.OperationIdentity.OperationType.APPLE_PUSH_CHANGE) {
                    switch (nextPush.phase()) {
                        case EFFECTIVE -> {
                            trafficController.recordActionOutcome(activeTrafficToken.trafficActionToken(),
                                    TrafficAction.Result.EFFECTIVE, nextPush.mode().name(), now);
                            activeTrafficToken = null;
                            trafficCoordinator.clearActive();
                        }
                        case UNSUPPORTED -> {
                            TrafficAction last = trafficController.status(false).lastAction();
                            if (last.applePushCommand() == TrafficAction.ApplePushCommand.THROTTLED_PUSH) {
                                appleIntervalRejected = true;
                            } else if (last.applePushCommand() == TrafficAction.ApplePushCommand.REQUEST_PACED) {
                                appleRequestPacedRejected = true;
                            }
                            trafficController.recordActionOutcome(activeTrafficToken.trafficActionToken(),
                                    TrafficAction.Result.UNSUPPORTED, nextPush.detail(), now);
                            activeTrafficToken = null;
                            trafficCoordinator.clearActive();
                        }
                        case INCONCLUSIVE -> {
                            trafficController.recordActionOutcome(activeTrafficToken.trafficActionToken(),
                                    TrafficAction.Result.ROLLED_BACK, nextPush.detail(), now);
                            activeTrafficToken = null;
                            trafficCoordinator.clearActive();
                        }
                        case FAILED, IDLE -> {
                            trafficController.recordActionOutcome(activeTrafficToken.trafficActionToken(),
                                    TrafficAction.Result.FAILED, nextPush.detail(), now);
                            activeTrafficToken = null;
                            trafficCoordinator.clearActive();
                        }
                        case REQUESTED, WAITING_SEND, WAITING_VERIFY, ROLLING_BACK -> { }
                    }
                }
            }
            DisplayScopeController.VerifyResult dsResult = displayScope.evaluateVerification(now);
            if (dsResult == DisplayScopeController.VerifyResult.IGNORED_BY_SERVER && activeTrafficToken != null) {
                trafficController.recordActionOutcome(activeTrafficToken.trafficActionToken(),
                        TrafficAction.Result.UNSUPPORTED, "server_ignored_set_display", now);
                activeTrafficToken = null;
                trafficCoordinator.clearActive();
            }
        }

        RemoteDisplay candidateDisplay = displayScope.pickAutoTargetDisplay();
        AdaptiveTrafficController.Evaluation eval = trafficController.evaluate(
                sample,
                encStats,
                activeEvents.progress,
                pipeSnap,
                traffic,
                applePushStatus,
                appleIntervalRejected,
                appleRequestPacedRejected,
                displayScope.status(),
                candidateDisplay == null ? null : candidateDisplay.id,
                encodingCapabilities,
                currentRuntimeEncodingMode(),
                targetFps,
                pausedByRecovery,
                now);

        trafficControlStatus = eval.status();
        var decision = eval.fpsDecision();
        qualityStage = decision.stage();
        if (targetFps != decision.fps()) {
            int old = targetFps;
            setTargetFps(decision.fps());
            recordAdjustment(old, decision.reason());
        }
        if (eval.additionalAction().isActionable() && !pausedByRecovery) {
            executeTrafficAction(eval.additionalAction(), sample, now);
        }
    }

    private void executeTrafficAction(TrafficAction action, SessionMetrics.Sample sample, long now) {
        Events activeEvents = current;
        if (activeEvents == null) return;
        diagnostic(LogLevel.INFO, "TRAFFIC_CONTROL",
                "action=" + action.kind() + " token=" + action.token() + " detail=" + action.detail());
        long baselineBps = sample.elapsedNs() > 0L
                ? (long) (sample.rxBytes() * 1_000_000_000.0 / sample.elapsedNs()) : 0L;
        switch (action.kind()) {
            case ADJUST_FPS -> {
                if (action.toFps() > 0 && action.toFps() != targetFps) {
                    int old = targetFps;
                    setTargetFps(action.toFps());
                    recordAdjustment(old, Reason.RECEIVE_DECODE_PRESSURE);
                }
                trafficController.recordActionOutcome(action.token(), TrafficAction.Result.EFFECTIVE,
                        action.detail(), now);
            }
            case ADJUST_APPLE_PUSH -> {
                boolean authorized = sessionSettings != null
                        && sessionSettings.trafficControl.experimentalApplePushControl();
                boolean started = switch (action.applePushCommand()) {
                    case THROTTLED_PUSH -> session.requestApplePushThrottle(
                            action.applePushIntervalMs(), authorized, baselineBps, sample.receiveFps());
                    case REQUEST_PACED -> session.requestAppleRequestPaced(
                            authorized, baselineBps, sample.receiveFps());
                    case REGION, NONE -> false;
                };
                if (started) {
                    applePushStatus = session.applePushStatus();
                    activeTrafficToken = trafficCoordinator.beginAction(id, activeEvents.epoch,
                            activeEvents.generation, outputGeneration, action.token(),
                            io.github.externalvnc.common.OperationIdentity.OperationType.APPLE_PUSH_CHANGE);
                    trafficController.recordActionOutcome(action.token(), TrafficAction.Result.VERIFYING,
                            action.detail(), now);
                } else {
                    trafficController.recordActionOutcome(action.token(), TrafficAction.Result.UNSUPPORTED,
                            "push_request_rejected", now);
                }
            }
            case SWITCH_DISPLAY_SCOPE -> {
                if (action.displayId() != null && selectAppleDisplay(action.displayId(), true)) {
                    activeTrafficToken = trafficCoordinator.beginAction(id, activeEvents.epoch,
                            activeEvents.generation, outputGeneration, action.token(),
                            io.github.externalvnc.common.OperationIdentity.OperationType.DISPLAY_SCOPE_SWITCH);
                    trafficController.beginSyncAwareControlTransient(now);
                    trafficController.recordActionOutcome(action.token(), TrafficAction.Result.VERIFYING,
                            action.detail(), now);
                } else {
                    trafficController.recordActionOutcome(action.token(), TrafficAction.Result.UNSUPPORTED,
                            "display_switch_failed", now);
                }
            }
            case SWITCH_ENCODING -> {
                if (!startRuntimeEncodingSwitch(action.targetEncoding(), action.token(), now)) {
                    trafficController.recordActionOutcome(action.token(), TrafficAction.Result.UNSUPPORTED,
                            "runtime_encoding_switch_unavailable", now);
                }
            }
            case SOFT_BUDGET_UNREACHABLE, SUGGEST_LOWER_RESOLUTION, REVERT_LAST, NONE -> { }
        }
        trafficControlStatus = trafficController.status(false);
    }

    private boolean startRuntimeEncodingSwitch(EncodingMode target, long actionToken, long now) {
        Events activeEvents = current;
        boolean authorized = sessionSettings != null
                && sessionSettings.trafficControl.experimentalRuntimeEncodingSwitch();
        if (activeEvents == null || !authorized || target == null) return false;
        if (!session.requestRuntimeEncodingSwitch(target, true, actionToken)) return false;
        activeTrafficToken = trafficCoordinator.beginAction(id, activeEvents.epoch,
                activeEvents.generation, outputGeneration, actionToken,
                io.github.externalvnc.common.OperationIdentity.OperationType.ENCODING_SWITCH);
        trafficController.beginSyncAwareControlTransient(now);
        trafficController.recordActionOutcome(actionToken, TrafficAction.Result.VERIFYING,
                "encoding_switch:" + target.name(), now);
        return true;
    }

    private void recordAdjustment(int previous, Reason reason) {
        previousFps = previous;
        lastAdjustment = reason;
        diagnostic(LogLevel.INFO, "QUALITY", "Mode=" + sessionSettings.quality.mode()
                + " previous=" + previous + " target=" + targetFps + " reason=" + reason);
    }

    private void diagnostic(LogLevel level, String category, String message) {
        log.accept(level, category, "session=" + id + " epoch=" + epoch + " " + message);
    }

    public void disconnect() {
        if (!active() && !canRetry()) return;
        Events ending = current;
        if (ending != null) {
            trafficEstimator.commitTransportTotals(ending.logicalId, ending.epoch,
                    ending.metrics.totalRfbRxBytes(), ending.metrics.totalRfbTxBytes());
        }
        current = null;
        session.focus(false);
        session.end(true);
        clearRecovery();
        fallbackRetryAvailable = false;
        profileSnapshot = null;
        health = ConnectionHealth.DISCONNECTED;
        resetOutput(FrameSyncState.WAITING_SEED);
        publish(State.DISCONNECTED);
    }

    public void attach(Observer observer) {
        session.focus(false);
        recoveryInProgress = false;
        suppressUntrustedDeltas = false;
        autoRecoveryExhausted = false;
        output = new Subscription(observer);
        waitingForFrame(FrameSyncState.WAITING_SEED);
        observer.onState(state);
        if (state == State.CONNECTED && attachedTo(observer) && current != null) {
            observer.onFrameRefreshState(frameRefreshState);
            current.deliverCursor();
            session.redraw(RefreshReason.SUBSCRIPTION_REBIND);
        }
        notifyTransport(false);
    }

    public void detach(Observer observer) {
        if (attachedTo(observer)) {
            expectDraws = false;
            mainThreadHeartbeat.reset();
            session.focus(false);
            waitingForFrame(FrameSyncState.WAITING_SEED);
            output = null;
            if (current != null) {
                current.metrics.renderQueue(0, 0);
                current.pipeline.recordOutputVisible(false, clock.getAsLong());
                current.pipeline.recordRenderQueueState(0, 0);
            }
        }
    }

    private void waitingForFrame(FrameSyncState next) {
        waitingForFrame(next, true);
    }

    private void waitingForFrame(FrameSyncState next, boolean resetPipelineOutput) {
        session.synchronizedFrame(false);
        sync = next;
        appliedGeneration = -1;
        appliedSequence = drawnSequence = 0;
        long now = clock.getAsLong();
        lastDraw = now;
        synchronizedAt = 0;
        if (resetPipelineOutput && current != null) current.pipeline.resetOutputSequences(now);
    }

    private void resetOutput(FrameSyncState next) {
        if (output != null) output = new Subscription(output.observer);
        if (current != null) {
            current.metrics.renderQueue(0, 0);
            current.pipeline.recordRenderQueueState(0, 0);
        }
        waitingForFrame(next);
    }

    private void publish(State next) {
        state = next;
        Status update = status();
        if (output != null) output.observer.onState(next);
        for (Consumer<Status> observer : new ArrayList<>(stateObservers)) observer.accept(update);
        notifyTransport(false);
    }

    public boolean acceptsFrame(Frame frame) {
        Events events = current;
        return events != null && frame.epoch == events.epoch && frame.generation == events.generation;
    }

    public void frameApplied(Frame frame, long durationNs) {
        if (!acceptsFrame(frame) || state != State.CONNECTED || current.manualReconnect
                || frame.sequence <= appliedSequence) return;
        long now = clock.getAsLong();
        current.metrics.applied(durationNs);
        appliedSequence = frame.sequence;
        current.pipeline.recordFrameApplied(frame.generation, frame.sequence, now);
        boolean isCompleteBaseline = frame.completeBaseline || frame.pixels != null;
        if (isCompleteBaseline) {
            snapshotCoordinator.markDelivered(frame.epoch, frame.generation);
        }
        if (isCompleteBaseline && (sync != FrameSyncState.SYNCED || appliedGeneration != frame.generation
                || suppressUntrustedDeltas || autoRecoveryExhausted || recoveryInProgress)) {
            appliedGeneration = frame.generation;
            synchronizedAt = lastDraw = now;
            sync = FrameSyncState.SYNCED;
            recoveryInProgress = false;
            suppressUntrustedDeltas = false;
            autoRecoveryExhausted = false;
            session.synchronizedFrame(true);
            if (trafficController != null) trafficController.onTransientFrameSynced(now);
            diagnostic(LogLevel.INFO, "FRAME_SYNC", "Synchronized generation=" + frame.generation
                    + " sequence=" + frame.sequence + " size=" + frame.width + "x" + frame.height);
            notifyTransport(false);
        }
        long framePixelChangeNs = frame.pixelUpdateObserved ? frame.decodedAtNs : 0L;
        recoveryController.onFrameApplied(frame.epoch, frame.generation, frame.sequence,
                isCompleteBaseline, framePixelChangeNs, now);
        session.notifyFrameAppliedForEncodingSwitch(frame.generation, frame.sequence);
    }

    public void frameDrawn(long epoch, long generation, long sequence) {
        Events events = current;
        if (events == null || state != State.CONNECTED || events.epoch != epoch
                || events.generation != generation || sequence <= drawnSequence) return;
        long now = clock.getAsLong();
        events.metrics.drawn(generation, sequence);
        drawnSequence = sequence;
        lastDraw = now;
        events.pipeline.recordFrameDrawn(generation, sequence, now);
        recoveryController.onFrameDrawn(epoch, generation, outputGeneration, sequence, now);
    }

    public boolean keyboardFilterEnabled() { return keyboardFilterEnabled; }
    public void setKeyboardFilterEnabled(boolean enabled) {
        if (keyboardFilterEnabled && !enabled) session.releaseInput();
        keyboardFilterEnabled = enabled;
    }

    public boolean active() { return state == State.CONNECTING || state == State.CONNECTED
            || state == State.RECONNECT_WAIT || state == State.RECONNECTING; }
    public State state() { return state; }
    public String profileId() { return profileId; }
    public String desktop() { return desktop; }
    public ConnectionMode connectionMode() { return connectionMode; }
    public EndpointFamily endpointFamily() { return endpointFamily; }
    public long id() { return id; }
    public long connectedAt() { return connectedAt; }
    public BusinessException failure() { return failure; }
    public boolean attachedTo(Observer observer) { return output != null && output.observer == observer; }
    public boolean acceptsInput() {
        return state == State.CONNECTED && current != null && !current.manualReconnect && !current.inputCongested
                && appliedGeneration == current.generation && session.acceptsInput();
    }
    public void focus(boolean value) { session.focus(value); }
    public void expectDraws(boolean value) {
        expectDraws = value;
        if (!value) mainThreadHeartbeat.reset();
        Events events = current;
        if (events != null) events.pipeline.recordOutputVisible(value, clock.getAsLong());
    }
    public void setOutputState(FramePipelineProgress.OutputType type, long generation,
                               boolean visible, boolean switching) {
        FramePipelineProgress.OutputType nextType = type == null ? FramePipelineProgress.OutputType.PAD : type;
        long nextGen = Math.max(0L, generation);
        boolean outputChanged = nextType != outputType || nextGen != outputGeneration;
        boolean genChanged = nextGen != outputGeneration;
        outputType = nextType;
        outputGeneration = nextGen;
        expectDraws = visible;
        outputSwitching = switching;
        if (!visible) mainThreadHeartbeat.reset();
        long now = clock.getAsLong();
        Events events = current;
        if (events != null) {
            events.pipeline.recordOutputState(outputType, outputGeneration, visible, switching, now);
        }
        if (genChanged) recoveryController.onOutputGenerationChanged(outputGeneration, now);
        if (outputChanged) notifyTransport(false);
    }
    public FramePipelineProgress.Snapshot pipelineSnapshot() {
        Events events = current;
        return events == null ? null : events.pipeline.snapshot();
    }
    public FrameRecoveryStatus recoveryStatus() { return recoveryStatus; }
    public boolean isRecoveryInProgress() { return recoveryInProgress; }
    public boolean isSuppressingUntrustedDeltas() { return suppressUntrustedDeltas; }
    public boolean isAutoRecoveryExhausted() { return autoRecoveryExhausted; }

    public boolean recoverFrame() {
        if (state != State.CONNECTED || current == null || current.manualReconnect) return false;
        long now = clock.getAsLong();
        while (!renderRecoveries.isEmpty() && now - renderRecoveries.peekFirst() >= 30 * SECOND)
            renderRecoveries.removeFirst();
        boolean exhausted = renderRecoveries.size() >= 2;
        autoRecoveryExhausted = exhausted;
        suppressUntrustedDeltas = true;
        recoveryInProgress = !exhausted;
        resetOutput(FrameSyncState.DESYNCED);
        notifyTransport(false);
        if (exhausted) return false;
        renderRecoveries.addLast(now);
        boolean sent = session.redraw(RefreshReason.RENDER_RECOVERY);
        if (!sent) recoveryInProgress = false;
        return sent;
    }

    public void releaseInput() { session.releaseInput(); }
    public boolean key(int sym, boolean down) { return acceptsInput() && session.key(sym, down); }
    public void move(int x, int y) {
        if (acceptsInput()) {
            displayScope.recordInteractionCoordinate(x, y);
            session.move(x, y);
        }
    }
    public void sendRelativeMove(float dx, float dy) { if (acceptsInput()) session.moveRelative(dx, dy); }
    public void setButtons(int mask) {
        if (acceptsInput()) {
            recordCurrentCursorInteraction();
            session.buttons(mask);
        }
    }
    public void click(int button) {
        if (acceptsInput()) {
            recordCurrentCursorInteraction();
            session.click(button);
        }
    }
    public void scrollSteps(boolean up, int steps) {
        if (acceptsInput()) {
            recordCurrentCursorInteraction();
            session.scroll(up, steps);
        }
    }
    private void recordCurrentCursorInteraction() {
        Events activeEvents = current;
        if (activeEvents != null) {
            displayScope.recordInteractionCoordinate(activeEvents.cursorX, activeEvents.cursorY);
        }
    }
    public int getFramebufferWidth() { return session.frameWidth(); }
    public int getFramebufferHeight() { return session.frameHeight(); }
    public int getInteractionWidth() { return session.interactionWidth(); }
    public int getInteractionHeight() { return session.interactionHeight(); }
    public void setPointerViewport(int x, int y, int w, int h) {
        displayScope.setLocalCropActive(w > 0 && h > 0);
        session.viewport(x, y, w, h);
    }
    public boolean requestFullRefresh() { return state == State.CONNECTED && session.redraw(RefreshReason.USER_REFRESH); }
    public boolean refreshAndRebuild() {
        if (state != State.CONNECTED || current == null || current.manualReconnect) return false;
        preemptAutoTraffic(PreemptionCause.MANUAL_REFRESH, "MANUAL_REFRESH");
        if (trafficController != null) trafficController.beginSyncAwareControlTransient(clock.getAsLong());
        autoRecoveryExhausted = false;
        suppressUntrustedDeltas = false;
        long now = clock.getAsLong();
        return recoveryController.startManualRefresh(now, current.pipeline.snapshot(now));
    }
    public boolean requestDesktopResize(int w, int h) { return session.resize(w, h); }
    public boolean supportsRemoteResize() { return session.canResize(); }
    public boolean supportsDisplaySwitch() { return session.canSwitch(); }
    public boolean selectAppleDisplay(Long id) {
        preemptAutoTraffic(PreemptionCause.USER_DISPLAY_SWITCH, "USER_DISPLAY_SWITCH");
        if (trafficController != null) trafficController.beginSyncAwareControlTransient(clock.getAsLong());
        return selectAppleDisplay(id, false);
    }
    boolean selectAppleDisplay(Long id, boolean automatic) {
        if (!session.selectDisplay(id)) return false;
        displayScope.onSwitchRequested(id, automatic, clock.getAsLong());
        diagnostic(LogLevel.INFO, "DISPLAY_SCOPE",
                "action=" + (id == null ? "ALL_DISPLAYS" : (automatic ? "AUTO_SINGLE_DISPLAY" : "USER_SINGLE_DISPLAY"))
                        + " displayId=" + (id == null ? "all" : id));
        resetOutput(FrameSyncState.WAITING_SEED);
        notifyTransport(false);
        return true;
    }
    /** User-triggered one-tap restore to ALL_DISPLAYS after weak-net auto-narrowing (FR-07). */
    public boolean restoreAllDisplays() {
        if (state != State.CONNECTED || current == null) return false;
        diagnostic(LogLevel.INFO, "DISPLAY_SCOPE", "action=USER_RESTORE_ALL");
        return selectAppleDisplay(null, false);
    }
    public io.github.externalvnc.common.DisplayScopeStatus displayScopeStatus() {
        return displayScope.status();
    }
    public List<RemoteDisplay> getRemoteDisplays() { return session.displays(); }
    private void setTargetFps(int fps) {
        targetFps = FrameRate.normalize(fps);
        session.setTargetFps(targetFps);
    }

    /**
     * FIX-03: Exact coverage check supporting both single-rect and multi-rect full-screen updates
     * (e.g. macOS striped or dual-display tiles) so valid multi-rect full frames promote to a complete
     * UI baseline even while untrusted partial deltas are suppressed.
     */
    static boolean isFullScreenRegions(List<FrameRegion> regions, int w, int h) {
        if (regions == null) return true;
        if (w <= 0 || h <= 0 || regions.isEmpty()) return false;
        if (regions.size() == 1) {
            FrameRegion r = regions.get(0);
            return r.x == 0 && r.y == 0 && r.width == w && r.height == h;
        }
        long areaSum = 0L;
        int n = regions.size();
        int[] ys = new int[n * 2 + 2];
        int yCount = 0;
        ys[yCount++] = 0;
        ys[yCount++] = h;
        for (int i = 0; i < n; i++) {
            FrameRegion r = regions.get(i);
            if (r.width <= 0 || r.height <= 0) continue;
            int x0 = Math.max(0, r.x), x1 = Math.min(w, r.x + r.width);
            int y0 = Math.max(0, r.y), y1 = Math.min(h, r.y + r.height);
            if (x1 <= x0 || y1 <= y0) continue;
            areaSum += (long) (x1 - x0) * (y1 - y0);
            ys[yCount++] = y0;
            ys[yCount++] = y1;
        }
        if (areaSum < (long) w * h) return false;
        java.util.Arrays.sort(ys, 0, yCount);
        int[] xs = new int[n * 2];
        for (int yi = 0; yi + 1 < yCount; yi++) {
            int bandTop = ys[yi], bandBot = ys[yi + 1];
            if (bandBot <= bandTop) continue;
            int intervals = 0;
            for (int i = 0; i < n; i++) {
                FrameRegion r = regions.get(i);
                if (r.width <= 0 || r.height <= 0) continue;
                int y0 = Math.max(0, r.y), y1 = Math.min(h, r.y + r.height);
                if (y0 <= bandTop && y1 >= bandBot) {
                    int x0 = Math.max(0, r.x), x1 = Math.min(w, r.x + r.width);
                    if (x1 > x0) {
                        xs[intervals * 2] = x0;
                        xs[intervals * 2 + 1] = x1;
                        intervals++;
                    }
                }
            }
            if (intervals == 0) return false;
            int covered = 0;
            while (covered < w) {
                int best = covered;
                for (int k = 0; k < intervals; k++) {
                    if (xs[k * 2] <= covered && xs[k * 2 + 1] > best) {
                        best = xs[k * 2 + 1];
                    }
                }
                if (best == covered) return false;
                covered = best;
            }
        }
        return true;
    }

    private final class Subscription {
        final Observer observer;
        final ArrayDeque<Frame> frames = new ArrayDeque<>(4);
        boolean scheduled;
        long lastLog, generation = -1, lastEnqueuedSequence;
        int storedPixels;

        Subscription(Observer observer) { this.observer = observer; }

        synchronized void enqueue(Events origin, io.github.externalvnc.common.FrameMetadata meta,
                                  int w, int h, List<FrameRegion> regions,
                                  int[] framebuffer, boolean pixelsOwned) {
            if (meta == null || meta.framebufferTainted()) return;
            long gen = meta.frameGeneration();
            long sequence = meta.frameSequence();
            if (output != this || current != origin || gen != origin.generation) return;
            if (generation == gen && sequence <= lastEnqueuedSequence) return;
            boolean fullRegions = isFullScreenRegions(regions, w, h);
            boolean uiNeedsBaseline = suppressUntrustedDeltas || autoRecoveryExhausted
                    || sync != FrameSyncState.SYNCED || appliedGeneration != gen;
            boolean canPromoteTrustedBaseline = uiNeedsBaseline
                    && meta.framebufferCompleteTrusted()
                    && framebuffer != null
                    && w > 0 && h > 0
                    && framebuffer.length == (long) w * h;
            if (suppressUntrustedDeltas && !fullRegions && !canPromoteTrustedBaseline) return;
            int dirty = regions == null ? (framebuffer == null ? 0 : framebuffer.length)
                    : regions.stream().mapToInt(region -> region.argb.length).sum();
            int fbLen = framebuffer == null ? dirty : framebuffer.length;
            boolean overloaded = frames.size() >= 4 || storedPixels + dirty > fbLen;
            long now = clock.getAsLong();
            if (fullRegions || canPromoteTrustedBaseline || generation != gen || overloaded) {
                if (generation == gen && overloaded && !frames.isEmpty()) origin.metrics.collapsed();
                frames.clear();
                FrameRegion only = fullRegions && regions != null && regions.size() == 1 ? regions.get(0) : null;
                int[] seed = only != null && only.x == 0 && only.y == 0 && only.width == w && only.height == h
                        ? only.argb : (pixelsOwned ? framebuffer : framebuffer.clone());
                frames.add(new Frame(origin.epoch, gen, sequence, w, h, seed, null,
                        now, seed.length,
                        meta.decodedAtNs(), meta.publishedAtNs(), true,
                        meta.pixelUpdateObserved(), meta.encodingObservationGeneration()));
                storedPixels = seed.length;
            } else {
                frames.add(new Frame(origin.epoch, gen, sequence, w, h, null, regions,
                        now, dirty,
                        meta.decodedAtNs(), meta.publishedAtNs(), false,
                        meta.pixelUpdateObserved(), meta.encodingObservationGeneration()));
                storedPixels += dirty;
            }
            generation = gen;
            lastEnqueuedSequence = sequence;
            Frame first = frames.peekFirst();
            origin.pipeline.recordFrameEnqueued(gen, sequence, frames.size(),
                    first == null ? 0L : first.queuedAt, now);
            recordDepth(origin);
            if (!scheduled) {
                scheduled = true;
                ui.execute(() -> drain(origin));
            }
        }

        private void recordDepth(Events origin) {
            Frame first = frames.peekFirst();
            long oldest = first == null ? 0 : first.queuedAt;
            origin.metrics.renderQueue(frames.size(), oldest);
            origin.pipeline.recordRenderQueueState(frames.size(), oldest);
        }

        private void drain(Events origin) {
            for (int i = 0; i < 2; i++) {
                Frame frame;
                synchronized (this) {
                    if (output != this || current != origin) return;
                    frame = frames.poll();
                    if (frame == null) {
                        scheduled = false;
                        return;
                    }
                    storedPixels -= frame.storedPixels;
                    recordDepth(origin);
                }
                if (acceptsFrame(frame)) observer.onFrame(frame);
            }
            ui.execute(() -> drain(origin));
        }
    }

    private final class Events implements DesktopEvents {
        final long epoch, logicalId = id;
        final SessionMetrics metrics = new SessionMetrics(clock);
        final FramePipelineProgress pipeline;
        volatile long generation;
        volatile TransportProgress progress;
        int cursorX, cursorY;
        boolean cursorPending, manualReconnect;
        volatile boolean inputCongested, validatedFrame, appleServer;
        long fallbackSequence;
        BusinessException error;

        Events(long epoch) {
            this.epoch = epoch;
            this.pipeline = new FramePipelineProgress(epoch, clock);
        }

        @Override public SessionMetrics metrics() { return metrics; }
        @Override public FramePipelineProgress pipelineProgress() { return pipeline; }

        @Override public void onTcpConnected(EndpointFamily family) {
            ui.execute(() -> {
                if (current == this) endpointFamily = family;
            });
        }

        @Override public void onNegotiated(AuthMode mode, boolean fast, boolean push) {
            appleServer = push;
            pipeline.setServerPush(push);
            ui.execute(() -> {
                if (current != this) return;
                effectiveAuth = mode;
                credentials = new ConnectionCredentials(mode, mode == AuthMode.VNC_PASSWORD ? "" : credentials.username,
                        credentials.password);
                fastColor = fast;
                serverPush = push;
            });
        }

        @Override public void onEncodingCapabilities(EncodingCapabilities capabilities) {
            ui.execute(() -> {
                if (current != this || capabilities == null) return;
                encodingCapabilities = capabilities.withSessionFallback(
                        encodingFallback.configuredMode(),
                        encodingFallback.fallbackCount(),
                        encodingFallback.lastReason(),
                        encodingFallback.failedEncodings());
                notifyTransport(false);
            });
        }

        @Override public void onConnected(String name, int width, int height) {
            ui.execute(() -> {
                if (current != this) return;
                session.connected();
                authenticated = true;
                failure = null;
                if (connectedAt == 0) connectedAt = System.currentTimeMillis();
                desktop = name;
                publish(State.CONNECTED);
            });
        }

        @Override public boolean usesFrameRegions() { return current == this && output != null; }

        @Override public void onFrameGeneration(long next) {
            generation = next;
            long now = clock.getAsLong();
            pipeline.recordGenerationChanged(next, now);
            snapshotCoordinator.cancel();
            recoveryController.onGenerationChanged(epoch, next, now);
            ui.execute(() -> {
                if (current != this || generation != next) return;
                if (activeTrafficToken != null
                        && activeTrafficToken.operationType()
                        == io.github.externalvnc.common.OperationIdentity.OperationType.ENCODING_SWITCH) {
                    preemptAutoTraffic(PreemptionCause.FRAME_GENERATION_CHANGED,
                            "FRAME_GENERATION_CHANGED");
                }
                if (appliedGeneration == next) return;
                waitingForFrame(FrameSyncState.WAITING_SEED, false);
                notifyTransport(false);
            });
        }

        @Override public void onFrame(int w, int h, int[] pixels) { onFrameRegions(w, h, null, pixels); }

        @Override public void onFrameRegions(int w, int h, List<FrameRegion> regions, int[] pixels) {
            onValidatedFrame(generation, ++fallbackSequence, w, h, regions, pixels);
        }

        @Override public void onValidatedFrame(long gen, long sequence, int w, int h,
                                               List<FrameRegion> regions, int[] pixels) {
            onValidatedFrame(gen, sequence, w, h, regions, pixels, false);
        }

        @Override public void onValidatedFrame(long gen, long sequence, int w, int h,
                                               List<FrameRegion> regions, int[] pixels, boolean pixelsOwned) {
            long now = clock.getAsLong();
            long pixelChangeNs = pipeline.snapshot(now).lastActualPixelChangeNs();
            long decodedAt = pixelChangeNs > 0L ? pixelChangeNs : now;
            boolean fullRegions = isFullScreenRegions(regions, w, h);
            io.github.externalvnc.common.FrameMetadata meta = new io.github.externalvnc.common.FrameMetadata(
                    epoch, gen, sequence, decodedAt, now, fullRegions, false, true, 0L);
            onValidatedFrame(meta, w, h, regions, pixels, pixelsOwned);
        }

        @Override public void onValidatedFrame(io.github.externalvnc.common.FrameMetadata meta,
                                               int w, int h, List<FrameRegion> regions,
                                               int[] pixels, boolean pixelsOwned) {
            if (meta == null || meta.framebufferTainted()) return;
            validatedFrame = true;
            pipeline.recordValidatedFramePublished(meta.frameGeneration(), meta.frameSequence(),
                    meta.framebufferCompleteTrusted(), clock.getAsLong());
            Subscription target = output;
            if (current == this && target != null) {
                target.enqueue(this, meta, w, h, regions, pixels, pixelsOwned);
            }
        }

        @Override public void onTransportProgress(TransportProgress snapshot) { progress = snapshot; }

        boolean readingWithProgress() {
            TransportProgress observed = progress;
            return observed != null && observed.messageAgeMs() >= 0
                    && observed.readAgeMs() >= 0 && observed.readAgeMs() < 15_000;
        }

        @Override public void onInputBacklog() {
            inputCongested = true;
            ui.execute(() -> {
                if (current == this) notifyTransport(false);
            });
        }

        @Override public void onHealthChanged(ConnectionHealth next) {
            ui.execute(() -> {
                if (current != this) return;
                health = next;
                diagnostic(next == ConnectionHealth.STALLED ? LogLevel.WARN : LogLevel.INFO,
                        "HEALTH", "State=" + next);
                notifyTransport(false);
            });
        }

        @Override public void onFrameRefreshState(FrameRefreshState next) {
            ui.execute(() -> {
                if (current != this || state != State.CONNECTED) return;
                frameRefreshState = next;
                if (output != null) output.observer.onFrameRefreshState(next);
                notifyTransport(false);
            });
        }

        @Override public void onRecoveryRefreshSent(RefreshReason reason, long flushedAtNs, boolean appleResubscribed) {
            onRecoveryRefreshSent(generation, reason, flushedAtNs, appleResubscribed);
        }

        @Override public void onRecoveryRefreshSent(long frameGeneration, RefreshReason reason,
                                                    long flushedAtNs, boolean appleResubscribed) {
            if (current != this) return;
            recoveryController.onRefreshFlushed(epoch, frameGeneration, reason, flushedAtNs, appleResubscribed);
        }

        @Override public void onRecoveryRefreshTimedOut(RefreshReason reason, long flushedAtNs) {
            onRecoveryRefreshTimedOut(generation, reason, flushedAtNs);
        }

        @Override public void onRecoveryRefreshTimedOut(long frameGeneration, RefreshReason reason, long flushedAtNs) {
            if (current != this) return;
            long now = clock.getAsLong();
            boolean reconnectAvail = !budget.running() || budget.canAttempt(now);
            recoveryController.onRefreshTimedOut(epoch, frameGeneration, reason, flushedAtNs,
                    pipeline.snapshot(now), autoReconnect, reconnectAvail);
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
                if (current != this) return;
                displayScope.onRemoteDisplaysChanged(displays, canSwitch);
                if (output != null) output.observer.onDisplaysChanged();
                notifyTransport(false);
            });
        }

        @Override public void onEncodingSwitchEvent(io.github.externalvnc.common.EncodingSwitchEvent event) {
            if (event == null) return;
            ui.execute(() -> {
                if (current != this || trafficController == null) return;
                long now = clock.getAsLong();
                if (activeTrafficToken == null
                        || activeTrafficToken.trafficActionToken() != event.switchToken()
                        || !trafficCoordinator.matchesCurrent(activeTrafficToken,
                                logicalId, epoch, generation, outputGeneration)) {
                    return; // Stale callback fenced by 6-tuple task identity token.
                }
                switch (event.phase()) {
                    case EFFECTIVE -> {
                        if (event.effective()) {
                            trafficController.recordActionOutcome(event.switchToken(),
                                    TrafficAction.Result.EFFECTIVE, event.reason().name(), now);
                            activeTrafficToken = null;
                            trafficCoordinator.clearActive();
                        }
                    }
                    case FAILED -> {
                        TrafficAction.Result outcome = event.serverIgnored()
                                ? TrafficAction.Result.UNSUPPORTED
                                : event.reason() == io.github.externalvnc.common.EncodingSwitchEvent.Reason.SEND_REJECTED
                                || event.reason() == io.github.externalvnc.common.EncodingSwitchEvent.Reason.BOUNDARY_TIMEOUT
                                || event.reason() == io.github.externalvnc.common.EncodingSwitchEvent.Reason.QUEUE_TIMEOUT
                                || event.reason() == io.github.externalvnc.common.EncodingSwitchEvent.Reason.SEND_TIMEOUT
                                || event.reason() == io.github.externalvnc.common.EncodingSwitchEvent.Reason.SEND_FAILED
                                ? TrafficAction.Result.FAILED
                                : TrafficAction.Result.ROLLED_BACK;
                        trafficController.recordActionOutcome(event.switchToken(), outcome,
                                event.reason().name(), now);
                        activeTrafficToken = null;
                        trafficCoordinator.clearActive();
                    }
                    case CANCELLED -> {
                        trafficController.recordActionOutcome(event.switchToken(),
                                TrafficAction.Result.CANCELLED, event.reason().name(), now);
                        activeTrafficToken = null;
                        trafficCoordinator.clearActive();
                    }
                    case REQUESTED, WAITING_SAFE_BOUNDARY, QUEUED, SENDING,
                            WAITING_TARGET_PIXELS, WAITING_FRAME_APPLY,
                            ROLLING_BACK, ROLLBACK_VERIFYING -> {
                        // In-flight transitions keep verifying state active until terminal outcome.
                    }
                }
                trafficControlStatus = trafficController.status(false);
                notifyTransport(false);
            });
        }

        @Override public void onApplePushStatusChanged(TrafficControlMode.ApplePushStatus status) {
            ui.execute(() -> {
                if (current != this || status == null) return;
                applePushStatus = status;
                notifyTransport(false);
            });
        }

        @Override public void onFramebufferGeometryChanged(int w, int h, Long activeDisplayId) {
            ui.execute(() -> {
                if (current != this) return;
                boolean confirmed = displayScope.onServerGeometry(w, h, activeDisplayId);
                if (confirmed) {
                    DisplayScopeStatus ds = displayScope.status();
                    if (trafficController != null && activeTrafficToken != null
                            && activeTrafficToken.operationType()
                            == io.github.externalvnc.common.OperationIdentity.OperationType.DISPLAY_SCOPE_SWITCH
                            && trafficCoordinator.matchesCurrent(activeTrafficToken,
                                    logicalId, epoch, generation, outputGeneration)) {
                        trafficController.recordActionOutcome(activeTrafficToken.trafficActionToken(),
                                TrafficAction.Result.EFFECTIVE,
                                String.format(java.util.Locale.ROOT, "areaReducedPct=%.1f", ds.areaReductionPercent()),
                                clock.getAsLong());
                        activeTrafficToken = null;
                        trafficCoordinator.clearActive();
                    }
                    diagnostic(LogLevel.INFO, "DISPLAY_SCOPE", String.format(java.util.Locale.ROOT,
                            "action=CONFIRMED mode=%s displayId=%s area=%d baseline=%d reductionPct=%.1f",
                            ds.mode(), ds.activeDisplayId(), ds.serverAreaPixels(),
                            ds.baselineAllDisplaysAreaPixels(), ds.areaReductionPercent()));
                    notifyTransport(false);
                }
            });
        }

        @Override public void onError(BusinessException problem) { error = problem; }
        @Override public void onDisconnected() { } // The reader wrapper publishes termination after runBlocking returns.
        @Override public void onDiagnostic(LogLevel level, String message) { onDiagnostic(level, "RFB", message); }
        @Override public void onDiagnostic(LogLevel level, String category, String message) {
            log.accept(level, category, "session=" + logicalId + " epoch=" + epoch + " " + message);
        }
    }
}
