package com.limelight.foghub;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.ColorDrawable;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RatingBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import com.limelight.R;
import com.limelight.foghub.FogHubApi.ApiException;
import com.limelight.foghub.FogHubApi.Endpoint;
import com.limelight.foghub.FogHubHistory.Filters;
import com.limelight.utils.UiHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.text.Collator;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import okhttp3.Call;

import static com.limelight.foghub.FogHubDisplay.text;
import static com.limelight.foghub.FogHubHistory.ACTIVE;
import static com.limelight.foghub.FogHubHistory.CLOSED;

public final class FogHubSessionsActivity extends Activity {
    static final int SIGN_IN_REQUIRED = RESULT_FIRST_USER;
    static final String SESSION_REVISION = "foghub.sessionRevision";
    static final String CLOSED_SESSION = "foghub.closedSession";
    private static final String CLOSE_TARGET = "foghub.closeTarget";
    private static final int OPEN_PC = 1;
    private enum Screen { HISTORY, FILTERS, DETAIL, REVIEW }

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private FogHubHistory.Choices choices = new FogHubHistory.Choices();
    private Boolean pickingPc;
    private volatile Call currentCall;
    private volatile int generation;
    private FogHubSession credentials;
    private Runnable stopObserving;
    private AlertDialog closeDialog, nameDialog;
    private String owner, token;
    private Screen screen = Screen.HISTORY;
    private Filters filters = new Filters(), editing;
    private int page = 1, firstRow, firstOffset, pcId;
    private long sessionId;
    private JSONObject selected, historyPage, selectedRow;
    private LinearLayout root, content;
    private FogHubRefresh refreshView;
    private TextView notice;
    private ProgressBar progress;
    private ListView historyList;
    private FogHubHistory.ReviewDraft reviewDraft = new FogHubHistory.ReviewDraft();
    // Persist only the kind of write to reconcile. A restored Activity always issues a GET.
    private Endpoint pendingWrite;
    private boolean writing;
    private boolean started, openingPc, promptClose;
    private final LinkedHashSet<Integer> changedPcs = new LinkedHashSet<>();
    private RatingBar stars;
    private TextView ratingLabel;
    private EditText comment;
    private Button save;

    static Intent forClose(Context context, int pcId, long sessionId, String ownerRevision) {
        return new Intent(context, FogHubSessionsActivity.class).putExtra(CLOSE_TARGET, sessionId)
                .putExtra("pc", pcId).putExtra(SESSION_REVISION, ownerRevision);
    }

