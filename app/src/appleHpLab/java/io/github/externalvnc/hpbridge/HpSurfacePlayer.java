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

/** One Android codec owner; Main owns the window and never joins the worker. */
final class HpSurfacePlayer {
    interface Status {
        void update(String text, int choices, boolean canStart, long owner, long intent);
    }

    private static final long POLL_VIDEO_MS = 7;
    private static final long POLL_CONTROL_MS = 32;
    private static final long MAX_FIRST_FRAME_MS = 4_000;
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
    private boolean firstFixturePassed;
    private volatile Identity published;

    private record DisplayReceipt(Identity id, long serial, long pts, long untilMs) { }

    private static final class Target {
        final TextureView view;
        final SurfaceTexture texture;
        final Surface surface;
        final AtomicBoolean detached = new AtomicBoolean();
        boolean used; // worker only
        long textureTimestamp = Long.MIN_VALUE; // main only
        Target(TextureView view, SurfaceTexture texture) {
            this.view = view;
            this.texture = texture;
            surface = new Surface(texture);
        }
    }

    private record Identity(long attempt, long binding, Target target, long userIntent, boolean fixture, int fixtureGeneration) { }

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
        long intent = userIntent.incrementAndGet();
        putCover();
        video.post(() -> {
            if (intent != userIntent.get() || !canOpen()) return;
            try {
                fixture = FixtureClip.open(context.getApplicationContext());
                long id = HpNative.openFixture(fixture.sps(), fixture.pps());
                if (id > 0) {
                    failedBuilds = 0;
                    firstFixturePassed = false;
                } else {
                    fixture.close();
                    fixture = null;
                }
                begin(id, intent);
            } catch (IOException | RuntimeException e) {
                tell("本地测试素材不可用。没有连接任何电脑。", 0, true);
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
                mine.textureTimestamp = t.getTimestamp();
                if (waiting != null) commitWhenReady(waiting);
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
        if (status == HpNative.VIDEO && target != null && !target.detached.get()) {
            try {
                if (fixture != null && (running != null || prepared != null || !target.used)) fixture.pump(attempt, running == null);
                stepCodec();
            } catch (IOException | RuntimeException e) {
                end("Android 解码或验证失败，未报告成功。");
            }
        }
        if (attempt != 0) schedule(stopping || status != HpNative.VIDEO ? POLL_CONTROL_MS : POLL_VIDEO_MS);
    }

    private void stepCodec() throws IOException {
        if (prepared != null && (prepared.target != target || prepared.target.detached.get() ||
                SystemClock.uptimeMillis() >= prepared.until)) {
            dropPrepared(true);
            if (++failedBuilds > 3) throw new IOException("No fresh unit for hardware decoder");
            return;
        }
        if (running != null && (target != running.id.target ||
                HpNative.current(attempt, running.id.binding) != HpNative.OK)) {
            dropCodec(true);
            return;
        }
        if (running != null) {
            drain(running);
            if (!running.committed && SystemClock.uptimeMillis() >= running.firstFrameDeadline) {
                throw new IOException("Current generation did not reach Surface consumption");
            }
        }
        int result = HpNative.poll(attempt, offer);
        if (result == HpNative.WAIT) return;
        if (result != HpNative.OK) {
            if (result == HpNative.CLOSED || result == HpNative.STALE) return;
            throw new IOException("Invalid native delivery");
        }
        if (running == null) {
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
        if (offer[3] <= 0 || offer[3] > MAX_CODEC_INPUT) throw new IOException("Input size outside first-run mode");
        int slot = running.codec.dequeueInputBuffer(0);
        if (slot < 0) return;
        ByteBuffer dst = running.codec.getInputBuffer(slot);
        if (dst == null || !dst.isDirect()) throw new IOException("No hardware codec input buffer");
        if (HpNative.submit(attempt, running.id.binding, offer[0], running.codec, slot, dst) != HpNative.OK) {
            dropCodec(true); // An uncertain/retired input slot is never reused.
            if (++failedBuilds > 3) throw new IOException("Decoder cannot start a valid chain");
            return;
        }
        drain(running);
    }

    private void prepare(long lease, int codecNumber, long formatId) throws IOException {
        String type = switch (codecNumber) {
            case AVC -> MediaFormat.MIMETYPE_VIDEO_AVC;
            case HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC;
            default -> throw new IOException("Invalid native codec mode");
        };
        int w = fixture == null ? 1280 : 64;
        int h = fixture == null ? 720 : 64;
        int fps = fixture == null ? 30 : 8;
        String codecName = decoder(type, w, h, fps);
        if (codecName == null) throw new IOException("No checked hardware decoder for this mode");
        MediaFormat format = MediaFormat.createVideoFormat(type, w, h);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_CODEC_INPUT);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        for (int part = 0; part < (codecNumber == AVC ? 2 : 1); part++) {
            ByteBuffer buffer = ByteBuffer.allocateDirect(HpNative.CSD_BYTES);
            int size = HpNative.csd(attempt, lease, part, buffer);
            if (size <= 0) {
                HpNative.badFormat(attempt, lease);
                return;
            }
            buffer.limit(size);
            format.setByteBuffer("csd-" + part, buffer);
        }
        Target chosen = target;
        MediaCodec codec = MediaCodec.createByCodecName(codecName);
        boolean kept = false;
        try {
            chosen.used = true;
            codec.configure(format, chosen.surface, null, 0);
            codec.start();
            if (chosen.detached.get()) return;
            // A cold codec start can exceed the compressed AU's 150 ms
            // budget. Retain an *empty* codec for a fresh anchor with identical
            // CSD, never retain or submit the expired compressed bytes.
            prepared = new Prepared(codec, chosen, formatId, w, h,
                    SystemClock.uptimeMillis() + MAX_FIRST_FRAME_MS);
            kept = true;
        } finally {
            if (!kept) releaseCodec(codec);
        }
    }

    private void bindPrepared(long lease) {
        Prepared ready = prepared;
        if (ready == null || ready.target.detached.get()) return;
        long binding = HpNative.bind(attempt, lease);
        if (binding <= 0) return;
        Identity id = new Identity(attempt, binding, ready.target, runningIntent, fixture != null,
                fixture == null ? 0 : fixture.generation());
        Running fresh = new Running(id, ready.codec, ready.width, ready.height);
        try {
            ready.codec.setOnFrameRenderedListener((actual, pts, ns) -> onRendered(fresh, actual, pts), video);
        } catch (RuntimeException error) {
            HpNative.retireCodec(attempt, binding);
            throw error;
        }
        prepared = null;
        running = fresh;
        published = id;
    }

    private void dropPrepared(boolean replace) {
        Prepared discarded = prepared;
        if (discarded == null) return;
        prepared = null;
        releaseCodec(discarded.codec);
        if (replace) requestReplacement(discarded.target);
    }

    private void drain(Running r) throws IOException {
        for (int i = 0; i < 4; i++) {
            int slot = r.codec.dequeueOutputBuffer(r.info, 0);
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat out = r.codec.getOutputFormat();
                int width = out.getInteger(MediaFormat.KEY_WIDTH), height = out.getInteger(MediaFormat.KEY_HEIGHT);
                if (out.containsKey("crop-right") && out.containsKey("crop-left") &&
                        out.containsKey("crop-bottom") && out.containsKey("crop-top")) {
                    width = out.getInteger("crop-right") - out.getInteger("crop-left") + 1;
                    height = out.getInteger("crop-bottom") - out.getInteger("crop-top") + 1;
                }
                if (width != r.width || height != r.height) throw new IOException("Unconfirmed screen geometry");
                r.outputValidated = true;
                continue;
            }
            if (slot < 0) return;
            int result = !r.outputValidated || r.info.size <= 0 ||
                    (r.info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    ? HpNative.STALE
                    : HpNative.releaseOutput(attempt, r.id.binding, r.info.presentationTimeUs, r.codec, slot);
            if (result == HpNative.FAILED) throw new IOException("Ambiguous platform Surface release");
            if (result != HpNative.OK) r.codec.releaseOutputBuffer(slot, false);
        }
    }

    private void onRendered(Running owner, MediaCodec actual, long pts) {
        if (running != owner || owner.codec != actual || published != owner.id ||
                owner.id.target.detached.get() || pts < 0 || pts > Long.MAX_VALUE / 1_000L) return;
        long serial = HpNative.rendered(attempt, owner.id.binding, pts);
        if (serial > 0 && !owner.committed) {
            DisplayReceipt result = new DisplayReceipt(owner.id, serial, pts, SystemClock.uptimeMillis() + 500);
            main.post(() -> commitWhenReady(result));
        }
    }

    private boolean canCommit(DisplayReceipt r) {
        return !closed.get() && userIntent.get() == r.id.userIntent && published == r.id &&
                mainTarget == r.id.target && !r.id.target.detached.get() &&
                SystemClock.uptimeMillis() < r.untilMs;
    }

    private void commitWhenReady(DisplayReceipt r) {
        if (!canCommit(r)) {
            if (waiting == r) waiting = null;
            return;
        }
        waiting = r;
        // This texture was freshly created for this one codec. A submit ACK,
        // stale buffer or callback alone cannot satisfy this consumer check.
        if (mainTarget.textureTimestamp != r.pts * 1_000L) return;
        if (r.id.fixture && !verifyMarker(r)) return;
        boolean[] revealed = {false};
        int committed = HpNative.reveal(r.id.attempt, r.id.binding, r.serial, () -> {
            if (!canCommit(r) || mainTarget.textureTimestamp != r.pts * 1_000L) return;
            waiting = null;
            cover.setVisibility(View.INVISIBLE);
            revealed[0] = true;
        });
        if (committed == HpNative.OK && revealed[0]) {
            video.post(() -> {
                try {
                    visible(r);
                } catch (RuntimeException failedRetirement) {
                    end("Android 解码器释放报错。未能完成换代验收。");
                }
            });
        } else if (committed == HpNative.WAIT) {
            main.postDelayed(() -> {
                if (waiting == r) commitWhenReady(r);
            }, 16);
        }
    }

    private boolean verifyMarker(DisplayReceipt receipt) {
        int desired = FixtureClip.marker(receipt.pts, receipt.id.fixtureGeneration);
        if (desired < 0) return false;
        // Read actual locally generated pixels only from the deliberate
        // hardware test. Remote output is never read back from the Surface.
        android.graphics.Bitmap bitmap;
        try {
            bitmap = receipt.id.target.view.getBitmap(16, 16);
        } catch (IllegalStateException unavailable) {
            return false;
        }
        if (bitmap == null) return false;
        try {
            int bits = 0;
            for (int i = 0; i < 4; i++) {
                int rgb = bitmap.getPixel((i & 1) == 0 ? 4 : 12, i < 2 ? 4 : 12);
                if (Color.red(rgb) + Color.green(rgb) + Color.blue(rgb) >= 384) bits |= 1 << i;
            }
            return bits == desired;
        } finally {
            bitmap.recycle();
        }
    }

    private void visible(DisplayReceipt r) {
        if (running == null || running.id != r.id) return;
        running.committed = true;
        failedBuilds = 0;
        if (fixture == null) {
            tell("当前画面已进入 Android Surface。此切片不开放远程键鼠。", 0, false);
        } else if (r.id.fixtureGeneration == 1) {
            firstFixturePassed = true;
            fixture.advanceGeneration();
            dropCodec(true);
        } else if (r.id.fixtureGeneration == 2 && firstFixturePassed) {
            tell("本地硬解已验证：两代实际 Surface 消费；旧显示已退役。未测 Apple HP、键鼠或 HDMI。", 0, false);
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
        } catch (RuntimeException ignored) {
            stoppedMessage = "解码器退役报错，已停止此会话。";
        } finally {
            if (fixture != null) {
                fixture.close();
                fixture = null;
            }
            schedule(0);
        }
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
        cover.setVisibility(View.VISIBLE);
    }

    private static int capabilities() {
        int mask = decoder(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720, 30) != null ? AVC : 0;
        if (decoder(MediaFormat.MIMETYPE_VIDEO_HEVC, 1280, 720, 30) != null) mask |= HEVC;
        return mask;
    }

    private static String decoder(String mime, int w, int h, int fps) {
        if (Build.VERSION.SDK_INT < 29) return null; // Do not infer hardware from a name.
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || !info.isHardwareAccelerated()) continue;
            try {
                var caps = info.getCapabilitiesForType(mime).getVideoCapabilities();
                if (caps != null && caps.areSizeAndRateSupported(w, h, fps)) return info.getName();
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
