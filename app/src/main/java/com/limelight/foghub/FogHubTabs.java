package com.limelight.foghub;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;

import java.util.function.IntConsumer;

/**
 * Games / Computers / Profile tab bar.
 *
 * On a TV the bar is the primary navigation, so every cell is a real focusable button with an
 * accent focus ring, and the bar keeps an opaque background so scrolled content never shows
 * through or under it.
 */
final class FogHubTabs extends LinearLayout {
    static final int GAMES = 0, PCS = 1, PROFILE = 2;
    private static final int[] LABELS = {R.string.foghub_games, R.string.foghub_pcs, R.string.foghub_catalog_profile};

    private final IntConsumer onTab;
    private final View[] cells = new View[LABELS.length];
    private final TextView[] labels = new TextView[LABELS.length];
    private final View[] lines = new View[LABELS.length];
    private int selected = -1;

    FogHubTabs(Context context, IntConsumer onTab) {
        super(context);
        this.onTab = onTab;
        boolean tv = FogHubTv.isTv(context);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setBaselineAligned(false);
        setBackgroundColor(FogHubTv.background(context));
        int side = FogHubTv.pick(context, 8, 32);
        setPadding(side, FogHubTv.pick(context, 4, 8), side, FogHubTv.pick(context, 4, 8));
        // Keep the bar's own height out of the content's way (used instead of layout_weight maths).
        setMinimumHeight(FogHubTv.pick(context, 52, 64));

        for (int i = 0; i < LABELS.length; i++) {
            int tab = i;
            LinearLayout cell = new LinearLayout(context);
            cell.setOrientation(VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setFocusable(true);
            cell.setClickable(true);
            cell.setFocusableInTouchMode(false);
            cell.setContentDescription(context.getText(LABELS[i]));
            cell.setBackground(FogHubTv.card(context, 0));
            cell.setOnClickListener(v -> sel(tab));

            TextView label = new TextView(context);
            label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            label.setGravity(Gravity.CENTER);
            label.setText(LABELS[i]);
            FogHubTv.textSize(label, 14, 20);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            label.setTextColor(FogHubTv.textColors(context, 0xCCFFFFFF));
            label.setSingleLine(true);
            label.setPadding(0, FogHubTv.pick(context, 6, 8), 0, FogHubTv.pick(context, 6, 8));
            // On a TV the highlight should hug the caption like a real tab, not a third of the bar.
            cell.addView(label, new LayoutParams(tv ? -2 : -1, -2));

            View line = new View(context);
            line.setBackgroundColor(FogHubDisplay.accent(context));
            cell.addView(line, new LayoutParams(-1, FogHubTv.pick(context, 2, 3)));

            LayoutParams params;
            if (tv) {
                cell.setPadding(FogHubTv.dp(context, 26), 0, FogHubTv.dp(context, 26), 0);
                cell.setMinimumWidth(FogHubTv.dp(context, 96));
                params = new LayoutParams(-2, -2);
                params.setMarginEnd(FogHubTv.dp(context, 8));
            } else {
                params = new LayoutParams(0, -2, 1);
                int gap = FogHubTv.dp(context, 4);
                params.setMarginStart(gap);
                params.setMarginEnd(gap);
            }
            addView(cell, params);

            cells[i] = cell;
            labels[i] = label;
            lines[i] = line;
        }
        select(GAMES);
    }

    private void sel(int tab) {
        if (tab == selected) {
            return;
        }
        onTab.accept(tab);
    }

    void select(int tab) {
        selected = tab;
        for (int i = 0; i < getChildCount(); i++) {
            View cell = cells[i];
            cell.setSelected(i == tab);
            labels[i].setSelected(i == tab);
            labels[i].setAlpha(i == tab ? 1f : 0.8f);
            lines[i].setVisibility(i == tab ? VISIBLE : INVISIBLE);
        }
    }

    /** Used by pages that have just been rebuilt and lost their focus. */
    void requestTabFocus() {
        View cell = cells[selected < 0 ? 0 : selected];
        if (cell != null) {
            cell.post(cell::requestFocus);
        }
    }

    @Override
    public void setVisibility(int visibility) {
        super.setVisibility(visibility);
        if (visibility != VISIBLE) {
            for (View cell : cells) {
                if (cell != null && cell.hasFocus()) {
                    cell.clearFocus();
                }
            }
        }
    }
}
