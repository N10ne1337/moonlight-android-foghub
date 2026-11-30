package com.limelight.foghub;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteException;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.text.format.DateUtils;

import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.computers.ComputerDatabaseManager;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.PairingManager.PairState;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import okio.ByteString;

/** Provider PC IDs and last ping readings, bound to locally verified Moonlight certificates. */
public final class FogHubSavedPcs {
    public interface Computers {
        ComputerDetails getComputer(String uuid);
        List<ComputerDetails> getPairedComputersByAddress(ComputerDetails.AddressTuple address);
        boolean replacePairedComputer(ComputerDetails previous, ComputerDetails verified, String bindings);
    }

    private static final String PREF = "foghub_paired_pc_pings";
    private static final long RESUME_QUIET_MS = 25_000;
    private static volatile FogHubSavedPcs instance;
    private volatile Map<String, Reading> byUuid = new HashMap<>();
    private Map<Integer, JSONObject> pendingByPc = new HashMap<>();
    private final Consumer<String> persist;
    private final String installation;
    private volatile boolean legacyDevice;

    enum Access {
        FIRST, AGAIN, RESUME;

        static Access local(boolean paired, boolean seen, long pairingOwner, long accountId) {
            if (paired && accountId > 0 && pairingOwner == accountId) return RESUME;
            return seen ? AGAIN : FIRST;
        }

        Access forQuote(boolean resume, boolean requiresPin) {
            return this == RESUME && (!resume || requiresPin) ? AGAIN : this;
        }
    }

    private static SharedPreferences device(Context context) {
        // Shared preferences are excluded from Android backup and device transfer.
        return context.getSharedPreferences("foghub_device_pairings", Context.MODE_PRIVATE);
    }

    static synchronized long resumeDelay(Context context, int pcId, Long newSessionId) {
        return resumeDelay(device(context), pcId, newSessionId, SystemClock.elapsedRealtime());
    }

    // Keep the original deadline when the user reopens the rental or Android recreates the process.
    static long resumeDelay(SharedPreferences prefs, int pcId, Long newSessionId, long now) {
        String key = "resumeAfter/" + pcId;
        if (newSessionId != null) {
            SharedPreferences.Editor edit = prefs.edit().putLong(key, now + RESUME_QUIET_MS);
            if (newSessionId > 0) edit.putLong("resumedSession/" + pcId, newSessionId);
            edit.apply();
            return RESUME_QUIET_MS;
        }
        long deadline = prefs.getLong(key, 0);
        if (deadline == 0) return 0;
        long remaining = deadline - now;
        if (remaining > 0 && remaining <= RESUME_QUIET_MS) return remaining;
        prefs.edit().remove(key).apply();
        return 0;
    }

    static Map<String, String> playSuccessQuery(Context context, int pcId, long sessionId) {
        return playSuccessQuery(device(context), pcId, sessionId);
    }

    static Map<String, String> playSuccessQuery(SharedPreferences prefs, int pcId, long sessionId) {
        Map<String, String> query = new HashMap<>();
        query.put("id", Integer.toString(pcId));
        if (sessionId > 0 && prefs.getLong("resumedSession/" + pcId, 0) == sessionId) {
            query.put("withResume", "1");
        }
        return query;
    }

    public static long pollingDelay(Context context, ComputerDetails host) {
        FogHubSavedPcs saved = instance;
        Reading binding = saved == null ? null : saved.bindingFor(host);
        return binding == null ? 0 : resumeDelay(context, binding.pcId, null);
    }

    Access access(Context context, Computers computers, long accountId, int pcId, boolean activeRental) {
        SharedPreferences prefs = device(context);
        String key = accountId + "/" + pcId;
        long owner = prefs.getLong("owner/" + pcId, prefs.getLong("legacyOwner", 0));
        boolean seen = prefs.getBoolean(key, false);
        ComputerDetails local = pairedComputer(computers, pcId);
        // Older versions also wrote "pin/" on temporary 401s. Only a verified certificate mismatch counts.
        boolean paired = local != null && (activeRental || !prefs.getBoolean("certificateChanged/" + key, false));
        Access access = Access.local(paired, seen, owner, accountId);
        if (!activeRental && access == Access.RESUME && !prefs.contains("cert/" + key)) {
            rememberDevice(prefs, accountId, pcId, local);
        }
        return access;
    }

