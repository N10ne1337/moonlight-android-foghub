package com.limelight.foghub;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SearchView;
import android.widget.TextView;

import com.limelight.R;
import com.limelight.foghub.FogHubApi.Endpoint;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;

import static com.limelight.foghub.FogHubDisplay.text;

final class FogHubCatalog {
    private enum Page { GAMES, GAME, PCS, GAME_FILTERS, PC_FILTERS }
    private static final int MAX_QUERY = 256;
    private static final int[] GENRES = {0, 4, 6};
    private static final int[] GENRE_BUTTONS = {R.id.foghub_genre_all, R.id.foghub_genre_rpg, R.id.foghub_genre_racing};
    private static final int[] GENRE_LABELS = {R.string.foghub_all_games, R.string.foghub_rpg, R.string.foghub_racing};

    private final FogHubCatalogActivity host;
    private final FogHubArtwork artwork = new FogHubArtwork();
    private final Handler main = new Handler(Looper.getMainLooper());
    private FogHubPcFilter.Regions regions = new FogHubPcFilter.Regions(Endpoint.PCS, 0);
    private FogHubCatalogPages gameRows = new FogHubCatalogPages(), pcRows = new FogHubCatalogPages();
    private FogHubCatalogPages incoming;
    private FogHubPcFilter.Source incomingSource;
    private final LinkedHashSet<Integer> changedPcs = new LinkedHashSet<>();
    private final LinkedHashSet<Integer> refreshingPcs = new LinkedHashSet<>();
    private Page page = Page.GAMES;
    private String query = "", gameName = "", thumbnail = "";
    private int mode, gameId, detailOffset;
    private FogHubPcFilter pcFilter = FogHubPcFilter.NONE, priorFilter;
    private FogHubCatalogPages priorRows;
    private FogHubPcFilter.Source pcSource;
    private FogHubCatalogFilters editor;
    private Bundle filterDraft;
    private ImageButton filterButton;
    private JSONObject game;
    private ListView list;
    private Rows adapter;
    private SearchView search;
    private ScrollView detailScroll;
    private LinearLayout notice;
    private TextView count;
    private Button regionButton;
    private AlertDialog regionDialog;
    private boolean regionOpen, regionOwnsRead, favoritesStale;
    private boolean canLoadMore;
    private Runnable debounce, favoriteLogin;

    FogHubCatalog(FogHubCatalogActivity host) {
        this.host = host;
    }

    void games() {
        leave();
        regionOpen = false;
        clearGame();
        page = Page.GAMES;
        showPage();
    }

    void pcs() {
        leave();
        regionOpen = false;
        changePcGame(0);
        clearGame();
        page = Page.PCS;
        showPage();
    }

    private void changePcGame(int id) {
        if (id == regions.gameId) return;
        resetPcData(regions.endpoint, id, null);
        pcFilter = FogHubPcFilter.NONE;
        filterDraft = null;
    }

    private void resetPcData(Endpoint endpoint, int gameId, String selectedRegionName) {
        regions = new FogHubPcFilter.Regions(endpoint, gameId);
        regions.rememberLabel(pcFilter.region, selectedRegionName);
        pcRows = new FogHubCatalogPages();
        pcSource = null;
        priorRows = null;
        priorFilter = null;
        favoriteLogin = null;
        favoritesStale = false;
    }

    void favoriteAccountChanged() {
        refreshFavorites(null, false);
    }

    void refreshFavorites() {
        if (regions.endpoint != Endpoint.FAVORITE_PCS) return;
        if (pcRows.firstPage == 0 || favoriteLogin != null) refreshFavorites(null, true);
        else {
            favoritesStale = true;
            if (page == Page.PCS && incoming != null) {
                host.cancelRead();
                discardIncoming();
                host.refresh.setBusy(false);
            }
            refreshChangedPc();
        }
    }

    void favoriteSignIn(Runnable signIn) {
        refreshFavorites(signIn, false);
    }

    private void refreshFavorites(Runnable signIn, boolean keepRegionName) {
        if (regions.endpoint != Endpoint.FAVORITE_PCS) return;
        boolean showing = (page == Page.PCS || page == Page.PC_FILTERS) && (list != null || editor != null || notice != null);
        if (showing) leave();
        FogHubCatalogPages previous = pcRows;
        resetPcData(Endpoint.FAVORITE_PCS, regions.gameId, keepRegionName ? regions.label(pcFilter.region) : null);
        pcRows.anchorPage = previous.anchorPage;
        pcRows.anchorRow = previous.anchorRow;
        pcRows.top = previous.top;
        if (!keepRegionName && filterDraft != null) filterDraft.remove("regionName");
        favoriteLogin = signIn;
        if (signIn != null) regionOpen = false;
        if (showing) showPage();
    }

    private void clearGame() {
        gameId = 0;
        gameName = thumbnail = "";
        game = null;
        detailOffset = 0;
    }

    void showCurrent() {
        leave();
        showPage();
    }

    private void showPage() {
        host.refresh.setAction(page == Page.GAMES || page == Page.GAME || page == Page.PCS && favoriteLogin == null
                ? this::manualRefresh : null);
        if (page == Page.PC_FILTERS || page == Page.GAME_FILTERS) {
            editFilters();
            return;
        }
        if (page == Page.GAME) {
            host.catalogPage(R.string.foghub_game_detail, false, true);
            addNotice();
            if (game == null) loadGame(); else showGame(null);
            return;
        }
        boolean games = page == Page.GAMES;
        host.catalogPage(games ? R.string.foghub_games : R.string.foghub_pcs, games || gameId == 0, games || gameId > 0);
        if (games) gameFilters(); else pcFilters();
        addNotice();
        addList();
        host.invalidateOptionsMenu();
    }

