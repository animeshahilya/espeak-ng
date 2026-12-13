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
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.text.AsciiUtils;
import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.TtsSettingsActivity;
import com.animeshahilya.espeakng.text.UserDictionary;
import com.animeshahilya.espeakng.text.UserDictionaryManager;
import com.animeshahilya.espeakng.Voice;

import android.content.Context;
import android.content.DialogInterface;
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
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import java.util.ArrayList;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import android.view.ViewParent;
import java.util.List;

/**
 * The user dictionary editor: rule list with search and category filter,
 * add/edit/delete, import/export and share. Opened from the settings screen.
 */
public final class UserDictionaryScreen {
    private UserDictionaryScreen() {
    }

    public static void show(final Context context) {
        showDialog(context, "", "all");
    }

    /**
     * Adds a Material outlined text field with a floating label for TalkBack.
     * The field itself lives in {@link SettingsDialogs}; this name stays for
     * the dictionary editor's own call sites.
     */
    public static EditText labeledInput(Context context, LinearLayout layout,
                                         String labelText, String hintText, String initial,
                                         int inputType) {
        return SettingsDialogs.labeledInput(context, layout, labelText, hintText, initial, inputType);
    }

    /**
     * Reports a field error through the wrapping TextInputLayout when there is
     * one (M3 error text under the outline, announced by TalkBack as part of
     * the field), falling back to the legacy EditText error popup otherwise.
     */
    private static void fieldError(EditText et, String message) {
        ViewParent parent = et.getParent();
        if (parent instanceof TextInputLayout) {
            ((TextInputLayout) parent).setError(message);
        } else {
            et.setError(message);
        }
    }

    /** Clears any TextInputLayout / EditText error on {@code et}. */
    private static void fieldErrorClear(EditText et) {
        fieldError(et, null);
    }

    private static class RuleViewHolder {
        TextView index;
        TextView pattern;
        TextView arrow;
        TextView replacement;
        TextView chipCategory;
        TextView chipMode;
        TextView chipLang;
        TextView chipPhoneme;
    }

    private static String filterValueFor(String[] filterValues, int pos) {
        return (pos >= 0 && pos < filterValues.length) ? filterValues[pos] : "all";
    }

    private static void showDialog(final Context context, final String searchQuery, final String categoryFilter) {
        showDialog(context, searchQuery, categoryFilter, -1, -1);
    }

    /**
     * @param focusPos display position to land accessibility focus on when
     *                 reopening after a sub-dialog (-1: the title, as usual)
     * @param scrollPos first-visible row to restore (-1: top)
     */
    private static void showDialog(final Context context, final String searchQuery, final String categoryFilter,
                                   final int focusPos, final int scrollPos) {
        final UserDictionaryManager mgr = UserDictionaryManager.getInstance(context);
        final List<UserDictionary> rules = mgr.getRules();

        final View dialogView = View.inflate(context, R.layout.user_dictionary_dialog, null);
        final EditText etSearch = dialogView.findViewById(R.id.dict_search);
        final MaterialAutoCompleteTextView spFilter = dialogView.findViewById(R.id.dict_filter_spinner);
        final ListView lvRules = dialogView.findViewById(R.id.dict_rules_list);
        final View emptyView = dialogView.findViewById(R.id.dict_empty_view);
        final TextView tvEmpty = dialogView.findViewById(R.id.dict_empty_text);

        final String[] filterNames = new String[] {
                context.getString(R.string.dict_filter_all),
                context.getString(R.string.dict_filter_main),
                context.getString(R.string.dict_filter_root),
                context.getString(R.string.dict_filter_abbrev),
                context.getString(R.string.dict_filter_character) };
        final String[] filterValues = new String[] {
                "all", UserDictionary.CATEGORY_MAIN,
                UserDictionary.CATEGORY_ROOT, UserDictionary.CATEGORY_ABBREV,
                UserDictionary.CATEGORY_CHARACTER };

        android.widget.ArrayAdapter<String> filterAdapter = new android.widget.ArrayAdapter<>(context,
                android.R.layout.simple_dropdown_item_1line, filterNames);
        spFilter.setAdapter(filterAdapter);

        int sel = 0;
        for (int i = 0; i < filterValues.length; i++) {
            if (filterValues[i].equals(categoryFilter)) { sel = i; break; }
        }
        // Exposed dropdowns show the selection as text (no selected-item
        // position like a Spinner); track the index alongside the field.
        final int[] filterPos = { sel };
        spFilter.setText(filterNames[sel], false);

        final TextView tvCount = dialogView.findViewById(R.id.dict_rules_count);

        final List<Integer> viewToReal = new ArrayList<>();
        final List<UserDictionary> displayedRules = new ArrayList<>();
        // Lowercase copies computed once per dialog open: the filter below
        // used to lowercase every pattern and replacement on every keystroke
        // (two allocations per rule), which stuttered on large imported
        // dictionaries. Labels are built lazily on tap for the same reason.
        final List<String> lowerPatterns = new ArrayList<>(rules.size());
        final List<String> lowerReplacements = new ArrayList<>(rules.size());
        for (UserDictionary r : rules) {
            lowerPatterns.add(AsciiUtils.toAsciiLowerCase(r.getPattern()));
            lowerReplacements.add(AsciiUtils.toAsciiLowerCase(r.getReplacement()));
        }

        final BaseAdapter listAdapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return displayedRules.size();
            }

