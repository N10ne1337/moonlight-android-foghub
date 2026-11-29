package com.limelight.foghub;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.Okio;

import static com.limelight.foghub.FogHubApi.Endpoint.*;
import static org.junit.Assert.*;

public class FogHubApiTest {
    private static final String NOTIFICATION_FLAGS = "{\"notify_favorite_pc\":true,\"notify_favorite_game\":false,"
            + "\"notify_save\":true,\"notify_cloud_save\":false,\"notify_session\":false,\"notify_pc_offline\":true}";
    private static final String QUOTE = "{\"result\":\"success\",\"pc\":{\"id\":123},\"game_id\":20,"
            + "\"resume\":false,\"requires_pin\":true,\"price\":4500,\"balance\":50000,\"bonus_minutes\":0,"
            + "\"allow_insecure\":false,\"insecure\":false,\"use_bonus\":false,\"url_moonlight\":\"example.org:47989\"}";
    private static final String PLAYED = "{\"result\":\"success\",\"pc\":{\"id\":123},\"with_resume\":false,"
            + "\"message\":\"OK\",\"session\":{\"id\":1000,\"pc_id\":123,\"game_id\":null,\"date_end\":null}}";

    private final FogHubApi api = FogHubApi.get();

    @Test public void favoritePcSelectionAlwaysUsesTheSignedInPlayersList() {
        Map<String, String> filter = Map.of("gameId", "4", "region", "2", "page", "3", "mode", "0");
        Request request = api.call(FAVORITE_PCS, "player", null, filter).request();
        assertEquals("/gamer/pc", request.url().encodedPath());
        assertEquals("4", request.url().queryParameter("mode"));
        assertEquals(1, request.url().queryParameterValues("mode").size());
        assertEquals("4", request.url().queryParameter("gameId"));
        assertEquals("2", request.url().queryParameter("region"));
        assertEquals("3", request.url().queryParameter("page"));
        assertEquals("Bearer player", request.header("Authorization"));
        assertThrows(IllegalArgumentException.class, () -> api.call(FAVORITE_PCS, null, null, filter));
        assertNull(api.call(PCS, null, null).request().url().queryParameter("mode"));
    }

    @Test public void favoriteStatusComesFromThePersonalFlagAndNotesMayBeNull() throws Exception {
        assertRequest(PC_FAVORITE_INFO, "GET", "pc/view", "account");
        assertRequest(SET_PC_FAVORITE, "POST", "pc/favorite", "account");
        JSONObject reply = new JSONObject().put("result", "success")
                .put("pc", new JSONObject().put("id", 93).put("favorite_count", 12));
        assertThrows(FogHubApi.ApiException.class, () -> parse(PC_FAVORITE_INFO, 200, reply.toString()));
        reply.put("is_favorite", false).put("favorite_comment", JSONObject.NULL);
        assertFalse(parse(PC_FAVORITE_INFO, 200, reply.toString()).getBoolean("is_favorite"));
        reply.put("is_favorite", true).put("comment", "Хороший пинг");
        assertEquals("Хороший пинг", parse(SET_PC_FAVORITE, 200, reply.toString()).getString("comment"));
        reply.put("is_favorite", "false");
        assertThrows(FogHubApi.ApiException.class, () -> parse(SET_PC_FAVORITE, 200, reply.toString()));
        assertPostSentOnce(SET_PC_FAVORITE, "account", new JSONObject().put("id", 93).put("remove", true));
    }

    @Test
    public void sessionHistoryReviewAndClosingStayOnAuthenticatedRoutes() throws Exception {
        assertRequest(SESSIONS, "GET", "session", "account");
        assertRequest(SESSION, "GET", "session/view", "account");
        assertRequest(SESSION_REVIEW, "GET", "session/review", "account");
        assertRequest(SAVE_SESSION_REVIEW, "POST", "session/review", "account");
        assertRequest(CLOSE_SESSION, "POST", "session/close", "account");
        JSONObject body = new JSONObject().put("id", 1000);
        assertPostSentOnce(CLOSE_SESSION, "account", body);
        assertPostSentOnce(SAVE_SESSION_REVIEW, "account", body.put("rating", 4));
    }

