package com.limelight.foghub;

import android.content.ContextWrapper;
import android.content.SharedPreferences;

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
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.InetAddress;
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
import mockwebserver3.SocketEffect;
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
        return new FogHubSavedPcs(disk.get(), disk::set, "device-A", false);
    }

    static SharedPreferences devicePreferences() {
        ClassLoader loader = FogHubSavedPcsTest.class.getClassLoader();
        Map<String, Object> values = new HashMap<>();
        return (SharedPreferences) Proxy.newProxyInstance(loader, new Class<?>[]{SharedPreferences.class},
                (prefs, method, args) -> {
                    if (method.getName().equals("contains")) return values.containsKey(args[0]);
                    if (method.getName().equals("getString") || method.getName().equals("getLong") ||
                            method.getName().equals("getBoolean")) {
                        return values.getOrDefault((String) args[0], args[1]);
                    }
                    if (!method.getName().equals("edit")) throw new UnsupportedOperationException(method.getName());
                    Map<String, Object> updates = new HashMap<>(values);
                    return Proxy.newProxyInstance(loader, new Class<?>[]{SharedPreferences.Editor.class},
                            (editor, change, fields) -> {
                                switch (change.getName()) {
                                    case "putBoolean", "putString", "putLong" -> updates.put((String) fields[0], fields[1]);
                                    case "remove" -> updates.remove((String) fields[0]);
                                    case "apply" -> {
                                        values.clear();
                                        values.putAll(updates);
                                        return null;
                                    }
                                    default -> throw new UnsupportedOperationException(change.getName());
                                }
                                return editor;
                            });
                });
    }

    @Test public void restartWindowIsPerPcAndExpiresAt25Seconds() {
        SharedPreferences prefs = devicePreferences();
        assertEquals(25_000, FogHubSavedPcs.resumeDelay(prefs, 42, 910L, 90_000));
        assertEquals(0, FogHubSavedPcs.resumeDelay(prefs, 43, null, 90_001));
        assertEquals(1, FogHubSavedPcs.resumeDelay(prefs, 42, null, 114_999));
        assertEquals(0, FogHubSavedPcs.resumeDelay(prefs, 42, null, 115_000));
        assertEquals(0, FogHubSavedPcs.resumeDelay(prefs, 42, null, 115_001));
        FogHubSavedPcs.resumeDelay(prefs, 42, 911L, 150_000);
        assertEquals(0, FogHubSavedPcs.resumeDelay(prefs, 42, null, 100));
    }

    @Test public void playSuccessIdentifiesOnlyTheConfirmedResumeEvenAfterTheQuietPeriod() {
        SharedPreferences prefs = devicePreferences();
        FogHubSavedPcs.resumeDelay(prefs, 42, 910L, 1000);
        assertEquals(0, FogHubSavedPcs.resumeDelay(prefs, 42, null, 26_000));
        assertEquals("42", FogHubSavedPcs.playSuccessQuery(prefs, 42, 910).get("id"));
        assertEquals("1", FogHubSavedPcs.playSuccessQuery(prefs, 42, 910).get("withResume"));
        assertFalse(FogHubSavedPcs.playSuccessQuery(prefs, 43, 910).containsKey("withResume"));
        assertFalse(FogHubSavedPcs.playSuccessQuery(prefs, 42, 911).containsKey("withResume"));
        FogHubSavedPcs.resumeDelay(prefs, 42, 0L, 30_000);
        assertFalse(FogHubSavedPcs.playSuccessQuery(prefs, 42, 0).containsKey("withResume"));
    }

    private final class Rental {
        final ComputerDetails handshake;
        final JSONObject quote = FogHubConnectionTest.quote(false);
        final ComputerDetails.AddressTuple endpoint = new ComputerDetails.AddressTuple("host.example", 50001);
        final ArrayDeque<IOException> pinnedReadFailures = new ArrayDeque<>();
        ComputerDetails reported;
        ComputerDetails devicePairing;
        boolean unauthorizedBeforePin;
        boolean verificationExpired;
        int unpairedReads;
        int pinRequests;
        int hostClients;

        Rental() throws Exception {
            handshake = paired("leased", 1);
            reported = handshake;
            quote.getJSONObject("pc").put("ping", 12);
        }

        FogHubConnection connection(FogHubApi api) {
            return new FogHubConnection(api, FogHubConnectionTest.NO_DELAY, (manager, address, pcId) -> new FogHubConnection.MoonlightHost(
                    open(), computers, "client", NO_CLIENT_CERTIFICATE, address, pcId, () -> devicePairing) {
                @Override ComputerDetails awaitPairedHost(boolean restoringSaved, long deadline) throws IOException {
                    return super.awaitPairedHost(restoringSaved, verificationExpired ? System.nanoTime() : deadline);
                }

                @Override NvHTTP client(X509Certificate pin) throws IOException {
                    hostClients++;
                    NvHTTP.PairingObserver observer = this;
                    return new NvHTTP(endpoint, 0, "client", pin, NO_CLIENT_CERTIFICATE, observer) {
                        @Override public String getServerInfo(boolean online) { return "ready"; }
                        @Override public ComputerDetails getComputerDetails(String info) { return handshake; }
                        @Override public PairingManager getPairingManager() {
                            return new PairingManager(this, NO_CLIENT_CERTIFICATE) {
                                @Override public PairState pair(String info, String pin, boolean removeOnFailure) {
                                    pinRequests++;
                                    observer.onPinRequestSent();
                                    return PairState.PAIRED;
                                }
                                @Override public X509Certificate getPairedCert() { return handshake.serverCert; }
                            };
                        }
                        @Override public ComputerDetails getComputerDetails(boolean online) throws IOException {
                            if (pin != null && !pin.equals(reported.serverCert)) throw new SSLPeerUnverifiedException("wrong leaf");
                            if (pin != null && unauthorizedBeforePin && pinRequests == 0) {
                                throw new HostHttpResponseException(401, "client is unpaired");
                            }
                            if (pin != null && !pinnedReadFailures.isEmpty()) throw pinnedReadFailures.remove();
                            ComputerDetails snapshot = new ComputerDetails(reported);
                            if (pin != null && unpairedReads > 0) {
                                unpairedReads--;
                                snapshot.pairState = PairState.NOT_PAIRED;
                            }
                            return snapshot;
                        }
                    };
                }
            });
        }

        FogHubApi authorizedProvider(MockWebServer provider) throws Exception {
            provider.start();
            for (JSONObject reply : new JSONObject[]{FogHubConnectionTest.activeRentals(0), quote,
                    FogHubConnectionTest.session(quote.getBoolean("resume"))}) {
                provider.enqueue(new MockResponse.Builder().body(reply.toString()).build());
            }
            return FogHubConnectionTest.localApi(provider);
        }

        <T extends IOException> T assertStoppedBeforePin(Class<T> reason) throws Exception {
            try (MockWebServer provider = new MockWebServer()) {
                FogHubConnection attempt = connection(authorizedProvider(provider));
                T result = assertThrows(reason, () -> attempt.connect(null, quote, "test-account", false, null));
                assertFalse(attempt.wasSubmitted());
                assertEquals(2, provider.getRequestCount());
                assertEquals(0, pinRequests);
                return result;
            }
        }

        void assertOnePaidPin() throws Exception {
            try (MockWebServer provider = new MockWebServer()) {
                connection(authorizedProvider(provider)).connect(null, quote, "test-account", false, null);
                assertEquals(3, provider.getRequestCount());
                assertEquals(1, pinRequests);
                assertTrue(FogHubSavedPcs.samePairing(handshake, open().pairedComputer(computers, 42)));
            }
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

    @Test public void freshPinOnStillPairedSunshineKeepsTheCertificateAndDoesNotStartARental() throws Exception {
        Rental rental = new Rental();
        rental.devicePairing = rental.handshake;
        assertTrue(save(open(), rental.handshake, 42, 7, 100));
        FogHubConnection.AlreadyPaired result = rental.assertStoppedBeforePin(FogHubConnection.AlreadyPaired.class);
        assertEquals(rental.handshake.uuid, result.host.uuid);
        assertEquals(rental.handshake.serverCert, open().pairedComputer(computers, 42).serverCert);
        assertEquals(7, open().forHost(rental.handshake).millis);
    }

    @Test public void explicitFreshConnectionRestoresADeletedTileAfterThePinnedHostConfirmsPairing() throws Exception {
        Rental rental = new Rental();
        SharedPreferences device = devicePreferences();
        assertTrue(save(open(), rental.handshake, 42, 7, 100));
        FogHubSavedPcs.rememberDevice(device, 19, 42, open().pairedComputer(computers, 42));
        open().forget(rental.handshake.uuid);
        hosts.remove(rental.handshake.uuid);
        rental.devicePairing = open().devicePairing(device, computers, 19, 42);
        assertNull(open().devicePairing(device, computers, 20, 42));
        assertNull(open().devicePairing(device, computers, 19, 43));
        assertNull(open().devicePairing(devicePreferences(), computers, 19, 42));
        rental.assertStoppedBeforePin(FogHubConnection.AlreadyPaired.class);
        ComputerDetails restored = open().pairedComputer(computers, 42);
        assertTrue(FogHubSavedPcs.samePairing(rental.devicePairing, restored));
        assertEquals(rental.endpoint, restored.manualAddress);
    }

    @Test public void stillPairedFogHubTileFromADifferentAccountCannotBeClaimedWithANewPin() throws Exception {
        Rental rental = new Rental();
        assertTrue(save(open(), rental.handshake, 42, 7, 100));
        rental.assertStoppedBeforePin(FogHubConnection.BindingConflict.class);
        assertTrue(FogHubSavedPcs.samePairing(rental.handshake, open().pairedComputer(computers, 42)));
    }

    @Test public void firstFogHubConnectionCanReuseAnIdenticalPersonalPairingWithoutTakingOwnership() throws Exception {
        Rental rental = new Rental();
        hosts.put(rental.handshake.uuid, rental.handshake);
        rental.assertStoppedBeforePin(FogHubConnection.AlreadyPaired.class);
        ComputerDetails nativePc = open().pairedComputer(computers, 42);
        assertTrue(FogHubSavedPcs.samePairing(rental.handshake, nativePc));
        assertFalse(open().owns(nativePc, 42));
    }

    @Test public void continueAfterTileWasDeletedDoesNotProbeThePcOrStartARental() throws Exception {
        Rental rental = new Rental();
        rental.quote.put("resume", true).put("requires_pin", false);
        try (MockWebServer provider = new MockWebServer()) {
            FogHubConnection attempt = rental.connection(rental.authorizedProvider(provider));
            assertThrows(FogHubConnection.NoSavedPairing.class, () ->
                    attempt.connect(null, rental.quote, "test-account", true, null));
            assertEquals(0, rental.hostClients);
            assertEquals(2, provider.getRequestCount());
            assertFalse(attempt.wasSubmitted());
        }
    }

    @Test public void restoringADeletedTileCannotOverwriteAPersonalPcWithTheSameUuid() throws Exception {
        Rental rental = new Rental();
        rental.devicePairing = rental.handshake;
        ComputerDetails personal = paired(rental.handshake.uuid, 9);
        hosts.put(personal.uuid, personal);
        rental.assertStoppedBeforePin(FogHubConnection.BindingConflict.class);
        assertSame(personal, hosts.get(personal.uuid));
        assertNull(open().pairedComputer(computers, 42));
    }

    @Test public void aPersonalTileThatRejectsTheClientCanPairAgainWithoutChangingItsOwnership() throws Exception {
        Rental rental = new Rental();
        rental.unauthorizedBeforePin = true;
        hosts.put(rental.handshake.uuid, rental.handshake);
        rental.assertOnePaidPin();
        assertFalse(open().owns(rental.handshake, 42));
    }

    @Test public void theSameLeafReportingADifferentPairedUuidCannotReceiveAPinOrReplaceTheTile() throws Exception {
        Rental rental = new Rental();
        rental.devicePairing = rental.handshake;
        rental.reported = new ComputerDetails(rental.handshake);
        rental.reported.uuid = "different-pc";
        rental.assertStoppedBeforePin(FogHubConnection.BindingConflict.class);
        assertTrue(hosts.isEmpty());
    }

    @Test public void aTimeoutDuringThePinnedProbeRetriesWithoutPairingOrPayment() throws Exception {
        Rental rental = new Rental();
        rental.devicePairing = rental.handshake;
        rental.pinnedReadFailures.add(new SocketTimeoutException());
        rental.assertStoppedBeforePin(FogHubConnection.AlreadyPaired.class);
    }

    @Test public void anIndeterminatePinnedResponseLeavesTheUserAbleToRetryWithoutCharging() throws Exception {
        Rental rental = new Rental();
        rental.devicePairing = rental.handshake;
        rental.pinnedReadFailures.add(new HostHttpResponseException(403, "access not ready"));
        rental.assertStoppedBeforePin(FogHubConnection.PinHostNotReady.class);
        assertTrue(hosts.isEmpty());
    }

    @Test public void aDeletedTileWhoseHostRevokedTheClientNeedsOneFreshPin() throws Exception {
        Rental rental = new Rental();
        rental.devicePairing = rental.handshake;
        rental.unauthorizedBeforePin = true;
        rental.assertOnePaidPin();
    }

    @Test public void aPinnedHostReportingUnpairedNeedsOneFreshPin() throws Exception {
        Rental rental = new Rental();
        rental.devicePairing = rental.handshake;
        rental.unpairedReads = 1;
        rental.assertOnePaidPin();
    }

    @Test public void aReplacementLeafNeedsOneFreshPin() throws Exception {
        Rental rental = new Rental();
        rental.devicePairing = paired(rental.handshake.uuid, 8);
        rental.assertOnePaidPin();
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

    @Test public void confirmedPinWaitsForTheSamePcToReportPairedWithoutStartingAnotherRental() throws Exception {
        Rental rental = new Rental();
        rental.unpairedReads = 1;
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.authorizedProvider(provider);
            rental.connection(api).connect(null, rental.quote, "test-account", false, null);
            assertEquals(rental.handshake.serverCert, open().pairedComputer(computers, 42).serverCert);
            assertEquals(3, provider.getRequestCount());
        }
    }

    @Test public void confirmedPinSurvivesTemporaryUnauthorizedFromThePinnedHost() throws Exception {
        Rental rental = new Rental();
        rental.pinnedReadFailures.add(new HostHttpResponseException(401, "restoring access"));
        rental.assertOnePaidPin();
    }

    @Test public void continueRetriesUnauthorizedUsingTheOriginalCertificateAndOneRestore() throws Exception {
        Rental rental = new Rental();
        assertTrue(save(open(), rental.handshake, 42, 7, 100));
        rental.quote.put("resume", true).put("requires_pin", false);
        rental.pinnedReadFailures.add(new HostHttpResponseException(401, "restoring access"));
        try (MockWebServer provider = new MockWebServer()) {
            rental.connection(rental.authorizedProvider(provider)).connect(null, rental.quote, "test-account", true, null);
            assertEquals(0, rental.pinRequests);
            assertEquals(3, provider.getRequestCount());
            provider.takeRequest();
            provider.takeRequest();
            JSONObject play = new JSONObject(provider.takeRequest().getBody().utf8());
            assertTrue(play.getBoolean("resume"));
            assertFalse(play.has("pin"));
            assertEquals(rental.handshake.serverCert, open().pairedComputer(computers, 42).serverCert);
        }
    }

    @Test public void continueOpensTheVerifiedNativeUuidAndKeepsTheOwnedPairingForTheNextRestore() throws Exception {
        Rental rental = new Rental();
        rental.handshake.manualAddress = rental.endpoint;
        assertTrue(save(open(), rental.handshake, 42, 7, 100));
        ComputerDetails personal = new ComputerDetails(rental.handshake);
        personal.uuid = "manually-paired";
        personal.state = ComputerDetails.State.OFFLINE;
        hosts.put(personal.uuid, personal);
        rental.reported = new ComputerDetails(rental.handshake);
        rental.reported.uuid = personal.uuid;
        rental.quote.put("resume", true).put("requires_pin", false);
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.authorizedProvider(provider);
            assertEquals(personal.uuid, rental.connection(api).connect(null, rental.quote, "test-account", true, null).uuid);
            assertEquals(personal.uuid, rental.connection(api).verifyActiveHost(null, rental.endpoint, 42, 910, "test-account").uuid);
            assertEquals(3, provider.getRequestCount());
        }
        assertEquals(ComputerDetails.State.ONLINE, hosts.get(personal.uuid).state);
        assertTrue(open().owns(rental.handshake, 42));
        assertNull(open().bindingFor(personal));
        assertEquals(2, hosts.size());

        rental.reported.uuid = "next-restored-uuid";
        try (MockWebServer provider = new MockWebServer()) {
            rental.connection(rental.authorizedProvider(provider)).connect(null, rental.quote, "test-account", true, null);
        }
        assertEquals(rental.reported.uuid, open().pairedComputer(computers, 42).uuid);
        assertTrue(hosts.containsKey(personal.uuid));
        assertFalse(hosts.containsKey(rental.handshake.uuid));
        assertEquals(2, hosts.size());
        assertEquals(0, rental.pinRequests);
    }

    @Test public void reusedNativePairingRequiresTheSameAddressLeafAndUnchangedRecords() throws Exception {
        FogHubSavedPcs store = open();
        ComputerDetails anchor = paired("old-rental", 1);
        anchor.manualAddress = new ComputerDetails.AddressTuple("host.example", 50001);
        assertTrue(save(store, anchor, 42, 7, 100));
        ComputerDetails nativePc = new ComputerDetails(anchor);
        nativePc.uuid = "manual";
        hosts.put(nativePc.uuid, nativePc);
        ComputerDetails verified = new ComputerDetails(nativePc);
        String originalBinding = disk.get();
        assertFalse(store.save(computers, anchor, false, verified, 42, 0, 0, null));
        nativePc.manualAddress = new ComputerDetails.AddressTuple("host.example", 50002);
        assertFalse(store.refreshNativeForResume(computers, anchor, verified, 42));
        nativePc.manualAddress = anchor.manualAddress;
        nativePc.serverCert = paired("different", 2).serverCert;
        assertFalse(store.refreshNativeForResume(computers, anchor, verified, 42));
        nativePc.serverCert = anchor.serverCert;
        failWrite = true;
        assertFalse(store.refreshNativeForResume(computers, anchor, verified, 42));
        assertSame(nativePc, hosts.get(nativePc.uuid));
        failWrite = false;
        hosts.remove(anchor.uuid);
        assertFalse(store.refreshNativeForResume(computers, anchor, verified, 42));
        assertEquals(originalBinding, disk.get());

        hosts.put(anchor.uuid, anchor);
        hosts.remove(nativePc.uuid);
        assertTrue(save(store, nativePc, 99, 7, 100));
        assertFalse(store.refreshNativeForResume(computers, anchor, verified, 42));
        assertTrue(open().owns(nativePc, 99));
    }

    @Test public void repeatedHostDenialReturnsTheActiveRentalAndCanRecoverWithoutPayingAgain() throws Exception {
        Rental rental = new Rental();
        assertTrue(save(open(), rental.handshake, 42, 7, 100));
        rental.quote.put("resume", true).put("requires_pin", false);
        rental.pinnedReadFailures.add(new HostHttpResponseException(401, "not yet authorized"));
        rental.pinnedReadFailures.add(new HostHttpResponseException(401, "still not authorized"));
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.authorizedProvider(provider);
            FogHubConnection.ActiveRental active = assertThrows(FogHubConnection.ActiveRental.class,
                    () -> rental.connection(api).connect(null, rental.quote, "test-account", true, null));
            assertEquals(910, active.sessionId);
            assertTrue(active.getCause() instanceof FogHubConnection.RestorePending);
            assertEquals(401, ((HostHttpResponseException) active.getCause().getCause()).getErrorCode());
            assertTrue(FogHubSavedPcs.samePairing(rental.handshake, open().pairedComputer(computers, 42)));

            rental.connection(api).verifyActiveHost(null, rental.endpoint, 42, active.sessionId, "test-account");
            assertEquals(3, provider.getRequestCount());
            assertEquals(0, rental.pinRequests);
        }
    }

    @Test public void failedPublicPortDiscoveryKeepsTheRentalWaitingForTheHost() throws Exception {
        assertTrue(save(open(), paired("leased", 1), 42, 7, 100));
        try (MockWebServer pc = new MockWebServer()) {
            pc.start(InetAddress.getByName("127.0.0.1"), 0);
            ComputerDetails.AddressTuple address = new ComputerDetails.AddressTuple("127.0.0.1", pc.getPort());
            FogHubConnection.MoonlightHost host = new FogHubConnection.MoonlightHost(open(), computers, "client",
                    NO_CLIENT_CERTIFICATE, address, 42, () -> null);
            assertTrue(host.hasSavedPairing(0));
            for (MockResponse response : new MockResponse[]{
                    new MockResponse.Builder().body("<root status_code=\"401\"/>").build(),
                    new MockResponse.Builder().code(401).build(),
                    new MockResponse.Builder().body("<root status_code=\"200\"><appversion>7.1</appversion>").build(),
                    new MockResponse.Builder().onResponseStart(new SocketEffect.CloseSocket()).build()}) {
                pc.enqueue(response);
                FogHubConnection.RestorePending pending = assertThrows(FogHubConnection.RestorePending.class,
                        () -> host.awaitPairedHost(true, System.nanoTime()));
                assertTrue(pending.getCause() instanceof NvHTTP.HttpsPortDiscoveryException);
                assertFalse(pending.accessDenied());
            }
        }
    }

    @Test public void restoreTimeoutOn401OrUnpairedCanStillRecoverTheSameRental() throws Exception {
        Rental rental = new Rental();
        assertTrue(save(open(), rental.handshake, 42, 7, 100));
        rental.quote.put("resume", true).put("requires_pin", false);
        rental.pinnedReadFailures.add(new HostHttpResponseException(401, "restoring access"));
        rental.verificationExpired = true;
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.authorizedProvider(provider);
            FogHubConnection.ActiveRental active = assertThrows(FogHubConnection.ActiveRental.class,
                    () -> rental.connection(api).connect(null, rental.quote, "test-account", true, null));
            assertEquals(910, active.sessionId);
            assertTrue(active.getCause() instanceof FogHubConnection.RestorePending);
            assertEquals(401, ((HostHttpResponseException) active.getCause().getCause()).getErrorCode());

            rental.unpairedReads = 1;
            assertThrows(FogHubConnection.RestorePending.class, () ->
                    rental.connection(api).verifyActiveHost(null, rental.endpoint, 42, active.sessionId, "test-account"));
            rental.connection(api).verifyActiveHost(null, rental.endpoint, 42, active.sessionId, "test-account");
            assertEquals(0, rental.pinRequests);
            assertEquals(3, provider.getRequestCount());
            assertEquals(rental.handshake.serverCert, open().pairedComputer(computers, 42).serverCert);
        }
    }

    @Test public void confirmedNewPinCanFinishAfterHostAndStoreAreReopened() throws Exception {
        Rental rental = new Rental();
        try (MockWebServer provider = new MockWebServer()) {
            FogHubApi api = rental.startAwaitingHost(provider);
            assertTrue(hosts.isEmpty());
            FogHubSavedPcs transferred = new FogHubSavedPcs(disk.get(), disk::set, "device-B", false);
            assertNull(transferred.pendingPairing(42, 910));
            open().forget(null);
            open().forget("");
            assertThrows(FogHubConnection.NoSavedPairing.class,
                    () -> rental.connection(api).verifyActiveHost(null, null, 42, 911, "test-account"));
            assertThrows(FogHubConnection.NoSavedPairing.class,
                    () -> rental.connection(api).verifyActiveHost(null, null, 43, 910, "test-account"));
            rental.connection(api).verifyActiveHost(null, null, 42, 910, "test-account");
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
            assertThrows(IOException.class, () -> rental.connection(api).verifyActiveHost(null, null, 42, 910, "test-account"));
            rental.reported = paired(rental.handshake.uuid, 4);
            IOException failure = assertThrows(FogHubConnection.CertificateChanged.class,
                    () -> rental.connection(api).verifyActiveHost(null, null, 42, 910, "test-account"));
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
                    () -> rental.connection(api).verifyActiveHost(null, null, 42, 910, "test-account"));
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
                    NO_CLIENT_CERTIFICATE, address, 93, () -> null);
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
                    NO_CLIENT_CERTIFICATE, address, 93, () -> null) {
                @Override NvHTTP client(X509Certificate pin) throws IOException {
                    return new NvHTTP(address, 0, "client", pin, NO_CLIENT_CERTIFICATE, this) {
                        @Override public ComputerDetails getComputerDetails(String info) {
                            assertEquals("ready", info);
                            ComputerDetails pc = new ComputerDetails();
                            pc.uuid = "standby";
                            return pc;
                        }
                    };
                }
            };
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
                    NO_CLIENT_CERTIFICATE, address, 93, () -> null);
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
                    NO_CLIENT_CERTIFICATE, address, 93, () -> null);
            assertTrue(host.hasSavedPairing(0));
            IOException failure = assertThrows(IOException.class, () -> host.verifyAndSave(false, 910, 12, 200));
            assertTrue(failure.getCause() instanceof NvHTTP.HttpsPortDiscoveryException);
            assertEquals(403, ((HostHttpResponseException) failure.getCause().getCause()).getErrorCode());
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
        assertNull(store.bindingFor(personal));
        assertNull(store.bindingFor(paired("moon-pc", 2)));
        first.pairState = PairState.NOT_PAIRED;
        assertNull(store.forHost(first));
        assertNotNull("Keep the restart window even while the saved PC reports unpaired", store.bindingFor(first));
        first.state = ComputerDetails.State.OFFLINE;
        first.pairState = null;
        assertEquals(100, open().forHost(first).receivedAt);
    }

    @Test public void firstUseAndDeletedTileChoosePinEvenIfAccountOffersResume() {
        assertEquals(FogHubSavedPcs.Access.FIRST, FogHubSavedPcs.Access.local(false, false, 0, 19));
        assertEquals(FogHubSavedPcs.Access.AGAIN, FogHubSavedPcs.Access.local(false, true, 19, 19));
        assertEquals(FogHubSavedPcs.Access.FIRST, FogHubSavedPcs.Access.local(true, false, 42, 19));
    }

    @Test public void matchedDeviceBindingCanContinueOnlyWhenProviderCanRestoreIt() {
        FogHubSavedPcs.Access local = FogHubSavedPcs.Access.local(true, true, 19, 19);
        assertEquals(FogHubSavedPcs.Access.RESUME, local.forQuote(true, false));
        assertEquals(FogHubSavedPcs.Access.AGAIN, local.forQuote(false, true));
        assertEquals(FogHubSavedPcs.Access.FIRST, FogHubSavedPcs.Access.FIRST.forQuote(true, false));
        assertEquals(FogHubSavedPcs.Access.AGAIN, FogHubSavedPcs.Access.AGAIN.forQuote(true, false));
    }

    @Test public void upgradeKeepsContinueForAnIntactPairingAfterAnEarlierRestoreTimedOut() throws Exception {
        SharedPreferences prefs = devicePreferences();
        ContextWrapper context = new ContextWrapper(null) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
        };
        FogHubSavedPcs store = open();
        ComputerDetails pc = paired("leased", 1);
        assertTrue(save(store, pc, 42, 7, 100));
        FogHubSavedPcs.rememberDevice(context, 19, 42, pc);
        prefs.edit().putBoolean("pin/19/42", true).apply(); // beta.3 persisted this even for a temporary 401.

        assertEquals(FogHubSavedPcs.Access.RESUME, store.access(context, computers, 19, 42, true));
        assertEquals(FogHubSavedPcs.Access.RESUME, store.access(context, computers, 19, 42, false));
        assertEquals(FogHubSavedPcs.Access.FIRST, store.access(context, computers, 20, 42, true));

        FogHubSavedPcs.certificateChanged(context, 19, 42);
        assertEquals(FogHubSavedPcs.Access.AGAIN, store.access(context, computers, 19, 42, false));
        assertEquals(FogHubSavedPcs.Access.RESUME, store.access(context, computers, 19, 42, true));
        FogHubSavedPcs.rememberDevice(context, 19, 42, pc);
        assertEquals(FogHubSavedPcs.Access.RESUME, store.access(context, computers, 19, 42, false));
        hosts.remove(pc.uuid);
        assertEquals(FogHubSavedPcs.Access.AGAIN, store.access(context, computers, 19, 42, true));
    }

    @Test public void transferredDatabaseWithoutADeviceOwnerStartsWithFreshPairing() {
        assertEquals(FogHubSavedPcs.Access.FIRST, FogHubSavedPcs.Access.local(true, false, 0, 19));
        assertEquals(FogHubSavedPcs.Access.AGAIN, FogHubSavedPcs.Access.local(false, true, 19, 19));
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
        store = new FogHubSavedPcs(legacy, disk::set, "device-A", true);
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
