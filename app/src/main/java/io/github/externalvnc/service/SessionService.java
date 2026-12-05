package io.github.externalvnc.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.EnumSet;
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
import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EncodingSwitchEvent;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.FrameCapture;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.QualityAdjustmentReason;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlMode;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
import io.github.externalvnc.domain.AdaptiveFrameRate;
import io.github.externalvnc.domain.AdaptiveQualityController.Stage;
import io.github.externalvnc.domain.DisplayScopeController;
import io.github.externalvnc.domain.EncodingFallbackState;
import io.github.externalvnc.domain.FrameHealthMonitor;
import io.github.externalvnc.domain.FrameRecoveryBudget;
import io.github.externalvnc.domain.FrameRecoveryPolicy;
import io.github.externalvnc.domain.ReconnectBudget;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.TrafficEstimator;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.service.SessionTrafficOrchestrator.PreemptionCause;

/** Owns one logical session. Public commands and observer callbacks are serialized on the UI dispatcher. */
public final class SessionService {
    public static final int MAX_RETRIES = ReconnectBudget.MAX_ATTEMPTS;
    public enum State { IDLE, CONNECTING, CONNECTED, RECONNECT_WAIT, RECONNECTING, DISCONNECTED, FAILED }

    public record Status(long id, String profileId, State state, long connectedAt,
                         BusinessException failure) { }

