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

import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.SpeechSynthesis;
import com.animeshahilya.espeakng.TtsSettingsActivity;
import com.animeshahilya.espeakng.Voice;
import com.animeshahilya.espeakng.piper.PiperSettings;
import com.animeshahilya.espeakng.text.UserDictionary;
import com.animeshahilya.espeakng.text.UserDictionaryManager;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.checkbox.MaterialCheckBox;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputLayout;

import org.json.JSONArray;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The user dictionary editor: rule list with search and category filter,
 * add/edit/delete, import/export and share. Opened from the settings screen.
 */
public final class UserDictionaryScreen {
    private UserDictionaryScreen() {
    }

    public static void show(final Context context) {
        new Place(context, "", ALL, -1, -1).reopen();
    }

    /**
     * Shows a field's error under its outline, which TalkBack announces as
     * part of the field; null clears it. The outlined layout is not the
     * field's direct parent: it wraps the field in a frame of its own.
     */
    private static void fieldError(EditText et, String message) {
        ViewParent parent = et.getParent();
        while (!(parent instanceof TextInputLayout)) {
            parent = parent.getParent();
        }
        ((TextInputLayout) parent).setError(message);
    }

    /** Where the user is in the rule list, so that every dialog opened from it returns there. */
    private static final class Place {
        final Context context;
        final String search;
        /** One of {@link #FILTERS}. */
        final String category;
        /** Row to land accessibility focus on (-1: the title, as usual). */
        final int row;
        /** First visible row to restore (-1: top). */
        final int scroll;

        Place(Context context, String search, String category, int row, int scroll) {
            this.context = context;
            this.search = search;
            this.category = category;
            this.row = row;
            this.scroll = scroll;
        }

        void reopen() {
            showDialog(this);
        }
    }

    private static final String ALL = "all";
    /** The list's filter values, in the order of {@link #filterNames}: every category after "all". */
    private static final String[] FILTERS = {ALL, UserDictionary.CATEGORY_MAIN, UserDictionary.CATEGORY_ROOT,
            UserDictionary.CATEGORY_ABBREV, UserDictionary.CATEGORY_CHARACTER};

    private static String[] filterNames(Context context) {
        return new String[] {
                context.getString(R.string.dict_filter_all),
                context.getString(R.string.dict_filter_main),
                context.getString(R.string.dict_filter_root),
                context.getString(R.string.dict_filter_abbrev),
                context.getString(R.string.dict_filter_character) };
    }

    /** The rules the search and the category filter leave, as list rows. */
    private static final class RuleAdapter extends BaseAdapter {
        private final Context context;
        private final ListRowActions rowActions;
        private final List<UserDictionary> rules;
        /** Indexes into {@link #rules} of the rows shown. */
        private final List<Integer> shown = new ArrayList<>();
        // Lowercase copies computed once per dialog open: filtering used to
        // lowercase every pattern and replacement on every keystroke (two
        // allocations per rule), which stuttered on large imported dictionaries.
        private final List<String> lowerPatterns = new ArrayList<>();
        private final List<String> lowerReplacements = new ArrayList<>();

        RuleAdapter(Context context, List<UserDictionary> rules, ListRowActions rowActions) {
            this.context = context;
            this.rules = rules;
            this.rowActions = rowActions;
            for (UserDictionary r : rules) {
                lowerPatterns.add(r.getPattern().toLowerCase(Locale.ROOT));
                lowerReplacements.add(r.getReplacement().toLowerCase(Locale.ROOT));
            }
        }

        void filter(String search, String category) {
            final String q = search.trim().toLowerCase(Locale.ROOT);
            shown.clear();
            for (int i = 0; i < rules.size(); i++) {
                if ((ALL.equals(category) || rules.get(i).getCategory().equals(category))
                        && (lowerPatterns.get(i).contains(q) || lowerReplacements.get(i).contains(q))) {
                    shown.add(i);
                }
            }
            notifyDataSetChanged();
        }

        /** The dictionary's own index of the rule in row {@code position}. */
        int ruleIndex(int position) {
            return shown.get(position);
        }

        @Override
        public int getCount() {
            return shown.size();
        }

