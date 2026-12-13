package com.animeshahilya.espeakng.ui.preference;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AttributeSet;

import androidx.preference.MultiSelectListPreference;

import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.util.TolerantPreferences;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Several on/off settings as one multi-choice row. Each choice's value is
 * the key of a boolean preference, which stays the stored form: the row
 * itself stores nothing, so the speech code, backups, presets and Tasker
 * keep reading the same switches. Keys whose default is on are listed in
 * {@link #setDefaultOn}.
 */
public class SwitchSetPreference extends MultiSelectListPreference {
    private final Set<String> mDefaultOn = new HashSet<>();

    public SwitchSetPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        setPersistent(false);
    }

    public SwitchSetPreference(Context context) {
        this(context, null);
    }

    public void setDefaultOn(String... keys) {
        mDefaultOn.clear();
        for (String key : keys) mDefaultOn.add(key);
        reload();
    }

    /** Re-reads the switches (after a restore or reset). */
    public void reload() {
        // Tolerant: a wrong-typed stored switch (damaged backup) must read
        // as its default, not throw while the screen is inflating.
        final SharedPreferences raw = getSharedPreferences();
        final SharedPreferences prefs = raw == null ? null
                : TolerantPreferences.of(raw);
        final CharSequence[] values = getEntryValues();
        if (prefs == null || values == null) return;
        final Set<String> on = new HashSet<>();
        for (CharSequence v : values) {
            final String key = v.toString();
            if (prefs.getBoolean(key, mDefaultOn.contains(key))) on.add(key);
        }
        super.setValues(on);
        updateSummary();
    }

    @Override
    protected void onAttachedToHierarchy(androidx.preference.PreferenceManager manager) {
        super.onAttachedToHierarchy(manager);
        reload();
    }

    @Override
    public void setValues(Set<String> values) {
        super.setValues(values);
        final SharedPreferences prefs = getSharedPreferences();
        final CharSequence[] all = getEntryValues();
        if (prefs != null && all != null) {
            final SharedPreferences.Editor editor = prefs.edit();
            for (CharSequence v : all) {
                editor.putBoolean(v.toString(), values.contains(v.toString()));
            }
            editor.apply();
        }
        updateSummary();
    }

    private void updateSummary() {
        final CharSequence[] entries = getEntries();
        final CharSequence[] values = getEntryValues();
        if (entries == null || values == null) return;
        final List<CharSequence> on = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            if (getValues().contains(values[i].toString())) on.add(entries[i]);
        }
        setSummary(on.isEmpty() ? getContext().getString(R.string.setting_off)
                : android.text.TextUtils.join(", ", on));
    }
}