    @Test
    public void historyRequiresIdentifiableSessionsAndAcceptsMissingFinalCosts() throws Exception {
        JSONObject session = new JSONObject().put("id", 3500000000L).put("pc_id", 17).put("status", 1)
                .put("income_gamer", JSONObject.NULL);
        JSONObject envelope = new JSONObject().put("result", "success").put("session", session);
        assertEquals(3500000000L, parse(SESSION, 200, envelope.toString()).getJSONObject("session").getLong("id"));
        JSONObject page = new JSONObject().put("items", new JSONArray().put(session))
                .put("_meta", new JSONObject().put("currentPage", 1).put("pageCount", 1));
        parse(SESSIONS, 200, page.toString());
        for (String key : new String[]{"id", "pc_id", "status"}) {
            session.put(key, JSONObject.NULL);
            assertThrows(key, FogHubApi.ApiException.class, () -> parse(SESSION, 200, envelope.toString()));
            assertThrows(key, FogHubApi.ApiException.class, () -> parse(SESSIONS, 200, page.toString()));
            session.put(key, 1);
        }
        session.put("status", 2);
        parse(CLOSE_SESSION, 200, envelope.toString());
    }

    @Test
    public void newReviewsMayBeEmptyAndSavedReviewsNeedAnActualRating() throws Exception {
        JSONObject review = new JSONObject().put("session_id", 823).put("rating", JSONObject.NULL);
        JSONObject envelope = new JSONObject().put("result", "success").put("review", review);
        parse(SESSION_REVIEW, 200, envelope.toString());
        assertThrows(FogHubApi.ApiException.class, () -> parse(SAVE_SESSION_REVIEW, 200, envelope.toString()));
        review.put("rating", 5).put("message", JSONObject.NULL);
        parse(SAVE_SESSION_REVIEW, 200, envelope.toString());
        review.put("pc_id", "17");
        assertThrows(FogHubApi.ApiException.class, () -> parse(SESSION_REVIEW, 200, envelope.toString()));
        FogHubApi.ApiException error = assertThrows(FogHubApi.ApiException.class, () -> parse(SAVE_SESSION_REVIEW, 422,
                "[{\"field\":\"rating\",\"message\":\"Invalid rating\"},{\"field\":\"message\",\"message\":\"Too long\"}]"));
        assertEquals("Too long", error.fieldError("message"));
        assertNull(error.fieldError("login"));
    }

    @Test
    public void quoteUsesOnlyTheChosenGamesLauncherAndKeepsUnknownMetricsDistinctFromZero() throws Exception {
        JSONObject game = new JSONObject().put("game_id", 7).put("launcher_type", " Steam ");
        assertEquals("Steam", FogHubDisplay.launcher(game, 7));
        assertEquals("", FogHubDisplay.launcher(game, 0));
        assertEquals("", FogHubDisplay.launcher(game, 8));
        JSONObject pc = new JSONObject().put("ping", JSONObject.NULL).put("rating_total", 0);
        assertEquals(-1, FogHubDisplay.pingMillis(pc));
        assertEquals(0d, FogHubDisplay.ratingValue(pc, "rating_total"), 0);
        pc.put("ping", 0).put("rating_total", JSONObject.NULL);
        assertEquals(0, FogHubDisplay.pingMillis(pc));
        assertTrue(Double.isNaN(FogHubDisplay.ratingValue(pc, "rating_total")));
        pc.put("ping", -2).put("rating_total", "bad");
        assertEquals(-1, FogHubDisplay.pingMillis(pc));
        assertTrue(Double.isNaN(FogHubDisplay.ratingValue(pc, "rating_total")));
    }

