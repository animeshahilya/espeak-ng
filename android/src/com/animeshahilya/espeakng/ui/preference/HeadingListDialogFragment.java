package com.animeshahilya.espeakng.ui.preference;

import android.os.Bundle;

import androidx.appcompat.app.AlertDialog;
import androidx.preference.ListPreferenceDialogFragmentCompat;

import com.animeshahilya.espeakng.ui.SettingsDialogs;

/**
 * The framework list dialog (radio choices) with the app's dialog-title
 * treatment: the title is a TalkBack heading, like every custom preference
 * dialog's ({@link ButtonDialogFragment}).
 */
public final class HeadingListDialogFragment extends ListPreferenceDialogFragmentCompat {

    public static HeadingListDialogFragment newInstance(String key) {
        final HeadingListDialogFragment fragment = new HeadingListDialogFragment();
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
