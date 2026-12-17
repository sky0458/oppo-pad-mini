// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

import android.graphics.SurfaceTexture;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import io.github.externalvnc.BuildConfig;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import io.github.externalvnc.hpbridge.HpOfflineTrace.Stage;

/** One Android codec owner; Main owns the window and never joins the worker. */
final class HpSurfacePlayer {
    interface Status {
        void update(String text, int choices, boolean canStart, long owner, long intent);
    }

    private static final long POLL_VIDEO_MS = 7;
    private static final long POLL_CONTROL_MS = 32;
    private static final long MAX_FIRST_FRAME_MS = 4_000;
    private static final long MAX_FIXTURE_GENERATION_MS = 5_000;
    private static final int MAX_CODEC_INPUT = 1024 * 1024;
    private static final int AVC = 1, HEVC = 2;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread worker = new HandlerThread("Pad Apple HP Codec");
    private final Handler video;
    private final FrameLayout layer;
    private final View cover;
    private final Status display;
    private final long[] offer = new long[7];
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong userIntent = new AtomicLong();

    // Main-only view state and actual platform consumption.
    private TextureView view;
    private Target mainTarget;
    private DisplayReceipt waiting;
    private Identity pendingFixture;
    private boolean displayCommitPosted;
    // Worker-only state unless explicitly published.
    private Target target;
    private Running running;
    private Prepared prepared;
    private long attempt, runningIntent;
    private boolean stopping, scheduled, platformFault;
    private int previousStatus = Integer.MIN_VALUE;
    private int failedBuilds;
    private String stoppedMessage;
    private FixtureClip fixture;
    private HpOfflineTrace proof;
    private long fixtureDeadlineMs;
    private boolean firstFixturePassed;
    private int successorMask;
    private OfflineCompletion completion;
    private volatile Identity published;

    private record DisplayReceipt(Identity id, long serial, long pts, long untilMs,
                                  OfflineSurfaceProbe.Sample sample, long visibleRelease) {
        long surfaceTimeNs() { return sample == null ? pts * 1_000L : sample.surfaceNs(); }
    }
    private record OfflineCompletion(HpOfflineTrace trace, int evidence, int successorMask, long intent) { }

    private static final class Target {
        final TextureView view;
        final SurfaceTexture texture;
        final Surface surface;
        final AtomicBoolean detached = new AtomicBoolean();
        boolean used; // worker only
        Target(TextureView view, SurfaceTexture texture) {
            this.view = view;
            this.texture = texture;
            surface = new Surface(texture);
        }
    }

    private record Identity(long attempt, long binding, Target target, long userIntent,
                            int fixtureGeneration, AtomicInteger evidence, OfflineSurfaceProbe probe) { }

    private record Prepared(MediaCodec codec, Target target, long format, int width, int height, long until) { }

    private static final class Running {
        final Identity id;
        final MediaCodec codec;
        final int width, height;
        final long firstFrameDeadline;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean outputValidated;
        boolean committed;
        Running(Identity id, MediaCodec codec, int width, int height) {
            this.id = id;
            this.codec = codec;
            this.width = width;
            this.height = height;
            firstFrameDeadline = SystemClock.uptimeMillis() + MAX_FIRST_FRAME_MS;
        }
    }

    HpSurfacePlayer(FrameLayout layer, View cover, Status display) {
        this.layer = layer;
        this.cover = cover;
        this.display = display;
        worker.start();
        video = new Handler(worker.getLooper());
        replaceTexture();
    }

    void open(byte[] address, byte[] pin, byte[] user, byte[] password) {
        long intent = userIntent.incrementAndGet();
        putCover();
        if (!video.post(() -> {
            try {
                if (BuildConfig.APPLE_HP_LOCAL_PROOF || intent != userIntent.get() || !canOpen()) return;
                int codecs = capabilities();
                if (codecs == 0) {
                    tell("此设备未确认 720p30 AVC/HEVC 硬件解码能力。", 0, true);
                    return;
                }
                begin(HpNative.open(address, pin, user, password, codecs), intent);
            } finally {
                Arrays.fill(user, (byte) 0);
                Arrays.fill(password, (byte) 0);
            }
        })) {
            Arrays.fill(user, (byte) 0);
            Arrays.fill(password, (byte) 0);
        }
    }

