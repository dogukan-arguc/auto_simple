package io.github.autosimple;

import android.annotation.SuppressLint;
import android.content.Context;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.security.KeyFactory;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/** Builds the TLS client that Android Auto expects a head unit to be. */
final class Tls {
    private Tls() {}

    static SSLEngine createEngine(Context context) throws Exception {
        final X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(context.getResources().openRawResource(R.raw.headunit_cert));
        String pem = new String(read(context.getResources().openRawResource(R.raw.headunit_key)), "US-ASCII");
        final PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(
                Base64.decode(pem.replaceAll("-----[A-Z ]+-----", ""), Base64.DEFAULT)));

        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(new KeyManager[] {new HeadUnitKey(cert, key)}, new TrustManager[] {new AnyPhone()}, null);
        SSLEngine engine = ssl.createSSLEngine("android-auto", 5277);
        engine.setUseClientMode(true);

        // This CPU has no AES instructions, so ChaCha20 is the cheaper cipher when the phone accepts it.
        List<String> suites = new ArrayList<>();
        for (String suite : engine.getSupportedCipherSuites()) {
            if (suite.startsWith("TLS_ECDHE") && suite.contains("CHACHA20")) suites.add(suite);
        }
        for (String suite : engine.getEnabledCipherSuites()) {
            if (!suites.contains(suite)) suites.add(suite);
        }
        engine.setEnabledCipherSuites(suites.toArray(new String[0]));
        return engine;
    }

    private static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[2048];
        for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
        in.close();
        return out.toByteArray();
    }

    /** Always offers the one head unit certificate, whatever issuers the phone lists. */
    private static final class HeadUnitKey extends X509ExtendedKeyManager {
        private final X509Certificate cert;
        private final PrivateKey key;

        HeadUnitKey(X509Certificate cert, PrivateKey key) {
            this.cert = cert;
            this.key = key;
        }

        @Override public String chooseClientAlias(String[] types, Principal[] issuers, Socket s) { return "hu"; }
        @Override public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine e) { return "hu"; }
        @Override public String chooseServerAlias(String type, Principal[] issuers, Socket s) { return null; }
        @Override public String[] getClientAliases(String type, Principal[] issuers) { return new String[] {"hu"}; }
        @Override public String[] getServerAliases(String type, Principal[] issuers) { return null; }
        @Override public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[] {cert}; }
        @Override public PrivateKey getPrivateKey(String alias) { return key; }
    }

    /**
     * Android Auto phones use a private Google certificate authority that is not published, so there is
     * nothing to verify against. The link relies on the password of the phone's own hotspot.
     */
    @SuppressLint({"CustomX509TrustManager", "TrustAllX509TrustManager"})
    private static final class AnyPhone implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String type) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String type) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
