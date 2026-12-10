package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.FrameRefreshState;
import io.github.externalvnc.common.FrameMetadata;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.RecoveryRefreshEvent;
import io.github.externalvnc.common.RefreshReason;
import io.github.externalvnc.common.FrameRegion;
import io.github.externalvnc.common.RemoteResolution;
import io.github.externalvnc.common.ResolutionEvidence.Admission;
import java.util.List;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.TrafficExperiment;

import org.junit.Test;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.Deflater;

import static org.junit.Assert.*;

/** End-to-end RFB protocol fixture without needing macOS or an Android device. */
public class RfbClientProtocolTest {
    @Test public void rgb565DecoderPreservesPrimaryColorsAndGray() {
        assertEquals(0xffff0000, io.github.externalvnc.repo.manager.rfb.codec.PixelReader.decodeRgb565(0xf800));
        assertEquals(0xff00ff00, io.github.externalvnc.repo.manager.rfb.codec.PixelReader.decodeRgb565(0x07e0));
        assertEquals(0xff0000ff, io.github.externalvnc.repo.manager.rfb.codec.PixelReader.decodeRgb565(0x001f));
        assertEquals(0xff7b7d7b, io.github.externalvnc.repo.manager.rfb.codec.PixelReader.decodeRgb565(0x7bef));
    }

