package com.limelight.foghub;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.*;

public class FogHubCatalogPagesTest {
    @Test public void refreshWindowKeepsTheVisiblePcAndOffsetWhenTheProviderChangesOrder() throws Exception {
        FogHubCatalogPages old = new FogHubCatalogPages();
        old.addPcs(1, new JSONObject("{items:[{id:3},{id:5}],_meta:{currentPage:1,pageCount:1,totalCount:2}}"));
        old.remember(1, -17);
        FogHubCatalogPages updated = old.freshWindow();
        assertEquals(2, old.rows.size());
        assertEquals(0, updated.rows.size());
        updated.addPcs(1, new JSONObject("{items:[{id:5},{id:3}],_meta:{currentPage:1,pageCount:1,totalCount:2}}"));
        updated.keepVisibleId(old);
        assertEquals(5, updated.rows.get(updated.anchorIndex()).id);
        assertEquals(-17, updated.top);
    }

    @Test public void targetedStatusTouchesOnlyTheRequestedPcAndKeepsTheSelectionCount() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        pages.addPcs(1, new JSONObject("{items:[{id:3,status:1},{id:5,name:'Five',status:1,status_text:'free'}],"
                + "_meta:{currentPage:1,pageCount:12,totalCount:23}}"));
        assertFalse(pages.updatePcStatus(5, new JSONObject("{id:3,status:5}")));
        assertFalse(pages.updatePcStatus(5, new JSONObject("{id:5}")));
        assertTrue(pages.updatePcStatus(5, new JSONObject("{id:5,status:5,status_text:'rented'}")));
        assertEquals(1, pages.rows.get(0).data.getInt("status"));
        assertEquals("rented", pages.rows.get(1).data.getString("status_text"));
        assertEquals("Five", pages.rows.get(1).data.getString("name"));
        assertEquals(23, pages.total);
        assertEquals(2, pages.nextPage());
    }

    @Test
    public void shortSearchWaitsUnlessTheCatalogHasAGenreFilter() {
        assertNull(FogHubCatalogPages.games(" аб ", 0, 1));
        assertNull(FogHubCatalogPages.games("🎮а", 0, 1));
        FogHubCatalogPages.Query browse = FogHubCatalogPages.games("", 0, 1);
        assertEquals(FogHubApi.Endpoint.GAMES, browse.endpoint);
        assertEquals("1", browse.parameters.get("page"));
        assertFalse(browse.parameters.containsKey("name"));

        FogHubCatalogPages.Query suggestions = FogHubCatalogPages.games("  кибер ", 0, 2);
        assertEquals(FogHubApi.Endpoint.GAME_SEARCH, suggestions.endpoint);
        assertEquals(Map.of("q", "кибер", "page", "2"), suggestions.parameters);

        for (String name : new String[]{"ки", "кибер"}) {
            FogHubCatalogPages.Query rpg = FogHubCatalogPages.games(name, 4, 1);
            assertEquals(FogHubApi.Endpoint.GAMES, rpg.endpoint);
            assertEquals("4", rpg.parameters.get("mode"));
            assertEquals(name, rpg.parameters.get("name"));
            assertFalse(rpg.parameters.containsKey("q"));
        }
    }

    @Test
    public void computerQueriesRetainTheSelectedGameAndRegionAcrossPages() {
        FogHubCatalogPages.Query filtered = FogHubCatalogPages.computers(FogHubApi.Endpoint.PCS, 317, 77, 3);
        assertEquals(FogHubApi.Endpoint.PCS, filtered.endpoint);
        assertEquals("317", filtered.parameters.get("gameId"));
        assertEquals("77", filtered.parameters.get("region"));
        assertEquals("3", filtered.parameters.get("page"));
        FogHubCatalogPages.Query direct = FogHubCatalogPages.computers(FogHubApi.Endpoint.PCS, 0, 0, 1);
        assertFalse(direct.parameters.containsKey("gameId"));
        assertFalse(direct.parameters.containsKey("region"));
    }

    @Test
    public void ordinaryPcPagesRecoverTheMissingPcAndKeepTheObservedFogHubOrder() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        FogHubPcFilter.Regions favorites = new FogHubPcFilter.Regions(FogHubApi.Endpoint.FAVORITE_PCS, 317);
        FogHubPcFilter filter = new FogHubPcFilter(77, -1, -1, -1, FogHubPcFilter.Order.FOGHUB);
        assertFalse(pages.pcQuery(filter, favorites, 1).parameters.containsKey("sort"));
        assertFalse(pages.pcQuery(filter, favorites, 1).parameters.containsKey("per-page"));
        assertTrue(pages.addPcs(1, new JSONObject("{items:[{id:3},{id:1}],_meta:{currentPage:1,pageCount:2,totalCount:3}}")));
        assertEquals(2, pages.nextPage());
        assertFalse(pages.verifyingPcs());
        assertTrue(pages.addPcs(2, new JSONObject("{items:[{id:1}],_meta:{currentPage:2,pageCount:2,totalCount:3}}")));
        assertEquals("Missing PC must remain reachable", 1, pages.nextPage());
        FogHubCatalogPages.Query check = pages.pcQuery(filter, favorites, pages.nextPage());
        assertEquals(FogHubApi.Endpoint.FAVORITE_PCS, check.endpoint);
        assertEquals("77", check.parameters.get("region"));
        assertEquals("317", check.parameters.get("gameId"));
        assertEquals("id", check.parameters.get("sort"));
        assertEquals("100", check.parameters.get("per-page"));
        assertTrue(pages.addPcs(1, new JSONObject("{items:[{id:1},{id:2}],_meta:{currentPage:1,pageCount:2,totalCount:3}}")));
        assertTrue(pages.addPcs(2, new JSONObject("{items:[{id:3}],_meta:{currentPage:2,pageCount:2,totalCount:3}}")));
        assertTrue(pages.containsAll());
        assertEquals(0, pages.nextPage());
        assertEquals(3, pages.rows.get(0).id);
        assertEquals(1, pages.rows.get(1).id);
        assertEquals(2, pages.rows.get(2).id);
    }

    @Test
    public void restoringAtTheEndWaitsForEarlierPagesAndKeepsTheVisiblePcThroughRepair() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        pages.anchorPage = 2;
        pages.anchorRow = 1;
        assertTrue(pages.addPcs(2, new JSONObject("{items:[{id:9},{id:7}],_meta:{currentPage:2,pageCount:2,totalCount:4}}")));
        assertFalse(pages.verifyingPcs());
        assertEquals(0, pages.nextPage());
        pages.remember(pages.anchorIndex(), -9);
        assertTrue(pages.addPcs(1, new JSONObject("{items:[{id:5},{id:9}],_meta:{currentPage:1,pageCount:2,totalCount:4}}")));
        assertTrue(pages.verifyingPcs());
        assertTrue(pages.addPcs(1, new JSONObject("{items:[{id:3},{id:5},{id:7},{id:9}],"
                + "_meta:{currentPage:1,pageCount:1,totalCount:4}}")));
        assertEquals(7, pages.rows.get(pages.anchorIndex()).id);
        assertEquals(2, pages.anchorPage);
        assertEquals(-9, pages.top);
        assertEquals(3, pages.rows.get(3).id);
    }

    @Test
    public void shrinkingPastTheLoadedWindowReturnsToAnExistingProviderPage() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        pages.anchorPage = 4;
        assertTrue(pages.addPcs(4, new JSONObject("{items:[{id:9}],_meta:{currentPage:4,pageCount:5,totalCount:10}}")));
        assertTrue(pages.addPcs(5, new JSONObject("{items:[],_meta:{currentPage:5,pageCount:2,totalCount:3}}")));
        assertFalse(pages.verifyingPcs());
        assertEquals(2, pages.nextPage());
        assertTrue(pages.addPcs(2, new JSONObject("{items:[{id:3}],_meta:{currentPage:2,pageCount:2,totalCount:3}}")));
        assertEquals(3, pages.rows.get(pages.anchorIndex()).id);
        assertEquals(2, pages.firstPage);
        assertEquals(0, pages.nextPage());

        FogHubCatalogPages clamped = new FogHubCatalogPages();
        clamped.anchorPage = 5;
        assertTrue(clamped.addPcs(5, new JSONObject("{items:[{id:3}],_meta:{currentPage:2,pageCount:2,totalCount:3}}")));
        assertEquals(2, clamped.firstPage);
        assertEquals(2, clamped.anchorPage);
        assertEquals(0, clamped.nextPage());
    }

    @Test
    public void changingPopulationDuringVerificationAllowsAFreshRetryAndRemovesStalePcs() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        assertTrue(pages.addPcs(1, new JSONObject("{items:[{id:9},{id:6}],_meta:{currentPage:1,pageCount:2,totalCount:4}}")));
        assertTrue(pages.addPcs(2, new JSONObject("{items:[{id:2}],_meta:{currentPage:2,pageCount:2,totalCount:3}}")));
        assertTrue(pages.verifyingPcs());
        assertTrue(pages.addPcs(1, new JSONObject("{items:[{id:2},{id:6}],_meta:{currentPage:1,pageCount:2,totalCount:3}}")));
        assertFalse(pages.addPcs(2, new JSONObject("{items:[{id:9}],_meta:{currentPage:2,pageCount:3,totalCount:4}}")));
        assertEquals(1, pages.nextPage());
        assertFalse(pages.containsAll());
        assertTrue(pages.addPcs(1, new JSONObject("{items:[{id:2},{id:7},{id:9}],_meta:{currentPage:1,pageCount:1,totalCount:3}}")));
        assertTrue(pages.containsAll());
        assertEquals(9, pages.rows.get(0).id);
        assertEquals(2, pages.rows.get(1).id);
        assertEquals(7, pages.rows.get(2).id);
    }

    @Test
    public void missingFinalTotalDoesNotHideAShortProviderOrVerificationPass() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        JSONObject first = new JSONObject("{items:[{id:2}],_meta:{currentPage:1,pageCount:2,totalCount:3}}");
        JSONObject last = new JSONObject("{items:[{id:3}],_meta:{currentPage:2,pageCount:2}}");
        assertTrue(pages.addPcs(1, first));
        assertTrue(pages.addPcs(2, last));
        assertTrue(pages.verifyingPcs());
        assertTrue(pages.addPcs(1, first));
        assertFalse(pages.addPcs(2, last));
        assertFalse(pages.containsAll());
        assertEquals(1, pages.nextPage());
    }

    @Test
    public void overlapWithAnEvictedPcStillRecoversTheMissingIdAtTheEnd() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        for (int page = 1; page <= 40; page++) {
            JSONObject response = computerPage(page);
            if (page == 40) response.getJSONArray("items").getJSONObject(23).put("id", 1);
            assertTrue(pages.addPcs(page, response));
            assertTrue(pages.rows.size() <= 240);
            assertEquals(page == 40, pages.verifyingPcs());
        }
        for (int page = 1; page <= 10; page++) {
            JSONArray pcs = new JSONArray();
            for (int id = (page - 1) * 100 + 1; id <= Math.min(page * 100, 960); id++) {
                pcs.put(new JSONObject().put("id", id));
            }
            assertTrue(pages.addPcs(page, new JSONObject().put("items", pcs).put("_meta",
                    new JSONObject().put("currentPage", page).put("pageCount", 10).put("totalCount", 960))));
        }
        assertEquals(960, pages.total);
        assertEquals(960, pages.rows.get(959).id);
        assertEquals(0, pages.nextPage());
    }

    @Test
    public void restoredPageKeepsItsAnchorAsEarlierPagesArrive() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        pages.anchorPage = 2;
        pages.anchorRow = 1;
        assertEquals(2, pages.nextPage());
        pages.add(2, new JSONObject("{items:[{id:3,name:'Twin'},{id:4,name:'Twin'}],"
                + "_meta:{currentPage:2,pageCount:3,totalCount:6}}"));
        assertEquals(4, pages.rows.get(pages.anchorIndex()).id);
        assertEquals(3, pages.nextPage());
        assertEquals(6, pages.total);

        pages.remember(pages.anchorIndex(), -13);
        pages.add(1, new JSONObject("{items:[{id:1},{id:3}],_meta:{currentPage:1,pageCount:3,totalCount:6}}"));
        assertEquals(3, pages.rows.size());
        assertEquals(4, pages.rows.get(pages.anchorIndex()).id);
        assertEquals(-13, pages.top);
        pages.add(3, new JSONObject("{items:[{id:5}],_meta:{currentPage:3,pageCount:3,totalCount:6}}"));
        assertEquals(0, pages.nextPage());
    }

    @Test
    public void searchUsesItsOwnPaginationAndStopsOnRepeatedItems() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        JSONObject response = new JSONObject("{items:[{id:70},{id:420}],pagination:{more:true}}");
        pages.add(1, response);
        assertEquals(2, pages.nextPage());
        pages.add(2, response);
        assertEquals(0, pages.nextPage());
        assertEquals(2, pages.rows.size());
    }

    @Test
    public void restoringBeyondTheCurrentCatalogReturnsToAnAvailablePage() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        pages.anchorPage = 6;
        pages.anchorRow = 9;
        pages.top = -15;
        pages.add(6, new JSONObject("{items:[],_meta:{currentPage:6,pageCount:2,totalCount:28}}"));
        assertEquals(2, pages.nextPage());
        assertEquals(0, pages.anchorRow);
        assertEquals(0, pages.top);
        pages.add(2, new JSONObject("{items:[{id:44}],_meta:{currentPage:2,pageCount:2,totalCount:28}}"));
        assertEquals(44, pages.rows.get(pages.anchorIndex()).id);
    }

    @Test
    public void longBrowsingSessionsCanReloadOlderPagesAndReturnToTheirAnchor() throws Exception {
        FogHubCatalogPages pages = new FogHubCatalogPages();
        for (int i = 1; i <= 40; i++) pages.add(i, computerPage(i));
        assertTrue(pages.firstPage > 1);
        assertTrue(pages.rows.size() < 40 * 24);
        assertEquals(0, pages.nextPage());

        pages.remember(0, -5);
        int selected = pages.rows.get(0).id;
        pages.add(pages.firstPage - 1, computerPage(pages.firstPage - 1));
        assertEquals(selected, pages.rows.get(pages.anchorIndex()).id);
        assertEquals(-5, pages.top);
        assertEquals(40, pages.nextPage());

        while (pages.firstPage > 1) pages.add(pages.firstPage - 1, computerPage(pages.firstPage - 1));
        assertEquals(1, pages.rows.get(0).id);
        assertTrue(pages.rows.size() < 40 * 24);
    }

    private JSONObject computerPage(int page) throws Exception {
        JSONArray pcs = new JSONArray();
        for (int i = 1; i <= 24; i++) pcs.put(new JSONObject().put("id", (page - 1) * 24 + i));
        return new JSONObject().put("items", pcs).put("_meta",
                new JSONObject().put("currentPage", page).put("pageCount", 40).put("totalCount", 960));
    }
}
