package com.limelight.foghub;

import android.content.Context;

import com.limelight.binding.PlatformBinding;
import com.limelight.computers.ComputerManagerService.ComputerManagerBinder;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.ComputerDetails.AddressTuple;
import com.limelight.nvstream.http.HostHttpResponseException;
import com.limelight.nvstream.http.LimelightCryptoProvider;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.http.PairingManager;

import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParserException;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.Call;

import static com.limelight.foghub.FogHubApi.Endpoint;

/** One user-confirmed attempt. Only the authorized provider receives the PIN. */
final class FogHubConnection {
    static final class TermsChanged extends IOException {
        final JSONObject preflight;
        TermsChanged(JSONObject preflight) { this.preflight = preflight; }
    }

    static final class QuoteUnavailable extends IOException {
        QuoteUnavailable(IOException cause) { super(cause); }
    }

    static final class NoSavedPairing extends IOException {}

    static final class AlreadyPaired extends IOException {
        final ComputerDetails host;
        AlreadyPaired(ComputerDetails host) { this.host = host; }
    }

    static final class StalePairing extends IOException {
        StalePairing(Throwable cause) { super("Moonlight pairing is no longer valid", cause); }
    }

    static final class BindingConflict extends IOException {}

    static final class PinHostNotReady extends IOException {
        PinHostNotReady(IOException cause) { super(cause); }
    }

    static final class ActiveRental extends IOException {
        final long sessionId;
        ActiveRental(long sessionId, Throwable cause) {
            super(cause);
            this.sessionId = sessionId;
        }
    }

    static final class SessionUncertain extends IOException {
        SessionUncertain(Throwable cause) { super(cause); }
    }

    interface Host {
        boolean hasSavedPairing(long activeSessionId) throws IOException;
        boolean canRegister();
        PinPairing preparePairing() throws IOException;
        void verifyAndSave(boolean resumed, long sessionId, int ping, long receivedAt) throws IOException;
        void cancel();
    }

    interface PinPairing {
        void pair(String pin, Runnable requestSent) throws IOException;
    }

    interface HostFactory {
        Host open(ComputerManagerBinder manager, AddressTuple address, int pcId);
    }

    interface DevicePairing {
        ComputerDetails read() throws IOException;
    }

    private final FogHubApi api;
    private final HostFactory hosts;
    private static final Set<Integer> connectingPcs = Collections.synchronizedSet(new HashSet<>());
    private boolean started, canceled, submitted;
    private long quoteReceivedAt;
    private long confirmedSessionId;
    private Call providerCall;
    private Host activeHost;

    FogHubConnection(Context context, long accountId) {
        Context app = context.getApplicationContext();
        api = FogHubApi.get();
        hosts = (manager, address, pcId) -> {
            FogHubSavedPcs saved = FogHubSavedPcs.get(app);
            return new MoonlightHost(saved, manager, manager.getUniqueId(), PlatformBinding.getCryptoProvider(app),
                    address, pcId, () -> saved.devicePairing(app, manager, accountId, pcId));
        };
    }

    FogHubConnection(FogHubApi api, HostFactory hosts) {
        this.api = api;
        this.hosts = hosts;
    }

    // Reopening a rental already confirmed active must never submit a play request.
    void verifyActiveHost(ComputerManagerBinder manager, AddressTuple address, int pcId, long sessionId) throws IOException {
        lockPc(pcId);
        try {
            Host host = hosts.open(manager, address, pcId);
            synchronized (this) {
                checkCanceled();
                activeHost = host;
            }
            if (!host.hasSavedPairing(sessionId)) throw new NoSavedPairing();
            host.verifyAndSave(true, sessionId, -1, 0);
        } finally {
            releasePc(pcId);
        }
    }

    private static void lockPc(int pcId) throws IOException {
        if (pcId <= 0 || !connectingPcs.add(pcId)) throw new IOException("Invalid or concurrently connecting PC");
    }

