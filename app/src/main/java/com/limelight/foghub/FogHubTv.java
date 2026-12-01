package com.limelight.foghub;

import android.app.UiModeManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

/**
 * Android TV support for the FogHub screens.
 *
 * The FogHub UI was written for touch: every interactive view relies on ripples and on content
 * being reachable by scrolling with a finger. A D-pad gives no feedback at all, so on TV
 * (a) every card, row and tab gets an explicit focus ring,
 * (b) pages put focus somewhere usable when they are shown,
 * (c) rows and text get bigger.
 */
final class FogHubTv {
    private FogHubTv() {
    }

    static boolean isTv(Context context) {
        UiModeManager manager = (UiModeManager) context.getSystemService(Context.UI_MODE_SERVICE);
        return manager != null && manager.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
    }

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    /** Phone value on touch devices, TV value when the user holds a remote. */
    static int pick(Context context, int phone, int tv) {
        return dp(context, isTv(context) ? tv : phone);
    }

    static void textSize(TextView view, float phoneSp, float tvSp) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, isTv(view.getContext()) ? tvSp : phoneSp);
    }

    static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    static int themeColor(Context context, int attribute, int fallback) {
        TypedValue value = new TypedValue();
        if (!context.getTheme().resolveAttribute(attribute, value, true) || value.data == 0) {
            return fallback;
        }
        return value.data;
    }

    static int background(Context context) {
        return themeColor(context, android.R.attr.colorBackground, 0xFF28282A);
    }

    private static GradientDrawable shape(Context context, int fill, int strokeColor, int strokeWidthDp, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(context, radiusDp));
        if (strokeColor != 0 && strokeWidthDp > 0) {
            drawable.setStroke(dp(context, strokeWidthDp), strokeColor);
        }
        return drawable;
    }

    /**
     * Background for a card, list row or tab: invisible at rest, accent ring when focused,
     * accent tint when selected (current tab) and when pressed by touch.
     */
    static Drawable card(Context context, int restFill) {
        int accent = FogHubDisplay.accent(context);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_focused, android.R.attr.state_selected},
                shape(context, withAlpha(accent, 0x33), accent, 2, 10));
        states.addState(new int[] {android.R.attr.state_focused},
                shape(context, withAlpha(accent, 0x22), accent, 2, 10));
        states.addState(new int[] {android.R.attr.state_pressed},
                shape(context, withAlpha(accent, 0x33), 0, 0, 10));
        states.addState(new int[] {android.R.attr.state_selected},
                shape(context, withAlpha(accent, 0x1A), withAlpha(accent, 0x66), 2, 10));
        states.addState(new int[] {}, shape(context, restFill, 0, 0, 10));
        return states;
    }

    /** Text colours that follow the {@link #card} background states. */
    static ColorStateList textColors(Context context, int rest) {
        int accent = FogHubDisplay.accent(context);
        return new ColorStateList(new int[][] {
                new int[] {android.R.attr.state_focused},
                new int[] {android.R.attr.state_selected},
                new int[] {},
        }, new int[] {Color.WHITE, accent, rest});
    }

    /** Grows the focused view slightly, which is the standard TV affordance. */
    static void attachFocusScale(View view) {
        if (!isTv(view.getContext())) {
            return;
        }
        view.setOnFocusChangeListener((v, focused) -> v.animate()
                .scaleX(focused ? 1.05f : 1f)
                .scaleY(focused ? 1.05f : 1f)
                .setDuration(120)
                .start());
    }

    /**
     * Puts D-pad focus on something usable inside a freshly built page. Does nothing when the
     * user already has focus on a live view, so refreshing a page does not move the cursor.
     */
    static void focusInto(ViewGroup page, Runnable fallback) {
        page.post(() -> {
            View focused = page.getRootView().findFocus();
            if (focused != null && focused.isAttachedToWindow() && isInside(page, focused)) {
                return;
            }
            View target = firstFocusable(page);
            if (target == null) {
                if (fallback != null) {
                    fallback.run();
                }
                return;
            }
            if (target instanceof android.widget.ListView list && list.getCount() > 0 && list.getSelectedItemPosition() < 0) {
                list.setSelection(0);
            }
            target.requestFocus();
        });
    }

    private static boolean isInside(ViewGroup parent, View child) {
        for (View view = child; view != null; ) {
            if (view == parent) {
                return true;
            }
            if (!(view.getParent() instanceof View)) {
                return false;
            }
            view = (View) view.getParent();
        }
        return false;
    }

    private static View firstFocusable(ViewGroup group) {
        // Buttons, rows and lists first: focusing an EditText pops the keyboard immediately,
        // which is not what a remote user expects when a page opens.
        for (int pass = 0; pass < 2; pass++) {
            View found = search(group, pass == 0);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static View search(ViewGroup group, boolean actionsOnly) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (child instanceof android.widget.ListView && child.isFocusable()) {
                return child;
            }
            boolean textField = child instanceof android.widget.EditText;
            if (child.isFocusable() && child.isClickable() && !(actionsOnly && textField)) {
                return child;
            }
            if (!actionsOnly && child.isFocusable() && textField) {
                return child;
            }
            if (child instanceof ViewGroup nested) {
                View found = search(nested, actionsOnly);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
