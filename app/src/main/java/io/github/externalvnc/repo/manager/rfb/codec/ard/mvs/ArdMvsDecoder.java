/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeEffect;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.Collections;

/**
 * Apple Remote Desktop / Screen Sharing MVS (encoding 1011) stateful rectangle decoder.
 *
 * <p>Handles Quantization Updates (0x02, STATE_UPDATE, zero-size rect permitted), Full Updates
 * (0x00, PIXEL_UPDATE, establishes per-tile baselines), and Partial Updates (0x01, PIXEL_UPDATE or
 * NO_PIXEL_CHANGE, read-only against Full baselines with transport-level 65,000-slot cache).
 * Writes directly into the unified {@link FramebufferState} with zero duplicate framebuffer copy.
 */
public final class ArdMvsDecoder implements RectangleDecoder {
    @FunctionalInterface
    public interface PayloadRead<T> { T read() throws IOException; }

    /** A framed read operates on private wire buffers before the decoder accesses pixels. */
    public interface ReadGate { <T> T read(PayloadRead<T> packet) throws IOException; }

    /** Optional lifecycle/metrics listener invoked at packet/lifecycle boundaries (never per tile). */
    public interface Listener {
        default void onQuantizationUpdated(int generation) { }
        default void onBaselineEstablished(int rectX, int rectY, int rectW, int rectH, int slabs) { }
        default void onLayoutInvalidated(String trigger, int width, int height, int layoutGen) { }
        default void onStateUpdated(MvsDecoderState.Snapshot snapshot) { }
        default void onReleased() { }
    }

    private static final Listener NOOP_LISTENER = new Listener() { };

    private final MvsPacketReader packetReader = new MvsPacketReader();
    private final MvsQuantizationTables quant = new MvsQuantizationTables();
    private final MvsTileBaseline baseline = new MvsTileBaseline();
    private final MvsTileCache cache = new MvsTileCache();
    private final MvsFullUpdateDecoder fullDecoder = new MvsFullUpdateDecoder();
    private final MvsPartialUpdateDecoder partialDecoder = new MvsPartialUpdateDecoder();
    private final MvsDecoderState state = new MvsDecoderState();
    private final Listener listener;
    private final ReadGate readGate;

    private boolean closed;

    public ArdMvsDecoder() {
        this(NOOP_LISTENER);
    }

    public ArdMvsDecoder(Listener listener) {
        this(listener, null);
    }

    public ArdMvsDecoder(Listener listener, ReadGate readGate) {
        this.listener = listener == null ? NOOP_LISTENER : listener;
        this.readGate = readGate;
    }

    @Override public int encodingId() { return EncodingId.ARD_MVS; }

    public MvsDecoderState.Snapshot snapshot() {
        return state.snapshot(cache, baseline, quant, packetReader);
    }

