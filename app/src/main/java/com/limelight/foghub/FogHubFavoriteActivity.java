package com.limelight.foghub;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.Menu;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.limelight.R;
import com.limelight.foghub.FogHubApi.ApiException;
import com.limelight.foghub.FogHubApi.Endpoint;
import com.limelight.utils.UiHelper;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Call;

public final class FogHubFavoriteActivity extends Activity {
    private static final String PC = "foghub.favorite.pc", NAME = "foghub.favorite.name", OWNER = "foghub.favorite.owner";
    private static final int SIGN_IN = 1;
    private static final InputFilter[] NOTE_LIMIT = {(source, start, end, dest, left, right) ->
            FogHubDisplay.limitText(FogHubFavorite.MAX_NOTE, source, start, end, dest, left, right)};
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile int generation;
    private volatile Call inFlight;
    private FogHubSession session;
    private Runnable stopObserving;
    private int pcId;
    private String owner;
    private boolean started, signingIn, busy;
    private boolean loaded, checking, pendingWrite, changed, bindingNote;
    private FogHubDraft<String> noteDraft = new FogHubDraft<>(null);
    private String pendingNote, writeError;
    private EditText note;
    private TextView message, counter;
    private Button submit, remove;
    private View fields, progress;
    private FogHubRefresh refreshView;
    private Button refreshButton;