    private boolean closeOnly() { return getIntent().hasExtra(CLOSE_TARGET); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        UiHelper.setLocale(this);
        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
        credentials = new FogHubSession(this);
        owner = closeOnly() ? getIntent().getStringExtra(SESSION_REVISION) : credentials.revision();
        root = column();
        root.setFitsSystemWindows(true);
        root.setFocusableInTouchMode(true);
        root.setSaveFromParentEnabled(false);
        setContentView(root);
        int background = FogHubTv.background(this);
        root.setBackgroundColor(background);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(background));
        getWindow().setFormat(android.graphics.PixelFormat.OPAQUE);
        refreshView = FogHubRefresh.wrap(root);
        if (state != null && owner != null && owner.equals(state.getString(SESSION_REVISION))) {
            screen = Screen.valueOf(state.getString("screen", Screen.HISTORY.name()));
            filters = readFilters(state.getBundle("filters"));
            editing = readFilters(state.getBundle("editing"));
            page = state.getInt("page", 1);
            firstRow = state.getInt("row");
            firstOffset = state.getInt("offset");
            sessionId = state.getLong("session");
            pcId = state.getInt("pc");
            openingPc = state.getBoolean("openingPc");
            FogHubActivity.collectChangedPcs(changedPcs, state.getIntArray(FogHubActivity.CHANGED_PCS));
            if (!changedPcs.isEmpty()) setResult(RESULT_OK, FogHubActivity.withChangedPcs(new Intent(), changedPcs));
            else if (state.getBoolean("refreshProfile")) accountChanged();
            if (state.getInt("rating", -1) >= 0) {
                reviewDraft.rating.saved = state.containsKey("savedRating") ? state.getInt("savedRating") : null;
                reviewDraft.rating.value = state.getInt("rating");
                reviewDraft.rating.conflict = state.getBoolean("ratingConflict");
                if (state.containsKey("comment")) {
                    reviewDraft.comment.saved = state.getString("savedComment");
                    reviewDraft.comment.value = state.getString("comment");
                    reviewDraft.comment.conflict = state.getBoolean("commentConflict");
                }
            }
            String pending = state.getString("pending");
            if (pending != null) pendingWrite = Endpoint.valueOf(pending);
            if (state.containsKey("pickingPc")) pickingPc = state.getBoolean("pickingPc");
            if (getLastNonConfigurationInstance() instanceof FogHubHistory.Choices retained) choices = retained;
            else {
                restoreChoices(state.getBundle("pcNames"), choices.computers);
                restoreChoices(state.getBundle("gameNames"), choices.games);
            }
        }
        if (closeOnly()) {
            screen = Screen.DETAIL;
            sessionId = getIntent().getLongExtra(CLOSE_TARGET, 0);
            pcId = getIntent().getIntExtra("pc", 0);
            promptClose = state == null || state.getBoolean("promptClose", true);
            if (sessionId <= 0 || pcId <= 0 || owner == null) finish();
        }
    }

    @Override protected void onStart() {
        super.onStart();
        if (isFinishing()) return;
        started = true;
        stopObserving = credentials.observeRevision(this::sameOwner);
        if (!sameOwner()) return;
        switch (screen) {
            case HISTORY -> {
                if (historyPage == null) loadHistory();
                else readHistory(page);
            }
            case FILTERS -> showFilters();
            case DETAIL, REVIEW -> loadDetail(null, selected != null && pendingWrite == null && !closeOnly());
        }
    }

    private boolean sameOwner() {
        String current = credentials.revision();
        if (current != null && current.equals(owner)) return true;
        endAccount(current == null);
        return false;
    }

    private void endAccount(boolean signIn) {
        cancel();
        root.removeAllViews();
        String current = credentials.revision();
        boolean expired = signIn && (current == null || current.equals(owner));
        setResult(expired ? SIGN_IN_REQUIRED : RESULT_OK, new Intent().putExtra(SESSION_REVISION, owner));
        finish();
    }

    private void page(Screen next, int title) {
        cancel();
        screen = next;
        setTitle(title);
        invalidateOptionsMenu();
        root.removeAllViews();
        historyList = null;
        stars = null;
        comment = null;
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        root.addView(progress, -1, dp(3));
        notice = new TextView(this);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        notice.setPadding(dp(18), dp(10), dp(18), dp(6));
        notice.setVisibility(View.GONE);
        root.addView(notice, -1, -2);
        content = column();
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        refreshView.setAction(next != Screen.FILTERS && pendingWrite == null ? this::refreshCurrent : null);
    }

    private void refreshCurrent() {
        switch (screen) {
            case HISTORY -> readHistory(page);
            case DETAIL -> loadDetail(null, true);
            case REVIEW -> {
                if (FogHubHistory.isSession(selected, sessionId, pcId)) loadReview(false, true);
                else loadDetail(null, true);
            }
            default -> refreshView.setBusy(false);
        }
    }

    private void request(Endpoint endpoint, Map<String, String> query, JSONObject body,
                         Consumer<JSONObject> success, Consumer<IOException> error) {
        if (!sameOwner()) return;
        int request = ++generation;
        writing = body != null;
        refreshView.setBusy(true);
        progress.setVisibility(refreshView.isRefreshing() ? View.GONE : View.VISIBLE);
        io.execute(() -> {
            Call call = null;
            try {
                if (!owner.equals(credentials.revision())) {
                    deliver(request, this::sameOwner);
                    return;
                }
                if (token == null) token = credentials.read();
                if (token == null) {
                    deliver(request, () -> endAccount(true));
                    return;
                }
                call = FogHubApi.get().call(endpoint, token, body, query);
                currentCall = call;
                if (request != generation) return;
                if (!owner.equals(credentials.revision())) {
                    deliver(request, this::sameOwner);
                    return;
                }
                JSONObject data = FogHubApi.parse(call.execute());
                deliver(request, () -> success.accept(data));
            } catch (IOException failure) {
                deliver(request, () -> {
                    if (failure instanceof ApiException && ((ApiException) failure).status == 401) {
                        endAccount(true);
                    } else if (failure instanceof ApiException api && (api.status == 404 || api.status == 410)
                            && body == null && endpoint != Endpoint.SESSIONS && !closeOnly() && !refreshView.isRefreshing()) {
                        toast(failure.getMessage());
                        pendingWrite = null;
                        historyPage = null;
                        history();
                    } else {
                        error.accept(failure);
                    }
                });
            } finally {
                if (currentCall == call) currentCall = null;
            }
        });
    }

    private void deliver(int request, Runnable callback) {
        runOnUiThread(() -> {
            if (request != generation || isDestroyed() || isFinishing() || !sameOwner()) return;
            writing = false;
            progress.setVisibility(View.GONE);
            callback.run();
            if (generation == request) refreshView.setBusy(false);
        });
    }

    private void cancel() {
        generation++;
        Call call = currentCall;
        if (call != null) call.cancel();
        writing = false;
        if (refreshView != null) refreshView.setBusy(false);
    }

    private String errorText(IOException e) {
        if (e instanceof ApiException api) {
            return api.status >= 200 && api.status < 300 ? getString(R.string.foghub_invalid_response) : api.getMessage();
        }
        return getString(R.string.foghub_request_failed);
    }

    private void message(String value) {
        notice.setText(value);
        notice.setVisibility(TextUtils.isEmpty(value) ? View.GONE : View.VISIBLE);
    }

    private void retry(String value, Runnable readAgain) {
        message(value);
        if (refreshView.isRefreshing() && content.getChildCount() > 0) return;
        content.removeAllViews();
        action(FogHubDisplay.sheet(content), R.string.foghub_retry, () -> {
            if (!refreshView.isBusy()) readAgain.run();
        }, false);
    }

    private Map<String, String> idQuery() {
        return Collections.singletonMap("id", String.valueOf(sessionId));
    }

    private void history() {
        selected = null;
        selectedRow = null;
        sessionId = pcId = 0;
        pendingWrite = null;
        reviewDraft = new FogHubHistory.ReviewDraft();
        pickingPc = null;
        loadHistory();
    }

    private void loadHistory() {
        page(Screen.HISTORY, R.string.foghub_session_history);
        if (historyPage != null) {
            showHistory(historyPage.optJSONArray("items"), historyPage.optJSONObject("_meta").optInt("pageCount"));
            return;
        }
        readHistory(page);
    }

    private void readHistory(int requested) {
        request(Endpoint.SESSIONS, filters.query(requested), null, data -> {
            JSONObject meta = data.optJSONObject("_meta");
            int last = Math.max(1, meta.optInt("pageCount"));
            if (requested > last && meta.optInt("currentPage") != last) {
                readHistory(last);
                return;
            }
            rememberPosition();
            long anchor = historyList == null ? 0 : historyList.getItemIdAtPosition(firstRow);
            JSONArray items = data.optJSONArray("items");
            for (int i = 0; anchor > 0 && i < items.length(); i++) {
                if (items.optJSONObject(i).optLong("id") == anchor) { firstRow = i; break; }
            }
            content.removeAllViews();
            historyList = null;
            message(null);
            page = meta.optInt("currentPage", page);
            historyPage = data;
            choices.visible(data, !filters.active() && page == 1);
            showHistory(items, last);
        }, failure -> {
            if (historyPage != null) message(errorText(failure));
            else retry(errorText(failure), this::loadHistory);
        });
    }

    private void goPage(int value) {
        historyPage = null;
        page = value;
        firstRow = firstOffset = 0;
        loadHistory();
    }

    private String pc(JSONObject obj) {
        String name = text(obj, "pc_name");
        return name.isEmpty() ? getString(R.string.foghub_pc_number, obj.optInt("pc_id")) : name;
    }

    private String game(JSONObject obj) {
        String name = text(obj, "game_name");
        if (!name.isEmpty()) return name;
        return obj.optInt("game_id") > 0 ? getString(R.string.foghub_game_number, obj.optInt("game_id")) : "";
    }

    private String status(JSONObject obj) {
        return switch (obj.optInt("status")) {
            case ACTIVE -> getString(R.string.foghub_history_active);
            case CLOSED -> getString(R.string.foghub_history_completed);
            default -> {
                String label = text(obj, "status_text");
                yield label.isEmpty() ? getString(R.string.foghub_value_unknown) : label;
            }
        };
    }

    private String cost(JSONObject obj) {
        return obj.opt("income_gamer") instanceof Number ? FogHubDisplay.money(this, obj.optLong("income_gamer")) : "";
    }

    private void showHistory(JSONArray items, int lastPage) {
        if (filters.active()) {
            action(content, R.string.foghub_history_filtered, this::openFilters, false);
        }
        if (items.length() == 0) {
            LinearLayout empty = FogHubDisplay.sheet(content);
            label(empty, getString(filters.active() ? R.string.foghub_history_no_matches : R.string.foghub_history_empty), 16);
            if (filters.active()) action(empty, R.string.foghub_filter_reset, () -> apply(new Filters()), false);
            return;
        }
        historyList = new ListView(this);
        historyList.setSelector(FogHubTv.card(this, 0));
        historyList.setDrawSelectorOnTop(false);
        historyList.setDivider(new ColorDrawable(0x22FFFFFF));
        historyList.setDividerHeight(FogHubTv.dp(this, 1));
        historyList.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return items.length(); }
            @Override public JSONObject getItem(int position) { return items.optJSONObject(position); }
            @Override public long getItemId(int position) { return getItem(position).optLong("id"); }
            @Override public boolean hasStableIds() { return true; }
            @Override public View getView(int position, View row, ViewGroup parent) {
                if (row == null) row = getLayoutInflater().inflate(R.layout.foghub_session_row, parent, false);
                JSONObject session = getItem(position);
                ((TextView) row.findViewById(R.id.foghub_row_name)).setText(pc(session));
                TextView details = row.findViewById(R.id.foghub_row_details);
                String subtitle = FogHubDisplay.details(game(session), text(session, "date_start"));
                details.setText(subtitle);
                details.setVisibility(subtitle.isEmpty() ? View.GONE : View.VISIBLE);
                TextView state = row.findViewById(R.id.foghub_session_state);
                state.setText(status(session));
                state.setTextColor(session.optInt("status") == ACTIVE ? FogHubDisplay.accent(FogHubSessionsActivity.this)
                        : details.getCurrentTextColor());
                ((TextView) row.findViewById(R.id.foghub_row_rate)).setText(cost(session));
                return row;
            }
        });
        historyList.setOnItemClickListener((parent, view, i, id) -> {
            rememberPosition();
            sessionId = id;
            selectedRow = items.optJSONObject(i);
            pcId = selectedRow.optInt("pc_id");
            selected = null;
            screen = Screen.DETAIL;
            loadDetail(null);
        });
        content.addView(historyList, new LinearLayout.LayoutParams(-1, 0, 1));
        historyList.setSelectionFromTop(firstRow, firstOffset);
        if (lastPage > 1) {
            LinearLayout pager = new LinearLayout(this);
            pager.setGravity(Gravity.CENTER);
            Button previous = action(pager, R.string.foghub_history_previous, () -> goPage(page - 1), false);
            previous.setEnabled(page > 1);
            label(pager, getString(R.string.foghub_history_page, page, lastPage), 14);
            Button next = action(pager, R.string.foghub_history_next, () -> goPage(page + 1), false);
            next.setEnabled(page < lastPage);
            content.addView(pager);
        }
    }

    private void rememberPosition() {
        if (historyList != null && historyList.getChildCount() > 0) {
            firstRow = historyList.getFirstVisiblePosition();
            firstOffset = historyList.getChildAt(0).getTop();
        }
    }

    private void openFilters() {
        rememberPosition();
        pickingPc = null;
        editing = readFilters(saveFilters(filters));
        showFilters();
    }

    private void apply(Filters value) {
        historyPage = null;
        filters = value;
        editing = null;
        page = 1;
        firstRow = firstOffset = 0;
        history();
    }

    private void showFilters() {
        page(Screen.FILTERS, R.string.foghub_history_filters);
        View panel = getLayoutInflater().inflate(R.layout.foghub_catalog_filters_form, content, false);
        content.addView(panel);
        LinearLayout form = panel.findViewById(R.id.foghub_filter_fields);
        SparseArray<String> statuses = new SparseArray<>();
        statuses.put(ACTIVE, getString(R.string.foghub_history_active));
        statuses.put(CLOSED, getString(R.string.foghub_history_completed));
        choice(form, R.string.foghub_history_status, statuses, editing.status, id -> editing.status = id);
        date(form, true);
        date(form, false);
        nameChoice(form, true);
        nameChoice(form, false);
        panel.findViewById(R.id.foghub_filter_reset).setOnClickListener(v -> {
            pickingPc = null;
            editing = new Filters();
            showFilters();
        });
        Button apply = panel.findViewById(R.id.foghub_filter_apply);
        FogHubDisplay.primary(apply);
        apply.setOnClickListener(v -> apply(editing));
        if (pickingPc != null) loadChoices();
    }

    private String choiceName(boolean pc, int id) {
        if (id == 0) return getString(R.string.foghub_history_any);
        String name = (pc ? choices.computers : choices.games).get(id);
        return TextUtils.isEmpty(name) ? getString(pc ? R.string.foghub_pc_number : R.string.foghub_game_number, id) : name;
    }

    private void nameChoice(LinearLayout form, boolean pc) {
        TextView caption = label(form, getString(pc ? R.string.foghub_history_pc : R.string.foghub_quote_game), 16);
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setId(View.generateViewId());
        caption.setLabelFor(button.getId());
        button.setAllCaps(false);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setText(choiceName(pc, pc ? editing.pc : editing.game));
        button.setOnClickListener(v -> {
            boolean loading = pickingPc != null;
            pickingPc = pc;
            if (!loading) loadChoices();
        });
        form.addView(button, -1, -2);
    }

    private void loadChoices() {
        if (!choices.complete()) {
            request(Endpoint.SESSIONS, choices.query(), null, data -> {
                if (choices.addPage(data)) loadChoices();
                else choiceError(getString(R.string.foghub_invalid_response));
            }, failure -> choiceError(errorText(failure)));
            return;
        }
        message(null);
        boolean pc = pickingPc;
        int current = pc ? editing.pc : editing.game;
        List<Integer> ids = new ArrayList<>((pc ? choices.computers : choices.games).keySet());
        if (current > 0 && !ids.contains(current)) ids.add(current);
        Collator order = Collator.getInstance(getResources().getConfiguration().locale);
        Collections.sort(ids, (a, b) -> order.compare(choiceName(pc, a), choiceName(pc, b)));
        ids.add(0, 0);
        String[] labels = new String[ids.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = choiceName(pc, ids.get(i));
        nameDialog = new AlertDialog.Builder(this)
                .setTitle(pc ? R.string.foghub_history_pc : R.string.foghub_quote_game)
                .setSingleChoiceItems(labels, ids.indexOf(current), (dialog, position) -> {
                    if (pc) editing.pc = ids.get(position);
                    else editing.game = ids.get(position);
                    pickingPc = null;
                    dialog.dismiss();
                    showFilters();
                }).setNegativeButton(android.R.string.cancel, (d, which) -> pickingPc = null)
                .setOnCancelListener(d -> pickingPc = null).setOnDismissListener(d -> nameDialog = null).show();
    }

    private void choiceError(String error) {
        pickingPc = null;
        message(getString(R.string.foghub_history_choices_retry, error));
    }

    private void choice(LinearLayout form, int labelId, SparseArray<String> options, int current, IntConsumer changed) {
        TextView caption = label(form, getString(labelId), 16);
        Spinner spinner = new Spinner(this);
        spinner.setId(View.generateViewId());
        caption.setLabelFor(spinner.getId());
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        adapter.add(getString(R.string.foghub_history_any));
        for (int i = 0; i < options.size(); i++) adapter.add(options.valueAt(i));
        spinner.setAdapter(adapter);
        spinner.setMinimumHeight(dp(48));
        spinner.setSelection(current == 0 ? 0 : Math.max(0, options.indexOfKey(current) + 1));
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int i, long itemId) {
                if (screen == Screen.FILTERS && spinner.isAttachedToWindow()) changed.accept(i == 0 ? 0 : options.keyAt(i - 1));
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        form.addView(spinner, -1, -2);
    }

    private void date(LinearLayout form, boolean start) {
        int caption = start ? R.string.foghub_history_start_date : R.string.foghub_history_end_date;
        TextView name = label(form, getString(caption), 16);
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setId(View.generateViewId());
        name.setLabelFor(button.getId());
        button.setAllCaps(false);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        Consumer<String> update = value -> {
            if (start) editing.start = value; else editing.end = value;
            button.setText(value.isEmpty() ? getString(R.string.foghub_history_any) : LocalDate.parse(value).format(
                    DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(getResources().getConfiguration().locale)));
        };
        update.accept(start ? editing.start : editing.end);
        button.setOnClickListener(v -> {
            String raw = start ? editing.start : editing.end;
            LocalDate date = raw.isEmpty() ? LocalDate.now() : LocalDate.parse(raw);
            DatePickerDialog picker = new DatePickerDialog(this,
                    (d, y, m, day) -> update.accept(LocalDate.of(y, m + 1, day).toString()),
                    date.getYear(), date.getMonthValue() - 1, date.getDayOfMonth());
            picker.setTitle(caption);
            if (!raw.isEmpty()) picker.setButton(DatePickerDialog.BUTTON_NEUTRAL, getString(R.string.foghub_filter_reset),
                    (d, i) -> update.accept(""));
            picker.show();
        });
        form.addView(button, -1, -2);
    }

    private void loadDetail(String reason) {
        loadDetail(reason, false);
    }

    private void loadDetail(String reason, boolean keepContent) {
        boolean review = screen == Screen.REVIEW;
        if (!keepContent) {
            selected = null;
            page(review ? Screen.REVIEW : Screen.DETAIL, review ? R.string.foghub_session_review : R.string.foghub_session_title);
        }
        request(Endpoint.SESSION, idQuery(), null, data -> {
            JSONObject session = data.optJSONObject("session");
            if (!FogHubHistory.isSession(session, sessionId, pcId)) {
                detailError(getString(R.string.foghub_invalid_response), reason, keepContent);
                return;
            }
            selected = session;
            if (!FogHubHistory.sameRow(selectedRow, session)) historyPage = null;
            choices.remember(selected);
            if (review && session.optInt("status") == CLOSED) {
                loadReview(false, keepContent);
                return;
            }
            boolean checkingClose = pendingWrite == Endpoint.CLOSE_SESSION;
            pendingWrite = null;
            if (closeOnly() && selected.optInt("status") == CLOSED) {
                confirmedClosed();
                return;
            }
            int offset = sheetOffset();
            showDetail();
            restoreOffset(offset);
            if (checkingClose && selected.optInt("status") == CLOSED) accountChanged();
            if (checkingClose && selected.optInt("status") == ACTIVE) {
                message(reason == null ? getString(R.string.foghub_history_still_active) : reason);
            }
            if (closeOnly() && promptClose && selected.optInt("status") == ACTIVE) confirmClose();
        }, failure -> detailError(errorText(failure), reason, keepContent));
    }

    private void detailError(String error, String reason, boolean keepContent) {
        if (keepContent && selected != null) message(error);
        else retry(error, () -> loadDetail(reason));
    }

    private int sheetOffset() {
        return content.getChildAt(0) instanceof ScrollView sheet ? sheet.getScrollY() : 0;
    }

    private void restoreOffset(int offset) {
        if (offset > 0 && content.getChildAt(0) instanceof ScrollView sheet) {
            sheet.post(() -> sheet.scrollTo(0, offset));
        }
    }

    private void heading(LinearLayout body) {
        View heading = getLayoutInflater().inflate(R.layout.foghub_pc_heading, body, false);
        body.addView(heading);
        String pcName = pc(selected);
        FogHubDisplay.pcHeading(heading, pcName, screen == Screen.DETAIL && !closeOnly() ? () -> {
            if (sameOwner()) startActivity(FogHubFavoriteActivity.forPc(this, pcId, pcName));
        } : null);
        String gameName = game(selected);
        if (!gameName.isEmpty() && !pcName.equals(gameName)) label(body, gameName, 18);
    }

    private void showDetail() {
        page(Screen.DETAIL, R.string.foghub_session_title);
        LinearLayout body = FogHubDisplay.sheet(content);
        heading(body);
        TextView state = label(body, status(selected), 16);
        int status = selected.optInt("status");
        if (status == ACTIVE) state.setTextColor(FogHubDisplay.accent(this));
        if (!closeOnly() && (status == ACTIVE || status == CLOSED)) {
            action(body, status == ACTIVE ? R.string.foghub_history_return_pc : R.string.foghub_history_connect_pc,
                    () -> openPc(status), true);
        }
        LinearLayout rows = column();
        rows.setPadding(0, dp(16), 0, dp(14));
        android.util.TypedValue divider = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.listDivider, divider, true) && divider.resourceId != 0) {
            rows.setDividerDrawable(getDrawable(divider.resourceId));
        }
        rows.setShowDividers(LinearLayout.SHOW_DIVIDER_BEGINNING | LinearLayout.SHOW_DIVIDER_MIDDLE | LinearLayout.SHOW_DIVIDER_END);
        body.addView(rows);
        String start = text(selected, "date_start"), end = text(selected, "date_end"), price = cost(selected);
        if (!start.isEmpty()) FogHubDisplay.row(rows, R.string.foghub_history_started, start);
        if (!end.isEmpty()) FogHubDisplay.row(rows, R.string.foghub_history_ended, end);
        if (!price.isEmpty()) FogHubDisplay.row(rows, R.string.foghub_history_cost, price);
        if (status == ACTIVE) {
            Button close = action(body, R.string.foghub_history_close, this::confirmClose, false);
            close.setTextColor(FogHubDisplay.accent(this));
        } else if (status == CLOSED) {
            action(body, selected.optBoolean("has_review") ? R.string.foghub_history_edit_review : R.string.foghub_history_rate,
                    () -> { reviewDraft = new FogHubHistory.ReviewDraft(); loadReview(); }, false);
        }
    }

    private void openPc(int status) {
        if (openingPc || screen != Screen.DETAIL || refreshView.isBusy() || pendingWrite != null
                || !FogHubHistory.isSession(selected, sessionId, pcId) || selected.optInt("status") != status
                || !sameOwner()) return;
        openingPc = true;
        startActivityForResult(FogHubCatalogActivity.forSession(this, pcId, selected.optInt("game_id"),
                sessionId, status == ACTIVE, owner), OPEN_PC);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != OPEN_PC || !openingPc) return;
        openingPc = false;
        if (!sameOwner()) return;
        if (result == RESULT_OK) accountChanged();
        historyPage = null;
        // onStart already reloads detail when the catalog covered this activity.
        if (started && screen == Screen.DETAIL && selected != null && !refreshView.isBusy()) loadDetail(null);
    }

    private void accountChanged() {
        if (pcId > 0) changedPcs.add(pcId);
        setResult(RESULT_OK, FogHubActivity.withChangedPcs(new Intent(), changedPcs));
    }

    private void confirmedClosed() {
        pendingWrite = null;
        accountChanged();
        if (closeOnly()) {
            setResult(RESULT_OK, FogHubActivity.withChangedPcs(new Intent(), changedPcs).putExtra(CLOSED_SESSION, sessionId));
            finish();
        } else showDetail();
    }

    private void confirmClose() {
        if (refreshView.isBusy() || pendingWrite != null || closeDialog != null || selected == null ||
                selected.optInt("status") != ACTIVE) return;
        long confirmedId = sessionId;
        closeDialog = new AlertDialog.Builder(this).setTitle(R.string.foghub_history_close_question)
                .setMessage(getString(R.string.foghub_history_close_message, pc(selected)))
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> { if (closeOnly()) finish(); })
                .setOnCancelListener(dialog -> { if (closeOnly()) finish(); })
                .setPositiveButton(R.string.foghub_history_end, (dialog, which) -> {
                    if (screen == Screen.DETAIL && sessionId == confirmedId) closeRental();
                }).setOnDismissListener(d -> closeDialog = null).show();
    }

    private void closeRental() {
        if (writing || pendingWrite != null || !FogHubHistory.isSession(selected, sessionId, pcId)
                || selected.optInt("status") != ACTIVE || !sameOwner()) return;
        pendingWrite = Endpoint.CLOSE_SESSION;
        promptClose = false;
        historyPage = null;
        page(Screen.DETAIL, R.string.foghub_session_title);
        request(pendingWrite, null, FogHubHistory.closeBody(sessionId), data -> {
            JSONObject session = data.optJSONObject("session");
            if (FogHubHistory.isSession(session, sessionId, pcId) && session.optInt("status") == CLOSED) {
                selected = session;
                confirmedClosed();
            } else {
                loadDetail(null);
            }
        }, failure -> loadDetail(errorText(failure)));
    }

    private void loadReview() {
        loadReview(false);
    }

    private boolean matchesDraft(JSONObject review) {
        return FogHubHistory.savedReview(review, sessionId, pcId, reviewDraft.rating.value, reviewDraft.comment.value);
    }

    private void loadReview(boolean beforeSave) {
        loadReview(beforeSave, false);
    }

    private void loadReview(boolean beforeSave, boolean keepEditor) {
        if (!keepEditor) page(Screen.REVIEW, R.string.foghub_session_review);
        request(Endpoint.SESSION_REVIEW, idQuery(), null, data -> {
            JSONObject review = data.optJSONObject("review");
            if (!FogHubHistory.isReview(review, sessionId, pcId)) {
                reviewError(getString(R.string.foghub_invalid_response), keepEditor);
                return;
            }
            boolean checkingWrite = pendingWrite == Endpoint.SAVE_SESSION_REVIEW;
            if (checkingWrite && matchesDraft(review)) {
                reviewSaved();
                return;
            }
            pendingWrite = null;
            reviewDraft.refresh(review);
            int offset = keepEditor ? sheetOffset() : 0;
            if (keepEditor || checkingWrite) page(Screen.REVIEW, R.string.foghub_session_review);
            showReview(review);
            restoreOffset(offset);
            if (checkingWrite) message(getString(R.string.foghub_history_check_review));
            else if (beforeSave && !reviewDraft.conflicted() && validReview()) {
                if (matchesDraft(review)) reviewSaved();
                else sendReview();
            }
        }, failure -> reviewError(errorText(failure), keepEditor));
    }

    private void reviewError(String error, boolean keepEditor) {
        if (keepEditor && comment != null) message(error);
        else retry(error, this::loadReview);
    }

    private void showReview(JSONObject review) {
        LinearLayout body = FogHubDisplay.sheet(content);
        heading(body);
        if (reviewDraft.conflicted()) {
            String savedComment = reviewDraft.comment.saved;
            label(body, getString(R.string.foghub_history_review_conflict, reviewDraft.rating.saved,
                    savedComment.isEmpty() ? getString(R.string.foghub_history_no_comment) : savedComment), 16);
            action(body, R.string.foghub_history_use_saved, () -> {
                reviewDraft.useSavedConflicts();
                page(Screen.REVIEW, R.string.foghub_session_review);
                showReview(review);
            }, false);
        }
        ratingLabel = label(body, getString(R.string.foghub_history_your_rating), 17);
        ratingLabel.setPadding(0, dp(20), 0, 0);
        stars = new RatingBar(this);
        stars.setId(View.generateViewId());
        ratingLabel.setLabelFor(stars.getId());
        stars.setNumStars(5);
        stars.setStepSize(1);
        stars.setRating(reviewDraft.rating.value);
        stars.setOnRatingBarChangeListener((bar, rating, fromUser) -> {
            reviewDraft.rating.edit(Math.round(rating));
            ratingLabel.setError(null);
        });
        body.addView(stars, -2, -2);
        TextView caption = label(body, getString(R.string.foghub_history_comment), 16);
        caption.setPadding(0, dp(16), 0, dp(2));
        comment = new EditText(this);
        comment.setId(View.generateViewId());
        caption.setLabelFor(comment.getId());
        comment.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        comment.setGravity(Gravity.TOP | Gravity.START);
        comment.setMinLines(3);
        comment.setMaxLines(8);
        comment.setText(reviewDraft.comment.value);
        comment.setFilters(new InputFilter[]{(src, begin, end, dest, left, right) ->
                FogHubDisplay.limitText(FogHubHistory.MAX_MESSAGE, src, begin, end, dest, left, right)});
        body.addView(comment, -1, -2);
        TextView counter = label(body, "", 13);
        counter.setGravity(Gravity.END);
        comment.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                reviewDraft.comment.edit(s.toString());
                updateCounter(counter);
                comment.setError(null);
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        updateCounter(counter);
        String reply = text(review, "answer");
        if (!reply.isEmpty()) {
            label(body, getString(R.string.foghub_history_answer), 16).setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            label(body, reply, 16);
        }
        save = action(body, R.string.foghub_history_save_review, this::saveReview, true);
    }

    private void updateCounter(TextView counter) {
        String draftComment = reviewDraft.comment.value;
        counter.setText(getString(R.string.foghub_history_character_count,
                draftComment.codePointCount(0, draftComment.length()), FogHubHistory.MAX_MESSAGE));
    }

    private void saveReview() {
        if (screen != Screen.REVIEW || refreshView.isBusy() || pendingWrite != null || !sameOwner()
                || !FogHubHistory.isSession(selected, sessionId, pcId) || selected.optInt("status") != CLOSED) return;
        if (!validReview()) return;
        // A second explicit save accepts the conflict shown in the editor. Check for newer edits again.
        reviewDraft.rating.conflict = reviewDraft.comment.conflict = false;
        loadReview(true);
    }

    private boolean validReview() {
        if (reviewDraft.rating.value < 1 || reviewDraft.rating.value > 5) {
            ratingLabel.setError(getString(R.string.foghub_history_pick_rating));
            stars.requestFocus();
            return false;
        }
        String value = reviewDraft.comment.value;
        if (value.codePointCount(0, value.length()) > FogHubHistory.MAX_MESSAGE) {
            comment.setError(getString(R.string.foghub_history_comment_limit, FogHubHistory.MAX_MESSAGE));
            comment.requestFocus();
            return false;
        }
        return true;
    }

    private void sendReview() {
        stars.setEnabled(false);
        comment.setEnabled(false);
        save.setEnabled(false);
        message(null);
        pendingWrite = Endpoint.SAVE_SESSION_REVIEW;
        historyPage = null;
        request(pendingWrite, null, reviewDraft.body(sessionId), data -> {
            if (matchesDraft(data.optJSONObject("review"))) {
                reviewSaved();
            } else {
                loadReview();
            }
        }, failure -> {
            if (failure instanceof ApiException api && (api.status == 422 || api.status == 403)) {
                pendingWrite = null;
                stars.setEnabled(true);
                comment.setEnabled(true);
                save.setEnabled(true);
                String ratingError = api.fieldError("rating"), messageError = api.fieldError("message");
                if (ratingError != null) ratingLabel.setError(ratingError);
                if (messageError != null) comment.setError(messageError);
                if (ratingError == null && messageError == null) message(errorText(failure));
            } else {
                loadReview();
            }
        });
    }

    private void reviewSaved() {
        pendingWrite = null;
        reviewDraft = new FogHubHistory.ReviewDraft();
        toast(getString(R.string.foghub_history_review_saved));
        screen = Screen.DETAIL;
        loadDetail(null);
    }

    @Override public boolean onCreateOptionsMenu(Menu menu) {
        if (screen == Screen.HISTORY) {
            menu.add(0, R.string.foghub_filters, 0, R.string.foghub_filters).setIcon(R.drawable.ic_foghub_filters)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        } else if (screen == Screen.DETAIL && selected != null && !writing && pendingWrite == null && !closeOnly()) {
            menu.add(0, R.string.foghub_history_same_pc, 0, R.string.foghub_history_same_pc);
            if (selected.optInt("game_id") > 0) menu.add(0, R.string.foghub_history_same_game, 1, R.string.foghub_history_same_game);
        }
        return true;
    }

    @Override public boolean onPrepareOptionsMenu(Menu menu) {
        refreshView.addMenu(menu);
        return super.onPrepareOptionsMenu(menu);
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == android.R.id.home) back();
        else if (id == R.string.foghub_filters) openFilters();
        else if (id == R.string.foghub_history_same_pc || id == R.string.foghub_history_same_game) {
            if (!writing && selected != null) {
                Filters related = new Filters();
                if (id == R.string.foghub_history_same_pc) related.pc = pcId;
                else related.game = selected.optInt("game_id");
                apply(related);
            }
        } else return super.onOptionsItemSelected(item);
        return true;
    }

    private void back() {
        if (writing) return;
        if (screen == Screen.HISTORY || closeOnly()) finish();
        else if (screen == Screen.REVIEW) {
            pendingWrite = null;
            screen = Screen.DETAIL;
            loadDetail(null);
        } else history();
    }

    @Override public void onBackPressed() { back(); }

    @Override protected void onStop() {
        started = false;
        if (stopObserving != null) {
            stopObserving.run();
            stopObserving = null;
        }
        if (closeDialog != null) closeDialog.dismiss();
        if (nameDialog != null) nameDialog.dismiss();
        if (!isChangingConfigurations()) choices.recheckOnUse();
        if (screen != Screen.HISTORY) historyPage = selectedRow = null;
        rememberPosition();
        cancel();
        super.onStop();
    }

    @Override protected void onDestroy() {
        cancel();
        io.shutdownNow();
        super.onDestroy();
    }

    private void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_SHORT).show(); }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private TextView label(LinearLayout parent, String text, int sp) {
        TextView caption = new TextView(this);
        caption.setText(text);
        caption.setTextSize(sp);
        if (FogHubTv.isTv(this)) caption.setTextSize(sp * 1.25f);
        caption.setPadding(0, dp(3), 0, dp(3));
        parent.addView(caption);
        return caption;
    }

    private Button action(LinearLayout parent, int caption, Runnable listener, boolean primary) {
        Button button = new Button(this, null, primary ? android.R.attr.buttonStyle : android.R.attr.borderlessButtonStyle);
        button.setText(caption);
        button.setAllCaps(false);
        button.setMinHeight(FogHubTv.pick(this, 48, 58));
        FogHubTv.textSize(button, 14, 18);
        if (primary) FogHubDisplay.primary(button);
        else if (FogHubTv.isTv(this)) button.setBackground(FogHubTv.card(this, 0));
        button.setOnClickListener(v -> listener.run());
        parent.addView(button, parent.getOrientation() == LinearLayout.VERTICAL ? -1 : -2, -2);
        return button;
    }

    private static Bundle saveFilters(Filters f) {
        Bundle b = new Bundle();
        b.putInt("status", f.status);
        b.putInt("pc", f.pc);
        b.putInt("game", f.game);
        b.putString("start", f.start);
        b.putString("end", f.end);
        return b;
    }

    private static Filters readFilters(Bundle b) {
        Filters f = new Filters();
        if (b != null) {
            f.status = b.getInt("status");
            f.pc = b.getInt("pc");
            f.game = b.getInt("game");
            f.start = b.getString("start", "");
            f.end = b.getString("end", "");
        }
        return f;
    }

    private static void restoreChoices(Bundle saved, Map<Integer, String> names) {
        if (saved == null) return;
        for (String id : saved.keySet()) names.put(Integer.parseInt(id), saved.getString(id));
    }

    private Bundle saveChoices(Map<Integer, String> options, int applied, int draft) {
        Bundle names = new Bundle();
        for (int id : new int[]{applied, draft}) {
            String name = options.get(id);
            if (name == null) continue;
            if (name.length() > 128) name = name.substring(0, Character.isHighSurrogate(name.charAt(127)) ? 127 : 128) + "…";
            names.putString(String.valueOf(id), name);
        }
        return names;
    }

    @Override public Object onRetainNonConfigurationInstance() { return choices; }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        rememberPosition();
        out.putString(SESSION_REVISION, owner);
        out.putString("screen", screen.name());
        out.putBundle("filters", saveFilters(filters));
        if (editing != null) out.putBundle("editing", saveFilters(editing));
        out.putBundle("pcNames", saveChoices(choices.computers, filters.pc, editing != null ? editing.pc : 0));
        out.putBundle("gameNames", saveChoices(choices.games, filters.game, editing != null ? editing.game : 0));
        if (pickingPc != null) out.putBoolean("pickingPc", pickingPc);
        out.putInt("page", page);
        out.putInt("row", firstRow);
        out.putInt("offset", firstOffset);
        out.putLong("session", sessionId);
        out.putInt("pc", pcId);
        out.putBoolean("openingPc", openingPc);
        out.putIntArray(FogHubActivity.CHANGED_PCS, FogHubActivity.pcIds(changedPcs));
        if (closeOnly()) out.putBoolean("promptClose", promptClose);
        out.putInt("rating", reviewDraft.rating.value);
        if (reviewDraft.rating.saved != null) out.putInt("savedRating", reviewDraft.rating.saved);
        out.putBoolean("ratingConflict", reviewDraft.rating.conflict);
        int maxLength = FogHubHistory.MAX_MESSAGE * 2;
        if (reviewDraft.comment.value.length() <= maxLength) out.putString("comment", reviewDraft.comment.value);
        if (reviewDraft.comment.saved != null && reviewDraft.comment.saved.length() <= maxLength) {
            out.putString("savedComment", reviewDraft.comment.saved);
        }
        out.putBoolean("commentConflict", reviewDraft.comment.conflict);
        if (pendingWrite != null) out.putString("pending", pendingWrite.name());
    }
}
