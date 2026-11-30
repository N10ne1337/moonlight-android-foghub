package com.limelight.foghub;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;

import com.limelight.R;

/** A pull at the top of the current FogHub page runs the same read as its overflow action. */
final class FogHubRefresh extends FrameLayout {
    private final View content;
    private final ProgressBar indicator;
    private final int slop, distance;
    private float downX, downY;
    private boolean tracking, dragging, busy, refreshing;
    private Runnable action;

    static FogHubRefresh wrap(View content) {
        ViewGroup parent = (ViewGroup) content.getParent();
        int index = parent.indexOfChild(content);
        ViewGroup.LayoutParams layout = content.getLayoutParams();
        parent.removeViewAt(index);
        FogHubRefresh refresh = new FogHubRefresh(content, layout.height == LayoutParams.WRAP_CONTENT);
        parent.addView(refresh, index, layout);
        return refresh;
    }

    private FogHubRefresh(View content, boolean wrapHeight) {
        super(content.getContext());
        this.content = content;
        addView(content, new LayoutParams(-1, wrapHeight ? -2 : -1));
        slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        distance = dp(64);
        indicator = new ProgressBar(getContext(), null, android.R.attr.progressBarStyleSmall);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        TypedValue background = new TypedValue();
        getContext().getTheme().resolveAttribute(android.R.attr.colorBackground, background, true);
        circle.setColor(background.data);
        indicator.setBackground(circle);
        int pad = dp(8);
        indicator.setPadding(pad, pad, pad, pad);
        indicator.setElevation(dp(3));
        indicator.setContentDescription(getResources().getString(R.string.foghub_refresh_page));
        indicator.setVisibility(GONE);
        addView(indicator, new LayoutParams(dp(42), dp(42), Gravity.TOP | Gravity.CENTER_HORIZONTAL));
    }

    void setAction(Runnable action) {
        this.action = action;
        setBusy(false);
        updateMenu();
    }

    void setBusy(boolean value) {
        boolean changed = busy != value || refreshing && !value;
        busy = value;
        if (!value) {
            tracking = dragging = refreshing = false;
            indicator.setVisibility(GONE);
        }
        if (changed) updateMenu();
    }

    boolean isBusy() { return busy || refreshing; }

    boolean isRefreshing() {
        return refreshing;
    }

    void start() {
        if (action == null || busy || refreshing) return;
        refreshing = true;
        showPull(1);
        updateMenu();
        action.run();
    }

    void addMenu(Menu menu) {
        menu.removeItem(R.string.foghub_refresh_page);
        if (action == null) return;
        MenuItem item = menu.add(Menu.NONE, R.string.foghub_refresh_page, Menu.CATEGORY_SECONDARY,
                R.string.foghub_refresh_page);
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        item.setEnabled(!busy && !refreshing);
        item.setOnMenuItemClickListener(selected -> { start(); return true; });
    }

    private void updateMenu() {
        if (getContext() instanceof Activity activity) activity.invalidateOptionsMenu();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static boolean scrolled(View view) {
        if (view instanceof AbsListView || view instanceof ScrollView) return view.canScrollVertically(-1);
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child.getVisibility() == VISIBLE && scrolled(child)) return true;
            }
        }
        return false;
    }

    private void move(MotionEvent event) {
        if (!tracking) return;
        float dx = Math.abs(event.getX() - downX);
        float dy = event.getY() - downY;
        if (!dragging && (dx > slop && dx >= dy || dy < -slop || scrolled(content))) {
            tracking = false;
            return;
        }
        if (dy > slop) dragging = true;
        if (dragging) showPull(Math.max(0, Math.min(1, (dy - slop) / distance)));
    }

    private void showPull(float amount) {
        indicator.setVisibility(VISIBLE);
        indicator.setAlpha(0.4f + 0.6f * amount);
        indicator.setTranslationY(-dp(42) + dp(52) * amount);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                dragging = false;
                tracking = action != null && !busy && !refreshing && !scrolled(content);
                downX = event.getX();
                downY = event.getY();
            }
            case MotionEvent.ACTION_MOVE -> move(event);
            case MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_DOWN -> tracking = false;
        }
        return dragging;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!tracking && !dragging) return super.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE -> move(event);
            case MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                boolean pulled = event.getActionMasked() == MotionEvent.ACTION_UP && dragging &&
                        event.getY() - downY >= distance + slop;
                tracking = dragging = false;
                indicator.setVisibility(GONE);
                if (pulled) start();
            }
        }
        return true;
    }
}
