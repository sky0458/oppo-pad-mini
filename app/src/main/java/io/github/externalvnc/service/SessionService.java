package io.github.externalvnc.service;

import io.github.externalvnc.common.DiagnosticContext;
import io.github.externalvnc.common.DisplaySelection;
import io.github.externalvnc.common.DisplaySelection.Crop;
import io.github.externalvnc.common.DisplaySelection.Target;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.ResolutionEvidence;
import io.github.externalvnc.common.TouchScrollDirection;

import java.util.ArrayList;
import java.util.List;
import java.util.EnumSet;
import java.util.concurrent.Executor;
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
import io.github.externalvnc.common.DisplayScopeStatus;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.FramePerformance;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FrameRate;
import io.github.externalvnc.common.FrameRecoveryStatus;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameSyncState;
import io.github.externalvnc.common.InputDiagnostics;
import io.github.externalvnc.common.InputSettings;
import io.github.externalvnc.common.InputSource;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.QualityAdjustmentReason;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RemoteDisplayAdvice;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TrafficControlPreferences;
import io.github.externalvnc.common.TrafficControlStatus;
import io.github.externalvnc.common.TrafficEstimate;
import io.github.externalvnc.common.TrafficExperiment;
import io.github.externalvnc.common.TransportCloseReason;
import io.github.externalvnc.common.TransportProgress;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.AdaptiveFrameRate.Adjustment;
import io.github.externalvnc.domain.AdaptiveQualityController.Reason;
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
        default void onDisplaySelectionChanged(DisplaySelection selection) { }
        default void onPerformance(float fps, long waitMs, long decodeMs) { }
        default void onFrameRefreshState(FrameRefreshState state) { }
        default void onTransportStatus(TransportStatus status) { }
        default void onRenderRecovery() { }
        default void onLocalRedrawRequested(boolean rebindOutput) { }
    }

    /** Frame delivered to an attached viewer. */
    public static final class Frame extends SessionFrame {
        Frame(long epoch, long generation, long sequence, int width, int height,
              int[] pixels, List<FrameRegion> regions, long queuedAt, int storedPixels,
              long decodedAtNs, long publishedAtNs, boolean completeBaseline,
              boolean pixelUpdateObserved, long encodingObservationGeneration, OperationIdentity snapshotIdentity) {
            super(epoch, generation, sequence, width, height, pixels, regions, queuedAt, storedPixels, decodedAtNs,
                    publishedAtNs, completeBaseline, pixelUpdateObserved, encodingObservationGeneration, snapshotIdentity);
        }
    }

    @FunctionalInterface public interface DiagnosticLog {
        void accept(LogLevel level, String category, String message);

        default boolean frameTraceEnabled() { return false; }
        default boolean includes(LogLevel level) { return true; }

        default void accept(LogLevel level, String category, DiagnosticContext context,
                            boolean essential, String message) {
            accept(level, category, "session=" + context.sessionId() + " epoch=" + context.epoch() + " " + message);
        }
    }

    @FunctionalInterface public interface DelayScheduler {
        /** Schedules a command on the UI dispatcher and returns its cancellation action. */
        Runnable schedule(long delayMillis, Runnable task);
    }

    private static final long SECOND = 1_000_000_000L;
    private final RemoteSession session;
    private final SavedProfiles profiles;
    private final SavedPasswords passwords;
    private final ViewerPreferences preferences;
    private final List<Consumer<Status>> stateObservers = new ArrayList<>();
    private final Executor reader, ui;
    private final DiagnosticLog log;
    private final BiConsumer<DiagnosticContext, BusinessException> logFailure;
    private final SessionPulse statusPulse, recoveryPulse;
    private final LongSupplier clock;
    private final ReconnectBudget budget;
    private final SessionRetrySchedule retries;
    private final EncodingFallbackState encodingFallback = new EncodingFallbackState();
    private final FrameHealthMonitor healthMonitor = new FrameHealthMonitor();
    private final FrameRecoveryPolicy recoveryPolicy = new FrameRecoveryPolicy();
    private final TrafficEstimator trafficEstimator = new TrafficEstimator();
    private final DisplayScopeController displayScope = new DisplayScopeController();
    private final SessionPointerInput pointerInput;
    private final SessionDisplayController displays;
    private final FrameSyncCoordinator frameSync = new FrameSyncCoordinator();
    private final SessionTrafficOrchestrator trafficOrchestrator;
    private final FrameSnapshotCoordinator snapshotCoordinator;
    private final Executor presentationWorker;
    private final FrameRecoveryController recoveryController;
    private final MainThreadHeartbeat mainThreadHeartbeat;
    private volatile Events current;
    private volatile FrameDeliveryCoordinator output;
    private volatile State state = State.IDLE;
    private boolean keyboardFilterEnabled, authenticated, fastColor, serverPush;
    private volatile boolean autoReconnect = true;
    private boolean fallbackRetryAvailable;
    private String profileId, desktop;
    private long id, epoch, connectedAt;
    private volatile int targetFps;
    private int requestFps;
    private BusinessException failure;
    private ConnectionProfile profileSnapshot;
    private ConnectionCredentials credentials;
    private AuthMode effectiveAuth;
    private ViewerSettings sessionSettings;
    private final SessionEncodingStatus encoding = new SessionEncodingStatus(encodingFallback);
    private ConnectionMode connectionMode;
    private EndpointFamily endpointFamily;
    private volatile ConnectionHealth health = ConnectionHealth.DISCONNECTED;
    private FrameRefreshState frameRefreshState = FrameRefreshState.CURRENT;
    private final SessionOutputState outputState = new SessionOutputState();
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
        this(session, profiles, passwords, preferences, reader, ui, log,
                (context, error) -> logFailure.accept(error));
    }

    public SessionService(RemoteSession session, SavedProfiles profiles, SavedPasswords passwords,
                          ViewerPreferences preferences, Executor reader, Executor ui,
                          DiagnosticLog log, BiConsumer<DiagnosticContext, BusinessException> logFailure) {
        this(session, profiles, passwords, preferences, reader, ui, log, logFailure, System::nanoTime,
                Math::random, SessionExecutors.delays(ui), SessionExecutors.delays(Runnable::run),
                SessionExecutors.SNAPSHOT_WORKER);
    }

    public SessionService(RemoteSession session, SavedProfiles profiles, SavedPasswords passwords,
                          ViewerPreferences preferences, Executor reader, Executor ui,
                          DiagnosticLog log, Consumer<BusinessException> logFailure,
                          LongSupplier clock, DoubleSupplier jitter, DelayScheduler delays) {
        this(session, profiles, passwords, preferences, reader, ui, log,
                (context, error) -> logFailure.accept(error), clock, jitter,
                delays, delays, SessionExecutors.SNAPSHOT_WORKER);
    }

    private SessionService(RemoteSession session, SavedProfiles profiles, SavedPasswords passwords,
                           ViewerPreferences preferences, Executor reader, Executor ui,
                           DiagnosticLog log, BiConsumer<DiagnosticContext, BusinessException> logFailure,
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
        displays = new SessionDisplayController(session, new DisplayActions(), delays, clock, ui, this::diagnostic);
        pointerInput = new SessionPointerInput(session, displayScope, this::acceptsInput, () -> current.cursor.position(),
                this::inputDiagnostics, clock);
        statusPulse = new SessionPulse(1000, delays, this::active, this::tick);
        recoveryPulse = new SessionPulse(TimeUnit.NANOSECONDS.toMillis(healthMonitor.config().checkIntervalNs()),
                backgroundDelays, this::active, this::evaluateFrameHealthBackground);
        presentationWorker = snapshotWorker;
        budget = new ReconnectBudget(jitter);
        retries = new SessionRetrySchedule(budget, delays, clock, this::lifecycle, this::retryWhenReady);
        trafficOrchestrator = new SessionTrafficOrchestrator(new SessionTrafficOrchestrator.Host() {
            @Override public void applyTargetFps(int fps, Reason reason) {
                int old = requestFps;
                setRequestFps(fps);
                QualityMode mode = sessionSettings == null ? QualityMode.AUTO : sessionSettings.quality.mode();
                trafficOrchestrator.recordAdjustment(mode, old, requestFps, reason);
            }

            @Override public boolean selectAutoAppleDisplay(Long displayId) {
                return displays.request(new Target(displayId), true);
            }

            @Override public SessionFrameRates.Limits measuredLimits(int requestBudget) {
                return outputState.visible()
                        ? new SessionFrameRates.Limits(targetFps, requestFps(), requestBudget, outputState.limit(90)) : null;
            }

            @Override public boolean applyMeasuredRate(boolean local, Adjustment change) {
                return SessionService.this.applyMeasuredRate(local, change);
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
        recoveryController = new FrameRecoveryController(healthMonitor, recoveryPolicy, new FrameRecoveryBudget(),
                clock, new RecoveryActions());
    }

    private final class RecoveryActions implements FrameRecoveryActions {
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
                session.end(false, TransportCloseReason.WATCHDOG);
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
    }

    public long start(String profileId, ConnectionCredentials overrides) {
        if (active()) throw new BusinessException(Code.SESSION_BUSY);
        long attempt = ++id;
        displays.newSession();
        lifecycle("SESSION_START", new DiagnosticContext(attempt, 0, 0), "");
        this.profileId = profileId;
        desktop = null;
        failure = null;
        connectedAt = 0;
        connectionMode = null;
        authenticated = false;
        budget.reset();
        session.focus(false);
        frameSync.resetManualRenderBudget();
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
            startTransport(false);
            statusPulse.start();
            recoveryPulse.start();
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
        encoding.reset();
        fallbackRetryAvailable = false;
        health = ConnectionHealth.HEALTHY;
        frameRefreshState = FrameRefreshState.CURRENT;
        frameSync.resetForNewTransport();
        resetOutput(FrameSyncState.WAITING_SEED);
        Events events = new Events(++epoch);
        displayScope.reset();
        displays.newTransport();
        long now = clock.getAsLong();
        outputState.publish(events.pipeline, now);
        pointerInput.reset();
        current = events;
        lifecycle("TRANSPORT_START", events.diagnosticContext(), "reconnecting=" + retrying);
        recoveryController.onTransportStarted(id, epoch, now);
        if (retrying) {
            setTargetFps(sessionSettings.quality.initialFps());
            requestFps = sessionSettings.quality.requestPolicy().initialFps();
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
                    events.postTermination(() -> transportEnded(events));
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
        displays.newTransport();
        session.end(false);
        resetOutput(FrameSyncState.WAITING_SEED);
        health = ConnectionHealth.DISCONNECTED;
        BusinessException error = events.error;
        DiagnosticContext context = events.diagnosticContext();
        events.recordClosed(error);
        if (events.manualReconnect && sessionSettings != null
                && sessionSettings.encodingMode != encodingFallback.configuredMode()) {
            encodingFallback.reset(sessionSettings.encodingMode);
        }
        boolean encodingFallbackTriggered = authenticated && !events.manualReconnect
                && recoveryPolicy.shouldTriggerEncodingFallback(
                        error, encodingFallback, events.appleServer, events.validatedFrame);
        if (encodingFallbackTriggered) encoding.pendingFallback(autoReconnect, this::diagnostic);
        if (!authenticated || (!encodingFallbackTriggered && error != null && !RETRYABLE.contains(error.code()))) {
            fail(error == null ? new BusinessException(Code.CONNECTION_FAILED) : error, context);
            return;
        }
        if (!autoReconnect && !events.manualReconnect) {
            fallbackRetryAvailable = encodingFallbackTriggered;
            fail(error == null ? new BusinessException(Code.CONNECTION_FAILED) : error, context);
            return;
        }
        if (error != null) {
            logFailure.accept(context, error);
            failure = error;
        }
        budget.begin(clock.getAsLong());
        if (!events.manualReconnect) lifecycle("RECONNECT", context, "trigger=AUTOMATIC");
        queueRetry(context, events.manualReconnect || encodingFallbackTriggered, events.manualReconnect);
    }

    private void queueRetry(DiagnosticContext context, boolean immediate, boolean manual) {
        long now = clock.getAsLong();
        long delay = budget.nextDelay(now);
        if (delay < 0) {
            fail(new BusinessException(Code.RECONNECT_EXHAUSTED));
            return;
        }
        var plan = retries.prepare(context, now, immediate ? 0 : delay, manual);
        publish(State.RECONNECT_WAIT);
        if (state == State.RECONNECT_WAIT) retries.schedule(plan);
    }

    private void retryWhenReady() {
        if (state != State.RECONNECT_WAIT) return;
        retries.cancel();
        if (!budget.canAttempt(clock.getAsLong())) {
            fail(new BusinessException(Code.RECONNECT_EXHAUSTED));
            return;
        }
        budget.attempted();
        startTransport(true);
    }

    public boolean canRetry() {
        return authenticated && (state == State.CONNECTED || state == State.RECONNECT_WAIT
                || (state == State.FAILED && failure != null
                        && (RETRYABLE.contains(failure.code()) || fallbackRetryAvailable)));
    }

    public boolean retryNow() {
        if (!canRetry()) return false;
        lifecycle("RECONNECT", diagnosticContext(), "trigger=MANUAL");
        snapshotCoordinator.cancel();
        recoveryController.cancel("MANUAL_RECONNECT");
        if (state == State.RECONNECT_WAIT) {
            retryWhenReady();
        } else if (state == State.CONNECTED) {
            current.manualReconnect = true;
            resetOutput(FrameSyncState.WAITING_SEED);
            session.end(true, TransportCloseReason.MANUAL_RECONNECT);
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
                queueRetry(diagnosticContext(), true, true);
                if (active()) {
                    statusPulse.start();
                    recoveryPulse.start();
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
        fail(error, diagnosticContext());
    }

    private void fail(BusinessException error, DiagnosticContext context) {
        endSession(false, TransportCloseReason.UNKNOWN);
        failure = error;
        logFailure.accept(context, error);
        publish(State.FAILED);
    }

    private void endSession(boolean graceful, TransportCloseReason reason) {
        retireTransport();
        session.end(graceful, reason);
        clearRecovery();
        health = ConnectionHealth.DISCONNECTED;
        resetOutput(FrameSyncState.WAITING_SEED);
    }

    private void retireTransport() {
        Events ending = current;
        current = null;
        displays.newTransport();
        if (ending == null) return;
        ending.presentation.close();
        trafficEstimator.commitTransportTotals(ending.logicalId, ending.epoch,
                ending.metrics.totalRfbRxBytes(), ending.metrics.totalRfbTxBytes());
    }

    private void clearRecovery() {
        credentials = null;
        retries.cancel();
        statusPulse.stop();
        recoveryPulse.stop();
        mainThreadHeartbeat.reset();
        snapshotCoordinator.cancel();
        recoveryController.cancel("SESSION_ENDED");
        frameSync.resetSynchronizedAt();
    }

    /** Executes independent frame health & recovery timeout evaluation off the Android UI main thread. */
    private void evaluateFrameHealthBackground() {
        Events activeEvents = current;
        if (state != State.CONNECTED || activeEvents == null || activeEvents.manualReconnect) return;
        long now = clock.getAsLong();
        mainThreadHeartbeat.poll(now, outputState.visible() && output != null);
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
        if (state == State.CONNECTED && current != null) {
            updateQuality(now);
            current.performance.update(now, current.metrics, current.pipeline.snapshot(now),
                    trafficOrchestrator.pressure().summary());
        }
        notifyTransport(true);
    }

    public Status status() { return new Status(id, profileId, state, connectedAt, failure); }
    public FrameSyncState frameSync() { return frameSync.sync(); }
    public TransportStatus transportStatus() {
        int seconds = retries.secondsRemaining();
        Events activeEvents = current;
        SessionTelemetry.TransportSample metrics = activeEvents == null
                ? SessionTelemetry.TransportSample.EMPTY : activeEvents.telemetry();
        return new TransportStatus(epoch, frameSync.sync(), health, serverPush, fastColor, targetFps,
                frameRefreshState == FrameRefreshState.REFRESHING || metrics.reconnecting(), metrics.inputCongested(),
                budget.attempts(), seconds, metrics.sample(), trafficOrchestrator.qualityStage() == Stage.DEGRADED,
                QualityAdjustmentReason.valueOf(trafficOrchestrator.lastAdjustment().name()),
                trafficOrchestrator.previousFps(), metrics.progress(), encoding.capabilities(), metrics.encoding(),
                metrics.pipeline(), recoveryStatus, SessionTelemetry.traffic(state == State.CONNECTED, metrics,
                        trafficEstimator), trafficControlStatus());
    }

    public FramePerformance framePerformance() {
        Events events = current;
        return events == null ? null : events.performance.latest();
    }

    public TrafficControlStatus trafficControlStatus() {
        Events activeEvents = current;
        return trafficOrchestrator.status(TrafficActionCoordinator.pauseReason(
                state == State.CONNECTED && activeEvents != null,
                activeEvents != null && activeEvents.manualReconnect,
                outputState.visible(), outputState.switching(), displays.pending(), frameSync.sync(), recoveryStatus));
    }

    public record AdaptiveStatus(FramePerformance.Bottleneck primary, FramePerformance.Bottleneck secondary,
                                 io.github.externalvnc.common.TrafficPressure.Level level,
                                 io.github.externalvnc.common.AdaptiveRateDecision latest) { }

    public AdaptiveStatus adaptiveStatus() {
        return SessionTelemetry.adaptiveStatus(trafficOrchestrator.pressure(), trafficOrchestrator.rateDecision());
    }

    private void notifyTransport(boolean periodic) {
        FrameDeliveryCoordinator target = output;
        if (target == null) return;
        TransportStatus info = transportStatus();
        target.observer.onTransportStatus(info);
        if (periodic) SessionTelemetry.publishPerformance(target, info, framePerformance(), viewerSettings().quality.mode(),
                currentRuntimeEncodingMode(), encodingFallback.fallbackCount(), clock.getAsLong(), this::diagnostic,
                log.includes(LogLevel.DEBUG) ? inputDiagnostics() : null);
    }

    public void observeState(Consumer<Status> observer) { stateObservers.add(observer); }
    public void stopObservingState(Consumer<Status> observer) { stateObservers.remove(observer); }
    private boolean hasSessionSettings() { return active() || canRetry(); }
    public ViewerSettings viewerSettings() { return hasSessionSettings() ? sessionSettings : preferences.read(); }

    public void changeTouchScrollDirection(TouchScrollDirection direction) {
        changeInputSettings(viewerSettings().input.withDirection(direction));
    }

    public void changeInputSettings(InputSettings input) {
        preferences.save(preferences.read().withInput(input));
        applyInputSettings(input);
    }

    public void applyInputSettings(InputSettings input) {
        if (sessionSettings == null || sessionSettings.input.equals(input)) return;
        InputSettings previous = sessionSettings.input;
        sessionSettings = sessionSettings.withInput(input);
        if (previous.mouseSpeed() != input.mouseSpeed() || previous.touchpadSpeed() != input.touchpadSpeed()
                || previous.pointerAcceleration() != input.pointerAcceleration()) pointerInput.resetMotion();
        if (previous.wheelSpeed() != input.wheelSpeed() || previous.scrollAcceleration() != input.scrollAcceleration())
            pointerInput.resetScroll(false, true);
        if (previous.touchScrollSpeed() != input.touchScrollSpeed()
                || previous.scrollAcceleration() != input.scrollAcceleration() || previous.direction() != input.direction())
            pointerInput.resetScroll(true, true);
    }

    public void changeQuality(QualitySettings next) {
        preferences.save(preferences.read().withQuality(next));
        if (!hasSessionSettings()) return;
        QualitySettings previous = sessionSettings.quality;
        sessionSettings = sessionSettings.withQuality(next);
        autoReconnect = next.autoReconnect();
        applyChangedRates(previous, next);
        if (!autoReconnect && (state == State.RECONNECT_WAIT || state == State.RECONNECTING)) {
            BusinessException reason = failure == null ? new BusinessException(Code.CONNECTION_FAILED) : failure;
            fallbackRetryAvailable = encodingFallback.fallbackCount() > 0 && reason.encodingFailure() != null;
            fail(reason);
        } else notifyTransport(false);
    }

    private void applyChangedRates(QualitySettings previous, QualitySettings next) {
        var changed = SessionFrameRates.userChange(previous, next);
        if (!changed.any()) return;
        preemptAutoTraffic(PreemptionCause.USER_QUALITY_CHANGED, "USER_QUALITY_CHANGED");
        int old = changed.primary(targetFps, requestFps);
        if (changed.presentation()) setTargetFps(next.initialFps());
        if (changed.request()) setRequestFps(next.requestPolicy().initialFps());
        resetQuality(true);
        trafficOrchestrator.recordAdjustment(next.mode(), old, changed.primary(targetFps, requestFps), Reason.USER_CHANGED);
    }

    /** Persists a new connection-time encoding mode without silently disconnecting the active desktop. */
    public void changeEncodingMode(EncodingMode next) {
        EncodingMode normalized = next == null ? EncodingMode.AUTO : next;
        preferences.save(preferences.read().withEncodingMode(normalized));
        if (!hasSessionSettings()) return;
        sessionSettings = sessionSettings.withEncodingMode(normalized);
        notifyTransport(false);
    }

    /** Persists advanced adaptive traffic control preferences and applies live policy updates immediately. */
    public void changeTrafficPreferences(TrafficControlPreferences next) {
        TrafficControlPreferences normalized = next == null ? TrafficControlPreferences.defaults() : next;
        preferences.save(preferences.read().withTrafficControl(normalized));
        if (!hasSessionSettings()) return;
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
        return encoding.effectiveMode();
    }

    private void resetQuality(boolean skipNextWindow) {
        long windows = current == null ? 0L : current.metrics.completedWindows();
        QualitySettings quality = sessionSettings.quality;
        trafficOrchestrator.reset(quality, requestFps, sessionSettings.trafficControl,
                serverPush, session.frameWidth(), session.frameHeight(), windows, skipNextWindow);
    }

    public enum DefaultNetworkChange { AVAILABLE, CHANGED, LOST }

    public void defaultNetworkChanged() { defaultNetworkChanged(DefaultNetworkChange.CHANGED); }

    public void defaultNetworkChanged(DefaultNetworkChange change) {
        if (!active() && !canRetry()) return;
        lifecycle("DEFAULT_NETWORK_CHANGED", diagnosticContext(), "change=" + change + " state=" + state);
        // The transport may still be routed through the same VPN. Recovery requires transport evidence.
        if (state == State.CONNECTED) resetQuality(true);
    }

    private void preemptAutoTraffic(PreemptionCause cause, String detail) {
        trafficOrchestrator.preempt(cause, detail, clock.getAsLong(), state == State.CONNECTED, serverPush, session);
    }

    private void updateQuality(long now) {
        Events activeEvents = current;
        if (activeEvents == null) return;
        trafficOrchestrator.evaluateWindow(now, id, activeEvents.epoch, activeEvents.generation,
                outputState.revision(), state == State.CONNECTED, activeEvents.manualReconnect,
                remoteControlPending(),
                frameSync.sync(), recoveryStatus, activeEvents.metrics, activeEvents.pipeline,
                activeEvents.progress, trafficEstimator, displayScope, encoding.capabilities(),
                currentRuntimeEncodingMode(), requestFps,
                sessionSettings == null ? TrafficControlPreferences.defaults() : sessionSettings.trafficControl,
                session);
    }

    private boolean remoteControlPending() {
        return outputState.switching() || displays.pending() || session.resolution().phase().pending();
    }

    private boolean applyMeasuredRate(boolean local, Adjustment change) {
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
                && identity.frame().frameGeneration() == ev.generation && identity.matchesOutput(outputState.revision())
                && recoveryController.isCurrentOperation(identity);
    }

    private void diagnostic(LogLevel level, String category, String message) {
        log.accept(level, category, diagnosticContext(), false, message);
    }

    private void lifecycle(String event, DiagnosticContext context, String detail) {
        log.accept(LogLevel.INFO, "CONNECT", context, true,
                "event=" + event + " monoNs=" + clock.getAsLong() + " " + detail);
    }

    public void setForeground(boolean visible) { retries.foreground(visible, diagnosticContext()); }

    public DiagnosticContext diagnosticContext() {
        Events transport = current;
        return transport == null ? new DiagnosticContext(id, 0, 0) : transport.diagnosticContext();
    }

    public DiagnosticContext exportSession() {
        return hasSessionSettings() ? diagnosticContext() : DiagnosticContext.APP;
    }

    public void disconnect() { disconnectWithReason(TransportCloseReason.USER_DISCONNECT); }

    public void frameMemoryLimit(Frame frame, OutOfMemoryError error) {
        if (acceptsFrame(frame)) fail(new BusinessException(Code.FRAMEBUFFER_MEMORY_LIMIT, error));
    }

    public void disconnectWithReason(TransportCloseReason reason) {
        if (!hasSessionSettings()) return;
        session.focus(false);
        endSession(true, reason);
        fallbackRetryAvailable = false;
        profileSnapshot = null;
        publish(State.DISCONNECTED);
    }

    public void attach(Observer observer) {
        attach(observer, false);
    }

    public void attach(Observer observer, boolean initializeDisplay) {
        session.focus(false);
        newOutputBinding(clock.getAsLong());
        frameSync.resetForAttach();
        output = new FrameDeliveryCoordinator(observer, ui, clock, frameSync);
        waitingForFrame(FrameSyncState.WAITING_SEED, true);
        displays.initialize(initializeDisplay);
        observer.onState(state);
        observer.onDisplaySelectionChanged(displays.snapshot());
        if (state == State.CONNECTED && attachedTo(observer) && current != null) {
            observer.onFrameRefreshState(frameRefreshState);
            current.cursor.deliver();
            if (session.supportsFrameCapture()) current.presentation.request(true);
            else session.redraw(RefreshReason.SUBSCRIPTION_REBIND);
        }
        notifyTransport(false);
    }

    public void detach(Observer observer) {
        if (attachedTo(observer)) {
            outputState.hideWhileDetached();
            newOutputBinding(clock.getAsLong());
            mainThreadHeartbeat.reset();
            session.focus(false);
            waitingForFrame(FrameSyncState.WAITING_SEED, true);
            output = null;
            displays.initialize(false);
            if (current != null) {
                current.presentation.suspend();
                current.metrics.renderQueue(0, 0);
                current.pipeline.recordRenderQueueState(0, 0);
            }
        }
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
        waitingForFrame(next, true);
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
        current.presentation.onApplied(frame, durationNs);
        if (frame.completeBaseline || frame.pixels != null) displays.baselineApplied(frame.generation);
    }

    private void frameSynchronized(Frame frame, long now) {
        trafficOrchestrator.onTransientFrameSynced(now);
        diagnostic(LogLevel.INFO, "FRAME_SYNC", "Synchronized generation=" + frame.generation
                + " sequence=" + frame.sequence + " size=" + frame.width + "x" + frame.height);
        notifyTransport(false);
    }

    public void frameDrawn(long epoch, long generation, long sequence) {
        frameDrawn(epoch, generation, sequence, -1, 0);
    }

    public void frameDrawn(long epoch, long generation, long sequence, long drawNs, long decodedAtNs) {
        Events events = current;
        if (events == null || state != State.CONNECTED || events.epoch != epoch
                || events.generation != generation) return;
        events.presentation.onDrawn(generation, outputState.revision(), sequence, drawNs, decodedAtNs);
    }

    public boolean keyboardFilterEnabled() { return keyboardFilterEnabled; }
    public void setKeyboardFilterEnabled(boolean enabled) {
        if (keyboardFilterEnabled && !enabled) session.releaseInput();
        keyboardFilterEnabled = enabled;
    }

    private boolean liveConnection() {
        return state == State.CONNECTED && current != null && !current.manualReconnect;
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
        return liveConnection() && !current.inputCongested
                && !displays.pending()
                && frameSync.appliedGeneration() == current.generation && session.acceptsInput();
    }
    public void focus(boolean value) {
        if (!value) pointerInput.reset();
        session.focus(value);
    }
    public void expectDraws(boolean value) {
        outputState.visibility(value);
        if (!value) mainThreadHeartbeat.reset();
        updateOutputProgress(current, clock.getAsLong(), true);
    }

    public void setOutputState(FramePipelineProgress.OutputType type, long generation,
                               boolean visible, boolean switching) {
        boolean wasVisible = outputState.visible();
        boolean changed = outputState.update(type, generation, visible, switching);
        if (!visible) mainThreadHeartbeat.reset();
        long now = clock.getAsLong();
        if (changed) outputBindingChanged(now);
        else updateOutputProgress(current, now, wasVisible != visible);
        if (changed) notifyTransport(false);
    }

    private void updateOutputProgress(Events events, long now, boolean wake) {
        if (events == null) return;
        outputState.publish(events.pipeline, now);
        if (wake) events.presentation.visibility(outputState.canPresent());
    }

    public void setOutputRefreshRate(float refreshRate) {
        if (outputState.changeRefreshRate(refreshRate)) updatePresentationLimit();
    }

    public int presentationLimit() { return outputState.limit(FrameRate.normalize(targetFps)); }

    public int requestFps() { return serverPush ? 0 : requestFps; }

    private void newOutputBinding(long now) {
        outputState.rebind();
        outputBindingChanged(now);
    }

    private void outputBindingChanged(long now) {
        displays.outputChanged();
        updateOutputProgress(current, now, true);
        snapshotCoordinator.cancel();
        recoveryController.onOutputGenerationChanged(outputState.revision(), now);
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
        if (!liveConnection()) return false;
        long now = clock.getAsLong();
        boolean allowed = frameSync.admitManualRenderRecovery(now);
        resetOutput(FrameSyncState.DESYNCED);
        notifyTransport(false);
        if (!allowed) return false;
        boolean sent = session.redraw(RefreshReason.RENDER_RECOVERY);
        if (!sent) frameSync.clearRecoveryInProgress();
        return sent;
    }

    public void resetPointerMotion() { pointerInput.resetMotion(); }
    public void releaseInput() {
        pointerInput.reset();
        session.releaseInput();
    }
    public void trimFrameBuffers() { session.trimFrameBuffers(); }
    private InputDiagnostics inputDiagnostics() {
        Events events = current;
        return events == null ? null : events.metrics.interaction();
    }
    public void inputCaptured(InputSource source, int history, long ageMs) {
        InputDiagnostics input = inputDiagnostics();
        if (input != null) input.captured(source, history, ageMs < 0 ? -1 : TimeUnit.MILLISECONDS.toNanos(ageMs));
    }
    public void inputConverted(long durationNs) {
        InputDiagnostics input = inputDiagnostics();
        if (input != null) input.timing(InputDiagnostics.Stage.CONVERSION, durationNs);
    }
    public boolean key(int sym, boolean down) {
        long start = clock.getAsLong();
        boolean accepted = acceptsInput();
        InputDiagnostics input = inputDiagnostics();
        if (input != null) input.timing(InputDiagnostics.Stage.ADMISSION, clock.getAsLong() - start);
        return accepted && session.key(sym, down);
    }
    public void move(int x, int y) { pointerInput.move(x, y); }
    public void sendRelativeMove(float dx, float dy) { if (acceptsInput()) session.moveRelative(dx, dy); }
    public void movePointer(InputSource source, float dx, float dy, float density, float areaDp, long timeMs) {
        if (sessionSettings != null) pointerInput.relative(source, dx, dy, density, areaDp, timeMs, sessionSettings.input);
    }
    public void wheel(float ticks, long timeMs) {
        if (sessionSettings != null) pointerInput.wheel(ticks, timeMs, sessionSettings.input);
    }
    public void touchScroll(float dyDp, boolean direct, long timeMs) {
        if (sessionSettings != null) pointerInput.touchScroll(dyDp, direct, timeMs, sessionSettings.input);
    }
    public void resetScroll(boolean touchpad, boolean discardQueued) { pointerInput.resetScroll(touchpad, discardQueued); }
    public void setButtons(int mask) { pointerInput.buttons(mask); }
    public void click(int button) { pointerInput.click(button); }
    public void scrollSteps(boolean up, int steps) { pointerInput.scroll(up, steps); }
    public void touchpadScroll(boolean up, int steps) { pointerInput.scrollTouchpad(up, steps); }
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
        if (!liveConnection()) return false;
        preemptAutoTraffic(PreemptionCause.MANUAL_REFRESH, "MANUAL_REFRESH");
        trafficOrchestrator.beginSyncAwareControlTransient(clock.getAsLong());
        frameSync.clearManualRefreshBlocks();
        long now = clock.getAsLong();
        return recoveryController.startManualRefresh(now, current.pipeline.snapshot(now));
    }
    public boolean requestDesktopResize(int w, int h) { return !displays.pending() && session.resize(w, h); }
    public boolean supportsRemoteResize() { return session.canResize(); }
    public io.github.externalvnc.common.RemoteResolution remoteResolution() { return session.resolution(); }
    public boolean restoreDesktopResolution() { return !displays.pending() && session.restoreResolution(); }

    public ResolutionEvidence resolutionEvidence() { return session.resolutionControl().evidence(); }

    public boolean requestResolutionProbe(ResolutionEvidence consent, RemoteResolution.Size target) {
        return canVerifyResolution() && session.resolutionControl().probe(consent, target);
    }

    public boolean restoreResolutionProbe(ResolutionEvidence consent) {
        return canVerifyResolution() && session.resolutionControl().restore(consent);
    }

    private boolean canVerifyResolution() {
        return liveConnection() && frameSync.sync() == FrameSyncState.SYNCED && !displays.pending();
    }
    public boolean selectAppleDisplay(Long id) {
        return session.canSwitch() && selectRemoteDisplay(id);
    }

    public DisplaySelection displaySelection() { return displays.snapshot(); }

    public RemoteDisplayAdvice remoteDisplayAdvice() {
        return viewerSettings().trafficControl.recommendSmallerDisplay()
                ? displays.advice(trafficOrchestrator.persistentNetworkPressure(),
                        trafficControlStatus().pressure().upgradeReady()) : null;
    }

    public boolean acceptRemoteDisplayAdvice(RemoteDisplayAdvice advice) {
        return displays.acceptAdvice(advice, remoteDisplayAdvice());
    }

    public boolean stepRemoteDisplay(int direction) { return displays.step(direction); }

    public boolean selectRemoteDisplay(Long id) { return displays.request(new Target(id), false); }

    public boolean cropRemoteDisplay(Crop crop) { return displays.crop(crop); }

    public boolean restoreAllDisplays() { return selectRemoteDisplay(null); }

    private final class DisplayActions implements SessionDisplayController.Host {
        @Override public boolean connected() { return liveConnection(); }

        @Override public boolean synchronizedOutput() {
            return output != null && frameSync.sync() == FrameSyncState.SYNCED;
        }

        @Override public boolean serverPush() { return serverPush; }
        @Override public long generation() { return current.generation; }
        @Override public OperationIdentity identity(long token) {
            return OperationIdentity.of(id, current.epoch, current.generation, frameSync.appliedSequence(),
                    outputState.revision(), token, OperationIdentity.OperationType.DISPLAY_SCOPE_SWITCH);
        }
        @Override public boolean automaticAllowed() {
            return trafficOrchestrator.experimentAvailable(TrafficExperiment.AUTOMATIC_DISPLAY);
        }

        @Override public void prepareManualSelection() {
            preemptAutoTraffic(PreemptionCause.USER_DISPLAY_SWITCH, "USER_DISPLAY_SWITCH");
            trafficOrchestrator.beginSyncAwareControlTransient(clock.getAsLong());
        }

        @Override public void selectionStarted(Long id, boolean automatic) {
            displayScope.onSwitchRequested(id, automatic, clock.getAsLong());
            diagnostic(LogLevel.INFO, "DISPLAY_SCOPE",
                    "action=" + (automatic ? "AUTO_DISPLAY" : "USER_DISPLAY") + " target=" + id);
            resetOutput(FrameSyncState.WAITING_SEED);
            notifyTransport(false);
        }

        @Override public void viewport(Crop crop) {
            if (crop == null) setPointerViewport(0, 0, 0, 0);
            else setPointerViewport(crop.x(), crop.y(), crop.width(), crop.height());
        }

        @Override public void publish(DisplaySelection selection) {
            if (output != null) output.observer.onDisplaySelectionChanged(selection);
        }

        @Override public void unconfirmed(boolean mayHaveChanged) {
            diagnostic(LogLevel.WARN, "DISPLAY_SCOPE", "action="
                    + (mayHaveChanged ? "DISPLAY_SWITCH_UNCONFIRMED" : "DISPLAY_SWITCH_CANCELLED_BEFORE_SEND"));
            if (!mayHaveChanged && current != null) current.presentation.request(true);
        }

        @Override public void recoverUnconfirmed() {
            if (liveConnection() && autoReconnect) {
                current.error = new BusinessException(Code.TRANSPORT_STALLED);
                session.end(false, TransportCloseReason.WATCHDOG);
            }
        }
    }

    public DisplayScopeStatus displayScopeStatus() {
        return displayScope.status();
    }
    public List<RemoteDisplay> getRemoteDisplays() { return session.displays(); }
    private void setTargetFps(int fps) {
        targetFps = FrameRate.normalize(fps);
        updatePresentationLimit();
    }

    private void updatePresentationLimit() {
        Events events = current;
        if (events != null) events.presentation.limit(presentationLimit());
    }

    private void setRequestFps(int fps) {
        requestFps = FrameRate.normalize(fps);
        if (!serverPush) session.setTargetFps(requestFps);
    }

    private final class Events extends SessionTransportEvents {
        private final SessionPresentation presentation;

        Events(long epoch) {
            super(id, epoch, ui, clock, log, trafficOrchestrator, displayScope, displays, outputState);
            presentation = new SessionPresentation(clock, SessionExecutors::presentationTimer,
                    presentationWorker, ui, session, frameSync, metrics, pipeline, sessionIdentity(), this::presentationOutput,
                    snapshotCoordinator, recoveryController, SessionService.this::frameSynchronized,
                    SessionService.this::acceptsFrame, problem ->
                            postCurrent(() -> logFailure.accept(diagnosticContext(),
                                    new BusinessException(Code.RENDER_FAILED, problem))),
                    new SessionPresentation.Trace(log::frameTraceEnabled, (message, frameGeneration) ->
                            log.accept(LogLevel.DEBUG, "FRAME_TRACE", new DiagnosticContext(id, epoch, frameGeneration),
                                    false, message)));
            presentation.limit(presentationLimit());
        }

        @Override boolean isCurrent() { return current == this; }
        @Override FrameDeliveryCoordinator output() { return output; }
        @Override SessionPresentation presentation() { return presentation; }
        @Override boolean liveRecovery(OperationIdentity identity) { return SessionService.this.liveRecovery(identity); }
        @Override boolean acceptsFrame(Frame frame) { return SessionService.this.acceptsFrame(frame); }
        @Override ResolutionEvidence resolutionEvidence() { return session.resolutionControl().evidence(); }
        @Override void transportChanged() { notifyTransport(false); }
        @Override void transportHealth(ConnectionHealth next) { health = next; }
        @Override boolean refreshState(FrameRefreshState next) {
            if (state != State.CONNECTED) return false;
            frameRefreshState = next;
            return true;
        }

        private SessionPresentation.Output presentationOutput() {
            FrameDeliveryCoordinator delivery = output;
            if (current != this || state != State.CONNECTED || delivery == null) return null;
            return outputState.canPresent() && session.supportsFrameCapture()
                    ? new SessionPresentation.Output(delivery, outputState.revision(), generation) : null;
        }

        SessionTelemetry.TransportSample telemetry() {
            return SessionTelemetry.sample(epoch, metrics, pipeline, progress, manualReconnect, inputCongested,
                    encodingFallback.fallbackCount());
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
                if (encoding.publish(revision, capabilities)) notifyTransport(false);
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
                lifecycle("TRANSPORT_CONNECTED", diagnosticContext(), "");
                publish(State.CONNECTED);
                if (validatedFrame) presentation.request(true);
            });
        }

        @Override public void onFrameGeneration(long next) {
            generation = next;
            long now = clock.getAsLong();
            pipeline.recordGenerationChanged(next, now);
            presentation.generationChanged();
            snapshotCoordinator.cancel();
            recoveryController.onGenerationChanged(epoch, next, now);
            postCurrent(() -> {
                if (generation != next) return;
                pointerInput.reset();
                trafficOrchestrator.onFrameGenerationChanged(now, state == State.CONNECTED, serverPush, session);
                if (frameSync.appliedGeneration() == next) return;
                waitingForFrame(FrameSyncState.WAITING_SEED, false);
                notifyTransport(false);
            });
        }

        @Override public void onRecoveryRefreshEvent(RecoveryRefreshEvent event) {
            if (current != this || !event.identity().matchesSession(logicalId, epoch)) return;
            onDiagnostic(LogLevel.INFO, "FRAME_RECOVERY",
                    "event=L3_REMOTE_REFRESH phase=" + event.phase() + " reason=" + event.reason()
                            + " token=" + event.identity().operationToken()
                            + " stampNs=" + event.flushedAtNs() + " rearmed=" + event.appleResubscribed());
            long now = clock.getAsLong();
            recoveryController.onRemoteRefreshEvent(event, pipeline.snapshot(now), autoReconnect,
                    !budget.running() || budget.canAttempt(now));
        }


    }
}