        @Override
        public UserDictionary getItem(int position) {
            return rules.get(shown.get(position));
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View row, ViewGroup parent) {
            if (row == null) {
                row = LayoutInflater.from(context).inflate(R.layout.item_user_dictionary_rule, parent, false);
            }
            final UserDictionary r = getItem(position);
            final String category = context.getString(UserDictionary.categoryLabelRes(r.getCategory()));
            final String mode = context.getString(r.isRegex() ? R.string.dict_mode_regex
                    : r.isWholeWord() ? R.string.dict_mode_word : R.string.dict_mode_substring);
            setText(row, R.id.rule_index, context.getString(R.string.dict_rule_index, position + 1));
            setText(row, R.id.rule_pattern, r.getPattern());
            setText(row, R.id.rule_replacement, spokenAs(context, r));
            setText(row, R.id.chip_category, category);
            setText(row, R.id.chip_mode, mode);
            setChip(row, R.id.chip_lang, r.getLanguage());
            setChip(row, R.id.chip_phoneme, r.hasPhonemeOverride()
                    ? context.getString(R.string.dict_rule_phonemes, r.getPhonemes()) : "");

            String spoken = context.getString(R.string.dict_a11y_rule, r.getPattern(), spokenAs(context, r),
                    category, mode);
            if (!r.getLanguage().isEmpty()) {
                spoken = context.getString(R.string.dict_a11y_rule_lang, spoken, r.getLanguage());
            }
            if (r.hasPhonemeOverride()) {
                spoken = context.getString(R.string.dict_a11y_rule_phonemes, spoken, r.getPhonemes());
            }
            row.setContentDescription(spoken);
            androidx.core.view.ViewCompat.setAccessibilityDelegate(row, rowActions);
            return row;
        }

        private static void setText(View row, int id, String text) {
            ((TextView) row.findViewById(id)).setText(text);
        }

        /** Hidden without a text: most rules have no language or phonemes of their own. */
        private static void setChip(View row, int id, String text) {
            setText(row, id, text);
            row.findViewById(id).setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private static void showDialog(final Place from) {
        final Context context = from.context;
        final List<UserDictionary> rules = UserDictionaryManager.getInstance(context).getRules();

        final View dialogView = View.inflate(context, R.layout.user_dictionary_dialog, null);
        final EditText etSearch = dialogView.findViewById(R.id.dict_search);
        final MaterialAutoCompleteTextView spFilter = dialogView.findViewById(R.id.dict_filter_spinner);
        final ListView lvRules = dialogView.findViewById(R.id.dict_rules_list);
        final View emptyView = dialogView.findViewById(R.id.dict_empty_view);
        final TextView tvEmpty = dialogView.findViewById(R.id.dict_empty_text);
        final TextView tvCount = dialogView.findViewById(R.id.dict_rules_count);

        // Exposed dropdowns show the selection as text (no selected-item
        // position like a Spinner); track the index alongside the field.
        final int[] filterPos = { Math.max(0, Arrays.asList(FILTERS).indexOf(from.category)) };
        final String[] filterNames = filterNames(context);
        spFilter.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_dropdown_item_1line, filterNames));
        spFilter.setText(filterNames[filterPos[0]], false);

        // Preview, edit and delete straight from TalkBack's actions menu, too.
        final ListRowActions rowActions = new ListRowActions(lvRules, R.string.accessibility_action_open);
        final RuleAdapter adapter = new RuleAdapter(context, rules, rowActions);
        lvRules.setAdapter(adapter);
        final Runnable updateList = () -> {
            adapter.filter(textOf(etSearch), FILTERS[filterPos[0]]);
            final int count = adapter.getCount();
            tvCount.setText(count == rules.size()
                    ? context.getResources().getQuantityString(R.plurals.dict_rules_count_all, count, count)
                    : context.getResources().getQuantityString(R.plurals.dict_rules_count, rules.size(),
                            count, rules.size()));
            emptyView.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
            tvEmpty.setText(rules.isEmpty() ? R.string.dict_empty : R.string.dict_no_match);
        };
        etSearch.setText(from.search);
        updateList.run();

