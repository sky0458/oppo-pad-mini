package io.github.externalvnc.repo.manager.rdp;

import java.nio.ByteBuffer;

/** Loaded only when the user selects an RDP profile. No VNC linkage. */
final class RdpNativeBridge {
    private RdpNativeBridge() { }

    private static final class Library {
        static final boolean AVAILABLE = load();

        private static boolean load() {
            try {
                System.loadLibrary("evnc_rdp");
                return nativeVersion() == 4;
            } catch (LinkageError | SecurityException unavailable) {
                return false;
            }
        }
    }

    static boolean available() { return Library.AVAILABLE; }

    private static native int nativeVersion();
    static native long nativeOpen(String host, int port, String user, String domain, String password, int width, int height,
                                  RdpCertificateVerifier verifier, String appPrivateDirectory);
    static native int nativeConnect(long handle);
    static native int nativeAwait(long handle);
    static native long nativeDescribe(long handle, int[] size);
    static native long nativeSnapshot(long handle, ByteBuffer pixels, int width, int height);
    static native boolean nativeInput(long handle, int kind, int code, int x, int y);
    static native void nativeWake(long handle);
    static native void nativeAbort(long handle);
    static native void nativeClose(long handle);
    static native long nativeOpenWindow(Object surface, int width, int height);
    static native long nativePostWindow(long window, ByteBuffer pixels, int sourceWidth, int sourceHeight,
                                        int x, int y, int width, int height);
    static native void nativeCloseWindow(long window);
}
