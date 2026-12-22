/*
 * Copyright (C) 2022 Beka Gozalishvili
 * Copyright (C) 2013 Reece H. Dunn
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

package com.animeshahilya.espeakng.ui.preference;

import android.app.Dialog;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.view.View;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import com.google.android.material.textfield.TextInputLayout;

import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.ui.VoiceSettings;

/**
 * Dialog for {@link SpeakPunctuationPreference}: five preset radios plus a
 * custom character field. Uses Material 3 styled radio group with descriptions.
 */
public class SpeakPunctuationDialogFragment extends ButtonDialogFragment {
    private RadioButton mNone;
    private RadioButton mSome;
    private RadioButton mMost;
    private RadioButton mAll;
    private RadioButton mCustom;
    private EditText mPunctuationCharacters;
    private TextInputLayout mPunctuationLayout;
    private TextView mAnnouncer;
    private RadioGroup mRadioGroup;

    public static SpeakPunctuationDialogFragment newInstance(String key) {
        return withKey(new SpeakPunctuationDialogFragment(), key);
    }

    private SpeakPunctuationPreference getPunctuationPreference() {
        return (SpeakPunctuationPreference) getPreference();
    }

    private static String textOf(Context context, int resId) {
        CharSequence cs = context != null ? context.getText(resId) : null;
        return cs != null ? cs.toString() : "";
    }

