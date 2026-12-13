package com.animeshahilya.espeakng.ui.preference;
import com.animeshahilya.espeakng.R;

import android.app.Dialog;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;

import androidx.appcompat.app.AlertDialog;
import androidx.preference.PreferenceDialogFragmentCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Shared base for the app's preference dialogs. OK is routed to
 * {@link #onDialogClosed(boolean)} (which must dismiss itself) and Cancel to
 * {@code cancel()}, and restored instances whose preference no longer
 * resolves are dropped instead of crashing the settings screen.
 */
abstract class ButtonDialogFragment extends PreferenceDialogFragmentCompat {
    static <T extends ButtonDialogFragment> T withKey(T fragment, String key) {
        Bundle args = new Bundle(1);
        args.putString(ARG_KEY, key);
        fragment.setArguments(args);
        return fragment;
    }

    /**
     * Restored after the screen tree was rebuilt under it (rotation or process
     * restore): getPreference() no longer resolves to the expected type.
     * Returns a throwaway dialog after dismissing this instance, or null when
     * the preference is fine and the caller should build the real dialog.
     */
    protected final Dialog staleDialogUnless(Class<?> preferenceType) {
        if (preferenceType.isInstance(getPreference())) {
            return null;
        }
        dismissAllowingStateLoss();
        return new MaterialAlertDialogBuilder(getContext()).create();
    }

    /**
     * A parent for inflating dialog content with attachToRoot=false, so the
     * layout's root parameters resolve (a null parent drops them) while the
     * dialog still owns placement via setView.
     */
    protected final android.view.ViewGroup dialogParent() {
        return (android.view.ViewGroup) requireActivity().getWindow().getDecorView();
    }

    /**
     * OK/Cancel dialog around {@code content}. The buttons get null listeners
     * here; {@link #onStart()} wires the real ones so OK can keep the dialog
     * open (an AlertDialog button listener auto-dismisses).
     */
    protected final AlertDialog buildDialog(View content) {
        return new MaterialAlertDialogBuilder(getContext())
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .setView(content)
                .setTitle(getPreference().getDialogTitle())
                .setIcon(getPreference().getDialogIcon())
                .create();
    }

    @Override
    public void onStart() {
        super.onStart();
        AlertDialog dialog = (AlertDialog) getDialog();
        if (dialog == null) return;

        Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positive != null) {
            positive.setOnClickListener(v -> onDialogClosed(true));
        }
        Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (negative != null) {
            negative.setOnClickListener(v -> dialog.cancel());
        }
        // Dialog titles are swipe-down headings for TalkBack, matching the
        // preference categories. Done here (not onCreateDialog) because the
        // title view only exists once the dialog is shown. With a screen
        // reader on, accessibility focus lands on the title so the user
        // hears which setting they are editing before its controls.
        try {
            android.view.View title =
                    dialog.findViewById(androidx.appcompat.R.id.alertTitle);
            if (title != null) {
                androidx.core.view.ViewCompat.setAccessibilityHeading(title, true);
                com.animeshahilya.espeakng.ui.SettingsDialogs.focusTitle(title);
            }
        } catch (Exception ignored) {
        }
    }
}


