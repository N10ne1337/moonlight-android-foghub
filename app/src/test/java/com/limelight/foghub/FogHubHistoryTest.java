package com.limelight.foghub;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.*;

public class FogHubHistoryTest {
    @Test public void filterChoicesReadUnvisitedUnfilteredPagesAndShareResultsAcrossPickers() throws Exception {
        FogHubHistory.Choices choices = new FogHubHistory.Choices();
        JSONArray visibleRows = new JSONArray(), firstHundred = new JSONArray();
        for (int id = 102; id >= 3; id--) {
            JSONObject row = new JSONObject("{pc_id:7,pc_name:'Seen',status:2,game_id:9,game_name:'Old game'}").put("id", id);
            firstHundred.put(row);
            if (visibleRows.length() < 24) visibleRows.put(row);
        }
        JSONObject visible = new JSONObject("{_meta:{currentPage:1,pageCount:5,totalCount:102}}").put("items", visibleRows);
        choices.visible(visible, true);
        assertEquals("1", choices.query().get("page"));
        assertEquals("100", choices.query().get("per-page"));
        assertFalse(choices.query().containsKey("pc_id"));
        assertFalse(choices.query().containsKey("game_id"));
        JSONObject first = new JSONObject("{_meta:{currentPage:1,pageCount:2,totalCount:102}}").put("items", firstHundred);
        assertTrue(choices.addPage(first));
        assertFalse(choices.addPage(first)); // a repeated page must not finish the scan
        assertEquals("2", choices.query().get("page"));
        choices.recheckOnUse();
        assertEquals("1", choices.query().get("page"));
        assertTrue(choices.addPage(first));
        assertEquals("2", choices.query().get("page"));
        JSONObject last = new JSONObject("{items:[{id:2,pc_id:21,pc_name:'2c2X26',game_id:9,game_name:null,status:2},"
                + "{id:1,pc_id:32,pc_name:'946bX12',game_id:8,game_name:null,status:2}],_meta:{currentPage:2,pageCount:2,totalCount:102}}");
        assertTrue(choices.addPage(last));
        assertTrue(choices.complete());
        assertEquals("2c2X26", choices.computers.get(21));
        assertEquals("946bX12", choices.computers.get(32));
        assertEquals("Old game", choices.games.get(9));
        assertEquals("", choices.games.get(8)); // use the localized ID label for a retired, unnamed game
        choices.recheckOnUse();
        assertFalse(choices.complete());
        assertTrue(choices.addPage(first));
        assertTrue(choices.complete());
        choices.visible(visible, true);
        assertTrue(choices.complete());
        visible.getJSONObject("_meta").put("totalCount", 103);
        choices.visible(visible, true);
        assertFalse(choices.complete());
    }

    @Test public void onlyACompleteUnfilteredHistoryPageCanSupplyAllChoices() throws Exception {
        FogHubHistory.Choices choices = new FogHubHistory.Choices();
        JSONObject page = new JSONObject("{items:[{id:20,pc_id:1,status:2}],_meta:{currentPage:1,pageCount:1}}");
        choices.visible(page, false);
        assertFalse(choices.complete());
        choices.visible(page, true);
        assertTrue(choices.complete());
        assertEquals("", choices.computers.get(1));
    }

    @Test public void savingOnlyStarsIncludesTheLatestExternalComment() throws Exception {
        FogHubHistory.ReviewDraft draft = new FogHubHistory.ReviewDraft();
        JSONObject server = new JSONObject("{id:41,session_id:17,pc_id:7,rating:4,message:'initial'}");
        draft.refresh(server);
        draft.rating.edit(2);
        draft.refresh(server.put("message", "edited elsewhere"));
        assertFalse(draft.conflicted());
        assertEquals(2, draft.body(17).getInt("rating"));
        assertEquals("edited elsewhere", draft.body(17).getString("message"));
        draft.comment.edit("");
        draft.refresh(server.put("message", "a newer comment"));
        assertTrue(draft.conflicted());
        assertEquals("", draft.comment.value);
        assertEquals("a newer comment", draft.comment.saved);
        draft.useSavedConflicts();
        assertFalse(draft.conflicted());
        assertEquals(2, draft.body(17).getInt("rating"));
        assertEquals("a newer comment", draft.body(17).getString("message"));
        draft.comment.edit("");
        draft.refresh(server.put("rating", 2).put("message", ""));
        assertFalse(draft.conflicted());
    }

    @Test public void allFiltersTravelWithEveryPageAndResetRemovesThem() {
        FogHubHistory.Filters f = new FogHubHistory.Filters();
        f.status = 2;
        f.pc = 77;
        f.game = 13;
        f.start = "2026-11-21";
        f.end = "2026-11-28";
        var params = f.query(3);
        assertEquals("3", params.get("page"));
        assertEquals("2", params.get("status"));
        assertEquals("77", params.get("pc_id"));
        assertEquals("13", params.get("game_id"));
        assertEquals("2026-11-21", params.get("date_start"));
        assertEquals("2026-11-28", params.get("date_end"));
        assertFalse(new FogHubHistory.Filters().query(1).containsKey("status"));
        assertFalse(new FogHubHistory.Filters().active());
    }