    void test(android.content.Context context) {
        long started = SystemClock.uptimeMillis();
        long intent = userIntent.incrementAndGet();
        putCover();
        video.post(() -> {
            if (intent != userIntent.get() || !canOpen()) return;
            proof = new HpOfflineTrace(started);
            try {
                at(Stage.ASSET);
                fixture = FixtureClip.open(context.getApplicationContext());
                at(Stage.NATIVE_OPEN);
                long id = HpNative.openFixture(fixture.sps(), fixture.pps());
                proof.nativeReturn((int) id);
                if (id > 0) {
                    failedBuilds = 0;
                    firstFixturePassed = false;
                    successorMask = 0;
                    fixtureDeadlineMs = SystemClock.uptimeMillis() + MAX_FIXTURE_GENERATION_MS;
                } else {
                    proof.fail(1, 0, null);
                    fixture.close();
                    fixture = null;
                }
                begin(id, intent);
            } catch (IOException | RuntimeException e) {
                proof.fail(1, 0, e);
                tell("本地素材或原生会话未打开。没有连接任何电脑。[" + proof.code() + "]", 0, true);
                if (fixture != null) fixture.close();
                fixture = null;
            }
        });
    }

    private boolean canOpen() {
        if (closed.get() || attempt != 0 || stopping) return false;
        if (platformFault) {
            tell("旧解码器未确认退役。请彻底退出并重启应用。", 0, false);
            return false;
        }
        if (!HpNative.LOADED) {
            tell("Rust 原生库没有加载。此 APK 无法测试。", 0, true);
            return false;
        }
        return true;
    }

    private void begin(long id, long intent) {
        if (id <= 0) {
            tell("无法创建会话。若上个会话正在退出，请等退出完成再试。", 0, true);
            return;
        }
        attempt = id;
        runningIntent = intent;
        if (intent != userIntent.get()) {
            end("已取消。");
            return;
        }
        previousStatus = Integer.MIN_VALUE;
        failedBuilds = 0;
        stoppedMessage = null;
        tell(fixture == null ? "正在校验选定主机，尚未开通屏幕。" : "本地硬解与 Surface 测试，未联网。", 0, false);
        schedule(0);
    }

    void choose(long owner, long intent, int key) {
        video.post(() -> {
            if (attempt != 0 && owner == attempt && intent == runningIntent &&
                    intent == userIntent.get() && !stopping && HpNative.choose(attempt, key) == HpNative.OK) {
                tell("在等待系统屏幕共享许可。", 0, false);
            }
        });
    }

    void stop() {
        userIntent.incrementAndGet();
        putCover();
        video.post(() -> end("已断开并退役。"));
    }

    void close() {
        if (!closed.compareAndSet(false, true)) return;
        userIntent.incrementAndGet();
        putCover();
        if (view != null) {
            layer.removeView(view);
            view = null;
        }
        video.post(() -> {
            end("已断开并退役。");
            if (attempt == 0) worker.quitSafely();
        });
    }

