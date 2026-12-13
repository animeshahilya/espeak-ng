/*
 * Copyright (C) 2022 Beka Gozalishvili
 * Copyright (C) 2013 Reece H. Dunn
 * Copyright (C) 2011 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.animeshahilya.espeakng.ui;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import com.animeshahilya.espeakng.BuildConfig;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.TtsSettingsActivity;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

/**
 * The settings screen's dialogs: About, what's new, and the TalkBack heading every dialog title gets.
 */
public final class SettingsDialogs {
    private static final String TAG = "SettingsDialogs";

    private SettingsDialogs() {
    }

    /**
     * Marks an AlertDialog's title as a heading (API 28+) so TalkBack users
     * can jump to it with heading navigation, matching the preference
     * categories and the about dialog's own headings. No-op when the dialog
     * has no title view yet (called before show()).
     */
    /**
     * Adds a Material outlined text field with a floating label to a dialog
     * column: TextInputLayout owns accessibility (hint, error text and the
     * field role are announced together as one control), so the field itself
     * never gets a content description - TalkBack must read typed text.
     */
    public static EditText labeledInput(Context context, LinearLayout layout,
                                        String labelText, String hintText, String initial,
                                        int inputType) {
        final float density = context.getResources().getDisplayMetrics().density;
        final int minTouch = (int) (48 * density + 0.5f);
        final TextInputLayout field = new TextInputLayout(context, null,
                com.google.android.material.R.attr.textInputOutlinedStyle);
        field.setHint(labelText);
        if (hintText != null && !hintText.isEmpty()) {
            field.setPlaceholderText(hintText);
        }
        final EditText et = new TextInputEditText(context);
        if (initial != null && !initial.isEmpty()) et.setText(initial);
        if (inputType != 0) et.setInputType(inputType);
        et.setMinimumHeight(minTouch);
        et.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        hideKeyboardOnDone(et);
        field.addView(et);
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) (8 * density + 0.5f);
        field.setLayoutParams(lp);
        layout.addView(field);
        return et;
    }

    /**
     * Hides the keyboard on the editor's done/enter action. Focus stays
     * where it is: clearing it here dropped the accessibility cursor with
     * no replacement, stranding TalkBack users after IME Done.
     */
    public static void hideKeyboardOnDone(final EditText et) {
        et.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == android.view.KeyEvent.KEYCODE_ENTER)) {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) v.getContext()
                                .getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
                }
                return true;
            }
            return false;
        });
    }

    /**
     * A visually hidden polite live region for one-shot announcements: laid
     * out at 1dp in transparent 1sp text, so TalkBack still announces text
     * changes on it. Replaces the deprecated {@code announceForAccessibility}.
     */
    public static TextView hiddenLiveRegion(Context context) {
        final TextView live = new TextView(context);
        final float density = context.getResources().getDisplayMetrics().density;
        live.setLayoutParams(new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, (int) density)));
        live.setTextSize(1f);
        live.setTextColor(android.graphics.Color.TRANSPARENT);
        live.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return live;
    }

    /** Announces through a hidden live region (cleared first, so repeats still speak). */
    public static void announceLive(TextView live, CharSequence text) {
        if (live == null || text == null || text.length() == 0) {
            return;
        }
        live.setText(null);
        live.post(() -> live.setText(text));
    }

    /** A dialog's content column, inset like Material dialogs' own text (24 dp sides). */
    public static LinearLayout column(Context context) {
        final float density = context.getResources().getDisplayMetrics().density;
        final LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        final int pad = (int) (24 * density + 0.5f);
        layout.setPadding(pad, (int) (8 * density + 0.5f), pad, 0);
        return layout;
    }

    /** Shows a dialog with its title as a TalkBack heading: every dialog of the app goes through here. */
    public static AlertDialog show(AlertDialog.Builder builder) {
        return show(builder.create());
    }

    /** {@link #show(AlertDialog.Builder)} for a dialog already created (listeners set on it first). */
    public static AlertDialog show(AlertDialog dialog) {
        dialog.show();
        markAlertTitleHeading(dialog);
        return dialog;
    }

    public static void markAlertTitleHeading(AlertDialog dialog) {
        if (dialog == null) {
            return;
        }
        try {
            View title = dialog.findViewById(androidx.appcompat.R.id.alertTitle);
            if (title != null) {
                androidx.core.view.ViewCompat.setAccessibilityHeading(title, true);
                focusTitle(title);
            } else {
                // Title-less dialog (a message-only confirm/result): focus
                // the message itself, or entry is silent and the user swipes
                // blindly for the text - worst on destructive confirms.
                View message = dialog.findViewById(android.R.id.message);
                if (message != null) {
                    focusTitle(message);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Puts accessibility focus on a dialog's title when a screen reader is
     * running, so the user hears which dialog opened before reaching its
     * buttons or fields. Input focus is untouched (a text field still gets
     * the keyboard); this only moves the accessibility cursor, and only
     * when the system says one is on.
     */
    public static void focusTitle(View title) {
        if (title == null) {
            return;
        }
        try {
            android.view.accessibility.AccessibilityManager am =
                    (android.view.accessibility.AccessibilityManager)
                            title.getContext().getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null && am.isEnabled()) {
                title.performAccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo
                                .ACTION_ACCESSIBILITY_FOCUS, null);
            }
        } catch (Exception ignored) {
        }
    }


    public static void showAboutDialog(final Context context) {
        final android.content.pm.PackageInfo info =
                com.animeshahilya.espeakng.EspeakApp.packageInfoOf(context, context.getPackageName());
        final String versionName = info != null && info.versionName != null
                ? info.versionName : BuildConfig.VERSION_NAME;

        View aboutView = LayoutInflater.from(context).inflate(R.layout.dialog_about, null);
        TextView tvVersion = aboutView.findViewById(R.id.about_version);
        if (tvVersion != null) {
            tvVersion.setText(context.getString(R.string.about_version_format, versionName));
        }

        // One TextView for every highlight: six separate views were six
        // TalkBack stops for what is visually one block. Joined here so each
        // bullet stays an independently translated string resource.
        TextView tvFeatures = aboutView.findViewById(R.id.about_features);
        if (tvFeatures != null) {
            final CharSequence[] lines = {
                    context.getText(R.string.about_feature_offline),
                    context.getText(R.string.about_feature_languages),
                    context.getText(R.string.about_feature_indian),
                    context.getText(R.string.about_feature_dsp),
                    context.getText(R.string.about_feature_dict),
                    context.getText(R.string.about_feature_locks),
            };
            tvFeatures.setText(android.text.TextUtils.join("\n\n", lines));
        }

        final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                .setView(aboutView)
                .setPositiveButton(android.R.string.ok, null)
                .create();

        openOnClick(context, aboutView.findViewById(R.id.btn_about_feedback), FEEDBACK_GROUP_URL);
        openOnClick(context, aboutView.findViewById(R.id.btn_about_github),
                "https://github.com/animeshahilya/espeak-ng");

        View aboutTitle = aboutView.findViewById(R.id.about_title_text);
        if (aboutTitle != null) {
            androidx.core.view.ViewCompat.setAccessibilityHeading(aboutTitle, true);
        }
        View featuresHeader = aboutView.findViewById(R.id.about_features_header);
        if (featuresHeader != null) {
            androidx.core.view.ViewCompat.setAccessibilityHeading(featuresHeader, true);
        }

        SettingsDialogs.show(dialog);
        focusTitle(aboutTitle);
    }

    private static final String FEEDBACK_GROUP_URL =
            "https://chat.whatsapp.com/HKVrT3hFRsjER9mE2Jogax";

    private static void openOnClick(final Context context, View button, final String url) {
        if (button == null) return;
        button.setOnClickListener(v -> {
            // resolveActivity() returns null on API 30+ without a <queries>
            // manifest entry, which made these buttons silently do nothing.
            try {
                context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (ActivityNotFoundException e) {
                // No browser or WhatsApp installed: say so (a Toast is spoken by TalkBack).
                android.widget.Toast.makeText(context, R.string.no_link_app,
                        android.widget.Toast.LENGTH_LONG).show();
            }
        });
    }

    /**
     * One-time "what's new" after an update: the stored version trails the
     * package version on first launch of a new APK. Shown once the engine
     * tree exists (so it never blocks the loading path), skipped on failure
     * to keep the screen usable.
     */
    public static void maybeShowWhatsNew(final Context context) {
        try {
            final int current;
            final android.content.pm.PackageInfo info =
                    com.animeshahilya.espeakng.EspeakApp.packageInfoOf(context, context.getPackageName());
            if (info == null) {
                return;
            }
            current = (int) androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info);
            final SharedPreferences prefs = TtsSettingsActivity.getPrefs();
            if (prefs.getInt(VoiceSettings.PREF_WHATS_NEW_SEEN, 0) >= current) {
                return;
            }
            if (TtsSettingsActivity.isGone(context)) {
                return;
            }
            final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.whats_new_title)
                    .setMessage(R.string.whats_new_body)
                    .setPositiveButton(android.R.string.ok, null)
                    .create();
            dialog.setOnDismissListener(d ->
                    prefs.edit().putInt(VoiceSettings.PREF_WHATS_NEW_SEEN, current).apply());
            SettingsDialogs.show(dialog);
        } catch (Throwable t) {
            Log.w(TAG, "What's-new skipped", t);
        }
    }
}
