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

    /**
     * Marks an AlertDialog's title as a heading (API 28+), like the settings
     * categories. Focus is left to TalkBack, which says the title as the
     * window's name and lands on the first control after it: focusing the
     * title here read it twice and cost a swipe in every dialog. No-op before
     * show().
     */
    public static void markAlertTitleHeading(AlertDialog dialog) {
        final View title = dialog != null
                ? dialog.findViewById(androidx.appcompat.R.id.alertTitle) : null;
        if (title != null) {
            androidx.core.view.ViewCompat.setAccessibilityHeading(title, true);
        }
    }

    /**
     * Moves TalkBack's cursor to {@code view} (back to the row a dialog was
     * opened from). Input focus is untouched, and nothing happens without a
     * screen reader.
     */
    public static void focusForTalkBack(View view) {
        final android.view.accessibility.AccessibilityManager am =
                (android.view.accessibility.AccessibilityManager)
                        view.getContext().getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (am != null && am.isEnabled()) {
            view.performAccessibilityAction(
                    android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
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

        // One TextView for every highlight: separate views were as many
        // TalkBack stops for what is visually one block. Joined here so each
        // line stays an independently translated string resource. No bullet
        // characters: TalkBack reads them out.
        TextView tvFeatures = aboutView.findViewById(R.id.about_features);
        if (tvFeatures != null) {
            final java.util.List<CharSequence> lines = new java.util.ArrayList<>(java.util.Arrays.asList(
                    context.getText(R.string.about_feature_offline),
                    context.getText(R.string.about_feature_languages),
                    context.getText(R.string.about_feature_natural),
                    context.getText(R.string.about_feature_indian),
                    context.getText(R.string.about_feature_dict),
                    context.getText(R.string.about_feature_locks)));
            if (!BuildConfig.NATURAL_VOICES) {
                lines.remove(context.getText(R.string.about_feature_natural));
            }
            tvFeatures.setText(android.text.TextUtils.join("\n\n", lines));
        }

        final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                .setView(aboutView)
                .setPositiveButton(android.R.string.ok, null)
                .create();

        openOnClick(context, aboutView.findViewById(R.id.btn_about_feedback), FEEDBACK_GROUP_URL);
        openOnClick(context, aboutView.findViewById(R.id.btn_about_telegram), TELEGRAM_CHANNEL_URL);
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
    }

    private static final String FEEDBACK_GROUP_URL =
            "https://chat.whatsapp.com/HKVrT3hFRsjER9mE2Jogax";
    private static final String TELEGRAM_CHANNEL_URL = "https://t.me/devanimesh";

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
            final String natural = BuildConfig.NATURAL_VOICES ? context.getString(R.string.whats_new_natural) : "";
            final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.whats_new_title)
                    .setMessage((natural.isEmpty() ? "" : natural + "\n") + context.getString(R.string.whats_new_body))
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
