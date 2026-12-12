package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Synchronous borrowed FD/direct buffer bridge. Never retains a pointer,
 * changes socket blocking flags, closes the FD or owns protocol state. */
public final class NativeSocketIo {
    private NativeSocketIo() { }
    private static final boolean AVAILABLE = detect();

    private static boolean detect() {
        if (!NativePixelBridge.available()) return false;
        try {
            int version = nativeVersion();
            return version == 1 || version == 2;
        }
        catch (LinkageError | SecurityException unavailable) { return false; }
    }
    public static boolean available() { return AVAILABLE; }

    public enum FailureReason {
        NATIVE_RECEIVE_FAILED, NATIVE_RECEIVE_INVALID_ARGUMENT, NATIVE_RECEIVE_INVALID_FD,
        CONNECTION_RESET, TIMEOUT, NETWORK_UNREACHABLE, CONNECTION_ABORTED, NOT_CONNECTED,
        BROKEN_PIPE, NATIVE_RECEIVE_INVALID_RESULT
    }

    /** Fixed diagnostic category only: no errno, endpoint or raw native message. */
    public static final class ReceiveFailure extends IOException {
        private static final long serialVersionUID = 1L;
        private final FailureReason reason;

        public ReceiveFailure(FailureReason reason) {
            super(reason.name());
            this.reason = reason;
        }

        public FailureReason reason() { return reason; }
    }

    static ReceiveFailure failure(int status) {
        return new ReceiveFailure(switch (status) {
            case -3 -> FailureReason.NATIVE_RECEIVE_INVALID_ARGUMENT;
            case -4 -> FailureReason.NATIVE_RECEIVE_INVALID_FD;
            case -5 -> FailureReason.CONNECTION_RESET;
            case -6 -> FailureReason.TIMEOUT;
            case -7 -> FailureReason.NETWORK_UNREACHABLE;
            case -8 -> FailureReason.CONNECTION_ABORTED;
            case -9 -> FailureReason.NOT_CONNECTED;
            case -10 -> FailureReason.BROKEN_PIPE;
            default -> FailureReason.NATIVE_RECEIVE_FAILED;
        });
    }

    /** 0 is a bounded poll timeout, -1 EOF; caller owns cancellation. */
    public static int read(int fd, ByteBuffer target) throws IOException {
        if (!AVAILABLE || fd < 0 || !target.isDirect() || target.isReadOnly()
                || target.remaining() <= 0 || target.remaining() > 65536)
            throw new ReceiveFailure(FailureReason.NATIVE_RECEIVE_INVALID_ARGUMENT);
        int count = nativeReceive(fd, target, target.position(), target.remaining());
        if (count < -1) throw failure(count);
        if (count > target.remaining()) throw new ReceiveFailure(FailureReason.NATIVE_RECEIVE_INVALID_RESULT);
        if (count > 0) target.position(target.position() + count);
        return count;
    }

    /** Local TCP metrics, not remote sender congestion or Tailscale relay RTT. */
    public static String diagnostics(int fd) {
        long[] values = new long[5];
        if (!AVAILABLE || !nativeTcpInfo(fd, values)) return "tcpInfo=unavailable";
        return "tcpInfoV=1 rttUs=" + values[0] + " rttVarUs=" + values[1]
                + " localCwnd=" + values[2] + " localRetrans=" + values[3] + " localUnacked=" + values[4];
    }

    private static native int nativeVersion();
    private static native int nativeReceive(int fd, ByteBuffer target, int offset, int length);
    private static native boolean nativeTcpInfo(int fd, long[] values);
}