    private synchronized void releasePc(int pcId) {
        if (activeHost != null) activeHost.cancel();
        activeHost = null;
        if (pcId > 0) connectingPcs.remove(pcId);
    }

    static AddressTuple parseAddress(String value) throws IOException {
        try {
            URI address = new URI("moonlight://" + value).parseServerAuthority();
            if (address.getHost() != null && address.getPort() > 0 && address.getPort() <= 65535 &&
                    address.getRawUserInfo() == null && address.getRawPath().isEmpty() &&
                    address.getRawQuery() == null && address.getRawFragment() == null &&
                    value.indexOf('%') < 0) {
                return new AddressTuple(address.getHost(), address.getPort());
            }
        } catch (URISyntaxException ignored) {}
        throw new IOException("Invalid Moonlight address");
    }

    static String hostId(String id) throws IOException {
        // Moonlight also uses this identifier as a cache filename.
        if (id == null || id.trim().isEmpty() || id.equals(".") || id.equals("..") ||
                id.indexOf('/') >= 0 || id.indexOf('\\') >= 0 || id.indexOf(0) >= 0) {
            throw new IOException("Invalid Moonlight PC identifier");
        }
        return id;
    }

    synchronized boolean wasSubmitted() {
        return submitted;
    }

    synchronized void cancel() {
        canceled = true;
        if (providerCall != null) providerCall.cancel();
        if (activeHost != null) activeHost.cancel();
    }

    synchronized boolean cancelBeforeSubmission() {
        if (submitted) return false;
        cancel();
        return true;
    }