            @Override
            public Object getItem(int position) {
                return displayedRules.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                RuleViewHolder holder;
                if (convertView == null) {
                    convertView = LayoutInflater.from(context).inflate(R.layout.item_user_dictionary_rule, parent, false);
                    holder = new RuleViewHolder();
                    holder.index = convertView.findViewById(R.id.rule_index);
                    holder.pattern = convertView.findViewById(R.id.rule_pattern);
                    holder.arrow = convertView.findViewById(R.id.rule_arrow);
                    holder.replacement = convertView.findViewById(R.id.rule_replacement);
                    holder.chipCategory = convertView.findViewById(R.id.chip_category);
                    holder.chipMode = convertView.findViewById(R.id.chip_mode);
                    holder.chipLang = convertView.findViewById(R.id.chip_lang);
                    holder.chipPhoneme = convertView.findViewById(R.id.chip_phoneme);
                    convertView.setTag(holder);
                } else {
                    holder = (RuleViewHolder) convertView.getTag();
                }

                UserDictionary r = displayedRules.get(position);
                holder.index.setText(context.getString(R.string.dict_rule_index, position + 1));
                holder.pattern.setText(r.getPattern());
                holder.replacement.setText(spokenAs(context, r));
                holder.chipCategory.setText(UserDictionary.categoryLabelRes(r.getCategory()));
                final int modeRes = r.isRegex() ? R.string.dict_mode_regex
                        : (r.isWholeWord() ? R.string.dict_mode_word : R.string.dict_mode_substring);
                holder.chipMode.setText(modeRes);

                if (!r.getLanguage().isEmpty()) {
                    holder.chipLang.setVisibility(View.VISIBLE);
                    holder.chipLang.setText(r.getLanguage());
                } else {
                    holder.chipLang.setVisibility(View.GONE);
                }

                if (r.hasPhonemeOverride()) {
                    holder.chipPhoneme.setVisibility(View.VISIBLE);
                    holder.chipPhoneme.setText(context.getString(R.string.dict_rule_phonemes, r.getPhonemes()));
                } else {
                    holder.chipPhoneme.setVisibility(View.GONE);
                }

                String a11y = context.getString(R.string.dict_a11y_rule,
                        position + 1, r.getPattern(), spokenAs(context, r),
                        context.getString(UserDictionary.categoryLabelRes(r.getCategory())),
                        context.getString(modeRes));
                if (!r.getLanguage().isEmpty()) {
                    a11y = context.getString(R.string.dict_a11y_rule_lang, a11y, r.getLanguage());
                }
                if (r.hasPhonemeOverride()) {
                    a11y = context.getString(R.string.dict_a11y_rule_phonemes, a11y, r.getPhonemes());
                }
                // Say what activation does: the row opens Preview/Edit/Delete,
                // which "double-tap to activate" alone never reveals by ear.
                a11y += context.getString(R.string.dict_a11y_rule_hint);
                convertView.setContentDescription(a11y);

                return convertView;
            }
        };
        lvRules.setAdapter(listAdapter);

        final Runnable updateList = () -> {
            String q = etSearch.getText() != null ? AsciiUtils.toAsciiLowerCase(etSearch.getText().toString().trim()) : "";
            String filter = filterValueFor(filterValues, filterPos[0]);

            viewToReal.clear();
            displayedRules.clear();
            for (int i = 0; i < rules.size(); i++) {
                UserDictionary r = rules.get(i);
                if (!"all".equals(filter) && !r.getCategory().equals(filter)) continue;
                if (!q.isEmpty() && !lowerPatterns.get(i).contains(q)
                        && !lowerReplacements.get(i).contains(q)) continue;
                viewToReal.add(i);
                displayedRules.add(r);
            }
            listAdapter.notifyDataSetChanged();
            if (tvCount != null) {
                if (viewToReal.size() == rules.size()) {
                    tvCount.setText(context.getResources().getQuantityString(R.plurals.dict_rules_count_all, rules.size(), rules.size()));
                } else {
                    tvCount.setText(context.getResources().getQuantityString(R.plurals.dict_rules_count, rules.size(), viewToReal.size(), rules.size()));
                }
            }
            if (displayedRules.isEmpty()) {
                emptyView.setVisibility(View.VISIBLE);
                tvEmpty.setText(rules.isEmpty()
                        ? context.getString(R.string.dict_empty)
                        : context.getString(R.string.dict_no_match));
            } else {
                emptyView.setVisibility(View.GONE);
            }
        };

        if (searchQuery != null && !searchQuery.isEmpty()) {
            etSearch.setText(searchQuery);
        }
        updateList.run();

        // Debounced like the language picker's count: typing "a-i-i-m-s"
        // must not re-filter a multi-thousand-rule dictionary per keystroke.
        // The category dropdown still filters immediately (single tap, and
        // the user waits on its result).
        final android.os.Handler filterHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable[] pendingFilter = new Runnable[1];
        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (pendingFilter[0] != null) {
                    filterHandler.removeCallbacks(pendingFilter[0]);
                }
                pendingFilter[0] = updateList;
                filterHandler.postDelayed(updateList, 200);
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        SettingsDialogs.hideKeyboardOnDone(etSearch);

        spFilter.setOnItemClickListener((parent, view, position, id) -> {
            filterPos[0] = position;
            updateList.run();
        });

        final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                .setTitle(context.getString(R.string.dict_title_count,
                        context.getString(R.string.setting_user_dictionary), rules.size()))
                .setView(dialogView)
                .setPositiveButton(R.string.dict_add_rule, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        showAddRuleDialog(context, etSearch.getText().toString(),
                                filterValueFor(filterValues, filterPos[0]),
                                lvRules.getFirstVisiblePosition());
                    }
                })
                .setNeutralButton(R.string.dict_import_export, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        showDictionaryImportExportDialog(context, etSearch.getText().toString(),
                                filterValueFor(filterValues, filterPos[0]),
                                lvRules.getFirstVisiblePosition());
                    }
                })
                .setNegativeButton(R.string.dialog_close, null)
                .create();

        lvRules.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < viewToReal.size()) {
                    final int scroll = lvRules.getFirstVisiblePosition();
                    dialog.dismiss();
                    showRuleActionsDialog(context, etSearch.getText().toString(),
                            filterValueFor(filterValues, filterPos[0]),
                            viewToReal.get(position),
                            ruleLabel(context, rules.get(viewToReal.get(position)), position),
                            position, scroll);
                }
            }
        });

        // A debounced filter still pending when the dialog closes must not
        // run against detached views.
        dialog.setOnDismissListener(d -> filterHandler.removeCallbacks(updateList));
        SettingsDialogs.show(dialog);
        if (scrollPos >= 0) {
            lvRules.setSelection(scrollPos);
        }
        if (focusPos >= 0) {
            focusListRow(lvRules, focusPos);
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
                SettingsDialogs.focusTitle(row);
            }
        }));
    }

    /**
     * One-row description for the rule actions dialog ("3. [Main] ... "),
     * built lazily on tap: the list filter used to build one per visible
     * row per keystroke, each costing several resource lookups.
     */
    /** The replacement, plus the language it is read in ("meeting, read in English"). */
    private static String spokenAs(Context context, UserDictionary r) {
        if (r.getReadIn().isEmpty()) {
            return r.getReplacement();
        }
        return context.getString(R.string.dict_rule_read_in,
                r.getReplacement().isEmpty() ? r.getPattern() : r.getReplacement(),
                com.animeshahilya.espeakng.piper.PiperSettings.languageName(r.getReadIn()));
    }

    private static String ruleLabel(Context context, UserDictionary r, int position) {
        final int rowModeRes = r.isRegex() ? R.string.dict_mode_regex
                : (r.isWholeWord() ? R.string.dict_mode_word : R.string.dict_mode_substring);
        return (position + 1) + ". [" + context.getString(UserDictionary.categoryLabelRes(r.getCategory())) + "] \""
                + r.getPattern() + "\" → \"" + spokenAs(context, r) + "\""
                + ((r.isRegex() || r.isWholeWord()) ? " [" + context.getString(rowModeRes) + "]" : "")
                + (r.hasPhonemeOverride() ? " [" + context.getString(R.string.dict_label_phoneme_tag) + "]" : "")
                + (r.getLanguage().isEmpty() ? "" : " [" + r.getLanguage() + "]");
    }

    /** TalkBack-friendly rule actions as a list (Preview / Edit / Delete) + Cancel. */
    private static void showRuleActionsDialog(final Context context, final String searchQuery,
                                              final String categoryFilter, final int realIdx,
                                              final String label, final int displayPos, final int scrollPos) {
        final UserDictionaryManager mgr = UserDictionaryManager.getInstance(context);
        final List<UserDictionary> current = mgr.getRules();
        if (realIdx < 0 || realIdx >= current.size()) {
            showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos);
            return;
        }
        final UserDictionary r = current.get(realIdx);
        final String[] actions = new String[] {
                context.getString(R.string.dict_action_preview),
                context.getString(R.string.dict_action_edit),
                context.getString(R.string.dict_action_delete) };
        // Details stay in the title: an AlertDialog with a message hides its
        // item list, which left this dialog with no actions at all.
        final AlertDialog actionsDialog = new MaterialAlertDialogBuilder(context)
                .setTitle(context.getString(R.string.dict_rule_title, r.getPattern()) + "\n" + label)
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            previewText(context, r.getReplacement().isEmpty()
                                    ? r.getPattern() : r.getReplacement());
                            showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos);
                        } else if (which == 1) {
                            showEditRuleDialog(context, searchQuery, categoryFilter, realIdx, displayPos, scrollPos);
                        } else {
                            final AlertDialog confirmDialog = new MaterialAlertDialogBuilder(context)
                                    .setTitle(R.string.dict_delete_confirm_title)
                                    .setMessage(context.getString(R.string.dict_delete_confirm_message, r.getPattern()))
                                    .setPositiveButton(R.string.dict_action_delete, new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface dialog, int w) {
                                            mgr.removeRule(realIdx);
                                            Toast.makeText(context, R.string.dict_rule_deleted,
                                                    Toast.LENGTH_SHORT).show();
                                            // The successor row shifts into this place.
                                            showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos);
                                        }
                                    })
                                    .setNegativeButton(android.R.string.cancel, new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface dialog, int w) {
                                            showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos);
                                        }
                                    })
                                    .create();
                            // Hardware Back / outside tap means the same Cancel.
                            confirmDialog.setOnCancelListener(dlg ->
                                    showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos));
                            SettingsDialogs.show(confirmDialog);
                        }
                    }
                })
                .setNegativeButton(R.string.dialog_back, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos);
                    }
                })
                .create();
        // Hardware Back / outside tap means the same Back (without this it
        // dismissed silently to the settings root, losing the editor place).
        actionsDialog.setOnCancelListener(dlg ->
                showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos));
        SettingsDialogs.show(actionsDialog);
    }

    private static void showDictionaryImportExportDialog(final Context context, final String searchQuery, final String categoryFilter,
                                                         final int scrollPos) {
        final CharSequence[] options = new CharSequence[] {
                context.getString(R.string.dict_share),
                context.getString(R.string.dict_export_file),
                context.getString(R.string.dict_import_file)
        };
        final AlertDialog toolsDialog = new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.dict_import_export_title)
                .setItems(options, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            shareDictionary(context, searchQuery, categoryFilter, scrollPos);
                        } else if (which == 1) {
                            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                            i.addCategory(Intent.CATEGORY_OPENABLE);
                            i.setType("text/plain");
                            i.putExtra(Intent.EXTRA_TITLE, "espeak_dictionary.dic");
                            SettingsBuilder.startForResult(context, i,
                                    TtsSettingsActivity.REQUEST_CODE_EXPORT_DICT);
                        } else if (which == 2) {
                            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                            i.addCategory(Intent.CATEGORY_OPENABLE);
                            i.setType("*/*");
                            SettingsBuilder.startForResult(context, i,
                                    TtsSettingsActivity.REQUEST_CODE_IMPORT_DICT);
                        }
                    }
                })
                .setNegativeButton(R.string.dialog_back, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        showDialog(context, searchQuery, categoryFilter, -1, scrollPos);
                    }
                })
                .create();
        toolsDialog.setOnCancelListener(dlg ->
                showDialog(context, searchQuery, categoryFilter, -1, scrollPos));
        SettingsDialogs.show(toolsDialog);
    }

    private static void shareDictionary(final Context context, final String searchQuery,
                                        final String categoryFilter, final int scrollPos) {
        final UserDictionaryManager mgr = UserDictionaryManager.getInstance(context);
        final List<UserDictionary> rules = mgr.getRules();
        if (rules == null || rules.isEmpty()) {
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
                        showDialog(context, searchQuery, categoryFilter, -1, scrollPos);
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

    private static void showAddRuleDialog(final Context context, final String searchQuery, final String categoryFilter,
                                          final int scrollPos) {
        showEditRuleDialog(context, searchQuery, categoryFilter, -1, -1, scrollPos);
    }

    private static void showEditRuleDialog(final Context context, final String searchQuery,
                                           final String categoryFilter, final int editIndex,
                                           final int displayPos, final int scrollPos) {
        final UserDictionaryManager mgr = UserDictionaryManager.getInstance(context);
        final UserDictionary existing = (editIndex >= 0 && editIndex < mgr.getRules().size())
                ? mgr.getRules().get(editIndex) : null;

        float density = context.getResources().getDisplayMetrics().density;
        int minTouch = (int) (48 * density + 0.5f);

        final LinearLayout layout = SettingsDialogs.column(context);
        final TextView announcer = SettingsDialogs.hiddenLiveRegion(context);
        layout.addView(announcer);

        final EditText etPattern = labeledInput(context, layout,
                context.getString(R.string.dict_label_pattern),
                context.getString(R.string.dict_hint_pattern),
                existing != null ? existing.getPattern() : null,
                android.text.InputType.TYPE_CLASS_TEXT);
        final EditText etReplacement = labeledInput(context, layout,
                context.getString(R.string.dict_label_replacement),
                context.getString(R.string.dict_hint_replacement),
                existing != null ? existing.getReplacement() : null,
                android.text.InputType.TYPE_CLASS_TEXT);
        final EditText etPhonemes = labeledInput(context, layout,
                context.getString(R.string.dict_label_phonemes),
                context.getString(R.string.dict_hint_phonemes),
                existing != null ? existing.getPhonemes() : null,
                android.text.InputType.TYPE_CLASS_TEXT);

        // Position <-> category string, in the same order as the dropdown's
        // own entries below (Main, Root, Abbrev, Character) - one array driving
        // both directions instead of two hand-written ternary chains.
        final String[] editCategoryValues = {UserDictionary.CATEGORY_MAIN, UserDictionary.CATEGORY_ROOT,
                UserDictionary.CATEGORY_ABBREV, UserDictionary.CATEGORY_CHARACTER};
        String preCat = existing != null ? existing.getCategory() : categoryFilter;
        int preCatIndex = java.util.Arrays.asList(editCategoryValues).indexOf(preCat);
        if (preCatIndex < 0) preCatIndex = 0;

        // Category picker as an M3 exposed dropdown, matching the voice-variant
        // and dictionary-filter fields: floating hint names it for TalkBack
        // (no separate label TextView + labelFor pair to keep in sync).
        final View categoryField = LayoutInflater.from(context)
                .inflate(R.layout.field_exposed_dropdown, layout, false);
        final TextInputLayout categoryLayout = categoryField.findViewById(R.id.dropdown_layout);
        categoryLayout.setHint(context.getString(R.string.dict_label_category));
        final MaterialAutoCompleteTextView spCategory = categoryField.findViewById(R.id.dropdown_field);
        android.widget.ArrayAdapter<String> catAdapter = new android.widget.ArrayAdapter<>(context,
                android.R.layout.simple_dropdown_item_1line,
                new String[]{context.getString(R.string.dict_filter_main),
                        context.getString(R.string.dict_filter_root),
                        context.getString(R.string.dict_filter_abbrev),
                        context.getString(R.string.dict_filter_character)});
        spCategory.setAdapter(catAdapter);
        spCategory.setText(catAdapter.getItem(preCatIndex), false);
        spCategory.setContentDescription(context.getString(R.string.dict_label_category));
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        spLp.bottomMargin = (int) (8 * density + 0.5f);
        categoryField.setLayoutParams(spLp);
        layout.addView(categoryField);

        final com.google.android.material.checkbox.MaterialCheckBox cbWholeWord =
                new com.google.android.material.checkbox.MaterialCheckBox(context);
        cbWholeWord.setText(R.string.dict_whole_word);
        cbWholeWord.setContentDescription(context.getString(R.string.dict_whole_word) + ". "
                + context.getString(R.string.dict_whole_word_summary));
        cbWholeWord.setChecked(existing != null ? existing.isWholeWord() : true);
        cbWholeWord.setMinimumHeight(minTouch);
        layout.addView(cbWholeWord);

        final com.google.android.material.checkbox.MaterialCheckBox cbCaseSensitive =
                new com.google.android.material.checkbox.MaterialCheckBox(context);
        cbCaseSensitive.setText(R.string.dict_case_sensitive);
        cbCaseSensitive.setContentDescription(context.getString(R.string.dict_case_sensitive));
        cbCaseSensitive.setChecked(existing != null && existing.isCaseSensitive());
        cbCaseSensitive.setMinimumHeight(minTouch);
        layout.addView(cbCaseSensitive);

        final com.google.android.material.checkbox.MaterialCheckBox cbRegex =
                new com.google.android.material.checkbox.MaterialCheckBox(context);
        cbRegex.setText(R.string.dict_regex);
        cbRegex.setContentDescription(context.getString(R.string.dict_regex) + ". "
                + context.getString(R.string.dict_regex_summary));
        cbRegex.setChecked(existing != null && existing.isRegex());
        cbRegex.setMinimumHeight(minTouch);
        layout.addView(cbRegex);

        final EditText etLanguage = labeledInput(context, layout,
                context.getString(R.string.dict_label_language),
                context.getString(R.string.dict_hint_language),
                existing != null ? existing.getLanguage() : null,
                android.text.InputType.TYPE_CLASS_TEXT);

        // "Read in": the usual voice, or a language's voice (ReadIn). The
        // user's own languages come first (Speech by language's, plus those
        // other entries read in), then the rest; each part sorted by name.
        final java.util.List<Voice> voices = com.animeshahilya.espeakng.SpeechSynthesis.cachedVoices();
        final java.util.Set<String> mine = new java.util.HashSet<>(
                LanguageCards.usedLanguages(EspeakApp.prefs(context), voices));
        for (UserDictionary r : mgr.getRules()) {
            mine.add(r.getReadIn());
        }
        final java.util.List<java.util.Map.Entry<String, String>> readInLanguages = new java.util.ArrayList<>(
                LanguageCards.languageNames(voices).entrySet());
        java.util.Collections.sort(readInLanguages, (a, b) -> {
            final boolean aMine = mine.contains(a.getKey());
            return aMine != mine.contains(b.getKey()) ? (aMine ? -1 : 1)
                    : a.getValue().compareToIgnoreCase(b.getValue());
        });
        final String[] readInLabels = new String[readInLanguages.size() + 1];
        readInLabels[0] = context.getString(R.string.dict_read_in_usual);
        final String[] chosenReadIn = {existing != null ? existing.getReadIn() : ""};
        String readInText = readInLabels[0];
        for (int i = 0; i < readInLanguages.size(); i++) {
            readInLabels[i + 1] = readInLanguages.get(i).getValue();
            if (readInLanguages.get(i).getKey().equals(chosenReadIn[0])) {
                readInText = readInLabels[i + 1];
            }
        }
        final View readInField = LayoutInflater.from(context)
                .inflate(R.layout.field_exposed_dropdown, layout, false);
        ((TextInputLayout) readInField.findViewById(R.id.dropdown_layout))
                .setHint(context.getString(R.string.dict_label_read_in));
        final MaterialAutoCompleteTextView spReadIn = readInField.findViewById(R.id.dropdown_field);
        spReadIn.setAdapter(new android.widget.ArrayAdapter<>(context,
                android.R.layout.simple_dropdown_item_1line, readInLabels));
        spReadIn.setText(readInText, false);
        spReadIn.setContentDescription(context.getString(R.string.dict_label_read_in));
        spReadIn.setOnItemClickListener((parent, view, pos, id) ->
                chosenReadIn[0] = pos > 0 ? readInLanguages.get(pos - 1).getKey() : "");
        readInField.setLayoutParams(new LinearLayout.LayoutParams(spLp));
        layout.addView(readInField);

        final String[] chosenCategory = new String[]{editCategoryValues[preCatIndex]};
        spCategory.setOnItemClickListener((parent, view, pos, id) -> {
            chosenCategory[0] = (pos >= 0 && pos < editCategoryValues.length)
                    ? editCategoryValues[pos] : UserDictionary.CATEGORY_MAIN;
            if (pos == 1 && cbWholeWord.isChecked()) {
                // Root rules match whole words only: say the side-effect out
                // loud instead of silently flipping a checkbox elsewhere.
                cbWholeWord.setChecked(false);
                SettingsDialogs.announceLive(announcer, context.getString(R.string.dict_whole_word)
                        + ": " + context.getString(R.string.setting_off));
            }
        });

        final ScrollView scrollView = new ScrollView(context);
        scrollView.addView(layout);

        // Snapshot of every field as opened: Cancel (or a hardware Back,
        // which cancelable=false turns into a no-op for this dialog) asks
        // before discarding typed work instead of losing it silently.
        final String initialState = editState(etPattern, etReplacement, etPhonemes, etLanguage,
                chosenCategory, cbWholeWord, cbCaseSensitive, cbRegex, chosenReadIn);

        final AlertDialog dialog = new MaterialAlertDialogBuilder(context)
                .setTitle(existing != null ? R.string.dict_edit_title : R.string.dict_add_title)
                .setView(scrollView)
                .setPositiveButton(R.string.dict_save, null)
                .setNeutralButton(R.string.dict_preview, null)
                .setNegativeButton(android.R.string.cancel, null)
                .setCancelable(false)
                .create();

        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            final boolean dirty = !editState(etPattern, etReplacement, etPhonemes, etLanguage,
                    chosenCategory, cbWholeWord, cbCaseSensitive, cbRegex, chosenReadIn)
                    .equals(initialState);
            if (!dirty) {
                dialog.dismiss();
                showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos);
                return;
            }
            SettingsDialogs.show(new MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.dict_discard_title)
                    .setMessage(R.string.dict_discard_message)
                    .setPositiveButton(R.string.dict_discard_action, (d, w) -> {
                        dialog.dismiss();
                        showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos);
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .create());
        });

        SettingsDialogs.show(dialog);

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String pattern = etPattern.getText().toString().trim();
                String replacement = etReplacement.getText().toString().replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
                String language = etLanguage.getText().toString().trim();
                String phonemes = etPhonemes.getText().toString().trim();

                if (pattern.isEmpty()) {
                    fieldError(etPattern, context.getString(R.string.dict_error_empty_pattern));
                    etPattern.requestFocus();
                    return;
                }

                fieldErrorClear(etPattern);
                fieldErrorClear(etPhonemes);

                if (cbRegex.isChecked()) {
                    final int groups;
                    try {
                        groups = java.util.regex.Pattern.compile(pattern).matcher("").groupCount();
                    } catch (java.util.regex.PatternSyntaxException e) {
                        fieldError(etPattern, context.getString(R.string.dict_error_invalid_regex));
                        etPattern.requestFocus();
                        return;
                    }
                    // "$2" with one group would fail at every match, silently
                    // (speech falls back to the unreplaced text).
                    final int used = highestGroupReference(replacement);
                    if (used > groups) {
                        fieldError(etReplacement, context.getString(
                                R.string.dict_error_missing_group, used, groups));
                        etReplacement.requestFocus();
                        return;
                    }
                }
                fieldErrorClear(etReplacement);

                if (phonemes.contains("[[") || phonemes.contains("]]")) {
                    fieldError(etPhonemes, context.getString(R.string.dict_error_invalid_phonemes));
                    etPhonemes.requestFocus();
                    return;
                }

                UserDictionary rule = new UserDictionary(
                        pattern,
                        replacement,
                        cbCaseSensitive.isChecked(),
                        cbRegex.isChecked(),
                        cbWholeWord.isChecked(),
                        language,
                        chosenCategory[0],
                        phonemes
                );
                rule.setReadIn(chosenReadIn[0]);

                if (!rule.isValid()) {
                    // It compiled above: this is UserDictionary's guard against
                    // patterns that could hang speech (too long, nested repeats).
                    fieldError(etPattern, context.getString(R.string.dict_error_unsafe_regex));
                    etPattern.requestFocus();
                    return;
                }

                dialog.dismiss();

                if (existing != null) {
                    UserDictionaryManager.getInstance(context).setRule(editIndex, rule);
                } else {
                    UserDictionaryManager.getInstance(context).addRule(rule);
                }
                Toast.makeText(context, R.string.dict_rule_saved, Toast.LENGTH_SHORT).show();

                // Live audio preview: hear the new pronunciation immediately.
                previewText(context, replacement.isEmpty() ? pattern : replacement);
                showDialog(context, searchQuery, categoryFilter, displayPos, scrollPos);
            }
        });

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String replacement = etReplacement.getText().toString().trim();
                String pattern = etPattern.getText().toString().trim();
                previewText(context, replacement.isEmpty() ? pattern : replacement);
            }
        });
    }

    /** Everything the edit dialog can change, as one comparable string. */
    private static String editState(EditText pattern, EditText replacement, EditText phonemes,
                                    EditText language, String[] category,
                                    android.widget.CompoundButton wholeWord,
                                    android.widget.CompoundButton caseSensitive,
                                    android.widget.CompoundButton regex, String[] readIn) {
        return textOf(pattern) + '\n' + textOf(replacement) + '\n' + textOf(phonemes) + '\n'
                + textOf(language) + '\n' + category[0] + '\n' + readIn[0] + '\n'
                + wholeWord.isChecked() + caseSensitive.isChecked() + regex.isChecked();
    }

    private static String textOf(EditText et) {
        return et != null && et.getText() != null ? et.getText().toString() : "";
    }

}



