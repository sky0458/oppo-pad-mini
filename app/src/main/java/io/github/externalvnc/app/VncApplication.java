package io.github.externalvnc.app;

import android.app.Application;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;
import io.github.externalvnc.BuildConfig;
import java.util.concurrent.Executors;
import io.github.externalvnc.domain.RemoteSession;
import io.github.externalvnc.domain.SavedProfiles;
import io.github.externalvnc.domain.ViewerPreferences;
import io.github.externalvnc.repo.database.LocalViewerSettings;
import io.github.externalvnc.domain.SavedPasswords;
import io.github.externalvnc.repo.database.ProfileRepository;
import io.github.externalvnc.repo.database.CredentialVault;
import io.github.externalvnc.service.ProfileService;
import io.github.externalvnc.repo.manager.rfb.RfbConnections;
import io.github.externalvnc.service.SessionService;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DiagnosticContext;

import io.github.externalvnc.common.LogLevel;

import java.io.File;

public final class VncApplication extends Application {
    private static final String LOG_LEVEL = "log_level";
    private static final String PIXEL_BACKEND = "pixel_backend";
    private SharedPreferences settings;
    private AppBuildInfo buildInfo;
    private AppLog diagnostics;
    private SessionService sessions;
    private ProfileService profiles;

    @Override public void onCreate() {
        super.onCreate();
        settings = getSharedPreferences("diagnostics", MODE_PRIVATE);
        System.setProperty("externalvnc.pixelBackend", pixelBackend());
        buildInfo = AppBuildInfo.read(this);
        diagnostics = new AppLog(new File(getFilesDir(), "diagnostics"),
                LogLevel.fromPreference(settings.contains(LOG_LEVEL) ? settings.getAll().get(LOG_LEVEL) : LogLevel.DEBUG.name()),
                buildInfo,
                error -> Log.e("ExternalVNC", "Could not write app diagnostics"));
        diagnostics.log(LogLevel.INFO, "APP", DiagnosticContext.APP, true,
                "event=APP_START androidApi=" + buildInfo.androidApi() + " android=" + buildInfo.androidVersion());
        SavedProfiles savedProfiles = new SavedProfiles(new ProfileRepository(this));
        SavedPasswords savedPasswords = new SavedPasswords(new CredentialVault(this));
        ViewerPreferences preferences = new ViewerPreferences(new LocalViewerSettings(this));
        profiles = new ProfileService(savedProfiles, savedPasswords, preferences);
        Handler main = new Handler(Looper.getMainLooper());
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        RemoteSession session = new RemoteSession(new RfbConnections(connectivity, BuildConfig.RESOLUTION_DIAGNOSTIC));
        sessions = new SessionService(session, savedProfiles, savedPasswords, preferences,
                Executors.newSingleThreadExecutor(), main::post,
                new SessionService.DiagnosticLog() {
                    @Override public void accept(LogLevel level, String category, String message) {
                        diagnostics.log(level, category, message);
                    }

                    @Override public boolean includes(LogLevel level) { return diagnostics.level().includes(level); }

                    @Override public long presenterThreadCpuNs() {
                        return diagnostics.level().includes(LogLevel.DEBUG) ? android.os.Debug.threadCpuTimeNanos() : -1;
                    }

                    @Override public boolean frameTraceEnabled() {
                        return BuildConfig.RESOLUTION_DIAGNOSTIC && diagnostics.level() == LogLevel.DEBUG;
                    }

                    @Override public void accept(LogLevel level, String category, DiagnosticContext context,
                                                  boolean essential, String message) {
                        if ("FRAME_PERFORMANCE".equals(category) && diagnostics.level().includes(level)) {
                            message += " nativeHeapBytes=" + android.os.Debug.getNativeHeapAllocatedSize()
                                    + " artGcCount=" + artStat("art.gc.gc-count")
                                    + " artGcTimeMs=" + artStat("art.gc.gc-time")
                                    + SustainedDeviceSample.fields(VncApplication.this);
                        }
                        diagnostics.log(level, category, context, essential, message);
                    }
                },
                (context, error) -> diagnostics.log(error.code() == BusinessException.Code.INTERNAL_ERROR
                        ? LogLevel.ERROR : LogLevel.WARN, "RFB", context, false, AppLog.safeFailure(error)));
        sessions.enableNativeSurfaceDelivery();
        observeDefaultNetwork(connectivity, main);
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                diagnostics.crash(error);
            } finally {
                if (previous != null) previous.uncaughtException(thread, error);
            }
        });
    }

    private void observeDefaultNetwork(ConnectivityManager connectivity, Handler main) {
        if (connectivity != null) {
            try {
                connectivity.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                    private Network currentDefault;

                    @Override public void onAvailable(Network network) {
                        if (network.equals(currentDefault)) return;
                        var change = currentDefault == null ? SessionService.DefaultNetworkChange.AVAILABLE
                                : SessionService.DefaultNetworkChange.CHANGED;
                        currentDefault = network;
                        sessions.defaultNetworkChanged(change);
                    }

                    @Override public void onLost(Network network) {
                        if (!network.equals(currentDefault)) return;
                        currentDefault = null;
                        sessions.defaultNetworkChanged(SessionService.DefaultNetworkChange.LOST);
                    }
                }, main);
            } catch (SecurityException error) {
                diagnostics.log(LogLevel.WARN, "QUALITY", "Android network change callback unavailable");
            }
        }
    }

    public AppBuildInfo buildInfo() { return buildInfo; }

    private static String artStat(String name) {
        String value = android.os.Debug.getRuntimeStat(name);
        return value == null ? "N/A" : value;
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (sessions != null) sessions.trimFrameBuffers();
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        if (sessions != null) sessions.trimFrameBuffers();
    }

    public ProfileService profiles() { return profiles; }

    public SessionService sessions() { return sessions; }

    public AppLog diagnostics() {
        return diagnostics;
    }

    public String pixelBackend() {
        String policy = settings.getString(PIXEL_BACKEND, "AUTO");
        return "JAVA_REFERENCE".equals(policy) || "NATIVE_REQUIRED".equals(policy) ? policy : "AUTO";
    }

    public void setPixelBackend(String policy) {
        if (!java.util.List.of("AUTO", "JAVA_REFERENCE", "NATIVE_REQUIRED").contains(policy))
            throw new IllegalArgumentException("Invalid pixel backend");
        settings.edit().putString(PIXEL_BACKEND, policy).apply();
        System.setProperty("externalvnc.pixelBackend", policy);
    }

    public void setLogLevel(LogLevel level) {
        settings.edit().putString(LOG_LEVEL, level.name()).apply();
        diagnostics.setLevel(level);
    }
}
