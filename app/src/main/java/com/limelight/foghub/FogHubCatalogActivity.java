package com.limelight.foghub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.database.sqlite.SQLiteException;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import com.limelight.AppView;
import com.limelight.R;
import com.limelight.computers.ComputerManagerService;
import com.limelight.foghub.FogHubApi.ApiException;
import com.limelight.foghub.FogHubApi.Endpoint;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.ComputerDetails.AddressTuple;
import com.limelight.utils.UiHelper;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.limelight.foghub.FogHubDisplay.row;

import okhttp3.Call;

public final class FogHubCatalogActivity extends Activity {
    private enum Screen { BROWSE, PROFILE, SIGN_IN, QUOTE, CONNECTING, UNCERTAIN, ACTIVE, APPS }
    private static final int ACCOUNT = 1;
    private static final int FAVORITES = 2;
    private static final int CLOSE_RENTAL = 3;
    private static final int PICK_APPS = 4;

    LinearLayout content;
    FogHubRefresh refresh;
    private FogHubCatalog catalog;
    private FogHubTabs tabs;
    private FogHubSession session;
    private Screen screen = Screen.BROWSE;
    private int pcId, gameId;
    private long activeSessionId, closedSessionId;
    private long accountId;
    private String selectionOwner, pcName, pcStatus;
    private FogHubSavedPcs.Access deviceAccess = FogHubSavedPcs.Access.FIRST;
    private boolean openingClose, confirmedNoRental, pairRecognized;
    private int checksLeft;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable recheck = () -> {
        if (screen == Screen.QUOTE) loadQuote(); else checkSession();
    };
    private final Runnable idleRentalCheck = this::checkIdleRental;
    private boolean stopped, visible, signInForStatus, bound, resumeRequested, missingPairing;
    private boolean retryHostWhenActive;
    private boolean rentalMayHaveChanged;
    private Runnable stopObserving;
    private Boolean useBonus;
    private JSONObject quote;
    private String bearer;
    private AddressTuple authorizedAddress;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile int generation;
    private volatile Call reading;
    private FogHubConnection connection;

    static Intent forSession(Context context, int pcId, int gameId, long sessionId, boolean active, String owner) {
        return new Intent(context, FogHubCatalogActivity.class)
                .putExtra("pc", pcId).putExtra("game", gameId).putExtra("session", sessionId)
                .putExtra("active", active).putExtra("owner", owner);
    }

    private boolean fromHistory() {
        return getIntent().getLongExtra("session", 0) > 0;
    }