    @Test
    public void requestsUseDocumentedRoutesAndIsolateBearerCredentials() {
        assertRequest(LOGIN, "POST", "user/login", null);
        assertRequest(LOGIN_2FA, "POST", "user/login-2fa", null);
        assertRequest(REGISTER, "POST", "user/register", null);
        assertRequest(RESTORE, "POST", "user/restore", null);
        assertRequest(CHANGE_PASSWORD, "POST", "user/change-password", null);
        assertRequest(ME, "GET", "user/me", "account-one");
        assertRequest(UPDATE, "PATCH", "user/update", "account-one");
        assertRequest(NOTIFICATIONS, "GET", "user/notifications", "account-two");
        assertRequest(UPDATE_NOTIFICATIONS, "PATCH", "user/notifications", "account-two");
        assertRequest(LOGIN, "POST", "user/login", null);
    }

    @Test
    public void publicCatalogRequestsAndRentalRequestsKeepSeparateCredentials() {
        assertRequest(GAMES, "GET", "game", null);
        assertRequest(GAME_SEARCH, "GET", "game/search", null);
        assertRequest(GAME, "GET", "game/view", null);
        assertRequest(PCS, "GET", "pc", null);
        assertRequest(PLAY_INFO, "GET", "pc/play", "account");
        assertRequest(PLAY, "POST", "pc/play", "account");
        assertRequest(PLAY_SUCCESS, "GET", "pc/play-success", "account");
    }

    @Test
    public void searchAndFilterValuesCannotChangeRequestOriginPathOrOtherParameters() {
        String term = "Игра + #1 &page=999?/%";
        Map<String, String> query = Map.of("q", term, "page", "2");
        HttpUrl url = api.call(GAME_SEARCH, null, null, query).request().url();
        assertEquals("https", url.scheme());
        assertEquals("foghub.ru", url.host());
        assertEquals("/gamer/game/search", url.encodedPath());
        assertEquals(2, url.querySize());
        assertEquals(term, url.queryParameter("q"));
        assertEquals("2", url.queryParameter("page"));
        assertNull(url.fragment());
    }

    private void assertRequest(FogHubApi.Endpoint endpoint, String method, String path, String bearer) {
        JSONObject body = "GET".equals(method) ? null : new JSONObject();
        Request request = api.call(endpoint, bearer, body).request();
        assertEquals("https://foghub.ru/gamer/" + path, request.url().toString());
        assertEquals(method, request.method());
        assertEquals("application/json", request.header("Accept"));
        if (bearer == null) {
            assertNull(request.header("Authorization"));
            assertThrows(IllegalArgumentException.class, () -> api.call(endpoint, "unrelated-token", body));
        } else {
            assertEquals("Bearer " + bearer, request.header("Authorization"));
            assertThrows(IllegalArgumentException.class, () -> api.call(endpoint, null, body));
        }
        if (body == null) {
            assertNull(request.body());
        } else {
            assertEquals("application", request.body().contentType().type());
            assertEquals("json", request.body().contentType().subtype());
        }
    }

    @Test
    public void rejectsInvalidBearerAndUnexpectedBodiesBeforeSending() {
        assertThrows(IllegalArgumentException.class, () -> api.call(ME, " \t", null));
        assertThrows(IllegalArgumentException.class, () -> api.call(ME, "bad\nvalue", null));
        assertThrows(IllegalArgumentException.class, () -> api.call(ME, "token", new JSONObject()));
        assertThrows(IllegalArgumentException.class, () -> api.call(CHANGE_PASSWORD, null, null));
    }

    @Test
    public void patchPreservesExplicitNullFalseAndUtf8InSnapshotOfChangedFields() throws Exception {
        JSONObject changes = new JSONObject()
                .put("password", "пароль-тест")
                .put("region", JSONObject.NULL)
                .put("resume", false);
        Request request = api.call(UPDATE, "account", changes).request();
        changes.put("interval", 12);
        Buffer buffer = new Buffer();
        request.body().writeTo(buffer);
        JSONObject sent = new JSONObject(buffer.readUtf8());
        assertEquals(3, sent.length());
        assertEquals("пароль-тест", sent.getString("password"));
        assertSame(JSONObject.NULL, sent.get("region"));
        assertEquals(Boolean.FALSE, sent.get("resume"));
    }

