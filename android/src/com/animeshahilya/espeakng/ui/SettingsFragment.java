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
import com.animeshahilya.espeakng.TtsSettingsActivity;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.DialogFragment;
import androidx.preference.ListPreference;
import androidx.preference.MultiSelectListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceScreen;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.piper.PiperSettings;
import com.animeshahilya.espeakng.ui.preference.HeadingListDialogFragment;
import com.animeshahilya.espeakng.ui.preference.HeadingMultiSelectDialogFragment;
import com.animeshahilya.espeakng.ui.preference.SeekBarDialogFragment;
import com.animeshahilya.espeakng.ui.preference.SeekBarPreference;
import com.animeshahilya.espeakng.ui.preference.SpeakPunctuationDialogFragment;
import com.animeshahilya.espeakng.ui.preference.SpeakPunctuationPreference;
import com.animeshahilya.espeakng.ui.preference.SupportedLanguagesDialogFragment;
import com.animeshahilya.espeakng.ui.preference.SupportedLanguagesPreference;
import com.animeshahilya.espeakng.ui.preference.VoiceVariantDialogFragment;
import com.animeshahilya.espeakng.ui.preference.VoiceVariantPreference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class SettingsFragment extends PreferenceFragmentCompat {
    private static final String TAG = "SettingsFragment";
    private static final String DIALOG_FRAGMENT_TAG =
            "androidx.preference.PreferenceFragment.DIALOG";

    private static final String STATE_CHAIN = "settings_screen_chain";
    private static final String STATE_TARGET = "settings_row_key";
    private static final String STATE_SEARCH_TARGET = "settings_search_target";

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        // Rotation/process recreation: remember which sub-page was open so
        // the rebuilt tree can be walked back to it (see onRootScreenReady).
        if (savedInstanceState != null) {
            final ArrayList<String> chain = savedInstanceState.getStringArrayList(STATE_CHAIN);
            if (chain != null && !chain.isEmpty()) {
                mRestoredChain = chain;
                mRestoredTargetKey = savedInstanceState.getString(STATE_TARGET);
            }
            mPendingSearchTarget = savedInstanceState.getString(STATE_SEARCH_TARGET);
        }
        // The fragment has its own PreferenceManager, separate from the
        // activity's. Everything on this screen persists through it, so it
        // must use the device-protected file that TtsService reads. A
        // Preference left on the default credential-encrypted storage has
        // no effect on speech, and its stray file is what #2536 copied
        // over the real settings on every screen reader restart.
        getPreferenceManager().setStorageDeviceProtected();
        // A loading row until the engine has loaded; see
        // SettingsBuilder.createPreferences(). An empty screen left TalkBack users on a
        // blank page for seconds with no indication anything was coming.
        final PreferenceScreen loading = getPreferenceManager().createPreferenceScreen(requireContext());
        final Preference loadingRow = new Preference(requireContext());
        loadingRow.setTitle(R.string.settings_loading);
        loadingRow.setSelectable(false);
        loading.addPreference(loadingRow);
        mLoadingRow = loadingRow;
        setPreferenceScreen(loading);
        SettingsBuilder.createPreferences(this);
    }

    // setTargetFragment is deprecated in general, but it is the documented
    // mechanism here: PreferenceDialogFragmentCompat.onCreate() requires a
    // target implementing DialogPreference.TargetFragment (which
    // PreferenceFragmentCompat does) and resolves the preference through
    // it - without this every custom dialog crashes on open.
    // Framework auto-showed nested PreferenceScreens in dialogs. AndroidX
    // does neither: base onPreferenceTreeClick only handles the deprecated
    // android:fragment path, and onNavigateToScreen merely delegates to an
    // OnPreferenceStartScreenCallback nobody implements (verified against
    // the 1.2.1 source - calling it is a silent no-op). So this fragment
    // re-roots itself instead: same manager, no tree rebuild. Back pops
    // through the activity's OnBackPressedCallback (registered in
    // TtsSettingsActivity.onCreate), which calls popToParent() before
    // finishing. Each stack entry remembers the row that opened the next
    // page (and the parent's scroll position), so Back puts focus back on
    // that row instead of the top of the parent: re-scanning a whole page
    // to return to one row is the single biggest TalkBack friction here.
    // The stack of screen keys is also saved across rotation
    // (onSaveInstanceState) and walked again once the tree is rebuilt.
    private static final class Frame {
        final PreferenceScreen screen;
        final String openerKey;
        final int openerPosition;

        Frame(PreferenceScreen screen, String openerKey, int openerPosition) {
            this.screen = screen;
            this.openerKey = openerKey;
            this.openerPosition = openerPosition;
        }
    }

    private final Deque<Frame> mScreenStack = new ArrayDeque<>();
    /** The chain of PreferenceScreen keys to restore after recreation. */
    private ArrayList<String> mRestoredChain;
    private String mRestoredTargetKey;
    /** Last row clicked or landed on; saved so rotation can refocus it. */
    private String mLastRowKey;
    /** The "Loading voices..." row, retitled if the load fails. */
    private Preference mLoadingRow;

    /** Load failed: say so on the row itself (a fading Toast is unreplayable by ear). */
    public void showLoadFailed() {
        if (mLoadingRow != null) {
            mLoadingRow.setTitle(R.string.settings_load_failed);
        }
    }
    /** Search target waiting for the advanced-options rebuild to finish. */
    private String mPendingSearchTarget;

    /** Where the row that opens a page is in the list; 0 when it is not in it. */
    private int positionOf(String openerKey) {
        final androidx.recyclerview.widget.RecyclerView.Adapter<?> adapter =
                getView() != null && openerKey != null ? getListView().getAdapter() : null;
        return adapter instanceof androidx.preference.PreferenceGroupAdapter ? Math.max(0,
                ((androidx.preference.PreferenceGroupAdapter) adapter).getPreferenceAdapterPosition(openerKey)) : 0;
    }

    private void pushCurrent(String openerKey) {
        final PreferenceScreen current = getPreferenceScreen();
        if (current != null) {
            mScreenStack.push(new Frame(current, openerKey, positionOf(openerKey)));
        }
    }

    @Override
    public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        // Screen keys from the root down to the showing page, oldest first.
        // A page built in code has no key (or sits below one), so the chain
        // simply stops at the deepest page the rebuilt tree can reach.
        final ArrayList<String> chain = new ArrayList<>();
        final ArrayList<Frame> frames = new ArrayList<>(mScreenStack);
        java.util.Collections.reverse(frames);
        boolean truncated = false;
        for (Frame frame : frames) {
            if (frame.screen == mRootScreen) {
                continue;
            }
            final String key = frame.screen.getKey();
            if (key == null) {
                truncated = true; // a page built in code: nothing below it is findable from the root
                break;
            }
            chain.add(key);
        }
        final PreferenceScreen showing = getPreferenceScreen();
        if (!truncated && showing != null && showing != mRootScreen && mSearchResults == null) {
            final String key = showing.getKey();
            if (key != null) {
                chain.add(key);
            }
        }
        outState.putStringArrayList(STATE_CHAIN, chain);
        outState.putString(STATE_TARGET, mLastRowKey);
        outState.putString(STATE_SEARCH_TARGET, mPendingSearchTarget);
    }

    @Override
    public boolean onPreferenceTreeClick(Preference preference) {
        if (preference != null && preference.getKey() != null
                && preference.getKey().startsWith(SEARCH_RESULT_PREFIX)) {
            final String result = preference.getKey().substring(SEARCH_RESULT_PREFIX.length());
            navigateToSearchResult(result.substring(result.indexOf(':') + 1));
            return true;
        }
        if (preference != null && preference.getKey() != null) {
            mLastRowKey = preference.getKey();
        }
        if (preference instanceof PreferenceScreen) {
            pushCurrent(preference.getKey());
            setPreferenceScreen((PreferenceScreen) preference);
            updateTitle();
            focusFirstRow();
            return true;
        }
        return super.onPreferenceTreeClick(preference);
    }

    /**
     * Returns to the parent screen if navigated into a sub-screen, putting
     * focus and scroll back on the row that opened the child page.
     *
     * @return true if a sub-screen was showing and the parent restored.
     */
    public boolean popToParent() {
        final Frame frame = mScreenStack.poll();
        if (frame == null) {
            return false;
        }
        // Leaving the search-results screen by Back/Up (not via
        // clearSearchQuery) must drop the field too: a stale non-null made
        // the next search push no parent frame, so Back skipped a level.
        if (getPreferenceScreen() == mSearchResults) {
            mSearchResults = null;
        }
        PiperSettings.onShown(frame.screen); // a natural-voice page refreshes what changed below it
        setPreferenceScreen(frame.screen);
        updateTitle();
        final View view = getView();
        if (view != null && frame.openerKey != null) {
            final Frame returning = frame;
            view.post(() -> {
                if (!scrollToKey(returning.openerKey)) {
                    // The opener row is gone (its voice was deleted): land on
                    // the one that took its place, not at the top of the list.
                    focusRowAt(returning.openerPosition);
                }
            });
        } else {
            focusFirstRow();
        }
        return true;
    }

    /** Scrolls to adapter {@code position} and moves accessibility focus there. */
    private void focusRowAt(final int position) {
        final View root = getView();
        if (root == null) {
            return;
        }
        final View list = root.findViewById(androidx.preference.R.id.recycler_view);
        if (!(list instanceof androidx.recyclerview.widget.RecyclerView)) {
            focusFirstRow();
            return;
        }
        final androidx.recyclerview.widget.RecyclerView recycler =
                (androidx.recyclerview.widget.RecyclerView) list;
        final int row = recycler.getAdapter() == null ? position
                : Math.max(0, Math.min(position, recycler.getAdapter().getItemCount() - 1));
        recycler.scrollToPosition(row);
        focusWhenLaidOut(recycler, row, this::focusFirstRow);
    }

    /** Moves accessibility focus to a row the list was just scrolled to: it may take a few frames to be there. */
    private static void focusWhenLaidOut(androidx.recyclerview.widget.RecyclerView recycler, int position,
                                         Runnable orElse) {
        recycler.post(new Runnable() {
            private int attempts;

            @Override public void run() {
                try {
                    final androidx.recyclerview.widget.RecyclerView.ViewHolder holder =
                            recycler.findViewHolderForAdapterPosition(position);
                    if (holder != null) {
                        holder.itemView.performAccessibilityAction(
                                android.view.accessibility.AccessibilityNodeInfo
                                        .ACTION_ACCESSIBILITY_FOCUS, null);
                    } else if (attempts++ < 5) {
                        recycler.postDelayed(this, 60);
                    } else {
                        orElse.run();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Could not move TalkBack focus", e);
                }
            }
        });
    }

    /**
     * Opens a page built in code (the natural-voice download and voice
     * pages) one level below the current one, so Back returns here.
     *
     * @param openerKey key of the row that opened it, for focus restore on
     *                  Back; null when the caller does not know it.
     */
    public void pushScreen(PreferenceScreen screen, String openerKey) {
        SettingsBuilder.decoratePreferenceScreens(screen);
        pushCurrent(openerKey);
        setPreferenceScreen(screen);
        updateTitle();
        focusFirstRow();
    }

    /**
     * Moves TalkBack focus to the first row after a screen change.
     * Re-rooting swaps the whole list silently: sighted users see a new
     * list from the top, but a screen reader's focus stays where the old
     * list's position was -- potentially mid-list or on nothing. The
     * announcement alone (see updateTitle()) tells the user where they
     * landed without moving them there; this completes it. Sighted users
     * only get the scroll reset, never a focus jump.
     */
    private void focusFirstRow() {
        final View root = getView();
        final Activity activity = getActivity();
        if (root == null || activity == null) {
            return;
        }
        final View list = root.findViewById(androidx.preference.R.id.recycler_view);
        if (!(list instanceof androidx.recyclerview.widget.RecyclerView)) {
            return;
        }
        final androidx.recyclerview.widget.RecyclerView recycler =
                (androidx.recyclerview.widget.RecyclerView) list;
        recycler.scrollToPosition(0);
        android.view.accessibility.AccessibilityManager am =
                (android.view.accessibility.AccessibilityManager)
                        activity.getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (am == null || !am.isEnabled()) {
            return;
        }
        recycler.post(new Runnable() {
            @Override public void run() {
                try {
                    View targetRow = null;
                    for (int i = 0; i < recycler.getChildCount(); i++) {
                        View child = recycler.getChildAt(i);
                        if (child != null && child.getVisibility() == View.VISIBLE && child.getHeight() > 0) {
                            targetRow = child;
                            break;
                        }
                    }
                    if (targetRow == null) {
                        androidx.recyclerview.widget.RecyclerView.ViewHolder holder =
                                recycler.findViewHolderForAdapterPosition(0);
                        targetRow = holder != null ? holder.itemView : null;
                    }
                    if (targetRow != null) {
                        targetRow.performAccessibilityAction(
                                android.view.accessibility.AccessibilityNodeInfo
                                        .ACTION_ACCESSIBILITY_FOCUS, null);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Could not move TalkBack focus", e);
                }
            }
        });
    }

    /**
     * Scrolls the current screen's list to the row for {@code key} and
     * moves TalkBack focus to it. Used after search navigation so the
     * user lands on the match, and on Back so the user lands on the row
     * that opened the child page, not the top of its screen.
     *
     * @return true when the row exists on the showing screen.
     */
    private boolean scrollToKey(final String key) {
        final View root = getView();
        if (root == null || key == null) {
            return false;
        }
        final View list = root.findViewById(androidx.preference.R.id.recycler_view);
        if (!(list instanceof androidx.recyclerview.widget.RecyclerView)) {
            return false;
        }
        final androidx.recyclerview.widget.RecyclerView recycler =
                (androidx.recyclerview.widget.RecyclerView) list;
        final androidx.recyclerview.widget.RecyclerView.Adapter<?> adapter = recycler.getAdapter();
        if (!(adapter instanceof androidx.preference.PreferenceGroupAdapter)) {
            return false;
        }
        final int target = ((androidx.preference.PreferenceGroupAdapter) adapter).getPreferenceAdapterPosition(key);
        if (target < 0) {
            return false;
        }
        mLastRowKey = key;
        if (recycler.getLayoutManager() instanceof androidx.recyclerview.widget.LinearLayoutManager) {
            ((androidx.recyclerview.widget.LinearLayoutManager) recycler.getLayoutManager())
                    .scrollToPositionWithOffset(target, 0);
        } else {
            recycler.scrollToPosition(target);
        }
        focusWhenLaidOut(recycler, target, () -> { }); // not there: focus stays put
        return true;
    }

    /** The row TalkBack was on when a dialog, or anything else, came over this window. */
    private Preference mRowLeft;

    /**
     * Puts TalkBack back on the row it was on when a dialog closes. By itself
     * it started again at the first row on the screen: its own memory of the
     * place goes by the page's title, and is lost once that title changes.
     */
    private void keepRow(boolean hasWindowFocus) {
        final androidx.recyclerview.widget.RecyclerView recycler = getView() != null ? getListView() : null;
        if (recycler == null
                || !(recycler.getAdapter() instanceof androidx.preference.PreferenceGroupAdapter)) {
            return;
        }
        if (!hasWindowFocus) {
            // Still set: one dialog gave way to the next before TalkBack was put back.
            if (mRowLeft == null) {
                mRowLeft = rowInFocus();
            }
        } else if (mRowLeft != null) {
            recycler.post(() -> {
                if (mRowLeft == null || !recycler.hasWindowFocus()) {
                    return;
                }
                // Not there any more when the dialog had the page rebuilt: that sets its own focus.
                final int position = ((androidx.preference.PreferenceGroupAdapter) recycler.getAdapter())
                        .getPreferenceAdapterPosition(mRowLeft);
                mRowLeft = null;
                if (position >= 0) {
                    focusWhenLaidOut(recycler, position, () -> { });
                }
            });
        }
    }

    /** The row TalkBack is on, or null. */
    public Preference rowInFocus() {
        final androidx.recyclerview.widget.RecyclerView recycler = getListView();
        for (int i = 0; i < recycler.getChildCount(); i++) {
            final View row = recycler.getChildAt(i);
            final int position = recycler.getChildAdapterPosition(row);
            if (row.isAccessibilityFocused() && position >= 0) {
                return ((androidx.preference.PreferenceGroupAdapter) recycler.getAdapter()).getItem(position);
            }
        }
        return null;
    }

    /** Remembers a row as the last focused one (for recreate-restore). */
    public void noteFocusedRow(String key) {
        if (key != null) {
            mLastRowKey = key;
        }
    }

    /**
     * Restores accessibility focus to a row after an in-page rebuild
     * destroyed it (PiperSettings' speed/speaker/use rows rebuild their
     * page on dismiss). Falls back to the first row when the row is gone.
     */
    public void refocusKey(String key) {
        final View root = getView();
        if (root == null) {
            return;
        }
        // The list takes over a rebuilt page's rows in a posted step of its
        // own: before it, a row that was just added is not there to be found.
        final PreferenceScreen page = getPreferenceScreen();
        root.post(() -> {
            if (getPreferenceScreen() == page && (key == null || !scrollToKey(key))) {
                focusFirstRow();
            }
        });
    }

    // Settings search: rows are tagged with this prefix so a tap can be
    // told apart from a real preference click in onPreferenceTreeClick.
    private static final String SEARCH_RESULT_PREFIX = "search_result::";
    private static final int SEARCH_MAX_RESULTS = 50;

    /** The full inflated tree; search always runs against this, not the showing screen. */
    private PreferenceScreen mRootScreen;
    private final List<SearchEntry> mSearchIndex = new ArrayList<SearchEntry>();
    /** Target key -> chain of sub-screen keys from the root. */
    private final Map<String, List<String>> mSearchChains = new HashMap<String, List<String>>();
    /** Non-null while the results screen is showing. */
    private PreferenceScreen mSearchResults;

    private static final class SearchEntry {
        final String key;
        final String title;
        final String detail;
        /** What a query is looked for in, lower case. */
        final String haystack;
        final List<String> chain;

        /** @param keywords extra searchable words, never shown: what users type for a
         *                 row whose title uses another word ("speed" for the rate);
         *                 null for an option, found by its own name only. */
        SearchEntry(String key, String title, String detail, String keywords,
                    List<String> chain) {
            this.key = key;
            this.title = title;
            this.detail = detail;
            this.haystack = (keywords == null ? title : title + "\n" + detail + "\n" + keywords)
                    .toLowerCase(Locale.ROOT);
            this.chain = chain;
        }
    }

    /** Words a user might type for a row titled differently, matched but never
     *  displayed. English in every language: a translated app is searched by
     *  its own titles, and often in English too. */
    private static String searchKeywords(String key) {
        if (key == null) {
            return "";
        }
        switch (key) {
            case VoiceSettings.PREF_RATE:
                return "speed faster slower words per minute";
            case VoiceSettings.PREF_RATE_BOOST_LEVEL:
                return "speed boost faster maximum beyond limit";
            case VoiceSettings.PREF_PITCH:
                return "voice tone pitch high low";
            case VoiceSettings.PREF_PITCH_RANGE:
                return "pitch range expression";
            case VoiceSettings.PREF_VOLUME:
                return "loudness volume quiet loud";
            case VoiceSettings.PREF_VARIANT:
                return "character voice variant klatt type";
            case VoiceSettings.PREF_PUNCTUATION_LEVEL:
                return "speak punctuation symbols marks pause";
            case VoiceSettings.PREF_USER_DICTIONARY:
                return "dictionary pronunciation custom words replace";
            case VoiceSettings.PREF_SLEEP_TIMER:
                return "timer sleep stop reading apps bedtime";
            case "sub_natural_voices":
                return "piper neural human natural voices download";
            case "action_recent_speech":
                return "recent speech history repeat last said";
            case "espeak_read_everyday":
                return "currency otp pin";
            case "espeak_force_set":
                return "keep lock force apps";
            case "piper_natural_only":
                return "turn off disable espeak";
            case "piper_fuller_sound":
                return "rich warm bass tone equalizer enhancement quality";
            case "piper_engines":
                return "kokoro kale hide voices";
            case "piper_short_lists":
                return "show more all voices top best five";
            case "piper_show_personal":
                return "personal non-commercial permission emma phoebe john denis nastya anastasia phonon gradium";
            case "espeak_opt_parts":
                return "warmth clarity buzz loudness limiter distortion clicks";
            case "show_advanced":
                return "advanced more options simple nvda";
            case "action_nvda_defaults":
                return "reset defaults nvda recommended restore";
            case "espeak_supported_languages":
                return "languages list picker show favorites voices";
            default:
                return "";
        }
    }

    /** Called once the engine-backed tree exists; indexes every titled row. */
    void onRootScreenReady(PreferenceScreen root) {
        final boolean firstReady = mRootScreen == null;
        final boolean freshOpen = firstReady && mRestoredChain == null && mPendingSearchTarget == null;
        mRootScreen = root;
        mSearchIndex.clear();
        mSearchChains.clear();
        if (root != null) {
            walkSearchTree(root, new ArrayList<String>(), root.getTitle());
        }
        restoreAfterRecreation(root);
        if (mPendingSearchTarget != null) {
            final String pending = mPendingSearchTarget;
            mPendingSearchTarget = null;
            navigateToSearchResult(pending);
        } else if (freshOpen) {
            // First load finished: put focus on the first row, instead of
            // leaving it wherever the framework default drops it. The window
            // title has already named the app.
            focusFirstRow();
        }
    }

    /**
     * After rotation/process recreation the fragment is new but the saved
     * chain of page keys survived: walk the rebuilt tree back down to the
     * page that was showing and refocus the row that was last used there,
     * instead of dumping the user at the root. Pages built in code have no
     * key to find, so restoration stops at the deepest page that exists.
     */
    private void restoreAfterRecreation(PreferenceScreen root) {
        if (mRestoredChain == null || root == null || !isAdded()) {
            return;
        }
        final ArrayList<String> chain = mRestoredChain;
        final String target = mRestoredTargetKey;
        mRestoredChain = null;
        mRestoredTargetKey = null;
        PreferenceScreen current = root;
        for (String key : chain) {
            final Preference next = current.findPreference(key);
            if (!(next instanceof PreferenceScreen)) {
                break;
            }
            mScreenStack.push(new Frame(current, key, 0));
            current = (PreferenceScreen) next;
        }
        if (current == root) {
            // Root page (e.g. after toggling "Show advanced options", which
            // recreates): still land back on the row that was focused.
            final View rootView = getView();
            if (rootView != null && target != null) {
                if (VoiceSettings.PREF_SHOW_ADVANCED.equals(target)) {
                    final boolean on = EspeakApp.prefs(requireContext())
                            .getBoolean(VoiceSettings.PREF_SHOW_ADVANCED, false);
                    announce(getString(on ? R.string.advanced_shown : R.string.advanced_hidden));
                }
                rootView.post(() -> {
                    if (!scrollToKey(target)) {
                        focusFirstRow();
                    }
                });
            }
            return;
        }
        setPreferenceScreen(current);
        updateTitle();
        final View view = getView();
        if (view != null && target != null) {
            view.post(() -> {
                if (!scrollToKey(target)) {
                    focusFirstRow();
                }
            });
        } else {
            focusFirstRow();
        }
    }

    private boolean advancedShown() {
        return EspeakApp.prefs(requireContext()).getBoolean(VoiceSettings.PREF_SHOW_ADVANCED, false);
    }

    private void walkSearchTree(androidx.preference.PreferenceGroup group,
            List<String> chain, CharSequence crumb) {
        for (int i = 0; i < group.getPreferenceCount(); i++) {
            final Preference p = group.getPreference(i);
            // Invisible rows are indexed too (advanced options off): finding
            // them turns the switch on and lands there, instead of reporting
            // "no match" for settings that exist one toggle away.
            if (p == null) {
                continue;
            }
            if (!(p instanceof PreferenceScreen) && p instanceof androidx.preference.PreferenceGroup) {
                // A category: its rows belong to the page it is on.
                walkSearchTree((androidx.preference.PreferenceGroup) p, chain, crumb);
                continue;
            }
            if (p.getTitle() == null) {
                continue;
            }
            if (p instanceof PreferenceScreen) {
                final List<String> sub = new ArrayList<String>(chain);
                sub.add(p.getKey());
                final String detail = crumb != null ? crumb.toString() : "";
                mSearchIndex.add(new SearchEntry(p.getKey(), p.getTitle().toString(), detail,
                        searchKeywords(p.getKey()), sub));
                mSearchChains.put(p.getKey(), sub);
                // Full ancestor breadcrumb, so a deep result names its page
                // path by ear, not only its immediate parent.
                final String subCrumb = crumb == null || crumb.length() == 0
                        ? p.getTitle().toString() : crumb + ", " + p.getTitle();
                walkSearchTree((PreferenceScreen) p, sub, subCrumb);
            } else {
                if (p.getKey() == null || p.getKey().startsWith(SEARCH_RESULT_PREFIX)) {
                    continue;
                }
                // Its summary lists the options that are on, found below by name.
                final boolean switches = p instanceof com.animeshahilya.espeakng.ui.preference.SwitchSetPreference;
                CharSequence summary = switches ? null : p.getSummary();
                final String detail = (summary != null && summary.length() > 0 ? summary.toString() + ", " : "")
                        + (crumb != null ? crumb.toString() : "");
                mSearchIndex.add(new SearchEntry(p.getKey(), p.getTitle().toString(), detail,
                        searchKeywords(p.getKey()), chain));
                if (!mSearchChains.containsKey(p.getKey())) {
                    mSearchChains.put(p.getKey(), chain);
                }
                if (switches) {
                    // "Markdown" finds the tick box inside "Clean up text", and
                    // the result says which row and page it is on.
                    final String where = p.getTitle() + (detail.isEmpty() ? "" : ", " + detail);
                    for (CharSequence option : ((MultiSelectListPreference) p).getEntries()) {
                        mSearchIndex.add(new SearchEntry(p.getKey(), option.toString(), where, null, chain));
                    }
                }
            }
        }
    }

    private final android.os.Handler mSearchHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable mPendingSearch;
    private static final long SEARCH_DEBOUNCE_MS = 350;

    /**
     * Filters the whole tree for {@code query} and shows the matches.
     * Returns true when the query was consumed (including "not ready").
     *
     * @param focusResult true for an explicit submit: the results are shown
     *                    at once and focus moves to the first one. Typing,
     *                    by contrast, is debounced and never steals focus
     *                    from the search field - rebuilding the page (and
     *                    announcing its title) on every keystroke is noise
     *                    a TalkBack user cannot type through.
     */
    public boolean setSearchQuery(String query, boolean focusResult) {
        final String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (mPendingSearch != null) {
            mSearchHandler.removeCallbacks(mPendingSearch);
            mPendingSearch = null;
        }
        if (q.isEmpty()) {
            clearSearchQuery();
            return true;
        }
        if (mRootScreen == null || !isAdded()) {
            final Activity activity = getActivity();
            if (activity != null) {
                Toast.makeText(activity, R.string.search_not_ready, Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        final Runnable show = () -> {
            mPendingSearch = null;
            showSearchResults(q, focusResult);
        };
        if (focusResult) {
            show.run();
        } else {
            mPendingSearch = show;
            mSearchHandler.postDelayed(show, SEARCH_DEBOUNCE_MS);
        }
        return true;
    }

    private void showSearchResults(String q, boolean focusResult) {
        if (!isAdded()) {
            return;
        }
        // Reindex every query: rows reveal and hide as settings change
        // (e.g. the custom intonation group), and the index is ~60 rows.
        onRootScreenReady(mRootScreen);
        final List<SearchEntry> matches = new ArrayList<SearchEntry>();
        for (SearchEntry e : mSearchIndex) {
            if (matches.size() >= SEARCH_MAX_RESULTS) {
                break;
            }
            if (e.haystack.contains(q)) {
                matches.add(e);
            }
        }
        if (mSearchResults == null) {
            // Remember the row search started from: clearing it lands back
            // there (opener restore), not at the top of the page.
            pushCurrent(mLastRowKey);
        }
        final PreferenceScreen results =
                getPreferenceManager().createPreferenceScreen(requireContext());
        // The title is the announcement while typing: the count itself.
        results.setTitle(matches.isEmpty() ? getString(R.string.search_no_match)
                : getResources().getQuantityString(R.plurals.search_results_count,
                        matches.size(), matches.size()));
        if (matches.isEmpty()) {
            final Preference empty = new Preference(requireContext());
            empty.setTitle(R.string.search_no_match);
            empty.setSelectable(false);
            results.addPreference(empty);
        } else {
            // Numbered: several options of one row can match, and keys must differ.
            for (int i = 0; i < matches.size(); i++) {
                final SearchEntry e = matches.get(i);
                final Preference row = new Preference(requireContext());
                row.setKey(SEARCH_RESULT_PREFIX + i + ':' + e.key);
                row.setTitle(e.title);
                row.setSummary(e.detail);
                results.addPreference(row);
            }
        }
        mSearchResults = results;
        setPreferenceScreen(results);
        updateTitle();
        if (focusResult) {
            focusFirstRow();
        }
    }

    /** Leaves the results screen, returning to the screen search replaced. */
    public void clearSearchQuery() {
        if (mPendingSearch != null) {
            mSearchHandler.removeCallbacks(mPendingSearch);
            mPendingSearch = null;
        }
        if (mSearchResults == null) {
            return;
        }
        mSearchResults = null;
        popToParent();
    }

    /** Follows one search result to its row: root, down its chain, scroll. */
    private void navigateToSearchResult(String targetKey) {
        final List<String> chain = mSearchChains.get(targetKey);
        mSearchResults = null;
        // Collapse the search field first (its collapse listener calls
        // clearSearchQuery, a no-op now that mSearchResults is null), so
        // focus order does not start with a stale expanded field.
        if (getActivity() instanceof TtsSettingsActivity) {
            ((TtsSettingsActivity) getActivity()).collapseSettingsSearch();
        }
        // Silent reset, not popToParent(): each pop would announce and
        // refocus, so following one result would chatter through every
        // screen on the way back to the root.
        PreferenceScreen current = getPreferenceScreen();
        Frame frame;
        while ((frame = mScreenStack.poll()) != null) {
            current = frame.screen;
        }
        if (current == null || chain == null || mRootScreen == null) {
            return;
        }
        // Walk from the root (the stack reset above may have landed on a
        // code-built page with no key path from the real root).
        current = mRootScreen;
        Preference target = null;
        boolean hidden = false;
        for (String screenKey : chain) {
            final Preference next = current.findPreference(screenKey);
            if (!(next instanceof PreferenceScreen)) {
                return;
            }
            hidden |= !next.isVisible();
            mScreenStack.push(new Frame(current, screenKey, 0));
            current = (PreferenceScreen) next;
        }
        target = targetKey.equals(current.getKey()) ? current : current.findPreference(targetKey);
        if (target != null && !target.isVisible()) {
            hidden = true;
        }
        // Still hidden with advanced options on, the row belongs to another
        // setting that is off (digit group size without digit grouping): its
        // page opens instead. Recreating for it again would never end.
        if (hidden && !advancedShown()) {
            // Advanced options are off: turn them on, rebuild, and finish
            // this navigation once the new tree is ready (pending target
            // survives the recreation in saved state).
            mPendingSearchTarget = targetKey;
            EspeakApp.prefs(requireContext()).edit()
                    .putBoolean(VoiceSettings.PREF_SHOW_ADVANCED, true).apply();
            if (getActivity() != null) {
                getActivity().recreate();
            }
            return;
        }
        finishSearchNavigation(current, targetKey);
    }

    /** Lands on {@code current} after a search navigation: focus the row, or the page itself. */
    private void finishSearchNavigation(PreferenceScreen current, String targetKey) {
        setPreferenceScreen(current);
        updateTitle();
        final boolean isScreenTarget = targetKey.equals(current.getKey());
        // The list binds the new screen on a posted message; scroll after it.
        final View view = getView();
        if (view != null) {
            view.post(() -> {
                if (isScreenTarget || !scrollToKey(targetKey)) {
                    focusFirstRow();
                }
            });
        }
    }

    private void updateTitle() {
        Activity activity = getActivity();
        if (activity instanceof AppCompatActivity) {
            androidx.appcompat.app.ActionBar actionBar =
                    ((AppCompatActivity) activity).getSupportActionBar();
            if (actionBar != null) {
                PreferenceScreen screen = getPreferenceScreen();
                CharSequence title;
                if (mScreenStack.isEmpty() || screen == null || screen.getTitle() == null) {
                    title = getString(R.string.app_name);
                } else {
                    title = screen.getTitle();
                }
                // The toolbar passes this on as the window's pane title, so
                // TalkBack says the new page by itself, once.
                actionBar.setTitle(TtsSettingsActivity.fittingTitle(activity, title));
                actionBar.setDisplayHomeAsUpEnabled(
                        !mScreenStack.isEmpty() || !TtsSettingsActivity.openedFromLauncher(activity));
            }
        }
    }

    /** The hidden live region one-shot announcements go through. */
    private TextView mAnnouncer;

    /** One-shot polite announcement through a hidden live region. */
    public void announce(CharSequence text) {
        SettingsDialogs.announceLive(mAnnouncer, text);
    }

    @Override
    public void onResume() {
        super.onResume();
        // The Voice preset tile or Tasker may have switched presets while
        // this screen was in the background: "In use" follows.
        final PreferenceScreen shown = getPreferenceScreen();
        if (shown != null && getContext() != null) {
            VoicePresets.refresh(getContext(), shown, TtsSettingsActivity.getPrefs());
        }
    }

    @Override
    public void onDisplayPreferenceDialog(Preference preference) {
        final androidx.fragment.app.FragmentManager fragments = getParentFragmentManager();
        if (preference.getKey() == null || findPreference(preference.getKey()) == null
                || fragments.isStateSaved() || fragments.findFragmentByTag(DIALOG_FRAGMENT_TAG) != null) {
            return; // the page was left with the tap still on its way, or a second tap: a dialog without its row crashes
        }
        if (preference instanceof VoiceVariantPreference) {
            showDialogTargeted(VoiceVariantDialogFragment.newInstance(preference.getKey()));
            return;
        }
        if (preference instanceof SpeakPunctuationPreference) {
            showDialogTargeted(SpeakPunctuationDialogFragment.newInstance(preference.getKey()));
            return;
        }
        if (preference instanceof SeekBarPreference) {
            showDialogTargeted(SeekBarDialogFragment.newInstance(preference.getKey()));
            return;
        }
        if (preference instanceof SupportedLanguagesPreference) {
            showDialogTargeted(SupportedLanguagesDialogFragment.newInstance(preference.getKey()));
            return;
        }
        // Built-in list/multi-choice dialogs (rate boost, capitals, script
        // languages, switch sets): the framework's own fragments, plus the
        // title heading + focus treatment the custom dialogs get.
        if (preference instanceof MultiSelectListPreference) {
            showDialogTargeted(HeadingMultiSelectDialogFragment.newInstance(preference.getKey()));
            return;
        }
        if (preference instanceof ListPreference) {
            showDialogTargeted(HeadingListDialogFragment.newInstance(preference.getKey()));
            return;
        }
        super.onDisplayPreferenceDialog(preference);
    }

    /**
     * A dialog brought back with the activity (Android ended the app behind it)
     * comes before the settings it edits, which load in the background: without
     * its row it crashed. Called before the restored views are made.
     */
    public static void dropRestoredDialog(androidx.fragment.app.FragmentActivity activity) {
        final androidx.fragment.app.FragmentManager fragments = activity.getSupportFragmentManager();
        final androidx.fragment.app.Fragment dialog = fragments.findFragmentByTag(DIALOG_FRAGMENT_TAG);
        if (dialog != null) {
            fragments.beginTransaction().remove(dialog).commitNow();
        }
    }

    // Single choke point for the custom dialogs above. setTargetFragment
    // is deprecated in general (see the comment on this fragment), but it
    // is the documented mechanism for PreferenceDialogFragmentCompat,
    // which resolves its preference through the target: at once, while the
    // row is there. Shown later, it crashed when the page changed meanwhile.
    @SuppressWarnings("deprecation")
    private void showDialogTargeted(DialogFragment fragment) {
        fragment.setTargetFragment(this, 0);
        fragment.showNow(getParentFragmentManager(), DIALOG_FRAGMENT_TAG);
    }

    @Override
    public void onDestroyView() {
        if (mPendingSearch != null) {
            mSearchHandler.removeCallbacks(mPendingSearch);
            mPendingSearch = null;
        }
        super.onDestroyView();
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        setDivider(null);
        // Rows change at once: TalkBack focus set on a row that was still fading
        // in was thrown back to a row nearby, or off the screen.
        getListView().setItemAnimator(null);
        view.getViewTreeObserver().addOnWindowFocusChangeListener(this::keepRow);
        if (view instanceof ViewGroup) {
            mAnnouncer = SettingsDialogs.hiddenLiveRegion(requireContext());
            ((ViewGroup) view).addView(mAnnouncer);
        }
        // While the engine loads, the screen is one "Loading voices" row: say
        // so when that takes a moment. A quick load goes straight to the
        // settings, without a message that is already out of date.
        view.postDelayed(() -> {
            if (mRootScreen == null && isAdded()) {
                announce(getString(R.string.settings_loading));
            }
        }, 1000);
        // AndroidX hosts the list in a RecyclerView, not a ListView.
        final View listView = view.findViewById(androidx.preference.R.id.recycler_view);
        if (listView instanceof androidx.recyclerview.widget.RecyclerView) {
            androidx.recyclerview.widget.RecyclerView rv = (androidx.recyclerview.widget.RecyclerView) listView;
            rv.setClipToPadding(false);
            rv.setBackgroundColor(androidx.core.content.ContextCompat.getColor(
                    requireContext(), R.color.ios_grouped_background));
            rv.addItemDecoration(new com.animeshahilya.espeakng.ui.preference.InsetGroupedItemDecoration(requireContext()));
        } else if (listView instanceof ViewGroup) {
            ((ViewGroup) listView).setClipToPadding(false);
        }
        final Context context = getActivity();
        final View.OnApplyWindowInsetsListener insetsListener = new View.OnApplyWindowInsetsListener() {
            // getSystemWindowInset* was deprecated in API 30; kept for the
            // pre-R branch, which has no WindowInsets.Type API. Content is
            // edge-to-edge (fitsSystemWindows=false on android.R.id.content),
            // and ActionBarOverlayLayout leaves the list at y=0 under the
            // status bar and the overlaid action bar - pad top past both so
            // the first row is reachable, bottom past the nav bar so the
            // last row can scroll clear of it. Action-bar height comes from
            // the laid-out container: resolving android.R.attr.actionBarSize
            // against the M3 theme over-reports here and leaves a dead gap.
            @Override
            @SuppressWarnings("deprecation")
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int topInset = 0;
                int bottomInset = 0;
                // Landscape: the navigation bar and the camera cutout sit
                // at the sides. The action bar already avoids them; without
                // these the list ran under the navigation bar (switches
                // half hidden) and out of line with the title.
                int leftInset = 0;
                int rightInset = 0;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    topInset = insets.getInsets(WindowInsets.Type.statusBars()).top;
                    bottomInset = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                    final android.graphics.Insets sides = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    leftInset = sides.left;
                    rightInset = sides.right;
                } else {
                    topInset = insets.getSystemWindowInsetTop();
                    bottomInset = insets.getSystemWindowInsetBottom();
                    leftInset = insets.getSystemWindowInsetLeft();
                    rightInset = insets.getSystemWindowInsetRight();
                }
                int actionBarHeight = 0;
                Activity activity = getActivity();
                if (activity instanceof AppCompatActivity
                        && ((AppCompatActivity) activity).getSupportActionBar() != null) {
                    View abContainer = activity.findViewById(
                            androidx.appcompat.R.id.action_bar_container);
                    if (abContainer != null && abContainer.getHeight() > 0) {
                        actionBarHeight = abContainer.getHeight();
                    }
                }
                if (listView != null && context != null) {
                    listView.setPadding(
                            leftInset,
                            topInset + actionBarHeight,
                            rightInset,
                            bottomInset + TtsSettingsActivity.dpToPx(context, 16)
                    );
                }
                return insets;
            }
        };
        view.setOnApplyWindowInsetsListener(insetsListener);
        if (listView != null) {
            listView.setOnApplyWindowInsetsListener(insetsListener);
        }
        view.requestApplyInsets();
        // The action bar may still be 0-tall on the first insets pass;
        // re-apply once it has measured so top padding clears it.
        final View abContainer = getActivity() != null
                ? getActivity().findViewById(androidx.appcompat.R.id.action_bar_container)
                : null;
        if (abContainer != null) {
            // Its top is the status bar's height (the insets the list
            // gets already include the action bar).
            abContainer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                    backStatusBar(getActivity(), v, t));
            if (abContainer.getHeight() > 0) {
                backStatusBar(getActivity(), abContainer, abContainer.getTop());
            }
            abContainer.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b,
                                           int ol, int ot, int or, int ob) {
                    if (b - t > 0) {
                        v.removeOnLayoutChangeListener(this);
                        view.requestApplyInsets();
                    }
                }
            });
        }
    }

    private static final String STATUS_BAR_BACKING = "status_bar_backing";

    /**
     * Paints the status bar strip with the action bar's background. The
     * window is edge-to-edge (enforced from targetSdk 35, where
     * statusBarColor is ignored) and the list scrolls under its top padding,
     * so rows scrolled up showed through above the action bar.
     */
    private static void backStatusBar(Activity activity, View actionBar, int height) {
        if (activity == null) return;
        final View decorView = activity.getWindow().getDecorView();
        if (!(decorView instanceof android.widget.FrameLayout)
                || actionBar.getBackground() == null) {
            return;
        }
        final android.widget.FrameLayout decor = (android.widget.FrameLayout) decorView;
        // Insets are being dispatched: change the hierarchy after the pass.
        decor.post(() -> {
            View strip = decor.findViewWithTag(STATUS_BAR_BACKING);
            if (strip == null) {
                strip = new View(activity) {
                    // AppCompat's action bar background has no constant
                    // state to copy; draw its top (a flat colour) instead.
                    @Override
                    protected void onDraw(android.graphics.Canvas canvas) {
                        final android.graphics.drawable.Drawable bg = actionBar.getBackground();
                        if (bg != null) bg.draw(canvas);
                    }
                };
                strip.setWillNotDraw(false);
                strip.setTag(STATUS_BAR_BACKING);
                strip.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                decor.addView(strip, new android.widget.FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, height, android.view.Gravity.TOP));
            } else if (strip.getLayoutParams().height != height) {
                strip.getLayoutParams().height = height;
                strip.requestLayout();
            }
        });
    }
}