    void manualRefresh() {
        if (page == Page.GAME) {
            loadGame();
        } else if (list != null) {
            rememberPosition();
            incoming = rows().freshWindow();
            incomingSource = null;
            if (page == Page.PCS) refreshingPcs.addAll(changedPcs);
            loadPage(incoming.anchorPage);
        }
    }

    void invalidatePc(int pcId) {
        if (pcId <= 0) return;
        changedPcs.add(pcId);
        refreshChangedPc();
    }

    private void refreshChangedPc() {
        if (page != Page.PCS || list == null || regionOpen || favoriteLogin != null ||
                host.refresh.isBusy()) return;
        if (changedPcs.isEmpty()) {
            if (favoritesStale) manualRefresh();
            return;
        }
        int id = changedPcs.iterator().next();
        FogHubCatalogPages.Row row = pcRows.row(id);
        if (row == null) {
            manualRefresh();
            return;
        }
        canLoadMore = false;
        host.refresh.setBusy(true);
        host.read(Endpoint.PC, Collections.singletonMap("id", String.valueOf(id)), result -> {
            JSONObject pc = result.optJSONObject("pc");
            int previous = row.data.optInt("status", -1);
            if (pcRows.updatePcStatus(id, pc)) {
                adapter.notifyDataSetChanged();
                // The detail endpoint cannot confirm favorite/game membership or the provider's new rank.
                if (previous == pc.optInt("status") && regions.endpoint == Endpoint.PCS && gameId == 0 && !pcFilter.active()) {
                    changedPcs.remove(id);
                    showRows(false);
                    return;
                }
            }
            manualRefresh();
        }, error -> manualRefresh());
    }

    private View add(int layout) {
        View view = host.getLayoutInflater().inflate(layout, host.content, false);
        view.setSaveFromParentEnabled(false);
        host.content.addView(view);
        return view;
    }

