package com.limelight.foghub;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class FogHubFavoriteTest {
    @Test public void aRefreshKeepsTheLocalFavoriteDraftAndRecordsARealConflict() {
        FogHubDraft<String> note = new FogHubDraft<>("desk");
        note.edit("window");
        note.refresh("by the door");
        assertEquals("window", note.value);
        assertEquals("by the door", note.saved);
        assertTrue(note.conflict);
        note.refresh("by the door");
        assertTrue(note.conflict);
        note.refresh("window");
        assertFalse(note.conflict);
        note.refresh(null);
        assertNull(note.value);
    }

    @Test public void clearingTheNoteAndRemovingAFavoriteRemainDistinctDuringARefresh() {
        FogHubDraft<String> note = new FogHubDraft<>("desk");
        note.edit("");
        note.refresh(null);
        assertTrue(note.conflict);
        assertEquals("", note.value);
        assertTrue(note.conflictsWith("external note", null));
        assertFalse(note.conflictsWith(null, ""));
        assertFalse(note.conflictsWith("external note", "external note"));
    }

    @Test public void clearingANoteKeepsThePcAndRemovingItOmitsTheNote() throws Exception {
        JSONObject update = FogHubFavorite.body(81, "");
        assertEquals(81, update.getInt("id"));
        assertEquals("", update.getString("comment"));
        assertFalse(update.has("remove"));

        JSONObject remove = FogHubFavorite.body(81, null);
        assertEquals(81, remove.getInt("id"));
        assertTrue(remove.getBoolean("remove"));
        assertFalse(remove.has("comment"));
        assertThrows(IllegalArgumentException.class, () -> FogHubFavorite.body(0, "desk"));
    }

    @Test public void reconcilesAWriteWithMembershipAndTheExactNote() throws Exception {
        JSONObject info = new JSONObject().put("is_favorite", true).put("favorite_comment", JSONObject.NULL);
        assertEquals("", FogHubFavorite.note(info, "favorite_comment"));
        info.put("favorite_comment", "  Стол №2 🎮 ");
        String saved = FogHubFavorite.note(info, "favorite_comment");
        assertEquals("  Стол №2 🎮 ", FogHubFavorite.body(81, saved).getString("comment"));
        JSONObject acknowledgment = new JSONObject().put("is_favorite", true).put("comment", saved);
        assertTrue(FogHubFavorite.confirmed(acknowledgment, saved));
        acknowledgment.put("is_favorite", false);
        assertTrue(FogHubFavorite.confirmed(acknowledgment, null));
        assertFalse(FogHubFavorite.confirmed(acknowledgment, saved));
    }

    @Test public void readsAnOmittedOptionalNoteButVerifiesAnIncompleteWriteReceipt() throws Exception {
        JSONObject reply = new JSONObject().put("is_favorite", true);
        assertEquals("", FogHubFavorite.note(reply, "favorite_comment"));
        assertFalse(FogHubFavorite.confirmed(reply, ""));
        assertTrue(FogHubFavorite.confirmed(reply.put("comment", JSONObject.NULL), ""));
        assertFalse(FogHubFavorite.confirmed(reply.put("comment", "previous"), ""));
    }

    @Test public void countsCharactersWhenPastingEmojisAndReplacingASelection() throws Exception {
        String gamepads = "🎮".repeat(200);
        assertEquals(gamepads, FogHubFavorite.body(2, gamepads).getString("comment"));
        assertThrows(IllegalArgumentException.class, () -> FogHubFavorite.body(2, gamepads + "x"));
        int limit = FogHubFavorite.MAX_NOTE;
        assertNull(FogHubDisplay.limitText(limit, gamepads, 0, gamepads.length(), "", 0, 0));
        assertEquals("", FogHubDisplay.limitText(limit, "x", 0, 1, gamepads, 0, 0));
        assertEquals("🌟", FogHubDisplay.limitText(limit, "x🌟z", 1, 4, gamepads, 8, 10).toString());
    }
}