    private Request request(FogHubApi.Endpoint endpoint) {
        switch (endpoint) {
            case GAMES:
            case GAME_SEARCH:
            case GAME:
            case PCS:
                return api.call(endpoint, null, null).request();
            case ME:
            case NOTIFICATIONS:
            case FAVORITE_PCS:
            case PC_FAVORITE_INFO:
            case PLAY_INFO:
            case PLAY_SUCCESS:
            case SESSIONS:
            case SESSION:
            case SESSION_REVIEW:
                return api.call(endpoint, "account", null).request();
            case UPDATE:
            case UPDATE_NOTIFICATIONS:
            case SET_PC_FAVORITE:
            case PLAY:
            case SAVE_SESSION_REVIEW:
            case CLOSE_SESSION:
                return api.call(endpoint, "account", new JSONObject()).request();
            default:
                return api.call(endpoint, null, new JSONObject()).request();
        }
    }

    private JSONObject parse(FogHubApi.Endpoint endpoint, int status, String body) throws IOException {
        AtomicBoolean closed = new AtomicBoolean();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ByteArrayInputStream input = new ByteArrayInputStream(bytes) {
            @Override public void close() {
                closed.set(true);
            }
        };
        try {
            return FogHubApi.parse(response(endpoint, status, input, bytes.length));
        } finally {
            assertTrue("Response body must close on success and error", closed.get());
        }
    }

    private Response response(FogHubApi.Endpoint endpoint, int status, InputStream input, int length) {
        return new Response.Builder()
                .request(request(endpoint))
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("")
                .body(ResponseBody.create(Okio.buffer(Okio.source(input)), MediaType.get("application/json"), length))
                .build();
    }

    @Test
    public void parsesCatalogPagesAndSearchResultsWithoutAnAccountResultField() throws Exception {
        String rows = "\"items\":[{\"id\":460,\"name\":\"Counter-Strike 2\"}]";
        String meta = "\"_meta\":{\"currentPage\":2,\"pageCount\":5,\"totalCount\":100,\"perPage\":20}";
        for (FogHubApi.Endpoint endpoint : new FogHubApi.Endpoint[]{GAMES, PCS, FAVORITE_PCS}) {
            assertEquals(460, parse(endpoint, 200, "{" + rows + "," + meta + "}")
                    .getJSONArray("items").getJSONObject(0).getInt("id"));
            JSONObject empty = parse(endpoint, 200, "{\"items\":[],\"_meta\":{\"currentPage\":1,\"pageCount\":0}}");
            assertEquals(0, empty.getJSONArray("items").length());
        }
        assertTrue(parse(GAME_SEARCH, 200, "{" + rows + ",\"pagination\":{\"more\":true}}")
                .getJSONObject("pagination").getBoolean("more"));
        assertEquals(0, parse(GAME_SEARCH, 200, "{\"items\":[],\"pagination\":{\"more\":false}}")
                .getJSONArray("items").length());
    }

    @Test
    public void catalogRejectsUnusableRowsPaginationAndExplicitErrors() throws Exception {
        String page = "{\"items\":[],\"_meta\":{\"currentPage\":1,\"pageCount\":2}}";
        String search = "{\"items\":[],\"pagination\":{\"more\":false}}";
        for (FogHubApi.Endpoint endpoint : new FogHubApi.Endpoint[]{GAMES, PCS, FAVORITE_PCS, GAME_SEARCH}) {
            String fixture = endpoint == GAME_SEARCH ? search : page;
            for (Object row : new Object[]{JSONObject.NULL, new JSONObject(), new JSONObject().put("id", 0),
                    new JSONObject().put("id", 2.5), new JSONObject().put("id", "7"),
                    new JSONObject().put("id", 2147483648L)}) {
                String invalid = new JSONObject(fixture).put("items", new JSONArray().put(row)).toString();
                assertThrows(FogHubApi.ApiException.class, () -> parse(endpoint, 200, invalid));
            }
            String error = new JSONObject(fixture).put("result", "error").toString();
            assertThrows(FogHubApi.ApiException.class, () -> parse(endpoint, 200, error));
        }
        assertThrows(FogHubApi.ApiException.class, () -> parse(GAMES, 200,
                "{\"items\":[],\"_meta\":{\"currentPage\":1,\"pageCount\":null}}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(GAME_SEARCH, 200,
                "{\"items\":[],\"pagination\":{\"more\":\"false\"}}"));
    }

