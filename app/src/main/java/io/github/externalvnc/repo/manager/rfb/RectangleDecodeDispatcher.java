package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.MvsStats;
import io.github.externalvnc.common.RectangleProgress;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.repo.manager.rfb.codec.CopyRectDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeException;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeProgressObserver;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeResult;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.RawDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import io.github.externalvnc.repo.manager.rfb.codec.ZlibDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ZrleDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ard.ArdThousandsDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.ArdMvsDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsDecoderState;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.function.LongPredicate;

/**
 * Pure-Java codec registration, decode context construction, allowed-encoding enforcement,
 * progress reporting, and failure tainting extracted from {@link RfbClient} (FR-11).
 */
final class RectangleDecodeDispatcher {

    private RectangleDecodeDispatcher() { }

    static void registerDecoders(EncodingRegistry encodings, boolean appleServer,
                                 DesktopEvents listener, SessionMetrics metrics, ArdMvsDecoder.ReadGate mvsReads) {
        registerDecoders(encodings, appleServer, listener, metrics, mvsReads, bytes -> false);
    }

    static void registerDecoders(EncodingRegistry encodings, boolean appleServer,
                                 DesktopEvents listener, SessionMetrics metrics, ArdMvsDecoder.ReadGate mvsReads,
                                 LongPredicate reserveNative) {
        encodings.register(new RawDecoder());
        encodings.register(new CopyRectDecoder());
        encodings.register(new ZlibDecoder(reserveNative));
        encodings.register(new ZrleDecoder());
        if (appleServer) {
            encodings.register(new ArdThousandsDecoder());
            encodings.register(new ArdMvsDecoder(new ArdMvsDecoder.Listener() {
                @Override public void onQuantizationUpdated(int generation) {
                    listener.onDiagnostic(LogLevel.DEBUG, "MVS",
                            "MVS quantization updated gen=" + generation);
                }

                @Override public void onBaselineEstablished(int x, int y, int w, int h, int slabs) {
                    listener.onDiagnostic(LogLevel.INFO, "MVS",
                            "MVS baseline established rect=" + x + "," + y + " " + w + "x" + h
                                    + " slabs=" + slabs);
                }

                @Override public void onLayoutInvalidated(String trigger, int w, int h, int layoutGen) {
                    listener.onDiagnostic(LogLevel.DEBUG, "MVS",
                            "MVS layout changed trigger=" + trigger + " size=" + w + "x" + h
                                    + " layoutGen=" + layoutGen);
                }

                @Override public void onStateUpdated(MvsDecoderState.Snapshot snap) {
                    metrics.updateMvsStats(new MvsStats(
                            snap.phase().name(), snap.rxBytes(), snap.quantUpdates(), snap.fullUpdates(),
                            snap.partialUpdates(), snap.decodedTiles(), snap.changedTiles(),
                            snap.dctTiles(), snap.cacheRefs(), snap.renderCacheHits(),
                            snap.renderCacheMisses(), snap.invalidCacheRefs(), snap.baselineMissing(),
                            snap.populatedCacheSlots(), snap.baselineSlabCount(), snap.quantGeneration(),
                            snap.estimatedMemoryBytes(), -1L, -1L));
                }

                @Override public void onReleased() {
                    listener.onDiagnostic(LogLevel.DEBUG, "MVS", "MVS state released");
                }
            }, mvsReads));
        }
    }

    static DecodeContext createContext(PixelFormat pixelFormat, FramebufferState framebuffer,
                                       boolean appleServer, FramePipelineProgress pipeline) {
        return new DecodeContext(pixelFormat, framebuffer, System::nanoTime, appleServer,
                new DecodeProgressObserver() {
                    @Override public void onRectangleStart(int encodingId, int rw, int rh,
                                                           long totalPayloadBytes, long nowNs) {
                        pipeline.rectangleProgress().start(encodingId, rw, rh, totalPayloadBytes, nowNs);
                    }

                    @Override public void onPayloadConsumed(long totalConsumedBytes, long nowNs) {
                        pipeline.rectangleProgress().payloadConsumed(totalConsumedBytes, nowNs);
                    }

                    @Override public void onPayloadCompleted(long nowNs) {
                        pipeline.rectangleProgress().markPayloadCompleted(nowNs);
                    }

                    @Override public void onDecodeProgress(long totalDecompressedBytes,
                                                           long totalDecodedUnits, long nowNs) {
                        pipeline.rectangleProgress().decodeProgress(
                                totalDecompressedBytes, totalDecodedUnits, nowNs);
                    }

                    @Override public void onRectangleEnd() {
                        pipeline.rectangleProgress().end();
                    }
                });
    }

