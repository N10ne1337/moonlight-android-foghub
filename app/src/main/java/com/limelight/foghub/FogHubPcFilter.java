package com.limelight.foghub;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

final class FogHubPcFilter {
    enum Order { FOGHUB, PING, PRICE, RATING }

    static final FogHubPcFilter NONE = new FogHubPcFilter(0, -1, -1, -1, Order.FOGHUB);
    final int region, maxPing;
    final long maxPrice;
    final double minRating;
    final Order order;

    FogHubPcFilter(int region, int maxPing, long maxPrice, double minRating, Order order) {
        this.region = region;
        this.maxPing = maxPing;
        this.maxPrice = maxPrice;
        this.minRating = minRating;
        this.order = order;
    }

    boolean active() {
        return region != 0 || needsAll();
    }

    boolean needsAll() {
        return maxPing >= 0 || maxPrice >= 0 || minRating >= 0 || order != Order.FOGHUB;
    }

    FogHubCatalogPages.Query query(Regions regions, int page) {
        FogHubCatalogPages.Query query = FogHubCatalogPages.computers(regions.endpoint, regions.gameId, region, page);
        if (needsAll()) query.parameters.put("per-page", "100");
        if (order != Order.FOGHUB) query.parameters.put("sort", "id");
        return query;
    }

    static long price(JSONObject pc) {
        Object price = pc.opt("price");
        return price instanceof Integer || price instanceof Long ? Math.max(-1, ((Number) price).longValue()) : -1;
    }

    private boolean accepts(JSONObject pc) {
        if (region != 0 && region != pc.optInt("region")) return false;
        if (maxPrice >= 0) {
            long price = price(pc);
            if (price < 0 || price > maxPrice) return false;
        }
        if (maxPing >= 0) {
            int ping = FogHubDisplay.pingMillis(pc);
            if (ping < 0 || ping > maxPing) return false;
        }
        return minRating < 0 || FogHubDisplay.ratingValue(pc, "rating_total") >= minRating;
    }

    private int compare(JSONObject a, JSONObject b) {
        int comparison;
        if (order == Order.RATING) {
            double left = FogHubDisplay.ratingValue(a, "rating_total"), right = FogHubDisplay.ratingValue(b, "rating_total");
            comparison = Double.compare(Double.isNaN(right) ? -1 : right, Double.isNaN(left) ? -1 : left);
        } else {
            long left = order == Order.PRICE ? price(a) : FogHubDisplay.pingMillis(a);
            long right = order == Order.PRICE ? price(b) : FogHubDisplay.pingMillis(b);
            comparison = left < 0 || right < 0 ? Boolean.compare(left < 0, right < 0) : Long.compare(left, right);
        }
        return comparison != 0 ? comparison : Integer.compare(a.optInt("id"), b.optInt("id"));
    }

    /** One complete PC selection in server order, shared between changes to local filters. */
    static final class Source {
        private final LinkedHashMap<Integer, JSONObject> pcs = new LinkedHashMap<>();
        final boolean providerOrder;
        private HashSet<Integer> confirmed;
        private boolean duplicates;
        private int previousPageCount, previousTotal = -1;
        int next = 1;

        Source(boolean providerOrder) {
            this.providerOrder = providerOrder;
        }

        boolean verifying() {
            return confirmed != null;
        }

        FogHubCatalogPages.Query query(FogHubPcFilter filter, Regions regions) {
            FogHubCatalogPages.Query query = filter.query(regions, next);
            query.parameters.put("per-page", "100");
            if (!providerOrder || verifying()) query.parameters.put("sort", "id");
            else query.parameters.remove("sort");
            return query;
        }

        static Source reconcile(Iterable<int[]> pages, int total, boolean changed) {
            Source source = new Source(true);
            int observed = 0;
            for (int[] page : pages) {
                for (int id : page) {
                    source.pcs.put(id, null);
                    observed++;
                }
            }
            if (!changed && source.pcs.size() == (total >= 0 ? total : observed)) return null;
            source.confirmed = new HashSet<>();
            return source;
        }