        // Debounced like the language picker's count: typing "a-i-i-m-s"
        // must not re-filter a multi-thousand-rule dictionary per keystroke.
        // The category dropdown still filters immediately (single tap, and
        // the user waits on its result).
        final Handler filterHandler = new Handler(Looper.getMainLooper());
        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                filterHandler.removeCallbacks(updateList);
                filterHandler.postDelayed(updateList, 200);
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        SettingsDialogs.hideKeyboardOnDone(etSearch);
        spFilter.setOnItemClickListener((parent, view, position, id) -> {
            filterPos[0] = position;
            updateList.run();
        });

        // The list as it stands when another dialog opens from it, with the row it is about.
        final IntFunction<Place> here = row -> new Place(context, textOf(etSearch), FILTERS[filterPos[0]], row,
                lvRules.getFirstVisiblePosition());
        final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.setting_user_dictionary)
                .setView(dialogView)
                .setPositiveButton(R.string.dict_add_rule, (d, w) -> new RuleEditor(here.apply(-1), -1).show())
                .setNeutralButton(R.string.dict_import_export, (d, w) -> showImportExportDialog(here.apply(-1)))
                .setNegativeButton(R.string.dialog_close, null)
                .create();

        lvRules.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < adapter.getCount()) {
                final Place place = here.apply(position);
                dialog.dismiss();
                showRuleActionsDialog(place, adapter.ruleIndex(position));
            }
        });
        rowActions.add(context.getString(R.string.dict_action_preview),
                position -> previewText(context, spokenText(adapter.getItem(position))))
                .add(context.getString(R.string.dict_action_edit), position -> {
                    final Place place = here.apply(position);
                    dialog.dismiss();
                    new RuleEditor(place, adapter.ruleIndex(position)).show();
                })
                .add(context.getString(R.string.dict_action_delete), position -> {
                    final Place place = here.apply(position);
                    dialog.dismiss();
                    confirmDelete(place, adapter.ruleIndex(position));
                });

        // A debounced filter still pending when the dialog closes must not
        // run against detached views.
        dialog.setOnDismissListener(d -> filterHandler.removeCallbacks(updateList));
        SettingsDialogs.show(dialog);
        if (from.scroll >= 0) {
            lvRules.setSelection(from.scroll);
        }
        if (from.row >= 0) {
            focusListRow(lvRules, from.row);
        }
    }

    /**
     * Lands accessibility focus on a list row after the list is rebuilt
     * (returning from a sub-dialog), instead of stranding the user on the
     * dialog title to re-swipe search, filter and count every time.
     */
    private static void focusListRow(final ListView lv, final int position) {
        lv.post(() -> lv.post(() -> {
            if (position < 0 || position >= lv.getCount()) {
                return;
            }
            final int first = lv.getFirstVisiblePosition();
            final View row = lv.getChildAt(position - first);
            if (row != null) {
                SettingsDialogs.focusForTalkBack(row);
            }
        }));
    }

    /** What a rule says: its replacement, or the pattern when only phonemes are set. */
    private static String spokenText(UserDictionary r) {
        return r.getReplacement().isEmpty() ? r.getPattern() : r.getReplacement();
    }

    /** The replacement, plus the language it is read in ("meeting, read in English"). */
    private static String spokenAs(Context context, UserDictionary r) {
        if (r.getReadIn().isEmpty()) {
            return r.getReplacement();
        }
        return context.getString(R.string.dict_rule_read_in,
                spokenText(r),
                PiperSettings.languageName(r.getReadIn()));
    }

    /** TalkBack-friendly rule actions as a list (Preview / Edit / Delete) + Cancel. */
    private static void showRuleActionsDialog(final Place from, final int ruleIndex) {
        final Context context = from.context;
        final List<UserDictionary> rules = UserDictionaryManager.getInstance(context).getRules();
        if (ruleIndex >= rules.size()) {
            from.reopen();
            return;
        }
        final UserDictionary r = rules.get(ruleIndex);
        final String[] actions = new String[] {
                context.getString(R.string.dict_action_preview),
                context.getString(R.string.dict_action_edit),
                context.getString(R.string.dict_action_delete) };
        SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                .setTitle(context.getString(R.string.dict_rule_title, r.getPattern()))
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        previewText(context, spokenText(r));
                        from.reopen();
                    } else if (which == 1) {
                        new RuleEditor(from, ruleIndex).show();
                    } else {
                        confirmDelete(from, ruleIndex);
                    }
                })
                .setNegativeButton(R.string.dialog_back, (d, w) -> from.reopen())
                // Hardware Back / outside tap means the same Back (without this it
                // dismissed silently to the settings root, losing the editor place).
                .setOnCancelListener(d -> from.reopen()));
    }

    private static void confirmDelete(final Place from, final int ruleIndex) {
        final Context context = from.context;
        final UserDictionaryManager mgr = UserDictionaryManager.getInstance(context);
        SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.dict_delete_confirm_title)
                .setMessage(context.getString(R.string.dict_delete_confirm_message,
                        mgr.getRules().get(ruleIndex).getPattern()))
                .setPositiveButton(R.string.dict_action_delete, (d, w) -> {
                    mgr.removeRule(ruleIndex);
                    Toast.makeText(context, R.string.dict_rule_deleted, Toast.LENGTH_SHORT).show();
                    from.reopen(); // the next rule shifts into this place
                })
                .setNegativeButton(android.R.string.cancel, (d, w) -> from.reopen())
                // Hardware Back / outside tap means the same Cancel.
                .setOnCancelListener(d -> from.reopen()));
    }

    private static void showImportExportDialog(final Place from) {
        final Context context = from.context;
        final CharSequence[] options = new CharSequence[] {
                context.getString(R.string.dict_share),
                context.getString(R.string.dict_export_file),
                context.getString(R.string.dict_import_file)
        };
        SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.dict_import_export_title)
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        shareDictionary(from);
                    } else if (which == 1) {
                        SettingsBuilder.createFile(context, "text/plain", "espeak_dictionary.dic",
                                TtsSettingsActivity.REQUEST_CODE_EXPORT_DICT);
                    } else {
                        SettingsBuilder.openFile(context, "*/*", TtsSettingsActivity.REQUEST_CODE_IMPORT_DICT);
                    }
                })
                .setNegativeButton(R.string.dialog_back, (d, w) -> from.reopen())
                .setOnCancelListener(d -> from.reopen()));
    }

    private static void shareDictionary(final Place from) {
        final Context context = from.context;
        final List<UserDictionary> rules = UserDictionaryManager.getInstance(context).getRules();
        if (rules.isEmpty()) {
            Toast.makeText(context, R.string.dict_share_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(context, R.string.dict_share_preparing, Toast.LENGTH_SHORT).show();
        EspeakApp.runAsync(() -> {
            try {
                File dir = new File(context.getCacheDir(), "shared_dictionaries");
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                File shareFile = new File(dir, "espeak_user_dictionary.json");
                try (FileOutputStream fos = new FileOutputStream(shareFile);
                     OutputStreamWriter osw = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                    JSONArray arr = new JSONArray();
                    for (UserDictionary r : rules) {
                        arr.put(r.toJson());
                    }
                    osw.write(arr.toString(2));
                    osw.flush();
                    fos.getFD().sync();
                }

                final Uri contentUri = androidx.core.content.FileProvider.getUriForFile(
                        context, context.getPackageName() + ".fileprovider", shareFile);

                new Handler(Looper.getMainLooper()).post(() -> {
                    if (TtsSettingsActivity.isGone(context)) return;
                    Intent shareIntent = new Intent(Intent.ACTION_SEND);
                    shareIntent.setType("application/json");
                    shareIntent.putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.dict_share_subject));
                    shareIntent.putExtra(Intent.EXTRA_TEXT,
                            context.getResources().getQuantityString(
                                    R.plurals.dict_share_text,
                                    rules.size(), rules.size()));
                    shareIntent.putExtra(Intent.EXTRA_STREAM, contentUri);
                    shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        context.startActivity(Intent.createChooser(shareIntent,
                                context.getString(R.string.dict_share)));
                        // Reopen under the chooser: returning from it lands
                        // back in the editor, not on the settings root.
                        from.reopen();
                    } catch (RuntimeException e) {
                        Log.w(TtsSettingsActivity.TAG, "No share sheet for the dictionary", e);
                        Toast.makeText(context, R.string.dict_share_failed, Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception e) {
                Log.e(TtsSettingsActivity.TAG, "Failed to share user dictionary", e);
                new Handler(Looper.getMainLooper()).post(() -> {
                    if (TtsSettingsActivity.isGone(context)) return;
                    Toast.makeText(context, R.string.dict_share_failed,
                            Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    /**
     * Highest "$n" group a regex replacement refers to, 0 for none. Only the
     * first digit counts: Java's Matcher reads further digits only while the
     * number stays a valid group, so "$10" with one group is "$1" then "0".
     */
    public static int highestGroupReference(String replacement) {
        int highest = 0;
        for (int i = 0; i < replacement.length() - 1; i++) {
            final char c = replacement.charAt(i);
            if (c == '\\') {
                i++; // escaped: a literal next character
            } else if (c == '$' && Character.isDigit(replacement.charAt(i + 1))) {
                highest = Math.max(highest, replacement.charAt(i + 1) - '0');
            }
        }
        return highest;
    }

    private static void previewText(final Context context, final String text) {
        SpeechPreview.speakPreview(context, text, "dict_preview");
    }

    /** The dialog that adds a rule or changes one. */
    private static final class RuleEditor {
        /** Categories in the order of the dropdown's entries. */
        private static final String[] CATEGORIES = Arrays.copyOfRange(FILTERS, 1, FILTERS.length);

        private final Place from;
        private final Context context;
        private final UserDictionaryManager mgr;
        private final int ruleIndex;
        /** The rule being changed, or null for a new one. */
        private final UserDictionary existing;

        private final LinearLayout layout;
        private final EditText etPattern;
        private final EditText etReplacement;
        private final EditText etPhonemes;
        private final EditText etLanguage;
        private final CompoundButton cbWholeWord;
        private final CompoundButton cbCaseSensitive;
        private final CompoundButton cbRegex;
        private String category;
        /** Language the rule's words are read in, or "" for the usual voice. */
        private String readIn;

        /** @param ruleIndex the rule to change, or -1 to add one */
        RuleEditor(Place from, int ruleIndex) {
            this.from = from;
            this.ruleIndex = ruleIndex;
            context = from.context;
            mgr = UserDictionaryManager.getInstance(context);
            final List<UserDictionary> rules = mgr.getRules();
            existing = ruleIndex >= 0 && ruleIndex < rules.size() ? rules.get(ruleIndex) : null;

            layout = SettingsDialogs.column(context);
            final TextView announcer = SettingsDialogs.hiddenLiveRegion(context);
            layout.addView(announcer);
            etPattern = input(R.string.dict_label_pattern, R.string.dict_hint_pattern,
                    existing != null ? existing.getPattern() : null);
            etReplacement = input(R.string.dict_label_replacement, R.string.dict_hint_replacement,
                    existing != null ? existing.getReplacement() : null);
            etPhonemes = input(R.string.dict_label_phonemes, R.string.dict_hint_phonemes,
                    existing != null ? existing.getPhonemes() : null);

            // A new rule starts in the category the list is showing.
            final int start = Math.max(0, Arrays.asList(CATEGORIES)
                    .indexOf(existing != null ? existing.getCategory() : from.category));
            category = CATEGORIES[start];
            final String[] allNames = filterNames(context);
            final MaterialAutoCompleteTextView spCategory = dropdown(R.string.dict_label_category,
                    Arrays.copyOfRange(allNames, 1, allNames.length), start);

            cbWholeWord = checkBox(R.string.dict_whole_word, R.string.dict_whole_word_summary,
                    existing == null || existing.isWholeWord());
            cbCaseSensitive = checkBox(R.string.dict_case_sensitive, 0,
                    existing != null && existing.isCaseSensitive());
            cbRegex = checkBox(R.string.dict_regex, R.string.dict_regex_summary,
                    existing != null && existing.isRegex());
            etLanguage = input(R.string.dict_label_language, R.string.dict_hint_language,
                    existing != null ? existing.getLanguage() : null);
            readIn = existing != null ? existing.getReadIn() : "";
            addReadInField(rules);

            spCategory.setOnItemClickListener((parent, view, pos, id) -> {
                category = CATEGORIES[pos];
                if (UserDictionary.CATEGORY_ROOT.equals(category) && cbWholeWord.isChecked()) {
                    // Root rules match whole words only: say the side-effect out
                    // loud instead of silently flipping a checkbox elsewhere.
                    cbWholeWord.setChecked(false);
                    SettingsDialogs.announceLive(announcer, context.getString(R.string.dict_whole_word)
                            + ": " + context.getString(R.string.setting_off));
                }
            });
        }

        private EditText input(int label, int hint, String initial) {
            return SettingsDialogs.labeledInput(context, layout, context.getString(label), context.getString(hint), initial,
                    android.text.InputType.TYPE_CLASS_TEXT);
        }

        /**
         * An M3 exposed dropdown, matching the voice-variant and
         * dictionary-filter fields: the floating hint names it for TalkBack.
         */
        private MaterialAutoCompleteTextView dropdown(int hint, String[] labels, int selected) {
            final View field = LayoutInflater.from(context).inflate(R.layout.field_exposed_dropdown, layout, false);
            ((TextInputLayout) field.findViewById(R.id.dropdown_layout)).setHint(context.getString(hint));
            final MaterialAutoCompleteTextView view = field.findViewById(R.id.dropdown_field);
            view.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_dropdown_item_1line, labels));
            view.setText(labels[selected], false);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            field.setLayoutParams(lp);
            layout.addView(field);
            return view;
        }

        /** @param summary what TalkBack adds after the label, or 0 */
        private CompoundButton checkBox(int label, int summary, boolean checked) {
            final MaterialCheckBox box = new MaterialCheckBox(context);
            box.setText(label);
            if (summary != 0) {
                box.setContentDescription(context.getString(label) + ". " + context.getString(summary));
            }
            box.setChecked(checked);
            box.setMinimumHeight(dp(48));
            layout.addView(box);
            return box;
        }

        private int dp(int size) {
            return (int) (size * context.getResources().getDisplayMetrics().density + 0.5f);
        }

        /**
         * "Read in": the usual voice, or a language's voice (ReadIn). The
         * user's own languages come first (Speech by language's, plus those
         * other entries read in), then the rest; each part sorted by name.
         */
        private void addReadInField(List<UserDictionary> rules) {
            final List<Voice> voices = SpeechSynthesis.cachedVoices();
            final Set<String> mine = new HashSet<>(LanguageCards.usedLanguages(EspeakApp.prefs(context), voices));
            for (UserDictionary r : rules) {
                mine.add(r.getReadIn());
            }
            final List<Map.Entry<String, String>> languages = new ArrayList<>(
                    LanguageCards.languageNames(voices).entrySet());
            Collections.sort(languages, (a, b) -> {
                final boolean aMine = mine.contains(a.getKey());
                return aMine != mine.contains(b.getKey()) ? (aMine ? -1 : 1)
                        : a.getValue().compareToIgnoreCase(b.getValue());
            });
            final String[] labels = new String[languages.size() + 1];
            labels[0] = context.getString(R.string.dict_read_in_usual);
            int selected = 0;
            for (int i = 1; i < labels.length; i++) {
                labels[i] = languages.get(i - 1).getValue();
                if (languages.get(i - 1).getKey().equals(readIn)) {
                    selected = i;
                }
            }
            dropdown(R.string.dict_label_read_in, labels, selected).setOnItemClickListener(
                    (parent, view, pos, id) -> readIn = pos > 0 ? languages.get(pos - 1).getKey() : "");
        }

        void show() {
            final ScrollView scrollView = new ScrollView(context);
            scrollView.addView(layout);
            // Every field as opened: Cancel (or Back) asks before discarding
            // typed work instead of losing it silently.
            final String initialState = state();
            final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                    .setTitle(existing != null ? R.string.dict_edit_title : R.string.dict_add_title)
                    .setView(scrollView)
                    .setPositiveButton(R.string.dict_save, null)
                    .setNeutralButton(R.string.dict_preview, null)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setCancelable(false)
                    .create();
            SettingsDialogs.show(dialog);

            // After show(): the buttons do not exist before it. Set here, not
            // in the builder, so that they do not close the dialog by themselves.
            final Runnable close = () -> {
                dialog.dismiss();
                from.reopen();
            };
            final Runnable cancel = () -> {
                if (state().equals(initialState)) {
                    close.run();
                    return;
                }
                SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                        .setTitle(R.string.dict_discard_title)
                        .setMessage(R.string.dict_discard_message)
                        .setPositiveButton(R.string.dict_discard_action, (d, w) -> close.run())
                        .setNegativeButton(android.R.string.cancel, null)
                        .create());
            };
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> cancel.run());
            // Not cancelable (a tap outside must not lose work), but Back must
            // still answer: TalkBack's back gesture did nothing here.
            dialog.getOnBackPressedDispatcher().addCallback(new androidx.activity.OnBackPressedCallback(true) {
                @Override
                public void handleOnBackPressed() {
                    cancel.run();
                }
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                final UserDictionary rule = checkedRule();
                if (rule == null) {
                    return;
                }
                if (existing != null) {
                    mgr.setRule(ruleIndex, rule);
                } else {
                    mgr.addRule(rule);
                }
                Toast.makeText(context, R.string.dict_rule_saved, Toast.LENGTH_SHORT).show();
                // Live audio preview: hear the new pronunciation immediately.
                previewText(context, spokenText(rule));
                close.run();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                final String replacement = textOf(etReplacement).trim();
                previewText(context, replacement.isEmpty() ? textOf(etPattern).trim() : replacement);
            });
        }

        /** Everything the dialog can change, as one comparable string. */
        private String state() {
            return textOf(etPattern) + '\n' + textOf(etReplacement) + '\n' + textOf(etPhonemes) + '\n'
                    + textOf(etLanguage) + '\n' + category + '\n' + readIn + '\n'
                    + cbWholeWord.isChecked() + cbCaseSensitive.isChecked() + cbRegex.isChecked();
        }

        /** The rule as typed, or null once the field that is wrong says why. */
        private UserDictionary checkedRule() {
            final String pattern = textOf(etPattern).trim();
            final String replacement = textOf(etReplacement).replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
            final String phonemes = textOf(etPhonemes).trim();
            if (pattern.isEmpty()) {
                return refuse(etPattern, context.getString(R.string.dict_error_empty_pattern));
            }
            fieldError(etPattern, null);
            fieldError(etPhonemes, null);
            if (cbRegex.isChecked()) {
                final int groups;
                try {
                    groups = Pattern.compile(pattern).matcher("").groupCount();
                } catch (PatternSyntaxException e) {
                    return refuse(etPattern, context.getString(R.string.dict_error_invalid_regex));
                }
                // "$2" with one group would fail at every match, silently
                // (speech falls back to the unreplaced text).
                final int used = highestGroupReference(replacement);
                if (used > groups) {
                    return refuse(etReplacement, context.getString(R.string.dict_error_missing_group, used, groups));
                }
            }
            fieldError(etReplacement, null);
            if (phonemes.contains("[[") || phonemes.contains("]]")) {
                return refuse(etPhonemes, context.getString(R.string.dict_error_invalid_phonemes));
            }
            final UserDictionary rule = new UserDictionary(pattern, replacement, cbCaseSensitive.isChecked(),
                    cbRegex.isChecked(), cbWholeWord.isChecked(), textOf(etLanguage).trim(), category, phonemes);
            rule.setReadIn(readIn);
            // It compiled above: this is UserDictionary's guard against
            // patterns that could hang speech (too long, nested repeats).
            return rule.isValid() ? rule : refuse(etPattern, context.getString(R.string.dict_error_unsafe_regex));
        }

        private static UserDictionary refuse(EditText field, String message) {
            fieldError(field, message);
            field.requestFocus();
            return null;
        }
    }

    private static String textOf(EditText et) {
        return et.getText() != null ? et.getText().toString() : "";
    }
}