    private boolean sameHistoryOwner() {
        if (!fromHistory()) return true;
        String owner = getIntent().getStringExtra("owner");
        if (owner != null && owner.equals(session.revision())) return true;
        cancelRead();
        releaseConnection();
        content.removeAllViews();
        finish();
        return false;
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        UiHelper.setLocale(this);
        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::navigateBack);
        }
        LinearLayout root = new LinearLayout(this);
        root.setFitsSystemWindows(true);
        root.setFocusableInTouchMode(true);
        root.setOrientation(LinearLayout.VERTICAL);
        // The tab bar is a fixed header: it has its own opaque background and a divider, so the
        // page below can never be mistaken for a part of it while it scrolls.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(FogHubTv.background(this));
        tabs = new FogHubTabs(this, this::selectTab);
        header.addView(tabs, -1, -2);
        View divider = new View(this);
        divider.setBackgroundColor(0x33FFFFFF);
        header.addView(divider, -1, Math.max(1, dp(1)));
        root.addView(header, -1, -2);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(FogHubTv.background(this));
        if (FogHubTv.isTv(this)) {
            // Keep rows inside the 5% overscan margin every TV reserves for itself.
            int side = dp(24);
            content.setPadding(side, 0, side, dp(16));
        }
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        refresh = FogHubRefresh.wrap(content);
        setContentView(root);
        // Force a fully opaque window: if the surface is ever composited as translucent the
        // previous page stays visible underneath the new one (exactly the "pages bleeding into
        // each other" symptom) instead of being cleared.
        int background = FogHubTv.background(this);
        root.setBackgroundColor(background);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(background));
        getWindow().setFormat(android.graphics.PixelFormat.OPAQUE);
        session = new FogHubSession(this);
        catalog = new FogHubCatalog(this);
        stopObserving = session.observeRevision(() -> {
            if (!sameHistoryOwner()) return;
            catalog.favoriteAccountChanged();
            if (selectionOwner != null && !TextUtils.equals(selectionOwner, session.revision())
                    && screen != Screen.BROWSE && screen != Screen.PROFILE && screen != Screen.SIGN_IN) {
                cancelRead();
                releaseConnection();
                clearSelection();
                screen = Screen.QUOTE;
                if (visible) loadQuote();
            }
        });
        if (!sameHistoryOwner()) return;
        if (saved == null) {
            if (fromHistory()) {
                pcId = getIntent().getIntExtra("pc", 0);
                gameId = getIntent().getIntExtra("game", 0);
                activeSessionId = getIntent().getBooleanExtra("active", false) ? getIntent().getLongExtra("session", 0) : 0;
                loadQuote();
            } else catalog.games();
            return;
        }
        screen = Screen.valueOf(saved.getString("screen", Screen.BROWSE.name()));
        if (!fromHistory() && saved.getBundle("catalog") != null) catalog.restore(saved.getBundle("catalog"), screen == Screen.BROWSE);
        pcId = saved.getInt("pc");
        gameId = saved.getInt("game");
        activeSessionId = saved.getLong("activeSession");
        selectionOwner = saved.getString("selectionOwner");
        closedSessionId = saved.getLong("closedSession");
        openingClose = saved.getBoolean("openingClose");
        if (saved.getBoolean("rentalChanged")) markRentalChanged();
        if (saved.containsKey("useBonus")) useBonus = saved.getBoolean("useBonus");
        missingPairing = saved.getBoolean("missingPairing");
        pairRecognized = saved.getBoolean("pairRecognized");
        signInForStatus = saved.getBoolean("signInForStatus");
        if (!fromHistory() && !TextUtils.equals(selectionOwner, session.revision())) {
            clearSelection();
            if (screen != Screen.BROWSE && screen != Screen.PROFILE) screen = Screen.QUOTE;
        }
        if (!openingClose && (screen == Screen.QUOTE || screen == Screen.ACTIVE)) loadQuote();
        if (screen == Screen.CONNECTING || screen == Screen.UNCERTAIN) beginRecovery();
    }

    int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void selectTab(int tab) {
        if (screen != Screen.BROWSE) {
            // Keep the tabs usable from a detail screen: unwind to the tab roots first, so the
            // new tab never renders on top of a half-built quote or connection page.
            if (bound) releaseConnection();
            leaveConnectionPage();
            if (isFinishing() || screen != Screen.BROWSE) return;
        }
        if (tab == FogHubTabs.PROFILE) {
            catalog.leave();
            screen = Screen.PROFILE;
            startActivityForResult(new Intent(this, FogHubActivity.class), ACCOUNT);
        } else if (tab == FogHubTabs.GAMES) {
            catalog.games();
        } else {
            catalog.pcs();
        }
    }

    void catalogPage(int title, boolean root, boolean gamesTab) {
        screen = Screen.BROWSE;
        setTitle(root ? R.string.foghub_name : title);
        tabs.select(gamesTab ? FogHubTabs.GAMES : FogHubTabs.PCS);
        tabs.setVisibility(root ? View.VISIBLE : View.GONE);
        content.removeAllViews();
        // A remote needs somewhere to land after every rebuild, otherwise the page looks frozen.
        FogHubTv.focusInto(content, tabs.getVisibility() == View.VISIBLE ? tabs::requestTabFocus : null);
        // Mark the whole window dirty: a rebuild only reports damage for the new views, so
        // anything the old page left behind would otherwise stay on screen.
        content.post(() -> getWindow().getDecorView().invalidate());
    }

    void read(Endpoint endpoint, Map<String, String> query, Consumer<JSONObject> done, Consumer<String> error) {
        fetch(endpoint, query, (data, token) -> done.accept(data), error);
    }

    <T> void compute(Endpoint scope, Supplier<T> work, Consumer<T> done) {
        cancelRead();
        int request = generation;
        Consumer<Runnable> finish = catalogResult(request, scope);
        worker.execute(() -> {
            if (request != generation) return;
            T result = work.get();
            finish.accept(() -> done.accept(result));
        });
    }

    private Consumer<Runnable> catalogResult(int request, Endpoint scope) {
        if (!scope.authenticated) return action -> deliver(request, action);
        String owner = session.revision();
        return action -> deliver(request, () -> {
            if (TextUtils.equals(owner, session.revision())) action.run();
        });
    }

    private void fetch(Endpoint endpoint, Map<String, String> query, BiConsumer<JSONObject, String> done,
                       Consumer<String> error) {
        cancelRead();
        int request = generation;
        boolean favorites = endpoint == Endpoint.FAVORITE_PCS;
        Consumer<Runnable> finish = catalogResult(request, endpoint);
        Runnable login = favorites ? () -> catalog.favoriteSignIn(() -> startActivityForResult(
                new Intent(this, FogHubActivity.class).putExtra(FogHubActivity.FOR_SIGN_IN, true), FAVORITES)) : this::signIn;
        worker.execute(() -> {
            Call call = null;
            try {
                String token = endpoint.authenticated ? session.read() : null;
                if (endpoint.authenticated && token == null) {
                    finish.accept(login);
                    return;
                }
                call = FogHubApi.get().call(endpoint, token, null, query);
                reading = call;
                if (request != generation) return;
                JSONObject result = FogHubApi.parse(call.execute());
                finish.accept(() -> done.accept(result, token));
            } catch (IOException failure) {
                if (endpoint.authenticated && failure instanceof ApiException && ((ApiException) failure).status == 401) {
                    finish.accept(login);
                } else {
                    String message = failure instanceof ApiException ? apiError((ApiException) failure)
                            : getString(call == null ? R.string.foghub_storage_error : R.string.foghub_request_failed);
                    finish.accept(() -> error.accept(message));
                }
            } finally {
                if (reading == call) reading = null;
            }
        });
    }

    private void deliver(int request, Runnable action) {
        runOnUiThread(() -> {
            if (request == generation && !isFinishing() && !isDestroyed() && sameHistoryOwner()) action.run();
        });
    }

    void cancelRead() {
        generation++;
        Call call = reading;
        if (call != null) call.cancel();
    }

    void playInfo(int pc, int game) {
        catalog.leave();
        pcId = pc;
        gameId = game;
        clearSelection();
        loadQuote();
    }

    private void clearSelection() {
        cancelRecheck();
        selectionOwner = null;
        activeSessionId = 0;
        accountId = 0;
        authorizedAddress = null;
        useBonus = null;
        pcName = pcStatus = null;
        deviceAccess = FogHubSavedPcs.Access.FIRST;
        closedSessionId = 0;
        missingPairing = openingClose = confirmedNoRental = pairRecognized = false;
        retryHostWhenActive = false;
        quote = null;
        bearer = null;
    }

    void openFavorite(int pc, String name) {
        if ((screen == Screen.BROWSE || screen == Screen.QUOTE) && sameHistoryOwner()) {
            startActivityForResult(FogHubFavoriteActivity.forPc(this, pc, name), FAVORITES);
        }
    }

    private void loadQuote() {
        if (!sameHistoryOwner()) return;
        cancelRecheck();
        if (bound) releaseConnection();
        confirmedNoRental = false;
        selectionOwner = session.revision();
        boolean keep = refresh.isRefreshing() && screen == Screen.QUOTE && quote != null;
        screen = activeSessionId > 0 ? Screen.ACTIVE : Screen.QUOTE;
        if (waitForResume()) return;
        if (!keep) {
            quote = null;
            bearer = null;
            connectionPage();
            busy(screen == Screen.QUOTE && closedSessionId > 0 ? getString(R.string.foghub_sync_closed) : null);
        } else refresh.setBusy(true);
        withAccount(this::locateRental, this::quoteError);
    }

    private void withAccount(Runnable ready, Consumer<String> error) {
        accountId = session.accountId();
        if (accountId > 0) { ready.run(); return; }
        // A beta.1 sign-in contained only the token. Resolve its stable account ID once.
        fetch(Endpoint.ME, null, (profile, token) -> {
            accountId = profile.optJSONObject("user").optLong("id");
            if (accountId <= 0) { error.accept(getString(R.string.foghub_invalid_response)); return; }
            session.rememberAccount(selectionOwner, accountId);
            ready.run();
        }, error);
    }

    private void locateRental() {
        if (activeSessionId > 0) { checkSession(); return; }
        read(Endpoint.SESSIONS, FogHubHistory.activePcQuery(pcId), page -> {
            try {
                activeSessionId = FogHubHistory.activeSessionForPc(page, pcId);
            } catch (IOException invalid) {
                quoteError(getString(R.string.foghub_invalid_response));
                return;
            }
            if (activeSessionId > 0 && activeSessionId == closedSessionId) {
                activeSessionId = 0;
                quote = null;
                quoteError(getString(R.string.foghub_sync_closed));
                scheduleRecheck();
            } else if (activeSessionId > 0) checkSession();
            else {
                confirmedNoRental = true;
                bindManager();
            }
        }, this::quoteError);
    }

    private Map<String, String> quoteQuery(int game, boolean resume) {
        Map<String, String> query = new HashMap<>();
        query.put("id", Integer.toString(pcId));
        if (game > 0) query.put("gameId", Integer.toString(game));
        query.put("resume", resume ? "1" : "0");
        return query;
    }

    private void fetchQuote() {
        fetch(Endpoint.PLAY_INFO, quoteQuery(gameId, deviceAccess == FogHubSavedPcs.Access.RESUME && !missingPairing),
                (data, token) -> showQuote(data, token, false), error ->
                read(Endpoint.PC, pcQuery(), data -> {
                    JSONObject currentPc = data.optJSONObject("pc");
                    if (quote != null && currentPc.optInt("id") == pcId && currentPc.has("status") &&
                            currentPc.optInt("status") != quote.optJSONObject("pc").optInt("status")) quote = null;
                    updatePc(currentPc);
                    quoteError(error);
                }, ignored -> quoteError(error)));
    }

    private void signIn() {
        signInForStatus = screen == Screen.UNCERTAIN;
        screen = Screen.SIGN_IN;
        startActivityForResult(new Intent(this, FogHubActivity.class).putExtra(FogHubActivity.FOR_SIGN_IN, true), ACCOUNT);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (data != null) {
            int changed = data.getIntExtra(FogHubActivity.CHANGED_PC, 0);
            if (changed > 0) catalog.invalidatePc(changed);
            int[] others = data.getIntArrayExtra(FogHubActivity.CHANGED_PCS);
            if (others != null) for (int pc : others) if (pc != changed) catalog.invalidatePc(pc);
        }
        if (request == CLOSE_RENTAL) {
            openingClose = false;
            if (sameHistoryOwner() && TextUtils.equals(selectionOwner, session.revision())) {
                if (result == RESULT_OK && data != null && activeSessionId > 0 &&
                        data.getLongExtra(FogHubSessionsActivity.CLOSED_SESSION, 0) == activeSessionId) {
                    rentalClosed(activeSessionId);
                } else if (!stopped) loadQuote();
            }
            return;
        }
        if (request == PICK_APPS) {
            screen = Screen.BROWSE;
            if (!stopped) catalog.showCurrent();
            return;
        }
        if (request == FAVORITES) {
            if (result == RESULT_OK && sameHistoryOwner()) catalog.refreshFavorites();
            return;
        }
        if (request != ACCOUNT) return;
        if (!sameHistoryOwner()) return;
        if (screen == Screen.SIGN_IN && result == RESULT_OK) {
            boolean same = TextUtils.equals(selectionOwner, session.revision());
            if (!same) clearSelection();
            screen = signInForStatus && same ? Screen.UNCERTAIN : Screen.QUOTE;
            if (!stopped) {
                if (screen == Screen.UNCERTAIN) beginRecovery();
                else loadQuote();
            }
        } else if (data != null && data.hasExtra(FogHubActivity.SELECTED_TAB)) {
            screen = Screen.BROWSE;
            selectTab(data.getIntExtra(FogHubActivity.SELECTED_TAB, FogHubTabs.GAMES));
        } else if (fromHistory()) finish();
        else {
            catalog.showCurrent();
        }
    }

    private void connectionPage() {
        setTitle(R.string.foghub_connection);
        tabs.setVisibility(View.GONE);
        refresh.setAction(null);
        View focus = getCurrentFocus();
        if (focus != null) {
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(focus.getWindowToken(), 0);
        }
        content.removeAllViews();
        FogHubTv.focusInto(content, null);
    }

    private Map<String, String> pcQuery() {
        return Collections.singletonMap("id", Integer.toString(pcId));
    }

    private void updatePc(JSONObject pc) {
        if (pc == null || pc.optInt("id") != pcId) return;
        pcName = FogHubDisplay.text(pc, "name");
        pcStatus = FogHubDisplay.text(pc, "status_text");
    }

    private String selectedName() {
        return TextUtils.isEmpty(pcName) ? getString(R.string.foghub_pc_number, pcId) : pcName;
    }

    private void showQuote(JSONObject data, String token, boolean changed) {
        ScrollView previous = content.findViewById(R.id.foghub_quote_scroll);
        int offset = previous != null && refresh.isRefreshing() ? previous.getScrollY() : 0;
        JSONObject pc = data.optJSONObject("pc");
        JSONObject gameInfo = data.optJSONObject("game");
        try {
            int quotedGame = data.optInt("game_id");
            if (pc == null || pc.optInt("id") != pcId || (gameId > 0 && quotedGame != gameId)
                    || (gameInfo != null && !gameInfo.isNull("game_id") && gameInfo.optInt("game_id") != quotedGame)) {
                throw new IOException();
            }
            authorizedAddress = FogHubConnection.parseAddress(data.optString("url_moonlight"));
        } catch (IOException invalid) {
            quoteError(getString(R.string.foghub_invalid_response));
            return;
        }
        screen = Screen.QUOTE;
        quote = data;
        bearer = token;
        connectionPage();
        View panel = getLayoutInflater().inflate(R.layout.foghub_quote, content, false);
        FogHubDisplay.fitWidth(panel, panel);
        content.addView(panel);
        LinearLayout body = panel.findViewById(R.id.foghub_quote_body);
        FogHubSavedPcs.Access action = missingPairing ? FogHubSavedPcs.Access.AGAIN :
                deviceAccess.forQuote(data.optBoolean("resume"), data.optBoolean("requires_pin"));
        boolean canResume = action == FogHubSavedPcs.Access.RESUME;
        boolean pcUnavailable = pc.optInt("status") == 5;
        boolean existingPair = pairRecognized;
        pairRecognized = false;
        if (changed || existingPair) {
            TextView warning = new TextView(this);
            warning.setText(changed ? R.string.foghub_quote_changed :
                    canResume ? R.string.foghub_pair_still_valid : R.string.foghub_wait_pair_reset);
            warning.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            warning.setPadding(0, dp(8), 0, dp(8));
            body.addView(warning, body.indexOfChild(body.findViewById(R.id.foghub_quote_rows)));
        }
        updatePc(pc);
        FogHubDisplay.pcHeading(body, selectedName(), () -> openFavorite(pcId, selectedName()));
        TextView details = body.findViewById(R.id.foghub_pc_details);
        String subtitle = FogHubDisplay.pcDetails(pc);
        details.setText(subtitle);
        if (subtitle.isEmpty()) details.setVisibility(View.GONE);
        LinearLayout rows = body.findViewById(R.id.foghub_quote_rows);
        row(rows, R.string.foghub_pc_state, TextUtils.isEmpty(pcStatus) ? getString(R.string.foghub_value_unknown) : pcStatus);
        rentalState(rows);
        String rate = FogHubDisplay.rate(this, data.optLong("price"));
        if (fromHistory()) {
            TextView terms = panel.findViewById(R.id.foghub_rental_terms);
            terms.setText(getString(R.string.foghub_new_rental, rate));
            terms.setVisibility(View.VISIBLE);
        } else row(rows, R.string.foghub_quote_price, rate);
        row(rows, R.string.foghub_quote_balance, FogHubDisplay.money(this, data.optLong("balance")));
        row(rows, R.string.foghub_ping_label, FogHubDisplay.ping(this, pc));
        row(rows, R.string.foghub_rating_label, FogHubDisplay.rating(this, pc, "rating_total"));
        String hardware = FogHubDisplay.rating(this, pc, "rating_hardware");
        if (hardware != null) row(rows, R.string.foghub_hardware_rating, hardware);
        if (gameId > 0) {
            String game = FogHubDisplay.text(gameInfo, "name");
            row(rows, R.string.foghub_quote_game, game.isEmpty() ? getString(R.string.foghub_game_number, gameId) : game);
            String launcher = FogHubDisplay.launcher(gameInfo, gameId);
            if (!launcher.isEmpty()) row(rows, R.string.foghub_launcher, launcher);
        }
        int minutes = data.optInt("bonus_minutes");
        if (minutes > 0) {
            RadioGroup choices = body.findViewById(R.id.foghub_bonus_choices);
            ((RadioButton) choices.findViewById(R.id.foghub_bonus_spend)).setText(
                    getString(R.string.foghub_spend_minutes, minutes));
            choices.check((useBonus != null ? useBonus : data.optBoolean("use_bonus"))
                    ? R.id.foghub_bonus_spend : R.id.foghub_bonus_earn);
            choices.setOnCheckedChangeListener((group, id) -> useBonus = id == R.id.foghub_bonus_spend);
            choices.setVisibility(View.VISIBLE);
        } else {
            if (useBonus != null || data.optBoolean("use_bonus")) useBonus = false;
            row(rows, R.string.foghub_quote_bonus, String.valueOf(minutes));
        }
        if (data.optBoolean("insecure")) note(body, getString(R.string.foghub_quote_insecure));
        Button button = panel.findViewById(R.id.foghub_connect_button);
        FogHubDisplay.primary(button);
        button.setOnClickListener(v -> connect(canResume));
        if (canResume) {
            button.setText(R.string.foghub_continue_pc);
            if (!existingPair) {
                Button pairAgain = panel.findViewById(R.id.foghub_pair_again);
                pairAgain.setVisibility(View.VISIBLE);
                pairAgain.setOnClickListener(v -> connect(false));
            }
        } else if (existingPair) {
            button.setText(R.string.foghub_refresh_page);
            button.setOnClickListener(v -> loadQuote());
        } else if (action == FogHubSavedPcs.Access.AGAIN) {
            button.setText(R.string.foghub_pair_again);
        }
        if (pcUnavailable) {
            button.setEnabled(false);
            panel.findViewById(R.id.foghub_pair_again).setVisibility(View.GONE);
        }
        if (offset > 0) {
            ScrollView scroll = panel.findViewById(R.id.foghub_quote_scroll);
            scroll.post(() -> scroll.scrollTo(0, offset));
        }
        refresh.setAction(this::loadQuote);
    }

    private void rentalState(LinearLayout rows) {
        if (activeSessionId > 0 || closedSessionId > 0 || confirmedNoRental) {
            int state = activeSessionId > 0 ? R.string.foghub_history_active :
                    closedSessionId > 0 ? R.string.foghub_history_completed : R.string.foghub_no_rental;
            row(rows, R.string.foghub_your_rental, getString(state));
        }
    }

    private void note(LinearLayout body, String message) {
        TextView text = new TextView(this, null, android.R.attr.textAppearanceMedium);
        text.setText(message);
        text.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        text.setPadding(0, 0, 0, dp(12));
        body.addView(text);
    }

    private void busy(String message) {
        LinearLayout body = FogHubDisplay.sheet(content);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(new ProgressBar(this), dp(40), dp(40));
        if (message != null) note(body, message);
    }

    private String apiError(ApiException e) {
        return e.status >= 200 && e.status < 300 ? getString(R.string.foghub_invalid_response) : e.getMessage();
    }

    private LinearLayout message(String text, int label, Runnable action) {
        connectionPage();
        LinearLayout body = FogHubDisplay.sheet(content);
        if (pcId > 0) {
            note(body, selectedName());
            if (!TextUtils.isEmpty(pcStatus)) row(body, R.string.foghub_pc_state, pcStatus);
            rentalState(body);
        }
        note(body, text);
        actionButton(body, label, action);
        return body;
    }

    private void actionButton(LinearLayout body, int label, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setOnClickListener(v -> action.run());
        body.addView(button);
    }

    private void quoteError(String text) {
        screen = Screen.QUOTE;
        if (quote != null && refresh.isRefreshing()) {
            refresh.setAction(this::loadQuote);
            Toast.makeText(this, text, Toast.LENGTH_LONG).show();
            return;
        }
        quote = null;
        bearer = null;
        message(text, R.string.foghub_retry, this::loadQuote);
        refresh.setAction(this::loadQuote);
    }

    private void connect(boolean resume) {
        if (screen != Screen.QUOTE || quote == null || bearer == null || refresh.isRefreshing() ||
                !sameHistoryOwner() || !TextUtils.equals(selectionOwner, session.revision())) return;
        cancelRead();
        screen = Screen.CONNECTING;
        resumeRequested = resume;
        connectionPage();
        busy(getString(resume ? R.string.foghub_restoring : R.string.foghub_connecting));
        connection = new FogHubConnection(getApplicationContext(), accountId);
        bindManager();
    }

    private void bindManager() {
        if (bound) return;
        bound = bindService(new Intent(this, ComputerManagerService.class), manager, BIND_AUTO_CREATE);
        if (bound) return;
        releaseConnection();
        if (screen == Screen.ACTIVE) activeError(getString(R.string.foghub_host_failed));
        else quoteError(getString(R.string.foghub_host_failed));
    }

    private final ServiceConnection manager = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            ComputerManagerService.ComputerManagerBinder pcs = (ComputerManagerService.ComputerManagerBinder) binder;
            int selectedPc = pcId;
            long selectedAccount = accountId;
            if (screen == Screen.QUOTE && bound) {
                int request = generation;
                worker.execute(() -> {
                    if (request != generation) return;
                    FogHubSavedPcs.Access access;
                    try {
                        access = FogHubSavedPcs.get(FogHubCatalogActivity.this)
                                .access(FogHubCatalogActivity.this, pcs, selectedAccount, selectedPc, false);
                    } catch (SQLiteException unavailable) {
                        deliver(request, () -> { unbindManager(); quoteError(getString(R.string.foghub_storage_error)); });
                        return;
                    }
                    deliver(request, () -> {
                        unbindManager();
                        deviceAccess = access;
                        fetchQuote();
                    });
                });
                return;
            }
            FogHubConnection task = connection;
            if (task == null) return;
            if (screen == Screen.ACTIVE && bound) {
                int request = generation;
                AddressTuple address = authorizedAddress;
                long sessionId = activeSessionId;
                String token = bearer;
                worker.execute(() -> {
                    try {
                        FogHubSavedPcs saved = FogHubSavedPcs.get(FogHubCatalogActivity.this);
                        if (saved.pendingPairing(selectedPc, sessionId) == null &&
                                saved.access(FogHubCatalogActivity.this, pcs, selectedAccount, selectedPc, true) != FogHubSavedPcs.Access.RESUME) {
                            throw new FogHubConnection.NoSavedPairing();
                        }
                        ComputerDetails host = task.verifyActiveHost(pcs, address, selectedPc, sessionId, token);
                        ComputerDetails pairing = saved.pairedComputer(pcs, selectedPc);
                        if (pairing == null) throw new FogHubConnection.NoSavedPairing();
                        FogHubSavedPcs.rememberDevice(FogHubCatalogActivity.this, selectedAccount, selectedPc, pairing);
                        deliver(request, () -> {
                            if (connection != task) return;
                            releaseConnection();
                            openApps(host);
                        });
                    } catch (IOException | RuntimeException failure) {
                        deliver(request, () -> {
                            if (connection != task) return;
                            releaseConnection();
                            if (failure instanceof FogHubConnection.RentalClosed ended) {
                                rentalClosed(ended.sessionId);
                                return;
                            }
                            if (failure instanceof FogHubConnection.CertificateChanged) {
                                FogHubSavedPcs.certificateChanged(FogHubCatalogActivity.this, selectedAccount, selectedPc);
                            }
                            retryHostWhenActive = failure instanceof FogHubConnection.RestorePending;
                            missingPairing = failure instanceof FogHubConnection.NoSavedPairing;
                            int message = R.string.foghub_active_not_ready;
                            if (missingPairing) message = R.string.foghub_active_pairing_missing;
                            else if (failure instanceof FogHubConnection.RestorePending pending && pending.accessDenied()) {
                                message = R.string.foghub_resume_access_denied;
                            }
                            activeError(getString(message));
                        });
                    }
                });
                return;
            }
            JSONObject approved = quote;
            String token = bearer;
            boolean restore = resumeRequested;
            Boolean bonus = useBonus;
            worker.execute(() -> {
                IOException error = null;
                ComputerDetails connected = null;
                try {
                    String current = session.read();
                    if (!token.equals(current)) {
                        runOnUiThread(() -> {
                            if (connection != task || isFinishing() || isDestroyed()) return;
                            releaseConnection();
                            if (current == null) signIn();
                            else loadQuote();
                        });
                        return;
                    }
                    ComputerDetails verified = task.connect(pcs, approved, token, restore, bonus);
                    ComputerDetails pairing = FogHubSavedPcs.get(FogHubCatalogActivity.this).pairedComputer(pcs, selectedPc);
                    if (pairing != null) {
                        FogHubSavedPcs.rememberDevice(FogHubCatalogActivity.this, selectedAccount, selectedPc, pairing);
                        connected = verified;
                    }
                } catch (IOException e) {
                    error = e;
                    if (e instanceof FogHubConnection.AlreadyPaired recognized) {
                        FogHubSavedPcs.rememberDevice(FogHubCatalogActivity.this, selectedAccount, selectedPc, recognized.host);
                    }
                }
                IOException outcome = error;
                ComputerDetails host = connected;
                runOnUiThread(() -> {
                    if (connection != task || isFinishing() || isDestroyed()) return;
                    releaseConnection();
                    if (!sameHistoryOwner()) return;
                    if (outcome == null) {
                        Toast.makeText(getApplicationContext(), R.string.foghub_connected, Toast.LENGTH_SHORT).show();
                        markRentalChanged();
                        if (host != null && visible) openApps(host);
                        else beginRecovery();
                    } else if (outcome instanceof FogHubConnection.RentalClosed ended) {
                        rentalClosed(ended.sessionId);
                    } else if (outcome instanceof FogHubConnection.ActiveRental active) {
                        activeSessionId = active.sessionId;
                        if (active.getCause() instanceof FogHubConnection.CertificateChanged) {
                            FogHubSavedPcs.certificateChanged(FogHubCatalogActivity.this, selectedAccount, selectedPc);
                        }
                        beginRecovery();
                    } else if (outcome instanceof FogHubConnection.NoSavedPairing) {
                        missingPairing = true;
                        loadQuote();
                    } else if (outcome instanceof FogHubConnection.AlreadyPaired) {
                        missingPairing = false;
                        pairRecognized = true;
                        screen = Screen.QUOTE;
                        if (visible) loadQuote();
                    } else if (outcome instanceof FogHubConnection.BindingConflict) {
                        quoteError(getString(R.string.foghub_binding_conflict));
                    } else if (outcome instanceof FogHubConnection.PinHostNotReady) {
                        quoteError(getString(R.string.foghub_pin_host_not_ready));
                    } else if (outcome instanceof FogHubConnection.TermsChanged) {
                        showQuote(((FogHubConnection.TermsChanged) outcome).preflight, token, true);
                    } else if (outcome instanceof FogHubConnection.SessionUncertain) {
                        beginRecovery();
                    } else if (outcome instanceof FogHubConnection.QuoteUnavailable) {
                        quoteError(getString(R.string.foghub_request_failed));
                    } else if (outcome instanceof ApiException && ((ApiException) outcome).status == 401) {
                        signIn();
                    } else {
                        quoteError(outcome instanceof ApiException ? apiError((ApiException) outcome)
                                : getString(R.string.foghub_host_failed));
                    }
                });
            });
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            if (!bound) return;
            FogHubConnection task = connection;
            releaseConnection();
            if (screen == Screen.ACTIVE) activeError(getString(R.string.foghub_host_failed));
            else if (task != null && task.wasSubmitted()) beginRecovery();
            else quoteError(getString(R.string.foghub_host_failed));
        }
    };

    private void openApps(ComputerDetails host) {
        if (!visible || isFinishing()) return;
        cancelRecheck();
        Intent apps = new Intent(this, AppView.class).putExtra(AppView.NAME_EXTRA, host.name)
                .putExtra(AppView.UUID_EXTRA, host.uuid);
        if (fromHistory()) {
            startActivity(apps);
            finish();
        } else {
            screen = Screen.APPS;
            catalog.invalidatePc(pcId);
            startActivityForResult(apps, PICK_APPS);
        }
    }

    private void unbindManager() {
        if (bound) unbindService(manager);
        bound = false;
    }

    private void releaseConnection() {
        if (connection != null) connection.cancel();
        connection = null;
        unbindManager();
        bearer = null;
        quote = null;
    }

    private void beginRecovery() {
        markRentalChanged();
        retryHostWhenActive = false;
        checksLeft = 3;
        checkSession();
    }

    private void markRentalChanged() {
        rentalMayHaveChanged = true;
        setResult(RESULT_OK, new Intent().putExtra(FogHubActivity.CHANGED_PC, pcId));
    }

    private void activeError(String status) {
        screen = Screen.ACTIVE;
        LinearLayout body = message(status, R.string.foghub_check_session, this::beginRecovery);
        if (activeSessionId > 0) actionButton(body, R.string.foghub_history_close, this::closeActive);
        refresh.setAction(this::beginRecovery);
        scheduleIdleRentalCheck();
    }

    private void closeActive() {
        if (openingClose || activeSessionId <= 0 || !TextUtils.equals(selectionOwner, session.revision())) return;
        cancelRecheck();
        cancelRead();
        openingClose = true;
        if (bound) releaseConnection();
        startActivityForResult(FogHubSessionsActivity.forClose(this, pcId, activeSessionId, selectionOwner), CLOSE_RENTAL);
    }

    private void rentalClosed(long sessionId) {
        markRentalChanged();
        catalog.invalidatePc(pcId);
        closedSessionId = sessionId;
        activeSessionId = 0;
        pcStatus = null;
        missingPairing = false;
        retryHostWhenActive = false;
        authorizedAddress = null;
        checksLeft = 3;
        screen = Screen.QUOTE;
        if (!stopped) loadQuote();
    }

    private void recheckLater(String reason) {
        if (activeSessionId > 0) activeError(reason);
        else {
            screen = Screen.UNCERTAIN;
            message(reason, R.string.foghub_check_session, this::beginRecovery);
            refresh.setAction(this::beginRecovery);
        }
        scheduleRecheck();
    }

    private void scheduleRecheck() {
        if (checksLeft > 0 && visible && !openingClose) {
            cancelRecheck();
            checksLeft--;
            main.postDelayed(recheck, 2000L << (2 - checksLeft));
        }
    }

    private void cancelRecheck() {
        main.removeCallbacks(recheck);
        main.removeCallbacks(idleRentalCheck);
    }

    private boolean waitForResume() {
        long remaining = FogHubSavedPcs.resumeDelay(this, pcId, null);
        if (remaining == 0) return false;
        cancelRead();
        connectionPage();
        busy(getString(R.string.foghub_restoring));
        main.postDelayed(recheck, remaining);
        return true;
    }

    private void scheduleIdleRentalCheck() {
        if (visible && !openingClose && screen == Screen.ACTIVE && activeSessionId > 0) {
            cancelRecheck();
            main.postDelayed(idleRentalCheck, FogHubConnection.RENTAL_CHECK_INTERVAL_MS);
        }
    }

    private void checkIdleRental() {
        if (visible && !openingClose && screen == Screen.ACTIVE && connection == null && activeSessionId > 0) {
            readKnownRental(retryHostWhenActive ? this::checkSession : this::scheduleIdleRentalCheck,
                    ignored -> scheduleIdleRentalCheck());
        }
    }

    private void checkSession() {
        if (!sameHistoryOwner()) return;
        cancelRecheck();
        confirmedNoRental = false;
        screen = activeSessionId > 0 ? Screen.ACTIVE : Screen.UNCERTAIN;
        if ((!visible && stopped) || openingClose) return;
        if (selectionOwner == null) selectionOwner = session.revision();
        if (!TextUtils.equals(selectionOwner, session.revision())) { clearSelection(); loadQuote(); return; }
        if (bound) releaseConnection();
        if (waitForResume()) return;
        if (!retryHostWhenActive) {
            connectionPage();
            busy(getString(activeSessionId > 0 ? R.string.foghub_active_connecting : R.string.foghub_checking_rental));
        }
        withAccount(this::readSession, this::recheckLater);
    }

    private void readSession() {
        if (activeSessionId == 0) {
            read(Endpoint.SESSIONS, FogHubHistory.activePcQuery(pcId), page -> {
                try {
                    activeSessionId = FogHubHistory.activeSessionForPc(page, pcId);
                } catch (IOException invalid) {
                    recheckLater(getString(R.string.foghub_invalid_response));
                    return;
                }
                if (activeSessionId > 0) checkSession();
                else if (checksLeft > 0) recheckLater(getString(R.string.foghub_checking_rental));
                else loadQuote(); // Only the user can confirm a new rental.
            }, this::recheckLater);
            return;
        }
        fetch(Endpoint.PLAY_SUCCESS, FogHubSavedPcs.playSuccessQuery(this, pcId, activeSessionId), (result, token) -> {
            JSONObject report = result.optJSONObject("session");
            if (!FogHubHistory.isSession(report, activeSessionId, pcId)) {
                reconcileKnown(getString(R.string.foghub_session_changed));
                return;
            }
            updatePc(result.optJSONObject("pc"));
            fetch(Endpoint.PLAY_INFO, quoteQuery(report.optInt("game_id"), true), (info, owner) -> {
                try {
                    if (info.optJSONObject("pc").optInt("id") != pcId) throw new IOException();
                    authorizedAddress = FogHubConnection.parseAddress(info.optString("url_moonlight"));
                } catch (IOException invalid) {
                    activeError(getString(R.string.foghub_invalid_response));
                    return;
                }
                verifyActive(owner);
            }, ignored -> verifyActive(token));
        }, this::reconcileKnown);
    }

    private void reconcileKnown(String reason) {
        readKnownRental(() -> recheckLater(reason), this::recheckLater);
    }

    private void readKnownRental(Runnable active, Consumer<String> unavailable) {
        long id = activeSessionId;
        read(Endpoint.SESSION, Collections.singletonMap("id", Long.toString(id)), data -> {
            JSONObject item = data.optJSONObject("session");
            if (!FogHubHistory.isSession(item, id, pcId)) {
                unavailable.accept(getString(R.string.foghub_session_changed));
            } else if (item.optInt("status") == FogHubHistory.CLOSED) {
                rentalClosed(id);
            } else if (item.optInt("status") == FogHubHistory.ACTIVE) {
                String name = FogHubDisplay.text(item, "pc_name");
                if (!TextUtils.isEmpty(name)) pcName = name;
                active.run();
            } else unavailable.accept(getString(R.string.foghub_invalid_response));
        }, unavailable);
    }

    private void verifyActive(String token) {
        bearer = token;
        connection = new FogHubConnection(getApplicationContext(), accountId);
        bindManager();
    }

    private void leaveConnectionPage() {
        cancelRecheck();
        cancelRead();
        quote = null;
        bearer = null;
        if (fromHistory()) finish();
        else {
            catalog.invalidatePc(pcId);
            catalog.showCurrent();
        }
    }

    private void navigateBack() {
        if (screen == Screen.CONNECTING) {
            if (connection == null) {
                leaveConnectionPage();
                return;
            }
            new AlertDialog.Builder(this)
                    .setMessage(R.string.foghub_cancel_connection)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.foghub_interrupt, (dialog, which) -> {
                        FogHubConnection task = connection;
                        if (task == null) return;
                        releaseConnection();
                        if (task.wasSubmitted()) beginRecovery();
                        else leaveConnectionPage();
                    }).show();
            return;
        }
        if (screen != Screen.BROWSE) {
            if (bound) releaseConnection();
            leaveConnectionPage();
        } else if (!catalog.back()) {
            finish();
        }
    }

    @Override public void onBackPressed() { navigateBack(); }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        // A remote has no pull gesture: the menu key runs the same refresh as the overflow item.
        if (keyCode == KeyEvent.KEYCODE_MENU && screen == Screen.BROWSE && refresh != null) {
            refresh.start();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onPrepareOptionsMenu(Menu menu) {
        menu.removeItem(R.id.foghub_open_filters);
        if (screen == Screen.BROWSE && catalog != null) catalog.addPcMenu(menu);
        refresh.addMenu(menu);
        return super.onPrepareOptionsMenu(menu);
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            navigateBack();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (!fromHistory()) {
            Bundle savedCatalog = new Bundle();
            catalog.save(savedCatalog);
            out.putBundle("catalog", savedCatalog);
        }
        out.putString("screen", screen.name());
        out.putInt("pc", pcId);
        out.putInt("game", gameId);
        out.putLong("activeSession", activeSessionId);
        out.putString("selectionOwner", selectionOwner);
        out.putLong("closedSession", closedSessionId);
        out.putBoolean("openingClose", openingClose);
        out.putBoolean("rentalChanged", rentalMayHaveChanged || (connection != null && connection.wasSubmitted()));
        if (useBonus != null) out.putBoolean("useBonus", useBonus);
        out.putBoolean("missingPairing", missingPairing);
        out.putBoolean("pairRecognized", pairRecognized);
        out.putBoolean("signInForStatus", signInForStatus);
    }

    @Override protected void onStop() {
        super.onStop();
        visible = false;
        cancelRecheck();
        if (screen == Screen.CONNECTING && (connection == null ||
                (!resumeRequested && connection.cancelBeforeSubmission()))) screen = Screen.QUOTE;
        stopped = true;
        if (screen == Screen.BROWSE) catalog.leave();
        else if (screen == Screen.QUOTE || screen == Screen.UNCERTAIN || screen == Screen.ACTIVE) {
            cancelRead();
            if (bound) releaseConnection();
        }
        catalog.refreshFavorites();
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (screen == Screen.BROWSE) catalog.configurationChanged();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        if (!sameHistoryOwner() || !stopped) return;
        stopped = false;
        if (screen == Screen.BROWSE) catalog.showCurrent();
        if (!openingClose && (screen == Screen.QUOTE || screen == Screen.ACTIVE)) loadQuote();
        if (screen == Screen.UNCERTAIN) beginRecovery();
    }

    @Override protected void onDestroy() {
        if (stopObserving != null) stopObserving.run();
        cancelRecheck();
        cancelRead();
        catalog.close();
        releaseConnection();
        worker.shutdownNow();
        super.onDestroy();
    }
}
