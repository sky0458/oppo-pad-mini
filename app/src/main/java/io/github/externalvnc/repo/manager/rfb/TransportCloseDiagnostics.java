package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.TransportClose;
import io.github.externalvnc.common.TransportCloseReason;
import java.io.EOFException;
import java.net.SocketTimeoutException;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class TransportCloseDiagnostics {
    private TransportCloseDiagnostics() { }

    static TransportCloseReason protocolFailure(BusinessException failure) {
        return switch (failure.code()) {
            case AUTH_REQUIRED, AUTH_UNSUPPORTED, AUTH_REJECTED -> TransportCloseReason.AUTHENTICATION;
            case PROTOCOL_ERROR -> TransportCloseReason.PROTOCOL;
            default -> TransportCloseReason.UNKNOWN;
        };
    }

    static void record(DesktopEvents listener, SocketProgress progress, BusinessException failure,
                       TransportCloseReason reason, TransportCloseReason requested) {
        long now = System.nanoTime();
        Throwable cause = failure == null ? null : failure.getCause();
        listener.onTransportClose(new TransportClose(reason, requested, failure == null ? null : failure.code(),
                cause == null ? "NONE" : cause.getClass().getSimpleName(), detail(cause),
                age(now, progress.lastRead), age(now, progress.lastWrite)));
    }

    private static long age(long nowNs, long sampleNs) {
        return sampleNs == 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(Math.max(0, nowNs - sampleNs));
    }

    private static String detail(Throwable cause) {
        if (cause == null) return "NONE";
        // On Android a native socket failure can surface as a generic IOException.
        // Inspect only a bounded cause chain and emit fixed tokens, never raw text.
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            String category = category(cause);
            if (!"UNKNOWN".equals(category)) return category;
        }
        return "UNKNOWN";
    }

    private static String category(Throwable cause) {
        if (cause instanceof EOFException) return "END_OF_STREAM";
        if (cause instanceof SocketTimeoutException) return "TIMEOUT";
        if (cause instanceof ClosedByInterruptException) return "CHANNEL_INTERRUPTED";
        if (cause instanceof AsynchronousCloseException) return "CHANNEL_ASYNC_CLOSED";
        if (cause instanceof ClosedChannelException) return "CHANNEL_CLOSED";
        String message = cause.getMessage();
        return switch (message == null ? "" : message.toLowerCase(Locale.ROOT)) {
            case "socket closed", "socket is closed" -> "SOCKET_CLOSED";
            case "connection reset", "connection reset by peer",
                    "read failed: econnreset (connection reset by peer)" -> "CONNECTION_RESET";
            case "broken pipe", "write failed: epipe (broken pipe)" -> "BROKEN_PIPE";
            case "software caused connection abort",
                    "read failed: econnaborted (software caused connection abort)" -> "CONNECTION_ABORTED";
            case "connection timed out", "read failed: etimedout (connection timed out)" -> "TIMEOUT";
            case "network is unreachable", "read failed: enetunreach (network is unreachable)" -> "NETWORK_UNREACHABLE";
            default -> "UNKNOWN";
        };
    }
}
