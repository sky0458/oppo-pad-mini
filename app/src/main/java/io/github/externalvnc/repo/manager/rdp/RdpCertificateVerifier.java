package io.github.externalvnc.repo.manager.rdp;

import java.io.ByteArrayInputStream;
import java.net.IDN;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** No certificate is learned from the wire or written to persistent storage. */
final class RdpCertificateVerifier {
    private static final int MAX_PEM = 96 * 1024;
    private final Host expected;
    private final int port;
    private final byte[] sha256Pin;
    private final X509TrustManager trust;

    RdpCertificateVerifier(String host, int port, String optionalPin) throws GeneralSecurityException {
        this(host, port, optionalPin, optionalPin.isEmpty() ? systemTrust() : null);
    }

    RdpCertificateVerifier(String host, int port, String optionalPin, X509TrustManager trust) {
        expected = Host.parse(host);
        this.port = port;
        sha256Pin = pinBytes(optionalPin);
        this.trust = trust;
    }

    /** Invoked by FreeRDP before CredSSP. Any unknown or changed proof is fatal. */
    boolean accept(byte[] pem, String reportedHost, int reportedPort) {
        if (pem == null || pem.length == 0 || pem.length > MAX_PEM || reportedHost == null || reportedPort != port) return false;
        try {
            if (!expected.equals(Host.parse(reportedHost))) return false;
            X509Certificate[] chain = read(pem);
            X509Certificate leaf = chain[0];
            leaf.checkValidity();
            if (sha256Pin.length != 0) {
                return MessageDigest.isEqual(sha256Pin, MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded()));
            }
            if (trust == null || !matches(leaf, expected)) return false;
            trust.checkServerTrusted(chain, leaf.getPublicKey().getAlgorithm());
            return true;
        } catch (GeneralSecurityException | IllegalArgumentException rejected) {
            return false;
        }
    }

    private static X509Certificate[] read(byte[] pem) throws GeneralSecurityException {
        var certificates = CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(pem));
        if (certificates.isEmpty() || certificates.size() > 16) throw new java.security.cert.CertificateException();
        List<X509Certificate> chain = new ArrayList<>(certificates.size());
        for (var certificate : certificates) {
            if (!(certificate instanceof X509Certificate x509)) throw new java.security.cert.CertificateException();
            chain.add(x509);
        }
        return chain.toArray(new X509Certificate[0]);
    }

    private static boolean matches(X509Certificate cert, Host host) throws java.security.cert.CertificateException {
        var names = cert.getSubjectAlternativeNames();
        if (names == null) return false; // No legacy common-name fallback.
        for (var entry : names) {
            if (entry.size() < 2 || !(entry.get(0) instanceof Integer kind)) continue;
            Object value = entry.get(1);
            if (kind == 7 && host.ip() && matchIp(host, value)) return true;
            if (kind == 2 && !host.ip() && value instanceof String dns && matchDns(host.value(), dns)) return true;
        }
        return false;
    }

    private static boolean matchIp(Host host, Object value) {
        try {
            if (value instanceof byte[] ip) return host.value().equals(bytesToHex(ip));
            return value instanceof String addr && host.equals(Host.parse(addr));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean matchDns(String host, String pattern) {
        try {
            if (!pattern.startsWith("*.")) return host.equals(Host.dns(pattern));
            String suffix = Host.dns(pattern.substring(2));
            int dot = host.indexOf('.');
            return dot > 0 && suffix.indexOf('.') > 0 && !host.startsWith("xn--")
                    && host.substring(dot + 1).equals(suffix);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static byte[] pinBytes(String pin) {
        if (pin.isEmpty()) return new byte[0];
        if (!pin.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("Invalid certificate fingerprint");
        byte[] result = new byte[32];
        for (int i = 0; i < result.length; i++) result[i] = (byte) Integer.parseInt(pin.substring(2 * i, 2 * i + 2), 16);
        return result;
    }

    private static String bytesToHex(byte[] data) {
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            out[i * 2] = Character.forDigit((data[i] & 255) >>> 4, 16);
            out[i * 2 + 1] = Character.forDigit(data[i] & 15, 16);
        }
        return new String(out);
    }

    private static X509TrustManager systemTrust() throws GeneralSecurityException {
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        for (var manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) return x509;
        }
        throw new GeneralSecurityException("Missing system certificate verifier");
    }

    private record Host(String value, boolean ip) {
        static Host parse(String input) {
            String host = input.startsWith("[") && input.endsWith("]") ? input.substring(1, input.length() - 1) : input;
            boolean v4 = host.matches("[0-9]+(?:\\.[0-9]+){3}");
            if (!v4 && !host.contains(":")) return new Host(dns(host), false);
            if (!v4 && !host.matches("[A-Fa-f0-9:.]+")) throw new IllegalArgumentException("Invalid IP address");
            // getByName is used only for syntactically numeric addresses, not DNS.
            try { return new Host(bytesToHex(InetAddress.getByName(host).getAddress()), true); }
            catch (UnknownHostException invalid) { throw new IllegalArgumentException("Invalid IP address", invalid); }
        }

        static String dns(String hostname) {
            String ascii = IDN.toASCII(hostname, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            if (ascii.endsWith(".")) ascii = ascii.substring(0, ascii.length() - 1);
            if (ascii.isEmpty() || ascii.length() > 253) throw new IllegalArgumentException("Invalid domain");
            return ascii;
        }
    }
}
