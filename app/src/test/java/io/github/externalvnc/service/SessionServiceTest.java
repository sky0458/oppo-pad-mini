package io.github.externalvnc.service;

import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicLong;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.Test;
import org.junit.After;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionCredentials;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EndpointFamily;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.RemoteProtocol;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ViewerSettingsStore;
import io.github.externalvnc.fixture.LoopbackDesktop;
import io.github.externalvnc.repo.RemoteConnection;
import io.github.externalvnc.repo.manager.rdp.DesktopConnections;
import io.github.externalvnc.repo.manager.rfb.RfbClient;
import static org.junit.Assert.*;

public class SessionServiceTest {
    private final BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final Map<String, ConnectionProfile> profiles = new HashMap<>();
    private final Map<String, String> passwords = new HashMap<>();
    private final List<BusinessException> errors = new ArrayList<>();
    private final List<String> lifecycle = new CopyOnWriteArrayList<>();
    private final List<String> frameTrace = new CopyOnWriteArrayList<>();
    private volatile boolean traceEnabled;
    private QualitySettings initialQuality;
    private final SessionService service = createService(dispatched((profile, user, pass, mode, events) ->
            new RfbClient(profile.host, profile.port, user, pass, mode, events)), reader);

    private static RemoteSession dispatched(RemoteConnection.Factory vnc) {
        return new RemoteSession(new DesktopConnections(vnc, false, () -> {
            throw new AssertionError("Disabled RDP opened its private directory");
        }));
    }

    private SessionService createService(RemoteSession session, Executor executor) {
        return createService(session, executor, null);
    }

    private SessionService createService(RemoteSession session, Executor executor, ManualTime time) {
        ProfileStore profileStore = new ProfileStore() {
            @Override public List<ConnectionProfile> list() { return new ArrayList<>(profiles.values()); }
            @Override public ConnectionProfile find(String id) { return profiles.get(id); }
            @Override public String defaultId() { return ""; }
            @Override public void upsert(ConnectionProfile value) { fail("Connection wrote profile"); }
            @Override public void makeDefault(String id) { fail("Connection changed default"); }
            @Override public void remove(String id) { fail("Connection removed profile"); }
        };
        PasswordStore passwordStore = new PasswordStore() {
            @Override public boolean hasSavedPassword(String id) { return passwords.containsKey(id); }
            @Override public String load(String id) { return passwords.get(id); }
            @Override public void save(String id, String password) { fail("Connection wrote password"); }
            @Override public void remove(String id) { fail("Connection removed password"); }
        };
        ViewerPreferences settings = new ViewerPreferences(new ViewerSettingsStore() {
            @Override public ViewerSettings read(ViewerSettings defaults) {
                return initialQuality == null ? defaults : defaults.withQuality(initialQuality);
            }
            @Override public void save(ViewerSettings value) { fail("Connection changed preferences"); }
        });
        if (time != null) {
            return new SessionService(session, new SavedProfiles(profileStore), new SavedPasswords(passwordStore),
                    settings, executor, ui::add, (level, category, message) -> {
                        if (category.equals("CONNECT")) lifecycle.add(message);
                    }, errors::add,
                    time.nanos::get, () -> .5, time::schedule);
        }
        return new SessionService(session, new SavedProfiles(profileStore), new SavedPasswords(passwordStore),
                settings, executor, ui::add, new SessionService.DiagnosticLog() {
                    @Override public boolean frameTraceEnabled() { return traceEnabled; }

                    @Override public void accept(io.github.externalvnc.common.LogLevel level, String category, String message) {
                        if ("FRAME_TRACE".equals(category)) frameTrace.add(message);
                    }
                }, error -> errors.add(error));
    }

    private void profile(String id, int port, String username, AuthMode mode) {
        profiles.put(id, new ConnectionProfile(id, id, "127.0.0.1", port, username, mode,
                ConnectionMode.DIRECT, 0, 0));
    }

    @After public void release() {
        service.disconnect();
        reader.shutdownNow();
    }

    private static final class Output implements SessionService.Observer {
        SessionService.Frame frame;
        int frames;
        FrameRefreshState refreshState = FrameRefreshState.CURRENT;
        @Override public void onState(SessionService.State state) { }
        @Override public void onFrame(SessionService.Frame next) { frame = next; frames++; }
        @Override public void onCursor(int x, int y) { }
        @Override public void onDisplaysChanged() { }
        @Override public void onPerformance(float fps, long wait, long decode) { }
        @Override public void onFrameRefreshState(FrameRefreshState state) { refreshState = state; }
    }