    public static Intent forPc(Context context, int pcId, String pcName) {
        return new Intent(context, FogHubFavoriteActivity.class).putExtra(PC, pcId).putExtra(NAME, pcName)
                .putExtra(OWNER, new FogHubSession(context).revision());
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        UiHelper.setLocale(this);
        pcId = getIntent().getIntExtra(PC, 0);
        session = new FogHubSession(this);
        owner = state == null ? getIntent().getStringExtra(OWNER) : state.getString(OWNER);
        if (state != null) {
            signingIn = state.getBoolean("signingIn");
            loaded = state.getBoolean("loaded");
            noteDraft.saved = state.getString("savedNote");
            noteDraft.value = state.getString("draft", noteDraft.saved);
            noteDraft.conflict = state.getBoolean("noteConflict");
            pendingWrite = state.getBoolean("pendingWrite");
            pendingNote = state.getString("pendingNote");
            changed = state.getBoolean("changed");
            updateResult();
        }
        if (pcId <= 0 || (owner != null && !owner.equals(session.revision()))) {
            finish();
            return;
        }
        String name = getIntent().getStringExtra(NAME);
        setTitle(getString(R.string.foghub_favorite_title,
                name == null || name.isEmpty() ? getString(R.string.foghub_pc_number, pcId) : name));
        setContentView(R.layout.foghub_favorite_editor);
        refreshView = FogHubRefresh.wrap(findViewById(R.id.foghub_favorite_scroll));
        refreshButton = findViewById(R.id.foghub_favorite_refresh);
        refreshButton.setVisibility(getActionBar() == null ? View.VISIBLE : View.GONE);
        refreshButton.setOnClickListener(v -> refreshView.start());
        note = findViewById(R.id.foghub_favorite_input);
        message = findViewById(R.id.foghub_favorite_message);
        counter = findViewById(R.id.foghub_favorite_count);
        fields = findViewById(R.id.foghub_favorite_fields);
        progress = findViewById(R.id.foghub_favorite_progress);
        submit = findViewById(R.id.foghub_favorite_submit);
        remove = findViewById(R.id.foghub_favorite_delete);
        FogHubDisplay.primary(submit);
        note.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void afterTextChanged(Editable s) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                String value = s.toString();
                if (!bindingNote) {
                    boolean hadConflict = noteDraft.conflict;
                    noteDraft.edit(value.isEmpty() && noteDraft.saved == null ? null : value);
                    if (hadConflict && !noteDraft.conflict) showMessage(null);
                }
                updateNoteActions(value);
            }
        });
        remove.setOnClickListener(v -> write(null));
        findViewById(R.id.foghub_favorite_cancel).setOnClickListener(v -> finish());
    }

    @Override protected void onStart() {
        super.onStart();
        if (isFinishing()) return;
        started = true;
        stopObserving = session.observeRevision(() -> {
            if (!signingIn && !Objects.equals(owner, session.revision())) finish();
        });
        if (signingIn) return;
        if (owner == null) signIn();
        else {
            refreshView.setAction(() -> request(false));
            request(false);
        }
    }

    private void signIn() {
        signingIn = true;
        refreshView.setAction(null);
        changed |= pendingWrite;
        loaded = checking = pendingWrite = false;
        owner = pendingNote = writeError = null;
        noteDraft = new FogHubDraft<>(null);
        note.setText("");
        waiting();
        updateResult();
        startActivityForResult(new Intent(this, FogHubActivity.class).putExtra(FogHubActivity.FOR_SIGN_IN, true), SIGN_IN);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != SIGN_IN || !signingIn) return;
        signingIn = false;
        owner = session.revision();
        if (resultCode != RESULT_OK || owner == null) finish();
        else if (started) {
            refreshView.setAction(() -> request(false));
            request(false);
        }
    }

    private boolean canRequest() {
        if (!started || busy || signingIn || isFinishing()) return false;
        if (owner != null && owner.equals(session.revision())) return true;
        finish();
        return false;
    }

    private void write(String desiredNote) {
        if (!loaded || pendingWrite || Objects.equals(desiredNote, noteDraft.saved) || !canRequest()) return;
        checking = true;
        pendingNote = desiredNote;
        request(false);
    }

    private void request(boolean write) {
        if (!canRequest()) return;
        busy = true;
        refreshView.setBusy(true);
        waiting();
        int sequence = ++generation;
        String revision = owner;
        JSONObject body = write ? FogHubFavorite.body(pcId, pendingNote) : null;
        io.execute(() -> {
            Call call = null;
            try {
                if (sequence != generation || !revision.equals(session.revision())) return;
                String token = session.read();
                if (token == null) {
                    deliver(sequence, this::signIn);
                    return;
                }
                call = write ? FogHubApi.get().call(Endpoint.SET_PC_FAVORITE, token, body)
                        : FogHubApi.get().call(Endpoint.PC_FAVORITE_INFO, token, null,
                                Collections.singletonMap("id", String.valueOf(pcId)));
                inFlight = call;
                if (sequence != generation || !revision.equals(session.revision())) return;
                JSONObject response = FogHubApi.parse(call.execute());
                deliver(sequence, () -> received(write, response));
            } catch (IOException failure) {
                boolean storage = call == null;
                deliver(sequence, () -> failed(write, failure, storage));
            } finally {
                inFlight = null;
            }
        });
    }

    private void deliver(int sequence, Runnable action) {
        runOnUiThread(() -> {
            if (sequence != generation || isFinishing()) return;
            busy = false;
            if (canRequest()) action.run();
            if (!busy) {
                refreshView.setBusy(false);
                refreshButton.setEnabled(!signingIn && !pendingWrite && !checking);
            }
        });
    }

    private void received(boolean write, JSONObject data) {
        if (write) {
            if (FogHubFavorite.confirmed(data, pendingNote)) saved();
            else request(false);
            return;
        }
        JSONObject pc = data.optJSONObject("pc");
        if (pc == null || pc.optLong("id") != pcId) {
            retry(getString(R.string.foghub_invalid_response));
            return;
        }
        String name = FogHubDisplay.text(pc, "name");
        if (!name.isEmpty()) setTitle(getString(R.string.foghub_favorite_title, name));
        String current = FogHubFavorite.note(data, "favorite_comment");
        if ((pendingWrite || checking) && Objects.equals(pendingNote, current)) {
            saved();
            return;
        }
        boolean staleAction = checking && noteDraft.conflictsWith(current, pendingNote);
        if (loaded && !Objects.equals(noteDraft.saved, current)) changed = true;
        noteDraft.refresh(current);
        if (checking) {
            checking = false;
            if (!staleAction) {
                pendingWrite = true;
                updateResult();
                request(true);
                return;
            }
            // Removing a favorite would also remove its externally edited note.
            noteDraft.conflict = true;
        }
        String notice = writeError;
        if (pendingWrite && notice == null) notice = getString(R.string.foghub_favorite_unconfirmed);
        if (noteDraft.conflict) {
            notice = current == null ? getString(R.string.foghub_favorite_removed_elsewhere)
                    : getString(R.string.foghub_favorite_note_conflict, current.isEmpty()
                        ? getString(R.string.foghub_favorite_no_note) : current);
        }
        pendingWrite = false;
        pendingNote = writeError = null;
        loaded = true;
        updateResult();
        setFinishOnTouchOutside(true);
        progress.setVisibility(View.GONE);
        showMessage(notice);
        fields.setVisibility(View.VISIBLE);
        note.setEnabled(true);
        remove.setEnabled(true);
        submit.setText(current == null ? R.string.foghub_favorite_add : R.string.foghub_save_changes);
        submit.setOnClickListener(v -> write(note.getText().toString()));
        submit.setVisibility(View.VISIBLE);
        remove.setVisibility(current == null ? View.GONE : View.VISIBLE);
        // Preserve a longer note returned by the server until the user edits it.
        note.setFilters(new InputFilter[0]);
        bindingNote = true;
        String shown = noteDraft.value == null ? "" : noteDraft.value;
        if (!shown.contentEquals(note.getText())) note.setText(shown);
        bindingNote = false;
        note.setFilters(NOTE_LIMIT);
        updateNoteActions(shown);
    }

    private void saved() {
        changed = true;
        pendingWrite = false;
        updateResult();
        Toast.makeText(this, pendingNote == null ? R.string.foghub_favorite_removed
                : R.string.foghub_favorite_saved, Toast.LENGTH_SHORT).show();
        finish();
    }

    private void failed(boolean write, IOException failure, boolean storage) {
        String error = getString(storage ? R.string.foghub_storage_error : R.string.foghub_request_failed);
        if (failure instanceof ApiException api) {
            if (api.status == 401) {
                if (write) pendingWrite = false;
                signIn();
                return;
            }
            error = api.status >= 200 && api.status < 300 ? getString(R.string.foghub_invalid_response) : api.getMessage();
            if (write && api.status >= 400 && api.status < 500) writeError = error;
        }
        if (write) request(false);
        else retry(error);
    }

    private void waiting() {
        setFinishOnTouchOutside(!pendingWrite);
        refreshButton.setEnabled(false);
        progress.setVisibility(refreshView.isRefreshing() ? View.GONE : View.VISIBLE);
        if (loaded && !signingIn && fields.getVisibility() == View.VISIBLE) {
            // Keep the tap targets in place until the server confirms the change.
            note.setEnabled(refreshView.isRefreshing() && !pendingWrite && !checking);
            submit.setEnabled(false);
            remove.setEnabled(false);
        } else {
            fields.setVisibility(View.GONE);
            submit.setVisibility(View.GONE);
            remove.setVisibility(View.GONE);
        }
        showMessage(null);
    }

    private void retry(String error) {
        checking = false;
        if (!pendingWrite) pendingNote = null;
        progress.setVisibility(View.GONE);
        if (!pendingWrite && loaded && fields.getVisibility() == View.VISIBLE) {
            showMessage(error);
            note.setEnabled(true);
            remove.setEnabled(true);
            updateNoteActions(note.getText().toString());
            return;
        }
        remove.setVisibility(View.GONE);
        showMessage(error);
        submit.setText(R.string.foghub_retry);
        submit.setEnabled(true);
        submit.setVisibility(View.VISIBLE);
        submit.setOnClickListener(v -> request(false));
    }

    private void updateNoteActions(String value) {
        int length = value.codePointCount(0, value.length());
        counter.setText(getString(R.string.foghub_history_character_count, length, FogHubFavorite.MAX_NOTE));
        submit.setEnabled(!busy && length <= FogHubFavorite.MAX_NOTE && (noteDraft.saved == null || noteDraft.dirty()));
    }

    @Override public boolean onPrepareOptionsMenu(Menu menu) {
        if (refreshView != null) refreshView.addMenu(menu);
        return super.onPrepareOptionsMenu(menu);
    }

    private void showMessage(String text) {
        message.setText(text);
        message.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    private void updateResult() {
        setResult(changed || pendingWrite ? RESULT_OK : RESULT_CANCELED);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString(OWNER, owner);
        state.putBoolean("signingIn", signingIn);
        // A legacy note can exceed today's input limit. Reload large values from FogHub.
        int maxSavedLength = FogHubFavorite.MAX_NOTE * 2;
        if (noteDraft.saved == null || noteDraft.saved.length() <= maxSavedLength) {
            state.putBoolean("loaded", loaded);
            state.putString("savedNote", noteDraft.saved);
        }
        if (noteDraft.dirty() && noteDraft.value != null && noteDraft.value.length() <= maxSavedLength) {
            state.putString("draft", noteDraft.value);
        }
        state.putBoolean("noteConflict", noteDraft.conflict);
        state.putBoolean("pendingWrite", pendingWrite);
        if (pendingWrite) state.putString("pendingNote", pendingNote);
        state.putBoolean("changed", changed);
    }

    private void cancel() {
        generation++;
        Call call = inFlight;
        if (call != null) call.cancel();
        busy = false;
        if (refreshView != null) refreshView.setBusy(false);
    }

    @Override public void finish() {
        cancel();
        super.finish();
    }

    @Override protected void onStop() {
        started = false;
        checking = false;
        if (!pendingWrite) pendingNote = null;
        if (stopObserving != null) {
            stopObserving.run();
            stopObserving = null;
        }
        cancel();
        super.onStop();
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }
}