        boolean add(JSONObject response) {
            JSONObject meta = response.optJSONObject("_meta");
            JSONArray items = response.optJSONArray("items");
            if (next == 0 || meta == null || meta.optInt("currentPage") != next || items == null) return false;
            int pageCount = meta.optInt("pageCount");
            int total = meta.optInt("totalCount", next == 1 ? -1 : previousTotal);
            boolean stable = !providerOrder || verifying();
            if (stable && next > 1 && (pageCount != previousPageCount || previousTotal >= 0 && total != previousTotal)) {
                return false;
            }
            previousPageCount = pageCount;
            previousTotal = total;
            for (int i = 0; i < items.length(); i++) {
                JSONObject pc = items.optJSONObject(i);
                if (pc == null) continue;
                int id = pc.optInt("id");
                JSONObject old = pcs.put(id, pc);
                if (confirmed != null) duplicates |= !confirmed.add(id);
                else duplicates |= old != null;
            }
            if (stable && duplicates) return false;
            if (next < pageCount) {
                if (items.length() == 0) return false;
                next++;
                return true;
            }
            int unique = confirmed == null ? pcs.size() : confirmed.size();
            if (total >= 0 ? unique != total : duplicates) {
                if (!providerOrder || confirmed != null) return false;
                // FogHub's default order can move tied PCs between pages. Keep observed ranks,
                // then reconcile the membership against the same selection in stable ID order.
                confirmed = new HashSet<>();
                duplicates = false;
                next = 1;
                return true;
            }
            if (confirmed != null) pcs.keySet().retainAll(confirmed);
            confirmed = null;
            next = 0;
            return true;
        }

        static Source from(FogHubCatalogPages pages) {
            Source source = new Source(true);
            for (FogHubCatalogPages.Row row : pages.rows) source.pcs.put(row.id, row.data);
            source.next = 0;
            return source;
        }

        List<JSONObject> select(FogHubPcFilter filter) {
            if (next != 0) throw new IllegalStateException("Incomplete PC list");
            List<JSONObject> result = new ArrayList<>();
            for (JSONObject pc : pcs.values()) {
                if (filter.accepts(pc)) result.add(pc);
            }
            if (filter.order != Order.FOGHUB) result.sort(filter::compare);
            return result;
        }
    }

    /** The unfiltered region choices for one PC collection and optional game. */
    static final class Regions {
        private static final long MAX_AGE_MS = 60_000;
        final FogHubApi.Endpoint endpoint;
        final int gameId;
        private final LinkedHashMap<Integer, String> labels = new LinkedHashMap<>();
        private LinkedHashSet<Integer> available;
        private Source scan;
        private long updatedAt;

        Regions(FogHubApi.Endpoint endpoint, int gameId) {
            this.endpoint = endpoint;
            this.gameId = gameId;
        }

        void onPcPage(FogHubPcFilter filter, FogHubCatalogPages rows, Source source, long now) {
            if (filter.region != 0) return;
            // Only a newly received unfiltered collection can replace an expired directory.
            invalidate();
            if (source != null && source.next == 0) finish(source);
            else if (!filter.needsAll() && rows.containsAll()) finish(Source.from(rows));
            updatedAt = now;
        }

        FogHubCatalogPages.Query query(long now) {
            if (now - updatedAt >= MAX_AGE_MS) invalidate();
            if (available != null) return null;
            if (scan == null) {
                scan = new Source(false);
                updatedAt = now;
            }
            FogHubCatalogPages.Query query = FogHubCatalogPages.computers(endpoint, gameId, 0, scan.next);
            query.parameters.put("fields", "id,region,region_name");
            query.parameters.put("per-page", "100");
            query.parameters.put("sort", "id");
            return query;
        }

        boolean add(JSONObject response, long now) {
            JSONObject meta = response.optJSONObject("_meta");
            if (scan == null || meta == null) return false;
            if (scan.next > Math.max(1, meta.optInt("pageCount"))) {
                scan = null;
                return false;
            }
            if (meta.optInt("currentPage") != scan.next) return false;
            if (!scan.add(response)) {
                // The population changed between stable-ID pages. Retry from a fresh first page.
                scan = null;
                return false;
            }
            if (scan.next == 0) finish(scan);
            updatedAt = now;
            return true;
        }

        private void invalidate() {
            available = null;
            scan = null;
        }

        private void finish(Source source) {
            available = new LinkedHashSet<>();
            for (JSONObject pc : source.pcs.values()) {
                int region = pc.optInt("region");
                if (region <= 0) continue;
                available.add(region);
                rememberLabel(region, FogHubDisplay.text(pc, "region_name"));
            }
            scan = null;
        }

        void rememberLabel(int region, String name) {
            if (region > 0 && name != null && !name.isEmpty()) labels.put(region, name);
        }

        String label(int region) {
            return labels.get(region);
        }

        ArrayList<Integer> ids(int selected) {
            ArrayList<Integer> result = new ArrayList<>(available);
            result.add(0, 0);
            if (selected > 0 && !available.contains(selected)) result.add(selected);
            return result;
        }
    }
}
