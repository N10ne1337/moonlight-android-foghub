package com.limelight.foghub;

import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.HostHttpResponseException;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.http.PairingManager;
import com.limelight.nvstream.http.PairingManager.PairState;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.net.SocketTimeoutException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLPeerUnverifiedException;

import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import okio.ByteString;

import static com.limelight.nvstream.http.NvHTTPPairingTest.NO_CLIENT_CERTIFICATE;
import static org.junit.Assert.*;

public class FogHubSavedPcsTest {
    private final AtomicReference<String> disk = new AtomicReference<>();
    private final Map<String, ComputerDetails> hosts = new HashMap<>();
    private boolean failWrite;
    private final FogHubSavedPcs.Computers computers = new FogHubSavedPcs.Computers() {
        public ComputerDetails getComputer(String uuid) { return hosts.get(uuid); }

        public List<ComputerDetails> getPairedComputersByAddress(ComputerDetails.AddressTuple address) {
            List<ComputerDetails> result = new ArrayList<>();
            for (ComputerDetails host : hosts.values()) {
                if (host.serverCert != null && FogHubSavedPcs.hasAddress(host, address)) result.add(host);
            }
            return result;
        }

        public boolean replacePairedComputer(ComputerDetails previous, ComputerDetails verified, String bindings) {
            if (failWrite) return false;
            if (previous != null) hosts.remove(previous.uuid);
            hosts.put(verified.uuid, verified);
            disk.set(bindings);
            return true;
        }
    };

    private boolean save(FogHubSavedPcs store, ComputerDetails verified, int pcId, int ping, long receivedAt) {
        return store.save(computers, store.pairedComputer(computers, pcId), false, verified, pcId, ping, receivedAt, null);
    }

