package com.limelight.foghub;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class FogHubPcFilterTest {
    private JSONObject json(String input) throws Exception {
        return new JSONObject(input);
    }

    @Test public void gameCountOnlyUsesAnExplicitNonnegativeFogHubCount() throws Exception {
        assertEquals(123, FogHubCatalogPages.gamePcCount(json("{fh_count:123,pc_count:349}")));
        assertEquals(0, FogHubCatalogPages.gamePcCount(json("{fh_count:0}")));
        assertEquals(-1, FogHubCatalogPages.gamePcCount(json("{pc_count:349}")));
        for (String value : new String[]{"null", "-1", "2.7", "'9'", "false"}) {
            assertEquals(-1, FogHubCatalogPages.gamePcCount(json("{fh_count:" + value + "}")));
        }
        assertTrue(FogHubCatalogPages.games("", 0, 1).parameters.get("fields").contains("fh_count"));
    }

    @Test public void globalFiltersKeepGameAndRegionAndRequestOnlyListColumns() {
        FogHubPcFilter filter = new FogHubPcFilter(77, 30, 8000, 4.5, FogHubPcFilter.Order.PRICE);
        FogHubCatalogPages.Query query = filter.query(new FogHubPcFilter.Regions(FogHubApi.Endpoint.PCS, 95), 2);
        assertEquals("77", query.parameters.get("region"));
        assertEquals("95", query.parameters.get("gameId"));
        assertEquals("2", query.parameters.get("page"));
        assertEquals("100", query.parameters.get("per-page"));
        assertTrue(query.parameters.get("fields").contains("ping,rating_total"));
        assertFalse(query.parameters.containsKey("expand"));
        assertEquals("id", query.parameters.get("sort"));
        for (FogHubPcFilter.Order order : FogHubPcFilter.Order.values()) {
            FogHubPcFilter sortOnly = new FogHubPcFilter(0, -1, -1, -1, order);
            FogHubCatalogPages.Query direct = sortOnly.query(new FogHubPcFilter.Regions(FogHubApi.Endpoint.PCS, 0), 1);
            boolean global = order != FogHubPcFilter.Order.FOGHUB;
            assertEquals(global, sortOnly.needsAll());
            assertEquals(global, direct.parameters.containsKey("per-page"));
            assertEquals(global ? "id" : null, direct.parameters.get("sort"));
            assertFalse(direct.parameters.containsKey("gameId"));
        }
    }

    @Test public void filteringFavoritePagesKeepsTheGameAndRegionAndCountsMatchingPcs() throws Exception {
        FogHubPcFilter.Regions favorites = new FogHubPcFilter.Regions(FogHubApi.Endpoint.FAVORITE_PCS, 95);
        FogHubPcFilter filter = new FogHubPcFilter(77, 30, 8000, 4.5, FogHubPcFilter.Order.PRICE);
        FogHubPcFilter.Source source = new FogHubPcFilter.Source(false);
        FogHubCatalogPages.Query first = filter.query(favorites, 1);
        assertEquals(FogHubApi.Endpoint.FAVORITE_PCS, first.endpoint);
        assertEquals("95", first.parameters.get("gameId"));
        assertEquals("77", first.parameters.get("region"));
        assertEquals("1", first.parameters.get("page"));
        assertEquals("id", first.parameters.get("sort"));
        assertTrue(source.add(json("{items:[{id:2,region:77,price:5000,ping:15,rating_total:5},"
                + "{id:3,region:77,price:4000,ping:50,rating_total:5}],"
                + "_meta:{currentPage:1,pageCount:2,totalCount:3}}")));
        FogHubCatalogPages.Query next = filter.query(favorites, source.next);
        assertEquals(FogHubApi.Endpoint.FAVORITE_PCS, next.endpoint);
        assertEquals("2", next.parameters.get("page"));
        assertEquals("95", next.parameters.get("gameId"));
        assertEquals("77", next.parameters.get("region"));
        assertTrue(source.add(json("{items:[{id:5,region:77,price:2500,ping:20,rating_total:4.5}],"
                + "_meta:{currentPage:2,pageCount:2,totalCount:3}}")));
        FogHubCatalogPages pages = new FogHubCatalogPages();
        pages.filtered(source.select(filter));
        assertEquals(2, pages.total);
        assertEquals(5, pages.rows.get(0).id);
        assertEquals(2, pages.rows.get(1).id);
    }

    @Test public void favoriteRegionChoicesUseEveryFavoritePageInStableIdOrder() throws Exception {
        FogHubPcFilter.Regions favorites = new FogHubPcFilter.Regions(FogHubApi.Endpoint.FAVORITE_PCS, 317);
        FogHubCatalogPages.Query first = favorites.query(1000);
        assertEquals(FogHubApi.Endpoint.FAVORITE_PCS, first.endpoint);
        assertEquals(Map.of("gameId", "317", "page", "1", "per-page", "100", "sort", "id",
                "fields", "id,region,region_name"), first.parameters);
        assertTrue(favorites.add(json("{items:[{id:1,region:77,region_name:'Moscow'}],"
                + "_meta:{currentPage:1,pageCount:2,totalCount:2}}"), 1000));
        FogHubCatalogPages.Query second = favorites.query(1100);
        assertEquals(FogHubApi.Endpoint.FAVORITE_PCS, second.endpoint);
        assertEquals("2", second.parameters.get("page"));
        assertEquals("317", second.parameters.get("gameId"));
        assertTrue(favorites.add(json("{items:[{id:5,region:2,region_name:'Ufa'}],"
                + "_meta:{currentPage:2,pageCount:2,totalCount:2}}"), 1100));
        assertNull(favorites.query(1100));
        assertEquals(List.of(0, 77, 2), favorites.ids(0));
    }

    @Test public void incompleteAndRepeatedPagesNeverProduceAMisleadingGlobalCount() throws Exception {
        FogHubPcFilter.Source source = new FogHubPcFilter.Source(true);
        assertTrue(source.add(json("{items:[{id:5,price:1001},{id:3,price:1000}],_meta:{currentPage:1,pageCount:2}}")));
        assertEquals(2, source.next);
        assertFalse(source.add(json("{items:[],_meta:{currentPage:1,pageCount:2}}")));
        assertEquals(2, source.next);
        assertTrue(source.add(json("{items:[{id:3,price:1000},{id:7,price:999},{id:4,price:null}],_meta:{currentPage:2,pageCount:2,totalCount:4}}")));
        assertEquals(0, source.next);
        FogHubPcFilter cheap = new FogHubPcFilter(0, -1, -1, -1, FogHubPcFilter.Order.PRICE);
        assertEquals(List.of(7,3,5,4), ids(source.select(cheap)));
        assertEquals(List.of(7,3), ids(source.select(new FogHubPcFilter(0, -1,1000, -1, FogHubPcFilter.Order.PRICE))));
    }

    @Test public void thresholdsApplyToTheSamePcAndKeepZeroDistinctFromUnknown() throws Exception {
        FogHubPcFilter.Source s = new FogHubPcFilter.Source(true);
        s.add(json("{items:[{id:6,ping:0,price:8000,rating_total:4.5},{id:4,ping:30,price:8000,rating_total:4.5},"
                + "{id:1,ping:null,price:100,rating_total:5},{id:3,ping:10,price:9000,rating_total:5},"
                + "{id:9,ping:0,price:7000,rating_total:4.4},{id:2,ping:31,price:500,rating_total:4.6},"
                + "{id:5,ping:0,price:0,rating_total:null}],_meta:{currentPage:1,pageCount:1}}"));
        assertEquals(List.of(4,6), ids(s.select(new FogHubPcFilter(0,30,8000,4.5,FogHubPcFilter.Order.RATING))));
        assertEquals(List.of(5), ids(s.select(new FogHubPcFilter(0,0,0,-1,FogHubPcFilter.Order.FOGHUB))));
        assertEquals(List.of(1,3,2,4,6,9,5), ids(s.select(new FogHubPcFilter(0,-1,-1,-1,FogHubPcFilter.Order.RATING))));
        assertEquals(List.of(5,6,9,3,4,2,1), ids(s.select(new FogHubPcFilter(0,-1,-1,-1,FogHubPcFilter.Order.PING))));
    }

    @Test public void wrongRegionCannotAppearEvenIfServerReturnsIt() throws Exception {
        FogHubPcFilter.Source source = new FogHubPcFilter.Source(true);
        source.add(json("{items:[{id:1,region:77,ping:10},{id:2,region:42,ping:0}],_meta:{currentPage:1,pageCount:1}}"));
        assertEquals(List.of(1), ids(source.select(new FogHubPcFilter(77,30,-1,-1,FogHubPcFilter.Order.FOGHUB))));
    }

    @Test public void regionChoicesWaitForTheLastPageAndKeepTheSelectedLabel() throws Exception {
        FogHubPcFilter.Regions regions = new FogHubPcFilter.Regions(FogHubApi.Endpoint.PCS, 95);
        regions.rememberLabel(42, "Saved region");
        assertEquals(FogHubApi.Endpoint.PCS, regions.query(1000).endpoint);
        assertEquals(Map.of("gameId", "95", "page", "1", "per-page", "100", "sort", "id",
                "fields", "id,region,region_name"), regions.query(1000).parameters);
        assertTrue(regions.add(json("{items:[{id:1,region:77,region_name:'Moscow'},{id:2,region:0}],"
                + "_meta:{currentPage:1,pageCount:2,totalCount:4}}"), 1000));
        assertEquals("2", regions.query(1000).parameters.get("page"));
        assertFalse(regions.add(json("{items:[],_meta:{currentPage:1,pageCount:2}}"), 1000));
        assertEquals("2", regions.query(1000).parameters.get("page"));
        assertTrue(regions.add(json("{items:[{id:3,region:77,region_name:null},{id:4,region:2,region_name:'Ufa'}],"
                + "_meta:{currentPage:2,pageCount:2,totalCount:4}}"), 1000));
        assertNull(regions.query(1000));
        assertEquals(List.of(0, 77, 2), regions.ids(0));
        assertEquals(List.of(0, 77, 2, 42), regions.ids(42));
        assertEquals("Moscow", regions.label(77));
        assertEquals("Saved region", regions.label(42));
    }

    @Test public void shrinkingRegionPaginationRetriesFromAPageThatStillExists() throws Exception {
        FogHubPcFilter.Regions regions = new FogHubPcFilter.Regions(FogHubApi.Endpoint.PCS, 0);
        regions.query(1000);
        assertTrue(regions.add(json("{items:[{id:4,region:16}],_meta:{currentPage:1,pageCount:2,totalCount:2}}"), 1000));
        JSONObject replacement = json("{items:[{id:8,region:77}],_meta:{currentPage:1,pageCount:1,totalCount:1}}");
        assertFalse(regions.add(replacement, 1000));
        assertEquals("1", regions.query(1000).parameters.get("page"));
        assertTrue(regions.add(replacement, 1000));
        assertEquals(List.of(0, 77), regions.ids(0));
    }

    @Test public void laterUnfilteredPaginationReplacesTheRegionsForTheSameGame() throws Exception {
        FogHubPcFilter.Regions regions = new FogHubPcFilter.Regions(FogHubApi.Endpoint.PCS, 317);
        FogHubCatalogPages first = new FogHubCatalogPages();
        first.add(1, json("{items:[{id:1,region:16}],_meta:{currentPage:1,pageCount:1,totalCount:1}}"));
        regions.onPcPage(FogHubPcFilter.NONE, first, null, 1000);
        assertNull(regions.query(1000));

        FogHubCatalogPages newer = new FogHubCatalogPages();
        newer.add(1, json("{items:[{id:2,region:77}],_meta:{currentPage:1,pageCount:2,totalCount:2}}"));
        regions.onPcPage(FogHubPcFilter.NONE, newer, null, 1000);
        assertNotNull(regions.query(1000));
        newer.add(2, json("{items:[{id:3,region:2}],_meta:{currentPage:2,pageCount:2,totalCount:2}}"));
        regions.onPcPage(FogHubPcFilter.NONE, newer, null, 1000);
        assertNull(regions.query(1000));
        assertEquals(List.of(0, 77, 2), regions.ids(0));
    }

    @Test public void reopeningAnOldRegionListRefreshesMembershipAndDropsAnExpiredPartialPass() throws Exception {
        FogHubPcFilter.Regions regions = new FogHubPcFilter.Regions(FogHubApi.Endpoint.PCS, 317);
        FogHubCatalogPages rows = new FogHubCatalogPages();
        rows.add(1, json("{items:[{id:1,region:16,region_name:'Kazan'}],"
                + "_meta:{currentPage:1,pageCount:1,totalCount:1}}"));
        regions.onPcPage(FogHubPcFilter.NONE, rows, null, 1_000);
        assertNull(regions.query(1_500));
        assertEquals("1", regions.query(61_000).parameters.get("page"));
        assertTrue(regions.add(json("{items:[{id:11,region:2}],_meta:{currentPage:1,pageCount:2,totalCount:2}}"), 61_100));
        assertEquals("2", regions.query(61_200).parameters.get("page"));
        assertEquals("1", regions.query(121_100).parameters.get("page"));
        assertTrue(regions.add(json("{items:[{id:22,region:77}],_meta:{currentPage:1,pageCount:1,totalCount:1}}"), 121_200));
        assertEquals(List.of(0, 77), regions.ids(0));
        assertEquals("Kazan", regions.label(16));
    }

    @Test public void onlyCompleteUnfilteredPcRowsCanSupplyTheRegions() throws Exception {
        FogHubPcFilter.Regions regions = new FogHubPcFilter.Regions(FogHubApi.Endpoint.PCS, 0);
        assertFalse(regions.query(1000).parameters.containsKey("gameId"));
        FogHubCatalogPages rows = new FogHubCatalogPages();
        rows.add(1, json("{items:[{id:1,region:16}],_meta:{currentPage:1,pageCount:2,totalCount:2}}"));
        regions.onPcPage(FogHubPcFilter.NONE, rows, null, 1000);
        assertNotNull(regions.query(1000));
        rows.add(2, json("{items:[{id:2,region:77}],_meta:{currentPage:2,pageCount:2,totalCount:2}}"));
        regions.onPcPage(new FogHubPcFilter(16, -1, -1, -1, FogHubPcFilter.Order.FOGHUB), rows, null, 1000);
        assertNotNull(regions.query(1000));
        regions.onPcPage(FogHubPcFilter.NONE, rows, null, 1000);
        assertNull(regions.query(1000));
        assertEquals(List.of(0, 16, 77), regions.ids(0));
    }

    @Test public void localThresholdsStillOfferEveryRegionFromTheirUnfilteredSource() throws Exception {
        FogHubPcFilter.Regions regions = new FogHubPcFilter.Regions(FogHubApi.Endpoint.PCS, 301);
        FogHubPcFilter filter = new FogHubPcFilter(0, 20, -1, -1, FogHubPcFilter.Order.PING);
        FogHubPcFilter.Source source = new FogHubPcFilter.Source(false);
        source.add(json("{items:[{id:1,region:16,ping:100},{id:2,region:77,ping:5}],"
                + "_meta:{currentPage:1,pageCount:1,totalCount:2}}"));
        FogHubCatalogPages rows = new FogHubCatalogPages();
        rows.filtered(source.select(filter));
        regions.onPcPage(filter, rows, null, 1000);
        assertNotNull(regions.query(1000));
        regions.onPcPage(new FogHubPcFilter(77, 20, -1, -1, FogHubPcFilter.Order.PING), rows, source, 1000);
        assertNotNull(regions.query(1000));
        regions.onPcPage(filter, rows, source, 1000);
        assertNull(regions.query(1000));
        assertEquals(List.of(0, 16, 77), regions.ids(0));
    }

    @Test public void unstableProviderPagesFillMissingPcsInOneStablePaginatedPass() throws Exception {
        FogHubPcFilter.Source s = new FogHubPcFilter.Source(true);
        assertTrue(s.add(json("{items:[{id:3},{id:1}],_meta:{totalCount:3,currentPage:1,pageCount:2}}")));
        assertTrue(s.add(json("{items:[{id:1}],_meta:{totalCount:3,currentPage:2,pageCount:2}}")));
        assertTrue(s.verifying());
        assertEquals(1, s.next);
        assertTrue(s.add(json("{items:[{id:1},{id:2}],_meta:{totalCount:3,currentPage:1,pageCount:2}}")));
        assertTrue(s.add(json("{items:[{id:3}],_meta:{totalCount:3,currentPage:2,pageCount:2}}")));
        assertEquals(0, s.next);
        assertEquals(List.of(3,1,2), ids(s.select(FogHubPcFilter.NONE)));
    }

    @Test public void failureToReconcileAChangingPoolNeverShowsAPartialCount() throws Exception {
        FogHubPcFilter.Source s = new FogHubPcFilter.Source(false);
        assertFalse(s.add(json("{items:[{id:3}],_meta:{totalCount:2,currentPage:1,pageCount:1}}")));
        assertNotEquals(0, s.next);
    }

    @Test public void aRepeatedPageInStableIdOrderStopsBeforeFetchingAnotherPage() throws Exception {
        FogHubPcFilter.Source s = new FogHubPcFilter.Source(false);
        assertTrue(s.add(json("{items:[{id:1}],_meta:{totalCount:3,currentPage:1,pageCount:3}}")));
        assertFalse(s.add(json("{items:[{id:1}],_meta:{totalCount:3,currentPage:2,pageCount:3}}")));
        assertEquals(2, s.next);
    }

    private static List<Integer> ids(List<JSONObject> result) {
        return result.stream().map(pc -> pc.optInt("id")).collect(Collectors.toList());
    }
}
