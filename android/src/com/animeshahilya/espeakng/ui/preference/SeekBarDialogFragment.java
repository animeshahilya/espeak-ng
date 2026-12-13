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

import androidx.appcompat.app.AlertDialog;
import android.app.Dialog;
import android.os.Bundle;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.SeekBar;
import android.widget.TextView;


import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.ui.preference.SeekBarPreference.Parameter;

/**
 * Dialog for {@link SeekBarPreference}: one name/value/slider/reset section
 * per parameter. Wiring moved verbatim from the framework
 * {@code onCreateDialogView}/{@code onBindDialogView}/{@code onClick}/
 * {@code onDismiss} overrides, which have no AndroidX equivalents; the
 * parameter model, persistence, and summary stay on the preference.
 */
public class SeekBarDialogFragment extends ButtonDialogFragment {
    /** Fine-step TalkBar action ids (the swipe step is ~4% of the range). */
    private static final int ACTION_SEEKBAR_INC1 = 0x5eed0001;
    private static final int ACTION_SEEKBAR_DEC1 = 0x5eed0002;

    public static SeekBarDialogFragment newInstance(String key) {
        return withKey(new SeekBarDialogFragment(), key);
    }

    private SeekBarPreference getSeekBarPreference() {
        return (SeekBarPreference) getPreference();
    }

    @Override
    public Dialog onCreateDialog(Bundle savedInstanceState) {
        Dialog stale = staleDialogUnless(SeekBarPreference.class);
        if (stale != null) return stale;
        SeekBarPreference preference = getSeekBarPreference();
        View root = getLayoutInflater().inflate(R.layout.seekbar_preference, dialogParent(), false);
        ViewGroup container = (ViewGroup) root.findViewById(R.id.parameters);
        LayoutInflater inflater = LayoutInflater.from(getContext());

        for (int i = 0; i < preference.mParameters.size(); i++) {
            // Hairline between stacked parameters (phone dialog has up to four):
            // without it the sections run together into one long control slab.
            if (i > 0) {
                View divider = new View(getContext());
                divider.setLayoutParams(new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 1));
                divider.setBackgroundColor(androidx.core.content.ContextCompat.getColor(
                        getContext(), R.color.m3_outlineVariant));
                container.addView(divider);
            }
            final Parameter parameter = preference.mParameters.get(i);
            final View section = inflater.inflate(R.layout.seekbar_preference_section, container, false);
            bindSection(preference, parameter, section);
            container.addView(section);
        }

        AlertDialog dialog = buildDialog(root);

        for (final Parameter parameter : preference.mParameters) {
            // Read before touching the SeekBar: setMax() notifies the progress
            // listener, which writes the slider's position -- still zero at
            // that point -- back over parameter.current.
            final int value = parameter.current;

            parameter.saved = value;
            parameter.savedBoost = parameter.boost;

            // Neither call persists anything, because neither reports itself
            // as a change made by the user. That is what keeps opening the
            // dialog from publishing a half-initialised set of values; an
            // earlier revision announced rate = 80 WPM and volume = 0 here.
            parameter.mSeekBar.setMax(parameter.max - parameter.min);
            parameter.mSeekBar.setProgress(value - parameter.min);
            parameter.current = value;

            preference.updateValueText(parameter);
        }

        // Only meaningful for the one-parameter (Wear) dialog, where it hands
        // the crown to the single slider. With four sliders there is nothing
        // sensible to focus, and taking focus would just misdirect the crown.
        if (preference.mParameters.size() == 1) {
            preference.mParameters.get(0).mSeekBar.requestFocus();
        }