    @Test public void matchesTheSelectedRentalWhenTwoSessionsShareTheSamePc() throws Exception {
        JSONObject session = new JSONObject("{id:4294967301,pc_id:7,status:2}");
        assertTrue(FogHubHistory.isSession(session, 4294967301L, 7));
        assertFalse(FogHubHistory.isSession(session, 5, 7));
        assertFalse(FogHubHistory.isSession(session, 4294967301L, 32));
        assertEquals(4294967301L, FogHubHistory.closeBody(4294967301L).getLong("id"));
        assertEquals(1, FogHubHistory.closeBody(4294967301L).length());
    }

    @Test public void aSessionOnAnotherPcCannotMatchByNarrowingOrCoercingItsIds() throws Exception {
        JSONObject row = new JSONObject("{id:4294967301,pc_id:4294967303,status:1}");
        assertFalse(FogHubHistory.isSession(row, 4294967301L, 7));
        row.put("pc_id", 7).put("id", "4294967301");
        assertFalse(FogHubHistory.isSession(row, 4294967301L, 7));
    }

    @Test public void findsOnlyTheSingleActiveRentalOnTheRequestedPc() throws Exception {
        JSONObject page = new JSONObject("{items:[{id:4294967301,pc_id:7,status:1}],"
                + "_meta:{currentPage:1,pageCount:1,totalCount:1}}");
        assertEquals(4294967301L, FogHubHistory.activeSessionForPc(page, 7));
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 8));
        JSONObject row = page.getJSONArray("items").getJSONObject(0);
        row.put("status", 2);
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
        row.put("status", "1");
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
        row.put("status", 1).put("id", 0);
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
        row.put("id", 8);
        page.getJSONArray("items").put(new JSONObject(row.toString()).put("id", 9));
        page.getJSONObject("_meta").put("totalCount", 2);
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
    }

    @Test public void acceptsBothEmptyPageCountsAndRejectsPartialOrMalformedResults() throws Exception {
        JSONObject page = new JSONObject("{items:[],_meta:{currentPage:1,pageCount:0,totalCount:0}}");
        assertEquals(0, FogHubHistory.activeSessionForPc(page, 7));
        JSONObject meta = page.getJSONObject("_meta");
        meta.put("pageCount", 1).remove("totalCount");
        assertEquals(0, FogHubHistory.activeSessionForPc(page, 7));
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 0));
        meta.put("currentPage", 2);
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
        meta.put("currentPage", 1).put("pageCount", 2);
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
        meta.put("pageCount", 1).put("totalCount", 1);
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
        meta.put("totalCount", "0");
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
        page.put("items", new JSONArray().put(JSONObject.NULL));
        meta.put("totalCount", 1);
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
        page.remove("items");
        assertThrows(IOException.class, () -> FogHubHistory.activeSessionForPc(page, 7));
    }

    @Test public void changedStatusCostOrReviewInvalidateAHistoryPage() throws Exception {
        JSONObject row = new JSONObject("{id:17,pc_id:7,status:1,income_gamer:null,has_review:false}");
        assertTrue(FogHubHistory.sameRow(row, new JSONObject(row.toString()).put("duration", 42)));
        assertFalse(FogHubHistory.sameRow(row, new JSONObject(row.toString()).put("status", 2)));
        assertFalse(FogHubHistory.sameRow(row, new JSONObject(row.toString()).put("income_gamer", 0)));
        assertFalse(FogHubHistory.sameRow(row, new JSONObject(row.toString()).put("has_review", true)));
    }

    @Test public void matchingDraftDefaultsDoNotProveAnInterruptedWriteSucceeded() throws Exception {
        JSONObject blank = new JSONObject("{id:null,session_id:null,pc_id:7,rating:5,message:null}");
        assertTrue(FogHubHistory.isReview(blank, 17, 7));
        assertFalse(FogHubHistory.savedReview(blank, 17, 7, 5, ""));
        JSONObject saved = new JSONObject("{id:41,session_id:17,pc_id:7,rating:4,message:'Good'}");
        assertTrue(FogHubHistory.savedReview(saved, 17, 7, 4, "Good"));
        assertFalse(FogHubHistory.savedReview(saved, 18, 7, 4, "Good"));
        assertFalse(FogHubHistory.savedReview(saved, 17, 8, 4, "Good"));
        assertFalse(FogHubHistory.savedReview(saved, 17, 7, 4, "Other"));
        assertFalse(FogHubHistory.savedReview(saved, 17, 7, 5, "Good"));
    }

    @Test public void clearsPreviousCommentAndCountsUnicodeCharactersWithoutSplittingThem() throws Exception {
        JSONObject body = FogHubHistory.reviewBody(64, 1, "");
        assertEquals(64, body.getInt("id"));
        assertEquals("", body.getString("message"));
        assertEquals(1, body.getInt("rating"));
        String unicode = "🎮".repeat(2000);
        assertEquals(unicode, FogHubHistory.reviewBody(2, 5, unicode).getString("message"));
        assertThrows(IllegalArgumentException.class, () -> FogHubHistory.reviewBody(2, 5, unicode + "x"));
        assertThrows(IllegalArgumentException.class, () -> FogHubHistory.reviewBody(2, 6, ""));
        assertThrows(IllegalArgumentException.class, () -> FogHubHistory.reviewBody(2, 0, ""));
        assertThrows(IllegalArgumentException.class, () -> FogHubHistory.closeBody(0));
    }
}