    static DecodeResult decodePixelRectangle(DataInputStream in, int x, int y, int w, int h,
                                             int encoding, boolean appleServer,
                                             EncodingMode encodingMode,
                                             EncodingCapabilities capabilities,
                                             EncodingRegistry encodings,
                                             FramebufferState framebuffer,
                                             DecodeContext decodeContext,
                                             FramePipelineProgress pipeline,
                                             SessionMetrics metrics,
                                             DesktopEvents listener) throws IOException {
        RectangleDecoder decoder = requireDecoder(w, h, encoding, appleServer, encodingMode,
                capabilities, encodings, framebuffer, pipeline, metrics, listener);
        RectangleHeader header = new RectangleHeader(x, y, w, h, encoding);
        DecodeResult result;
        pipeline.rectangleProgress().start(encoding, w, h,
                RectangleProgress.UNKNOWN_TOTAL, System.nanoTime());
        try {
            result = decoder.decode(in, header, decodeContext);
        } catch (DecodeException error) {
            framebuffer.markTainted();
            pipeline.recordFramebufferTainted();
            metrics.decodeError(encoding);
            listener.onDiagnostic(LogLevel.WARN, "CODEC",
                    "Decode failed encoding=" + EncodingId.name(encoding)
                            + " reason=" + error.reason() + " rect=" + w + "x" + h
                            + " mode=" + encodingMode);
            if (encoding == EncodingId.ARD_MVS) {
                listener.onDiagnostic(LogLevel.WARN, "MVS",
                        "MVS decode failure reason=" + error.reason()
                                + " rect=" + w + "x" + h + " mode=" + encodingMode);
            }
            throw BusinessException.encodingFailure(encoding, error.reason().name(), error);
        } catch (IOException error) {
            framebuffer.markTainted();
            pipeline.recordFramebufferTainted();
            throw error;
        } finally {
            pipeline.rectangleProgress().end();
        }
        long decodedPixels = encoding == EncodingId.ZLIB ? (long) w * h : result.pixelCount();
        metrics.decodedRectangle(result.encodingId(), decodedPixels, result.payloadBytes(),
                result.rawReferenceBytes(), result.readNs(), result.decodeNs(), result.tilesDecoded(), result.tilesChanged());
        reportPixelBackend(decoder, listener);
        pipeline.recordObservedEncoding(EncodingId.name(encoding));
        return result;
    }

    private static void reportPixelBackend(RectangleDecoder decoder, DesktopEvents listener) {
        if (decoder instanceof ZlibDecoder zlib) {
            String backend = zlib.takeBackendNotice();
            if (backend != null) listener.onDiagnostic(LogLevel.INFO, "CODEC", "Zlib pixel kernel=" + backend);
        }
    }

    /** Reject unregistered or unadvertised codecs before starting a rectangle transaction. */
    private static RectangleDecoder requireDecoder(int w, int h, int encoding,
                                                    boolean appleServer, EncodingMode encodingMode,
                                                    EncodingCapabilities capabilities, EncodingRegistry encodings,
                                                    FramebufferState framebuffer, FramePipelineProgress pipeline,
                                                    SessionMetrics metrics, DesktopEvents listener) {
        boolean registered = encodings.supports(encoding);
        boolean allowed = capabilities != null
                ? capabilities.isAllowedEncoding(encoding)
                : encoding == EncodingId.RAW;
        RectangleDecoder decoder = registered && allowed ? encodings.find(encoding) : null;
        if (decoder == null) {
            framebuffer.markTainted();
            pipeline.recordFramebufferTainted();
            metrics.decodeError(encoding);
            DecodeException.Reason reason = registered
                    ? DecodeException.Reason.UNADVERTISED_ENCODING
                    : DecodeException.Reason.UNKNOWN_ENCODING;
            String message = registered
                    ? "Unadvertised framebuffer encoding " + encoding + " for mode " + encodingMode
                    : "Unsupported framebuffer encoding " + encoding;
            DecodeException rejection = new DecodeException(reason, encoding, message);
            listener.onDiagnostic(LogLevel.WARN, "CODEC",
                    reason + " id=" + encoding + " protocol=" + (appleServer ? "AppleARD" : "StandardRFB")
                            + " rect=" + w + "x" + h + " mode=" + encodingMode
                            + " advertised=" + (capabilities == null
                            ? "[]" : capabilities.advertisedPixelEncodings()));
            throw BusinessException.encodingFailure(encoding, reason.name(), rejection);
        }
        return decoder;
    }
}
