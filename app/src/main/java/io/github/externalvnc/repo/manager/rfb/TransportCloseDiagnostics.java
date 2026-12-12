package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.TransportClose;
import io.github.externalvnc.common.TransportCloseReason;
import io.github.externalvnc.repo.manager.rfb.codec.NativeSocketIo;
import java.io.EOFException;
import java.net.SocketTimeoutException;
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
        if (cause instanceof NativeSocketIo.ReceiveFailure failure) return failure.reason().name();
        if (cause instanceof EOFException) return "END_OF_STREAM";
        if (cause instanceof SocketTimeoutException) return "TIMEOUT";
        String message = cause.getMessage();
        return switch (message == null ? "" : message.toLowerCase(Locale.ROOT)) {
            case "socket closed" -> "SOCKET_CLOSED";
            case "connection reset", "connection reset by peer" -> "CONNECTION_RESET";
            case "broken pipe" -> "BROKEN_PIPE";
            default -> "UNKNOWN";
        };
    }
}