    @Override public DecodeResult decode(DataInputStream in, RectangleHeader header, DecodeContext context)
            throws IOException {
        if (closed) throw new IllegalStateException("ArdMvsDecoder is closed");

        long readStart = context.nowNanos();
        MvsPacketReader.Packet packet;
        try {
            packet = readGate == null ? packetReader.readPacket(in, header, context)
                    : readGate.read(() -> packetReader.readPacket(in, header, context));
        } catch (DecodeException error) {
            state.setPhase(MvsDecoderState.Phase.DESYNCED);
            listener.onStateUpdated(snapshot());
            throw error;
        }
        long decodeStart = context.nowNanos();
        long readNs = Math.max(0L, decodeStart - readStart);
        long wireBytes = packet.wireBytes();
        state.addRxBytes(wireBytes);

        try {
            switch (packet.updateType()) {
                case MvsPacketReader.UPDATE_QUANTIZATION -> {
                    quant.applyUpdate(packet.data(), packet.length());
                    state.recordQuantUpdate();
                    long decodeNs = Math.max(0L, context.nowNanos() - decodeStart);
                    listener.onQuantizationUpdated(quant.generation());
                    listener.onStateUpdated(snapshot());
                    return DecodeResult.stateUpdate(EncodingId.ARD_MVS, wireBytes, readNs, decodeNs);
                }
                case MvsPacketReader.UPDATE_FULL -> {
                    FramebufferState fb = context.framebuffer();
                    context.validateBounds(header);
                    baseline.ensureFramebufferSize(fb.width(), fb.height());
                    boolean established = state.phase() == MvsDecoderState.Phase.WAITING_BASELINE;
                    MvsFullUpdateDecoder.Outcome outcome = fullDecoder.decode(
                            packet.data(), packet.length(),
                            header.x(), header.y(), header.width(), header.height(),
                            fb, quant, baseline, cache);
                    state.recordFullUpdate(outcome.totalTiles(), outcome.dctTiles());
                    long now = context.nowNanos();
                    long decodeNs = Math.max(0L, now - decodeStart);
                    context.progress().onDecodeProgress(packet.length(), outcome.totalTiles(), now);
                    if (established) {
                        listener.onBaselineEstablished(header.x(), header.y(), header.width(),
                                header.height(), baseline.activeSlabCount());
                    }
                    listener.onStateUpdated(snapshot());
                    return DecodeResult.partialPixelUpdate(
                            EncodingId.ARD_MVS,
                            header.x(), header.y(), header.width(), header.height(),
                            wireBytes, readNs, decodeNs, 0L,
                            (long) header.width() * header.height(),
                            Collections.singletonList(new DecodeResult.DirtyRect(
                                    header.x(), header.y(), header.width(), header.height())),
                            outcome.totalTiles(), outcome.totalTiles());
                }
                case MvsPacketReader.UPDATE_PARTIAL -> {
                    FramebufferState fb = context.framebuffer();
                    context.validateBounds(header);
                    baseline.ensureFramebufferSize(fb.width(), fb.height());
                    MvsPartialUpdateDecoder.Outcome outcome = partialDecoder.decode(
                            packet.data(), packet.length(),
                            header.x(), header.y(), header.width(), header.height(),
                            fb, quant, baseline, cache, state);
                    state.recordPartialUpdate(outcome.totalTiles(), outcome.changedTiles(), outcome.dctTiles());
                    long now = context.nowNanos();
                    long decodeNs = Math.max(0L, now - decodeStart);
                    context.progress().onDecodeProgress(packet.length(), outcome.totalTiles(), now);
                    listener.onStateUpdated(snapshot());
                    if (outcome.changedTiles() == 0) {
                        return DecodeResult.noPixelChange(
                                EncodingId.ARD_MVS,
                                header.x(), header.y(), header.width(), header.height(),
                                wireBytes, readNs, decodeNs, outcome.totalTiles());
                    }
                    return new DecodeResult(
                            EncodingId.ARD_MVS, DecodeEffect.PIXEL_UPDATE,
                            header.x(), header.y(), header.width(), header.height(),
                            wireBytes, readNs, decodeNs, 0L,
                            outcome.changedPixels(), outcome.dirtyRects(),
                            outcome.totalTiles(), outcome.changedTiles(), outcome.tileWrites());
                }
                default -> throw new DecodeException(DecodeException.Reason.INVALID_DATA, EncodingId.ARD_MVS,
                        "Unknown MVS update type 0x" + Integer.toHexString(packet.updateType()));
            }
        } catch (DecodeException error) {
            state.setPhase(MvsDecoderState.Phase.DESYNCED);
            listener.onStateUpdated(snapshot());
            throw error;
        } finally {
            packetReader.trimAfterDecode();
        }
    }

    @Override public void onResize(int width, int height) {
        if (closed) return;
        baseline.onResize(width, height);
        state.setPhase(MvsDecoderState.Phase.WAITING_BASELINE);
        listener.onLayoutInvalidated("resize", width, height, baseline.activeLayoutGen());
        listener.onStateUpdated(snapshot());
    }

    @Override public void onLayoutChanged(long layoutGeneration) {
        if (closed) return;
        baseline.onLayoutChanged(layoutGeneration);
        state.setPhase(MvsDecoderState.Phase.WAITING_BASELINE);
        listener.onLayoutInvalidated("layout", baseline.fbWidth(), baseline.fbHeight(),
                baseline.activeLayoutGen());
        listener.onStateUpdated(snapshot());
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        state.markClosed();
        packetReader.release();
        baseline.release();
        cache.release();
        partialDecoder.release();
        listener.onReleased();
    }
}
