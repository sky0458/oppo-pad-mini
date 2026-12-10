package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java RFB 3.3/3.7/3.8 + Apple ARD (3.889) connection handshake, authentication, and
 * ServerInit parser extracted from {@link RfbClient} (FR-11).
 */
final class RfbHandshake {

    record Result(boolean appleServer, int securityType, AuthMode selectedMode,
                  int width, int height, String desktopName) { }

    private RfbHandshake() { }

    static Result execute(DataInputStream in, DataOutputStream out, Object writeLock,
                          AuthMode authMode, String username, String password,
                          DesktopEvents listener) throws Exception {
        byte[] greeting = new byte[12];
        in.readFully(greeting);
        String protocol = new String(greeting, StandardCharsets.US_ASCII);
        if (!protocol.startsWith("RFB 003.") || greeting[11] != '\n') {
            throw new BusinessException(Code.PROTOCOL_ERROR);
        }
        for (int i = 8; i < 11; i++) {
            if (greeting[i] < '0' || greeting[i] > '9') {
                throw new BusinessException(Code.PROTOCOL_ERROR);
            }
        }
        int remoteMinor = Integer.parseInt(protocol.substring(8, 11));
        boolean appleServer = remoteMinor == 889;
        int minor = remoteMinor >= 8 ? 8 : remoteMinor >= 7 ? 7 : 3;
        listener.onDiagnostic(LogLevel.DEBUG, "RFB greeting=" + protocol.trim() + " negotiated=3." + minor);
        writeLocked(out, writeLock, ("RFB 003." + String.format(Locale.ROOT, "%03d", minor) + "\n")
                .getBytes(StandardCharsets.US_ASCII));

        int security;
        if (minor == 3) {
            security = in.readInt();
            listener.onDiagnostic(LogLevel.DEBUG, "RFB 3.3 server security=" + security);
            if (security == 0) throw new BusinessException(Code.AUTH_REJECTED);
        } else {
            int count = in.readUnsignedByte();
            if (count == 0) throw new BusinessException(Code.AUTH_REJECTED);
            if (count > 64) {
                throw AppleDisplayProtocol.protocolError("Invalid security type count=" + count, null);
            }
            int[] offeredTypes = new int[count];
            boolean allowNone = false, allowVnc = false, allowMac = false;
            for (int i = 0; i < count; i++) {
                int offered = in.readUnsignedByte();
                offeredTypes[i] = offered;
                if (offered == 1) allowNone = true;
                if (offered == 2) allowVnc = true;
                if (offered == 30) allowMac = true;
            }
            listener.onDiagnostic(LogLevel.DEBUG, "Server security types=" + Arrays.toString(offeredTypes));
            security = selectSecurity(authMode, username, password, allowNone, allowVnc, allowMac);
        }
        AuthMode selectedMode = switch (security) {
            case 1 -> AuthMode.AUTO;
            case 2 -> AuthMode.VNC_PASSWORD;
            case 30 -> authMode == AuthMode.MAC_CBC_COMPAT ? authMode : AuthMode.MAC_ACCOUNT;
            default -> throw new BusinessException(Code.AUTH_UNSUPPORTED);
        };
        if ((authMode != AuthMode.AUTO && authMode != selectedMode)
                || (security == 1 && (!username.isEmpty() || !password.isEmpty()))) {
            throw new BusinessException(Code.AUTH_UNSUPPORTED);
        }
        selectedMode.requireCredentials(username, password, BusinessException.AuthPhase.NEGOTIATION);
        listener.onDiagnostic(LogLevel.DEBUG, "Selected security type=" + security + " mode=" + selectedMode);
        if (minor != 3) {
            synchronized (writeLock) {
                out.writeByte(security);
                out.flush();
            }
        }
        if (security == 2) {
            byte[] challenge = new byte[16];
            in.readFully(challenge);
            writeLocked(out, writeLock, encryptChallenge(challenge, password));
        } else if (security == 30) {
            AppleDhAuth.authenticate(in, out, username, password,
                    authMode == AuthMode.MAC_CBC_COMPAT);
        }
        // SecurityResult is mandatory for authenticated types and RFB 3.8.
        if (security == 2 || security == 30 || minor == 8) {
            int result = in.readInt();
            if (result != 0) {
                // The peer's optional reason is untrusted and the rejected session is closing.
                throw BusinessException.authRejected(selectedMode);
            }
            listener.onDiagnostic(LogLevel.DEBUG, "SecurityResult=0");
        }

        synchronized (writeLock) {
            out.writeByte(1); // share desktop
            out.flush();
        }
        int fbW = in.readUnsignedShort();
        int fbH = in.readUnsignedShort();
        byte[] serverPixelFormat = new byte[16];
        in.readFully(serverPixelFormat);
        int nameLen = in.readInt();
        if (nameLen < 0 || nameLen > 1048576) {
            throw AppleDisplayProtocol.protocolError("Invalid desktop name length", null);
        }
        byte[] name = new byte[nameLen];
        in.readFully(name);
        return new Result(appleServer, security, selectedMode, fbW, fbH,
                new String(name, StandardCharsets.UTF_8));
    }

    private static int selectSecurity(AuthMode authMode, String username, String password,
                                      boolean allowNone, boolean allowVnc, boolean allowMac) {
        if (authMode.requiresUsername() && allowMac) return 30;
        if (authMode == AuthMode.VNC_PASSWORD && allowVnc) return 2;
        if (authMode == AuthMode.AUTO) {
            if (!username.isEmpty() && allowMac) return 30;
            if (!password.isEmpty() && allowVnc) return 2;
            if (username.isEmpty() && password.isEmpty() && allowNone) return 1;
            if (allowMac) return 30;
            if (allowVnc) return 2;
        }
        throw new BusinessException(Code.AUTH_UNSUPPORTED);
    }

    private static void writeLocked(DataOutputStream out, Object writeLock, byte[] data) throws IOException {
        synchronized (writeLock) {
            out.write(data);
            out.flush();
        }
    }

    /** Legacy VNC DES challenge-response, RFB SecurityType 2; password uses first 8 bytes. */
    static byte[] encryptChallenge(byte[] challenge, String password) throws Exception {
        if (challenge.length != 16) throw new IllegalArgumentException("Challenge must be 16 bytes");
        byte[] bytes = password.getBytes(StandardCharsets.ISO_8859_1);
        byte[] key = new byte[8];
        for (int i = 0; i < Math.min(8, bytes.length); i++) {
            key[i] = (byte) (Integer.reverse(bytes[i] & 0xff) >>> 24);
        }
        Cipher cipher = Cipher.getInstance("DES/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "DES"));
        return cipher.doFinal(challenge);
    }
}
