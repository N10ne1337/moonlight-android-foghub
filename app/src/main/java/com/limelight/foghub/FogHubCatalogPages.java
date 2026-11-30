package com.limelight.foghub;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The loaded window of a catalog and its scroll anchor, including after a process restart. */
final class FogHubCatalogPages {
    private static final int MAX_LOADED_ROWS = 240;

    static final class Query {
        final FogHubApi.Endpoint endpoint;
        final Map<String, String> parameters = new HashMap<>();

        Query(FogHubApi.Endpoint endpoint, int page) {
            this.endpoint = endpoint;
            if (endpoint != FogHubApi.Endpoint.GAME_SEARCH || page > 1) {
                parameters.put("page", String.valueOf(page));
            }
        }
    }

    static Query games(String input, int mode, int page) {
        String name = input.trim();
        if (mode == 0 && !name.isEmpty()) {
            if (name.codePointCount(0, name.length()) < 3) {
                return null;
            }
            Query search = new Query(FogHubApi.Endpoint.GAME_SEARCH, page);
            search.parameters.put("q", name);
            return search;
        }
        Query query = new Query(FogHubApi.Endpoint.GAMES, page);
        query.parameters.put("fields", "id,name,url_capsule_image,url_image,tags,fh_count");
        if (mode != 0) query.parameters.put("mode", String.valueOf(mode));
        if (!name.isEmpty()) query.parameters.put("name", name);
        return query;
    }

    static Query computers(FogHubApi.Endpoint endpoint, int gameId, int region, int page) {
        Query query = new Query(endpoint, page);
        query.parameters.put("fields", "id,name,status,status_text,price,region,region_name,gpu,ping,rating_total");
        if (gameId > 0) query.parameters.put("gameId", String.valueOf(gameId));
        if (region > 0) query.parameters.put("region", String.valueOf(region));
        return query;
    }

    static int gamePcCount(JSONObject game) {
        Object value = game.opt("fh_count");
        if (!(value instanceof Integer) && !(value instanceof Long)) return -1;
        long count = ((Number) value).longValue();
        return count < 0 || count > Integer.MAX_VALUE ? -1 : (int) count;
    }

    static final class Row {
        final JSONObject data;
        final int id, page, index;

        Row(JSONObject data, int page, int index) {
            this.data = data;
            this.id = data.optInt("id");
            this.page = page;
            this.index = index;
        }
    }

    final ArrayList<Row> rows = new ArrayList<>();
    private final Set<Integer> ids = new HashSet<>();
    // Only IDs outlive the normal row window, so revisiting an evicted page can update its ranks.
    private final TreeMap<Integer, int[]> pcRanks = new TreeMap<>();
    private FogHubPcFilter.Source verification;
    private boolean pcTotalChanged;
    private int pcPageSize = 1;
    private int lastPage;
    private boolean more;
    int firstPage, total = -1;
    int anchorPage = 1, anchorRow, top;

    FogHubCatalogPages freshWindow() {
        FogHubCatalogPages fresh = new FogHubCatalogPages();
        fresh.anchorPage = anchorPage;
        fresh.anchorRow = anchorRow;
        fresh.top = top;
        return fresh;
    }

