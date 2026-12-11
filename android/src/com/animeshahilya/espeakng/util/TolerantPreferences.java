/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

package com.animeshahilya.espeakng.util;

import android.content.SharedPreferences;
import android.util.Log;

import java.util.Map;
import java.util.Set;

/**
 * Settings as the speech path reads them: a value stored with the wrong
 * type (a hand-edited or damaged backup, a setting whose type changed
 * between versions) reads as unset, i.e. its default, instead of throwing
 * ClassCastException out of onSynthesizeText - which silenced every
 * utterance until the setting was reset. Everything else delegates.
 */
public final class TolerantPreferences implements SharedPreferences {
    private static final String TAG = "TolerantPreferences";
    private final SharedPreferences mPrefs;

    private TolerantPreferences(SharedPreferences prefs) {
        mPrefs = prefs;
    }

    public static SharedPreferences of(SharedPreferences prefs) {
        return prefs instanceof TolerantPreferences ? prefs : new TolerantPreferences(prefs);
    }

    /** The wrapped store, for identity comparisons across {@link #of} wrappers. */
    public static SharedPreferences unwrap(SharedPreferences prefs) {
        return prefs instanceof TolerantPreferences ? ((TolerantPreferences) prefs).mPrefs : prefs;
    }

    /** A string setting, or {@code defValue} when unset or stored with the wrong type. */
    public static String stringOr(SharedPreferences prefs, String key, String defValue) {
        try {
            final String value = prefs.getString(key, null);
            return value != null ? value : defValue;
        } catch (ClassCastException e) {
            wrongType(key, e);
            return defValue;
        }
    }

    /** An integer stored as a string, or {@code defValue} when unset or unparsable. */
    public static int intOr(SharedPreferences prefs, String key, int defValue) {
        try {
            final String value = prefs.getString(key, null);
            return value != null ? Integer.parseInt(value) : defValue;
        } catch (ClassCastException | NumberFormatException e) {
            return defValue;
        }
    }

    /**
     * A stored percent (50-200, clamped), or {@code fallback} unclamped when
     * unset or unparsable - callers use fallback 0 as their own sentinel.
     */
    public static int percentOr(SharedPreferences prefs, String key, int fallback) {
        try {
            final String value = prefs.getString(key, null);
            if (value == null || value.isEmpty()) {
                return fallback;
            }
            return Math.max(50, Math.min(200, Integer.parseInt(value)));
        } catch (ClassCastException | NumberFormatException e) {
            return fallback;
        }
    }

    /** Warned once per setting: this runs several times per utterance. Bounded to avoid leaks. */
    private static final int MAX_WARNED_KEYS = 128;
    private static final Set<String> sWarned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void wrongType(String key, ClassCastException e) {
        if (sWarned.size() >= MAX_WARNED_KEYS) {
            return;
        }
        if (sWarned.add(key)) {
            Log.w(TAG, "Setting " + key + " has the wrong type; using its default", e);
        }
    }

    @Override
    public String getString(String key, String defValue) {
        try {
            return mPrefs.getString(key, defValue);
        } catch (ClassCastException e) {
            wrongType(key, e);
            return defValue;
        }
    }

    @Override
    public Set<String> getStringSet(String key, Set<String> defValues) {
        try {
            Set<String> v = mPrefs.getStringSet(key, defValues);
            return v == null ? defValues : new java.util.HashSet<String>(v);
        } catch (ClassCastException e) {
            wrongType(key, e);
            return defValues;
        }
    }

    @Override
    public int getInt(String key, int defValue) {
        try {
            return mPrefs.getInt(key, defValue);
        } catch (ClassCastException e) {
            wrongType(key, e);
            return defValue;
        }
    }

    @Override
    public long getLong(String key, long defValue) {
        try {
            return mPrefs.getLong(key, defValue);
        } catch (ClassCastException e) {
            wrongType(key, e);
            return defValue;
        }
    }

    @Override
    public float getFloat(String key, float defValue) {
        try {
            return mPrefs.getFloat(key, defValue);
        } catch (ClassCastException e) {
            wrongType(key, e);
            return defValue;
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        try {
            return mPrefs.getBoolean(key, defValue);
        } catch (ClassCastException e) {
            wrongType(key, e);
            return defValue;
        }
    }

    @Override
    public Map<String, ?> getAll() {
        try {
            Map<String, ?> all = mPrefs.getAll();
            return all == null ? java.util.Collections.<String, Object>emptyMap()
                    : new java.util.HashMap<String, Object>(all);
        } catch (ClassCastException | NullPointerException e) {
            Log.w(TAG, "Settings store unreadable; using empty defaults", e);
            return java.util.Collections.<String, Object>emptyMap();
        }
    }

    @Override
    public boolean contains(String key) {
        try {
            return mPrefs.contains(key);
        } catch (ClassCastException e) {
            wrongType(key, e);
            return false;
        }
    }

    @Override
    public Editor edit() {
        return mPrefs.edit();
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        mPrefs.registerOnSharedPreferenceChangeListener(listener);
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        mPrefs.unregisterOnSharedPreferenceChangeListener(listener);
    }
}