    @Test
    public void gameCardAcceptsNullableMetadataAndRequiresANumericId() throws Exception {
        JSONObject game = parse(GAME, 200, "{\"result\":\"success\",\"game\":{\"id\":460,\"description\":null}}");
        assertTrue(game.getJSONObject("game").isNull("description"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(GAME, 200, "{\"game\":{\"id\":460}}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(GAME, 200, "{\"result\":\"success\",\"game\":{\"id\":null}}"));
    }

    @Test
    public void playInfoAcceptsServerGameIdWithNoGameCardAndOptionalPreferences() throws Exception {
        JSONObject quote = new JSONObject(QUOTE);
        quote.remove("allow_insecure");
        quote.remove("insecure");
        quote.remove("use_bonus");
        assertEquals(20, parse(PLAY_INFO, 200, quote.toString()).getInt("game_id"));
        quote.put("game", new JSONObject().put("game_id", 20).put("name", JSONObject.NULL));
        assertEquals(4500, parse(PLAY_INFO, 200, quote.toString()).getLong("price"));
    }

    @Test
    public void checkingAnActiveRentalRejectsAnExplicitlyClosedSession() throws Exception {
        JSONObject reply = new JSONObject(PLAYED);
        JSONObject rental = reply.getJSONObject("session");
        rental.put("status", FogHubHistory.ACTIVE);
        parse(PLAY_SUCCESS, 200, reply.toString());
        rental.put("status", FogHubHistory.CLOSED);
        assertThrows(FogHubApi.ApiException.class, () -> parse(PLAY_SUCCESS, 200, reply.toString()));
    }

    @Test
    public void playInfoWithoutAPinRequiresResume() throws Exception {
        JSONObject quote = new JSONObject(QUOTE).put("requires_pin", false);
        assertThrows(FogHubApi.ApiException.class, () -> parse(PLAY_INFO, 200, quote.toString()));
        quote.put("resume", true);
        assertTrue(parse(PLAY_INFO, 200, quote.toString()).getBoolean("resume"));
    }

    @Test
    public void invalidIdsQuoteAmountsOrOptionsCannotAuthorizeAStart() throws Exception {
        for (String key : new String[]{"pc", "game_id", "resume", "requires_pin", "price", "balance",
                "bonus_minutes", "use_bonus", "insecure", "allow_insecure", "url_moonlight"}) {
            String invalid = new JSONObject(QUOTE).put(key, JSONObject.NULL).toString();
            assertThrows(key, FogHubApi.ApiException.class, () -> parse(PLAY_INFO, 200, invalid));
        }
        assertThrows(FogHubApi.ApiException.class, () -> parse(PLAY_INFO, 200, QUOTE.replace("4500", "-1")));
        assertThrows(FogHubApi.ApiException.class, () -> parse(PLAY_INFO, 200, QUOTE.replace("4500", "\"4500\"")));
        assertThrows(FogHubApi.ApiException.class, () -> parse(PLAY_INFO, 200, QUOTE.replace("\"id\":123", "\"id\":0")));
        assertThrows(FogHubApi.ApiException.class, () -> parse(PLAY_INFO, 200, QUOTE.replace("example.org:47989", " ")));
    }

    @Test
    public void startAndSessionLookupRequireMatchingPcAndSessionIdsAndAllowNullableGameId() throws Exception {
        for (FogHubApi.Endpoint endpoint : new FogHubApi.Endpoint[]{PLAY, PLAY_SUCCESS}) {
            assertEquals(1000, parse(endpoint, 200, PLAYED).getJSONObject("session").getInt("id"));
            assertEquals(460, parse(endpoint, 200, PLAYED.replace("\"game_id\":null", "\"game_id\":460"))
                    .getJSONObject("session").getInt("game_id"));
            for (String invalid : new String[]{PLAYED.replace("\"pc_id\":123", "\"pc_id\":124"),
                    PLAYED.replace("\"id\":1000", "\"id\":0"), PLAYED.replace("\"game_id\":null", "\"game_id\":\"20\""),
                    PLAYED.replace("\"id\":123", "\"id\":null"), PLAYED.replace("\"with_resume\":false", "\"with_resume\":0")}) {
                assertThrows(FogHubApi.ApiException.class, () -> parse(endpoint, 200, invalid));
            }
        }
    }

    @Test
    public void returnsDocumentedSuccessAndTwoFactorBodies() throws Exception {
        String auth = "{\"result\":\"success\",\"token\":\"account\",\"token_type\":\"Bearer\",\"user\":{\"login\":\"player\"}}";
        for (FogHubApi.Endpoint endpoint : new FogHubApi.Endpoint[]{LOGIN, LOGIN_2FA}) {
            assertEquals("account", parse(endpoint, 200, auth).getString("token"));
        }
        assertTrue(parse(REGISTER, 201, new JSONObject(auth).put("registered", true).toString()).getBoolean("registered"));
        String challenge = "{\"result\":\"2fa_required\",\"requires_2fa\":true,\"two_factor_token\":\"temporary\",\"expires_in\":300}";
        assertEquals("temporary", parse(LOGIN, 200, challenge).getString("two_factor_token"));
        assertEquals("player", parse(ME, 200, "{\"result\":\"success\",\"user\":{\"login\":\"player\"}}")
                .getJSONObject("user").getString("login"));
        assertEquals("OK", parse(RESTORE, 200, "{\"result\":\"success\",\"message\":\"OK\"}").getString("message"));
    }

    @Test
    public void notificationEndpointsAcceptCompleteBooleanFlagsWithExtraFields() throws Exception {
        JSONObject flags = new JSONObject(NOTIFICATION_FLAGS).put("future_setting", "daily");
        for (FogHubApi.Endpoint endpoint : new FogHubApi.Endpoint[]{NOTIFICATIONS, UPDATE_NOTIFICATIONS}) {
            JSONObject settings = parse(endpoint, 200, notificationResponse(flags)).getJSONObject("notifications");
            assertEquals(Boolean.TRUE, settings.get("notify_favorite_pc"));
            assertEquals(Boolean.FALSE, settings.get("notify_session"));
            assertEquals("daily", settings.getString("future_setting"));
        }
    }

    @Test
    public void notificationEndpointsRejectEmptyAndIncompleteFlags() throws Exception {
        assertInvalidNotificationResponse(new JSONObject());
        Iterator<?> keys = new JSONObject(NOTIFICATION_FLAGS).keys();
        while (keys.hasNext()) {
            JSONObject incomplete = new JSONObject(NOTIFICATION_FLAGS);
            incomplete.remove((String) keys.next());
            assertInvalidNotificationResponse(incomplete);
        }
    }

    @Test
    public void notificationEndpointsRejectNonBooleanFlags() throws Exception {
        for (Object value : new Object[]{"false", 0, JSONObject.NULL}) {
            assertInvalidNotificationResponse(new JSONObject(NOTIFICATION_FLAGS).put("notify_session", value));
        }
    }

    private void assertInvalidNotificationResponse(JSONObject flags) throws Exception {
        String body = notificationResponse(flags);
        for (FogHubApi.Endpoint endpoint : new FogHubApi.Endpoint[]{NOTIFICATIONS, UPDATE_NOTIFICATIONS}) {
            FogHubApi.ApiException error = assertThrows(endpoint + " accepted " + flags, FogHubApi.ApiException.class,
                    () -> parse(endpoint, 200, body));
            assertEquals(200, error.status);
        }
    }

    private String notificationResponse(JSONObject flags) throws Exception {
        return new JSONObject().put("result", "success").put("notifications", flags).toString();
    }

    @Test
    public void malformedSuccessCannotAuthorizeOrOverwriteAnAccount() {
        assertThrows(FogHubApi.ApiException.class, () -> parse(LOGIN, 200, "{\"result\":\"success\",\"user\":{}}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(LOGIN_2FA, 200, "{\"result\":\"success\",\"token\":null,\"user\":{}}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(LOGIN, 200, "{\"result\":\"2fa_required\"}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(ME, 200, "{\"result\":\"2fa_required\",\"two_factor_token\":\"x\"}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(UPDATE, 200, "{\"result\":\"success\"}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(NOTIFICATIONS, 200, "{\"result\":\"success\",\"notifications\":[]}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(CHANGE_PASSWORD, 200, "{\"message\":\"OK\"}"));
        assertThrows(FogHubApi.ApiException.class, () -> parse(RESTORE, 200, "{\"result\":\"success\"} broken"));
    }

    @Test
    public void usesHttpStatusAndExtractsYiiMessagesWithoutShowingRawBodies() {
        FogHubApi.ApiException error = assertThrows(FogHubApi.ApiException.class,
                () -> parse(ME, 401, "{\"name\":\"Unauthorized\",\"message\":\"Токен недействителен.\",\"status\":400}"));
        assertEquals(401, error.status);
        assertEquals("Токен недействителен.", error.getMessage());

        error = assertThrows(FogHubApi.ApiException.class, () -> parse(REGISTER, 422,
                "[{\"field\":\"login\",\"message\":\"Уже занят.\"},{\"field\":\"password\",\"message\":\"Слишком короткий.\"}]"));
        assertEquals(422, error.status);
        assertTrue(error.getMessage().contains("login"));
        assertTrue(error.getMessage().contains("Уже занят."));
        assertTrue(error.getMessage().contains("Слишком короткий."));

        for (String badBody : new String[]{"", "<html>internal detail</html>", "{\"token\":\"internal detail\"}"}) {
            error = assertThrows(FogHubApi.ApiException.class, () -> parse(LOGIN_2FA, 429, badBody));
            assertEquals(429, error.status);
            assertTrue(error.getMessage().contains("429"));
            assertFalse(error.getMessage().contains("internal detail"));
        }
    }

    @Test
    public void truncatedErrorBodyPreservesUnauthorizedStatus() {
        InputStream broken = new InputStream() {
            @Override public int read() throws IOException {
                throw new IOException("Disconnected");
            }
        };
        FogHubApi.ApiException error = assertThrows(FogHubApi.ApiException.class,
                () -> FogHubApi.parse(response(ME, 401, broken, -1)));
        assertEquals(401, error.status);
    }

    @Test
    public void loginIsSentOnlyOnceEvenOnRetryAfterZero() throws Exception {
        assertPostSentOnce(LOGIN, null, new JSONObject().put("login", "player"));
    }

    @Test
    public void paidStartIsSentOnlyOnceEvenOnRetryAfterZero() throws Exception {
        assertPostSentOnce(PLAY, "account", new JSONObject().put("id", 123).put("gameId", 460).put("pin", "0123"));
    }

    private void assertPostSentOnce(FogHubApi.Endpoint endpoint, String bearer, JSONObject body) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder().code(503).addHeader("Retry-After", "0").build());
            server.enqueue(new MockResponse.Builder().code(200).build());
            try (Response response = loopbackApi(server).call(endpoint, bearer, body).execute()) {
                assertEquals(503, response.code());
            }
            assertEquals(1, server.getRequestCount());
            assertEquals("application/json", server.takeRequest(1, TimeUnit.SECONDS).getHeaders().get("Content-Type"));
        }
    }

    @Test
    public void redirectsCannotMoveAccountRequests() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse.Builder().code(302).addHeader("Location", server.url("/elsewhere")).build());
            server.enqueue(new MockResponse.Builder().code(200).build());
            try (Response response = loopbackApi(server).call(ME, "account", null).execute()) {
                assertEquals(302, response.code());
            }
            assertEquals(1, server.getRequestCount());
        }
    }

    private FogHubApi loopbackApi(MockWebServer server) {
        return new FogHubApi(new OkHttpClient.Builder().addInterceptor(chain -> {
            Request request = chain.request();
            return chain.proceed(request.newBuilder().url(server.url(request.url().encodedPath())).build());
        }));
    }
}