    // Only an existing sign-in from beta.1 can claim previously unlabelled bindings on this device.
    static synchronized void migrateDevice(Context context, long accountId) {
        device(context).edit().putLong("legacyOwner", accountId).apply();
        if (instance != null) instance.legacyDevice = true;
    }

    static void certificateChanged(Context context, long accountId, int pcId) {
        if (accountId > 0) device(context).edit().putBoolean("certificateChanged/" + accountId + "/" + pcId, true).apply();
    }

    static void rememberDevice(Context context, long accountId, int pcId, ComputerDetails verified) {
        rememberDevice(device(context), accountId, pcId, verified);
    }

    static void rememberDevice(SharedPreferences prefs, long accountId, int pcId, ComputerDetails verified) {
        if (accountId <= 0 || verified == null || verified.uuid == null || verified.serverCert == null) return;
        String key = accountId + "/" + pcId;
        try {
            prefs.edit().putBoolean(key, true).putLong("owner/" + pcId, accountId)
                    .putString("uuid/" + key, verified.uuid)
                    .putString("cert/" + key, ByteString.of(verified.serverCert.getEncoded()).base64())
                    .remove("certificateChanged/" + key).remove("pin/" + key).apply();
        } catch (CertificateEncodingException invalid) {
            LimeLog.warning("Unable to retain verified FogHub certificate");
        }
    }

    ComputerDetails devicePairing(Context context, Computers computers, long accountId, int pcId) throws IOException {
        return devicePairing(device(context), computers, accountId, pcId);
    }

    ComputerDetails devicePairing(SharedPreferences prefs, Computers computers, long accountId, int pcId) throws IOException {
        if (accountId <= 0) return null;
        // Earlier versions stored only the owner. A matching native binding still carries its verified leaf.
        long owner = prefs.getLong("owner/" + pcId, prefs.getLong("legacyOwner", 0));
        if (owner == accountId) {
            ComputerDetails local = pairedComputer(computers, pcId);
            if (local != null) return local;
        }
        String key = accountId + "/" + pcId;
        String encoded = prefs.getString("cert/" + key, null);
        if (encoded == null) return null;
        try {
            return identity(prefs.getString("uuid/" + key, null), encoded);
        } catch (CertificateException invalid) {
            throw new IOException("Invalid remembered FogHub certificate", invalid);
        }
    }

