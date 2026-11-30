package com.limelight.nvstream.http;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;

import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import okhttp3.Call;

import static org.junit.Assert.*;

public class NvHTTPPairingTest {
    public static final LimelightCryptoProvider NO_CLIENT_CERTIFICATE = new LimelightCryptoProvider() {
        public X509Certificate getClientCertificate() { return null; }
        public PrivateKey getClientPrivateKey() { return null; }
        public byte[] getPemEncodedClientCertificate() { return new byte[0]; }
        public String encodeBase64String(byte[] data) { throw new AssertionError(); }
    };

    @Test public void pinRequestHasReachedTheSocketBeforeProviderNotificationAndCanBeCanceled() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch sent = new CountDownLatch(1);
        CountDownLatch wireChecked = new CountDownLatch(1);
        AtomicReference<Call> active = new AtomicReference<>();
        NvHTTP.PairingObserver observer = new NvHTTP.PairingObserver() {
            @Override public void onCallStart(Call call) { active.set(call); }
            @Override public void onPinRequestSent() {
                sent.countDown();
                try {
                    assertTrue(wireChecked.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        };
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(3000);
            NvHTTP http = new NvHTTP(new ComputerDetails.AddressTuple("127.0.0.1", listener.getLocalPort()),
                    0, "client", null, NO_CLIENT_CERTIFICATE, observer);
            Future<IOException> waitForPin = worker.submit(() -> {
                try {
                    http.executePairingCommand("phrase=getservercert", false);
                    return null;
                } catch (IOException failure) {
                    return failure;
                }
            });
            try (Socket host = listener.accept()) {
                host.setSoTimeout(3000);
                assertTrue(sent.await(3, TimeUnit.SECONDS));
                BufferedReader wire = new BufferedReader(new InputStreamReader(host.getInputStream(), StandardCharsets.US_ASCII));
                assertTrue(wire.readLine().startsWith("GET /pair?devicename=roth&updateState=1&phrase=getservercert&"));
                assertFalse(waitForPin.isDone());
                wireChecked.countDown();
                active.get().cancel();
                assertNotNull(waitForPin.get(2, TimeUnit.SECONDS));
            }
        } finally {
            wireChecked.countDown();
            if (active.get() != null) active.get().cancel();
            worker.shutdownNow();
        }
    }

    @Test public void verifiedHostAcceptsItsPinnedLeafAndCannotFallBackToPlaintextOnMismatch() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        X509Certificate actual = certificate(keys, 1);
        X509Certificate changed = certificate(keys, 2);
        KeyStore serverKeys = KeyStore.getInstance(KeyStore.getDefaultType());
        serverKeys.load(null, null);
        char[] password = "loopback".toCharArray();
        serverKeys.setKeyEntry("host", keys.getPrivate(), password, new Certificate[]{actual});
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(serverKeys, password);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), null, null);
        NvHTTP.PairingObserver observer = new NvHTTP.PairingObserver() {
            public void onCallStart(Call call) {}
            public void onPinRequestSent() { throw new AssertionError(); }
        };
        try (MockWebServer clear = new MockWebServer(); MockWebServer secure = new MockWebServer()) {
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            clear.start(loopback, 0);
            clear.enqueue(new MockResponse.Builder().body("unverified serverinfo").build());
            secure.useHttps(tls.getSocketFactory());
            secure.start(loopback, 0);
            secure.enqueue(new MockResponse.Builder().body("verified challenge").build());
            ComputerDetails.AddressTuple address = new ComputerDetails.AddressTuple("127.0.0.1", clear.getPort());
            NvHTTP pinned = new NvHTTP(address, secure.getPort(), "client", actual, NO_CLIENT_CERTIFICATE, observer);
            assertEquals("verified challenge", pinned.executePairingChallenge());
            secure.enqueue(new MockResponse.Builder().body("<root status_code=\"401\"/>").build());
            assertEquals(401, assertThrows(HostHttpResponseException.class, () -> pinned.getServerInfo(true)).getErrorCode());
            NvHTTP mismatch = new NvHTTP(address, secure.getPort(), "client", changed, NO_CLIENT_CERTIFICATE, observer);
            assertThrows(SSLPeerUnverifiedException.class, () -> mismatch.getServerInfo(true));
            assertEquals(0, clear.getRequestCount());
        }
    }

    private static X509Certificate certificate(KeyPair keys, int serial) throws Exception {
        X500Name name = new X500Name("CN=loopback");
        long now = System.currentTimeMillis();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(serial),
                new Date(now - 60000), new Date(now + 60000), name, keys.getPublic());
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
    }
}
