package io.github.externalvnc.app;

import android.content.Context;
import android.os.Build;

import io.github.externalvnc.BuildConfig;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

/** APK provenance and the Android system identity observed in this process. */
public record AppBuildInfo(String appName, String applicationId, String versionName, int versionCode,
                           String commitSha, String buildTime, String buildType, String worktree,
                           String androidVersion, int androidApi) {
    public static final String UNKNOWN = "UNKNOWN";
    public static final String PROJECT_URL = "https://github.com/sky0458/oppo-pad-mini";

    static AppBuildInfo read(Context context) {
        var packageManager = context.getPackageManager();
        String label = packageManager.getApplicationLabel(context.getApplicationInfo()).toString();
        JSONObject metadata = new JSONObject();
        try (var reader = new BufferedReader(new InputStreamReader(
                context.getAssets().open("external-vnc-build.json"), StandardCharsets.UTF_8))) {
            metadata = new JSONObject(reader.readLine());
        } catch (IOException | JSONException unavailable) {
            // The manifest still identifies this APK if its provenance asset cannot be read.
        }
        return new AppBuildInfo(label, BuildConfig.APPLICATION_ID, BuildConfig.VERSION_NAME,
                BuildConfig.VERSION_CODE, metadata.optString("commitSha", UNKNOWN),
                metadata.optString("buildTime", UNKNOWN), BuildConfig.BUILD_TYPE,
                metadata.optString("worktree", UNKNOWN), Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
    }

    public String shortCommit() {
        return commitSha.substring(0, Math.min(commitSha.length(), 12));
    }

    public String versionSummary() {
        return appName + " · " + applicationId + "\nApp Version: " + versionName
                + "\nVersion Code: " + versionCode + "\nBuild SHA: " + commitSha
                + "\nBuild Time: " + buildTime + "\nBuild Type: " + buildType + "\nWorktree: " + worktree;
    }

    public String diagnosticSummary() {
        return versionSummary() + "\nAndroid Version: " + androidVersion + " (API " + androidApi + ")";
    }
}
