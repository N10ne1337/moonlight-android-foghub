package com.limelight.foghub;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteException;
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
    private static volatile FogHubSavedPcs instance;
    private volatile Map<String, Reading> byUuid = new HashMap<>();
    private Map<Integer, JSONObject> pendingByPc = new HashMap<>();
    private final Consumer<String> persist;

    public static synchronized FogHubSavedPcs get(Context context) {
        if (instance == null) {
            Context app = context.getApplicationContext();
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app);
            String legacy = prefs.getString(PREF, null);
            try {
                instance = new FogHubSavedPcs(ComputerDatabaseManager.loadFogHubBindings(app, legacy),
                        value -> ComputerDatabaseManager.storeFogHubBindings(app, value));
                if (legacy != null) prefs.edit().remove(PREF).apply();
            } catch (SQLiteException unavailable) {
                LimeLog.warning("Unable to load FogHub PC bindings");
                // Allow the normal PC list to open. The next lookup retries the authoritative store.
                return new FogHubSavedPcs(null, null);
            }
        }
        return instance;
    }

    FogHubSavedPcs(String saved, Consumer<String> persist) {
        this.persist = persist;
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

        private static ComputerDetails identity(String uuid, String encoded) throws CertificateException, IOException {
            ComputerDetails identity = new ComputerDetails();
            identity.uuid = FogHubConnection.hostId(uuid);
            ByteString bytes = ByteString.decodeBase64(encoded);
            if (bytes == null) throw new IOException("Invalid pending certificate");
            identity.serverCert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(bytes.toByteArray()));
            return identity;
        }
    }

    synchronized PendingPairing pendingPairing(int pcId, long sessionId) throws IOException {
        JSONObject record = pendingByPc.get(pcId);
        return record != null && record.optLong("session") == sessionId ? new PendingPairing(record) : null;
    }

    synchronized PendingPairing rememberPairing(Computers computers, ComputerDetails previous, boolean legacy,
            String uuid, X509Certificate cert, ComputerDetails.AddressTuple address, int pcId, long sessionId,
            int ping, long receivedAt) throws IOException {
        if (sessionId <= 0 || !canPair(computers, previous, legacy, uuid, pcId)) throw new FogHubConnection.BindingConflict();
        try {
            JSONObject record = new JSONObject().put("pc", pcId).put("session", sessionId).put("uuid", uuid)
                    .put("cert", ByteString.of(cert.getEncoded()).base64()).put("address", address.toString())
                    .put("legacy", legacy).put("ping", ping).put("receivedAt", receivedAt);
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

    public Reading forHost(ComputerDetails host) {
        Reading r = byUuid.get(host.uuid);
        if (r == null || !r.matches(host.serverCert) ||
                (host.state == ComputerDetails.State.ONLINE && host.pairState == PairState.NOT_PAIRED)) return null;
        return r;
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
