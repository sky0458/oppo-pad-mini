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
        try { return nativeVersion() == 1; }
        catch (LinkageError | SecurityException unavailable) { return false; }
    }
    public static boolean available() { return AVAILABLE; }

    private static final String[] ERROR_MESSAGES = {
            "Native socket receive failed",
            "Native socket receive failed",
            "Native socket receive failed",
            "native receive: ECONNABORTED",
            "native receive: ECONNRESET",
            "native receive: ETIMEDOUT",
            "native receive: ENETUNREACH",
            "native receive: EHOSTUNREACH",
            "native receive: EPIPE",
            "native receive: ENOTCONN",
            "native receive: EPERM",
            "native receive: ENETDOWN"
    };

    /** 0 is a bounded poll timeout, -1 EOF; caller owns cancellation. */
    public static int read(int fd, ByteBuffer target) throws IOException {
        if (!AVAILABLE || fd < 0 || !target.isDirect() || target.isReadOnly()
                || target.remaining() <= 0 || target.remaining() > 65536)
            throw new IOException("Invalid native socket receive");
        int count = nativeReceive(fd, target, target.position(), target.remaining());
        if (count < -1 || count > target.remaining()) throw new IOException(errorMessage(count));
        if (count > 0) target.position(target.position() + count);
        return count;
    }

    static String errorMessage(int code) {
        int index = -code;
        return index >= 0 && index < ERROR_MESSAGES.length ? ERROR_MESSAGES[index] : ERROR_MESSAGES[0];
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