    public record TransportStatus(long epoch, FrameSyncState sync, ConnectionHealth health,
                                  boolean serverPush, boolean fastColor, int targetFps, boolean awaitingRefresh, boolean inputCongested,
                                  int retryAttempt, int retrySeconds, SessionMetrics.Sample sample,
                                  boolean degraded, QualityAdjustmentReason lastAdjustment, int previousFps,
                                  TransportProgress progress, EncodingCapabilities encoding,
                                  io.github.externalvnc.common.EncodingStatistics encodingStats,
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
        final OperationIdentity snapshotIdentity;
        private final long queuedAt;
        private final int storedPixels;

        Frame(long epoch, long generation, long sequence, int width, int height,
              int[] pixels, List<FrameRegion> regions, long queuedAt, int storedPixels,
              long decodedAtNs, long publishedAtNs, boolean completeBaseline,
              boolean pixelUpdateObserved, long encodingObservationGeneration) {
            this(epoch, generation, sequence, width, height, pixels, regions, queuedAt, storedPixels, decodedAtNs,
                    publishedAtNs, completeBaseline, pixelUpdateObserved, encodingObservationGeneration, null);
        }

        Frame(long epoch, long generation, long sequence, int width, int height,
              int[] pixels, List<FrameRegion> regions, long queuedAt, int storedPixels,
              long decodedAtNs, long publishedAtNs, boolean completeBaseline,
              boolean pixelUpdateObserved, long encodingObservationGeneration, OperationIdentity snapshotIdentity) {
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
            this.snapshotIdentity = snapshotIdentity;
        }

        long queuedAt() { return queuedAt; }
        int storedPixels() { return storedPixels; }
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
    private final FrameSyncCoordinator frameSync = new FrameSyncCoordinator();
    private final SessionTrafficOrchestrator trafficOrchestrator;
    private final FrameSnapshotCoordinator snapshotCoordinator;
    private final Executor presentationWorker;
    private final FrameRecoveryController recoveryController;
    private final MainThreadHeartbeat mainThreadHeartbeat;
    private final ArrayDeque<Long> renderRecoveries = new ArrayDeque<>(2);
    private volatile Events current;
    private volatile FrameDeliveryCoordinator output;
    private volatile boolean expectDraws;
    private volatile boolean outputVisibilityKnown;
    private volatile int outputRefreshLimit = 90;
    private volatile State state = State.IDLE;
    private boolean keyboardFilterEnabled, authenticated, fastColor, serverPush;
    private volatile boolean autoReconnect = true;
    private boolean fallbackRetryAvailable;
    private String profileId, desktop;
    private long id, epoch, connectedAt, retryAt, retryToken, tickToken, monitorToken;
    private volatile int targetFps;
    private int requestFps;
    private long evaluatedRateWindow;
    private AdaptiveFrameRate presentationRate, requestRate;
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
    private FrameRefreshState frameRefreshState = FrameRefreshState.CURRENT;
    private FramePipelineProgress.OutputType outputType = FramePipelineProgress.OutputType.PAD;
    private volatile long outputGeneration;
    private long nextOutputGeneration;
    private long viewerOutputGeneration;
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
        presentationWorker = snapshotWorker;
        budget = new ReconnectBudget(jitter);
        trafficOrchestrator = new SessionTrafficOrchestrator(new SessionTrafficOrchestrator.Host() {
            @Override public void applyTargetFps(int fps, Reason reason) {
                int old = requestFps;
                setRequestFps(fps);
                QualityMode mode = sessionSettings == null ? QualityMode.AUTO : sessionSettings.quality.mode();
                trafficOrchestrator.recordAdjustment(mode, old, requestFps, reason);
            }

            @Override public boolean selectAutoAppleDisplay(Long displayId) {
                return selectAppleDisplay(displayId, true);
            }

            @Override public void log(LogLevel level, String category, String message) {
                diagnostic(level, category, message);
            }

            @Override public void notifyTransport() {
                SessionService.this.notifyTransport(false);
            }
        }, session::allowsTrafficExperiment);
        trafficOrchestrator.useMeasuredRates();
        snapshotCoordinator = new FrameSnapshotCoordinator(snapshotWorker, backgroundDelays);
        mainThreadHeartbeat = new MainThreadHeartbeat(ui, log, clock);
        recoveryController = new FrameRecoveryController(healthMonitor, recoveryPolicy, recoveryBudget,
                clock, new FrameRecoveryController.Actions() {
            @Override public void triggerLocalRedraw(OperationIdentity identity, boolean rebind) {
                ui.execute(() -> {
                    FrameDeliveryCoordinator target = output;
                    if (target != null && liveRecovery(identity)) target.observer.onLocalRedrawRequested(rebind);
                });
            }

            @Override public boolean triggerLocalSnapshot(OperationIdentity identity,
                                                           FrameSnapshotCoordinator.Callback callback) {
                if (!liveRecovery(identity)) return false;
                return snapshotCoordinator.request(identity,
                        () -> liveRecovery(identity) && session.requestLocalFrameSnapshot(identity), callback);
            }

            @Override public boolean triggerRemoteRefresh(OperationIdentity identity, RefreshReason reason) {
                return liveRecovery(identity) && session.redraw(reason, identity);
            }

            @Override public void cancelRemoteRefresh(OperationIdentity identity) {
                Events ev = current;
                if (ev != null && identity.matchesSession(ev.logicalId, ev.epoch)) {
                    session.cancelPendingRefresh(identity);
                }
            }

            @Override public boolean triggerTransportReconnect(OperationIdentity identity, String reason) {
                if (!autoReconnect) return false;
                ui.execute(() -> {
                    Events activeEvents = current;
                    if (!liveRecovery(identity) || !autoReconnect || activeEvents.manualReconnect) return;
                    long now = clock.getAsLong();
                    budget.begin(now);
                    if (!budget.canAttempt(now)) {
                        recoveryController.cancel("RECONNECT_BUDGET_EXHAUSTED");
                        return;
                    }
                    diagnostic(LogLevel.WARN, "FRAME_RECOVERY", "Escalating to L4 transport reconnect reason=" + reason);
                    activeEvents.error = new BusinessException(Code.TRANSPORT_STALLED);
                    resetOutput(FrameSyncState.WAITING_SEED);
                    session.end(false);
                    notifyTransport(false);
                });
                return true;
            }

            @Override public void setDeltaSuppression(boolean suppress, boolean exhausted) {
                frameSync.setRecoverySuppression(suppress, exhausted,
                        recoveryController != null && recoveryController.status().recovering());
            }

            @Override public void onStatusChanged(FrameRecoveryStatus status) {
                recoveryStatus = status;
                frameSync.setRecoveryFlags(status.recovering(), status.exhausted());
                ui.execute(() -> {
                    if (recoveryStatus != status) return;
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
            requestFps = sessionSettings.quality.requestPolicy().initialFps();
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
        frameSync.resetForNewTransport();
        resetOutput(FrameSyncState.WAITING_SEED);
        Events events = new Events(++epoch);
        displayScope.reset();
        long now = clock.getAsLong();
        events.pipeline.recordOutputState(outputType, outputGeneration, expectDraws, outputSwitching, now);
        current = events;
        recoveryController.onTransportStarted(id, epoch, now);
        if (retrying) {
            targetFps = sessionSettings.quality.reconnectFps(targetFps);
            requestFps = sessionSettings.quality.requestPolicy().reconnectFps(requestFps);
        }
        resetQuality(false);
        if (sessionSettings != null
                && sessionSettings.encodingMode != encodingFallback.configuredMode()) {
            encodingFallback.reset(sessionSettings.encodingMode);
        }
        EncodingMode effectiveEncoding = encodingFallback.effectiveMode();
        try {
            Runnable run = session.start(profileSnapshot, credentials.username, credentials.password,
                    credentials.mode, requestFps, fastColor, effectiveEncoding, events);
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
        events.presentation.close();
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
        if (!authenticated || (!encodingFallbackTriggered && error != null && !RETRYABLE.contains(error.code()))) {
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
                        && (RETRYABLE.contains(failure.code()) || fallbackRetryAvailable)));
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

    private static final EnumSet<Code> RETRYABLE = EnumSet.of(
            Code.CONNECTION_FAILED, Code.TRANSPORT_STALLED, Code.INPUT_BACKLOG, Code.RECONNECT_EXHAUSTED,
            Code.ENCODING_SWITCH_UNCERTAIN, Code.APPLE_PUSH_SEND_UNCERTAIN,
            Code.TAILNET_VPN_UNAVAILABLE, Code.TAILNET_DNS_FAILED, Code.TAILNET_ROUTE_UNAVAILABLE,
            Code.TAILNET_TCP_FAILED);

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
        frameSync.resetSynchronizedAt();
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
                frameSync.sync() == FrameSyncState.SYNCED,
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
        if (budget.running() && frameSync.sync() == FrameSyncState.SYNCED
                && now - frameSync.synchronizedAt() >= 60 * SECOND) {
            budget.reset();
        }
        if (state == State.CONNECTED && current != null) updateQuality(now);
        notifyTransport(true);
    }

    public Status status() { return new Status(id, profileId, state, connectedAt, failure); }
    public FrameSyncState frameSync() { return frameSync.sync(); }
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
        return new TransportStatus(epoch, frameSync.sync(), health, serverPush, fastColor, targetFps,
                frameRefreshState == FrameRefreshState.REFRESHING || (activeEvents != null && activeEvents.manualReconnect),
                activeEvents != null && activeEvents.inputCongested,
                budget.attempts(), seconds, sample,
                trafficOrchestrator.qualityStage() == Stage.DEGRADED,
                QualityAdjustmentReason.valueOf(trafficOrchestrator.lastAdjustment().name()),
                trafficOrchestrator.previousFps(),
                activeEvents == null ? null : activeEvents.progress,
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
                outputSwitching, frameSync.sync(), recoveryStatus);
        return trafficOrchestrator.status(paused);
    }

    private void notifyTransport(boolean periodic) {
        FrameDeliveryCoordinator target = output;
        if (target == null) return;
        TransportStatus info = transportStatus();
        target.observer.onTransportStatus(info);
        if (periodic && info.sample() != null) {
            SessionMetrics.Sample sample = info.sample();
            target.observer.onPerformance(sample.receiveFps(), sample.firstByteP90Ms(), sample.decodeP90Ms());
            QualityMode mode = sessionSettings == null ? QualityMode.AUTO : sessionSettings.quality.mode();
            long nextLog = SessionTelemetry.maybeEmitPeriodicLogs(
                    clock.getAsLong(), target.lastLogNs(), info, mode, health, frameSync.sync(),
                    targetFps, currentRuntimeEncodingMode(), encodingFallback.fallbackCount(),
                    budget.attempts(), this::diagnostic);
            target.setLastLogNs(nextLog);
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
        boolean presentationChanged = differentRateSettings(previous, next);
        boolean requestChanged = differentRateSettings(previous.requestPolicy(), next.requestPolicy());
        if (presentationChanged || requestChanged) {
            preemptAutoTraffic(PreemptionCause.USER_QUALITY_CHANGED, "USER_QUALITY_CHANGED");
            int old = presentationChanged ? targetFps : requestFps;
            if (presentationChanged) setTargetFps(next.initialFps());
            if (requestChanged) setRequestFps(next.requestPolicy().initialFps());
            resetQuality(true);
            trafficOrchestrator.recordAdjustment(next.mode(), old,
                    presentationChanged ? targetFps : requestFps, Reason.USER_CHANGED);
        }
        if (!autoReconnect && (state == State.RECONNECT_WAIT || state == State.RECONNECTING)) {
            BusinessException reason = failure == null ? new BusinessException(Code.CONNECTION_FAILED) : failure;
            fallbackRetryAvailable = encodingFallback.fallbackCount() > 0 && reason.encodingFailure() != null;
            fail(reason);
        } else notifyTransport(false);
    }

    private static boolean differentRateSettings(QualitySettings previous, QualitySettings next) {
        return previous.mode() != next.mode() || previous.fixedFps() != next.fixedFps()
                || previous.maximumFps() != next.maximumFps();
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
        trafficOrchestrator.updatePreferences(previous, normalized, state == State.CONNECTED,
                serverPush, clock.getAsLong(), session);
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

    private void resetQuality(boolean skipNextWindow) {
        long windows = current == null ? 0L : current.metrics.completedWindows();
        QualitySettings quality = sessionSettings.quality;
        presentationRate = new AdaptiveFrameRate(quality, Reason.LOCAL_RENDER_PRESSURE);
        requestRate = new AdaptiveFrameRate(quality.requestPolicy(), Reason.RECEIVE_DECODE_PRESSURE);
        evaluatedRateWindow = skipNextWindow ? windows + 1 : windows;
        trafficOrchestrator.reset(quality.requestPolicy(), requestFps, sessionSettings.trafficControl,
                serverPush, session.frameWidth(), session.frameHeight(), windows, skipNextWindow);
    }

    public void defaultNetworkChanged() {
        // Default Android network changes also occur while a VPN socket remains healthy.
        if (state == State.CONNECTED) resetQuality(true);
    }

    private void preemptAutoTraffic(PreemptionCause cause, String detail) {
        trafficOrchestrator.preempt(cause, detail, clock.getAsLong(), state == State.CONNECTED, serverPush, session);
    }

    private void updateQuality(long now) {
        Events activeEvents = current;
        if (activeEvents == null) return;
        trafficOrchestrator.evaluateWindow(now, id, activeEvents.epoch, activeEvents.generation,
                outputGeneration, state == State.CONNECTED, activeEvents.manualReconnect, outputSwitching,
                frameSync.sync(), recoveryStatus, activeEvents.metrics, activeEvents.pipeline,
                activeEvents.progress, trafficEstimator, displayScope, encodingCapabilities,
                currentRuntimeEncodingMode(), requestFps,
                sessionSettings == null ? TrafficControlPreferences.defaults() : sessionSettings.trafficControl,
                session);
        evaluatePresentationAndRequests(activeEvents, now);
    }

    private void evaluatePresentationAndRequests(Events events, long now) {
        long window = events.metrics.completedWindows();
        if (window <= evaluatedRateWindow) return;
        evaluatedRateWindow = window;
        if (!trafficOrchestrator.canAdjustRates(now) || !expectDraws) return;
        SessionMetrics.Sample sample = events.metrics.snapshot(true);
        SessionMetrics.Performance performance = events.metrics.performance(true);
        long workPerUpdate = sample.received() == 0 ? 0 : performance.decodedPixels() / sample.received();
        var progress = events.pipeline.snapshot(now);
        boolean readyLagging = progress.presentationDueNs() > 0
                && now - progress.presentationDueNs() > TimeUnit.MILLISECONDS.toNanos(100);
        long drawing = Math.max(sample.applyP95Ms(), performance.drawP95Ms());
        boolean uiPressure = drawing >= 25 || performance.uiQueueP95Ms() >= 34 || readyLagging;
        var local = new AdaptiveFrameRate.Window(sample.receiveFps(), sample.applyFps(), workPerUpdate,
                drawing, performance.uiQueueP95Ms(), sample.inputWaitP95Ms(), uiPressure);
        boolean adjusted = applyMeasuredRate(true, presentationRate.evaluate(targetFps, 0, local, now));
        if (serverPush || adjusted) return;
        boolean receivePressure = performance.decodeP95Ms() >= 75 || performance.payloadP95Ms() >= 100;
        var network = new AdaptiveFrameRate.Window(sample.receiveFps(), sample.receiveFps(), workPerUpdate,
                performance.decodeP95Ms(), performance.payloadP95Ms(), sample.inputWaitP95Ms(), receivePressure);
        applyMeasuredRate(false, requestRate.evaluate(requestFps, trafficOrchestrator.requestBudgetCap(), network, now));
    }

    private boolean applyMeasuredRate(boolean local, AdaptiveFrameRate.Adjustment change) {
        if (change.effect() != AdaptiveFrameRate.Effect.NONE) {
            diagnostic(LogLevel.INFO, "QUALITY", "axis=" + (local ? "presentation" : "request")
                    + " effect=" + change.effect().name());
        }
        int old = local ? targetFps : requestFps;
        if (old == change.fps()) return false;
        if (local) setTargetFps(change.fps());
        else setRequestFps(change.fps());
        trafficOrchestrator.recordAdjustment(sessionSettings.quality.mode(), old, change.fps(), change.reason());
        return true;
    }

    private boolean liveRecovery(OperationIdentity identity) {
        Events ev = current;
        return state == State.CONNECTED && ev != null && identity.matchesSession(ev.logicalId, ev.epoch)
                && identity.frame().frameGeneration() == ev.generation && identity.matchesOutput(outputGeneration)
                && recoveryController.isCurrentOperation(identity);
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
        newOutputBinding(clock.getAsLong());
        frameSync.resetForAttach();
        output = new FrameDeliveryCoordinator(observer, ui, clock, frameSync);
        waitingForFrame(FrameSyncState.WAITING_SEED);
        observer.onState(state);
        if (state == State.CONNECTED && attachedTo(observer) && current != null) {
            observer.onFrameRefreshState(frameRefreshState);
            current.deliverCursor();
            if (session.supportsFrameCapture()) current.presentation.request(true);
            else session.redraw(RefreshReason.SUBSCRIPTION_REBIND);
        }
        notifyTransport(false);
    }

    public void detach(Observer observer) {
        if (attachedTo(observer)) {
            expectDraws = false;
            newOutputBinding(clock.getAsLong());
            mainThreadHeartbeat.reset();
            session.focus(false);
            waitingForFrame(FrameSyncState.WAITING_SEED);
            output = null;
            if (current != null) {
                current.presentation.suspend();
                current.metrics.renderQueue(0, 0);
                current.pipeline.recordRenderQueueState(0, 0);
            }
        }
    }

    private void waitingForFrame(FrameSyncState next) {
        waitingForFrame(next, true);
    }

    private void waitingForFrame(FrameSyncState next, boolean resetPipelineOutput) {
        session.synchronizedFrame(false);
        long now = clock.getAsLong();
        frameSync.resetWaiting(next, now);
        if (resetPipelineOutput && current != null) current.pipeline.resetOutputSequences(now);
    }

    private void resetOutput(FrameSyncState next) {
        if (output != null) output = new FrameDeliveryCoordinator(output.observer, ui, clock, frameSync);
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
        return events != null && frame.epoch == events.epoch && frame.generation == events.generation
                && (frame.snapshotIdentity == null || liveRecovery(frame.snapshotIdentity));
    }

    public void frameApplied(Frame frame, long durationNs) {
        if (!acceptsFrame(frame) || state != State.CONNECTED || current.manualReconnect
                || frame.sequence <= frameSync.appliedSequence()) return;
        long now = clock.getAsLong();
        current.metrics.applied(durationNs);
        current.pipeline.recordFrameApplied(frame.generation, frame.sequence, now);
        boolean isCompleteBaseline = frame.completeBaseline || frame.pixels != null;
        if (isCompleteBaseline) {
            snapshotCoordinator.markDelivered(frame.epoch, frame.generation, frame.snapshotIdentity);
            session.resolutionFrameApplied(frame.generation, frame.width, frame.height);
        }
        if (frameSync.onFrameApplied(frame.generation, frame.sequence, isCompleteBaseline, now)) {
            session.synchronizedFrame(true);
            trafficOrchestrator.onTransientFrameSynced(now);
            diagnostic(LogLevel.INFO, "FRAME_SYNC", "Synchronized generation=" + frame.generation
                    + " sequence=" + frame.sequence + " size=" + frame.width + "x" + frame.height);
            notifyTransport(false);
        }
        long framePixelChangeNs = frame.pixelUpdateObserved ? frame.decodedAtNs : 0L;
        recoveryController.onFrameApplied(frame.epoch, frame.generation, frame.sequence,
                isCompleteBaseline, framePixelChangeNs, now);
        session.notifyFrameAppliedForEncodingSwitch(frame.encodingObservationGeneration, frame.generation, frame.sequence);
    }

    public void frameDrawn(long epoch, long generation, long sequence) {
        frameDrawn(epoch, generation, sequence, -1, 0);
    }

    public void frameDrawn(long epoch, long generation, long sequence, long drawNs, long decodedAtNs) {
        Events events = current;
        if (events == null || state != State.CONNECTED || events.epoch != epoch
                || events.generation != generation) return;
        long now = clock.getAsLong();
        if (!frameSync.onFrameDrawn(sequence, now)) return;
        events.metrics.drawn(generation, sequence);
        events.metrics.recordStage(SessionMetrics.Stage.DRAW, drawNs);
        if (decodedAtNs > 0) events.metrics.recordStage(SessionMetrics.Stage.DECODE_TO_DRAW, now - decodedAtNs);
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
                && frameSync.appliedGeneration() == current.generation && session.acceptsInput();
    }
    public void focus(boolean value) { session.focus(value); }
    public void expectDraws(boolean value) {
        outputVisibilityKnown = true;
        expectDraws = value;
        if (!value) mainThreadHeartbeat.reset();
        Events events = current;
        if (events != null) {
            events.pipeline.recordOutputVisible(value, clock.getAsLong());
            setPresentationVisibility(events);
        }
    }
    public void setOutputState(FramePipelineProgress.OutputType type, long generation,
                               boolean visible, boolean switching) {
        FramePipelineProgress.OutputType nextType = type == null ? FramePipelineProgress.OutputType.PAD : type;
        long nextGen = Math.max(0L, generation);
        boolean outputChanged = nextType != outputType || nextGen != viewerOutputGeneration;
        outputType = nextType;
        viewerOutputGeneration = nextGen;
        boolean wasVisible = expectDraws;
        outputVisibilityKnown = true;
        expectDraws = visible;
        outputSwitching = switching;
        if (!visible) mainThreadHeartbeat.reset();
        long now = clock.getAsLong();
        Events events = current;
        if (outputChanged) newOutputBinding(now);
        else if (events != null) events.pipeline.recordOutputState(outputType, outputGeneration, visible, switching, now);
        if (events != null && wasVisible != visible) setPresentationVisibility(events);
        if (outputChanged) notifyTransport(false);
    }

    private void setPresentationVisibility(Events events) {
        if (expectDraws) events.presentation.request(true);
        else events.presentation.suspend();
    }

    public void setOutputRefreshRate(float refreshRate) {
        int limit = refreshRate >= 1f ? Math.min(90, (int) refreshRate) : 90;
        if (limit == outputRefreshLimit) return;
        outputRefreshLimit = limit;
        Events events = current;
        if (events != null) events.presentation.limit(presentationLimit());
    }

    public int presentationLimit() {
        return Math.min(outputRefreshLimit, FrameRate.normalize(targetFps));
    }

    public int requestFps() { return serverPush ? 0 : requestFps; }
    private void newOutputBinding(long now) {
        outputGeneration = ++nextOutputGeneration;
        Events events = current;
        if (events != null) {
            events.pipeline.recordOutputState(outputType, outputGeneration, expectDraws, outputSwitching, now);
            events.presentation.request(true);
        }
        snapshotCoordinator.cancel();
        recoveryController.onOutputGenerationChanged(outputGeneration, now);
    }

    public FramePipelineProgress.Snapshot pipelineSnapshot() {
        Events events = current;
        return events == null ? null : events.pipeline.snapshot();
    }
    public FrameRecoveryStatus recoveryStatus() { return recoveryStatus; }
    public boolean isRecoveryInProgress() { return frameSync.isRecoveryInProgress(); }
    public boolean isSuppressingUntrustedDeltas() { return frameSync.isSuppressingUntrustedDeltas(); }
    public boolean isAutoRecoveryExhausted() { return frameSync.isAutoRecoveryExhausted(); }

    public boolean recoverFrame() {
        if (state != State.CONNECTED || current == null || current.manualReconnect) return false;
        long now = clock.getAsLong();
        while (!renderRecoveries.isEmpty() && now - renderRecoveries.peekFirst() >= 30 * SECOND)
            renderRecoveries.removeFirst();
        boolean exhausted = renderRecoveries.size() >= 2;
        frameSync.enterManualRenderRecovery(exhausted);
        resetOutput(FrameSyncState.DESYNCED);
        notifyTransport(false);
        if (exhausted) return false;
        renderRecoveries.addLast(now);
        boolean sent = session.redraw(RefreshReason.RENDER_RECOVERY);
        if (!sent) frameSync.clearRecoveryInProgress();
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
            int x;
            int y;
            synchronized (activeEvents) {
                x = activeEvents.cursorX;
                y = activeEvents.cursorY;
            }
            displayScope.recordInteractionCoordinate(x, y);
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
        trafficOrchestrator.beginSyncAwareControlTransient(clock.getAsLong());
        frameSync.clearManualRefreshBlocks();
        long now = clock.getAsLong();
        return recoveryController.startManualRefresh(now, current.pipeline.snapshot(now));
    }
    public boolean requestDesktopResize(int w, int h) { return session.resize(w, h); }
    public boolean supportsRemoteResize() { return session.canResize(); }
    public io.github.externalvnc.common.RemoteResolution remoteResolution() { return session.resolution(); }
    public boolean restoreDesktopResolution() { return session.restoreResolution(); }
    public boolean supportsDisplaySwitch() { return session.canSwitch(); }
    public boolean selectAppleDisplay(Long id) {
        preemptAutoTraffic(PreemptionCause.USER_DISPLAY_SWITCH, "USER_DISPLAY_SWITCH");
        trafficOrchestrator.beginSyncAwareControlTransient(clock.getAsLong());
        return selectAppleDisplay(id, false);
    }
    boolean selectAppleDisplay(Long id, boolean automatic) {
        if ((automatic && !trafficOrchestrator.experimentAvailable(TrafficExperiment.AUTOMATIC_DISPLAY))
                || !session.selectDisplay(id)) return false;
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
    public DisplayScopeStatus displayScopeStatus() {
        return displayScope.status();
    }
    public List<RemoteDisplay> getRemoteDisplays() { return session.displays(); }
    private void setTargetFps(int fps) {
        targetFps = FrameRate.normalize(fps);
        Events events = current;
        if (events != null) events.presentation.limit(presentationLimit());
    }

    private void setRequestFps(int fps) {
        requestFps = FrameRate.normalize(fps);
        if (!serverPush) session.setTargetFps(requestFps);
    }

    private record PresentationBatch(FrameDeliveryCoordinator delivery, long outputGeneration,
                                     FrameCapture capture, Frame frame) { }

    static boolean isFullScreenRegions(List<FrameRegion> regions, int w, int h) {
        return FrameDeliveryCoordinator.isFullScreenRegions(regions, w, h);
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
        long fallbackSequence, lastCapabilityRevision;
        BusinessException error;

        private final PresentationScheduler<PresentationBatch> presentation;

        Events(long epoch) {
            this.epoch = epoch;
            this.pipeline = new FramePipelineProgress(epoch, clock);
            presentation = new PresentationScheduler<>(clock, (delay, work) -> {
                var timer = TIMERS.schedule(work, delay, TimeUnit.MILLISECONDS);
                return () -> timer.cancel(false);
            }, presentationWorker, ui, new PresentationScheduler.Target<>() {
                @Override public boolean ready() {
                    return current == Events.this && state == State.CONNECTED && output != null
                            && (!outputVisibilityKnown || expectDraws);
                }
                @Override public PresentationBatch capture() { return capturePresentation(); }
                @Override public void queued(PresentationBatch batch) { recordPresentationQueued(batch.frame()); }
                @Override public boolean apply(PresentationBatch batch) { return applyPresentation(batch); }
                @Override public void release(PresentationBatch batch, boolean applied) {
                    batch.capture().finish(applied);
                }
                @Override public void due(long atNs) { pipeline.recordPresentationDue(atNs); }
                @Override public void failed(RuntimeException problem) {
                    postCurrent(() -> logFailure.accept(new BusinessException(Code.RENDER_FAILED, problem)));
                }
            });
            presentation.limit(presentationLimit());
        }

        private PresentationBatch capturePresentation() {
            FrameDeliveryCoordinator delivery = output;
            if (delivery == null) return null;
            long binding = outputGeneration;
            long expected = generation;
            FrameCapture capture = session.captureFrame(expected, frameSync.needsBaseline(expected));
            return capture == null ? null : new PresentationBatch(delivery, binding, capture, delivery.prepare(epoch, capture));
        }

        private void recordPresentationQueued(Frame frame) {
            long now = clock.getAsLong();
            pipeline.recordFrameEnqueued(frame.generation, frame.sequence, 1, frame.queuedAt(), now);
            metrics.renderQueue(1, frame.queuedAt());
        }

        private boolean applyPresentation(PresentationBatch batch) {
            Frame frame = batch.frame();
            metrics.renderQueue(0, 0);
            pipeline.recordRenderQueueState(0, 0);
            if (batch.delivery() != output || batch.outputGeneration() != outputGeneration
                    || !acceptsFrame(frame)) return false;
            metrics.recordStage(SessionMetrics.Stage.UI_QUEUE, clock.getAsLong() - frame.queuedAt());
            return batch.delivery().apply(frame);
        }

        @Override public SessionMetrics metrics() { return metrics; }
        @Override public OperationIdentity.SessionIdentity sessionIdentity() {
            return new OperationIdentity.SessionIdentity(logicalId, epoch);
        }
        @Override public FramePipelineProgress pipelineProgress() { return pipeline; }

        private void postCurrent(Runnable delivery) {
            ui.execute(() -> {
                if (current == this) delivery.run();
            });
        }

        @Override public void onTcpConnected(EndpointFamily family) {
            postCurrent(() -> endpointFamily = family);
        }

        @Override public void onNegotiated(AuthMode mode, boolean fast, boolean push) {
            appleServer = push;
            pipeline.setServerPush(push);
            postCurrent(() -> {
                effectiveAuth = mode;
                credentials = new ConnectionCredentials(mode, mode == AuthMode.VNC_PASSWORD ? "" : credentials.username,
                        credentials.password);
                fastColor = fast;
                serverPush = push;
            });
        }

        @Override public void onEncodingCapabilities(EncodingCapabilities capabilities) {
            onEncodingCapabilities(0L, capabilities);
        }

        @Override public void onEncodingCapabilities(long revision, EncodingCapabilities capabilities) {
            postCurrent(() -> {
                if (capabilities == null) return;
                if (revision > 0L) {
                    if (revision <= lastCapabilityRevision) return;
                    lastCapabilityRevision = revision;
                }
                encodingCapabilities = capabilities.withSessionFallback(
                        encodingFallback.configuredMode(),
                        encodingFallback.fallbackCount(),
                        encodingFallback.lastReason(),
                        encodingFallback.failedEncodings());
                notifyTransport(false);
            });
        }

        @Override public void onConnected(String name, int width, int height) {
            postCurrent(() -> {
                session.connected();
                trafficOrchestrator.updatePreferences(null, sessionSettings.trafficControl,
                        true, serverPush, clock.getAsLong(), session);
                authenticated = true;
                failure = null;
                if (connectedAt == 0) connectedAt = System.currentTimeMillis();
                desktop = name;
                publish(State.CONNECTED);
                if (validatedFrame) presentation.request(true);
            });
        }

        @Override public boolean usesFrameRegions() { return current == this && output != null; }
        @Override public void onResolutionChanged() { postCurrent(() -> notifyTransport(false)); }

        @Override public boolean usesFrameCapture() { return true; }

        @Override public void onFrameAvailable(long nextGeneration, boolean priority) {
            if (current != this || generation != nextGeneration) return;
            if (pipeline.hasTrustedFramebuffer()) validatedFrame = true;
            presentation.request(priority);
        }

        @Override public void onFrameGeneration(long next) {
            generation = next;
            long now = clock.getAsLong();
            pipeline.recordGenerationChanged(next, now);
            snapshotCoordinator.cancel();
            recoveryController.onGenerationChanged(epoch, next, now);
            postCurrent(() -> {
                if (generation != next) return;
                trafficOrchestrator.onFrameGenerationChanged(now, state == State.CONNECTED, serverPush, session);
                if (frameSync.appliedGeneration() == next) return;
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
            FrameMetadata meta = new FrameMetadata(
                    epoch, gen, sequence, decodedAt, now, fullRegions, false, true, 0L);
            onValidatedFrame(meta, w, h, regions, pixels, pixelsOwned);
        }

        @Override public void onValidatedFrame(FrameMetadata meta, int w, int h,
                                               List<FrameRegion> regions,
                                               int[] pixels, boolean pixelsOwned) {
            if (meta == null || meta.framebufferTainted()
                    || (meta.snapshotIdentity() != null && !liveRecovery(meta.snapshotIdentity()))) return;
            validatedFrame = true;
            pipeline.recordValidatedFramePublished(meta.frameGeneration(), meta.frameSequence(),
                    meta.framebufferCompleteTrusted(), clock.getAsLong());
            FrameDeliveryCoordinator target = output;
            if (current == this && target != null) {
                target.enqueue(epoch, generation, meta, w, h, regions, pixels, pixelsOwned,
                        metrics, pipeline, () -> output == target && current == this,
                        SessionService.this::acceptsFrame);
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
            postCurrent(() -> notifyTransport(false));
        }

        @Override public void onHealthChanged(ConnectionHealth next) {
            postCurrent(() -> {
                health = next;
                diagnostic(next == ConnectionHealth.STALLED ? LogLevel.WARN : LogLevel.INFO,
                        "HEALTH", "State=" + next);
                notifyTransport(false);
            });
        }

        @Override public void onFrameRefreshState(FrameRefreshState next) {
            postCurrent(() -> {
                if (state != State.CONNECTED) return;
                frameRefreshState = next;
                if (output != null) output.observer.onFrameRefreshState(next);
                notifyTransport(false);
            });
        }

        @Override public void onRecoveryRefreshEvent(RecoveryRefreshEvent event) {
            if (current != this || !event.identity().matchesSession(logicalId, epoch)) return;
            long now = clock.getAsLong();
            recoveryController.onRemoteRefreshEvent(event, pipeline.snapshot(now), autoReconnect,
                    !budget.running() || budget.canAttempt(now));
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
            postCurrent(() -> {
                displayScope.onRemoteDisplaysChanged(displays, canSwitch);
                if (output != null) output.observer.onDisplaysChanged();
                notifyTransport(false);
            });
        }

        @Override public void onEncodingSwitchEvent(EncodingSwitchEvent event) {
            if (event == null) return;
            postCurrent(() -> {
                trafficOrchestrator.onEncodingSwitchEvent(event, logicalId, epoch,
                        generation, clock.getAsLong());
            });
        }

        @Override public void onApplePushStatusChanged(TrafficControlMode.ApplePushStatus status) {
            postCurrent(() -> trafficOrchestrator.onApplePushStatusChanged(status, clock.getAsLong()));
        }

        @Override public void onFramebufferGeometryChanged(int w, int h, Long activeDisplayId) {
            postCurrent(() -> {
                boolean confirmed = displayScope.onServerGeometry(w, h, activeDisplayId);
                if (confirmed) {
                    DisplayScopeStatus ds = displayScope.status();
                    trafficOrchestrator.onDisplayScopeConfirmed(ds, logicalId, epoch,
                            generation, outputGeneration, clock.getAsLong());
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