    private void replaceTexture() {
        if (closed.get()) return;
        if (view != null) layer.removeView(view);
        TextureView next = new TextureView(layer.getContext());
        view = next;
        next.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            private Target mine;
            @Override public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) {
                mine = new Target(next, t);
                mainTarget = mine;
                Target here = mine;
                video.post(() -> {
                    if (here.detached.get() || closed.get()) return;
                    target = here;
                    if (attempt != 0) schedule(0);
                });
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
                Target old = mine;
                mine = null;
                if (old == null) return true;
                old.detached.set(true);
                if (mainTarget == old) {
                    mainTarget = null;
                    putCover();
                }
                if (!video.post(() -> retireSurface(old))) {
                    // Handler has finished; nothing can still use this target.
                    old.surface.release();
                    old.texture.release();
                }
                return false;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture t) {
                if (mine == null || mine != mainTarget || mine.detached.get()) return;
                // API 29 calls this inside TextureView.draw before its
                // RenderThread update necessarily ran. Only wake Main here.
                Identity shown = published;
                if (shown != null && shown.target == mine && shown.probe != null) {
                    shown.probe.mark(OfflineSurfaceProbe.VIEW_UPDATE);
                }
                if (waiting != null || pendingFixture != null) scheduleDisplayCommit(0);
            }
        });
        layer.addView(next, 0, new FrameLayout.LayoutParams(-1, -1));
        cover.bringToFront();
    }

    private void retireSurface(Target old) {
        try {
            if (running != null && running.id.target == old) dropCodec(false);
            if (prepared != null && prepared.target == old) dropPrepared(false);
        } catch (RuntimeException cleanupFailed) {
            end("Android 解码器释放报错。已关闭该连接，未验收退役。");
        } finally {
            if (target == old) target = null;
            try {
                old.surface.release();
            } finally {
                old.texture.release();
            }
        }
    }

    private void schedule(long delay) {
        if (scheduled) return;
        scheduled = true;
        video.postDelayed(this::pump, delay);
    }

    private void pump() {
        scheduled = false;
        if (attempt == 0) return;
        if (!stopping && runningIntent != userIntent.get()) {
            end("已取消。");
            return;
        }
        if (stopping) {
            if (HpNative.retire(attempt) == HpNative.OK) {
                attempt = 0;
                stopping = false;
                OfflineCompletion done = completion;
                completion = null;
                if (done != null && !platformFault && !closed.get()) {
                    if (userIntent.get() == done.intent) {
                        done.trace.passTwoGenerations(done.evidence, done.successorMask);
                    } else {
                        stoppedMessage = "已取消本地验证。";
                    }
                }
                if (closed.get()) worker.quitSafely();
                else tell(stoppedMessage, 0, !platformFault);
            } else schedule(POLL_CONTROL_MS);
            return;
        }
        int status = HpNative.status(attempt);
        if (status >= HpNative.TERMINAL || status <= HpNative.STALE) {
            end(terminalText(status));
            return;
        }
        if (status != previousStatus) {
            previousStatus = status;
            if (status > HpNative.CHOICE_PREFIX && status <= HpNative.CHOICE_PREFIX + 3) {
                tell("选择系统提供的会话。未获许可不出画面。", status - HpNative.CHOICE_PREFIX, false);
            } else if (status == HpNative.VIDEO && fixture == null) {
                tell("系统已同意，等待当前画面。尚未验证呈现或输入。", 0, false);
            }
        }
        if (fixture != null && SystemClock.uptimeMillis() >= fixtureDeadlineMs) {
            at(running == null ? Stage.ANCHOR_TIMEOUT : Stage.SURFACE_DEADLINE);
            int evidence = running == null ? 0 : running.id.evidence.get();
            proof.fail(fixture.generation(), evidence, running == null ? null : running.id.probe, null);
            end("Android 解码或验证超时，未报告成功。[" + proof.code() + "]");
        }
        if (!stopping && status == HpNative.VIDEO && target != null && !target.detached.get()) {
            try {
                stepCodec();
            } catch (IOException | RuntimeException e) {
                if (fixture != null && proof != null) {
                    int evidence = running == null ? 0 : running.id.evidence.get();
                    proof.fail(fixture.generation(), evidence, running == null ? null : running.id.probe, e);
                    end("Android 解码或验证失败，未报告成功。[" + proof.code() + "]");
                } else {
                    end("Android 解码或验证失败，未报告成功。");
                }
            }
        }
        if (attempt != 0) schedule(stopping || status != HpNative.VIDEO ? POLL_CONTROL_MS : POLL_VIDEO_MS);
    }

    private void stepCodec() throws IOException {
        if (prepared != null && (prepared.target != target || prepared.target.detached.get() ||
                SystemClock.uptimeMillis() >= prepared.until)) {
            dropPrepared(true);
            if (++failedBuilds > 3) {
                at(Stage.ANCHOR_TIMEOUT);
                throw new IOException("No fresh unit for hardware decoder");
            }
            return;
        }
        if (running != null && (target != running.id.target ||
                HpNative.current(attempt, running.id.binding) != HpNative.OK)) {
            dropCodec(true);
            return;
        }
        if (running != null) {
            drain(running);
            long now = SystemClock.uptimeMillis();
            if (!running.committed && (now >= running.firstFrameDeadline ||
                    (running.id.probe != null && running.id.probe.expired(now)))) {
                if (running.id.probe != null) running.id.probe.mark(OfflineSurfaceProbe.PROBE_EXPIRED);
                at(Stage.SURFACE_DEADLINE);
                throw new IOException("Current generation did not complete its presentation proof");
            }
        }
        // Feed only until A, or until one B after A's own real sampling.
        // Already queued units may be submitted but never create a third Surface release.
        if (fixture != null && (running == null || running.id.probe.canTakeOutput(SystemClock.uptimeMillis()))
                && (running != null || prepared != null || !target.used)) {
            at(Stage.FEED);
            fixture.pump(attempt, running == null);
        }
        at(Stage.POLL);
        int result = HpNative.poll(attempt, offer);
        nativeDetail(result);
        if (result == HpNative.WAIT) return;
        if (result != HpNative.OK) {
            if (result == HpNative.CLOSED || result == HpNative.STALE) return;
            throw new IOException("Invalid native delivery");
        }
        if (running == null) {
            at(Stage.OFFER);
            if (offer[1] != 0) throw new IOException("Unexpected platform binding");
            if (prepared != null && prepared.format != offer[6]) {
                dropPrepared(true);
                return;
            }
            if (prepared == null && !target.used) prepare(offer[0], (int)offer[5], offer[6]);
            if (prepared == null) return;
            bindPrepared(offer[0]);
            if (running == null) return;
        }
        if (offer[1] != 0 && offer[1] != running.id.binding) {
            dropCodec(true);
            return;
        }
        at(Stage.OFFER);
        if (offer[3] <= 0 || offer[3] > MAX_CODEC_INPUT) throw new IOException("Input size outside first-run mode");
        OfflineSurfaceProbe audit = running.id.probe;
        long mediaPts = offer[2];
        long codecPts = audit == null ? mediaPts : OfflineSurfaceProbe.codecTicketForFixture(mediaPts);
        if (codecPts < 0) throw new IOException("Input timestamp outside the codec ticket range");
        at(Stage.INPUT_DEQUEUE);
        int slot = running.codec.dequeueInputBuffer(0);
        if (slot < 0) return;
        at(Stage.INPUT_BUFFER);
        ByteBuffer dst = running.codec.getInputBuffer(slot);
        if (dst == null || !dst.isDirect()) throw new IOException("No hardware codec input buffer");
        at(Stage.SUBMIT);
        long submitStartedMs = audit == null ? 0 : SystemClock.uptimeMillis();
        int submitted = HpNative.submit(attempt, running.id.binding, offer[0], running.codec, slot, dst,
                mediaPts, codecPts);
        nativeDetail(submitted);
        if (submitted != HpNative.OK) {
            if (fixture != null && proof != null) proof.retry(submitted);
            dropCodec(true); // An uncertain/retired input slot is never reused.
            if (++failedBuilds > 3) {
                at(Stage.SUBMIT_LIMIT);
                throw new HpOfflineTrace.NativeStatus(submitted);
            }
            return;
        }
        if (audit != null) audit.observeSubmission(mediaPts, codecPts, submitStartedMs);
        drain(running);
    }

    private void prepare(long lease, int codecNumber, long formatId) throws IOException {
        at(Stage.OFFER);
        String type = switch (codecNumber) {
            case AVC -> MediaFormat.MIMETYPE_VIDEO_AVC;
            case HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC;
            default -> throw new IOException("Invalid native codec mode");
        };
        int w = fixture == null ? 1280 : FixtureClip.WIDTH;
        int h = fixture == null ? 720 : FixtureClip.HEIGHT;
        int fps = fixture == null ? 30 : FixtureClip.FPS;
        at(Stage.CAPABILITIES);
        String codecName = decoder(type, w, h, fps, fixture == null ? null : proof);
        if (codecName == null) throw new IOException("No checked hardware decoder for this mode");
        MediaFormat format = MediaFormat.createVideoFormat(type, w, h);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_CODEC_INPUT);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        for (int part = 0; part < (codecNumber == AVC ? 2 : 1); part++) {
            at(Stage.CSD);
            ByteBuffer buffer = ByteBuffer.allocateDirect(HpNative.CSD_BYTES);
            int size = HpNative.csd(attempt, lease, part, buffer);
            nativeDetail(size);
            if (size <= 0) {
                if (fixture != null && proof != null) proof.retry(size);
                HpNative.badFormat(attempt, lease);
                if (fixture != null && size == HpNative.FAILED)
                    throw new HpOfflineTrace.NativeStatus(size);
                return;
            }
            buffer.limit(size);
            format.setByteBuffer("csd-" + part, buffer);
        }
        Target chosen = target;
        at(Stage.CREATE);
        MediaCodec codec = MediaCodec.createByCodecName(codecName);
        boolean kept = false;
        try {
            chosen.used = true;
            at(Stage.CONFIGURE);
            codec.configure(format, chosen.surface, null, 0);
            at(Stage.CODEC_START);
            codec.start();
            if (chosen.detached.get()) return;
            // A cold codec start can exceed the compressed AU's 150 ms
            // budget. Retain an *empty* codec for a fresh anchor with identical
            // CSD, never retain or submit the expired compressed bytes.
            prepared = new Prepared(codec, chosen, formatId, w, h,
                    SystemClock.uptimeMillis() + MAX_FIRST_FRAME_MS);
            kept = true;
        } finally {
            if (!kept) {
                releaseCodec(codec);
                // A consumed target may never host another codec. Switch
                // only after successful release, never when release threw.
                if (chosen.used && !chosen.detached.get()) requestReplacement(chosen);
            }
        }
    }

    private void bindPrepared(long lease) {
        Prepared ready = prepared;
        if (ready == null || ready.target.detached.get()) return;
        at(Stage.BIND);
        long binding = HpNative.bind(attempt, lease);
        if (binding <= 0) {
            nativeDetail((int) binding);
            if (fixture != null && proof != null) proof.retry((int) binding);
            return;
        }
        Identity id = new Identity(attempt, binding, ready.target, runningIntent,
                fixture == null ? 0 : fixture.generation(), fixture == null ? null : new AtomicInteger(),
                fixture == null ? null : new OfflineSurfaceProbe(proof.listenerAttempt));
        Running fresh = new Running(id, ready.codec, ready.width, ready.height);
        try {
            at(Stage.LISTENER);
            ready.codec.setOnFrameRenderedListener((actual, pts, ns) -> onRendered(fresh, actual, pts, ns), video);
        } catch (RuntimeException error) {
            HpNative.retireCodec(attempt, binding);
            throw error;
        }
        prepared = null;
        running = fresh;
        published = id;
        postListenerWitness(fresh, OfflineListenerAudit.LISTENER);
    }

    private void postListenerWitness(Running owner, int phase) {
        OfflineSurfaceProbe probe = owner.id.probe;
        if (probe == null) return;
        boolean posted;
        try {
            posted = video.post(() -> {
                long now = SystemClock.uptimeMillis();
                boolean current = running == owner && published == owner.id && target == owner.id.target
                        && !owner.id.target.detached.get() && runningIntent == userIntent.get()
                        && !stopping && !closed.get();
                probe.listenerPulseRan(phase, current, now,
                        Math.min(owner.firstFrameDeadline, fixtureDeadlineMs));
            });
        } catch (RuntimeException unavailable) {
            // This optional observation does not own a real platform operation.
            posted = false;
        }
        probe.listener().posted(phase, posted);
    }

    private void dropPrepared(boolean replace) {
        Prepared discarded = prepared;
        if (discarded == null) return;
        prepared = null;
        releaseCodec(discarded.codec);
        if (replace) requestReplacement(discarded.target);
    }

    private void drain(Running r) throws IOException {
        OfflineSurfaceProbe probe = r.id.probe;
        if (probe != null && !probe.canTakeOutput(SystemClock.uptimeMillis())) return;
        for (int i = 0; i < 4; i++) {
            at(Stage.OUTPUT_DEQUEUE);
            int slot = r.codec.dequeueOutputBuffer(r.info, 0);
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                at(Stage.OUTPUT_GEOMETRY);
                MediaFormat out = r.codec.getOutputFormat();
                int width = out.getInteger(MediaFormat.KEY_WIDTH), height = out.getInteger(MediaFormat.KEY_HEIGHT);
                if (out.containsKey("crop-right") && out.containsKey("crop-left") &&
                        out.containsKey("crop-bottom") && out.containsKey("crop-top")) {
                    width = out.getInteger("crop-right") - out.getInteger("crop-left") + 1;
                    height = out.getInteger("crop-bottom") - out.getInteger("crop-top") + 1;
                }
                if (width != r.width || height != r.height) throw new IOException("Unconfirmed screen geometry");
                r.outputValidated = true;
                HpOfflineTrace.mark(r.id.evidence, HpOfflineTrace.OUTPUT_FORMAT);
                continue;
            }
            if (slot < 0) return;
            HpOfflineTrace.mark(r.id.evidence, HpOfflineTrace.OUTPUT_BUFFER);
            at(Stage.OUTPUT_RELEASE);
            if (!r.outputValidated || r.info.size <= 0 ||
                    (r.info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                r.codec.releaseOutputBuffer(slot, false);
                continue;
            }
            long pts = r.info.presentationTimeUs;
            OfflineSurfaceProbe.Proposal proposal = null;
            if (probe != null) {
                if (userIntent.get() != r.id.userIntent || closed.get() || r.id.target.detached.get()) {
                    r.codec.releaseOutputBuffer(slot, false);
                    return;
                }
                proposal = probe.propose(pts, System.nanoTime(), SystemClock.uptimeMillis(),
                        Math.min(r.firstFrameDeadline, fixtureDeadlineMs));
                if (proposal == null || FixtureClip.marker(proposal.sample().mediaPtsUs(), r.id.fixtureGeneration) < 0) {
                    r.codec.releaseOutputBuffer(slot, false);
                    continue;
                }
            }
            long mediaPts = proposal == null ? pts : proposal.sample().mediaPtsUs();
            long result = HpNative.releaseOutput(attempt, r.id.binding, mediaPts, r.codec, slot,
                    proposal == null ? 0 : proposal.sample().surfaceNs(),
                    proposal == null ? 0 : proposal.consumedFirst());
            if (result <= 0) nativeDetail((int)result);
            if (result == HpNative.FAILED) throw new IOException("Ambiguous platform Surface release");
            if (result <= 0) {
                r.codec.releaseOutputBuffer(slot, false);
                continue;
            }
            OfflineSurfaceProbe.Sample sample = proposal == null ? null : proposal.sample();
            markSample(r.id, sample, HpOfflineTrace.SURFACE_RELEASE);
            if (proposal != null) {
                if (!probe.released(proposal, result, SystemClock.uptimeMillis())) {
                    throw new IOException("Actual release no longer has its offline claim");
                }
                // Kick TextureView after the physical release, independently
                // of OnFrameRendered (which may not arrive until reuse).
                postFixtureStep(r.id, OfflineSurfaceProbe.RELEASE_KICK);
                postListenerWitness(r, proposal.consumedFirst() == 0
                        ? OfflineListenerAudit.AFTER_A : OfflineListenerAudit.AFTER_B);
                return;
            }
        }
    }

    private void onRendered(Running owner, MediaCodec actual, long pts, long renderedNs) {
        OfflineSurfaceProbe probe = owner.id.probe;
        if (probe != null) {
            // Attribute observations to the captured binding before the real admission checks.
            int gates = 0;
            if (Looper.myLooper() != video.getLooper()) {
                gates = OfflineListenerAudit.WRONG_LOOPER;
            } else {
                if (running != owner) gates |= OfflineListenerAudit.WRONG_OWNER;
                if (owner.codec != actual) gates |= OfflineListenerAudit.WRONG_CODEC;
                if (published != owner.id) gates |= OfflineListenerAudit.WRONG_PUBLICATION;
                if (target != owner.id.target) gates |= OfflineListenerAudit.WRONG_TARGET;
                if (owner.id.target.detached.get()) gates |= OfflineListenerAudit.DETACHED;
                if (userIntent.get() != owner.id.userIntent || closed.get() || stopping)
                    gates |= OfflineListenerAudit.INACTIVE;
            }
            probe.observeListenerEntry(pts, SystemClock.uptimeMillis(), gates);
        }
        if (running != owner || owner.codec != actual || published != owner.id ||
                owner.id.target.detached.get()) return;
        long now = SystemClock.uptimeMillis();
        if (probe != null) {
            if (userIntent.get() != owner.id.userIntent || closed.get() || stopping) return;
            probe.listener().passedExistingGuards();
            probe.observeCallback(probe.active(now), pts, renderedNs, now, System.nanoTime(),
                    HpOfflineTrace.VERIFIED_FIXTURE_MARKER);
            if (owner.committed) return;
            OfflineSurfaceProbe.Released first = probe.callbackSubject(pts, now);
            if (first == null) {
                probe.mark(OfflineSurfaceProbe.CALLBACK_FOR_OTHER_SAMPLE);
                return;
            }
            long receipt = HpNative.rendered(attempt, owner.id.binding,
                    first.sample().mediaPtsUs(), first.nativeTicket());
            if (receipt <= 0 || !probe.rendered(first, receipt, SystemClock.uptimeMillis())) {
                probe.mark(OfflineSurfaceProbe.RUST_RECEIPT_REJECTED);
                return;
            }
            // A delayed receipt still belongs to A, never to the current B.
            markSample(owner.id, first.sample(), HpOfflineTrace.MATCHED_RENDER_CALLBACK);
            postFixtureStep(owner.id, OfflineSurfaceProbe.MAIN_RECEIPT);
            return;
        }
        if (pts < 0 || pts > Long.MAX_VALUE / 1_000L) return;
        long serial = HpNative.rendered(attempt, owner.id.binding, pts, 0);
        if (serial > 0 && !owner.committed) {
            DisplayReceipt result = new DisplayReceipt(owner.id, serial, pts, now + 500, null, 0);
            main.post(() -> {
                if (!canCommit(result)) return;
                if (waiting != null && waiting.id == result.id && waiting.serial > result.serial) return;
                waiting = result;
                scheduleDisplayCommit(0);
            });
        }
    }

    private void postFixtureStep(Identity id, int evidence) {
        main.post(() -> {
            if (!isCurrentTarget(id) || id.probe.snapshot(SystemClock.uptimeMillis()) == null) return;
            id.probe.mark(evidence);
            pendingFixture = id;
            scheduleDisplayCommit(0);
        });
    }

    private boolean isCurrentTarget(Identity id) {
        return !closed.get() && userIntent.get() == id.userIntent && published == id &&
                mainTarget == id.target && !id.target.detached.get();
    }

    private boolean isCurrentSample(Identity id, OfflineSurfaceProbe.Sample sample) {
        return isCurrentTarget(id) && id.probe.owns(sample, SystemClock.uptimeMillis());
    }

    private static void markSample(Identity id, OfflineSurfaceProbe.Sample sample, int evidence) {
        HpOfflineTrace.mark(id.evidence, evidence);
        if (sample != null) sample.mark(evidence);
    }

    private boolean canCommit(DisplayReceipt r) {
        long now = SystemClock.uptimeMillis();
        return isCurrentTarget(r.id) && (r.sample == null ? now < r.untilMs
                : r.id.probe.authorizes(r.sample, r.serial, r.visibleRelease, now));
    }

    private void scheduleDisplayCommit(long delayMs) {
        // At most one pending Main task, including listener re-entry while
        // getBitmap applies an update. No reads from the TextureView draw stack.
        if (displayCommitPosted) return;
        displayCommitPosted = true;
        main.postDelayed(() -> {
            boolean retry;
            try {
                retry = displayStep();
            } finally {
                displayCommitPosted = false;
            }
            if (retry) scheduleDisplayCommit(16);
        }, delayMs);
    }

    private boolean displayStep() {
        if (waiting != null && !canCommit(waiting)) waiting = null;
        if (waiting != null) return commitWhenReady(waiting);
        Identity id = pendingFixture;
        if (id == null) return false;
        var pair = isCurrentTarget(id) ? id.probe.snapshot(SystemClock.uptimeMillis()) : null;
        if (pair == null) {
            pendingFixture = null;
            return false;
        }
        var selected = pair.current();
        var sample = selected.sample();
        if (pair.firstReceipt() > 0) {
            return commitWhenReady(new DisplayReceipt(id, pair.firstReceipt(), sample.mediaPtsUs(),
                    sample.untilMs(), sample, selected.nativeTicket()));
        }
        // This proves only the current surface pixels while still covered.
        // Worker may then release B; no callback or reveal is made up here.
        if (!readFixtureView(id, sample)) return isCurrentSample(id, sample);
        pendingFixture = null;
        return false;
    }

    private boolean commitWhenReady(DisplayReceipt r) {
        long want = r.surfaceTimeNs();
        if (r.sample != null) {
            if (!readFixtureView(r.id, r.sample)) return isCurrentSample(r.id, r.sample);
        } else {
            long actual = r.id.target.texture.getTimestamp();
            if (actual != want) return actual < want;
        }
        if (!canCommit(r) || r.id.target.texture.getTimestamp() != want) return false;
        int committed = HpNative.reveal(r.id.attempt, r.id.binding, r.serial, r.visibleRelease, () -> {
            if (!canCommit(r) || r.id.target.texture.getTimestamp() != want) return false;
            waiting = null;
            pendingFixture = null;
            cover.setVisibility(View.INVISIBLE);
            markSample(r.id, r.sample, HpOfflineTrace.CURRENT_REVEAL);
            return true;
        });
        if (committed == HpNative.OK) {
            video.post(() -> {
                try {
                    visible(r);
                } catch (RuntimeException failedRetirement) {
                    if (fixture != null && proof != null)
                        proof.fail(fixture.generation(), r.id.evidence.get(), r.id.probe, failedRetirement);
                    end("Android 解码器释放报错。未能完成换代验收。");
                }
            });
        }
        return committed == HpNative.WAIT && (r.sample == null ? waiting == r
                : pendingFixture == r.id && isCurrentSample(r.id, r.sample));
    }

    /** Read only the synthetic fixture. Nothing outside this method samples pixels. */
    private boolean readFixtureView(Identity id, OfflineSurfaceProbe.Sample sample) {
        if (!isCurrentSample(id, sample)) return false;
        OfflineSurfaceProbe probe = id.probe;
        long before = id.target.texture.getTimestamp();
        probe.observe(before, sample);
        // On AOSP Android 10 this synchronous read also applies a pending
        // layer update (and can latch the first useful buffer). Never require
        // the timestamp to have changed before doing this bounded read.
        android.graphics.Bitmap bitmap = null;
        probe.mark(OfflineSurfaceProbe.READBACK);
        try {
            bitmap = id.target.view.getBitmap(16, 16);
            if (bitmap == null) probe.mark(OfflineSurfaceProbe.NO_BITMAP);
            long after = id.target.texture.getTimestamp();
            probe.observe(after, sample);
            if (before != after) probe.mark(OfflineSurfaceProbe.TAG_ADVANCED_DURING_COPY);
            if (!isCurrentSample(id, sample) || after != sample.surfaceNs()) return false;
            markSample(id, sample, HpOfflineTrace.MATCHED_TEXTURE_TIME);
            // An update observed during the copy is not a stable marker
            // proof; take another snapshot on the next coalesced Main tick.
            if (bitmap == null || !sample.brackets(before, after)) return false;
            markSample(id, sample, HpOfflineTrace.LOCAL_BITMAP);
            int desired = FixtureClip.marker(sample.mediaPtsUs(), id.fixtureGeneration);
            int bits = 0;
            for (int i = 0; i < 4; i++) {
                int rgb = bitmap.getPixel((i & 1) == 0 ? 4 : 12, i < 2 ? 4 : 12);
                if (Color.red(rgb) + Color.green(rgb) + Color.blue(rgb) >= 384) bits |= 1 << i;
            }
            if (bits != desired) {
                probe.mark(OfflineSurfaceProbe.MARKER_MISMATCH);
                return false;
            }
            markSample(id, sample, HpOfflineTrace.VERIFIED_FIXTURE_MARKER);
            return true;
        } catch (IllegalStateException unavailable) {
            probe.mark(OfflineSurfaceProbe.NO_BITMAP);
            return false;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    private void visible(DisplayReceipt r) {
        if (running == null || running.id != r.id || running.committed || stopping || closed.get()
                || userIntent.get() != r.id.userIntent || r.id.target.detached.get()) return;
        running.committed = true;
        failedBuilds = 0;
        if (fixture == null) {
            tell("当前画面已进入 Android Surface。此切片不开放远程键鼠。", 0, false);
        } else if (r.id.fixtureGeneration == 1) {
            if (r.id.probe.usedSuccessor()) successorMask |= 1;
            firstFixturePassed = true;
            fixture.advanceGeneration();
            if (proof != null) proof.nextGeneration();
            fixtureDeadlineMs = SystemClock.uptimeMillis() + MAX_FIXTURE_GENERATION_MS;
            dropCodec(true);
        } else if (r.id.fixtureGeneration == 2 && firstFixturePassed && proof != null) {
            long completeIntent = r.id.userIntent + 1;
            if (!userIntent.compareAndSet(r.id.userIntent, completeIntent)) return;
            if (r.id.probe.usedSuccessor()) successorMask |= 2;
            completion = new OfflineCompletion(proof, r.id.evidence.get(), successorMask, completeIntent);
            end("本地硬解已验证：两代实际 Surface 消费，已退役。未测 Apple HP、键鼠或 HDMI。");
        }
    }

    private void dropCodec(boolean replace) {
        Running old = running;
        if (old == null) return;
        running = null;
        published = null;
        HpNative.retireCodec(old.id.attempt, old.id.binding);
        releaseCodec(old.codec);
        if (replace) requestReplacement(old.id.target);
    }

    private void releaseCodec(MediaCodec codec) {
        try {
            codec.release();
        } catch (RuntimeException failure) {
            at(Stage.RETIRE);
            platformFault = true;
            throw failure;
        }
    }

    private void requestReplacement(Target old) {
        main.post(() -> {
            if (mainTarget == old && !closed.get()) {
                putCover();
                replaceTexture();
            }
        });
    }

    private void end(String text) {
        if (stopping) return;
        if (attempt != 0) userIntent.compareAndSet(runningIntent, runningIntent + 1);
        main.post(this::putCover);
        if (attempt == 0) {
            if (!closed.get()) tell(text, 0, !platformFault);
            return;
        }
        stoppedMessage = text;
        stopping = true;
        // Both happen off Main, but stop the connection before any driver
        // operation that could delay local Surface retirement.
        HpNative.cancel(attempt);
        try {
            try {
                dropCodec(!closed.get());
            } finally {
                dropPrepared(!closed.get());
            }
        } catch (RuntimeException failedRetirement) {
            stoppedMessage = "解码器退役报错，已停止此会话。";
            if (completion != null) {
                completion.trace.fail(2, completion.evidence, failedRetirement);
                completion = null;
            }
        } finally {
            if (fixture != null) {
                fixture.close();
                fixture = null;
            }
            schedule(0);
        }
    }

    private void at(Stage phase) {
        if (proof != null && (fixture != null || phase == Stage.ASSET)) proof.at(phase);
    }

    private void nativeDetail(int status) {
        if (fixture != null && proof != null) proof.nativeReturn(status);
    }

    private void tell(String message, int choices, boolean start) {
        long owner = attempt;
        long intent = userIntent.get();
        main.post(() -> {
            if (!closed.get() && userIntent.get() == intent)
                display.update(message, choices, start, owner, intent);
        });
    }

    private void putCover() {
        waiting = null;
        pendingFixture = null;
        cover.setVisibility(View.VISIBLE);
    }

    private static int capabilities() {
        int mask = decoder(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720, 30, null) != null ? AVC : 0;
        if (decoder(MediaFormat.MIMETYPE_VIDEO_HEVC, 1280, 720, 30, null) != null) mask |= HEVC;
        return mask;
    }

    private static String decoder(String mime, int w, int h, int fps, HpOfflineTrace probe) {
        if (probe != null) probe.clearCapabilities();
        if (Build.VERSION.SDK_INT < 29) return null; // Do not infer hardware from a name.
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || !info.isHardwareAccelerated()) continue;
            try {
                var caps = info.getCapabilitiesForType(mime).getVideoCapabilities();
                if (caps != null) {
                    boolean eligible = caps.areSizeAndRateSupported(w, h, fps);
                    if (probe != null) probe.capabilities(caps, w, h, eligible);
                    if (eligible) return info.getName();
                }
            } catch (IllegalArgumentException ignored) {
                // This codec doesn't expose the MIME.
            }
        }
        return null;
    }

    private static String terminalText(int code) {
        return switch (code) {
            case 100 -> "已断开，未切换其他协议。";
            case 101 -> "主机公钥未通过独立登记校验。未发送账号凭据。";
            case 102 -> "主机没有满足 Apple 高性能模式或当前严格认证支持。未降级。";
            case 103 -> "系统账号认证未通过。";
            case 104 -> "系统未授予屏幕/控制许可。";
            case 105 -> "系统未在保护控制通道确认媒体地址。未打开 UDP。";
            case 106 -> "会话或画面恢复超时，已停。";
            case 107 -> "请选择自己已知的局域网地址。";
            case 108 -> "连接中止。未尝试其他地址或协议。";
            default -> "未完成原生连接。没有切换到 VNC 或 RDP。";
        };
    }
}
