package io.github.externalvnc.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.PowerManager;

/** Bounded, privacy-safe Android network and background-restriction snapshot for CONNECT lifecycle logs. */
final class NetworkDiagnosticSample {
    private NetworkDiagnosticSample() { }

    static String fields(Context context) {
        if (context == null) return "";
        ConnectivityManager connectivity = service(context, ConnectivityManager.class);
        PowerManager power = service(context, PowerManager.class);
        return networkFields(connectivity) + powerFields(context, power);
    }

    private static <T> T service(Context context, Class<T> type) {
        try {
            return context.getSystemService(type);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static String networkFields(ConnectivityManager connectivity) {
        if (connectivity == null) return " netValidated=unknown netTransports=UNKNOWN bgRestrict=UNKNOWN";
        String validated = "unknown";
        String transports = "NONE";
        String bgRestrict = restrictStatus(connectivity);
        try {
            Network active = connectivity.getActiveNetwork();
            NetworkCapabilities caps = active == null ? null : connectivity.getNetworkCapabilities(active);
            if (caps != null) {
                validated = String.valueOf(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
                transports = describeTransports(caps);
            } else {
                validated = "false";
            }
        } catch (RuntimeException unavailable) {
            validated = "unknown";
            transports = "UNKNOWN";
        }
        return " netValidated=" + validated + " netTransports=" + transports + " bgRestrict=" + bgRestrict;
    }

    private static String restrictStatus(ConnectivityManager connectivity) {
        try {
            return switch (connectivity.getRestrictBackgroundStatus()) {
                case ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED -> "DISABLED";
                case ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED -> "WHITELISTED";
                case ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED -> "ENABLED";
                default -> "UNKNOWN";
            };
        } catch (RuntimeException unavailable) {
            return "UNKNOWN";
        }
    }

    private static String describeTransports(NetworkCapabilities caps) {
        StringBuilder out = new StringBuilder(24);
        appendTransport(out, caps, NetworkCapabilities.TRANSPORT_WIFI, "WIFI");
        appendTransport(out, caps, NetworkCapabilities.TRANSPORT_CELLULAR, "CELLULAR");
        appendTransport(out, caps, NetworkCapabilities.TRANSPORT_ETHERNET, "ETHERNET");
        appendTransport(out, caps, NetworkCapabilities.TRANSPORT_VPN, "VPN");
        return out.length() == 0 ? "OTHER" : out.toString();
    }

    private static void appendTransport(StringBuilder out, NetworkCapabilities caps, int transport, String token) {
        if (!caps.hasTransport(transport)) return;
        if (out.length() > 0) out.append('+');
        out.append(token);
    }

    private static String powerFields(Context context, PowerManager power) {
        if (power == null) return " powerSave=unknown idleMode=unknown batteryOpt=UNKNOWN";
        String save = "unknown";
        String idle = "unknown";
        String battery = "UNKNOWN";
        try {
            save = String.valueOf(power.isPowerSaveMode());
            idle = String.valueOf(power.isDeviceIdleMode());
            battery = power.isIgnoringBatteryOptimizations(context.getPackageName()) ? "IGNORED" : "RESTRICTED";
        } catch (RuntimeException ignored) {
            // Retain bounded unknown tokens on restricted platforms.
        }
        return " powerSave=" + save + " idleMode=" + idle + " batteryOpt=" + battery;
    }
}