    private static ComputerDetails paired(String uuid, int serial) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair keys = generator.generateKeyPair();
        X500Name name = new X500Name("CN=Test");
        X509Certificate cert = new JcaX509CertificateConverter().getCertificate(
                new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(serial),
                        new Date(0), new Date(100000L), name, keys.getPublic())
                        .build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
        ComputerDetails host = new ComputerDetails();
        host.uuid = uuid;
        host.serverCert = cert;
        host.pairState = PairState.PAIRED;
        host.state = ComputerDetails.State.ONLINE;
        return host;
    }

    private FogHubSavedPcs open() {
        return new FogHubSavedPcs(disk.get(), disk::set);
    }

    private final class Rental {
        final ComputerDetails handshake;
        final JSONObject quote = FogHubConnectionTest.quote(false);
        final ComputerDetails.AddressTuple endpoint = new ComputerDetails.AddressTuple("host.example", 50001);
        final ArrayDeque<IOException> pinnedReadFailures = new ArrayDeque<>();
        ComputerDetails reported;

        Rental() throws Exception {
            handshake = paired("leased", 1);
            reported = handshake;
            quote.getJSONObject("pc").put("ping", 12);
        }

        FogHubConnection connection(FogHubApi api) {
            return new FogHubConnection(api, (manager, address, pcId) -> new FogHubConnection.MoonlightHost(
                    open(), computers, "client", NO_CLIENT_CERTIFICATE, address, pcId) {
                @Override NvHTTP client(X509Certificate pin) throws IOException {
                    NvHTTP.PairingObserver observer = this;
                    return new NvHTTP(endpoint, 0, "client", pin, NO_CLIENT_CERTIFICATE, observer) {
                        @Override public String getServerInfo(boolean online) { return "ready"; }
                        @Override public ComputerDetails getComputerDetails(String info) { return handshake; }
                        @Override public PairingManager getPairingManager() {
                            return new PairingManager(this, NO_CLIENT_CERTIFICATE) {
                                @Override public PairState pair(String info, String pin, boolean removeOnFailure) {
                                    observer.onPinRequestSent();
                                    return PairState.PAIRED;
                                }
                                @Override public X509Certificate getPairedCert() { return handshake.serverCert; }
                            };
                        }
                        @Override public ComputerDetails getComputerDetails(boolean online) throws IOException {
                            if (pin != null && !pin.equals(reported.serverCert)) throw new SSLPeerUnverifiedException("wrong leaf");
                            if (pin != null && !pinnedReadFailures.isEmpty()) throw pinnedReadFailures.remove();
                            return new ComputerDetails(reported);
                        }
                    };
                }
            });
        }

        FogHubApi authorizedProvider(MockWebServer provider) throws Exception {
            provider.start();
            for (JSONObject reply : new JSONObject[]{FogHubConnectionTest.activeRentals(0), quote, FogHubConnectionTest.session(false)}) {
                provider.enqueue(new MockResponse.Builder().body(reply.toString()).build());
            }
            return FogHubConnectionTest.localApi(provider);
        }

        FogHubApi startAwaitingHost(MockWebServer provider) throws Exception {
            FogHubApi api = authorizedProvider(provider);
            pinnedReadFailures.add(new HostHttpResponseException(403, "not ready"));
            FogHubConnection.ActiveRental failure = assertThrows(FogHubConnection.ActiveRental.class,
                    () -> connection(api).connect(null, quote, "test-account", false, null));
            assertEquals(910, failure.sessionId);
            return api;
        }
    }

    @Test public void temporaryPinnedReadAfterNewPinCompletesTheOriginalRental() throws Exception {
        Rental rental = new Rental();
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.authorizedProvider(provider);
            rental.pinnedReadFailures.add(new SocketTimeoutException());
            rental.connection(api).connect(null, rental.quote, "test-account", false, null);
            ComputerDetails saved = open().pairedComputer(computers, 42);
            assertEquals(rental.handshake.uuid, saved.uuid);
            assertEquals(rental.handshake.serverCert, saved.serverCert);
            assertEquals(12, open().forHost(saved).millis);
            assertNull(open().pendingPairing(42, 910));
            assertEquals(3, provider.getRequestCount());
        }
    }

    @Test public void confirmedNewPinCanFinishAfterHostAndStoreAreReopened() throws Exception {
        Rental rental = new Rental();
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.startAwaitingHost(provider);
            assertTrue(hosts.isEmpty());
            open().forget(null);
            open().forget("");
            assertThrows(FogHubConnection.NoSavedPairing.class,
                    () -> rental.connection(api).verifyActiveHost(null, null, 42, 911));
            assertThrows(FogHubConnection.NoSavedPairing.class,
                    () -> rental.connection(api).verifyActiveHost(null, null, 43, 910));
            rental.connection(api).verifyActiveHost(null, null, 42, 910);
            ComputerDetails saved = open().pairedComputer(computers, 42);
            assertEquals(rental.handshake.uuid, saved.uuid);
            assertEquals(rental.handshake.serverCert, saved.serverCert);
            assertEquals(rental.endpoint, saved.manualAddress);
            assertEquals(12, open().forHost(saved).millis);
            assertNull(open().pendingPairing(42, 910));
            assertEquals(3, provider.getRequestCount());
        }
    }

    @Test public void recoveringANewPinRequiresItsOriginalUuidAndLeafBeforeReplacingAnyPc() throws Exception {
        Rental rental = new Rental();
        ComputerDetails old = paired("previous-rental", 2);
        ComputerDetails personal = paired("personal", 3);
        assertTrue(save(open(), old, 42, 7, 100));
        hosts.put(personal.uuid, personal);
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.startAwaitingHost(provider);
            rental.reported = new ComputerDetails(rental.handshake);
            rental.reported.uuid = "unexpected-uuid";
            assertThrows(IOException.class, () -> rental.connection(api).verifyActiveHost(null, null, 42, 910));
            rental.reported = paired(rental.handshake.uuid, 4);
            IOException failure = assertThrows(IOException.class,
                    () -> rental.connection(api).verifyActiveHost(null, null, 42, 910));
            assertTrue(failure.getCause() instanceof SSLPeerUnverifiedException);
            assertEquals(2, hosts.size());
            assertSame(personal, hosts.get(personal.uuid));
            assertSame(old, hosts.get(old.uuid));
            assertEquals(7, open().forHost(old).millis);
            assertEquals(3, provider.getRequestCount());
        }
    }

    @Test public void pendingPinCannotReplaceALocalPairingChangedWhileTheRentalWasClosed() throws Exception {
        Rental rental = new Rental();
        ComputerDetails old = paired("previous-rental", 1);
        assertTrue(save(open(), old, 42, 7, 100));
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.startAwaitingHost(provider);
            ComputerDetails changed = paired(old.uuid, 2);
            hosts.put(old.uuid, changed);
            assertThrows(FogHubConnection.BindingConflict.class,
                    () -> rental.connection(api).verifyActiveHost(null, null, 42, 910));
            assertEquals(1, hosts.size());
            assertSame(changed, hosts.get(old.uuid));
            assertEquals(3, provider.getRequestCount());
        }
    }

    @Test public void confirmedFogHubBindingCanRequestRestoreBeforeTheHostIsRestored() throws Exception {
        FogHubSavedPcs store = open();
        ComputerDetails saved = paired("previous-rental", 1);
        assertTrue(save(store, saved, 93, 15, 100));
        try (MockWebServer standby = new MockWebServer()) {
            standby.start();
            standby.enqueue(new MockResponse.Builder().code(503).build());
            ComputerDetails.AddressTuple address = new ComputerDetails.AddressTuple("127.0.0.1", standby.getPort());
            FogHubConnection.Host host = new FogHubConnection.MoonlightHost(store, computers, "client",
                    NO_CLIENT_CERTIFICATE, address, 93);
            assertTrue(host.hasSavedPairing(0));
            assertTrue(host.canRegister());
            assertEquals(0, standby.getRequestCount());
        }
    }

    @Test public void freshPairingWaitsForServerInfoWithoutRequestingAPin() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder().headersDelay(NvHTTP.READ_TIMEOUT + 500, TimeUnit.MILLISECONDS).build());
            server.enqueue(new MockResponse.Builder().code(503).build());
            server.enqueue(new MockResponse.Builder().body("ready").build());
            ComputerDetails.AddressTuple address = new ComputerDetails.AddressTuple("127.0.0.1", server.getPort());
            FogHubConnection.Host host = new FogHubConnection.MoonlightHost(open(), computers, "client",
                    NO_CLIENT_CERTIFICATE, address, 93);
            assertNotNull(host.preparePairing());
            assertEquals(3, server.getRequestCount());
            for (int i = 0; i < 3; i++) {
                assertEquals("/serverinfo", server.takeRequest().getUrl().encodedPath());
            }
        }
    }

    @Test public void freshPairingStopsImmediatelyOnAccessDenied() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder().code(403).build());
            server.enqueue(new MockResponse.Builder().body("unexpected retry").build());
            ComputerDetails.AddressTuple address = new ComputerDetails.AddressTuple("127.0.0.1", server.getPort());
            FogHubConnection.Host host = new FogHubConnection.MoonlightHost(open(), computers, "client",
                    NO_CLIENT_CERTIFICATE, address, 93);
            assertEquals(403, assertThrows(HostHttpResponseException.class, host::preparePairing).getErrorCode());
            assertEquals(1, server.getRequestCount());
        }
    }

    @Test public void afterPinVerificationRetriesATemporaryFailureAndStopsOnAccessDenied() throws Exception {
        FogHubSavedPcs store = open();
        ComputerDetails pc = paired("original", 1);
        assertTrue(save(store, pc, 93, 7, 100));
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder().code(503).build());
            server.enqueue(new MockResponse.Builder().code(403).build());
            ComputerDetails.AddressTuple address = new ComputerDetails.AddressTuple("127.0.0.1", server.getPort());
            FogHubConnection.Host host = new FogHubConnection.MoonlightHost(store, computers, "client",
                    NO_CLIENT_CERTIFICATE, address, 93);
            assertTrue(host.hasSavedPairing(0));
            IOException failure = assertThrows(IOException.class, () -> host.verifyAndSave(false, 910, 12, 200));
            assertEquals(403, ((HostHttpResponseException) failure.getCause()).getErrorCode());
            assertEquals(2, server.getRequestCount());
            assertEquals(7, open().forHost(pc).millis);
        }
    }

    @Test public void showsOnlyTheVerifiedIdentityAndSurvivesRestartOffline() throws Exception {
        ComputerDetails first = paired("moon-pc", 1);
        FogHubSavedPcs store = open();
        save(store, first, 411, 0, 100);
        assertEquals(0, store.forHost(first).millis);
        assertNull(store.forHost(paired("moon-pc", 2)));
        ComputerDetails personal = new ComputerDetails(first);
        personal.uuid = "personal";
        assertNull(store.forHost(personal));
        first.pairState = PairState.NOT_PAIRED;
        assertNull(store.forHost(first));
        first.state = ComputerDetails.State.OFFLINE;
        first.pairState = null;
        assertEquals(100, open().forHost(first).receivedAt);
    }

    @Test public void missingPingRetainsItsOriginalTimeOnlyForTheSamePairing() throws Exception {
        ComputerDetails first = paired("first", 1);
        FogHubSavedPcs store = open();
        save(store, first, 31, 14, 100);
        save(store, first, 31, -1, 200);
        assertEquals(14, store.forHost(first).millis);
        assertEquals(100, store.forHost(first).receivedAt);
        save(store, first, 31, 10, 300);
        assertEquals(10, store.forHost(first).millis);
        assertEquals(300, store.forHost(first).receivedAt);
    }

    @Test public void matchingUuidForADifferentProviderPcRetainsTheOriginalVerifiedBinding() throws Exception {
        ComputerDetails first = paired("already-registered", 1);
        FogHubSavedPcs store = open();
        save(store, first, 31, 14, 100);
        assertFalse(save(store, first, 57, -1, 400));
        assertEquals(14, open().forHost(first).millis);
        assertEquals(100, open().forHost(first).receivedAt);
    }

    @Test public void sameUuidWithANewPairingCannotInheritThePreviousMeasurement() throws Exception {
        FogHubSavedPcs store = open();
        ComputerDetails original = paired("same-id", 1);
        ComputerDetails replacement = paired("same-id", 2);
        save(store, original, 9, 15, 200);
        save(store, replacement, 9, -1, 300);
        assertNull(store.forHost(original));
        assertEquals(-1, store.forHost(replacement).millis);
    }

    @Test public void movingAFogHubPcRemovesOldUuidAndForgettingRemovesPersistence() throws Exception {
        ComputerDetails first = paired("old", 1);
        ComputerDetails moved = paired("new", 2);
        FogHubSavedPcs store = open();
        save(store, first, 42, 20, 100);
        save(store, moved, 42, 12, 200);
        assertNull(open().forHost(first));
        assertFalse(hosts.containsKey("old"));
        assertEquals(1, hosts.size());
        assertEquals(12, open().forHost(moved).millis);
        store.forget(moved.uuid);
        assertNull(open().forHost(moved));
    }

    @Test public void legacyReadingFindsTheCertificateOfASuspendedPcIndependentOfAddress() throws Exception {
        FogHubSavedPcs store = open();
        ComputerDetails first = paired("stable-uuid", 1);
        hosts.put(first.uuid, first);
        // Five fields were persisted in preferences before database-backed bindings.
        String legacy = "[[\"stable-uuid\",42,\"" + ByteString.of(first.serverCert.getEncoded()).sha256().hex() + "\",11,100]]";
        first.manualAddress = new ComputerDetails.AddressTuple("previous.example", 47989);
        first.pairState = PairState.NOT_PAIRED;
        store = new FogHubSavedPcs(legacy, disk::set);
        assertNull(store.forHost(first));
        ComputerDetails restore = store.pairedComputer(computers, 42);
        assertNotSame(first, restore);
        assertEquals(first.serverCert, restore.serverCert);
        assertNull(store.pairedComputer(computers, 43));
        hosts.put(first.uuid, paired(first.uuid, 2));
        assertNull(store.pairedComputer(computers, 42));
    }

    @Test public void cannotAdoptAPersonalOrAnotherProviderRecordEvenWithItsKnownCertificate() throws Exception {
        FogHubSavedPcs store = open();
        ComputerDetails old = paired("old", 1);
        assertTrue(save(store, old, 42, 14, 100));
        ComputerDetails personal = paired("personal", 2);
        hosts.put(personal.uuid, personal);
        assertFalse(store.canPair(computers, old, false, personal.uuid, 42));
        assertFalse(save(store, personal, 42, 9, 200));
        assertEquals(old.uuid, open().pairedComputer(computers, 42).uuid);
        assertSame(personal, hosts.get(personal.uuid));
        assertTrue(save(store, paired("another-provider-pc", 3), 73, 1, 90));
        assertFalse(save(store, paired("another-provider-pc", 4), 42, 7, 250));
        assertEquals(3, hosts.size());
    }

    @Test public void staleOrFailedReplacementLeavesTheHostsAndDurableBindingUntouched() throws Exception {
        FogHubSavedPcs store = open();
        ComputerDetails old = paired("old", 1);
        ComputerDetails moved = paired("new", 2);
        assertTrue(save(store, old, 42, 20, 100));
        ComputerDetails expected = store.pairedComputer(computers, 42);
        String original = disk.get();
        failWrite = true;
        assertFalse(store.save(computers, expected, false, moved, 42, 9, 200, null));
        assertEquals(original, disk.get());
        assertEquals(20, open().forHost(old).millis);
        assertFalse(hosts.containsKey(moved.uuid));
        failWrite = false;
        hosts.put(old.uuid, paired(old.uuid, 3));
        assertFalse(store.save(computers, expected, false, moved, 42, 9, 200, null));
        assertEquals(original, disk.get());
        assertFalse(hosts.containsKey(moved.uuid));
        store.forget(old.uuid);
        hosts.remove(old.uuid);
        assertFalse(store.save(computers, expected, false, moved, 42, 9, 200, null));
        assertTrue(hosts.isEmpty());
    }

    @Test public void existingNativePcRequiresItsOriginalPinAndSurvivesFutureProviderMoves() throws Exception {
        ComputerDetails nativePc = paired("native", 1);
        nativePc.manualAddress = new ComputerDetails.AddressTuple("saved.example", 47989);
        hosts.put(nativePc.uuid, nativePc);
        FogHubSavedPcs store = open();
        ComputerDetails legacy = store.legacyComputer(computers, nativePc.manualAddress, null);
        assertEquals(nativePc.serverCert, legacy.serverCert);
        assertFalse(store.save(computers, legacy, true, paired("native", 2), 42, 8, 200, null));
        assertNull(disk.get());
        assertTrue(store.save(computers, legacy, true, nativePc, 42, 8, 200, null));
        store = open();
        ComputerDetails expected = store.pairedComputer(computers, 42);
        assertFalse(store.owns(expected, 42));
        assertFalse(store.save(computers, expected, false, paired("native", 3), 42, 1, 300, null));
        ComputerDetails moved = paired("new-provider-host", 4);
        assertTrue(store.save(computers, expected, false, moved, 42, 1, 300, null));
        assertSame(nativePc, hosts.get(nativePc.uuid));
        assertNull(store.forHost(nativePc));
        assertEquals(moved.uuid, open().pairedComputer(computers, 42).uuid);
    }

    @Test public void legacyLookupRejectsAmbiguousChangedOrAlreadyMappedIdentities() throws Exception {
        ComputerDetails pc = paired("native", 1);
        pc.manualAddress = new ComputerDetails.AddressTuple("saved.example", 47989);
        hosts.put(pc.uuid, pc);
        FogHubSavedPcs store = open();
        assertThrows(FogHubConnection.BindingConflict.class,
                () -> store.legacyComputer(computers, pc.manualAddress, "different-at-address"));
        ComputerDetails other = paired("same-address", 2);
        other.manualAddress = pc.manualAddress;
        hosts.put(other.uuid, other);
        assertThrows(FogHubConnection.BindingConflict.class,
                () -> store.legacyComputer(computers, pc.manualAddress, null));
        hosts.remove(other.uuid);
        ComputerDetails legacy = store.legacyComputer(computers, pc.manualAddress, pc.uuid);
        assertTrue(store.save(computers, legacy, true, pc, 43, -1, 0, null));
        assertThrows(FogHubConnection.BindingConflict.class,
                () -> store.legacyComputer(computers, pc.manualAddress, pc.uuid));
    }
}