        return dialog;
    }

    private void bindSection(final SeekBarPreference preference, final Parameter parameter, View section)
    {
        parameter.mSeekBar = (SeekBar) section.findViewById(R.id.seekBar);
        final TextView announcer = section.findViewById(R.id.seekbar_announcer);
        parameter.mValueText = (TextView) section.findViewById(R.id.valueText);
        parameter.mRateBoost = (CheckBox) section.findViewById(R.id.rateBoost);
        // The layout carries a title view the old binding never filled, so
        // every section showed its value with no name above it.
        final TextView title = (TextView) section.findViewById(R.id.parameterTitle);
        if (title != null) {
            title.setText(parameter.title);
        }

        // Discrete increment for TalkBack gestures, volume keys, and D-pad:
        // jumps by ~4% of range instead of 1 unit out of hundreds.
        final int range = parameter.max - parameter.min;
        final int step = Math.max(1, range / 25);
        parameter.mSeekBar.setKeyProgressIncrement(step);

        final String initialText = preference.format(parameter);
        androidx.core.view.ViewCompat.setStateDescription(parameter.mSeekBar, initialText);

        androidx.core.view.ViewCompat.setAccessibilityDelegate(parameter.mSeekBar,
                new androidx.core.view.AccessibilityDelegateCompat() {
                    @Override
                    public void onInitializeAccessibilityNodeInfo(View host,
                            androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        String text = preference.format(parameter);
                        // Label and value apart: TalkBack reads both once
                        // (the compat state description works before API 30).
                        info.setContentDescription(parameter.title);
                        info.setStateDescription(text);
                        info.setRangeInfo(androidx.core.view.accessibility.AccessibilityNodeInfoCompat.RangeInfoCompat.obtain(
                                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.RangeInfoCompat.RANGE_TYPE_INT,
                                parameter.min,
                                parameter.max,
                                parameter.current));
                        // Fine steps: the swipe increment above is ~4% of the
                        // range, so exact values are unreachable by gesture
                        // alone (one residue class mod the step). These two
                        // actions land on any integer.
                        if (getContext() != null) {
                            info.addAction(new androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                    ACTION_SEEKBAR_INC1, getContext().getString(R.string.seekbar_increase_by_one)));
                            info.addAction(new androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                    ACTION_SEEKBAR_DEC1, getContext().getString(R.string.seekbar_decrease_by_one)));
                        }
                    }

                    @Override
                    public boolean performAccessibilityAction(View host, int action, Bundle args) {
                        if (action == ACTION_SEEKBAR_INC1 || action == ACTION_SEEKBAR_DEC1) {
                            final SeekBar seekBar = (SeekBar) host;
                            final int delta = action == ACTION_SEEKBAR_INC1 ? 1 : -1;
                            final int next = Math.max(0, Math.min(seekBar.getMax(), seekBar.getProgress() + delta));
                            if (next != seekBar.getProgress()) {
                                seekBar.setProgress(next);
                                // setProgress reports fromUser == false, so the
                                // listener below does not persist: do it here,
                                // and announce the settled value once.
                                preference.persist(parameter);
                                final String text = preference.format(parameter);
                                androidx.core.view.ViewCompat.setStateDescription(seekBar, text);
                                com.animeshahilya.espeakng.ui.SettingsDialogs.announceLive(announcer,
                                        parameter.title + ": " + text);
                            }
                            return true;
                        }
                        return super.performAccessibilityAction(host, action, args);
                    }
                });

        final Button reset = (Button) section.findViewById(R.id.resetToDefault);
        // Every section carries an identically labelled button, so name the
        // parameter for anyone who reaches it with a screen reader.
        reset.setContentDescription(parameter.title + ", " + reset.getText());
        reset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v)
            {
                parameter.mSeekBar.setProgress(parameter.defaultValue - parameter.min);
                // setProgress() reports fromUser == false, so persist here
                // rather than leaving it to the progress listener.
                preference.persist(parameter);
                String text = preference.format(parameter);
                androidx.core.view.ViewCompat.setStateDescription(parameter.mSeekBar, text);
                com.animeshahilya.espeakng.ui.SettingsDialogs.announceLive(announcer,
                        parameter.title + ": " + text);
            }
        });

        parameter.mSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser)
            {
                parameter.current = progress + parameter.min;
                preference.updateValueText(parameter);

                String text = preference.format(parameter);
                androidx.core.view.ViewCompat.setStateDescription(seekBar, text);

                // TalkBack gestures and D-pad presses arrive here with
                // fromUser set and no surrounding touch gesture, and they are
                // the only notification we get -- onStopTrackingTouch never
                // fires for them. Persisting now is what makes the change
                // audible on the next thing eSpeak speaks.
                if (fromUser && !parameter.dragging) {
                    preference.persist(parameter);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar)
            {
                parameter.dragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar)
            {
                parameter.dragging = false;
                preference.persist(parameter);
                // One confirmation of the settled value on finger-lift.
                // Per-pixel announcements during the drag come from the
                // system (or not at all); this mirrors the reset button's
                // one-shot pattern so the final value is always spoken once.
                String text = preference.format(parameter);
                androidx.core.view.ViewCompat.setStateDescription(seekBar, text);
                com.animeshahilya.espeakng.ui.SettingsDialogs.announceLive(announcer,
                        parameter.title + ": " + text);
            }
        });

        if (parameter.hasRateBoost && preference.isRateBoostToggleVisible()) {
            // Checked before the listener is attached, so restoring the stored
            // state does not count as toggling it and write it straight back.
            parameter.mRateBoost.setChecked(parameter.boost);
            parameter.mRateBoost.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked)
                {
                    parameter.boost = isChecked;
                    preference.updateValueText(parameter);
                    preference.persist(parameter);
                }
            });
        } else {
            parameter.mRateBoost.setVisibility(View.GONE);
        }

        attachRotaryEncoder(preference, parameter);
    }

    /**
     * Wire the Wear OS rotating crown to a slider. Rotary input is delivered
     * as ACTION_SCROLL events on SOURCE_ROTARY_ENCODER and only reaches the
     * focused view, so the slider has to be focusable and, in the
     * one-parameter dialog, take focus when it opens. The listener is a no-op
     * on phones (no rotary device ever fires it), so this code path stays
     * harmless on non-watch builds.
     */
    private void attachRotaryEncoder(final SeekBarPreference preference, final Parameter parameter)
    {
        final SeekBar seekBar = parameter.mSeekBar;
        final int range = parameter.max - parameter.min;
        final int step = Math.max(1, range / 40);

        seekBar.setOnGenericMotionListener(new View.OnGenericMotionListener() {
            @Override
            public boolean onGenericMotion(View v, MotionEvent ev)
            {
                if (ev.getAction() != MotionEvent.ACTION_SCROLL
                        || !ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
                    return false;
                }
                float scroll = ev.getAxisValue(MotionEvent.AXIS_SCROLL);
                if (scroll == 0f) {
                    return false;
                }
                int delta = (scroll > 0f ? -1 : 1) * step;
                int updated = Math.max(0, Math.min(range, seekBar.getProgress() + delta));
                if (updated != seekBar.getProgress()) {
                    seekBar.setProgress(updated);
                    // As with the reset button: setProgress() is not a user
                    // change as far as the listener is concerned, but this is.
                    preference.persist(parameter);
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                }
                return true;
            }
        });
        seekBar.setFocusable(true);
        seekBar.setFocusableInTouchMode(true);
    }

    @Override
    public void onDialogClosed(boolean positiveResult) {
        if (!positiveResult) {
            return;
        }
        // Update the last saved values so these will be persisted when the
        // dialog is dismissed below.
        SeekBarPreference preference = getSeekBarPreference();
        for (Parameter parameter : preference.mParameters) {
            parameter.saved = parameter.current;
            parameter.savedBoost = parameter.boost;
        }
        dismiss();
    }

    @Override
    public void onDismiss(android.content.DialogInterface dialog) {
        // There are 3 ways to dismiss a dialog:
        //   1.  Pressing the OK (positive) button.
        //   2.  Pressing the Cancel (negative) button.
        //   3.  Pressing the Back button.
        //
        // For [1], the new values need to be persisted. For [2] and [3], the
        // old values need to be persisted (so the last saved values are
        // restored).
        //
        // 1.  If the user presses the OK button, the last saved values are
        //     updated to be the new values (see the onStart handler above).
        //
        // 2.  In all cases, the last saved values are persisted when the dialog
        //     is closed here.
        SeekBarPreference preference = getSeekBarPreference();
        for (Parameter parameter : preference.mParameters) {
            parameter.current = parameter.saved;
            parameter.boost = parameter.savedBoost;
            preference.persist(parameter);
        }

        String summary = preference.buildSummary();
        preference.callChangeListener(summary);
        preference.setSummary(summary);

        // Release the dialog's views; the preference would otherwise keep
        // them (and their Activity context) alive until the tree is rebuilt.
        // A reopened dialog rebinds them in onCreateDialog().
        for (Parameter parameter : preference.mParameters) {
            parameter.mSeekBar = null;
            parameter.mValueText = null;
            parameter.mRateBoost = null;
        }

        super.onDismiss(dialog);
    }
}

