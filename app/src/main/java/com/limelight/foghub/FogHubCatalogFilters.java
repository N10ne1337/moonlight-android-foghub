package com.limelight.foghub;

import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.text.method.DigitsKeyListener;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import com.limelight.R;

import java.math.BigDecimal;
import java.text.DecimalFormatSymbols;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Widgets and the editable draft of the catalog's current filter screen. */
final class FogHubCatalogFilters {
    private final FogHubCatalogActivity host;
    private final LinearLayout body;
    private final ScrollView scroll;
    private final Button reset, apply;
    private Spinner collection, order;
    private Button region;
    private EditText name, ping, price, rating;
    private int regionId;

    FogHubCatalogFilters(FogHubCatalogActivity host, View root) {
        this.host = host;
        body = root.findViewById(R.id.foghub_filter_fields);
        scroll = root.findViewById(R.id.foghub_filter_scroll);
        reset = root.findViewById(R.id.foghub_filter_reset);
        apply = root.findViewById(R.id.foghub_filter_apply);
        FogHubDisplay.primary(apply);
    }

    void games(String query, int mode, Bundle draft, int maxQuery, BiConsumer<String, Integer> submit) {
        name = new EditText(host);
        name.setSingleLine();
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(maxQuery)});
        field(R.string.foghub_catalog_any_name, name);
        name.setText(draft.getString("query", query));
        collection = choices(R.string.foghub_catalog_collection, host.getResources().getStringArray(R.array.foghub_game_modes));
        collection.setSelection(draft.getInt("mode", mode));
        reset.setOnClickListener(v -> { name.setText(""); collection.setSelection(0); });
        apply.setOnClickListener(v -> submit.accept(name.getText().toString(), collection.getSelectedItemPosition()));
        restoreScroll(draft);
    }

    void computers(FogHubPcFilter filter, String regionName, Bundle draft, Runnable chooseRegion,
                   Consumer<FogHubPcFilter> submit) {
        region = new Button(host, null, android.R.attr.spinnerStyle);
        region.setAllCaps(false);
        region.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        field(R.string.foghub_catalog_region, region);
        selectRegion(draft.getInt("region", filter.region), regionName);
        region.setOnClickListener(v -> chooseRegion.run());
        ping = number(R.string.foghub_catalog_max_ping, false, draft.getString("ping", filter.maxPing < 0 ? "" : String.valueOf(filter.maxPing)),
                "10", "20", "30", "50", "100");
        price = number(R.string.foghub_catalog_max_price, true, draft.getString("price", filter.maxPrice < 0 ? "" : localized(BigDecimal.valueOf(filter.maxPrice, 2))),
                "30", "50", "80", "100", "150");
        rating = number(R.string.foghub_catalog_min_rating, true, draft.getString("rating", filter.minRating < 0 ? "" : localized(BigDecimal.valueOf(filter.minRating))),
                "3", "4", localized(BigDecimal.valueOf(4.5)), localized(BigDecimal.valueOf(4.8)), "5");
        order = choices(R.string.foghub_catalog_order, host.getResources().getStringArray(R.array.foghub_pc_orders));
        order.setSelection(draft.getInt("order", filter.order.ordinal()));
        reset.setOnClickListener(v -> {
            selectRegion(0, host.getString(R.string.foghub_all_regions));
            order.setSelection(0);
            for (EditText field : new EditText[]{ping, price, rating}) { field.setText(""); field.setError(null); }
        });
        apply.setOnClickListener(v -> {
            long delay = boundary(ping, 0, Integer.MAX_VALUE);
            long kopeks = boundary(price, 2, Long.MAX_VALUE);
            BigDecimal stars = decimal(rating);
            if (stars != null && (stars.signum() < 0 || stars.compareTo(BigDecimal.valueOf(5)) > 0)) {
                rating.setError(host.getString(R.string.foghub_catalog_rating_invalid));
            }
            if (delay == -2 || kopeks == -2 || rating.getError() != null) return;
            submit.accept(new FogHubPcFilter(regionId, (int) delay, kopeks, stars == null ? -1 : stars.doubleValue(),
                    FogHubPcFilter.Order.values()[order.getSelectedItemPosition()]));
        });
        restoreScroll(draft);
    }

    private void restoreScroll(Bundle draft) {
        int y = draft.getInt("scroll");
        if (y != 0) scroll.post(() -> scroll.scrollTo(0, y));
    }

    private String localized(BigDecimal value) {
        char separator = DecimalFormatSymbols.getInstance(host.getResources().getConfiguration().locale).getDecimalSeparator();
        return value.stripTrailingZeros().toPlainString().replace('.', separator);
    }

    private void field(int title, View control) {
        TextView label = new TextView(host);
        label.setText(title);
        label.setTextSize(15);
        label.setPadding(0, host.dp(12), 0, 0);
        control.setId(View.generateViewId());
        label.setLabelFor(control.getId());
        control.setMinimumHeight(host.dp(48));
        body.addView(label, -1, -2);
        body.addView(control, -1, -2);
    }

    private Spinner choices(int title, String[] items) {
        Spinner spinner = new Spinner(host);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(host, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        field(title, spinner);
        return spinner;
    }

    private EditText number(int label, boolean decimal, String value, String... suggestions) {
        AutoCompleteTextView input = new AutoCompleteTextView(host);
        input.setSingleLine();
        input.setKeyListener(DigitsKeyListener.getInstance(decimal ? "0123456789.," : "0123456789"));
        input.setRawInputType(InputType.TYPE_CLASS_NUMBER | (decimal ? InputType.TYPE_NUMBER_FLAG_DECIMAL : 0));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24)});
        input.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        input.setHint(R.string.foghub_catalog_unlimited);
        input.setThreshold(1);
        input.setAdapter(new ArrayAdapter<>(host, android.R.layout.simple_dropdown_item_1line, suggestions));
        input.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, android.R.drawable.arrow_down_float, 0);
        input.setText(value, false);
        input.setOnClickListener(v -> input.showDropDown());
        field(label, input);
        return input;
    }

    private BigDecimal decimal(EditText field) {
        field.setError(null);
        String value = field.getText().toString().trim();
        if (value.isEmpty()) return null;
        try {
            return new BigDecimal(value.replace(',', '.'));
        } catch (NumberFormatException e) {
            field.setError(host.getString(R.string.foghub_catalog_number_invalid));
            return null;
        }
    }

    private long boundary(EditText input, int scale, long max) {
        BigDecimal value = decimal(input);
        if (value == null) return input.getError() == null ? -1 : -2;
        try {
            long result = value.movePointRight(scale).longValueExact();
            if (result >= 0 && result <= max) return result;
        } catch (ArithmeticException ignored) {}
        input.setError(host.getString(R.string.foghub_catalog_number_invalid));
        return -2;
    }

    int selectedRegion() {
        return regionId;
    }

    void selectRegion(int id, String name) {
        regionId = id;
        region.setText(name);
    }

    Bundle save() {
        Bundle state = new Bundle();
        state.putInt("scroll", scroll.getScrollY());
        if (collection != null) {
            state.putInt("mode", collection.getSelectedItemPosition());
            state.putString("query", name.getText().toString());
        } else {
            state.putInt("region", regionId);
            state.putString("regionName", region.getText().toString());
            state.putString("ping", ping.getText().toString());
            state.putString("price", price.getText().toString());
            state.putString("rating", rating.getText().toString());
            state.putInt("order", order.getSelectedItemPosition());
        }
        return state;
    }
}