    void keepVisibleId(FogHubCatalogPages previous) {
        if (previous.rows.isEmpty()) return;
        int visible = previous.rows.get(previous.anchorIndex()).id;
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).id == visible) {
                remember(i, previous.top);
                return;
            }
        }
    }

    Row row(int id) {
        for (Row row : rows) if (row.id == id) return row;
        return null;
    }

    boolean updatePcStatus(int id, JSONObject pc) {
        Row row = row(id);
        if (row == null || pc == null || pc.optLong("id") != id || !(pc.opt("status") instanceof Number)) return false;
        try {
            row.data.put("status", pc.getInt("status"));
            row.data.put("status_text", pc.opt("status_text"));
            return true;
        } catch (JSONException invalid) {
            return false;
        }
    }

    int nextPage() {
        if (verifyingPcs()) return verification.next;
        if (firstPage == 0) return anchorPage;
        return more ? lastPage + 1 : 0;
    }

    boolean containsAll() {
        return !verifyingPcs() && firstPage == 1 && !more && (total == rows.size() || total < 0 && lastPage == 1);
    }

    boolean verifyingPcs() {
        return verification != null;
    }

    Query pcQuery(FogHubPcFilter filter, FogHubPcFilter.Regions regions, int page) {
        return verifyingPcs() ? verification.query(filter, regions) : filter.query(regions, page);
    }

    boolean addPcs(int requestedPage, JSONObject response) {
        if (verifyingPcs()) {
            if (!verification.add(response)) {
                verification = FogHubPcFilter.Source.reconcile(pcRanks.values(), total, true);
                return false;
            }
            if (verification.next == 0) {
                int anchorId = rows.isEmpty() ? 0 : rows.get(anchorIndex()).id;
                replace(verification.select(FogHubPcFilter.NONE), pcPageSize, anchorId);
                verification = null;
                pcRanks.clear();
            }
            return true;
        }
        JSONObject meta = response.optJSONObject("_meta");
        JSONArray items = response.optJSONArray("items");
        if (meta == null || items == null) return false;
        int pageCount = Math.max(1, meta.optInt("pageCount"));
        if (requestedPage > pageCount) {
            // The saved or visible window disappeared while the catalog was changing.
            rows.clear();
            ids.clear();
            pcRanks.clear();
            firstPage = 0;
            total = -1;
            pcTotalChanged = false;
            pcPageSize = 1;
            anchorPage = pageCount;
            anchorRow = top = 0;
            if (meta.optInt("currentPage") != pageCount) return true;
            requestedPage = pageCount;
        }
        if (requestedPage != meta.optInt("currentPage") || items.length() == 0 && requestedPage < pageCount) return false;
        int[] ranks = new int[items.length()];
        for (int i = 0; i < ranks.length; i++) {
            JSONObject pc = items.optJSONObject(i);
            if (pc == null || pc.optInt("id") <= 0) return false;
            ranks[i] = pc.optInt("id");
        }
        pcRanks.put(requestedPage, ranks);
        pcRanks.tailMap(pageCount, false).clear();
        pcPageSize = Math.max(pcPageSize, meta.optInt("perPage", ranks.length));
        int newTotal = meta.optInt("totalCount", total);
        pcTotalChanged |= total >= 0 && newTotal >= 0 && total != newTotal;
        add(requestedPage, response);
        total = newTotal;
        more = lastPage < pageCount;
        if (pcRanks.size() == pageCount && (requestedPage == 1 || requestedPage == pageCount || pcTotalChanged)) {
            verification = FogHubPcFilter.Source.reconcile(pcRanks.values(), newTotal, pcTotalChanged);
        }
        return true;
    }

    void add(int requestedPage, JSONObject response) {
        JSONObject meta = response.optJSONObject("_meta");
        int page = meta == null ? requestedPage : Math.max(1, meta.optInt("currentPage", requestedPage));
        JSONArray items = response.optJSONArray("items");
        boolean previous = firstPage > 0 && requestedPage < firstPage;
        ArrayList<Row> added = new ArrayList<>();
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && item.optInt("id") > 0 && ids.add(item.optInt("id"))) {
                added.add(new Row(item, page, i));
            }
        }
        if (firstPage == 0 && requestedPage > 1 && added.isEmpty()) {
            // Availability can shrink while the activity is away.
            int last = meta == null ? 1 : meta.optInt("pageCount", 1);
            anchorPage = last > 0 && last < requestedPage ? last : 1;
            anchorRow = top = 0;
            return;
        }
        if (meta != null) total = meta.optInt("totalCount", -1);
        if (previous) {
            rows.addAll(0, added);
            firstPage = Math.min(page, requestedPage);
        } else {
            rows.addAll(added);
            if (firstPage == 0) firstPage = page;
            lastPage = page;
            JSONObject pagination = response.optJSONObject("pagination");
            more = meta != null ? page < meta.optInt("pageCount")
                    : !added.isEmpty() && pagination != null && pagination.optBoolean("more");
        }
        if (rows.size() > MAX_LOADED_ROWS && firstPage < lastPage) {
            // Evict whole pages so scrolling back can fetch the exact missing page.
            if (previous) {
                lastPage = Math.max(firstPage, rows.get(MAX_LOADED_ROWS).page - 1);
                more = true;
            } else {
                firstPage = Math.min(lastPage, rows.get(rows.size() - MAX_LOADED_ROWS - 1).page + 1);
            }
            rows.removeIf(row -> {
                if (row.page >= firstPage && row.page <= lastPage) return false;
                ids.remove(row.id);
                return true;
            });
        }
    }

    void filtered(List<JSONObject> selection) {
        replace(selection, Integer.MAX_VALUE, 0);
    }

    private void replace(List<JSONObject> selection, int pageSize, int anchorId) {
        rows.clear();
        ids.clear();
        for (JSONObject pc : selection) {
            int index = rows.size();
            Row row = new Row(pc, index / pageSize + 1, index % pageSize);
            rows.add(row);
            if (row.id == anchorId) remember(index, top);
        }
        total = rows.size();
        firstPage = 1;
        lastPage = rows.isEmpty() ? 1 : rows.get(rows.size() - 1).page;
        more = false;
    }

    void remember(int position, int offset) {
        if (position >= 0 && position < rows.size()) {
            Row row = rows.get(position);
            anchorPage = row.page;
            anchorRow = row.index;
            top = offset;
        }
    }

    int anchorIndex() {
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if (row.page > anchorPage || row.page == anchorPage && row.index >= anchorRow) return i;
        }
        return Math.max(0, rows.size() - 1);
    }
}