    @Test public void applePushRestartsAfterTickleAndSameSizeDisplaySwitch() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            BlockingQueue<Integer> pixels = new LinkedBlockingQueue<>();
            AtomicReference<BusinessException> failure = new AtomicReference<>();
            Future<?> serverFuture = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(4000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                    int[] encodings = initializeDesktop(in, out, true, 8, 4);
                    assertTrue(Arrays.stream(encodings).anyMatch(id -> id == 1101));
                    assertTrue(Arrays.stream(encodings).anyMatch(id -> id == 1105));
                    readAppleFullRefresh(in, 8, 4);

                    // Legacy display list, then the newer layout with the active screen's size.
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    writeRectangleHeader(out, 0, 0, 8, 4, 1101);
                    out.writeShort(8); out.writeShort(4); out.writeShort(2); out.writeShort(0);
                    for (int id : new int[]{101, 202}) {
                        out.writeInt(id); out.writeShort(4); out.writeShort(4);
                        out.writeInt(0); out.write(new byte[16]);
                    }
                    out.flush();
                    sendDisplayInfo2(out, 101, 4, 4);
                    readAppleFullRefresh(in, 4, 4);

                    // A repeated layout must not send another full request. A Tickle still
                    // renews the push subscription so the server can deliver changed pixels.
                    sendDisplayInfo2(out, 101, 4, 4);
                    out.writeByte(0x14); out.writeByte(0); out.writeShort(4);
                    out.writeShort(0); out.writeShort(4);
                    out.flush();
                    readAppleSubscription(in, 4, 4);
                    sendPixelUpdate(out, 0xf800, 4, 4);

                    assertEquals(0x0d, in.readUnsignedByte());
                    assertEquals(0, in.readUnsignedByte());
                    assertEquals(0, in.readUnsignedShort());
                    assertEquals(202, in.readInt());
                    assertFalse(readUpdateRequestIncremental(in));
                    sendDisplayInfo2(out, 202, 4, 4); // Same geometry, different screen.
                    readAppleFullRefresh(in, 4, 4);
                    sendPixelUpdate(out, 0x07e0, 4, 4);

                    readAppleFullRefresh(in, 4, 4); // Manual redraw also re-enables push.
                    sendPixelUpdate(out, 0x001f, 4, 4);
                    assertEquals(-1, in.read());
                    return null;
                }
            });
            try (RfbClient client = recordingClient(server, pixels, failure, state -> { })) {
                Future<?> clientFuture = threads.submit(client::runBlocking);
                try {
                    assertEquals(Integer.valueOf(0xffff0000), pixels.poll(6, TimeUnit.SECONDS));
                    assertTrue(client.supportsDisplaySwitch());
                    assertEquals(101, client.getRemoteDisplays().get(0).id);
                    assertTrue(client.selectAppleDisplay(202L));
                    assertEquals(Integer.valueOf(0xff00ff00), pixels.poll(6, TimeUnit.SECONDS));
                    assertEquals(4, client.getFramebufferWidth());
                    assertTrue(client.requestFullRefresh());
                    assertEquals(Integer.valueOf(0xff0000ff), pixels.poll(6, TimeUnit.SECONDS));
                } finally {
                    client.close();
                    clientFuture.get(6, TimeUnit.SECONDS);
                }
            }
            serverFuture.get(6, TimeUnit.SECONDS);
            assertNull(failure.get());
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void ownedAppleRecoverySurvivesControlAndEmptyUpdatesOnSameSocket() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            BlockingQueue<Integer> pixels = new LinkedBlockingQueue<>();
            BlockingQueue<RecoveryRefreshEvent> events = new LinkedBlockingQueue<>();
            AtomicReference<BusinessException> failure = new AtomicReference<>();
            CountDownLatch nonPixelSent = new CountDownLatch(1), allowPixels = new CountDownLatch(1);
            var identity = new OperationIdentity.SessionIdentity(7, 3);
            var pipeline = new FramePipelineProgress(3, System::nanoTime);
            Future<?> peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(6000);
                    var in = new DataInputStream(socket.getInputStream());
                    var out = new DataOutputStream(socket.getOutputStream());
                    initializeDesktop(in, out, true, 2, 2);
                    readAppleFullRefresh(in, 2, 2);
                    sendPixelUpdate(out, 0xf800, 2, 2);
                    readAppleFullRefresh(in, 2, 2);
                    out.writeByte(4); // Apple ServerAck.
                    out.writeByte(7); // Apple NOP.
                    out.writeInt(0); // Empty framebuffer update.
                    out.flush();
                    nonPixelSent.countDown();
                    assertTrue(allowPixels.await(4, TimeUnit.SECONDS));
                    sendPixelUpdate(out, 0x07e0, 2, 2);
                    assertEquals(-1, in.read()); // no duplicate full request or rearm
                    return null;
                }
            });
            try (var client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, new DesktopEvents() {
                @Override public OperationIdentity.SessionIdentity sessionIdentity() { return identity; }
                @Override public FramePipelineProgress pipelineProgress() { return pipeline; }
                @Override public void onRecoveryRefreshEvent(RecoveryRefreshEvent event) { events.offer(event); }
                @Override public void onConnected(String name, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] frame) { pixels.offer(frame[0]); }
                @Override public void onError(BusinessException error) { failure.set(error); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel level, String message) { }
            })) {
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    assertEquals(Integer.valueOf(0xffff0000), pixels.poll(4, TimeUnit.SECONDS));
                    long gen = pipeline.snapshot().generation();
                    var owner = OperationIdentity.of(7, 3, gen, 0, 0, 1,
                            OperationIdentity.OperationType.FRAME_RECOVERY_L3);
                    assertTrue(client.requestRefresh(RefreshReason.USER_REFRESH, owner));
                    var sending = events.poll(3, TimeUnit.SECONDS);
                    var flushed = events.poll(3, TimeUnit.SECONDS);
                    assertNotNull(sending);
                    assertNotNull(flushed);
                    assertEquals(owner, sending.identity());
                    assertEquals(owner, flushed.identity());
                    assertEquals(RecoveryRefreshEvent.Phase.SENDING, sending.phase());
                    assertEquals(RecoveryRefreshEvent.Phase.FLUSHED, flushed.phase());
                    assertTrue(flushed.appleResubscribed());
                    assertTrue(nonPixelSent.await(2, TimeUnit.SECONDS));
                    assertNull(pixels.poll(250, TimeUnit.MILLISECONDS));
                    assertNull(events.poll(100, TimeUnit.MILLISECONDS));
                    assertTrue(client.requestRefresh(RefreshReason.USER_REFRESH, owner)); // coalesced
                    allowPixels.countDown();
                    assertEquals(Integer.valueOf(0xff00ff00), pixels.poll(4, TimeUnit.SECONDS));
                    assertNull(failure.get());
                } finally {
                    allowPixels.countDown();
                    client.close();
                    run.get(4, TimeUnit.SECONDS);
                }
            }
            peer.get(4, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void manualRefreshResumesAfterACompatibleEmptyUpdateWithoutDisconnecting() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            BlockingQueue<Integer> pixels = new LinkedBlockingQueue<>();
            BlockingQueue<FrameRefreshState> states = new LinkedBlockingQueue<>();
            CountDownLatch incremental = new CountDownLatch(1), resumed = new CountDownLatch(1);
            AtomicReference<BusinessException> failure = new AtomicReference<>();
            Future<?> serverFuture = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3000);
                    var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                    initializeDesktop(in, out, false, 2, 2);
                    assertFalse(readUpdateRequestIncremental(in));
                    sendPixelUpdate(out, 0xf800, 2, 2);
                    assertTrue(readUpdateRequestIncremental(in));
                    incremental.countDown();
                    assertFalse(readUpdateRequestIncremental(in));
                    out.writeInt(0); // Peer coalesced the incremental and full request.
                    out.flush();
                    assertTrue(readUpdateRequestIncremental(in));
                    sendPixelUpdate(out, 0x07e0, 2, 2);
                    assertTrue(readUpdateRequestIncremental(in));
                    resumed.countDown();
                    assertEquals(-1, in.read());
                    return null;
                }
            });
            try (RfbClient client = recordingClient(server, pixels, failure, states::offer)) {
                Future<?> clientFuture = threads.submit(client::runBlocking);
                try {
                    assertEquals(Integer.valueOf(0xffff0000), pixels.poll(3, TimeUnit.SECONDS));
                    assertTrue(incremental.await(2, TimeUnit.SECONDS));
                    assertTrue(client.requestFullRefresh());
                    assertEquals(FrameRefreshState.REFRESHING, states.poll(2, TimeUnit.SECONDS));
                    assertEquals(Integer.valueOf(0xff00ff00), pixels.poll(3, TimeUnit.SECONDS));
                    assertEquals(FrameRefreshState.CURRENT, states.poll(2, TimeUnit.SECONDS));
                    assertTrue(resumed.await(2, TimeUnit.SECONDS));
                } finally {
                    client.close();
                    clientFuture.get(3, TimeUnit.SECONDS);
                }
            }
            serverFuture.get(3, TimeUnit.SECONDS);
            assertNull(failure.get());
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void fiveSecondPeerWritePauseAfterInputRecoversOnTheSameSocket() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0)) {
            BlockingQueue<Integer> pixels = new LinkedBlockingQueue<>();
            CountDownLatch incremental = new CountDownLatch(1), finished = new CountDownLatch(1);
            var failure = new AtomicReference<BusinessException>();
            Future<?> peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(12000);
                    var in = new DataInputStream(socket.getInputStream());
                    var out = new DataOutputStream(socket.getOutputStream());
                    initializeDesktop(in, out, false, 2, 2);
                    assertFalse(readUpdateRequestIncremental(in));
                    sendPixelUpdate(out, 0xf800, 2, 2);
                    assertTrue(readUpdateRequestIncremental(in));
                    incremental.countDown();
                    assertKey(in, 0xff09, true);
                    assertKey(in, 0xff09, false);
                    Thread.sleep(5_000L);
                    sendPixelUpdate(out, 0x07e0, 2, 2);
                    finished.await(3, TimeUnit.SECONDS);
                    return null;
                }
            });
            try (RfbClient client = recordingClient(server, pixels, failure, ignored -> {})) {
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    assertEquals(Integer.valueOf(0xffff0000), pixels.poll(4, TimeUnit.SECONDS));
                    assertTrue(incremental.await(2, TimeUnit.SECONDS));
                    assertTrue(client.sendKey(0xff09, true).accepted());
                    assertTrue(client.sendKey(0xff09, false).accepted());
                    assertEquals(Integer.valueOf(0xff00ff00), pixels.poll(8, TimeUnit.SECONDS));
                    assertNull(failure.get());
                } finally {
                    client.close();
                    finished.countDown();
                    run.get(3, TimeUnit.SECONDS);
                }
            }
            peer.get(3, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void blackHoleAfterManualProbeClosesSocketAndReportsTransportStall() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            BlockingQueue<Integer> pixels = new LinkedBlockingQueue<>();
            CountDownLatch incremental = new CountDownLatch(1), probe = new CountDownLatch(1);
            AtomicReference<BusinessException> failure = new AtomicReference<>();
            Future<Long> peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(20000);
                    var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                    initializeDesktop(in, out, false, 2, 2);
                    assertFalse(readUpdateRequestIncremental(in));
                    sendPixelUpdate(out, 0xf800, 2, 2);
                    assertTrue(readUpdateRequestIncremental(in));
                    incremental.countDown();
                    assertFalse(readUpdateRequestIncremental(in));
                    long sent = System.nanoTime();
                    probe.countDown();
                    assertEquals(-1, in.read());
                    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent);
                }
            });
            try (RfbClient client = recordingClient(server, pixels, failure, state -> {})) {
                Future<?> run = threads.submit(client::runBlocking);
                assertEquals(Integer.valueOf(0xffff0000), pixels.poll(3, TimeUnit.SECONDS));
                assertTrue(incremental.await(2, TimeUnit.SECONDS));
                assertTrue(client.requestFullRefresh());
                assertTrue(probe.await(2, TimeUnit.SECONDS));
                long elapsed = peer.get(18, TimeUnit.SECONDS);
                run.get(2, TimeUnit.SECONDS);
                assertTrue("Probe timeout after " + elapsed + " ms", elapsed >= 14900 && elapsed <= 17000);
                assertEquals(BusinessException.Code.TRANSPORT_STALLED, failure.get().code());
            }
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void saturatedQueueReleasesReservedSlotAndCancelsActualBlockedWrite() throws Exception {
        ExecutorService readers = Executors.newSingleThreadExecutor();
        CountDownLatch writeStarted = new CountDownLatch(1), socketClosed = new CountDownLatch(1);
        AtomicReference<BusinessException> failure = new AtomicReference<>();
        CountDownLatch seed = new CountDownLatch(1);
        try (var server = new io.github.externalvnc.fixture.LoopbackDesktop()) {
            TcpDialer dial = new TcpDialer(new TcpDialer.NetworkAccess() {
                @Override public InetAddress[] resolve(String host) throws IOException {
                    return InetAddress.getAllByName(host);
                }
                @Override public Socket openSocket(InetAddress address) {
                    return new Socket() {
                        @Override public OutputStream getOutputStream() throws IOException {
                            OutputStream delegate = super.getOutputStream();
                            return new OutputStream() {
                                @Override public void write(int value) throws IOException { delegate.write(value); }
                                @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                                    if (bytes[offset] == 4) {
                                        writeStarted.countDown();
                                        try {
                                            if (!socketClosed.await(3, TimeUnit.SECONDS))
                                                throw new IOException("Close did not unblock the writer");
                                        } catch (InterruptedException cancelled) {
                                            Thread.currentThread().interrupt();
                                        }
                                        throw new SocketException("Socket closed");
                                    }
                                    delegate.write(bytes, offset, length);
                                }
                            };
                        }
                        @Override public void close() throws IOException {
                            try { super.close(); }
                            finally { socketClosed.countDown(); }
                        }
                    };
                }
            });
            try (RfbClient client = new RfbClient("127.0.0.1", server.port(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public void onConnected(String name, int w, int h) { }
                        @Override public void onFrame(int w, int h, int[] frame) { seed.countDown(); }
                        @Override public void onError(BusinessException error) { failure.set(error); }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel level, String message) { }
                    }, dial)) {
                Future<?> reader = readers.submit(client::runBlocking);
                assertTrue(seed.await(3, TimeUnit.SECONDS));
                assertTrue(client.sendKey(97, true).accepted());
                assertTrue(writeStarted.await(2, TimeUnit.SECONDS));
                // A normal press eventually consumes the normal capacity. A release can still fit.
                for (int i = 0; i < 110; i++) assertTrue(client.sendKey(98, true).accepted());
                assertTrue(client.sendKey(97, false).accepted());
                var result = client.sendKey(97, true);
                if (result.accepted()) result = client.sendKey(97, true);
                assertEquals(io.github.externalvnc.common.InputResult.REJECTED, result);
                assertTrue(socketClosed.await(2, TimeUnit.SECONDS));
                reader.get(2, TimeUnit.SECONDS);
                assertEquals(BusinessException.Code.INPUT_BACKLOG, failure.get().code());
                assertTrue(server.input.isEmpty());
            }
        } finally {
            readers.shutdownNow();
        }
    }

    @Test public void fragmentedGenerationIgnoresOldPixelsAndDefersRefreshAtMessageBoundary() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch partialMessage = new CountDownLatch(1);
            CountDownLatch finishMessage = new CountDownLatch(1);
            CountDownLatch noSeedYet = new CountDownLatch(1);
            BlockingQueue<int[]> pixels = new LinkedBlockingQueue<>();
            AtomicReference<BusinessException> failure = new AtomicReference<>();
            Future<?> peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2500);
                    var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                    initializeDesktop(in, out, false, 2, 2);
                    assertFalse(readUpdateRequestIncremental(in));
                    out.writeByte(0); out.writeByte(0); out.writeShort(3);
                    writeRectangleHeader(out, 0, 0, 2, 2, 0);
                    for (int i = 0; i < 4; i++) out.writeShort(0x00f8);
                    writeRectangleHeader(out, 0, 0, 3, 1, -223);
                    writeRectangleHeader(out, 1, 0, 2, 1, 1); // CopyRect source has no new pixels.
                    out.flush();
                    partialMessage.countDown();
                    assertTrue(finishMessage.await(2, TimeUnit.SECONDS));
                    out.writeShort(0); out.writeShort(0); out.flush();
                    assertFalse(readUpdateRequestIncremental(in)); // Layout repaint coalesced with user intent.
                    assertTrue(pixels.isEmpty());
                    noSeedYet.countDown();

                    // A complete paint is composed in successive messages.
                    sendPixelUpdate(out, 0x07e0, 2, 1);
                    assertTrue(readUpdateRequestIncremental(in));
                    assertTrue(pixels.isEmpty());
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    writeRectangleHeader(out, 2, 0, 1, 1, 0);
                    out.writeShort(0x1f00); out.flush();
                    while (in.read() != -1) { }
                    return null;
                }
            });
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String name, int w, int h) { }
                @Override public void onFrame(int w, int h, int[] frame) { pixels.add(frame.clone()); }
                @Override public void onError(BusinessException error) { failure.set(error); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel level, String message) { }
            })) {
                Future<?> run = threads.submit(client::runBlocking);
                try {
                    assertTrue(partialMessage.await(2, TimeUnit.SECONDS));
                    assertTrue(client.requestFullRefresh());
                    finishMessage.countDown();
                    assertTrue(noSeedYet.await(2, TimeUnit.SECONDS));
                    assertArrayEquals(new int[]{0xff00ff00, 0xff00ff00, 0xff0000ff},
                            pixels.poll(2, TimeUnit.SECONDS));
                } finally {
                    client.close();
                    run.get(3, TimeUnit.SECONDS);
                }
            }
            peer.get(3, TimeUnit.SECONDS);
            assertNull(failure.get());
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void standardResizePreservesFlagsAndRequiresNewAppliedBaselineAfterRefusal() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch connected = new CountDownLatch(1), advertise = new CountDownLatch(1);
            CountDownLatch capability = new CountDownLatch(1);
            BlockingQueue<RemoteResolution.Phase> phases = new LinkedBlockingQueue<>();
            BlockingQueue<FrameMetadata> frames = new LinkedBlockingQueue<>();
            Future<?> serverFuture = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(8000);
                    var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                    initializeDesktop(in, out, false, 4, 4);
                    assertFalse(readUpdateRequestIncremental(in));
                    assertTrue(advertise.await(5, TimeUnit.SECONDS));

                    out.writeInt(1);
                    writeExtendedLayout(out, 0, 4, 4);
                    out.flush();
                    readDesktopSizeRequest(in, 1920, 1080);
                    out.writeInt(1);
                    writeRectangleHeader(out, 1, 1, 0, 0, -308);
                    out.writeInt(0); // Failed response includes the framing but need not describe a layout.
                    out.flush();

                    readDesktopSizeRequest(in, 8, 6);
                    sendResizedPixels(out, 8, 6);
                    readDesktopSizeRequest(in, 4, 4);
                    sendResizedPixels(out, 4, 4);
                    while (in.read() != -1) { }
                    return null;
                }
            });
            var error = new AtomicReference<BusinessException>();
            var owner = new AtomicReference<RfbClient>();
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public void onConnected(String name, int w, int h) { connected.countDown(); }
                        @Override public void onFrame(int w, int h, int[] pixels) { }
                        @Override public void onValidatedFrame(FrameMetadata frame, int w, int h,
                                                               List<FrameRegion> patches, int[] pixels, boolean owned) {
                            assertEquals(0xffffffff, pixels[0]);
                            frames.add(frame);
                        }
                        @Override public void onError(BusinessException errorValue) { error.set(errorValue); }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel level, String message) { }
                        @Override public void onResizeCapabilityChanged(boolean supported) {
                            if (supported) capability.countDown();
                        }
                        @Override public void onResolutionChanged() { phases.add(owner.get().resolution().phase()); }
                    }, new TcpDialer(null), experiment -> experiment == TrafficExperiment.REMOTE_RESOLUTION)) {
                owner.set(client);
                Future<?> clientFuture = threads.submit(client::runBlocking);
                try {
                    assertTrue(connected.await(5, TimeUnit.SECONDS));
                    assertFalse(client.supportsRemoteResize());
                    assertFalse(client.requestDesktopResize(1920, 1080));
                    advertise.countDown();
                    assertTrue(capability.await(5, TimeUnit.SECONDS));
                    assertTrue(client.requestDesktopResize(1920, 1080));
                    awaitResolution(phases, RemoteResolution.Phase.REJECTED);
                    assertEquals(4, client.getFramebufferWidth());
                    assertTrue(client.requestDesktopResize(8, 6));
                    var approved = frames.poll(5, TimeUnit.SECONDS);
                    assertNotNull(approved);
                    assertEquals(8, client.getFramebufferWidth());
                    assertEquals(6, client.getFramebufferHeight());
                    assertEquals(RemoteResolution.Phase.WAITING_BASELINE, client.resolution().phase());
                    client.resolutionFrameApplied(approved.frameGeneration() - 1, 8, 6);
                    assertEquals(RemoteResolution.Phase.WAITING_BASELINE, client.resolution().phase());
                    client.resolutionFrameApplied(approved.frameGeneration(), 8, 6);
                    awaitResolution(phases, RemoteResolution.Phase.EFFECTIVE);
                    assertTrue(client.restoreDesktopResolution());
                    var restored = frames.poll(5, TimeUnit.SECONDS);
                    assertNotNull(restored);
                    assertTrue(restored.frameGeneration() > approved.frameGeneration());
                    client.resolutionFrameApplied(restored.frameGeneration(), 4, 4);
                    awaitResolution(phases, RemoteResolution.Phase.EFFECTIVE);
                    assertEquals(4, client.getFramebufferWidth());
                    assertFalse(client.restoreDesktopResolution());
                    assertNull(error.get());
                } finally {
                    client.close();
                    clientFuture.get(5, TimeUnit.SECONDS);
                }
            }
            serverFuture.get(5, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void standardResizeProbeRequiresTheDiagnosticBuildEvenWithIdenticalAppleLayout() throws Exception {
        exerciseDiagnosticResize(false);
        exerciseDiagnosticResize(true);
    }

    private static void exerciseDiagnosticResize(boolean diagnostic) throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            BlockingQueue<RemoteResolution.Phase> phases = new LinkedBlockingQueue<>();
            BlockingQueue<FrameMetadata> frames = new LinkedBlockingQueue<>();
            var layoutSeen = new CountDownLatch(1);
            var owner = new AtomicReference<RfbClient>();
            var failure = new AtomicReference<BusinessException>();
            Future<?> peer = threads.submit(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(8_000);
                    var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                    initializeDesktop(in, out, true, 4, 4);
                    readAppleFullRefresh(in, 4, 4);
                    out.writeInt(1);
                    writeExtendedLayout(out, 0, 4, 4);
                    out.flush();
                    if (diagnostic) {
                        readDesktopSizeRequest(in, 8, 6);
                        sendResizedPixels(out, 8, 6);
                        readDesktopSizeRequest(in, 4, 4);
                        sendResizedPixels(out, 4, 4);
                    }
                    for (int packet; (packet = in.read()) != -1;) {
                        assertTrue(packet == 3 || packet == 0x09);
                        in.skipNBytes(packet == 3 ? 9 : 15);
                    }
                }
                return null;
            });
            try (RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO,
                    new DesktopEvents() {
                        @Override public void onConnected(String name, int w, int h) { }
                        @Override public void onFrame(int w, int h, int[] pixels) { }
                        @Override public void onValidatedFrame(FrameMetadata frame, int w, int h,
                                                               List<FrameRegion> patches, int[] pixels, boolean owned) {
                            frames.add(frame);
                        }
                        @Override public void onError(BusinessException problem) { failure.set(problem); }
                        @Override public void onDisconnected() { }
                        @Override public void onDiagnostic(LogLevel level, String message) { }
                        @Override public void onResolutionChanged() {
                            var evidence = owner.get().resolutionEvidence();
                            if (evidence.extendedObserved()) layoutSeen.countDown();
                            phases.add(evidence.transaction().phase());
                        }
                    }, new TcpDialer(null), experiment -> false, diagnostic)) {
                owner.set(client);
                Future<?> running = threads.submit(client::runBlocking);
                try {
                    assertTrue(layoutSeen.await(5, TimeUnit.SECONDS));
                    var evidence = client.resolutionEvidence();
                    assertTrue(evidence.apple());
                    assertFalse(client.supportsRemoteResize());
                    assertFalse(client.requestDesktopResize(8, 6));
                    assertEquals(diagnostic ? Admission.READY : Admission.RELEASE_UNVERIFIED, evidence.admission());
                    assertEquals(diagnostic, client.requestResolutionProbe(evidence, new RemoteResolution.Size(8, 6)));
                    if (diagnostic) {
                        var resized = frames.poll(5, TimeUnit.SECONDS);
                        assertNotNull(resized);
                        assertFalse(client.restoreResolutionProbe(evidence));
                        client.resolutionFrameApplied(resized.frameGeneration(), 8, 6);
                        awaitResolution(phases, RemoteResolution.Phase.EFFECTIVE);
                        assertTrue(client.restoreResolutionProbe(client.resolutionEvidence()));
                        var restored = frames.poll(5, TimeUnit.SECONDS);
                        assertNotNull(restored);
                        client.resolutionFrameApplied(restored.frameGeneration(), 4, 4);
                        awaitResolution(phases, RemoteResolution.Phase.EFFECTIVE);
                        assertFalse(client.resolution().canRestore());
                        assertEquals(4, client.getFramebufferWidth());
                    }
                    assertNull(failure.get());
                } finally {
                    client.close();
                    running.get(5, TimeUnit.SECONDS);
                }
            }
            peer.get(5, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    private static void readDesktopSizeRequest(DataInputStream in, int width, int height) throws Exception {
        int type;
        while ((type = in.readUnsignedByte()) == 3 || type == 0x09) in.skipNBytes(type == 3 ? 9 : 15);
        assertEquals(251, type);
        assertEquals(0, in.readUnsignedByte());
        assertEquals(width, in.readUnsignedShort());
        assertEquals(height, in.readUnsignedShort());
        assertEquals(1, in.readUnsignedByte());
        assertEquals(0, in.readUnsignedByte());
        assertEquals(23, in.readInt());
        assertEquals(0, in.readUnsignedShort());
        assertEquals(0, in.readUnsignedShort());
        assertEquals(width, in.readUnsignedShort());
        assertEquals(height, in.readUnsignedShort());
        assertEquals(17, in.readInt());
    }

    private static void writeExtendedLayout(DataOutputStream out, int reason, int width, int height) throws Exception {
        writeRectangleHeader(out, reason, 0, width, height, -308);
        out.writeByte(1); out.write(new byte[3]);
        out.writeInt(23);
        out.writeShort(0); out.writeShort(0); out.writeShort(width); out.writeShort(height);
        out.writeInt(17);
    }

    private static void sendResizedPixels(DataOutputStream out, int width, int height) throws Exception {
        out.writeInt(2);
        writeExtendedLayout(out, 1, width, height);
        writeRectangleHeader(out, 0, 0, width, height, 0);
        for (int i = 0; i < width * height; i++) out.writeShort(0xffff);
        out.flush();
    }

    private static void awaitResolution(BlockingQueue<RemoteResolution.Phase> phases,
                                        RemoteResolution.Phase expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (phases.poll(100, TimeUnit.MILLISECONDS) == expected) return;
        }
        fail("Timed out waiting for " + expected);
    }

    @Test public void desktopSizeCausesFullRefreshAndRawPixelsReachListener() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch nextUpdateRequested = new CountDownLatch(1);
            CountDownLatch inputEventsSeen = new CountDownLatch(1);
            Future<?> serverFuture = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(10000);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                    out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    byte[] version = new byte[12];
                    in.readFully(version);
                    assertEquals("RFB 003.008\n", new String(version, StandardCharsets.US_ASCII));

                    out.writeByte(1); // one security type
                    out.writeByte(1); // None
                    out.flush();
                    assertEquals(1, in.readUnsignedByte());
                    out.writeInt(0); // SecurityResult success
                    out.flush();
                    assertEquals(1, in.readUnsignedByte()); // ClientInit shared

                    out.writeShort(2); out.writeShort(2); // original dimensions
                    out.write(new byte[16]); // pixel format (client requests its own)
                    byte[] name = "mock-vnc".getBytes(StandardCharsets.UTF_8);
                    out.writeInt(name.length);
                    out.write(name);
                    out.flush();

                    byte[] pixelFormatRequest = new byte[20];
                    in.readFully(pixelFormatRequest);
                    assertEquals(0, pixelFormatRequest[0]);
                    byte[] encodingRequest = new byte[24];
                    in.readFully(encodingRequest);
                    assertEquals(2, encodingRequest[0]);
                    assertEquals(5, encodingRequest[3]);
                    assertFalse(readUpdateRequestIncremental(in)); // initial full repaint

                    // Server only advertises new dimensions. This must not be treated
                    // as a complete frame, and the next request must be non-incremental.
                    out.writeByte(0); out.writeByte(0); out.writeShort(1);
                    writeRectangleHeader(out, 0, 0, 3, 2, -223);
                    out.flush();
                    assertFalse(readUpdateRequestIncremental(in));

                    out.writeByte(0); out.writeByte(0); out.writeShort(2);
                    writeRectangleHeader(out, 0, 0, 3, 1, 0); // Raw fallback
                    for (int i = 0; i < 3; i++) {
                        out.writeByte(0x33 + i); // blue
                        out.writeByte(0x22);     // green
                        out.writeByte(0x11);     // red
                        out.writeByte(0);        // padding
                    }
                    writeRectangleHeader(out, 0, 1, 3, 1, 6); // preferred zlib encoding
                    byte[] rawBottomRow = new byte[12];
                    for (int i = 0; i < 3; i++) {
                        rawBottomRow[4 * i] = (byte) (0x36 + i);
                        rawBottomRow[4 * i + 1] = 0x22;
                        rawBottomRow[4 * i + 2] = 0x11;
                    }
                    Deflater deflater = new Deflater(Deflater.BEST_SPEED);
                    deflater.setInput(rawBottomRow);
                    byte[] compressed = new byte[128];
                    int compressedBytes = deflater.deflate(compressed, 0, compressed.length,
                            Deflater.SYNC_FLUSH);
                    out.writeInt(compressedBytes);
                    out.write(compressed, 0, compressedBytes);
                    deflater.end();
                    out.flush();
                    assertTrue(readUpdateRequestIncremental(in)); // next frame can be incremental
                    nextUpdateRequested.countDown();
                    assertPointer(in, 0, 2, 1); // coalesced mouse movement
                    assertPointer(in, 1, 2, 1); // button down
                    assertPointer(in, 0, 2, 1); // button up
                    assertEquals(4, in.readUnsignedByte()); // KeyEvent
                    assertEquals(1, in.readUnsignedByte());
                    assertEquals(0, in.readUnsignedShort());
                    assertEquals(0x0061, in.readInt());
                    assertFalse(readUpdateRequestIncremental(in)); // manual refresh
                    inputEventsSeen.countDown();
                    assertEquals(-1, in.read()); // wait until the client closes deliberately
                    return null;
                }
            });

            CountDownLatch frameReceived = new CountDownLatch(1);
            AtomicReference<int[]> received = new AtomicReference<>();
            AtomicReference<String> failure = new AtomicReference<>();
            RfbClient client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "",
                    AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String desktop, int width, int height) {
                    assertEquals("mock-vnc", desktop);
                }
                @Override public void onFrame(int width, int height, int[] pixels) {
                    assertEquals(3, width);
                    assertEquals(2, height);
                    received.set(Arrays.copyOf(pixels, pixels.length));
                    frameReceived.countDown();
                }
                @Override public void onError(BusinessException errorValue) { failure.set(errorValue.getMessage()); }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel level, String message) { }
            });
            client.setFastColor(false); // This mock deliberately sends 32bpp Raw and zlib pixels.
            Future<?> clientFuture = threads.submit(client::runBlocking);
            try {
                assertTrue("RFB frame was not received", frameReceived.await(10, TimeUnit.SECONDS));
                int[] image = received.get();
                assertNotNull(image);
                assertEquals(6, image.length);
                assertEquals(0xff112233, image[0]);
                assertEquals(0xff112238, image[5]);
                assertTrue("Next framebuffer request was not observed",
                        nextUpdateRequested.await(10, TimeUnit.SECONDS));
                client.sendRelativeMove(1, 0);
                client.click(1);
                client.sendKey(0x0061, true);
                assertTrue("Manual refresh must be queued", client.requestFullRefresh());
                assertTrue("Async pointer, key and refresh messages were not delivered",
                        inputEventsSeen.await(10, TimeUnit.SECONDS));
            } finally {
                client.close();
                clientFuture.get(10, TimeUnit.SECONDS);
            }
            serverFuture.get(10, TimeUnit.SECONDS);
            assertNull(failure.get());
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void idleRemoteCursorPositionReconcilesWithoutPublishingAPixelFrame() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0)) {
            CountDownLatch initialized = new CountDownLatch(1), changed = new CountDownLatch(1), seen = new CountDownLatch(1);
            AtomicInteger pixelFrames = new AtomicInteger();
            Future<?> peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var in = new DataInputStream(socket.getInputStream());
                    var out = new DataOutputStream(socket.getOutputStream());
                    initializeDesktop(in, out, false, 8, 4);
                    assertFalse(readUpdateRequestIncremental(in));
                    sendPixelUpdate(out, 0xf800, 8, 4);
                    assertTrue(readUpdateRequestIncremental(in));
                    initialized.countDown();
                    out.writeInt(1);
                    writeRectangleHeader(out, 5, 1, 0, 0, -232);
                    out.flush();
                    int type = in.readUnsignedByte();
                    if (type == 3) {
                        in.skipNBytes(9);
                        type = in.readUnsignedByte();
                    }
                    assertEquals(5, type);
                    assertEquals(0, in.readUnsignedByte());
                    assertEquals(6, in.readUnsignedShort());
                    assertEquals(1, in.readUnsignedShort());
                    seen.countDown();
                    return null;
                }
            });
            var client = new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, new DesktopEvents() {
                @Override public void onConnected(String name, int width, int height) { }
                @Override public void onFrame(int w, int h, int[] frame) { pixelFrames.incrementAndGet(); }
                @Override public void onError(BusinessException error) { }
                @Override public void onDisconnected() { }
                @Override public void onDiagnostic(LogLevel level, String message) { }
                @Override public void onPointerMoved(int x, int y, int w, int h) {
                    if (x == 5 && y == 1) changed.countDown();
                }
            });
            Future<?> run = threads.submit(client::runBlocking);
            try {
                assertTrue(initialized.await(5, TimeUnit.SECONDS));
                assertTrue(changed.await(5, TimeUnit.SECONDS));
                assertTrue(client.sendRelativeMove(1, 0).accepted());
                assertTrue(seen.await(5, TimeUnit.SECONDS));
                assertEquals(1, pixelFrames.get());
            } finally {
                client.close();
                run.get(5, TimeUnit.SECONDS);
            }
            peer.get(5, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test public void largeWheelRespectsDragAndModifierOrderOnTheWire() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (ServerSocket server = new ServerSocket(0)) {
            CountDownLatch initialized = new CountDownLatch(1), verified = new CountDownLatch(1);
            Future<?> peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var in = new DataInputStream(socket.getInputStream());
                    var out = new DataOutputStream(socket.getOutputStream());
                    initializeDesktop(in, out, false, 12, 8);
                    assertFalse(readUpdateRequestIncremental(in));
                    initialized.countDown();
                    assertPointer(in, 0, 10, 6);
                    assertPointer(in, 1, 10, 6);
                    assertKey(in, 0xffe7, true);
                    for (int step = 0; step < 35; step++) {
                        assertPointer(in, 9, 10, 6);
                        assertPointer(in, 1, 10, 6);
                    }
                    assertKey(in, 0xff09, true);
                    assertKey(in, 0xff09, true);
                    assertKey(in, 0xff09, false);
                    assertKey(in, 0xffe7, false);
                    assertPointer(in, 0, 10, 6);
                    verified.countDown();
                    assertEquals(-1, in.read());
                    return null;
                }
            });
            RfbClient client = recordingClient(server, new LinkedBlockingQueue<>(), new AtomicReference<>(), ignored -> {});
            Future<?> run = threads.submit(client::runBlocking);
            try {
                assertTrue(initialized.await(5, TimeUnit.SECONDS));
                assertTrue(client.sendAbsoluteMove(10, 6).accepted());
                assertTrue(client.setButtons(1).accepted());
                assertTrue(client.sendKey(0xffe7, true).accepted());
                assertTrue(client.scrollSteps(true, 35).accepted());
                assertTrue(client.sendKey(0xff09, true).accepted());
                assertTrue(client.sendKey(0xff09, true).accepted());
                assertTrue(client.sendKey(0xff09, false).accepted());
                assertTrue(client.sendKey(0xffe7, false).accepted());
                assertTrue(client.setButtons(0).accepted());
                assertTrue(verified.await(5, TimeUnit.SECONDS));
            } finally {
                client.close();
                run.get(5, TimeUnit.SECONDS);
            }
            peer.get(5, TimeUnit.SECONDS);
        } finally {
            threads.shutdownNow();
        }
    }

    private static void assertKey(DataInputStream in, int key, boolean down) throws IOException {
        assertEquals(4, in.readUnsignedByte());
        assertEquals(down ? 1 : 0, in.readUnsignedByte());
        assertEquals(0, in.readUnsignedShort());
        assertEquals(key, in.readInt());
    }

    private static RfbClient recordingClient(ServerSocket server, BlockingQueue<Integer> pixels,
                                             AtomicReference<BusinessException> failure,
                                             Consumer<FrameRefreshState> refreshState) {
        return new RfbClient("127.0.0.1", server.getLocalPort(), "", "", AuthMode.AUTO, new DesktopEvents() {
            @Override public void onConnected(String name, int w, int h) { }
            @Override public void onFrame(int w, int h, int[] frame) { pixels.offer(frame[0]); }
            @Override public void onFrameRefreshState(FrameRefreshState state) { refreshState.accept(state); }
            @Override public void onError(BusinessException error) { failure.set(error); }
            @Override public void onDisconnected() { }
            @Override public void onDiagnostic(LogLevel level, String message) { }
        });
    }

    private static int[] initializeDesktop(DataInputStream in, DataOutputStream out,
                                           boolean apple, int width, int height) throws Exception {
        out.writeBytes(apple ? "RFB 003.889\n" : "RFB 003.008\n");
        out.flush();
        byte[] greeting = new byte[12];
        in.readFully(greeting);
        assertEquals("RFB 003.008\n", new String(greeting, StandardCharsets.US_ASCII));
        out.writeByte(1); out.writeByte(1); out.flush();
        assertEquals(1, in.readUnsignedByte());
        out.writeInt(0); out.flush();
        assertEquals(1, in.readUnsignedByte());
        out.writeShort(width); out.writeShort(height); out.write(new byte[16]);
        out.writeInt(3); out.writeBytes("Mac"); out.flush();
        byte[] pixelFormat = new byte[20];
        in.readFully(pixelFormat);
        assertEquals(0, pixelFormat[0]);
        assertEquals(2, in.readUnsignedByte());
        assertEquals(0, in.readUnsignedByte());
        int[] encodings = new int[in.readUnsignedShort()];
        for (int i = 0; i < encodings.length; i++) encodings[i] = in.readInt();
        return encodings;
    }

    private static void sendDisplayInfo2(DataOutputStream out, int activeId, int width, int height)
            throws Exception {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectangleHeader(out, 0, 0, width, height, 1105);
        out.writeShort(20 + 2 * 56);
        out.writeShort(1); out.writeShort(width); out.writeShort(height);
        out.writeShort(width); out.writeShort(height);
        out.writeInt(activeId); out.writeInt(0); out.writeShort(2);
        for (int n = 0; n < 2; n++) {
            out.writeDouble(1); out.writeDouble(1);
            out.writeInt(n == 0 ? 101 : 202);
            for (int geometry = 0; geometry < 2; geometry++) {
                out.writeShort(0); out.writeShort(4 * n);
                out.writeShort(4); out.writeShort(4 * (n + 1));
            }
            out.writeInt(n == 0 ? 1 : 0);
            out.write(new byte[16]);
        }
        out.flush();
    }

    private static void sendPixelUpdate(DataOutputStream out, int color565, int width, int height) throws Exception {
        out.writeByte(0); out.writeByte(0); out.writeShort(1);
        writeRectangleHeader(out, 0, 0, width, height, 0);
        for (int i = 0; i < width * height; i++) {
            out.writeByte(color565);
            out.writeByte(color565 >>> 8);
        }
        out.flush();
    }

    private static void readAppleFullRefresh(DataInputStream in, int width, int height) throws Exception {
        assertEquals(3, in.readUnsignedByte());
        assertEquals(0, in.readUnsignedByte());
        readUpdateRegion(in, width, height);
        readAppleSubscription(in, width, height);
    }

    private static void readAppleSubscription(DataInputStream in, int width, int height) throws Exception {
        assertEquals(0x09, in.readUnsignedByte());
        assertEquals(0, in.readUnsignedByte());
        assertEquals(1, in.readUnsignedShort());
        assertEquals(0, in.readInt());
        readUpdateRegion(in, width, height);
    }

    private static void readUpdateRegion(DataInputStream in, int width, int height) throws Exception {
        assertEquals(0, in.readUnsignedShort());
        assertEquals(0, in.readUnsignedShort());
        assertEquals(width, in.readUnsignedShort());
        assertEquals(height, in.readUnsignedShort());
    }

    private static void writeRectangleHeader(DataOutputStream out,
                                             int x, int y, int width, int height, int encoding) throws Exception {
        out.writeShort(x); out.writeShort(y); out.writeShort(width); out.writeShort(height);
        out.writeInt(encoding);
    }

    private static boolean readUpdateRequestIncremental(DataInputStream in) throws Exception {
        byte[] request = new byte[10];
        in.readFully(request);
        assertEquals(3, request[0]);
        return request[1] != 0;
    }

    private static void assertPointer(DataInputStream in, int buttons, int x, int y) throws Exception {
        assertEquals(5, in.readUnsignedByte());
        assertEquals(buttons, in.readUnsignedByte());
        assertEquals(x, in.readUnsignedShort());
        assertEquals(y, in.readUnsignedShort());
    }
}
