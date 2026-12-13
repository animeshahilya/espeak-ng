package com.animeshahilya.espeakng.ui.preference;

import android.os.Bundle;

import androidx.appcompat.app.AlertDialog;
import androidx.preference.MultiSelectListPreferenceDialogFragmentCompat;

import com.animeshahilya.espeakng.ui.SettingsDialogs;

/**
 * The framework multi-choice dialog (including {@link SwitchSetPreference}
 * rows) with the app's dialog-title treatment: heading semantics plus
 * accessibility focus on the title when a screen reader is on, like every
 * custom preference dialog ({@link ButtonDialogFragment}).
 */
public final class HeadingMultiSelectDialogFragment extends MultiSelectListPreferenceDialogFragmentCompat {

    public static HeadingMultiSelectDialogFragment newInstance(String key) {
        final HeadingMultiSelectDialogFragment fragment = new HeadingMultiSelectDialogFragment();
        final Bundle args = new Bundle(1);
        args.putString(ARG_KEY, key);
        fragment.setArguments(args);
        return fragment;
    }

    @Override
    public void onStart() {
        super.onStart();
        if (getDialog() instanceof AlertDialog) {
            SettingsDialogs.markAlertTitleHeading((AlertDialog) getDialog());
        }
    }
}
