package com.limelight.foghub;

import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;

import java.util.function.IntConsumer;

final class FogHubTabs extends LinearLayout {
    static final int GAMES = 0, PCS = 1, PROFILE = 2;
    private static final int[] LABELS = {R.string.foghub_games, R.string.foghub_pcs, R.string.foghub_catalog_profile};

    FogHubTabs(Context context, IntConsumer onTab) {
        super(context);
        for (int i = 0; i < LABELS.length; i++) {
            int tab = i;
            LinearLayout cell = new LinearLayout(context);
            cell.setOrientation(VERTICAL);
            TypedValue touch = new TypedValue();
            context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, touch, true);
            cell.setBackgroundResource(touch.resourceId);
            cell.setGravity(Gravity.BOTTOM);
            cell.setFocusable(true);
            cell.setContentDescription(context.getText(LABELS[i]));
            cell.setOnClickListener(v -> onTab.accept(tab));
            TextView label = new TextView(context);
            label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            label.setGravity(Gravity.CENTER);
            label.setText(LABELS[i]);
            label.setTextSize(14);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            cell.addView(label, new LayoutParams(-1, -2, 1));
            View line = new View(context);
            line.setBackgroundColor(FogHubDisplay.accent(context));
            cell.addView(line, -1, dp(2));
            cell.setMinimumHeight(dp(48));
            addView(cell, new LayoutParams(0, -2, 1));
        }
    }

    void select(int tab) {
        for (int i = 0; i < getChildCount(); i++) {
            LinearLayout cell = (LinearLayout) getChildAt(i);
            cell.setSelected(i == tab);
            cell.getChildAt(0).setAlpha(i == tab ? 1f : 0.75f);
            cell.getChildAt(1).setVisibility(i == tab ? VISIBLE : INVISIBLE);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