    public static synchronized FogHubSavedPcs get(Context context) {
        if (instance == null) {
            Context app = context.getApplicationContext();
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app);
            String legacy = prefs.getString(PREF, null);
            try {
                SharedPreferences device = device(app);
                String installation = device.getString("installation", null);
                if (installation == null) {
                    installation = UUID.randomUUID().toString();
                    device.edit().putString("installation", installation).apply();
                }
                instance = new FogHubSavedPcs(ComputerDatabaseManager.loadFogHubBindings(app, legacy),
                        value -> ComputerDatabaseManager.storeFogHubBindings(app, value),
                        installation, device.getLong("legacyOwner", 0) > 0);
                if (legacy != null) prefs.edit().remove(PREF).apply();
            } catch (SQLiteException unavailable) {
                LimeLog.warning("Unable to load FogHub PC bindings");
                // Allow the normal PC list to open. The next lookup retries the authoritative store.
                return new FogHubSavedPcs(null, null, "", false);
            }
        }
        return instance;
    }

    FogHubSavedPcs(String saved, Consumer<String> persist, String installation, boolean legacyDevice) {
        this.persist = persist;
        this.installation = installation;
        this.legacyDevice = legacyDevice;
        if (saved == null) return;
        try {
            JSONArray all = new JSONArray(saved);
            for (int i = 0; i < all.length(); i++) {
                JSONObject pending = all.optJSONObject(i);
                if (pending != null && pending.optInt("pc") > 0 && pending.optLong("session") > 0) {
                    pendingByPc.put(pending.optInt("pc"), pending);
                    continue;
                }
                JSONArray row = all.optJSONArray(i);
                if (row == null || (row.length() != 5 && row.length() != 6)) continue;
                String uuid = row.optString(0, "");
                Reading reading = new Reading(row.optInt(1), row.optString(2, ""),
                        row.optInt(3, -1), row.optLong(4), row.length() == 5 || row.optBoolean(5, false));
                if (!uuid.isEmpty() && reading.pcId > 0 && !reading.certPin.isEmpty()) byUuid.put(uuid, reading);
            }
        } catch (JSONException ignored) {
            // A missing or obsolete label must never affect Moonlight's paired-host database.
        }
    }

    synchronized ComputerDetails pairedComputer(Computers computers, int pcId) {
        ComputerDetails saved = null;
        for (Map.Entry<String, Reading> entry : byUuid.entrySet()) {
            Reading r = entry.getValue();
            if (r.pcId != pcId) continue;
            ComputerDetails host = computers.getComputer(entry.getKey());
            ComputerDetails snapshot = host == null ? null : new ComputerDetails(host);
            if (snapshot != null && r.matches(snapshot.serverCert)) {
                if (saved != null) return null;
                // A suspended host may report unpaired or move to a different endpoint until restored.
                saved = snapshot;
            }
        }
        return saved;
    }

    public static boolean samePairing(ComputerDetails current, ComputerDetails expected) {
        if (current == null || expected == null) return current == expected;
        return expected.uuid.equals(current.uuid) && expected.serverCert != null &&
                expected.serverCert.equals(current.serverCert);
    }

    public static boolean hasAddress(ComputerDetails host, ComputerDetails.AddressTuple address) {
        return address.equals(host.manualAddress) || address.equals(host.localAddress) ||
                address.equals(host.remoteAddress) || address.equals(host.ipv6Address);
    }

    synchronized ComputerDetails legacyComputer(Computers computers, ComputerDetails.AddressTuple address, String uuid)
            throws FogHubConnection.BindingConflict {
        List<ComputerDetails> matches = computers.getPairedComputersByAddress(address);
        if (matches.size() > 1) throw new FogHubConnection.BindingConflict();
        ComputerDetails candidate = uuid == null ? null : computers.getComputer(uuid);
        if (!matches.isEmpty()) {
            if (uuid != null && !uuid.equals(matches.get(0).uuid)) throw new FogHubConnection.BindingConflict();
            candidate = matches.get(0);
        }
        if (candidate == null) return null;
        if (candidate.serverCert == null || byUuid.containsKey(candidate.uuid)) throw new FogHubConnection.BindingConflict();
        return new ComputerDetails(candidate);
    }

    synchronized boolean owns(ComputerDetails previous, int pcId) {
        Reading r = previous == null ? null : byUuid.get(previous.uuid);
        return r != null && r.pcId == pcId && r.owned && r.matches(previous.serverCert);
    }

    synchronized boolean canPair(Computers computers, ComputerDetails previous, boolean legacy, String uuid, int pcId) {
        if (persist == null || !samePairing(pairedComputer(computers, pcId), legacy ? null : previous)) return false;
        Reading destination = byUuid.get(uuid);
        ComputerDetails existing = computers.getComputer(uuid);
        if (legacy) return destination == null && previous != null && samePairing(existing, previous);
        return (destination == null || destination.pcId == pcId) &&
                (existing == null || samePairing(existing, previous));
    }

    // The PIN exchange authenticated this leaf. Registration still needs a pinned, paired serverinfo.
    static final class PendingPairing {
        final JSONObject record;
        final ComputerDetails host, previous;
        final boolean legacy;
        final int ping;
        final long receivedAt;

        private PendingPairing(JSONObject record) throws IOException {
            this.record = record;
            try {
                host = identity(record.getString("uuid"), record.getString("cert"));
                host.manualAddress = FogHubConnection.parseAddress(record.getString("address"));
                previous = record.has("previousUuid") ? identity(record.getString("previousUuid"), record.getString("previousCert")) : null;
                legacy = record.getBoolean("legacy");
                ping = record.getInt("ping");
                receivedAt = record.getLong("receivedAt");
            } catch (JSONException | CertificateException e) {
                throw new IOException("Invalid pending FogHub pairing", e);
            }
        }

    }

    private static ComputerDetails identity(String uuid, String encoded) throws CertificateException, IOException {
        ComputerDetails identity = new ComputerDetails();
        identity.uuid = FogHubConnection.hostId(uuid);
        ByteString bytes = ByteString.decodeBase64(encoded);
        if (bytes == null) throw new IOException("Invalid stored FogHub certificate");
        identity.serverCert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(bytes.toByteArray()));
        return identity;
    }

    synchronized PendingPairing pendingPairing(int pcId, long sessionId) throws IOException {
        JSONObject record = pendingByPc.get(pcId);
        if (record == null || record.optLong("session") != sessionId) return null;
        // The Moonlight database can be restored on a different device while the rental is active.
        boolean local = record.has("installation") ? installation.equals(record.optString("installation")) : legacyDevice;
        return local ? new PendingPairing(record) : null;
    }

    synchronized PendingPairing rememberPairing(Computers computers, ComputerDetails previous, boolean legacy,
            String uuid, X509Certificate cert, ComputerDetails.AddressTuple address, int pcId, long sessionId,
            int ping, long receivedAt) throws IOException {
        if (sessionId <= 0 || !canPair(computers, previous, legacy, uuid, pcId)) throw new FogHubConnection.BindingConflict();
        try {
            JSONObject record = new JSONObject().put("pc", pcId).put("session", sessionId).put("uuid", uuid)
                    .put("cert", ByteString.of(cert.getEncoded()).base64()).put("address", address.toString())
                    .put("legacy", legacy).put("ping", ping).put("receivedAt", receivedAt)
                    .put("installation", installation);
            if (previous != null) {
                record.put("previousUuid", previous.uuid).put("previousCert", ByteString.of(previous.serverCert.getEncoded()).base64());
            }
            PendingPairing pending = new PendingPairing(record);
            Map<Integer, JSONObject> updated = new HashMap<>(pendingByPc);
            updated.put(pcId, record);
            persist.accept(encode(byUuid, updated));
            pendingByPc = updated;
            return pending;
        } catch (JSONException | CertificateEncodingException e) {
            throw new IOException("Unable to retain FogHub pairing", e);
        }
    }

    synchronized boolean save(Computers computers, ComputerDetails previous, boolean legacy, ComputerDetails verified,
                              int pcId, int millis, long receivedAt, PendingPairing pending) {
        if (pending != null && pendingByPc.get(pcId) != pending.record) return false;
        String pin = fingerprint(verified.serverCert);
        if (pin == null || verified.uuid == null || pcId <= 0 || verified.pairState != PairState.PAIRED ||
                verified.state != ComputerDetails.State.ONLINE || !canPair(computers, previous, legacy, verified.uuid, pcId)) {
            return false;
        }
        boolean owned = true;
        if (previous != null && !owns(previous, pcId)) {
            if (previous.uuid.equals(verified.uuid)) {
                // A native row predating FogHub can be reused only with its original verified leaf.
                if (!samePairing(verified, previous)) return false;
                owned = false;
            } else {
                previous = null; // The old native PC remains the user's independent saved host.
            }
        }
        Map<String, Reading> updated = new HashMap<>(byUuid);
        updated.entrySet().removeIf(entry -> entry.getValue().pcId == pcId);
        Reading reading = byUuid.get(verified.uuid);
        if (reading == null || !reading.certPin.equals(pin) || millis >= 0) {
            reading = new Reading(pcId, pin, millis, millis >= 0 ? receivedAt : 0, owned);
            reading.matchedCert = verified.serverCert;
        }
        updated.put(verified.uuid, reading);
        Map<Integer, JSONObject> remaining = new HashMap<>(pendingByPc);
        if (pending != null) remaining.remove(pcId);
        if (!computers.replacePairedComputer(previous, verified, encode(updated, remaining))) return false;
        byUuid = updated;
        pendingByPc = remaining;
        return true;
    }

    // A manual pairing can already occupy the UUID returned by a pinned, restored server.
    // Refresh that native row in place so AppView sees it online. Keep the provider's original binding.
    synchronized boolean refreshNativeForResume(Computers computers, ComputerDetails previous,
                                                ComputerDetails verified, int pcId) {
        if (!owns(previous, pcId) || verified.uuid == null || previous.uuid.equals(verified.uuid) ||
                verified.state != ComputerDetails.State.ONLINE || verified.pairState != PairState.PAIRED ||
                !previous.serverCert.equals(verified.serverCert) || byUuid.containsKey(verified.uuid)) return false;
        ComputerDetails anchor = pairedComputer(computers, pcId);
        ComputerDetails nativePc = computers.getComputer(verified.uuid);
        if (!samePairing(anchor, previous) || !samePairing(nativePc, verified) || verified.manualAddress == null ||
                !verified.manualAddress.equals(anchor.manualAddress) || !verified.manualAddress.equals(nativePc.manualAddress)) {
            return false;
        }
        return computers.replacePairedComputer(new ComputerDetails(nativePc), verified, encode(byUuid, pendingByPc));
    }

    public synchronized void forget(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        Map<Integer, JSONObject> remaining = new HashMap<>(pendingByPc);
        boolean removed = remaining.values().removeIf(record -> uuid.equals(record.optString("uuid")) ||
                uuid.equals(record.optString("previousUuid")));
        if (!removed && !byUuid.containsKey(uuid)) return;
        Map<String, Reading> updated = new HashMap<>(byUuid);
        updated.remove(uuid);
        try {
            persist.accept(encode(updated, remaining));
        } catch (SQLiteException unavailable) {
            LimeLog.warning("Unable to persist forgotten FogHub PC binding");
        }
        byUuid = updated;
        pendingByPc = remaining;
    }

    private static String encode(Map<String, Reading> readings, Map<Integer, JSONObject> pending) {
        JSONArray all = new JSONArray();
        for (Map.Entry<String, Reading> entry : readings.entrySet()) {
            Reading r = entry.getValue();
            all.put(new JSONArray().put(entry.getKey()).put(r.pcId).put(r.certPin).put(r.millis).put(r.receivedAt).put(r.owned));
        }
        for (JSONObject record : pending.values()) all.put(record);
        return all.toString();
    }

    Reading bindingFor(ComputerDetails host) {
        Reading r = byUuid.get(host.uuid);
        return r != null && r.matches(host.serverCert) ? r : null;
    }

    public Reading forHost(ComputerDetails host) {
        if (host.state == ComputerDetails.State.ONLINE && host.pairState == PairState.NOT_PAIRED) return null;
        return bindingFor(host);
    }

    public static Reading loadedReading(ComputerDetails host) {
        FogHubSavedPcs loaded = instance;
        return loaded == null ? null : loaded.forHost(host);
    }

    private static String fingerprint(X509Certificate cert) {
        if (cert == null) return null;
        try {
            return ByteString.of(cert.getEncoded()).sha256().hex();
        } catch (CertificateEncodingException e) {
            return null;
        }
    }

    public static final class Reading {
        private final int pcId;
        private final String certPin;
        private final boolean owned;
        final int millis;
        final long receivedAt;
        private volatile X509Certificate matchedCert;

        private Reading(int pcId, String certPin, int millis, long receivedAt, boolean owned) {
            this.pcId = pcId;
            this.certPin = certPin;
            this.millis = millis;
            this.receivedAt = receivedAt;
            this.owned = owned;
        }

        private boolean matches(X509Certificate cert) {
            if (cert == null) return false;
            if (cert != matchedCert) {
                if (!certPin.equals(fingerprint(cert))) return false;
                matchedCert = cert;
            }
            return true;
        }

        public String label(Context context) {
            String value = millis < 0 ? "—" : context.getString(R.string.foghub_ping_ms, millis);
            String label = context.getString(R.string.foghub_saved_pc_ping, value);
            if (millis < 0) return label;
            int flags = DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_NUMERIC_DATE;
            String when = DateUtils.formatDateTime(context, receivedAt, flags);
            return label + "\n" + context.getString(R.string.foghub_ping_updated, when);
        }
    }
}
