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
import io.github.externalvnc.repo.manager.rdp.RdpConnections;
import io.github.externalvnc.repo.manager.remote.RemoteConnections;
import io.github.externalvnc.service.SessionService;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DiagnosticContext;

import io.github.externalvnc.common.LogLevel;

import java.io.File;

public final class VncApplication extends Application {
    private static final String LOG_LEVEL = "log_level";
    private static final String PIXEL_BACKEND = "pixel_backend";
    private static final String EXPERIMENTAL_VULKAN = "experimental_vulkan_presentation";
    private static final String UNIFIED_VULKAN = "unified_vulkan_presentation";
    private static final String THERMAL_PROTECTION = "thermal_presentation_protection";
    private SharedPreferences settings;
    private AndroidThermalMonitor thermalMonitor;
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
        RemoteSession session = new RemoteSession(new RemoteConnections(
                new RfbConnections(connectivity, BuildConfig.RESOLUTION_DIAGNOSTIC),
                BuildConfig.RDP_CANDIDATE ? new RdpConnections(this::getNoBackupFilesDir) : null, null));
        sessions = new SessionService(session, savedProfiles, savedPasswords, preferences,
                Executors.newSingleThreadExecutor(), main::post,
                new SessionDiagnosticAdapter(this, diagnostics, this::rendererRequest),
                (context, error) -> diagnostics.log(error.code() == BusinessException.Code.INTERNAL_ERROR
                        ? LogLevel.ERROR : LogLevel.WARN, "RFB", context, false, AppLog.safeFailure(error)));
        sessions.enableNativeSurfaceDelivery();
        thermalMonitor = new AndroidThermalMonitor(this, thermal -> sessions.observeEfficiency(thermal, thermalProtection()));
        thermalMonitor.start();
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

    public io.github.externalvnc.common.RendererRequest rendererRequest() {
        return io.github.externalvnc.common.RendererRequest.of(experimentalVulkan(), unifiedVulkan());
    }

    public boolean experimentalVulkan() { return settings.getBoolean(EXPERIMENTAL_VULKAN, true); }

    public void setExperimentalVulkan(boolean enabled) {
        settings.edit().putBoolean(EXPERIMENTAL_VULKAN, enabled).apply();
    }

    public boolean unifiedVulkan() { return settings.getBoolean(UNIFIED_VULKAN, false); }

    public void setUnifiedVulkan(boolean enabled) {
        settings.edit().putBoolean(UNIFIED_VULKAN, enabled).apply();
    }

    public boolean thermalProtection() { return settings.getBoolean(THERMAL_PROTECTION, false); }

    public void changeThermalProtection(boolean enabled) {
        settings.edit().putBoolean(THERMAL_PROTECTION, enabled).apply();
        sessions.observeEfficiency(thermalMonitor.latest(), enabled);
    }

    public void setLogLevel(LogLevel level) {
        settings.edit().putString(LOG_LEVEL, level.name()).apply();
        diagnostics.setLevel(level);
    }
}