    private void gameFilters() {
        View filters = add(R.layout.foghub_catalog_game_filters);
        bindFilterButton(filters);
        search = filters.findViewById(R.id.foghub_catalog_search);
        limitSearchInput(search);
        search.setQuery(query, false);
        search.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            @Override public boolean onQueryTextChange(String value) {
                boolean changed = !query.trim().equals(value.trim());
                query = value;
                if (changed) {
                    markFiltered();
                    resetGames(true);
                }
                return true;
            }
            @Override public boolean onQueryTextSubmit(String value) {
                if (debounce != null) {
                    cancelDebounce();
                    loadPage(1);
                }
                hideKeyboard();
                return true;
            }
        });
        RadioGroup group = filters.findViewById(R.id.foghub_genres);
        for (int i = 0; i < GENRES.length; i++) {
            if (GENRES[i] == mode) group.check(GENRE_BUTTONS[i]);
        }
        labelGenres(group);
        group.setOnCheckedChangeListener((g, checked) -> {
            for (int i = 0; i < GENRES.length; i++) {
                if (GENRE_BUTTONS[i] == checked && GENRES[i] != mode) {
                    mode = GENRES[i];
                    labelGenres(g);
                    markFiltered();
                    hideKeyboard();
                    resetGames(false);
                    break;
                }
            }
        });
    }

    private void limitSearchInput(View view) {
        if (view instanceof EditText) {
            EditText field = (EditText) view;
            InputFilter[] filters = Arrays.copyOf(field.getFilters(), field.getFilters().length + 1);
            filters[filters.length - 1] = new InputFilter.LengthFilter(MAX_QUERY);
            field.setFilters(filters);
        } else if (view instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) view;
            for (int i = 0; i < parent.getChildCount(); i++) limitSearchInput(parent.getChildAt(i));
        }
    }

    private void labelGenres(RadioGroup group) {
        RadioButton extra = group.findViewById(R.id.foghub_genre_extra);
        boolean other = mode != 0 && mode != 4 && mode != 6;
        extra.setVisibility(other ? View.VISIBLE : View.GONE);
        if (other) {
            String label = host.getResources().getStringArray(R.array.foghub_game_modes)[mode];
            extra.setText(host.getString(R.string.foghub_filter_selected, label));
            extra.setContentDescription(label);
            group.check(extra.getId());
        }
        for (int i = 0; i < GENRES.length; i++) {
            RadioButton button = group.findViewById(GENRE_BUTTONS[i]);
            String label = host.getString(GENRE_LABELS[i]);
            button.setText(mode == GENRES[i] ? host.getString(R.string.foghub_filter_selected, label) : label);
            button.setContentDescription(label);
        }
    }

    private void hideKeyboard() {
        View focus = host.getCurrentFocus();
        if (focus != null && (editor != null || search != null && search.hasFocus())) {
            InputMethodManager input = (InputMethodManager) host.getSystemService(FogHubCatalogActivity.INPUT_METHOD_SERVICE);
            if (input != null) input.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            focus.clearFocus();
        }
    }

    private void pcFilters() {
        View filters = add(R.layout.foghub_catalog_pc_filters);
        View selected = filters.findViewById(R.id.foghub_selected_game);
        if (gameId > 0) {
            ((TextView) selected.findViewById(R.id.foghub_row_name)).setText(gameName);
            artwork.bind(selected.findViewById(R.id.foghub_art), thumbnail, false);
        } else {
            selected.setVisibility(View.GONE);
        }
        RadioGroup collection = filters.findViewById(R.id.foghub_pc_collection);
        collection.check(regions.endpoint == Endpoint.FAVORITE_PCS ? R.id.foghub_pcs_favorite : R.id.foghub_pcs_all);
        collection.setOnCheckedChangeListener((group, checked) -> {
            Endpoint endpoint = checked == R.id.foghub_pcs_favorite ? Endpoint.FAVORITE_PCS : Endpoint.PCS;
            if (regions.endpoint == endpoint) return;
            host.cancelRead();
            discardIncoming();
            resetPcData(endpoint, gameId, regions.label(pcFilter.region));
            host.refresh.setAction(this::manualRefresh);
            updatePcFilter();
            host.invalidateOptionsMenu();
            bindAdapter();
            loadPage(1);
        });
        count = filters.findViewById(R.id.foghub_count);
        regionButton = filters.findViewById(R.id.foghub_region_filter);
        regionButton.setOnClickListener(v -> chooseRegion());
        updatePcFilter();
    }

    private void updatePcFilter() {
        if (regionButton == null) return;
        regionButton.setEnabled(favoriteLogin == null);
        regionButton.setText(regionLabel(pcFilter.region));
        count.setVisibility(pcRows.total < 0 ? View.GONE : View.VISIBLE);
        if (pcRows.total >= 0) {
            count.setText(host.getResources().getQuantityString(R.plurals.foghub_pc_count, pcRows.total, pcRows.total));
        }
    }

    private String regionLabel(int id) {
        if (id == 0) return host.getString(R.string.foghub_all_regions);
        String name = regions.label(id);
        return name == null ? host.getString(R.string.foghub_region_number, id) : name;
    }

    private void chooseRegion() {
        if (regionDialog != null) return;
        if (page == Page.PCS && host.refresh.isBusy()) {
            host.cancelRead();
            discardIncoming();
            canLoadMore = false;
            regionOwnsRead = true;
        }
        host.refresh.setBusy(true);
        regionOpen = true;
        loadRegions();
    }

    private AlertDialog.Builder regionPicker() {
        return new AlertDialog.Builder(host).setTitle(R.string.foghub_catalog_region)
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> closeRegion(dialog))
                .setOnCancelListener(this::closeRegion);
    }

    private void loadRegions() {
        FogHubCatalogPages.Query request = regions.query(SystemClock.elapsedRealtime());
        if (request == null) {
            showRegionChoices();
            return;
        }
        // The catalog has one cancellable reader. Suspend list pagination while the picker uses it.
        regionOwnsRead = true;
        canLoadMore = false;
        String message = host.getString(R.string.foghub_catalog_regions_loading, request.parameters.get("page"));
        if (regionDialog == null) {
            regionDialog = regionPicker().setMessage(message).setPositiveButton(R.string.foghub_retry, null).show();
            regionDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> loadRegions());
        } else regionDialog.setMessage(message);
        regionDialog.getButton(AlertDialog.BUTTON_POSITIVE).setVisibility(View.GONE);
        host.read(request.endpoint, request.parameters, result -> {
            if (regions.add(result, SystemClock.elapsedRealtime())) loadRegions();
            else regionError(host.getString(R.string.foghub_invalid_response));
        }, this::regionError);
    }

    private void regionError(String message) {
        regionDialog.setMessage(message);
        regionDialog.getButton(AlertDialog.BUTTON_POSITIVE).setVisibility(View.VISIBLE);
    }

    private void showRegionChoices() {
        dismissRegionDialog();
        int selected = editor == null ? pcFilter.region : editor.selectedRegion();
        ArrayList<Integer> ids = regions.ids(selected);
        String[] labels = new String[ids.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = regionLabel(ids.get(i));
        regionDialog = regionPicker()
                .setSingleChoiceItems(labels, ids.indexOf(selected), (dialog, which) -> {
                    if (dialog != regionDialog) return;
                    int region = ids.get(which);
                    if (editor != null) editor.selectRegion(region, labels[which]);
                    else if (pcFilter.region != region) {
                        regionOpen = false;
                        applyPc(new FogHubPcFilter(region, pcFilter.maxPing, pcFilter.maxPrice,
                                pcFilter.minRating, pcFilter.order));
                        return;
                    }
                    closeRegion(dialog);
                }).show();
    }

    private void dismissRegionDialog() {
        if (regionDialog != null) regionDialog.dismiss();
        regionDialog = null;
    }

    private void closeRegion(DialogInterface dialog) {
        if (dialog != regionDialog) return;
        regionOpen = false;
        dismissRegionDialog();
        if (regionOwnsRead) {
            regionOwnsRead = false;
            if (page == Page.PCS) showCurrent();
            else host.cancelRead();
        } else host.refresh.setBusy(false);
    }

    private void bindFilterButton(View filters) {
        filterButton = filters.findViewById(R.id.foghub_open_filters);
        markFiltered();
        filterButton.setOnClickListener(v -> openFilters());
    }

    void addPcMenu(Menu menu) {
        if (page != Page.PCS || list == null || favoriteLogin != null) return;
        MenuItem item = menu.add(Menu.NONE, R.id.foghub_open_filters, Menu.NONE,
                pcFilter.active() ? R.string.foghub_catalog_filter_active : R.string.foghub_filters);
        item.setIcon(R.drawable.ic_foghub_filters);
        if (pcFilter.active()) item.getIcon().mutate().setTint(FogHubDisplay.accent(host));
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        item.setOnMenuItemClickListener(it -> { openFilters(); return true; });
    }

    private void openFilters() {
        leave();
        regionOpen = false;
        page = page == Page.GAMES ? Page.GAME_FILTERS : Page.PC_FILTERS;
        filterDraft = null;
        showPage();
    }

    private void markFiltered() {
        boolean active = mode != 0 || !query.trim().isEmpty();
        if (active) filterButton.setColorFilter(FogHubDisplay.accent(host));
        else filterButton.clearColorFilter();
        filterButton.setContentDescription(host.getString(active ? R.string.foghub_catalog_filter_active : R.string.foghub_filters));
    }

    private void editFilters() {
        boolean games = page == Page.GAME_FILTERS;
        host.catalogPage(games ? R.string.foghub_catalog_game_filters : R.string.foghub_catalog_pc_filters, false, games);
        if (!games && favoriteLogin != null) {
            addNotice();
            showFavoriteSignIn();
            return;
        }
        editor = new FogHubCatalogFilters(host, add(R.layout.foghub_catalog_filters_form));
        Bundle draft = filterDraft == null ? Bundle.EMPTY : filterDraft;
        if (games) {
            editor.games(query, mode, draft, MAX_QUERY, this::applyGames);
        } else {
            editor.computers(pcFilter, regionLabel(draft.getInt("region", pcFilter.region)),
                    draft, this::chooseRegion, this::applyPc);
            if (regionOpen) chooseRegion();
        }
    }

    private void applyGames(String name, int collection) {
        leave();
        if (!query.equals(name) || mode != collection) gameRows = new FogHubCatalogPages();
        query = name;
        mode = collection;
        filterDraft = null;
        page = Page.GAMES;
        showPage();
    }

    private void applyPc(FogHubPcFilter selected) {
        leave();
        if (selected.region != pcFilter.region || !selected.needsAll()
                || pcSource != null && selected.order == FogHubPcFilter.Order.FOGHUB && !pcSource.providerOrder) {
            pcSource = null;
        }
        else if (pcSource == null && !pcFilter.needsAll() && pcRows.containsAll()) {
            pcSource = FogHubPcFilter.Source.from(pcRows);
        }
        priorFilter = selected.needsAll() ? pcFilter : null;
        priorRows = selected.needsAll() ? pcRows : null;
        pcFilter = selected;
        pcRows = new FogHubCatalogPages();
        filterDraft = null;
        page = Page.PCS;
        showPage();
    }

    private void addNotice() {
        notice = new LinearLayout(host);
        notice.setOrientation(LinearLayout.VERTICAL);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(host.dp(16), host.dp(8), host.dp(16), host.dp(8));
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        notice.setVisibility(View.GONE);
        host.content.addView(notice, -1, -2);
    }

    private void status(String message, Runnable retry) {
        notice.removeAllViews();
        notice.setVisibility(message == null ? View.GONE : View.VISIBLE);
        if (message == null) return;
        TextView label = new TextView(host);
        label.setGravity(Gravity.CENTER);
        label.setText(message);
        notice.addView(label, -1, -2);
        if (retry != null) noticeButton(R.string.foghub_retry, retry);
    }

    private void noticeButton(int title, Runnable action) {
        Button button = new Button(host, null, android.R.attr.borderlessButtonStyle);
        button.setText(title);
        button.setAllCaps(false);
        button.setOnClickListener(v -> action.run());
        notice.addView(button, -2, -2);
    }

    private void showFavoriteSignIn() {
        status(host.getString(R.string.foghub_catalog_favorites_guest), null);
        noticeButton(R.string.foghub_catalog_favorite_sign_in, favoriteLogin);
    }

    private void loading() {
        notice.removeAllViews();
        notice.setVisibility(View.VISIBLE);
        notice.addView(new ProgressBar(host), host.dp(28), host.dp(28));
    }

    private FogHubCatalogPages rows() {
        return page == Page.GAMES ? gameRows : pcRows;
    }

    private void addList() {
        list = new ListView(host);
        // A remote has no ripple: every row needs a visible focus ring of its own.
        // The themed list divider draws as a bright rule across the whole row, which on a TV
        // reads as rows overlapping, so the rows separate by their own spacing instead.
        list.setSelector(FogHubTv.card(host, 0));
        list.setDrawSelectorOnTop(false);
        list.setDivider(new ColorDrawable(0x22FFFFFF));
        list.setDividerHeight(FogHubTv.dp(host, 1));
        if (FogHubTv.isTv(host)) {
            list.setPadding(host.dp(8), host.dp(4), host.dp(8), host.dp(4));
        }
        host.content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setRecyclerListener(view -> {
            RowViews row = (RowViews) view.getTag();
            if (row != null && row.art != null) artwork.cancel(row.art);
        });
        if (page == Page.PCS) {
            list.setItemsCanFocus(true);
        } else {
            list.setOnItemClickListener((parent, view, position, id) -> {
                if (position < 0 || position >= adapter.getCount()) return;
                FogHubCatalogPages.Row selected = adapter.getItem(position);
                if (selected.id != id) return;
                leave();
                gameId = selected.id;
                gameName = name(selected.data, true);
                thumbnail = FogHubArtwork.url(selected.data, false);
                game = null;
                detailOffset = 0;
                page = Page.GAME;
                showPage();
            });
        }
        bindAdapter();
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) {}
            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                if (!canLoadMore || visible == 0 || total == 0) return;
                FogHubCatalogPages data = rows();
                if (first < 3 && data.firstPage > 1) loadPage(data.firstPage - 1);
                else if (first + visible >= total - 3 && data.nextPage() > 0) loadPage(data.nextPage());
            }
        });
        if (page == Page.PCS && favoriteLogin != null) {
            showFavoriteSignIn();
        } else if (page == Page.PCS && regionOpen) {
            regionOwnsRead = true;
            chooseRegion();
        } else if (rows().firstPage == 0) loadPage(rows().nextPage());
        else {
            showRows(true);
            if (page == Page.PCS && pcRows.verifyingPcs()) loadPage(pcRows.nextPage());
        }
    }

    private void bindAdapter() {
        canLoadMore = false;
        adapter = new Rows(rows(), page == Page.GAMES);
        list.setAdapter(adapter);
    }

    private void resetGames(boolean delay) {
        cancelDebounce();
        host.cancelRead();
        discardIncoming();
        host.refresh.setAction(this::manualRefresh);
        host.refresh.setBusy(true);
        artwork.cancelAll();
        gameRows = new FogHubCatalogPages();
        bindAdapter();
        status(null, null);
        if (delay) {
            debounce = () -> {
                debounce = null;
                loadPage(1);
            };
            main.postDelayed(debounce, 300);
        } else loadPage(1);
    }

    private void cancelDebounce() {
        if (debounce != null) {
            main.removeCallbacks(debounce);
            debounce = null;
        }
    }

    private void loadPage(int number) {
        canLoadMore = false;
        host.refresh.setBusy(true);
        if (page == Page.PCS && pcFilter.needsAll()) {
            loadSelection();
            return;
        }
        FogHubCatalogPages data = incoming == null ? rows() : incoming;
        FogHubCatalogPages.Query request = page == Page.GAMES
                ? FogHubCatalogPages.games(query, mode, number) : data.pcQuery(pcFilter, regions, number);
        if (request == null) {
            discardIncoming();
            host.refresh.setAction(null);
            status(host.getString(R.string.foghub_search_minimum), null);
            return;
        }
        boolean verifying = data.verifyingPcs();
        if (incoming != null) {
            if (rows().firstPage == 0 || !rows().rows.isEmpty()) status(null, null);
        }
        else if (verifying) status(host.getString(R.string.foghub_catalog_rows_loading, data.nextPage()), null);
        else if (data.rows.isEmpty()) loading();
        else status(null, null);
        host.read(request.endpoint, request.parameters, result -> {
            int oldFirst = data.firstPage;
            if (oldFirst > 0 || incoming != null) rememberPosition();
            if (page == Page.PCS) {
                if (!data.addPcs(number, result)) {
                    readError(host.getString(R.string.foghub_invalid_response), () -> loadPage(number));
                    return;
                }
            } else data.add(number, result);
            if (data.firstPage == 0 || data.verifyingPcs() && (verifying || incoming != null)) {
                loadPage(data.nextPage());
                return;
            }
            boolean replaced = commitIncoming();
            if (page == Page.PCS) {
                rememberRegions(result);
                updatePcFilter();
            }
            adapter.notifyDataSetChanged();
            showRows(replaced || verifying || oldFirst != data.firstPage);
            if (data.verifyingPcs()) loadPage(data.nextPage());
        }, error -> readError(error, () -> loadPage(number)));
    }

    private boolean commitIncoming() {
        if (incoming == null) return false;
        incoming.keepVisibleId(rows());
        if (page == Page.GAMES) gameRows = incoming;
        else {
            pcRows = incoming;
            pcSource = incomingSource;
            favoritesStale = false;
            changedPcs.removeAll(refreshingPcs);
        }
        discardIncoming();
        bindAdapter();
        return true;
    }

    private void discardIncoming() {
        incoming = null;
        incomingSource = null;
        refreshingPcs.clear();
    }

    private void readError(String error, Runnable retry) {
        boolean refreshing = incoming != null;
        discardIncoming();
        host.refresh.setBusy(false);
        status(error, refreshing ? host.refresh::start : retry);
    }

    private void rememberRegions(JSONObject result) {
        JSONArray items = result.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject pc = items.optJSONObject(i);
            if (pc != null) regions.rememberLabel(pc.optInt("region"), text(pc, "region_name"));
        }
        regions.onPcPage(pcFilter, pcRows, pcSource, SystemClock.elapsedRealtime());
    }

    private void loadSelection() {
        host.refresh.setBusy(true);
        boolean replacing = incoming != null;
        boolean providerOrder = pcFilter.order == FogHubPcFilter.Order.FOGHUB;
        if (replacing && incomingSource == null) incomingSource = new FogHubPcFilter.Source(providerOrder);
        if (!replacing && pcSource == null) pcSource = new FogHubPcFilter.Source(providerOrder);
        FogHubPcFilter.Source source = replacing ? incomingSource : pcSource;
        if (source.next == 0) {
            FogHubPcFilter filter = pcFilter;
            if (!replacing) loading();
            host.compute(regions.endpoint, () -> source.select(filter), result -> {
                rememberPosition();
                (replacing ? incoming : pcRows).filtered(result);
                commitIncoming();
                regions.onPcPage(pcFilter, pcRows, source, SystemClock.elapsedRealtime());
                priorRows = null;
                priorFilter = null;
                updatePcFilter();
                adapter.notifyDataSetChanged();
                showRows(true);
            });
            return;
        }
        if (replacing) status(null, null);
        else {
            status(host.getString(R.string.foghub_catalog_rows_loading, source.next), null);
            noticeButton(android.R.string.cancel, this::cancelSelection);
        }
        FogHubCatalogPages.Query request = source.query(pcFilter, regions);
        host.read(request.endpoint, request.parameters, result -> {
            if (!source.add(result)) {
                if (!replacing) pcSource = null;
                selectionError(host.getString(R.string.foghub_invalid_response));
                return;
            }
            if (!replacing) rememberRegions(result);
            loadSelection();
        }, this::selectionError);
    }

    private void selectionError(String error) {
        boolean replacing = incoming != null;
        readError(error, this::loadSelection);
        if (!replacing) noticeButton(android.R.string.cancel, this::cancelSelection);
    }

    private void cancelSelection() {
        leave();
        pcSource = null;
        pcFilter = priorFilter == null ? FogHubPcFilter.NONE : priorFilter;
        pcRows = priorRows == null ? new FogHubCatalogPages() : priorRows;
        priorFilter = null;
        priorRows = null;
        showPage();
    }

    private void showRows(boolean restorePosition) {
        FogHubCatalogPages data = rows();
        int emptyMessage = page == Page.GAMES ? R.string.foghub_games_empty : regions.endpoint == Endpoint.FAVORITE_PCS
                ? R.string.foghub_catalog_favorites_empty : R.string.foghub_pcs_empty;
        status(data.rows.isEmpty() ? host.getString(emptyMessage) : null, null);
        if (data.rows.isEmpty()) {
            if (page == Page.PCS && pcFilter.active()) noticeButton(R.string.foghub_filter_reset, () -> applyPc(FogHubPcFilter.NONE));
            if (page == Page.GAMES && (mode != 0 || !query.trim().isEmpty())) {
                noticeButton(R.string.foghub_filter_reset, () -> applyGames("", 0));
            }
        }
        if (restorePosition && !data.rows.isEmpty()) list.setSelectionFromTop(data.anchorIndex(), data.top);
        canLoadMore = !data.verifyingPcs();
        host.refresh.setBusy(!canLoadMore);
        if (canLoadMore) refreshChangedPc();
    }

    private void loadGame() {
        host.refresh.setBusy(true);
        if (detailScroll == null && !host.refresh.isRefreshing()) loading();
        else status(null, null);
        host.read(FogHubApi.Endpoint.GAME, Collections.singletonMap("id", String.valueOf(gameId)), result -> {
            JSONObject selected = result.optJSONObject("game");
            if (selected == null || selected.optInt("id") != gameId) {
                readError(host.getString(R.string.foghub_invalid_response), host.refresh::start);
                return;
            }
            if (detailScroll != null) {
                rememberPosition();
                artwork.cancelAll();
                host.content.removeAllViews();
                addNotice();
            }
            game = selected;
            gameName = name(game, true);
            thumbnail = FogHubArtwork.url(game, false);
            showGame(null);
            host.refresh.setBusy(false);
        }, error -> readError(error, host.refresh::start));
    }

    void configurationChanged() {
        if (detailScroll == null || !detailScroll.isShown()) return;
        detailOffset = detailScroll.getScrollY();
        ImageView art = host.content.findViewById(R.id.foghub_art);
        host.content.removeAllViews();
        addNotice();
        showGame(art);
    }

    private void showGame(ImageView retainedArt) {
        status(null, null);
        View detail = add(R.layout.foghub_catalog_game_detail);
        ImageView art = detail.findViewById(R.id.foghub_art);
        String url = FogHubArtwork.url(game, true);
        if (url.isEmpty()) art.setVisibility(View.GONE);
        else if (retainedArt != null) artwork.transfer(retainedArt, art);
        else artwork.bind(art, url, true);
        ((TextView) detail.findViewById(R.id.foghub_detail_name)).setText(gameName);
        LinearLayout labels = detail.findViewById(R.id.foghub_detail_tags);
        JSONArray tags = game.optJSONArray("tags");
        for (int i = 0; tags != null && i < tags.length(); i++) {
            String tag = tagName(tags, i);
            if (tag.isEmpty()) continue;
            TextView pill = new TextView(host);
            pill.setText(tag);
            pill.setPadding(host.dp(9), host.dp(4), host.dp(9), host.dp(4));
            pill.setBackgroundResource(R.drawable.foghub_art_background);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -2);
            size.setMarginEnd(host.dp(6));
            labels.addView(pill, size);
        }
        detail.findViewById(R.id.foghub_tags_scroll).setVisibility(labels.getChildCount() == 0 ? View.GONE : View.VISIBLE);
        setOptional(detail.findViewById(R.id.foghub_detail_pc_count), gameCount(game));
        setOptional(detail.findViewById(R.id.foghub_description), text(game, "description"));
        Button find = detail.findViewById(R.id.foghub_find_computers);
        FogHubDisplay.primary(find);
        find.setOnClickListener(v -> {
            leave();
            changePcGame(gameId);
            page = Page.PCS;
            showPage();
        });
        detailScroll = detail.findViewById(R.id.foghub_game_scroll);
        ScrollView scroll = detailScroll;
        if (detailOffset != 0) scroll.post(() -> scroll.scrollTo(0, detailOffset));
    }

    private String name(JSONObject item, boolean isGame) {
        String name = text(item, "name");
        return name.isEmpty() ? host.getString(isGame ? R.string.foghub_game_number : R.string.foghub_pc_number,
                item.optInt("id")) : name;
    }

    private String gameCount(JSONObject item) {
        int n = FogHubCatalogPages.gamePcCount(item);
        if (n < 0) return "";
        return n == 0 ? host.getString(R.string.foghub_catalog_game_pc_empty)
                : host.getResources().getQuantityString(R.plurals.foghub_game_pc_count, n, n);
    }

    private static String tagName(JSONArray tags, int index) {
        Object tag = tags.opt(index);
        if (tag instanceof String) return ((String) tag).trim();
        return tag instanceof JSONObject ? text((JSONObject) tag, "name") : "";
    }

    private static void setOptional(TextView view, String value) {
        view.setText(value);
        view.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static final class RowViews {
        final ImageView art;
        final TextView name, details, metrics, rate;
        final View open, more;

        RowViews(View view) {
            art = view.findViewById(R.id.foghub_art);
            name = view.findViewById(R.id.foghub_row_name);
            details = view.findViewById(R.id.foghub_row_details);
            metrics = view.findViewById(R.id.foghub_row_metrics);
            rate = view.findViewById(R.id.foghub_row_rate);
            open = view.findViewById(R.id.foghub_pc_open);
            more = view.findViewById(R.id.foghub_pc_more);
        }
    }

    private final class Rows extends BaseAdapter {
        final FogHubCatalogPages data;
        final boolean games;

        Rows(FogHubCatalogPages data, boolean games) {
            this.data = data;
            this.games = games;
        }

        @Override public int getCount() { return data.rows.size(); }
        @Override public FogHubCatalogPages.Row getItem(int position) { return data.rows.get(position); }
        @Override public long getItemId(int position) { return getItem(position).id; }
        @Override public boolean hasStableIds() { return true; }

        @Override public View getView(int position, View view, ViewGroup parent) {
            if (view == null) {
                view = host.getLayoutInflater().inflate(games ? R.layout.foghub_catalog_game_row
                        : R.layout.foghub_catalog_pc_row, parent, false);
                view.setTag(new RowViews(view));
            }
            RowViews row = (RowViews) view.getTag();
            FogHubCatalogPages.Row selected = getItem(position);
            JSONObject item = selected.data;
            if (games) {
                row.name.setText(name(item, true));
                JSONArray tags = item.optJSONArray("tags");
                String subtitle = "";
                for (int i = 0; tags != null && i < tags.length() && subtitle.isEmpty(); i++) {
                    subtitle = tagName(tags, i);
                }
                setOptional(row.details, subtitle);
                setOptional(row.metrics, gameCount(item));
                artwork.bind(row.art, FogHubArtwork.url(item, false), false);
            } else {
                // Rows can take focus individually (open + favourite buttons), so each control
                // paints its own highlight.
                row.open.setBackground(FogHubTv.card(host, 0));
                if (FogHubTv.isTv(host)) row.more.setBackground(FogHubTv.card(host, 0));
                int state = item.optInt("status");
                String status = text(item, "status_text");
                String pcName = name(item, false);
                int pcId = selected.id;
                row.open.setOnClickListener(v -> host.playInfo(pcId, gameId));
                row.more.setContentDescription(host.getString(R.string.foghub_catalog_pc_favorite_actions, pcName));
                row.more.setOnClickListener(v -> host.openFavorite(pcId, pcName));
                SpannableString title = new SpannableString("●  " + pcName);
                int color = state == 1 ? FogHubDisplay.accent(host) : state == 5 ? 0xFFFFC16B : Color.GRAY;
                title.setSpan(new ForegroundColorSpan(color), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                row.name.setText(title);
                row.name.setContentDescription(status.isEmpty() ? pcName : pcName + ", " + status);
                setOptional(row.details, FogHubDisplay.details(status, FogHubDisplay.pcDetails(item)));
                String ping = FogHubDisplay.ping(host, item);
                String rating = FogHubDisplay.rating(host, item, "rating_total");
                String missing = host.getString(R.string.foghub_value_unknown);
                String shownPing = ping == null ? missing : ping;
                String shownRating = rating == null ? missing : rating;
                row.metrics.setText(shownPing + "   ·   " + host.getString(R.string.foghub_catalog_star, shownRating));
                row.metrics.setContentDescription(host.getString(R.string.foghub_catalog_pc_metrics_description, shownPing, shownRating));
                long price = FogHubPcFilter.price(item);
                setOptional(row.rate, price < 0 ? "" : FogHubDisplay.rate(host, price));
            }
            return view;
        }
    }

    boolean back() {
        if (regionOpen) {
            if (page == Page.PCS && !canLoadMore) regionOwnsRead = true;
            closeRegion(regionDialog);
            return true;
        }
        if (page == Page.GAME_FILTERS || page == Page.PC_FILTERS) {
            leave();
            filterDraft = null;
            page = page == Page.GAME_FILTERS ? Page.GAMES : Page.PCS;
            showPage();
            return true;
        }
        if (page == Page.PCS && gameId > 0) {
            leave();
            page = Page.GAME;
            showPage();
            return true;
        }
        if (page == Page.GAME) {
            games();
            return true;
        }
        return false;
    }

    private void rememberPosition() {
        if (list != null && list.getChildCount() > 0) {
            rows().remember(list.getFirstVisiblePosition(), list.getChildAt(0).getTop() - list.getPaddingTop());
        }
        if (detailScroll != null) detailOffset = detailScroll.getScrollY();
    }

    void leave() {
        host.invalidateOptionsMenu();
        rememberPosition();
        discardIncoming();
        host.refresh.setAction(null);
        canLoadMore = false;
        cancelDebounce();
        host.cancelRead();
        dismissRegionDialog();
        regionOwnsRead = false;
        if (list != null) {
            list.setOnScrollListener(null);
            list.setOnItemClickListener(null);
            list.setAdapter(null);
        }
        if (search != null) search.setOnQueryTextListener(null);
        hideKeyboard();
        if (editor != null) filterDraft = editor.save();
        editor = null;
        filterButton = null;
        artwork.cancelAll();
        list = null;
        adapter = null;
        search = null;
        notice = null;
        regionButton = null;
        count = null;
        detailScroll = null;
    }

    void close() {
        leave();
        artwork.close();
    }

    void save(Bundle out) {
        rememberPosition();
        out.putString("page", page.name());
        out.putString("query", boundedText(query, MAX_QUERY));
        out.putInt("mode", mode);
        out.putInt("gameId", gameId);
        out.putString("gameName", boundedText(gameName, 256));
        if (thumbnail.length() <= 4096) out.putString("thumbnail", thumbnail);
        out.putInt("detailOffset", detailOffset);
        out.putInt("pcScope", regions.gameId);
        boolean favorites = regions.endpoint == Endpoint.FAVORITE_PCS;
        out.putBoolean("favoritePcs", favorites);
        out.putBoolean("regionOpen", regionOpen);
        out.putInt("region", pcFilter.region);
        String regionName = regions.label(pcFilter.region);
        if (!favorites && regionName != null) out.putString("regionName", boundedText(regionName, 96));
        out.putInt("maxPing", pcFilter.maxPing);
        out.putLong("maxPrice", pcFilter.maxPrice);
        out.putDouble("minRating", pcFilter.minRating);
        out.putInt("order", pcFilter.order.ordinal());
        Bundle draft = editor != null ? editor.save() : filterDraft;
        if (favorites && draft != null) {
            draft = new Bundle(draft);
            draft.remove("regionName");
        }
        out.putBundle("filterDraft", draft);
        out.putIntArray("gamesAnchor", new int[]{gameRows.anchorPage, gameRows.anchorRow, gameRows.top});
        out.putIntArray("pcsAnchor", new int[]{pcRows.anchorPage, pcRows.anchorRow, pcRows.top});
    }

    private static String boundedText(String value, int limit) {
        if (value.length() <= limit) return value;
        return value.substring(0, Character.isHighSurrogate(value.charAt(limit - 1)) ? limit - 1 : limit);
    }

    void restore(Bundle state, boolean show) {
        page = Page.valueOf(state.getString("page", Page.GAMES.name()));
        query = boundedText(state.getString("query", ""), MAX_QUERY);
        mode = state.getInt("mode");
        if (mode < 0 || mode >= host.getResources().getStringArray(R.array.foghub_game_modes).length) mode = 0;
        gameId = state.getInt("gameId");
        gameName = state.getString("gameName", "");
        thumbnail = state.getString("thumbnail", "");
        detailOffset = state.getInt("detailOffset");
        regions = new FogHubPcFilter.Regions(state.getBoolean("favoritePcs") ? Endpoint.FAVORITE_PCS : Endpoint.PCS,
                state.getInt("pcScope", gameId));
        regionOpen = state.getBoolean("regionOpen") && (page == Page.PCS || page == Page.PC_FILTERS);
        int region = state.getInt("region");
        regions.rememberLabel(region, state.getString("regionName"));
        pcFilter = new FogHubPcFilter(region, state.getInt("maxPing", -1), state.getLong("maxPrice", -1),
                state.getDouble("minRating", -1), FogHubPcFilter.Order.values()[state.getInt("order")]);
        filterDraft = state.getBundle("filterDraft");
        if (filterDraft != null && filterDraft.getInt("region") > 0) {
            regions.rememberLabel(filterDraft.getInt("region"), filterDraft.getString("regionName"));
        }
        restoreAnchor(gameRows, state.getIntArray("gamesAnchor"));
        restoreAnchor(pcRows, state.getIntArray("pcsAnchor"));
        if (show) showPage();
    }

    private static void restoreAnchor(FogHubCatalogPages rows, int[] anchor) {
        if (anchor != null && anchor.length == 3) {
            rows.anchorPage = Math.max(1, anchor[0]);
            rows.anchorRow = Math.max(0, anchor[1]);
            rows.top = anchor[2];
        }
    }
}