    private void dispatchUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Runnable update = ui.poll(100, TimeUnit.MILLISECONDS);
            if (update != null) update.run();
        }
        assertTrue("Timed out waiting for session callback", condition.getAsBoolean());
    }

    @Test public void diagnosticTraceLinksRealCaptureAndDrawAndStopsAtTheTransportLimit() throws Exception {
        try (var server = new LoopbackDesktop()) {
            traceEnabled = true;
            var applied = new java.util.concurrent.atomic.AtomicReference<SessionService.Frame>();
            service.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }

                @Override public void onFrame(SessionService.Frame frame) {
                    service.frameApplied(frame, TimeUnit.MILLISECONDS.toNanos(1));
                    service.frameDrawn(frame.epoch, frame.generation, frame.sequence, 1_000_000, frame.decodedAtNs);
                    applied.set(frame);
                }
            });
            profile("profile", server.port(), "", AuthMode.AUTO);
            service.start("profile", null);
            dispatchUntil(() -> applied.get() != null);
            var seed = applied.get();
            assertTrue(frameTrace.stream().anyMatch(line -> line.contains("sequence=" + seed.sequence)
                    && line.contains("captureDue=")));
            assertTrue(frameTrace.stream().anyMatch(line -> line.contains("sequence=" + seed.sequence)
                    && line.contains("drawAtNs=")));

            service.expectDraws(true);
            dispatchUntil(() -> frameTrace.stream().anyMatch(line -> line.contains("sequence=0")
                    && line.contains("captureDue=")));
            for (int subsequentDraw = 1; subsequentDraw <= 270; subsequentDraw++) {
                service.frameDrawn(seed.epoch, seed.generation, seed.sequence + subsequentDraw);
            }
            assertEquals(256, frameTrace.size());
        }
    }

    @Test public void newOutputDoesNotForwardInputBeforeItsFirstFrameProof() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            Output viewer = new Output();
            service.attach(viewer);
            profile("profile", server.port(), "", AuthMode.AUTO);
            service.start("profile", null);
            dispatchUntil(() -> viewer.frame != null);
            SessionService.Frame seed = viewer.frame;
            service.setOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false);
            service.focus(true);
            service.frameApplied(seed, 1);
            assertFalse(service.acceptsInput());
            service.frameDrawn(seed.epoch, seed.generation, seed.sequence);
            assertTrue(service.acceptsInput());
            assertTrue(service.key(0xffe1, true));
            dispatchUntil(() -> server.input.contains("key 65505 1"));

            long oldRevision = service.outputRevision();
            service.setOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, true);
            assertFalse(service.acceptsInput());
            assertFalse(service.key('a', true));
            dispatchUntil(() -> server.input.contains("key 65505 0"));
            service.setOutputState(FramePipelineProgress.OutputType.HDMI, 2, true, false);
            service.frameDrawn(seed.epoch, seed.generation, seed.sequence, 0, 0, oldRevision);
            assertFalse(service.acceptsInput());
            service.frameDrawn(seed.epoch, seed.generation, seed.sequence);
            assertTrue(service.acceptsInput());
            assertTrue(service.key('b', true));
            assertTrue(service.key('b', false));
            dispatchUntil(() -> server.input.contains("key 98 0"));
            assertEquals(List.of("key 65505 1", "key 65505 0", "key 98 1", "key 98 0"), server.input);
        }
    }

    @Test public void physicalRepeatDoesNotInventPressOrDuplicateInitialDownAcrossFocusChanges() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            Output viewer = new Output();
            service.attach(viewer);
            profile("profile", server.port(), "", AuthMode.AUTO);
            service.start("profile", null);
            dispatchUntil(() -> viewer.frame != null);
            service.frameApplied(viewer.frame, 1);
            service.focus(true);
            assertTrue(service.hardwareKey('a', true, true, 0));
            assertTrue(service.hardwareKey('a', true, false, 0));
            assertTrue(service.hardwareKey('a', true, false, 0));
            assertTrue(service.hardwareKey('a', true, true, 0));
            assertTrue(service.hardwareKey('a', false, false, 0));
            dispatchUntil(() -> server.input.contains("key 97 0"));

            service.focus(false);
            service.focus(true);
            assertTrue(service.hardwareKey('a', true, true, 0));
            assertTrue(service.hardwareKey('x', true, false, 60_000));
            assertTrue(service.hardwareKey('b', true, false, 0));
            assertTrue(service.hardwareKey('b', false, false, 0));
            dispatchUntil(() -> server.input.contains("key 98 0"));
            assertEquals(List.of("key 97 1", "key 97 1", "key 97 0", "key 98 1", "key 98 0"), server.input);
        }
    }

    @Test public void changingCropDoesNotCarryADragOrAClickIntoNewCoordinates() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            Output viewer = new Output();
            service.attach(viewer);
            profile("profile", server.port(), "", AuthMode.AUTO);
            service.start("profile", null);
            dispatchUntil(() -> viewer.frame != null);
            service.frameApplied(viewer.frame, 1);
            service.focus(true);
            service.move(1, 1);
            service.input().buttons(1);
            dispatchUntil(() -> server.input.contains("pointer 1 1 1"));
            service.input().click(1); // No new click while the same button is already held.
            service.input().viewport(4, 1, 4, 3);
            dispatchUntil(() -> server.input.contains("pointer 0 4 1"));
            service.input().click(1);
            assertTrue(service.key('b', true));
            assertTrue(service.key('b', false));
            dispatchUntil(() -> server.input.contains("key 98 0"));
            assertEquals(List.of("pointer 0 1 1", "pointer 1 1 1", "pointer 0 1 1",
                    "pointer 0 4 1", "pointer 1 4 1", "pointer 0 4 1", "key 98 1", "key 98 0"), server.input);
        }
    }

    @Test public void rebindStaticDesktopUsesOneLoginAndReleasesInputInWireOrder() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            Output old = new Output(), rotated = new Output();
            service.attach(old);
            profile("profile", server.port(), "", AuthMode.AUTO);
            service.start("profile", null);
            dispatchUntil(() -> old.frame != null);
            assertEquals(ConnectionMode.DIRECT, service.connectionMode());
            assertEquals(EndpointFamily.IPV4, service.endpointFamily());
            assertEquals(32, old.frame.pixels.length);
            assertEquals(0xffff0000, old.frame.pixels[0]);
            assertEquals(0xffff00ff, old.frame.pixels[31]);
            long id = service.id();
            service.input().focus(true);
            assertFalse(service.acceptsInput());
            service.frameApplied(old.frame, 1);
            assertTrue(service.acceptsInput());
            service.move(1, 1);
            service.input().buttons(1);
            service.input().relative(1, 0);
            assertTrue(service.key(65505, true));
            service.move(4, 2);
            service.input().scroll(true, 1);
            service.move(6, 3);
            dispatchUntil(() -> server.input.contains("pointer 1 6 3"));
            service.detach(old);
            assertFalse(service.key(122, true));
            service.attach(rotated);
            dispatchUntil(() -> rotated.frame != null);
            assertArrayEquals(old.frame.pixels, rotated.frame.pixels);
            assertEquals(1, old.frames);
            assertEquals(id, service.id());
            assertEquals(1, server.authentications.get());
            assertEquals(1, server.repaints.get());
            service.input().focus(true);
            service.frameApplied(rotated.frame, 1);
            service.move(2, 2);
            // This test expects an observed hover on the rebound output. A
            // disconnect may legitimately cancel it while still queued.
            dispatchUntil(() -> server.input.contains("pointer 0 2 2"));
            service.input().buttons(1);
            assertTrue(service.key(97, true));
            service.disconnect();
            assertTrue(server.disconnected.await(5, TimeUnit.SECONDS));
            assertEquals(Arrays.asList("pointer 0 1 1", "pointer 1 1 1", "pointer 1 2 1",
                    "key 65505 1", "pointer 1 4 2", "pointer 9 4 2", "pointer 1 4 2",
                    "pointer 1 6 3", "pointer 0 6 3", "key 65505 0", "pointer 0 2 2",
                    "pointer 1 2 2", "key 97 1", "pointer 0 2 2", "key 97 0"), server.input);
            assertEquals(SessionService.State.DISCONNECTED, service.state());
        } finally {
            service.disconnect();
            reader.shutdownNow();
        }
    }

    @Test public void overloadedDeltasCollapseToFullImageAndOldCallbacksCannotReachNextSession() {
        AtomicReference<DesktopEvents> events = new AtomicReference<>();
        RemoteSession domain = new RemoteSession((profile, user, pass, mode, listener) -> {
            events.set(listener);
            return new RfbClient(profile.host, profile.port, user, pass, mode, listener);
        });
        SessionService viewer = createService(domain, task -> {});
        profile("first", 5900, "", AuthMode.AUTO);
        profile("second", 5900, "", AuthMode.AUTO);
        Output output = new Output();
        viewer.attach(output);
        viewer.start("first", null);
        DesktopEvents first = events.get();
        int[] buffer = new int[5];
        for (int i = 0; i < 5; i++) {
            buffer[i] = i + 1;
            first.onFrameRegions(5, 1, Collections.singletonList(
                    new FrameRegion(i, 0, 1, 1, new int[]{i + 1})), buffer);
        }
        Arrays.fill(buffer, 0);
        while (!ui.isEmpty()) ui.remove().run();
        assertEquals(1, output.frames);
        assertArrayEquals(new int[]{1, 2, 3, 4, 5}, output.frame.pixels);

        first.onFrame(5, 1, buffer);
        viewer.disconnect();
        viewer.start("second", null);
        first.onConnected("stale session", 5, 1);
        first.onError(new BusinessException(BusinessException.Code.CONNECTION_FAILED));
        first.onDisconnected();
        first.onFrame(5, 1, buffer);
        first.onTcpConnected(EndpointFamily.IPV6);
        first.onFrameRefreshState(FrameRefreshState.STALLED);
        events.get().onConnected("second", 5, 1);
        while (!ui.isEmpty()) ui.remove().run();
        assertEquals(1, output.frames);
        assertEquals("second", viewer.desktop());
        assertEquals(FrameRefreshState.CURRENT, output.refreshState);
        assertNull(viewer.endpointFamily());
        assertTrue(errors.isEmpty());
        assertEquals(SessionService.State.CONNECTED, viewer.state());
        viewer.disconnect();
    }

    @Test public void eofReconnectKeepsLogicalSessionAndTemporaryCredentialsButRequiresNewSeed() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop(null, "temp")) {
            ManualTime time = new ManualTime();
            SessionService viewer = createService(new RemoteSession((profile, user, pass, mode, events) ->
                    new RfbClient(profile.host, profile.port, user, pass, mode, events)), reader, time);
            profile("one", server.port(), "", AuthMode.AUTO);
            passwords.put("one", "saved");
            Output output = new Output();
            viewer.attach(output);
            long logical = viewer.start("one", new ConnectionCredentials(null, null, "temp"));
            try {
                dispatchUntil(() -> output.frame != null);
                SessionService.Frame first = output.frame;
                viewer.frameApplied(first, 1);
                viewer.focus(true);
                assertTrue(viewer.key(65505, true));
                dispatchUntil(() -> server.input.contains("key 65505 1"));
                server.dropClients();
                dispatchUntil(() -> viewer.state() == SessionService.State.RECONNECT_WAIT);
                assertEquals(logical, viewer.id());
                assertFalse(viewer.acceptsInput());
                assertFalse(viewer.acceptsFrame(first));
                assertEquals(1, viewer.transportStatus().retrySeconds());
                assertFalse(viewer.requestFullRefresh());
                server.changePixels();
                time.advance(1000);
                dispatchUntil(() -> output.frame.epoch > first.epoch);
                assertEquals(logical, viewer.id());
                assertEquals(2, server.authentications.get());
                assertEquals("saved", passwords.get("one"));
                assertEquals(List.of("key 65505 1"), server.input);
                viewer.frameApplied(first, 1);
                assertFalse(viewer.acceptsInput());
                viewer.frameApplied(output.frame, 1);
                viewer.focus(true);
                assertTrue(viewer.acceptsInput());
                assertEquals(0xffff0008, output.frame.pixels[0]);
                time.advance(61000);
                assertEquals(0, viewer.transportStatus().retryAttempt());
            } finally {
                viewer.disconnect();
            }
        }
    }

    @Test public void cancelBeforeDelayExpiresFencesPreviouslyScheduledRetry() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            ManualTime time = new ManualTime();
            SessionService viewer = createService(new RemoteSession((profile, user, pass, mode, events) ->
                    new RfbClient(profile.host, profile.port, user, pass, mode, events)), reader, time);
            profile("one", server.port(), "", AuthMode.AUTO);
            Output output = new Output();
            viewer.attach(output);
            viewer.start("one", null);
            dispatchUntil(() -> output.frame != null);
            server.dropClients();
            dispatchUntil(() -> viewer.state() == SessionService.State.RECONNECT_WAIT);
            viewer.disconnect();
            time.advance(121000);
            assertEquals(1, server.authentications.get());
            assertEquals(SessionService.State.DISCONNECTED, viewer.state());
            assertFalse(viewer.retryNow());
        }
    }

    @Test public void thermalPolicyOnlyChangesOptedInOutputCapNotRequestRate() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            var time = new ManualTime();
            SessionService viewer = createService(new RemoteSession((p, u, pw, m, events) ->
                    new RfbClient(p.host, p.port, u, pw, m, events)), reader, time);
            initialQuality = new QualitySettings(QualityMode.HIGH, 60, 60, QualitySettings.Color.RGB888, true);
            profile("one", server.port(), "", AuthMode.AUTO);
            Output output = new Output();
            viewer.attach(output);
            viewer.start("one", null);
            dispatchUntil(() -> viewer.state() == SessionService.State.CONNECTED);
            int request = viewer.requestFps();
            assertEquals(60, viewer.presentationLimit());
            viewer.observeEfficiency(io.github.externalvnc.common.EfficiencyStatus.Thermal.SEVERE, false);
            assertEquals(60, viewer.presentationLimit());
            viewer.observeEfficiency(io.github.externalvnc.common.EfficiencyStatus.Thermal.SEVERE, true);
            assertEquals(30, viewer.presentationLimit());
            assertEquals(request, viewer.requestFps());
            viewer.observeEfficiency(io.github.externalvnc.common.EfficiencyStatus.Thermal.UNKNOWN, true);
            assertEquals(60, viewer.presentationLimit());
            assertEquals(request, viewer.requestFps());
            viewer.disconnect();
        }
    }

    @Test public void backgroundCloseKeepsOnePendingRetryAndRunsItOnForeground() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            ManualTime time = new ManualTime();
            SessionService viewer = createService(new RemoteSession((profile, user, pass, mode, events) ->
                    new RfbClient(profile.host, profile.port, user, pass, mode, events)), reader, time);
            profile("one", server.port(), "", AuthMode.AUTO);
            Output output = new Output();
            viewer.attach(output);
            viewer.setOutputState(FramePipelineProgress.OutputType.PAD, 1, true, false);
            long logical = viewer.start("one", null);
            try {
                dispatchUntil(() -> output.frame != null);
                long previousEpoch = output.frame.epoch;
                viewer.setForeground(false);
                server.dropClients();
                dispatchUntil(() -> viewer.state() == SessionService.State.RECONNECT_WAIT);
                time.advance(360_000);
                assertEquals(SessionService.State.RECONNECT_WAIT, viewer.state());
                assertEquals(0, viewer.transportStatus().retryAttempt());
                assertEquals(1, server.authentications.get());

                viewer.setForeground(true);
                viewer.setForeground(true);
                time.advance(0);
                dispatchUntil(() -> output.frame.epoch > previousEpoch);
                viewer.frameApplied(output.frame, 0);
                assertFalse(lifecycle.stream().anyMatch(message -> message.contains("event=FOREGROUND_RECOVERED")));
                time.advance(1);
                viewer.frameDrawn(output.frame.epoch, output.frame.generation, output.frame.sequence);
                assertEquals(2, server.authentications.get());
                assertEquals(logical, viewer.id());
                for (String event : List.of("TRANSPORT_END", "READER_RETURN", "TRANSPORT_END_ENQUEUED",
                        "TRANSPORT_END_CONSUMED", "RETRY_PLAN", "RETRY_PARKED", "RETRY_RESUMED", "RETRY_DISPATCH")) {
                    assertEquals(event, 1, lifecycle.stream().filter(message ->
                            message.contains("event=" + event + " monoNs=")).count());
                }
                assertTrue(lifecycle.stream().anyMatch(message -> message.contains("backgroundMs=360000")));
                assertTrue(lifecycle.stream().anyMatch(message -> message.contains("schedulerLateMs=0")));
                assertTrue(lifecycle.stream().anyMatch(message -> message.contains("event=TRANSPORT_END")
                        && message.contains("source=") && message.contains("foreground=false")));
                assertTrue(lifecycle.stream().anyMatch(message -> message.contains("event=FOREGROUND_RECOVERED")
                        && message.contains("backgroundMs=360000") && message.contains("mode=RECONNECT")
                        && message.contains("evidence=APPLICATION_OUTPUT_PROOF")));
            } finally {
                viewer.disconnect();
            }
        }
    }

    @Test public void outputMemoryExhaustionFailsOnceAndDoesNotScheduleAnAutomaticRetry() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            ManualTime time = new ManualTime();
            SessionService viewer = createService(new RemoteSession((profile, user, pass, mode, events) ->
                    new RfbClient(profile.host, profile.port, user, pass, mode, events)), reader, time);
            profile("one", server.port(), "", AuthMode.AUTO);
            Output output = new Output();
            viewer.attach(output);
            viewer.start("one", null);
            dispatchUntil(() -> output.frame != null);

            var oldFrame = output.frame;
            viewer.frameMemoryLimit(oldFrame, new OutOfMemoryError("loopback output budget"));
            assertEquals(SessionService.State.FAILED, viewer.state());
            assertEquals(BusinessException.Code.FRAMEBUFFER_MEMORY_LIMIT, viewer.failure().code());
            var failure = viewer.failure();
            viewer.frameMemoryLimit(oldFrame, new OutOfMemoryError("retired output"));
            time.advance(360_000);
            assertSame(failure, viewer.failure());
            assertEquals(1, server.authentications.get());
            assertEquals(0, lifecycle.stream().filter(message -> message.contains("event=RETRY_PLAN ")).count());
        }
    }

    @Test public void cancelClosesSocketWaitingForAuthenticationAndPreventsFurtherRetries() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            ManualTime time = new ManualTime();
            SessionService viewer = createService(new RemoteSession((profile, user, pass, mode, events) ->
                    new RfbClient(profile.host, profile.port, user, pass, mode, events)), reader, time);
            profile("one", server.port(), "", AuthMode.AUTO);
            Output output = new Output();
            viewer.attach(output);
            viewer.start("one", null);
            dispatchUntil(() -> output.frame != null);
            server.holdFutureGreetings();
            server.dropClients();
            dispatchUntil(() -> viewer.state() == SessionService.State.RECONNECT_WAIT);
            assertTrue(viewer.retryNow());
            assertTrue(server.greetingHeld.await(3, TimeUnit.SECONDS));
            assertEquals(SessionService.State.RECONNECTING, viewer.state());
            viewer.disconnect();
            assertTrue(server.greetingCancelled.await(3, TimeUnit.SECONDS));
            time.advance(121000);
            assertEquals(SessionService.State.DISCONNECTED, viewer.state());
            assertEquals(1, server.authentications.get());
        }
    }

    @Test public void renderRecoveryAttemptsAreBoundedAndRemainOnTheSameTransport() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop()) {
            ManualTime time = new ManualTime();
            SessionService viewer = createService(new RemoteSession((profile, user, pass, mode, events) ->
                    new RfbClient(profile.host, profile.port, user, pass, mode, events)), reader, time);
            profile("one", server.port(), "", AuthMode.AUTO);
            Output output = new Output();
            viewer.attach(output);
            viewer.start("one", null);
            try {
                dispatchUntil(() -> output.frame != null);
                long epoch = output.frame.epoch;
                assertTrue(viewer.recoverFrame());
                assertTrue(viewer.recoverFrame());
                assertFalse(viewer.recoverFrame());
                time.advance(31000);
                assertTrue(viewer.recoverFrame());
                assertEquals(epoch, viewer.transportStatus().epoch());
                assertEquals(1, server.authentications.get());
            } finally {
                viewer.disconnect();
            }
        }
    }

    @Test public void exhaustedRecoveryRejectsUntrustedDeltasButAcceptsFullValidFrameAndRestoresInputAfterApply() {
        // UT-11, UT-12, UT-28: FR-04 recovery budget exhaustion must never permanently reject valid full frames.
        AtomicReference<DesktopEvents> eventsRef = new AtomicReference<>();
        RemoteSession domain = new RemoteSession((profile, user, pass, mode, listener) -> {
            eventsRef.set(listener);
            return new io.github.externalvnc.repo.RemoteConnection() {
                @Override public void runBlocking() { }
                @Override public void setFastColor(boolean enabled) { }
                @Override public void setTargetFps(int fps) { }
                @Override public int getFramebufferWidth() { return 4; }
                @Override public int getFramebufferHeight() { return 2; }
                @Override public int getInteractionWidth() { return 4; }
                @Override public int getInteractionHeight() { return 2; }
                @Override public List<io.github.externalvnc.common.RemoteDisplay> getRemoteDisplays() {
                    return Collections.emptyList();
                }
                @Override public boolean supportsDisplaySwitch() { return false; }
                @Override public boolean supportsRemoteResize() { return false; }
                @Override public boolean selectAppleDisplay(Long id) { return false; }
                @Override public boolean requestDesktopResize(int width, int height) { return false; }
                @Override public boolean requestFullRefresh() { return true; }
                @Override public boolean requestRefresh(io.github.externalvnc.common.RefreshReason reason) { return true; }
                @Override public void setPointerViewport(int x, int y, int width, int height) { }
                @Override public io.github.externalvnc.common.InputResult sendAbsoluteMove(int x, int y) {
                    return io.github.externalvnc.common.InputResult.ACCEPTED;
                }
                @Override public io.github.externalvnc.common.InputResult sendRelativeMove(float dx, float dy) {
                    return io.github.externalvnc.common.InputResult.ACCEPTED;
                }
                @Override public io.github.externalvnc.common.InputResult setButtons(int mask) {
                    return io.github.externalvnc.common.InputResult.ACCEPTED;
                }
                @Override public io.github.externalvnc.common.InputResult click(int button) {
                    return io.github.externalvnc.common.InputResult.ACCEPTED;
                }
                @Override public io.github.externalvnc.common.InputResult scrollSteps(boolean up, int count) {
                    return io.github.externalvnc.common.InputResult.ACCEPTED;
                }
                @Override public io.github.externalvnc.common.InputResult sendKey(int keysym, boolean pressed) {
                    return io.github.externalvnc.common.InputResult.ACCEPTED;
                }
                @Override public void releaseInput() { }
                @Override public void closeAfterInput() { }
                @Override public void close() { }
            };
        });
        ManualTime time = new ManualTime();
        SessionService viewer = createService(domain, task -> {}, time);
        profile("p1", 5900, "", AuthMode.AUTO);
        Output output = new Output();
        viewer.attach(output);
        viewer.start("p1", null);
        DesktopEvents events = eventsRef.get();
        events.onConnected("Mac", 4, 2);
        while (!ui.isEmpty()) ui.remove().run();

        int[] fb = new int[8];
        Arrays.fill(fb, 0xff112233);
        events.onFrameGeneration(1L);
        events.onValidatedFrame(1L, 1L, 4, 2, null, fb);
        while (!ui.isEmpty()) ui.remove().run();
        assertNotNull(output.frame);
        viewer.frameApplied(output.frame, 1);
        viewer.focus(true);
        assertTrue(viewer.acceptsInput());

        // Exhaust automatic recovery budget (2 attempts allowed in 30s, 3rd exhausts).
        assertTrue(viewer.recoverFrame());
        assertTrue(viewer.recoverFrame());
        assertFalse(viewer.recoverFrame());
        assertTrue(viewer.isAutoRecoveryExhausted());
        assertTrue(viewer.isSuppressingUntrustedDeltas());
        assertFalse(viewer.acceptsInput());
        while (!ui.isEmpty()) ui.remove().run();
        int framesBefore = output.frames;

        // UT-12: Untrusted partial delta must be rejected while delta suppression is active.
        fb[0] = 0xff445566;
        events.onValidatedFrame(1L, 2L, 4, 2,
                Collections.singletonList(new FrameRegion(0, 0, 1, 1, new int[]{0xff445566})), fb);
        while (!ui.isEmpty()) ui.remove().run();
        assertEquals(framesBefore, output.frames);
        assertFalse(viewer.acceptsInput());

        // Stale generation full frame must still be rejected.
        events.onValidatedFrame(0L, 3L, 4, 2, null, fb);
        while (!ui.isEmpty()) ui.remove().run();
        assertEquals(framesBefore, output.frames);

        // UT-11: Valid complete frame from current epoch & generation must be accepted even when exhausted.
        Arrays.fill(fb, 0xff778899);
        events.onValidatedFrame(1L, 4L, 4, 2, null, fb);
        while (!ui.isEmpty()) ui.remove().run();
        assertEquals(framesBefore + 1, output.frames);
        assertNotNull(output.frame.pixels);
        assertEquals(0xff778899, output.frame.pixels[0]);
        // FR-04 §5.12: Input must NOT be re-enabled merely upon receiving the frame, only after frameApplied.
        assertFalse(viewer.acceptsInput());

        // UT-28: Once UI applies the full frame, gating clears, input resumes, and subsequent deltas flow.
        viewer.frameApplied(output.frame, 1);
        assertFalse(viewer.isAutoRecoveryExhausted());
        assertFalse(viewer.isSuppressingUntrustedDeltas());
        assertFalse(viewer.isRecoveryInProgress());
        assertEquals(io.github.externalvnc.common.FrameSyncState.SYNCED, viewer.frameSync());
        assertTrue(viewer.acceptsInput());

        fb[1] = 0xffaabbcc;
        events.onValidatedFrame(1L, 5L, 4, 2,
                Collections.singletonList(new FrameRegion(1, 0, 1, 1, new int[]{0xffaabbcc})), fb);
        while (!ui.isEmpty()) ui.remove().run();
        assertEquals(framesBefore + 2, output.frames);
        assertNull(output.frame.pixels);
        assertEquals(1, output.frame.regions.size());
        viewer.disconnect();
    }

    private static final class ManualTime {
        private record Job(long deadline, Runnable task) { }
        final AtomicLong nanos = new AtomicLong(1);
        private final ArrayDeque<Job> jobs = new ArrayDeque<>();

        Runnable schedule(long millis, Runnable task) {
            Job job = new Job(nanos.get() + millis * 1_000_000L, task);
            jobs.add(job);
            return () -> jobs.remove(job);
        }

        void advance(long millis) {
            nanos.addAndGet(millis * 1_000_000L);
            List<Job> due = jobs.stream().filter(job -> job.deadline <= nanos.get()).toList();
            for (Job job : due) if (jobs.remove(job)) job.task.run();
        }
    }

    @Test public void unavailableRdpDoesNotFallBackOrScheduleAReader() {
        SessionService viewer = createService(dispatched((profile, user, pass, mode, events) -> {
            throw new AssertionError("An RDP profile was sent to VNC");
        }), unused -> { throw new AssertionError("Disabled RDP scheduled a reader"); });
        profiles.put("rdp", new ConnectionProfile("rdp", "rdp", "127.0.0.1", 3389, "tester", AuthMode.AUTO,
                ConnectionMode.DIRECT, 0, 0, RemoteProtocol.RDP, ""));

        viewer.start("rdp", new ConnectionCredentials(null, null, "fixture-password"));

        assertEquals(SessionService.State.FAILED, viewer.state());
        assertEquals(BusinessException.Code.RDP_UNAVAILABLE, viewer.failure().code());
    }

    @Test public void missingExplicitCredentialsFailBeforeOpeningTransport() {
        SessionService noTransport = createService(new RemoteSession((profile, user, pass, mode, events) -> {
            throw new AssertionError("Opened transport without required credentials");
        }), reader);
        profile("mac", 5900, "", AuthMode.MAC_ACCOUNT);
        long id = noTransport.start("mac", null);
        assertEquals(id, noTransport.status().id());
        assertEquals(SessionService.State.FAILED, noTransport.state());
        BusinessException.MissingCredentials missing = noTransport.failure().missingCredentials();
        assertEquals(BusinessException.AuthPhase.PREFLIGHT, missing.phase);
        assertTrue(missing.username);
        assertTrue(missing.password);
        assertFalse(noTransport.key(97, true));
        assertEquals(1, errors.size());
    }

    @Test public void savedPasswordIsReusedAndWrongOneTimePasswordNeverOverwritesIt() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop(null, "fixture")) {
            profile("saved", server.port(), "", AuthMode.VNC_PASSWORD);
            passwords.put("saved", "fixture");
            service.start("saved", new ConnectionCredentials(null, null, "wrong"));
            dispatchUntil(() -> service.state() == SessionService.State.FAILED);
            assertEquals(BusinessException.Code.AUTH_REJECTED, service.failure().code());
            assertEquals("fixture", passwords.get("saved"));
            service.start("saved", null);
            dispatchUntil(() -> service.state() == SessionService.State.CONNECTED);
            assertEquals(1, server.authentications.get());
            assertEquals("fixture", passwords.get("saved"));
            service.disconnect();
        }
    }

    @Test public void automaticVncAuthPromptsForPasswordWithoutSavingIt() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop(null, "fixture")) {
            profile("auto", server.port(), "", AuthMode.AUTO);
            long missingAttempt = service.start("auto", null);
            dispatchUntil(() -> service.state() == SessionService.State.FAILED);
            BusinessException.MissingCredentials missing = service.failure().missingCredentials();
            assertEquals(BusinessException.AuthPhase.NEGOTIATION, missing.phase);
            assertEquals(AuthMode.VNC_PASSWORD, missing.mode);
            assertFalse(missing.username);
            assertTrue(missing.password);
            long retry = service.start("auto", new ConnectionCredentials(missing.mode, null, "fixture"));
            assertTrue(retry > missingAttempt);
            dispatchUntil(() -> service.state() == SessionService.State.CONNECTED);
            assertEquals(1, server.authentications.get());
            assertTrue(passwords.isEmpty());
            service.disconnect();
        }
    }

    @Test public void automaticMacAuthPromptsForBothFieldsAndAcceptsRetry() throws Exception {
        try (LoopbackDesktop server = new LoopbackDesktop("test-mac", "fixture-mac-pass")) {
            profile("auto", server.port(), "", AuthMode.AUTO);
            service.start("auto", null);
            dispatchUntil(() -> service.state() == SessionService.State.FAILED);
            BusinessException.MissingCredentials missing = service.failure().missingCredentials();
            assertEquals(AuthMode.MAC_ACCOUNT, missing.mode);
            assertTrue(missing.username);
            assertTrue(missing.password);
            service.start("auto", new ConnectionCredentials(missing.mode, "test-mac", "fixture-mac-pass"));
            dispatchUntil(() -> service.state() == SessionService.State.CONNECTED);
            assertEquals(1, server.authentications.get());
            assertEquals(AuthMode.AUTO, profiles.get("auto").authMode);
            assertEquals("", profiles.get("auto").username);
            assertTrue(passwords.isEmpty());
            service.disconnect();
        }
    }
}
