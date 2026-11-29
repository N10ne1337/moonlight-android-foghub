package com.limelight.foghub;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

final class FogHubHistory {
    static final int ACTIVE = 1, CLOSED = 2, MAX_MESSAGE = 2000;
    private static final String LIST_FIELDS = "id,pc_id,pc_name,game_id,game_name,status,status_text,date_start,date_end,income_gamer,has_review";
    private static final String[] ROW_FIELDS = LIST_FIELDS.split(",");

    static final class Choices {
        final Map<Integer, String> computers = new TreeMap<>(), games = new TreeMap<>();
        private int nextPage = 1;
        private long newest = -1, total = -1;
        private boolean recheckFirst;

        boolean complete() { return nextPage == 0 && !recheckFirst; }

        void recheckOnUse() { recheckFirst = newest >= 0; }

        Map<String, String> query() {
            Map<String, String> query = new HashMap<>();
            query.put("page", String.valueOf(recheckFirst ? 1 : nextPage));
            query.put("per-page", "100");
            query.put("fields", "id,pc_id,pc_name,game_id,game_name,status");
            return query;
        }

        void visible(JSONObject page, boolean unfilteredFirst) {
            JSONArray rows = page.optJSONArray("items");
            JSONObject meta = page.optJSONObject("_meta");
            if (unfilteredFirst && meta.optInt("currentPage") == 1) {
                long first = rows.length() == 0 ? 0 : rows.optJSONObject(0).optLong("id");
                long count = meta.optLong("totalCount", -1);
                if (newest != first || (total >= 0 && count >= 0 && total != count)) {
                    computers.clear();
                    games.clear();
                    nextPage = 1;
                    total = count;
                }
                newest = first;
                if (count >= 0) total = count;
                recheckFirst = false;
                if (meta.optInt("pageCount") <= 1) nextPage = 0;
            }
            for (int i = 0; i < rows.length(); i++) remember(rows.optJSONObject(i));
        }

        void remember(JSONObject session) {
            remember(computers, session.optInt("pc_id"), FogHubDisplay.text(session, "pc_name"));
            remember(games, session.optInt("game_id"), FogHubDisplay.text(session, "game_name"));
        }

        private static void remember(Map<Integer, String> names, int id, String name) {
            String known = names.get(id);
            if (id > 0 && (known == null || known.isEmpty())) names.put(id, name);
        }

        boolean addPage(JSONObject page) {
            JSONObject meta = page.optJSONObject("_meta");
            int actual = meta.optInt("currentPage"), last = meta.optInt("pageCount");
            int requested = recheckFirst ? 1 : nextPage;
            // The server can clamp the final page if a session disappears during pagination.
            if (requested == 0 || (actual != requested && !(requested > last && actual == Math.max(1, last)))) return false;
            visible(page, actual == 1);
            // Checking an unchanged first page preserves both completed and interrupted scans.
            if (actual >= last) nextPage = 0;
            else if (actual == nextPage) nextPage++;
            return true;
        }
    }

    static final class ReviewDraft {
        final FogHubDraft<Integer> rating = new FogHubDraft<>(0);
        final FogHubDraft<String> comment = new FogHubDraft<>("");

        void refresh(JSONObject review) {
            rating.refresh(review.optInt("rating"));
            comment.refresh(review.isNull("message") ? "" : review.optString("message"));
        }

        boolean conflicted() { return rating.conflict || comment.conflict; }

        void useSavedConflicts() {
            if (rating.conflict) rating.edit(rating.saved);
            if (comment.conflict) comment.edit(comment.saved);
        }

        JSONObject body(long sessionId) { return reviewBody(sessionId, rating.value, comment.value); }
    }

    static final class Filters {
        int status, pc, game;
        String start = "", end = "";

        boolean active() {
            return status != 0 || pc != 0 || game != 0 || !start.isEmpty() || !end.isEmpty();
        }

        Map<String, String> query(int page) {
            Map<String, String> q = new HashMap<>();
            q.put("page", String.valueOf(page));
            q.put("fields", LIST_FIELDS);
            if (status != 0) q.put("status", String.valueOf(status));
            if (pc != 0) q.put("pc_id", String.valueOf(pc));
            if (game != 0) q.put("game_id", String.valueOf(game));
            if (!start.isEmpty()) q.put("date_start", start);
            if (!end.isEmpty()) q.put("date_end", end);
            return q;
        }
    }

    static boolean sameRow(JSONObject row, JSONObject session) {
        if (row == null || session == null) return false;
        for (String field : ROW_FIELDS) {
            if (!Objects.equals(row.opt(field), session.opt(field))) return false;
        }
        return true;
    }

    static boolean isSession(JSONObject session, long id, int pc) {
        return id > 0 && pc > 0 && integer(session, "id") == id && integer(session, "pc_id") == pc;
    }

    private static long integer(JSONObject object, String key) {
        Object value = object == null ? null : object.opt(key);
        return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : -1;
    }

    static Map<String, String> activePcQuery(int pcId) {
        Map<String, String> query = new HashMap<>();
        query.put("pc_id", String.valueOf(pcId));
        query.put("status", String.valueOf(ACTIVE));
        query.put("fields", "id,pc_id,status");
        query.put("per-page", "2");
        return query;
    }

    static long activeSessionForPc(JSONObject page, int pcId) throws IOException {
        JSONArray items = page == null ? null : page.optJSONArray("items");
        JSONObject meta = page == null ? null : page.optJSONObject("_meta");
        if (pcId <= 0 || items == null || meta == null || integer(meta, "currentPage") != 1) {
            throw new IOException("Invalid active session page");
        }
        int count = items.length();
        long pages = integer(meta, "pageCount");
        if (count > 1 || pages < 0 || pages > 1 || (pages == 0 && count != 0)
                || (meta.has("totalCount") && integer(meta, "totalCount") != count)) {
            throw new IOException("Incomplete or ambiguous active session page");
        }
        if (count == 0) return 0;
        JSONObject row = items.optJSONObject(0);
        long id = integer(row, "id");
        if (!isSession(row, id, pcId) || integer(row, "status") != ACTIVE) {
            throw new IOException("Unexpected active session");
        }
        return id;
    }

    static boolean isReview(JSONObject review, long id, int pc) {
        return review != null && id > 0 && pc > 0
                && (review.isNull("session_id") || review.optLong("session_id") == id)
                && (review.isNull("pc_id") || review.optInt("pc_id") == pc);
    }

    static boolean savedReview(JSONObject review, long id, int pc, int rating, String comment) {
        return isReview(review, id, pc) && review.optLong("id") > 0 && review.optInt("rating") == rating
                && comment.equals(review.isNull("message") ? "" : review.optString("message"));
    }

    static JSONObject closeBody(long sessionId) {
        if (sessionId <= 0) throw new IllegalArgumentException("Invalid session ID");
        return new JSONObject(Collections.singletonMap("id", sessionId));
    }

    static JSONObject reviewBody(long sessionId, int rating, String message) {
        if (sessionId <= 0 || rating < 1 || rating > 5
                || message.codePointCount(0, message.length()) > MAX_MESSAGE) {
            throw new IllegalArgumentException("Invalid session review");
        }
        Map<String, Object> data = new HashMap<>();
        data.put("id", sessionId);
        data.put("rating", rating);
        data.put("message", message);
        return new JSONObject(data);
    }
}
