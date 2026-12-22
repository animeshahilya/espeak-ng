package com.animeshahilya.espeakng.ui.preference;

import android.content.Context;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.core.widget.NestedScrollView;
import androidx.preference.MultiSelectListPreference;
import androidx.preference.PreferenceDialogFragmentCompat;

import com.animeshahilya.espeakng.ui.SettingsDialogs;
import com.google.android.material.checkbox.MaterialCheckBox;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/**
 * The choices of a {@link SwitchSetPreference} row as plain check boxes. The
 * platform's multi-choice list was dropped (2026-12-22): TalkBack called its
 * rows radio buttons, and testers could not swipe past its first one.
 */
public final class HeadingMultiSelectDialogFragment extends PreferenceDialogFragmentCompat {
    private static final String STATE_ON = "on";

    private final Set<String> mOn = new HashSet<>();

    public static HeadingMultiSelectDialogFragment newInstance(String key) {
        final HeadingMultiSelectDialogFragment fragment = new HeadingMultiSelectDialogFragment();
        final Bundle args = new Bundle(1);
        args.putString(ARG_KEY, key);
        fragment.setArguments(args);
        return fragment;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final ArrayList<String> saved = savedInstanceState == null ? null
                : savedInstanceState.getStringArrayList(STATE_ON);
        mOn.addAll(saved != null ? saved : ((MultiSelectListPreference) getPreference()).getValues());
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putStringArrayList(STATE_ON, new ArrayList<>(mOn));
    }

    @Override
    protected View onCreateDialogView(@NonNull Context context) {
        final MultiSelectListPreference preference = (MultiSelectListPreference) getPreference();
        final CharSequence[] entries = preference.getEntries();
        final CharSequence[] values = preference.getEntryValues();
        final LinearLayout column = SettingsDialogs.column(context);
        final float density = context.getResources().getDisplayMetrics().density;
        final LinearLayout page = SettingsDialogs.column(context);
        page.setPadding(0, 0, 0, 0);
        if (preference.getDialogMessage() != null) {
            // Its text is set by the superclass, by this id.
            final android.widget.TextView message = new android.widget.TextView(context);
            message.setId(android.R.id.message);
            message.setTextSize(16);
            message.setPadding(column.getPaddingLeft(), column.getPaddingTop(), column.getPaddingRight(), 0);
            page.addView(message);
        }
        for (int i = 0; i < entries.length; i++) {
            final String value = values[i].toString();
            final CheckBox box = new MaterialCheckBox(context);
            box.setText(entries[i]);
            box.setTextSize(16);
            box.setGravity(Gravity.CENTER_VERTICAL);
            box.setMinHeight((int) (48 * density + 0.5f));
            box.setPaddingRelative((int) (12 * density + 0.5f), 0, 0, 0);
            box.setChecked(mOn.contains(value));
            box.setOnCheckedChangeListener((b, on) -> {
                if (on) {
                    mOn.add(value);
                } else {
                    mOn.remove(value);
                }
            });
            final int row = i;
            describe(box, info -> info.setCollectionItemInfo(
                    AccessibilityNodeInfoCompat.CollectionItemInfoCompat.obtain(row, 1, 0, 1, false)));
            column.addView(box, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        describe(column, info -> info.setCollectionInfo(
                AccessibilityNodeInfoCompat.CollectionInfoCompat.obtain(entries.length, 1, false)));
        final NestedScrollView scroll = new NestedScrollView(context);
        page.addView(column);
        scroll.addView(page);
        return scroll;
    }

    private static void describe(View view, androidx.core.util.Consumer<AccessibilityNodeInfoCompat> details) {
        ViewCompat.setAccessibilityDelegate(view, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host, @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                details.accept(info);
            }
        });
    }

    @Override
    public void onStart() {
        super.onStart();
        if (getDialog() instanceof AlertDialog) {
            SettingsDialogs.markAlertTitleHeading((AlertDialog) getDialog());
        }
    }

    @Override
    public void onDialogClosed(boolean positiveResult) {
        final MultiSelectListPreference preference = (MultiSelectListPreference) getPreference();
        final Set<String> on = new HashSet<>(mOn);
        if (positiveResult && preference.callChangeListener(on)) {
            preference.setValues(on);
        }
    }
}
