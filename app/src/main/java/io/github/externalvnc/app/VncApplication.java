package io.github.externalvnc.app;

import android.app.Application;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;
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

import io.github.externalvnc.common.LogLevel;

import java.io.File;

public final class VncApplication extends Application {
    private static final String LOG_LEVEL = "log_level";
    private SharedPreferences settings;
    private AppLog diagnostics;
    private SessionService sessions;
    private ProfileService profiles;

    @Override public void onCreate() {
        super.onCreate();
        settings = getSharedPreferences("diagnostics", MODE_PRIVATE);
        diagnostics = new AppLog(new File(getFilesDir(), "diagnostics"),
                LogLevel.fromPreference(settings.getAll().get(LOG_LEVEL)),
                error -> Log.e("ExternalVNC", "Could not write app diagnostics"));
        SavedProfiles savedProfiles = new SavedProfiles(new ProfileRepository(this));
        SavedPasswords savedPasswords = new SavedPasswords(new CredentialVault(this));
        ViewerPreferences preferences = new ViewerPreferences(new LocalViewerSettings(this));
        profiles = new ProfileService(savedProfiles, savedPasswords, preferences);
        Handler main = new Handler(Looper.getMainLooper());
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        RemoteSession session = new RemoteSession(new RfbConnections(connectivity));
        sessions = new SessionService(session, savedProfiles, savedPasswords, preferences,
                Executors.newSingleThreadExecutor(), main::post,
                diagnostics::log,
                error -> diagnostics.log(error.code() == BusinessException.Code.INTERNAL_ERROR
                        ? LogLevel.ERROR : LogLevel.WARN, "RFB", AppLog.safeFailure(error)));
        if (connectivity != null) {
            try {
                connectivity.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) { sessions.defaultNetworkChanged(); }
                    @Override public void onLost(Network network) { sessions.defaultNetworkChanged(); }
                }, main);
            } catch (SecurityException error) {
                diagnostics.log(LogLevel.WARN, "QUALITY", "Android network change callback unavailable");
            }
        }
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                diagnostics.crash(error);
            } finally {
                if (previous != null) previous.uncaughtException(thread, error);
            }
        });
        diagnostics.log(LogLevel.INFO, "APP", "Application started");
    }

    public ProfileService profiles() { return profiles; }

    public SessionService sessions() { return sessions; }

    public AppLog diagnostics() {
        return diagnostics;
    }

    public void setLogLevel(LogLevel level) {
        settings.edit().putString(LOG_LEVEL, level.name()).apply();
        diagnostics.setLevel(level);
    }
}
