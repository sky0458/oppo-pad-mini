package io.github.externalvnc.repo.manager.rdp;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Locale;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.junit.Test;

public class RdpCertificateVerifierTest {
    @Test public void systemTrustRequiresSanAndRejectsDifferentPortsOrUntrustedChains() throws Exception {
        var context = new Certificates();
        var good = new RdpCertificateVerifier("windows.example.test", 3389, "", context.trust);
        assertTrue(good.accept(context.pem, "WINDOWS.EXAMPLE.TEST.", 3389));
        assertFalse(good.accept(context.pem, "other.example.test", 3389));
        assertFalse(good.accept(context.pem, "windows.example.test", 3390));
        assertFalse(new RdpCertificateVerifier("unused.example.test", 3389, "", context.trust)
                .accept(context.pem, "unused.example.test", 3389)); // CN doesn't override SAN.
        assertFalse(new RdpCertificateVerifier("windows.example.test", 3389, "")
                .accept(context.pem, "windows.example.test", 3389));
        assertFalse(good.accept("malformed".getBytes(StandardCharsets.US_ASCII), "windows.example.test", 3389));
    }

    @Test public void wildcardHasOneLabelAndNumericEndpointsUseIpSan() throws Exception {
        var context = new Certificates();
        assertTrue(new RdpCertificateVerifier("one.rdp.example.test", 3389, "", context.trust)
                .accept(context.pem, "one.rdp.example.test", 3389));
        assertFalse(new RdpCertificateVerifier("two.one.rdp.example.test", 3389, "", context.trust)
                .accept(context.pem, "two.one.rdp.example.test", 3389));
        assertTrue(new RdpCertificateVerifier("192.0.2.44", 3389, "", context.trust)
                .accept(context.pem, "192.0.2.44", 3389));
        assertTrue(new RdpCertificateVerifier("2001:db8::44", 3389, "", context.trust)
                .accept(context.pem, "2001:0db8:0:0:0:0:0:44", 3389));
        assertFalse(new RdpCertificateVerifier("192.0.2.45", 3389, "", context.trust)
                .accept(context.pem, "192.0.2.45", 3389));
    }

    @Test public void outOfBandPinIsExactAndNeverLearnedFromPeer() throws Exception {
        var context = new Certificates();
        StringBuilder exact = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(context.leaf.getEncoded()))
            exact.append(String.format(Locale.ROOT, "%02x", b));
        assertTrue(new RdpCertificateVerifier("private-rdp.example.test", 3389, exact.toString())
                .accept(context.pem, "private-rdp.example.test", 3389));
        var changed = new RdpCertificateVerifier("windows.example.test", 3389, "0".repeat(64), context.trust);
        assertFalse(changed.accept(context.pem, "windows.example.test", 3389)); // Never fall back to a valid CA.
        assertFalse(new RdpCertificateVerifier("private-rdp.example.test", 3389, exact.toString())
                .accept(context.pem, "different.example.test", 3389));
    }

    private static final class Certificates {
        final byte[] pem = read("test-server.pem");
        final X509Certificate leaf;
        final X509TrustManager trust;

        Certificates() throws Exception {
            var factory = CertificateFactory.getInstance("X.509");
            leaf = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(pem));
            var ca = factory.generateCertificate(new ByteArrayInputStream(read("test-ca.pem")));
            var store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            store.setCertificateEntry("only-fixture-ca", ca);
            var trustFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustFactory.init(store);
            trust = (X509TrustManager) trustFactory.getTrustManagers()[0];
        }

        private static byte[] read(String name) throws java.io.IOException {
            try (var input = Certificates.class.getResourceAsStream("/rdp/" + name)) {
                if (input == null) throw new java.io.IOException("Missing public test certificate");
                return input.readAllBytes();
            }
        }
    }
}
