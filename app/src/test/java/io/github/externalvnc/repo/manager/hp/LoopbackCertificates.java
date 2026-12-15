package io.github.externalvnc.repo.manager.hp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** One ephemeral test CA; issue distinct, equally trusted leaves for the same loopback IP. */
final class LoopbackCertificates {
    static final String TLS = "TLSv1.3";
    // Robolectric can change the host JVM's provider order. Use the CI JDK's JSSE
    // provider in this fixture without modifying process-wide security settings.
    private static final String JSSE = "SunJSSE";
    private static final String PASSWORD_ENV = "FIXTURE_STORE_PASSWORD";
    private final String password = UUID.randomUUID().toString();
    private final Path issuerStore;
    private final Certificate issuer;
    private final TrustManagerFactory trust;

    LoopbackCertificates(Path temporaryDirectory) throws Exception {
        issuerStore = temporaryDirectory.resolve("issuer.p12");
        keytool(issuerStore, "-genkeypair", "-alias", "issuer", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=Temporary Test CA", "-ext", "BC:critical=ca:true", "-ext", "KU:critical=keyCertSign");
        issuer = load(issuerStore).getCertificate("issuer");
        var anchors = KeyStore.getInstance("PKCS12");
        anchors.load(null, null);
        anchors.setCertificateEntry("issuer", issuer);
        trust = TrustManagerFactory.getInstance("PKIX", JSSE);
        trust.init(anchors);
    }

    record Identity(SSLContext server, byte[] pin) { }

    Identity issue() throws Exception {
        Path dir = Files.createTempDirectory(issuerStore.getParent(), "leaf");
        Path store = dir.resolve("leaf.p12");
        Path request = dir.resolve("request");
        Path reply = dir.resolve("reply");
        keytool(store, "-genkeypair", "-alias", "leaf", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=Loopback");
        keytool(store, "-certreq", "-alias", "leaf", "-file", request.toString());
        keytool(issuerStore, "-gencert", "-alias", "issuer", "-infile", request.toString(),
                "-outfile", reply.toString(), "-ext", "SAN=IP:127.0.0.1", "-ext", "EKU=serverAuth",
                "-ext", "KU:critical=digitalSignature");
        Certificate signed;
        try (var input = Files.newInputStream(reply)) {
            signed = CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
        signed.verify(issuer.getPublicKey());
        KeyStore keys = load(store);
        char[] pass = password.toCharArray();
        keys.setKeyEntry("leaf", keys.getKey("leaf", pass), pass, new Certificate[] {signed, issuer});
        var managers = KeyManagerFactory.getInstance("SunX509", JSSE);
        managers.init(keys, pass);
        var server = SSLContext.getInstance(TLS, JSSE);
        server.init(managers.getKeyManagers(), trust.getTrustManagers(), null);
        return new Identity(server, MessageDigest.getInstance("SHA-256").digest(signed.getPublicKey().getEncoded()));
    }

    SSLContext client() throws Exception {
        var client = SSLContext.getInstance(TLS, JSSE);
        client.init(null, trust.getTrustManagers(), null);
        return client;
    }

    private KeyStore load(Path store) throws Exception {
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, password.toCharArray());
        }
        return keys;
    }

    private void keytool(Path store, String... options) throws Exception {
        var args = new ArrayList<String>();
        args.add(Paths.get(System.getProperty("java.home"), "bin", "keytool").toString());
        args.addAll(List.of(options));
        args.addAll(List.of("-storetype", "PKCS12", "-keystore", store.toString(),
                "-storepass:env", PASSWORD_ENV, "-keypass:env", PASSWORD_ENV));
        // Android's javac stubs do not expose JDK Redirect.DISCARD, even in JVM tests.
        var sink = new File(File.separatorChar == '\\' ? "NUL" : "/dev/null");
        var builder = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(sink);
        builder.environment().clear();
        builder.environment().put(PASSWORD_ENV, password);
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new IOException("Temporary certificate setup failed: " + options[0]);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