    private static android.view.accessibility.AccessibilityNodeInfo.CollectionItemInfo createCollectionItemInfo(
            int index, boolean selected) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return new android.view.accessibility.AccessibilityNodeInfo.CollectionItemInfo(
                    index, 1, 0, 1, false, selected);
        }
        return createLegacyCollectionItemInfo(index, selected);
    }

    // obtain() was deprecated in API 33 when pooling was discontinued, but the
    // public constructor only exists from API 33, so pre-33 still needs this.
    @SuppressWarnings("deprecation")
    private static android.view.accessibility.AccessibilityNodeInfo.CollectionItemInfo createLegacyCollectionItemInfo(
            int index, boolean selected) {
        return android.view.accessibility.AccessibilityNodeInfo.CollectionItemInfo.obtain(
                index, 1, 0, 1, false, selected);
    }

    /**
     * One preset row: its name on the radio, its description under it, and
     * both in the radio's content description - the description is hidden
     * from TalkBack, so one swipe reads the whole option.
     */
    private RadioButton option(int rowId, int label, int description) {
        final View row = mRadioGroup.findViewById(rowId);
        final RadioButton radio = row.findViewById(R.id.radio_button);
        final String name = textOf(getContext(), label);
        final String desc = textOf(getContext(), description);
        radio.setText(name);
        ((TextView) row.findViewById(android.R.id.summary)).setText(desc);
        radio.setContentDescription(name + ". " + desc);
        row.setOnClickListener(v -> radio.performClick());
        return radio;
    }

    private void showCharacters(boolean show) {
        mPunctuationLayout.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    @Override
    public Dialog onCreateDialog(Bundle savedInstanceState) {
        Dialog stale = staleDialogUnless(SpeakPunctuationPreference.class);
        if (stale != null) return stale;
        View root = getLayoutInflater()
                .inflate(R.layout.speak_punctuation_preference, dialogParent(), false);

        mRadioGroup = root.findViewById(R.id.punctuation_radio_group);
        // The radios sit inside rows, where RadioGroup does not count them:
        // without this the group says it holds none and no position is read.
        androidx.core.view.ViewCompat.setAccessibilityDelegate(mRadioGroup,
                new androidx.core.view.AccessibilityDelegateCompat() {
                    @Override
                    public void onInitializeAccessibilityNodeInfo(View host,
                            androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        info.setCollectionInfo(androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                                .CollectionInfoCompat.obtain(mRadioGroup.getChildCount(), 1, false,
                                        androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                                                .CollectionInfoCompat.SELECTION_MODE_SINGLE));
                    }
                });
        mNone = option(R.id.none_option, R.string.punctuation_none, R.string.punctuation_none_desc);
        mSome = option(R.id.some_option, R.string.punctuation_some, R.string.punctuation_some_desc);
        mMost = option(R.id.most_option, R.string.punctuation_most, R.string.punctuation_most_desc);
        mAll = option(R.id.all_option, R.string.punctuation_all, R.string.punctuation_all_desc);
        mCustom = option(R.id.custom_option, R.string.punctuation_custom, R.string.punctuation_custom_desc);

        mPunctuationCharacters = root.findViewById(R.id.punctuation_characters);
        mAnnouncer = root.findViewById(R.id.punctuation_announcer);
        mPunctuationLayout = root.findViewById(R.id.punctuation_characters_layout);
        final RadioButton[] buttons = new RadioButton[] { mNone, mSome, mMost, mAll, mCustom };
        final View.OnClickListener selectOption = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean selectCustom = (v == mCustom);
                mNone.setChecked(v == mNone);
                mSome.setChecked(v == mSome);
                mMost.setChecked(v == mMost);
                mAll.setChecked(v == mAll);
                mCustom.setChecked(selectCustom);
                // Hidden, not disabled: a disabled field is a stop that does nothing.
                showCharacters(selectCustom);
                if (!selectCustom) {
                    mPunctuationLayout.setError(null);
                }
                if (selectCustom && v != mPunctuationCharacters) {
                    // Only steal input focus when no screen reader is driving:
                    // a TalkBack user double-tapping Custom to hear it must not
                    // be thrown into the edit box (the field is the next stop).
                    android.view.accessibility.AccessibilityManager am = getContext() != null
                            ? (android.view.accessibility.AccessibilityManager) getContext()
                                    .getSystemService(Context.ACCESSIBILITY_SERVICE) : null;
                    if (am == null || !am.isEnabled()) {
                        mPunctuationCharacters.requestFocus();
                    }
                }
            }
        };

        for (int i = 0; i < buttons.length; i++) {
            final int index = i;
            final RadioButton rb = buttons[i];
            rb.setOnClickListener(selectOption);
            rb.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setCollectionItemInfo(createCollectionItemInfo(index, rb.isChecked()));
                }
            });
        }

        SpeakPunctuationPreference preference = getPunctuationPreference();
        String preset = SpeakPunctuationPreference.presetFor(
                preference.getVoiceSettings().getPunctuationLevel(),
                preference.getVoiceSettings().getPunctuationCharacters());
        mNone.setChecked(VoiceSettings.PUNCTUATION_PRESET_NONE.equals(preset));
        mSome.setChecked(VoiceSettings.PUNCTUATION_PRESET_SOME.equals(preset));
        mMost.setChecked(VoiceSettings.PUNCTUATION_PRESET_MOST.equals(preset));
        mAll.setChecked(VoiceSettings.PUNCTUATION_PRESET_ALL.equals(preset));
        mCustom.setChecked(VoiceSettings.PUNCTUATION_PRESET_CUSTOM.equals(preset));

        boolean isCustom = VoiceSettings.PUNCTUATION_PRESET_CUSTOM.equals(preset);
        mPunctuationCharacters.setText(isCustom
                ? preference.getVoiceSettings().getPunctuationCharacters() : "");
        showCharacters(isCustom);

        return buildDialog(root);
    }

    @Override
    public void onDialogClosed(boolean positiveResult) {
        if (!positiveResult) {
            return;
        }
        SpeakPunctuationPreference preference = getPunctuationPreference();
        int level;
        String characters;

        if (mSome.isChecked()) {
            level = SpeechSynthesis.PUNCT_SOME;
            characters = VoiceSettings.PUNCTUATION_CHARS_SOME;
        } else if (mMost.isChecked()) {
            level = SpeechSynthesis.PUNCT_SOME;
            characters = VoiceSettings.PUNCTUATION_CHARS_MOST;
        } else if (mAll.isChecked()) {
            level = SpeechSynthesis.PUNCT_ALL;
            characters = null;
        } else if (mCustom.isChecked()) {
            Editable text = mPunctuationCharacters.getText();
            characters = text != null ? text.toString() : null;
            if (characters == null || characters.isEmpty()) {
                // Empty Custom used to save silently as "None". Block OK with
                // a persistent error TalkBack can re-read on the field.
                final String error = getString(R.string.punctuation_custom_empty);
                if (mPunctuationLayout != null) {
                    mPunctuationLayout.setError(error);
                }
                com.animeshahilya.espeakng.ui.SettingsDialogs.announceLive(mAnnouncer, error);
                return;
            }
            level = SpeechSynthesis.PUNCT_SOME;
        } else {
            level = SpeechSynthesis.PUNCT_NONE;
            characters = null;
        }

        preference.onDataChanged(
                SpeakPunctuationPreference.presetFor(level, characters), characters);
        preference.persistPunctuation(level, characters);
        dismiss();
    }
}
