package com.limelight.foghub;

import android.content.SharedPreferences;

import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.ComputerDetails.AddressTuple;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import okhttp3.OkHttpClient;

import static org.junit.Assert.*;

public class FogHubConnectionTest {
    static final FogHubConnection.ResumeDelay NO_DELAY = (pcId, newSessionId) -> 0;
    private final MockWebServer server = new MockWebServer();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Host host = new Host();
    private FogHubApi api;
    private FogHubConnection connection;

    private static class Host implements FogHubConnection.Host {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch sendRequest = new CountDownLatch(1);
        final CountDownLatch finishPairing = new CountDownLatch(1);
        final CountDownLatch stopped = new CountDownLatch(1);
        final CountDownLatch finishVerification = new CountDownLatch(1);
        volatile boolean waitForHost;
        volatile String pin;
        volatile IOException pinRequestFailure;
        volatile boolean savedCert, bindingChanged, rejectVerification, saved, canceled;
        volatile int pcId, ping;
        volatile long receivedAt, firstVerificationNanos;

        public boolean hasSavedPairing(long activeSessionId) { return savedCert; }
        public boolean canRegister() { return !bindingChanged; }
        public FogHubConnection.PinPairing preparePairing() throws IOException { return this::pair; }
        public void pair(String pin, Runnable requestSent) throws IOException {
            this.pin = pin;
            started.countDown();
            try {
                if (!sendRequest.await(3, TimeUnit.SECONDS) || canceled) throw new IOException();
                if (pinRequestFailure != null) throw pinRequestFailure;
                requestSent.run();
                if (!finishPairing.await(15, TimeUnit.SECONDS) || canceled) throw new IOException();
            } catch (InterruptedException e) {
                throw new IOException(e);
            } finally {
                stopped.countDown();
            }
        }
        public ComputerDetails verifyAndSave(boolean resumed, long sessionId, int ping, long receivedAt) throws IOException {
            firstVerificationNanos = System.nanoTime();
            if (waitForHost) {
                try {
                    if (!finishVerification.await(60, TimeUnit.SECONDS)) throw new SocketTimeoutException();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
            if (rejectVerification || canceled) throw new IOException();
            this.ping = ping;
            this.receivedAt = receivedAt;
            saved = true;
            return new ComputerDetails();
        }
        public void cancel() {
            canceled = true;
            sendRequest.countDown();
            finishPairing.countDown();
            finishVerification.countDown();
        }
    }

    @Before public void setup() throws Exception {
        server.start();
        respond(activeRentals(0));
        api = localApi(server);
        connection = testConnection(NO_DELAY);
    }

    private FogHubConnection testConnection(FogHubConnection.ResumeDelay delay) {
        return new FogHubConnection(api, delay, (manager, address, pcId) -> {
            assertEquals(new AddressTuple("host.example", 50001), address);
            host.pcId = pcId;
            return host;
        });
    }

    static FogHubApi localApi(MockWebServer server) {
        return new FogHubApi(new OkHttpClient.Builder().addInterceptor(chain -> {
            String path = chain.request().url().encodedPath();
            String query = chain.request().url().encodedQuery();
            return chain.proceed(chain.request().newBuilder()
                    .url(server.url(path + (query == null ? "" : "?" + query))).build());
        }));
    }

    @After public void cleanup() throws Exception {
        connection.cancel();
        worker.shutdownNow();
        server.close();
    }

    static JSONObject quote(boolean resume) throws Exception {
        return new JSONObject().put("result", "success").put("pc", new JSONObject().put("id", 42))
                .put("game_id", 20).put("resume", resume).put("requires_pin", !resume)
                .put("price", 12000).put("balance", 50000).put("bonus_minutes", 15)
                .put("use_bonus", true).put("insecure", false).put("url_moonlight", "host.example:50001");
    }

    static JSONObject session(boolean resumed) throws Exception {
        return new JSONObject().put("result", "success").put("with_resume", resumed)
                .put("message", "Доступ предоставлен").put("pc", new JSONObject().put("id", 42))
                .put("session", new JSONObject().put("id", 910).put("pc_id", 42).put("game_id", 20));
    }

    static JSONObject activeRentals(long sessionId) throws Exception {
        JSONArray items = new JSONArray();
        if (sessionId > 0) items.put(new JSONObject().put("id", sessionId).put("pc_id", 42).put("status", 1));
        return new JSONObject().put("items", items).put("_meta", new JSONObject().put("currentPage", 1)
                .put("pageCount", items.length()).put("totalCount", items.length()));
    }

    private static JSONObject rentalStatus(long id, int pc, int status) throws Exception {
        JSONObject item = new JSONObject().put("id", id).put("pc_id", pc).put("status", status);
        return new JSONObject().put("result", "success").put("session", item);
    }

    private void assertRentalStatusLookup() throws Exception {
        RecordedRequest status = server.takeRequest(8, TimeUnit.SECONDS);
        assertNotNull("Check FogHub while the host is still unreachable", status);
        assertEquals("GET", status.getMethod());
        assertEquals("/gamer/session/view", status.getUrl().encodedPath());
        assertEquals("910", status.getUrl().queryParameter("id"));
        assertEquals("Bearer test-account", status.getHeaders().get("Authorization"));
    }

    private void assertActiveRentalLookup() throws Exception {
        RecordedRequest lookup = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(lookup);
        assertEquals("GET", lookup.getMethod());
        assertEquals("/gamer/session", lookup.getUrl().encodedPath());
        assertEquals("42", lookup.getUrl().queryParameter("pc_id"));
        assertEquals("1", lookup.getUrl().queryParameter("status"));
    }

    private void respond(JSONObject body) {
        server.enqueue(new MockResponse.Builder().body(body.toString()).build());
    }

    private Future<IOException> connect(boolean resume) throws Exception {
        return connect(quote(resume));
    }

    private Future<IOException> connect(JSONObject info) {
        return connect(info, info.optBoolean("resume"), null);
    }

    private Future<IOException> connect(JSONObject info, boolean resume, Boolean useBonus) {
        return worker.submit(() -> {
            try {
                connection.connect(null, info, "test-account", resume, useBonus);
                return null;
            } catch (IOException failure) {
                return failure;
            }
        });
    }

    @Test public void postsOnlyOnceAfterMoonlightRequestsTheSamePin() throws Exception {
        connection = testConnection((pcId, begin) -> { throw new AssertionError("PIN pairing must start immediately"); });
        respond(quote(false));
        respond(session(false));
        Future<IOException> result = connect(false);
        assertTrue(host.started.await(2, TimeUnit.SECONDS));
        assertActiveRentalLookup();
        assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS).getMethod());
        assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS));
        host.sendRequest.countDown();
        RecordedRequest play = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(play);
        assertEquals("Bearer test-account", play.getHeaders().get("Authorization"));
        assertEquals("POST", play.getMethod());
        assertEquals("/gamer/pc/play", play.getUrl().encodedPath());
        JSONObject body = new JSONObject(play.getBody().utf8());
        assertTrue(host.pin.matches("[0-9]{4}"));
        assertEquals(host.pin, body.getString("pin"));
        assertEquals(42, body.getInt("id"));
        assertEquals(20, body.getInt("gameId"));
        assertFalse(body.getBoolean("resume"));
        assertTrue(body.getBoolean("use_bonus"));
        assertFalse(body.getBoolean("insecure"));
        assertFalse(connection.cancelBeforeSubmission());
        assertFalse(host.saved);
        host.finishPairing.countDown();
        assertNull(result.get(2, TimeUnit.SECONDS));
        assertTrue(host.saved);
        assertThrows(IOException.class, () -> connection.connect(null, quote(false), "test-account", false, null));
        assertEquals(3, server.getRequestCount());
    }

    @Test public void leavingBeforeThePinRequestKeepsTheRentalUnsubmitted() throws Exception {
        respond(quote(false));
        Future<IOException> result = connect(false);
        assertTrue(host.started.await(2, TimeUnit.SECONDS));
        assertTrue(connection.cancelBeforeSubmission());
        assertNotNull(result.get(2, TimeUnit.SECONDS));
        assertFalse(connection.wasSubmitted());
        assertEquals(2, server.getRequestCount());
    }

    @Test public void hostGoingOfflineBeforeThePinIsSentDoesNotStartARental() throws Exception {
        respond(quote(false));
        host.pinRequestFailure = new SocketTimeoutException();
        host.sendRequest.countDown();
        IOException outcome = connect(false).get(2, TimeUnit.SECONDS);
        assertTrue(outcome instanceof FogHubConnection.PinHostNotReady);
        assertSame(host.pinRequestFailure, outcome.getCause());
        assertFalse(connection.wasSubmitted());
        assertEquals(2, server.getRequestCount());
    }

    @Test public void acceptedRestoreKeepsItsSessionIdWhenMoonlightIsNotReady() throws Exception {
        host.savedCert = true;
        host.rejectVerification = true;
        respond(quote(true));
        respond(session(true));
        IOException failure = connect(true).get(2, TimeUnit.SECONDS);
        assertTrue(failure instanceof FogHubConnection.ActiveRental);
        assertEquals(910, ((FogHubConnection.ActiveRental) failure).sessionId);
        assertActiveRentalLookup();
        assertEquals("1", server.takeRequest().getUrl().queryParameter("resume"));
        JSONObject body = new JSONObject(server.takeRequest().getBody().utf8());
        assertTrue(body.getBoolean("resume"));
        assertFalse(body.has("pin"));
        assertNull(host.pin);
        assertFalse(host.saved);
        assertEquals(3, server.getRequestCount());
    }

    @Test public void resumedPcGetsTheRefreshedPingAndItsReceiptTime() throws Exception {
        JSONObject approved = quote(true);
        approved.getJSONObject("pc").put("ping", 44);
        JSONObject refreshed = quote(true);
        refreshed.getJSONObject("pc").put("ping", 7);
        respond(refreshed);
        respond(session(true));
        host.savedCert = true;
        long started = System.currentTimeMillis();
        assertNull(connect(approved).get(2, TimeUnit.SECONDS));
        assertEquals(42, host.pcId);
        assertEquals(7, host.ping);
        assertTrue(host.receivedAt >= started && host.receivedAt <= System.currentTimeMillis());
    }

    @Test public void confirmedContinueLeavesThePcQuietFor25SecondsBeforeConnecting() throws Exception {
        host.savedCert = host.waitForHost = true;
        SharedPreferences prefs = FogHubSavedPcsTest.devicePreferences();
        connection = testConnection((pcId, newSessionId) -> FogHubSavedPcs.resumeDelay(
                prefs, pcId, newSessionId, TimeUnit.NANOSECONDS.toMillis(System.nanoTime())));
        respond(quote(true));
        Future<IOException> restore = connect(true);
        assertActiveRentalLookup();
        assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS).getMethod());
        assertEquals("POST", server.takeRequest(2, TimeUnit.SECONDS).getMethod());
        long confirmed = System.nanoTime();
        respond(session(true));
        respond(rentalStatus(910, 42, FogHubHistory.ACTIVE));
        assertNull("No rental status checks during the restart", server.takeRequest(24, TimeUnit.SECONDS));
        assertEquals(0, host.firstVerificationNanos);
        assertRentalStatusLookup();
        assertTrue(System.nanoTime() - confirmed >= TimeUnit.SECONDS.toNanos(25));
        host.finishVerification.countDown();
        assertNull(restore.get(8, TimeUnit.SECONDS));
        assertTrue("No Moonlight request during the server restart",
                host.firstVerificationNanos - confirmed >= TimeUnit.SECONDS.toNanos(25));
        assertTrue(host.saved);
        assertNull(host.pin);
        assertEquals(4, server.getRequestCount());
        assertEquals("1", FogHubSavedPcs.playSuccessQuery(prefs, 42, 910).get("withResume"));
    }

    @Test public void cancelAndReopenWaitsOnlyForTheRestOfTheSameRestart() throws Exception {
        host.savedCert = true;
        SharedPreferences prefs = FogHubSavedPcsTest.devicePreferences();
        CountDownLatch confirmed = new CountDownLatch(1);
        connection = testConnection((pcId, newSessionId) -> {
            long delay = FogHubSavedPcs.resumeDelay(prefs, pcId, newSessionId, 1000);
            confirmed.countDown();
            return delay;
        });
        respond(quote(true));
        respond(session(true));
        Future<IOException> first = connect(true);
        assertTrue(confirmed.await(2, TimeUnit.SECONDS));
        connection.cancel();
        assertTrue(first.get(2, TimeUnit.SECONDS) instanceof FogHubConnection.ActiveRental);
        assertEquals(0, host.firstVerificationNanos);
        assertEquals(3, server.getRequestCount());

        Host reopened = new Host();
        reopened.savedCert = true;
        FogHubConnection next = new FogHubConnection(api, (pcId, newSessionId) -> {
            assertNull("Opening an active rental must not restart the timer", newSessionId);
            return FogHubSavedPcs.resumeDelay(prefs, pcId, null, 25_750);
        }, (manager, address, pcId) -> reopened);
        respond(rentalStatus(910, 42, FogHubHistory.ACTIVE));
        long start = System.nanoTime();
        next.verifyActiveHost(null, null, 42, 910, "test-account");
        assertTrue(reopened.firstVerificationNanos - start >= TimeUnit.MILLISECONDS.toNanos(250));
        assertTrue(reopened.saved);
        assertNull(reopened.pin);
        assertFalse(next.wasSubmitted());
    }

    @Test public void closedRentalInterruptsRestoreEvenWhileMoonlightIsBlocked() throws Exception {
        host.savedCert = host.waitForHost = true;
        respond(quote(true));
        respond(session(true));
        respond(rentalStatus(910, 42, FogHubHistory.CLOSED));
        Future<IOException> restoring = connect(true);
        assertActiveRentalLookup();
        assertEquals("/gamer/pc/play", server.takeRequest().getUrl().encodedPath());
        assertEquals("POST", server.takeRequest().getMethod());
        assertRentalStatusLookup();
        IOException ended = restoring.get(2, TimeUnit.SECONDS);
        assertTrue(ended instanceof FogHubConnection.RentalClosed);
        assertEquals(910, ((FogHubConnection.RentalClosed) ended).sessionId);
        assertTrue(host.firstVerificationNanos > 0);
        assertTrue(host.canceled);
        assertFalse(host.saved);
        assertNull(host.pin);
        assertEquals(4, server.getRequestCount());
    }

    @Test public void closureAfterPlayAlsoStopsAPendingPinHandshake() throws Exception {
        respond(quote(false));
        respond(session(false));
        respond(rentalStatus(910, 42, FogHubHistory.CLOSED));
        host.sendRequest.countDown();
        Future<IOException> pairing = connect(false);
        assertActiveRentalLookup();
        server.takeRequest();
        assertEquals("POST", server.takeRequest().getMethod());
        assertRentalStatusLookup();
        assertTrue(pairing.get(2, TimeUnit.SECONDS) instanceof FogHubConnection.RentalClosed);
        assertTrue(host.stopped.await(1, TimeUnit.SECONDS));
        assertFalse(host.saved);
        assertEquals(4, server.getRequestCount());
    }

    @Test public void restoreWithoutLocalPairingStopsWithoutGettingOrSubmittingPinTerms() throws Exception {
        respond(quote(true));
        respond(quote(false).put("price", 19000));
        IOException result = connect(true).get(2, TimeUnit.SECONDS);
        assertTrue(result instanceof FogHubConnection.NoSavedPairing);
        assertActiveRentalLookup();
        assertEquals("1", server.takeRequest().getUrl().queryParameter("resume"));
        assertFalse(connection.wasSubmitted());
        assertEquals(2, server.getRequestCount());
        assertNull(host.pin);
        assertFalse(host.saved);
    }

    @Test public void acceptingANewSessionInsteadOfTheRequestedRestoreIsUncertain() throws Exception {
        host.savedCert = true;
        respond(quote(true));
        respond(session(false));
        assertTrue(connect(true).get(2, TimeUnit.SECONDS) instanceof FogHubConnection.SessionUncertain);
        assertEquals(3, server.getRequestCount());
        assertFalse(host.saved);
    }

    @Test public void explicitNewPinUsesItsOwnQuoteEvenWhenALocalRestoreWasAvailable() throws Exception {
        host.savedCert = true;
        respond(quote(false));
        respond(session(false));
        host.sendRequest.countDown();
        host.finishPairing.countDown();
        assertNull(connect(quote(true), false, false).get(2, TimeUnit.SECONDS));
        assertActiveRentalLookup();
        RecordedRequest fresh = server.takeRequest();
        assertEquals("0", fresh.getUrl().queryParameter("resume"));
        assertNull(fresh.getUrl().queryParameter("use_bonus"));
        JSONObject posted = new JSONObject(server.takeRequest().getBody().utf8());
        assertFalse(posted.getBoolean("resume"));
        assertEquals(host.pin, posted.getString("pin"));
        assertFalse(posted.getBoolean("use_bonus"));
        assertTrue(host.saved);
    }

    @Test public void explicitBonusChoiceCanEnableAvailableMinutesWhenTheDefaultIsOff() throws Exception {
        JSONObject info = quote(true).put("use_bonus", false);
        host.savedCert = true;
        respond(info);
        respond(session(true));
        assertNull(connect(info, true, true).get(2, TimeUnit.SECONDS));
        assertActiveRentalLookup();
        assertNull(server.takeRequest().getUrl().queryParameter("use_bonus"));
        assertTrue(new JSONObject(server.takeRequest().getBody().utf8()).getBoolean("use_bonus"));
    }

    @Test public void expiredBonusOrRepricedPinQuoteNeedsApprovalBeforeStartingPairing() throws Exception {
        respond(quote(false).put("bonus_minutes", 0));
        assertTrue(connect(quote(true), false, true).get(2, TimeUnit.SECONDS) instanceof FogHubConnection.TermsChanged);
        assertFalse(connection.wasSubmitted());
        assertNull(host.pin);
    }

    @Test public void cannotRestoreWhenFogHubNowRequiresAPin() throws Exception {
        host.savedCert = true;
        respond(quote(false));
        assertTrue(connect(quote(true)).get(2, TimeUnit.SECONDS) instanceof FogHubConnection.NoSavedPairing);
        assertFalse(connection.wasSubmitted());
        assertNull(host.pin);
    }

    @Test public void omittedQuoteOptionsAreNotSentAsAnExplicitOverride() throws Exception {
        JSONObject approved = quote(true);
        approved.remove("insecure");
        approved.remove("use_bonus");
        respond(approved);
        respond(session(true));
        host.savedCert = true;
        assertNull(connect(approved).get(2, TimeUnit.SECONDS));
        assertActiveRentalLookup();
        assertEquals("GET", server.takeRequest().getMethod());
        JSONObject posted = new JSONObject(server.takeRequest().getBody().utf8());
        assertFalse(posted.has("insecure"));
        assertFalse(posted.has("use_bonus"));
        assertTrue(host.saved);
    }

    @Test public void priceChangeWhileTheQuoteWasOpenStopsBeforeNativePairingOrPayment() throws Exception {
        respond(quote(false).put("price", 27000));
        IOException failure = connect(false).get(2, TimeUnit.SECONDS);
        assertTrue(failure instanceof FogHubConnection.TermsChanged);
        assertEquals(27000, ((FogHubConnection.TermsChanged) failure).preflight.getInt("price"));
        assertActiveRentalLookup();
        assertEquals("GET", server.takeRequest().getMethod());
        assertEquals(2, server.getRequestCount());
        assertFalse(connection.wasSubmitted());
        assertNull(host.pin);
    }

    @Test public void providerReadFailureIsReportedBeforeContactingMoonlight() {
        FogHubApi offline = new FogHubApi(new OkHttpClient.Builder().addInterceptor(chain -> {
            throw new IOException("Provider unavailable");
        }));
        FogHubConnection attempt = new FogHubConnection(offline, NO_DELAY, (manager, address, pcId) -> {
            throw new AssertionError("No authorized host was returned");
        });
        assertThrows(FogHubConnection.QuoteUnavailable.class,
                () -> attempt.connect(null, quote(false), "test-account", false, null));
        assertFalse(attempt.wasSubmitted());
    }

    @Test public void definitiveProviderRejectionCancelsTheWaitingNativeHandshake() throws Exception {
        respond(quote(false));
        server.enqueue(new MockResponse.Builder().code(403).body("{\"message\":\"Нет доступа\"}").build());
        host.sendRequest.countDown();
        IOException result = connect(false).get(2, TimeUnit.SECONDS);
        assertTrue(result instanceof FogHubApi.ApiException);
        assertEquals(403, ((FogHubApi.ApiException) result).status);
        assertTrue(host.stopped.await(1, TimeUnit.SECONDS));
        assertFalse(host.saved);
        assertEquals(3, server.getRequestCount());
    }

    @Test public void canceledNativeRequestCannotStartASession() throws Exception {
        respond(quote(false));
        Future<IOException> result = connect(false);
        assertTrue(host.started.await(2, TimeUnit.SECONDS));
        connection.cancel();
        assertNotNull(result.get(2, TimeUnit.SECONDS));
        assertFalse(connection.wasSubmitted());
        assertFalse(host.saved);
        assertEquals(2, server.getRequestCount());
        assertActiveRentalLookup();
        assertEquals("GET", server.takeRequest().getMethod());
    }

    @Test public void localBindingChangedDuringTheNativeRequestStopsBeforePayment() throws Exception {
        respond(quote(false));
        respond(session(false));
        Future<IOException> result = connect(false);
        assertTrue(host.started.await(2, TimeUnit.SECONDS));
        host.bindingChanged = true;
        host.sendRequest.countDown();
        host.finishPairing.countDown();
        assertNotNull(result.get(2, TimeUnit.SECONDS));
        assertFalse(connection.wasSubmitted());
        assertFalse(host.saved);
        assertEquals(2, server.getRequestCount());
    }

    @Test public void simultaneousActivitiesCannotStartTwoAttemptsOnTheSamePc() throws Exception {
        respond(quote(false));
        respond(quote(false));
        Future<IOException> first = connect(false);
        assertTrue(host.started.await(2, TimeUnit.SECONDS));
        FogHubConnection second = new FogHubConnection(api, NO_DELAY, (manager, address, pcId) -> {
            throw new AssertionError("Second activity contacted the same host");
        });
        assertThrows(IOException.class, () -> second.connect(null, quote(false), "test-account", false, null));
        connection.cancel();
        assertNotNull(first.get(2, TimeUnit.SECONDS));
        assertEquals(2, server.getRequestCount());
        assertFalse(second.wasSubmitted());
    }

    @Test public void reopeningWhileTheConfirmedPinIsStillFinishingCannotUseAnOlderBinding() throws Exception {
        respond(quote(false));
        respond(session(false));
        host.sendRequest.countDown();
        Future<IOException> first = connect(false);
        assertActiveRentalLookup();
        assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS).getMethod());
        assertEquals("POST", server.takeRequest(2, TimeUnit.SECONDS).getMethod());
        FogHubConnection opening = new FogHubConnection(api, NO_DELAY, (manager, address, pcId) -> {
            throw new AssertionError("The confirmed PIN exchange still owns this PC");
        });
        try {
            assertThrows(IOException.class, () -> opening.verifyActiveHost(null, null, 42, 910, "test-account"));
        } finally {
            host.finishPairing.countDown();
        }
        assertNull(first.get(2, TimeUnit.SECONDS));
        assertEquals(3, server.getRequestCount());
    }

    @Test public void laterConfirmationSeesTheEarlierRentalBeforeRefreshingOrPayingAgain() throws Exception {
        host.savedCert = true;
        respond(quote(true));
        respond(session(true));
        assertNull(connect(true).get(2, TimeUnit.SECONDS));
        FogHubConnection later = new FogHubConnection(api, NO_DELAY, (manager, address, pcId) -> {
            throw new AssertionError("An active rental should be opened directly");
        });
        respond(activeRentals(3500000000L));
        FogHubConnection.ActiveRental active = assertThrows(FogHubConnection.ActiveRental.class,
                () -> later.connect(null, quote(true), "test-account", false, false));
        assertEquals(3500000000L, active.sessionId);
        assertFalse(later.wasSubmitted());
        assertActiveRentalLookup();
        assertEquals("GET", server.takeRequest().getMethod());
        assertEquals("POST", server.takeRequest().getMethod());
        assertActiveRentalLookup();
        assertEquals(4, server.getRequestCount());
    }

    @Test public void wrongGameOrPcInAcceptedSessionCannotRegisterAHost() throws Exception {
        host.savedCert = true;
        JSONObject response = session(true);
        response.getJSONObject("session").put("game_id", 12);
        respond(quote(true));
        respond(response);
        assertTrue(connect(true).get(2, TimeUnit.SECONDS) instanceof FogHubConnection.SessionUncertain);
        assertFalse(host.saved);
        assertEquals(3, server.getRequestCount());
    }

    @Test public void differentAccessModeInAcceptedSessionCannotRegisterAHost() throws Exception {
        host.savedCert = true;
        JSONObject response = session(true);
        response.getJSONObject("session").put("insecure", true);
        respond(quote(true));
        respond(response);
        assertTrue(connect(true).get(2, TimeUnit.SECONDS) instanceof FogHubConnection.SessionUncertain);
        assertFalse(host.saved);
        assertEquals(3, server.getRequestCount());
    }

    @Test public void missingReplyAfterResumeAlsoProtectsRecoveryFromProbingTooEarly() throws Exception {
        SharedPreferences prefs = FogHubSavedPcsTest.devicePreferences();
        connection = testConnection((pcId, newSessionId) -> FogHubSavedPcs.resumeDelay(prefs, pcId, newSessionId, 1000));
        host.savedCert = true;
        respond(quote(true));
        server.enqueue(new MockResponse.Builder().code(502).build());
        assertTrue(connect(true).get(2, TimeUnit.SECONDS) instanceof FogHubConnection.SessionUncertain);
        assertEquals(25_000, FogHubSavedPcs.resumeDelay(prefs, 42, null, 1000));
        assertEquals(3, server.getRequestCount());
        assertEquals(0, host.firstVerificationNanos);
    }

    @Test public void reopeningAnActiveRentalChecksThePairedHostWithoutSubmittingAStart() throws Exception {
        host.savedCert = true;
        connection.verifyActiveHost(null, new AddressTuple("host.example", 50001), 17, 910, "test-account");
        assertTrue(host.saved);
        assertNull(host.pin);
        assertFalse(connection.wasSubmitted());
        assertEquals(0, server.getRequestCount());
    }

    @Test public void reopenedRentalStopsOnlyForItsOwnConfirmedClosure() throws Exception {
        host.savedCert = host.waitForHost = true;
        // The first queued response is a list, which is invalid for session/view.
        respond(rentalStatus(911, 42, FogHubHistory.CLOSED));
        respond(rentalStatus(910, 43, FogHubHistory.CLOSED));
        server.enqueue(new MockResponse.Builder().code(404).build());
        respond(rentalStatus(910, 42, FogHubHistory.ACTIVE));
        respond(rentalStatus(910, 42, FogHubHistory.CLOSED));
        Future<FogHubConnection.RentalClosed> ended = worker.submit(() ->
                assertThrows(FogHubConnection.RentalClosed.class, () -> connection.verifyActiveHost(null,
                        new AddressTuple("host.example", 50001), 42, 910, "test-account")));
        for (int i = 0; i < 6; i++) assertRentalStatusLookup();
        assertEquals(910, ended.get(2, TimeUnit.SECONDS).sessionId);
        assertFalse(host.saved);
        assertFalse(connection.wasSubmitted());
        assertNull(host.pin);
    }

    @Test public void readyMoonlightDoesNotWaitForASlowStatusRequest() throws Exception {
        host.savedCert = host.waitForHost = true;
        respond(quote(true));
        respond(session(true));
        server.enqueue(new MockResponse.Builder().body(rentalStatus(910, 42, FogHubHistory.ACTIVE).toString())
                .bodyDelay(3, TimeUnit.SECONDS).build());
        Future<IOException> restoring = connect(true);
        assertActiveRentalLookup();
        server.takeRequest();
        server.takeRequest();
        assertRentalStatusLookup();
        host.finishVerification.countDown();
        assertNull(restoring.get(1, TimeUnit.SECONDS));
        assertTrue(host.saved);
        assertEquals(4, server.getRequestCount());
    }

    @Test public void activeRentalWithNoLocalPairingCannotInitiatePairingOrBilling() {
        assertThrows(FogHubConnection.NoSavedPairing.class, () ->
                connection.verifyActiveHost(null, new AddressTuple("host.example", 50001), 17, 910, "test-account"));
        assertFalse(host.saved);
        assertNull(host.pin);
        assertEquals(0, server.getRequestCount());
    }

    @Test public void acceptsOnlyExplicitHostAndPortFromTheProvider() throws Exception {
        assertEquals(new AddressTuple("1.2.3.4", 47984), FogHubConnection.parseAddress("1.2.3.4:47984"));
        assertEquals(new AddressTuple("2001:db8::1", 50001), FogHubConnection.parseAddress("[2001:db8::1]:50001"));
        for (String invalid : new String[]{"example.com", "example.com:0", "example.com:65536",
                "https://example.com:99", "x@example.com:99", "example.com:99/", "example.com:99?x",
                "example.com:99#x", "example.com:99\\other", " example.com:99", "2001:db8::1:99"}) {
            assertThrows(invalid, IOException.class, () -> FogHubConnection.parseAddress(invalid));
        }
    }

    @Test public void hostIdentityCanBeUsedAsOneMoonlightCacheFileName() throws Exception {
        assertEquals("{2f18777d-b321-40f7-b083-a2f3bdf85994}",
                FogHubConnection.hostId("{2f18777d-b321-40f7-b083-a2f3bdf85994}"));
        for (String invalid : new String[]{null, "", " ", ".", "..", "host/other", "host\\other"}) {
            assertThrows(IOException.class, () -> FogHubConnection.hostId(invalid));
        }
    }
}