    private synchronized void checkCanceled() throws InterruptedIOException {
        if (canceled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }

    void connect(ComputerManagerBinder manager, JSONObject preflight, String bearer, boolean resume,
                 Boolean useBonus) throws IOException {
        synchronized (this) {
            checkCanceled();
            if (started) throw new IOException("This connection has already been attempted");
            started = true;
        }
        int lockedPc = 0;
        try {
            int pc = preflight.getJSONObject("pc").getInt("id");
            lockPc(pc);
            lockedPc = pc;
            checkActiveRental(bearer, pc);
            preflight = refreshQuote(preflight, bearer, resume, useBonus);
            AddressTuple address = parseAddress(preflight.getString("url_moonlight"));
            Host host = hosts.open(manager, address, pc);
            synchronized (this) {
                checkCanceled();
                activeHost = host;
            }
            PinPairing prepared = null;
            if (resume) {
                if (!host.hasSavedPairing(0)) throw new NoSavedPairing();
            } else {
                long startedAt = System.nanoTime();
                prepared = host.preparePairing();
                checkCanceled();
                // The PC may have been rebooting since the user confirmed the price.
                if (System.nanoTime() - startedAt >= TimeUnit.SECONDS.toNanos(20)) {
                    checkActiveRental(bearer, pc);
                    preflight = refreshQuote(preflight, bearer, false, useBonus);
                }
            }

            JSONObject body = new JSONObject().put("id", pc).put("gameId", preflight.getInt("game_id"))
                    .put("resume", resume);
            if (useBonus != null) body.put("use_bonus", useBonus);
            else if (preflight.has("use_bonus")) body.put("use_bonus", preflight.getBoolean("use_bonus"));
            if (preflight.has("insecure")) body.put("insecure", preflight.getBoolean("insecure"));
            if (resume) authorize(host, bearer, body);
            else pairAndAuthorize(host, prepared, bearer, body);
            host.verifyAndSave(resume, confirmedSessionId, FogHubDisplay.pingMillis(preflight.getJSONObject("pc")), quoteReceivedAt);
        } catch (IOException | JSONException | RuntimeException error) {
            if (confirmedSessionId > 0) throw new ActiveRental(confirmedSessionId, error);
            if (wasSubmitted() && !(error instanceof FogHubApi.ApiException rejection &&
                    (rejection.status == 400 || rejection.status == 401 || rejection.status == 403 ||
                            rejection.status == 404 || rejection.status == 429))) {
                // Without a valid reply, a submitted request may still have opened a rental.
                throw new SessionUncertain(error);
            }
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Invalid connection response", error);
        } finally {
            releasePc(lockedPc);
        }
    }

    private void checkActiveRental(String bearer, int pc) throws IOException, JSONException {
        JSONObject rentals = read(Endpoint.SESSIONS, bearer, FogHubHistory.activePcQuery(pc));
        long active = FogHubHistory.activeSessionForPc(rentals, pc);
        if (active > 0) throw new ActiveRental(active, null);
    }

    private JSONObject refreshQuote(JSONObject approved, String bearer, boolean resume, Boolean useBonus)
            throws IOException, JSONException {
        int pc = approved.getJSONObject("pc").getInt("id");
        int game = approved.getInt("game_id");
        Map<String, String> query = new HashMap<>();
        query.put("id", String.valueOf(pc));
        query.put("gameId", String.valueOf(game));
        query.put("resume", resume ? "1" : "0");
        JSONObject fresh = read(Endpoint.PLAY_INFO, bearer, query);
        quoteReceivedAt = System.currentTimeMillis();
        if (fresh.getJSONObject("pc").getInt("id") != pc || fresh.getInt("game_id") != game) {
            throw new IOException("Unexpected FogHub PC or game");
        }
        if (resume && (!approved.getBoolean("resume") || approved.getBoolean("requires_pin") ||
                !fresh.getBoolean("resume") || fresh.getBoolean("requires_pin"))) throw new NoSavedPairing();
        if (!resume && (fresh.getBoolean("resume") || !fresh.getBoolean("requires_pin"))) {
            throw new IOException("FogHub did not provide PIN pairing");
        }
        if ((useBonus == null && !Objects.equals(approved.opt("use_bonus"), fresh.opt("use_bonus"))) ||
                (Boolean.TRUE.equals(useBonus) && fresh.getInt("bonus_minutes") <= 0)) {
            throw new TermsChanged(fresh);
        }
        for (String field : new String[]{"price", "balance", "bonus_minutes", "allow_insecure", "insecure", "url_moonlight"}) {
            if (!Objects.equals(fresh.opt(field), approved.opt(field))) throw new TermsChanged(fresh);
        }
        return fresh;
    }

    private JSONObject read(Endpoint endpoint, String bearer, Map<String, String> query) throws IOException {
        try {
            return exchange(endpoint, bearer, null, query);
        } catch (FogHubApi.ApiException response) {
            throw response;
        } catch (IOException network) {
            throw new QuoteUnavailable(network);
        }
    }

    private JSONObject exchange(Endpoint endpoint, String bearer, JSONObject body, Map<String, String> query)
            throws IOException {
        Call call = api.call(endpoint, bearer, body, query);
        synchronized (this) {
            checkCanceled();
            if (endpoint == Endpoint.PLAY) submitted = true;
            providerCall = call;
        }
        try {
            return FogHubApi.parse(call.execute());
        } finally {
            synchronized (this) { providerCall = null; }
        }
    }

    private void authorize(Host host, String bearer, JSONObject body) throws IOException, JSONException {
        if (!host.canRegister()) throw new BindingConflict();
        JSONObject response = exchange(Endpoint.PLAY, bearer, body, null);
        JSONObject session = response.getJSONObject("session");
        if (response.getBoolean("with_resume") != body.getBoolean("resume") ||
                response.getJSONObject("pc").getInt("id") != body.getInt("id") ||
                session.getInt("pc_id") != body.getInt("id") ||
                (!session.isNull("game_id") && session.getInt("game_id") != body.getInt("gameId"))) {
            throw new IOException("Session does not match the selected PC and game");
        }
        for (String flag : new String[]{"insecure", "use_bonus"}) {
            if (session.has(flag) && body.has(flag) && !Objects.equals(session.get(flag), body.get(flag))) {
                throw new IOException("Session does not match the approved options");
            }
        }
        confirmedSessionId = session.getLong("id");
    }

    private void pairAndAuthorize(Host host, PinPairing prepared, String bearer, JSONObject body)
            throws JSONException, IOException {
        String pin = PairingManager.generatePinString();
        body.put("pin", pin);
        CountDownLatch sentOrFailed = new CountDownLatch(1);
        AtomicBoolean sent = new AtomicBoolean();
        FutureTask<Void> handshake = new FutureTask<>(() -> {
            try {
                prepared.pair(pin, () -> {
                    sent.set(true);
                    sentOrFailed.countDown();
                });
                return null;
            } finally {
                sentOrFailed.countDown();
            }
        });
        Thread pairing = new Thread(handshake, "FogHub Moonlight pairing");
        pairing.start();
        try {
            if (!sentOrFailed.await(20, TimeUnit.SECONDS)) {
                throw new PinHostNotReady(null);
            }
            if (!sent.get() || handshake.isDone()) {
                handshake.get(1, TimeUnit.SECONDS);
                if (!sent.get()) throw new IOException("Moonlight did not request a PIN");
            }
            authorize(host, bearer, body);
            handshake.get(45, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException failure) {
                if (!sent.get() && isTemporaryHostFailure(failure)) throw new PinHostNotReady(failure);
                throw failure;
            }
            throw new IOException("Moonlight pairing failed", e);
        } catch (TimeoutException e) {
            throw new IOException("Moonlight pairing failed", e);
        } finally {
            if (!handshake.isDone()) {
                host.cancel();
                pairing.interrupt();
                try {
                    pairing.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static boolean isTemporaryHostFailure(IOException failure) {
        if (failure instanceof HostHttpResponseException response) {
            int status = response.getErrorCode();
            return status == 502 || status == 503 || status == 504;
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException || cause instanceof SocketException || cause instanceof EOFException) {
                return true;
            }
        }
        return false;
    }

    static class MoonlightHost implements Host, NvHTTP.PairingObserver {
        private final FogHubSavedPcs.Computers manager;
        private final FogHubSavedPcs bindings;
        private final String clientId;
        private final DevicePairing devicePairing;
        private ComputerDetails previous;
        private boolean legacy;
        private final int pcId;
        private final LimelightCryptoProvider crypto;
        private AddressTuple address;
        private String uuid;
        private X509Certificate cert;
        private FogHubSavedPcs.PendingPairing pending;
        private Call call;
        private volatile boolean canceled;
        private volatile Runnable pinSent;

        MoonlightHost(FogHubSavedPcs bindings, FogHubSavedPcs.Computers manager, String clientId,
                      LimelightCryptoProvider crypto, AddressTuple address, int pcId, DevicePairing devicePairing) {
            this.manager = manager;
            this.address = address;
            this.pcId = pcId;
            this.bindings = bindings;
            this.clientId = clientId;
            this.devicePairing = devicePairing;
            previous = bindings.pairedComputer(manager, pcId);
            this.crypto = crypto;
        }

        @Override public synchronized void onCallStart(Call call) {
            this.call = call;
            if (canceled) call.cancel();
        }

        @Override public void onPinRequestSent() {
            Runnable sent = pinSent;
            if (!canceled && sent != null) sent.run();
        }

        @Override public synchronized void cancel() {
            canceled = true;
            if (call != null) call.cancel();
            notifyAll();
        }

        private synchronized void pauseBeforeRetry(long nanos) throws InterruptedIOException {
            if (!canceled && nanos > 0) {
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, nanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
            if (canceled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        }

        NvHTTP client(X509Certificate pin) throws IOException {
            return new NvHTTP(address, 0, clientId, pin, crypto, this);
        }

        @Override public boolean hasSavedPairing(long activeSessionId) throws IOException {
            pending = bindings.pendingPairing(pcId, activeSessionId);
            if (pending != null) {
                previous = pending.previous;
                legacy = pending.legacy;
                uuid = pending.host.uuid;
                cert = pending.host.serverCert;
                if (address == null) address = pending.host.manualAddress;
                if (!canRegister()) throw new BindingConflict();
                return true;
            }
            if (address == null) {
                if (previous == null || previous.manualAddress == null) return false;
                address = previous.manualAddress;
            }
            // A rented PC can expose a different Sunshine UUID until FogHub restores access.
            // A known FogHub binding already has the certificate needed to verify it after resume.
            if (previous == null) {
                String reportedUuid = null;
                try {
                    reportedUuid = client(null).getComputerDetails(false).uuid;
                } catch (XmlPullParserException | IOException ignored) {
                    if (canceled) throw new InterruptedIOException();
                }
                previous = bindings.legacyComputer(manager, address, reportedUuid);
                if (previous == null) return false;
                legacy = true;
                if (reportedUuid != null) verifyOriginalIdentity(FogHubSavedPcs.hasAddress(previous, address));
            }
            uuid = hostId(previous.uuid);
            cert = previous.serverCert;
            return canRegister();
        }

        @Override public boolean canRegister() {
            return bindings.canPair(manager, previous, legacy, uuid, pcId);
        }

        private void verifyOriginalIdentity(boolean allowSuspended) throws IOException {
            try {
                if (previous.uuid.equals(client(previous.serverCert).getComputerDetails(false).uuid)) return;
            } catch (SSLPeerUnverifiedException wrongCertificate) {
                throw new BindingConflict();
            } catch (XmlPullParserException | IOException ignored) {
                if (canceled) throw new InterruptedIOException();
                if (allowSuspended) return;
            }
            throw new BindingConflict();
        }

        @Override public PinPairing preparePairing() throws IOException {
            NvHTTP http = client(null);
            ComputerDetails remembered = devicePairing.read();
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            long delay = TimeUnit.SECONDS.toNanos(1);
            while (!canceled) {
                try {
                    String info = http.getServerInfo(true);
                    uuid = hostId(http.getComputerDetails(info).uuid);
                    if (previous == null && manager.getComputer(uuid) != null) {
                        previous = bindings.legacyComputer(manager, address, uuid);
                        legacy = previous != null;
                    }
                    if (!canRegister()) throw new BindingConflict();
                    // Sunshine can duplicate a still-paired client's certificate if sent another PIN.
                    // Only this account's binding or an identical native PC may be reused.
                    boolean same = FogHubSavedPcs.samePairing(previous, remembered);
                    if (previous != null) checkBeforePin(previous, same || legacy);
                    if (remembered != null && !same) checkBeforePin(remembered, previous == null);
                    return (pin, sent) -> pair(http, info, pin, sent);
                } catch (XmlPullParserException e) {
                    throw new IOException("Invalid Moonlight server information", e);
                } catch (IOException e) {
                    if (!isTemporaryHostFailure(e)) throw e;
                    pauseBeforeRetry(Math.min(delay, deadline - System.nanoTime()));
                    if (System.nanoTime() >= deadline) throw new PinHostNotReady(e);
                    delay = Math.min(delay * 2, TimeUnit.SECONDS.toNanos(8));
                }
            }
            throw new InterruptedIOException();
        }

        private void checkBeforePin(ComputerDetails trusted, boolean canReuse) throws IOException {
            boolean personal = trusted == previous && uuid.equals(trusted.uuid) && !bindings.owns(previous, pcId);
            ComputerDetails verified;
            try {
                verified = client(trusted.serverCert).getComputerDetails(true);
            } catch (SSLPeerUnverifiedException changedLeaf) {
                if (personal) throw new BindingConflict();
                return;
            } catch (IOException failure) {
                if (failure instanceof HostHttpResponseException response && response.getErrorCode() == 401) return;
                if (canceled || isTemporaryHostFailure(failure)) throw failure;
                throw new PinHostNotReady(failure);
            } catch (XmlPullParserException invalid) {
                throw new PinHostNotReady(new IOException("Invalid Moonlight server information", invalid));
            }
            if (personal && !trusted.uuid.equals(verified.uuid)) throw new BindingConflict();
            if (verified.pairState == PairingManager.PairState.NOT_PAIRED) return;
            if (verified.pairState != PairingManager.PairState.PAIRED) throw new PinHostNotReady(null);
            if (!canReuse || !trusted.uuid.equals(uuid) || !uuid.equals(hostId(verified.uuid))) throw new BindingConflict();
            verified.serverCert = trusted.serverCert;
            verified.activeAddress = verified.manualAddress = address;
            synchronized (manager) {
                if (canceled) throw new InterruptedIOException();
                if (!bindings.save(manager, previous, legacy, verified, pcId, -1, 0, null)) throw new BindingConflict();
            }
            throw new AlreadyPaired(verified);
        }

        private void pair(NvHTTP http, String info, String pin, Runnable requestSent) throws IOException {
            try {
                ComputerDetails existing = manager.getComputer(uuid);
                if (!canRegister()) throw new BindingConflict();
                pinSent = requestSent;
                PairingManager pairing = http.getPairingManager();
                boolean removeOnFailure = existing == null || existing.serverCert == null;
                if (pairing.pair(info, pin, removeOnFailure) != PairingManager.PairState.PAIRED || pairing.getPairedCert() == null) {
                    throw new IOException("Moonlight pairing failed");
                }
                cert = pairing.getPairedCert();
            } catch (XmlPullParserException e) {
                throw new IOException("Invalid Moonlight server information", e);
            } finally {
                pinSent = null;
            }
        }

        @Override public void verifyAndSave(boolean resumed, long sessionId, int ping, long receivedAt) throws IOException {
            if (cert == null || uuid == null || uuid.trim().isEmpty()) throw new IOException("Missing pairing");
            if (!resumed) {
                // Even if the screen just closed, keep both sides of the confirmed PIN exchange for recovery.
                pending = bindings.rememberPairing(manager, previous, legacy, uuid, cert, address, pcId, sessionId, ping, receivedAt);
            } else if (pending != null) {
                ping = pending.ping;
                receivedAt = pending.receivedAt;
            }
            NvHTTP http = client(cert);
            boolean restoringSaved = resumed && pending == null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            ComputerDetails verified;
            while (true) {
                if (canceled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                try {
                    verified = http.getComputerDetails(true);
                } catch (IOException | XmlPullParserException failure) {
                    // A newly paired PC can also restart its HTTP service while FogHub grants access.
                    if (canceled) throw new InterruptedIOException();
                    if (System.nanoTime() >= deadline ||
                            (!restoringSaved && !(failure instanceof IOException io && isTemporaryHostFailure(io)))) {
                        if (failure instanceof SSLPeerUnverifiedException ||
                                failure instanceof HostHttpResponseException host && host.getErrorCode() == 401) {
                            throw new StalePairing(failure);
                        }
                        throw new IOException("Unable to verify Moonlight pairing", failure);
                    }
                    verified = null;
                }
                if (verified != null) {
                    if (!uuid.equals(hostId(verified.uuid)) && !(restoringSaved && bindings.owns(previous, pcId))) {
                        throw new IOException("Unexpected Moonlight PC");
                    }
                    if (verified.pairState == PairingManager.PairState.PAIRED) break;
                    // A pinned host can acknowledge the PIN before serverinfo reflects it.
                    if (System.nanoTime() >= deadline) throw new StalePairing(null);
                }
                pauseBeforeRetry(Math.min(TimeUnit.SECONDS.toNanos(1), deadline - System.nanoTime()));
            }
            verified.activeAddress = verified.manualAddress = address;
            verified.serverCert = cert;
            // Keep host registration and its label ordered with the user's Delete PC action.
            synchronized (manager) {
                if (canceled || !bindings.save(manager, previous, legacy, verified, pcId, ping, receivedAt, pending)) {
                    throw new IOException("Unable to save paired PC");
                }
            }
        }
    }
}
