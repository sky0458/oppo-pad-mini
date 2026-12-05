import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;
import io.github.externalvnc.common.ViewerSettings;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.PasswordStore;
import io.github.externalvnc.repo.ProfileStore;
import io.github.externalvnc.repo.ViewerSettingsStore;
import io.github.externalvnc.repo.manager.rfb.RfbClient;
import io.github.externalvnc.service.SessionService;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Real session and transport feeding a JVM pixel surface from the serialized output executor. */
final class LoopbackViewer implements AutoCloseable {
    private final ExecutorService ui = Executors.newSingleThreadExecutor();
    private final SessionService service;
    private final CountDownLatch readerFinished = new CountDownLatch(1);
    private int[] image;
    private long binding;

    LoopbackViewer(String host, int port, int fps, Executor reader,
                   Runnable onFrame, Consumer<BusinessException> failure) throws Exception {
        var profile = new ConnectionProfile("bench", "bench", host, port, "", AuthMode.AUTO,
                ConnectionMode.DIRECT, 0, 0);
        var profiles = new SavedProfiles(new ProfileStore() {
            @Override public List<ConnectionProfile> list() { return List.of(profile); }
            @Override public ConnectionProfile find(String id) { return profile; }
            @Override public String defaultId() { return profile.id; }
            @Override public void upsert(ConnectionProfile value) { }
            @Override public void makeDefault(String id) { }
            @Override public void remove(String id) { }
        });
        var passwords = new SavedPasswords(new PasswordStore() {
            @Override public boolean hasSavedPassword(String id) { return false; }
            @Override public String load(String id) { return null; }
            @Override public void save(String id, String password) { }
            @Override public void remove(String id) { }
        });
        var preferences = new ViewerPreferences(new ViewerSettingsStore() {
            @Override public ViewerSettings read(ViewerSettings defaults) {
                return defaults.withQuality(new QualitySettings(QualityMode.AUTO, fps, 0,
                        QualitySettings.Color.RGB565, false));
            }
            @Override public void save(ViewerSettings settings) { }
        });
        var remote = new RemoteSession((p, username, password, auth, events) ->
                new RfbClient(p.host, p.port, username, password, auth, events));
        Executor trackedReader = task -> reader.execute(() -> {
            try {
                task.run();
            } finally {
                readerFinished.countDown();
            }
        });
        service = new SessionService(remote, profiles, passwords, preferences, trackedReader, ui,
                (level, category, message) -> { }, failure);
        ui.submit(() -> {
            service.attach(new SessionService.Observer() {
                @Override public void onState(SessionService.State state) { }
                @Override public void onCursor(int x, int y) { }
                @Override public void onDisplaysChanged() { }
                @Override public void onFrame(SessionService.Frame frame) {
                    long started = System.nanoTime();
                    apply(frame);
                    service.frameApplied(frame, System.nanoTime() - started);
                    service.frameDrawn(frame.epoch, frame.generation, frame.sequence);
                    service.focus(true);
                    onFrame.run();
                }
            });
            service.start(profile.id, null);
            service.setOutputState(FramePipelineProgress.OutputType.PAD, ++binding, true, false);
        }).get(4, TimeUnit.SECONDS);
    }

    private void apply(SessionService.Frame frame) {
        if (image == null || image.length != frame.width * frame.height) image = new int[frame.width * frame.height];
        if (frame.pixels != null) {
            System.arraycopy(frame.pixels, 0, image, 0, image.length);
            return;
        }
        for (var region : frame.regions) {
            for (int row = 0; row < region.height; row++) {
                System.arraycopy(region.argb, row * region.width, image,
                        (region.y + row) * frame.width + region.x, region.width);
            }
        }
    }

    boolean key(int symbol, boolean down) throws Exception {
        return ui.submit(() -> service.key(symbol, down)).get(4, TimeUnit.SECONDS);
    }

    void refreshAndSwitchOutput() throws Exception {
        ui.submit(() -> {
            FramePipelineProgress.OutputType type = ++binding % 2 == 0
                    ? FramePipelineProgress.OutputType.HDMI : FramePipelineProgress.OutputType.PAD;
            service.setOutputState(type, binding, true, false);
            if (!service.refreshAndRebuild()) throw new IllegalStateException("Refresh rejected on active viewer");
        }).get(4, TimeUnit.SECONDS);
    }

    @Override public void close() throws Exception {
        try {
            ui.submit(service::disconnect).get(4, TimeUnit.SECONDS);
            if (!readerFinished.await(4, TimeUnit.SECONDS)) throw new IllegalStateException("Reader did not stop");
        } finally {
            ui.shutdown();
            if (!ui.awaitTermination(4, TimeUnit.SECONDS)) throw new IllegalStateException("UI executor leaked");
        }
    }
}
