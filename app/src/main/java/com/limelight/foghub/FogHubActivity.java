package com.limelight.foghub;

import android.app.ActionBar;
import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import com.limelight.R;
import com.limelight.foghub.FogHubApi.ApiException;
import com.limelight.foghub.FogHubApi.Endpoint;
import com.limelight.utils.UiHelper;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import okhttp3.Call;

public final class FogHubActivity extends Activity {
    enum Page {
        LOGIN(R.string.foghub_sign_in_title), REGISTER(R.string.foghub_register),
        REGISTERED(R.string.foghub_registered), CHALLENGE(R.string.foghub_code),
        RECOVER(R.string.foghub_recover), LINK_SENT(R.string.foghub_recover),
        RESET(R.string.foghub_set_password), PASSWORD_CHANGED(R.string.foghub_set_password),
        PROFILE(R.string.foghub_account), EDIT(R.string.foghub_edit_profile),
        NOTIFICATIONS(R.string.foghub_notifications);

        final int title;

        Page(int title) {
            this.title = title;
        }
    }

    private interface Work<T> {
        T run() throws IOException;
    }

    interface Result<T> {
        void accept(T value) throws JSONException;
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile Call inFlight;
    private volatile int generation;
    private Endpoint activeEndpoint;
    private boolean busy;
    private FogHubSession session;
    private String owner;
    private Runnable stopObserving;
    private FogHubForms forms;
    private String token;
    private JSONObject user;
    private Runnable back;
    private LinearLayout fields;
    private ScrollView scroll;
    private TextView status;
    private View progress;
    private FogHubRefresh refreshView;
    private boolean stopped, resumeRead;
    private Page page;
    private FogHubTabs tabs;
    static final String FOR_SIGN_IN = "foghub.signIn", SELECTED_TAB = "foghub.tab";
    static final String CHANGED_PC = "foghub.changedPc", CHANGED_PCS = "foghub.changedPcs";
    private final LinkedHashSet<Integer> changedPcs = new LinkedHashSet<>();
    private static final int HISTORY = 1;
    private Bundle pendingDraft;
    private final List<Consumer<Bundle>> draftFields = new ArrayList<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        UiHelper.setLocale(this);
        setContentView(R.layout.activity_foghub);
        int background = FogHubTv.background(this);
        findViewById(android.R.id.content).setBackgroundColor(background);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(background));
        getWindow().setFormat(android.graphics.PixelFormat.OPAQUE);
        ActionBar bar = getActionBar();
        if (bar != null) {
            bar.setDisplayHomeAsUpEnabled(true);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::navigateBack);
        }
        fields = findViewById(R.id.foghub_fields);
        scroll = findViewById(R.id.foghub_scroll);
        if (!getIntent().getBooleanExtra(FOR_SIGN_IN, false)) {
            tabs = new FogHubTabs(this, tab -> {
                if (tab != FogHubTabs.PROFILE) {
                    setResult(RESULT_OK, withChangedPcs(new Intent().putExtra(SELECTED_TAB, tab), changedPcs));
                    finish();
                }
            });
            tabs.select(FogHubTabs.PROFILE);
            ((LinearLayout) scroll.getParent()).addView(tabs, 0);
        }
        refreshView = FogHubRefresh.wrap(scroll);
        status = findViewById(R.id.foghub_status);
        progress = findViewById(R.id.foghub_progress);
        View content = findViewById(R.id.foghub_content);
        scroll.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (right - left != oldRight - oldLeft) {
                int margin = Math.max(dp(20), (right - left - dp(480)) / 2);
                content.setPadding(margin, dp(20), margin, dp(20));
            }
        });
        session = new FogHubSession(this);
        owner = session.revision();
        forms = new FogHubForms(this);
        if (state != null && Objects.equals(owner, state.getString("changedOwner"))) {
            collectChangedPcs(changedPcs, state.getIntArray(CHANGED_PCS));
            if (!changedPcs.isEmpty()) setResult(RESULT_OK, withChangedPcs(new Intent(), changedPcs));
        }
        pendingDraft = state == null ? null : state.getBundle("foghub.draft");
        if (getIntent().getBooleanExtra(FOR_SIGN_IN, false)) {
            openSignedOutPage();
        } else {
            openAccount();
        }
    }

    private void openAccount() {
        owner = session.revision();
        page(Page.PROFILE, null);
        run(null, session::read, saved -> {
            if (reloadChangedAccount()) return;
            token = saved;
            if (token == null) {
                openSignedOutPage();
            } else {
                profile();
                refresh();
            }
        });
    }

    @Override protected void onStart() {
        super.onStart();
        stopped = false;
        stopObserving = session.observeRevision(this::onSessionChanged);
        onSessionChanged();
        if (resumeRead) {
            resumeRead = false;
            if (!busy && token != null) readCurrent();
        }
    }

    @Override protected void onStop() {
        stopped = true;
        if (busy && (activeEndpoint == Endpoint.ME || activeEndpoint == Endpoint.NOTIFICATIONS)) {
            resumeRead = true;
            cancelRequest();
            setBusy(false);
        }
        stopObserving.run();
        super.onStop();
    }

    private void onSessionChanged() {
        // Local keystore operations check their own result when the worker returns.
        if (!busy || activeEndpoint != null) reloadChangedAccount();
    }

    private boolean reloadChangedAccount() {
        String current = session.revision();
        if (Objects.equals(owner, current)) return false;
        cancelRequest();
        setBusy(false);
        owner = current;
        token = null;
        user = null;
        pendingDraft = null;
        changedPcs.clear();
        setResult(RESULT_CANCELED);
        if (current == null) login();
        else if (getIntent().getBooleanExtra(FOR_SIGN_IN, false)) {
            setResult(RESULT_OK);
            finish();
        } else openAccount();
        return true;
    }

    private void openSignedOutPage() {
        switch (savedPage()) {
            case REGISTER -> forms.register();
            case REGISTERED -> registered();
            case RECOVER -> forms.recover();
            case RESET -> forms.reset();
            case LINK_SENT, PASSWORD_CHANGED -> forms.confirmation(savedPage(), null);
            default -> login();
        }
        pendingDraft = null;
    }

    void login() {
        page(Page.LOGIN, null);
        EditText username = field(R.string.foghub_login_label,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, "");
        rememberText("login", username);
        EditText password = field(R.string.foghub_password,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, "");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            username.setAutofillHints(View.AUTOFILL_HINT_USERNAME);
            password.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
        }
        Runnable submit = () -> {
            String name = username.getText().toString().trim();
            String secret = password.getText().toString();
            if (required(username, name) && required(password, secret)) {
                signIn(Endpoint.LOGIN, pair("login", name, "password", secret));
            }
        };
        button(R.string.foghub_sign_in, submit);
        submitOnDone(password, submit);
        link(R.string.foghub_register, forms::register);
        link(R.string.foghub_recover, forms::recover);
    }

    void signIn(Endpoint endpoint, JSONObject body) {
        request(endpoint, body, result -> {
            if ("2fa_required".equals(result.getString("result"))) {
                challenge(result);
                return;
            }
            // Registration has already succeeded, even if saving the local session fails.
            if (endpoint == Endpoint.REGISTER) {
                registered();
            }
            String bearer = result.getString("token");
            JSONObject account = result.getJSONObject("user");
            validateUser(account);
            String expected = owner;
            run(null, () -> session.saveIfRevision(expected, bearer, account.optLong("id")), saved -> {
                if (saved == null || !saved.equals(session.revision())) {
                    if (!reloadChangedAccount()) openAccount();
                    return;
                }
                owner = saved;
                token = bearer;
                user = account;
                if (getIntent().getBooleanExtra(FOR_SIGN_IN, false)) {
                    setResult(RESULT_OK);
                    finish();
                } else {
                    profile();
                }
            });
        });
    }

    private void registered() {
        page(Page.REGISTERED, this::login);
        button(R.string.foghub_return_login, this::login);
    }

    private void challenge(JSONObject response) throws JSONException {
        String temporary = response.getString("two_factor_token");
        long expires = SystemClock.elapsedRealtime() + 1000L * response.optInt("expires_in", 300);
        page(Page.CHALLENGE, this::login);
        note(response.optString("message", getString(R.string.foghub_code_sent)));
        EditText code = field(R.string.foghub_code, InputType.TYPE_CLASS_NUMBER, "");
        Runnable submit = () -> {
            if (SystemClock.elapsedRealtime() >= expires) {
                login();
                error(getString(R.string.foghub_code_expired));
                return;
            }
            String value = code.getText().toString().trim();
            if (required(code, value)) {
                signIn(Endpoint.LOGIN_2FA, pair("two_factor_token", temporary, "code", value));
            }
        };
        button(R.string.foghub_verify, submit);
        submitOnDone(code, submit);
    }

    private static JSONObject pair(String first, String value, String second, String other) {
        Map<String, String> body = new HashMap<>(2);
        body.put(first, value);
        body.put(second, other);
        return new JSONObject(body);
    }

    private boolean required(EditText field, String value) {
        if (!value.isEmpty()) {
            return true;
        }
        field.requestFocus();
        field.setError(getString(R.string.foghub_field_required));
        return false;
    }

    private void refresh() {
        request(Endpoint.ME, null, result -> {
            JSONObject current = result.getJSONObject("user");
            if (page == Page.EDIT) {
                validateUser(current);
                user = current;
                forms.refreshFields(current);
            } else {
                int offset = scroll.getScrollY();
                showUser(current);
                if (offset != 0 && page == Page.PROFILE) scroll.post(() -> {
                    if (page == Page.PROFILE) scroll.scrollTo(0, offset);
                });
            }
        });
    }

    private void readCurrent() {
        if (page == Page.NOTIFICATIONS) forms.refreshNotifications();
        else if (page == Page.PROFILE || page == Page.EDIT) refresh();
    }

    private static void validateUser(JSONObject value) throws JSONException {
        value.getLong("balance");
        if (!(value.get("login") instanceof String) || value.getString("login").isEmpty()) {
            throw new JSONException("Missing login");
        }
    }

    void showUser(JSONObject value) throws JSONException {
        validateUser(value);
        user = value;
        if (pendingDraft != null && value.getString("login").equals(pendingDraft.getString("owner")) &&
                (!pendingDraft.containsKey("revision") || Objects.equals(owner, pendingDraft.getString("revision")))) {
            if (restoring(Page.NOTIFICATIONS)) {
                forms.notifications();
                return;
            }
            if (restoring(Page.EDIT)) {
                forms.editProfile(user);
                pendingDraft = null;
                return;
            }
        }
        pendingDraft = null;
        profile();
    }

    void profile() {
        page(Page.PROFILE, null);
        if (user != null) {
            TextView name = new TextView(this, null, android.R.attr.textAppearanceLarge);
            name.setText(user.optString("login"));
            fields.addView(name);
            note(getString(R.string.foghub_balance, FogHubDisplay.money(this, user.optLong("balance"))));
            button(R.string.foghub_session_history,
                    () -> startActivityForResult(new Intent(this, FogHubSessionsActivity.class), HISTORY));
            button(R.string.foghub_edit_profile, () -> forms.editProfile(user));
            button(R.string.foghub_notifications, forms::notifications);
        }
        button(R.string.foghub_refresh, refreshView::start);
        link(R.string.foghub_sign_out, () -> signOut(owner, null));
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != HISTORY || result == RESULT_CANCELED) return;
        if (result == RESULT_OK && data != null && owner != null && owner.equals(session.revision())) {
            collectChangedPcs(changedPcs, data.getIntArrayExtra(CHANGED_PCS));
            int id = data.getIntExtra(CHANGED_PC, 0);
            if (id > 0) changedPcs.add(id);
            if (!changedPcs.isEmpty()) setResult(RESULT_OK, withChangedPcs(new Intent(), changedPcs));
        }
        if (result == RESULT_OK && page == Page.PROFILE && user != null && token != null &&
                Objects.equals(owner, session.revision())) {
            if (!busy) refresh();
            return;
        }
        // After process death the profile can still be loading when history returns a 401.
        cancelRequest();
        setBusy(false);
        token = null;
        user = null;
        pendingDraft = null;
        if (result == FogHubSessionsActivity.SIGN_IN_REQUIRED && data != null) {
            page(Page.PROFILE, null);
            signOut(data.getStringExtra(FogHubSessionsActivity.SESSION_REVISION), null);
        } else {
            openAccount();
        }
    }

    static void collectChangedPcs(LinkedHashSet<Integer> changed, int[] ids) {
        if (ids != null) for (int id : ids) if (id > 0) changed.add(id);
    }

    static int[] pcIds(LinkedHashSet<Integer> changed) {
        return changed.stream().mapToInt(Integer::intValue).toArray();
    }

    static Intent withChangedPcs(Intent result, LinkedHashSet<Integer> changed) {
        if (!changed.isEmpty()) {
            int[] ids = pcIds(changed);
            result.putExtra(CHANGED_PC, ids[ids.length - 1]).putExtra(CHANGED_PCS, ids);
        }
        return result;
    }

    private void signOut(String expected, String message) {
        pendingDraft = null;
        run(null, () -> session.clearIfRevision(expected), cleared -> {
            token = null;
            user = null;
            changedPcs.clear();
            setResult(RESULT_CANCELED);
            if (session.revision() != null) {
                openAccount();
                return;
            }
            owner = null;
            login();
            if (cleared && message != null) {
                error(message);
            }
        });
    }

    void request(Endpoint endpoint, JSONObject body, Result<JSONObject> done) {
        if (reloadChangedAccount()) return;
        if (stopped && (endpoint == Endpoint.ME || endpoint == Endpoint.NOTIFICATIONS)) {
            resumeRead = true;
            return;
        }
        String expected = owner;
        String bearer = endpoint.authenticated ? token : null;
        int started = generation;
        run(endpoint, () -> {
            Call call = FogHubApi.get().call(endpoint, bearer, body);
            inFlight = call;
            try {
                if (started != generation || !Objects.equals(expected, session.revision())) {
                    throw new IOException("Request cancelled");
                }
                return FogHubApi.parse(call.execute());
            } finally {
                inFlight = null;
            }
        }, done);
    }

    private <T> void run(Endpoint endpoint, Work<T> work, Result<T> done) {
        if (busy || isDestroyed() || isFinishing()) {
            return;
        }
        int started = generation;
        activeEndpoint = endpoint;
        status.setVisibility(View.GONE);
        setBusy(true);
        worker.execute(() -> {
            try {
                T result = work.run();
                runOnUiThread(() -> {
                    if (started != generation || isFinishing()) {
                        return;
                    }
                    setBusy(false);
                    if (endpoint != null && reloadChangedAccount()) return;
                    try {
                        done.accept(result);
                    } catch (JSONException invalid) {
                        error(getString(R.string.foghub_invalid_response));
                    }
                });
            } catch (IOException failure) {
                runOnUiThread(() -> {
                    if (started != generation || isFinishing()) {
                        return;
                    }
                    setBusy(false);
                    if (reloadChangedAccount()) return;
                    if (failure instanceof ApiException) {
                        ApiException api = (ApiException) failure;
                        if (api.status == 401 && endpoint.authenticated) {
                            signOut(owner, api.getMessage());
                            return;
                        }
                        if (api.status == 429 && endpoint == Endpoint.LOGIN_2FA) {
                            login();
                        }
                        boolean invalidResponse = api.status >= 200 && api.status < 300;
                        if (invalidResponse && endpoint == Endpoint.UPDATE_NOTIFICATIONS) {
                            // The write may have succeeded. Retry by reading the current settings.
                            page(Page.NOTIFICATIONS, this::profile);
                        }
                        error(invalidResponse ? getString(R.string.foghub_invalid_response) : api.getMessage());
                    } else {
                        error(getString(endpoint == null ? R.string.foghub_storage_error : R.string.foghub_request_failed));
                    }
                    if (page == Page.NOTIFICATIONS && fields.getChildCount() == 0) {
                        button(R.string.foghub_retry, forms::notifications);
                    } else if (endpoint == null && fields.getChildCount() == 0) {
                        button(R.string.foghub_retry, this::openAccount);
                    }
                });
            }
        });
    }

    private void setBusy(boolean active) {
        busy = active;
        refreshView.setBusy(active);
        progress.setVisibility(active && !refreshView.isRefreshing() ? View.VISIBLE : View.GONE);
        for (int i = 0; i < fields.getChildCount(); i++) {
            View field = fields.getChildAt(i);
            if (active && refreshView.isRefreshing() && (field instanceof EditText || field instanceof CheckBox)) continue;
            field.setEnabled(!active);
        }
    }

    void page(Page next, Runnable parent) {
        View focused = getCurrentFocus();
        if (focused instanceof EditText) {
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(
                    focused.getWindowToken(), 0);
        }
        back = parent;
        page = next;
        forms.leave();
        refreshView.setAction(token != null && (next == Page.PROFILE || next == Page.EDIT || next == Page.NOTIFICATIONS)
                ? this::readCurrent : null);
        boolean root = next == Page.LOGIN || next == Page.PROFILE;
        if (tabs != null) {
            tabs.setVisibility(root ? View.VISIBLE : View.GONE);
        }
        setTitle(tabs != null && root ? R.string.foghub_name : next.title);
        fields.removeAllViews();
        draftFields.clear();
        status.setVisibility(View.GONE);
        scroll.scrollTo(0, 0);
        FogHubTv.focusInto(fields, tabs != null && tabs.getVisibility() == View.VISIBLE ? tabs::requestTabFocus : null);
        fields.post(() -> getWindow().getDecorView().invalidate());
    }

    EditText field(int label, int inputType, String initial) {
        TextView caption = new TextView(this);
        caption.setText(label);
        FogHubTv.textSize(caption, 14, 18);
        fields.addView(caption);
        EditText input = new EditText(this);
        FogHubTv.textSize(input, 16, 20);
        input.setId(View.generateViewId());
        caption.setLabelFor(input.getId());
        input.setSingleLine(true);
        input.setInputType(inputType);
        input.setSaveEnabled(false);
        input.setText(initial);
        fields.addView(input);
        return input;
    }

    void rememberText(String key, EditText field) {
        String initial = field.getText().toString();
        rememberText(key, field, () -> initial);
    }

    void rememberText(String key, EditText field, Supplier<String> initial) {
        if (restoring(page)) {
            field.setText(pendingDraft.getString(key, initial.get()));
        }
        draftFields.add(state -> {
            // Bound the activity's saved-state transaction even for an exceptionally large paste.
            if (field.length() <= 16384 && !initial.get().contentEquals(field.getText())) {
                state.putString(key, field.getText().toString());
            }
        });
    }

    CheckBox check(String key, int label, boolean checked) {
        return check(key, label, () -> checked);
    }

    CheckBox check(String key, int label, BooleanSupplier initial) {
        CheckBox box = new CheckBox(this);
        box.setText(label);
        boolean checked = initial.getAsBoolean();
        box.setChecked(restoring(page) ? pendingDraft.getBoolean(key, checked) : checked);
        draftFields.add(state -> {
            if (box.isChecked() != initial.getAsBoolean()) {
                state.putBoolean(key, box.isChecked());
            }
        });
        box.setMinHeight(FogHubTv.pick(this, 48, 60));
        if (FogHubTv.isTv(this)) FogHubTv.textSize(box, 14, 18);
        fields.addView(box);
        return box;
    }

    private boolean restoring(Page target) {
        return pendingDraft != null && target.name().equals(pendingDraft.getString("page"));
    }

    private Page savedPage() {
        for (Page target : Page.values()) {
            if (restoring(target)) {
                return target;
            }
        }
        return Page.LOGIN;
    }

    void draftRestored() {
        pendingDraft = null;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("changedOwner", owner);
        out.putIntArray(CHANGED_PCS, pcIds(changedPcs));
        if (pendingDraft != null) {
            out.putBundle("foghub.draft", pendingDraft);
            return;
        }
        Bundle draft = new Bundle();
        // A registration awaiting its reply may already have created the account.
        Page target = busy && activeEndpoint == Endpoint.REGISTER ? Page.LOGIN : page;
        draft.putString("page", target.name());
        if (user != null) {
            draft.putString("owner", user.optString("login"));
            draft.putString("revision", owner);
        }
        if (target == page) {
            for (Consumer<Bundle> save : draftFields) {
                save.accept(draft);
            }
        }
        out.putBundle("foghub.draft", draft);
    }

    void note(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        FogHubTv.textSize(view, 14, 18);
        view.setPadding(0, dp(4), 0, dp(12));
        fields.addView(view);
    }

    void button(int label, Runnable action) {
        addButton(new Button(this), label, action);
    }

    void link(int label, Runnable action) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        if (FogHubTv.isTv(this)) {
            // A borderless button has no background, so a remote would show no focus at all.
            button.setBackground(FogHubTv.card(this, 0));
        }
        addButton(button, label, action);
    }

    private void addButton(Button button, int label, Runnable action) {
        button.setAllCaps(false);
        button.setText(label);
        button.setMinHeight(FogHubTv.pick(this, 48, 58));
        FogHubTv.textSize(button, 14, 18);
        button.setOnClickListener(v -> action.run());
        fields.addView(button);
    }

    private void submitOnDone(EditText field, Runnable action) {
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        field.setOnEditorActionListener((v, id, event) -> {
            if (id != EditorInfo.IME_ACTION_DONE || busy) {
                return false;
            }
            action.run();
            return true;
        });
    }

    void error(String message) {
        status.setText(message);
        status.setVisibility(View.VISIBLE);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void navigateBack() {
        pendingDraft = null;
        if (busy && (activeEndpoint == Endpoint.ME || activeEndpoint == Endpoint.NOTIFICATIONS)) {
            cancelRequest();
            setBusy(false);
        }
        if (back == null || busy) {
            finish();
        } else {
            back.run();
        }
    }

    @Override
    public void onBackPressed() {
        navigateBack();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // A remote has no pull gesture, so the menu key refreshes the visible page.
        if (keyCode == KeyEvent.KEYCODE_MENU && refreshView != null) {
            refreshView.start();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onPrepareOptionsMenu(Menu menu) {
        refreshView.addMenu(menu);
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            navigateBack();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void cancelRequest() {
        generation++;
        Call call = inFlight;
        if (call != null) {
            call.cancel();
        }
    }

    @Override
    protected void onDestroy() {
        cancelRequest();
        worker.shutdownNow();
        super.onDestroy();
    }
}
