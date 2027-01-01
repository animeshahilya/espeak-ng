package com.animeshahilya.espeakng.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.animeshahilya.espeakng.BuildConfig;
import com.animeshahilya.espeakng.R;
import com.animeshahilya.espeakng.TtsSettingsActivity;
import com.animeshahilya.espeakng.text.UserDictionary;
import com.animeshahilya.espeakng.text.UserDictionaryManager;
import com.animeshahilya.espeakng.ui.SettingsFragment;
import com.animeshahilya.espeakng.ui.UserDictionaryScreen;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * What the settings screens hand to a screen reader: the nodes and events
 * TalkBack speaks from. The test itself is the accessibility service.
 */
@RunWith(AndroidJUnit4.class)
public class SettingsTalkBackTest {
    @ClassRule
    public static final KeepUserSettings KEEP = new KeepUserSettings();

    private static final long TIMEOUT_MS = 20_000;

    private Instrumentation mInstrumentation;
    private UiAutomation mUi;
    private Context mContext;
    private Activity mActivity;
    private final List<String> mPaneTitles = Collections.synchronizedList(new ArrayList<>());
    private final List<String> mLiveTexts = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void openSettings() {
        mInstrumentation = InstrumentationRegistry.getInstrumentation();
        mUi = mInstrumentation.getUiAutomation();
        mContext = mInstrumentation.getTargetContext();
        TtsSettingsActivity.getPrefs().edit()
                .putInt("espeak_whats_new_seen", Integer.MAX_VALUE)
                .putBoolean("show_advanced", true).commit();
        mUi.setOnAccessibilityEventListener(this::record);
        mActivity = mInstrumentation.startActivitySync(new Intent(mContext, TtsSettingsActivity.class)
                .setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        await(withText(R.string.setting_default_rate));
    }

    @After
    public void close() {
        mUi.setOnAccessibilityEventListener(null);
        if (mActivity != null) {
            mInstrumentation.runOnMainSync(mActivity::finish);
        }
    }

    private void record(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        final AccessibilityNodeInfo source = event.getSource();
        if (source == null) {
            return;
        }
        final int change = event.getContentChangeTypes();
        if (source.getPaneTitle() != null && (change & (AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE
                | AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED)) != 0) {
            mPaneTitles.add(source.getPaneTitle().toString());
        }
        if (source.getLiveRegion() != 0 && source.getText() != null && source.getText().length() > 0) {
            mLiveTexts.add(source.getText().toString());
        }
    }

    private Predicate<AccessibilityNodeInfo> withText(int res) {
        final String text = mContext.getString(res);
        return n -> n.getText() != null && text.contentEquals(n.getText());
    }

    private AccessibilityNodeInfo await(Predicate<AccessibilityNodeInfo> wanted) {
        final long end = SystemClock.uptimeMillis() + TIMEOUT_MS;
        final long settle = SystemClock.uptimeMillis() + 2000;
        do {
            final AccessibilityNodeInfo found = find(mUi.getRootInActiveWindow(), wanted);
            if (found != null) {
                return found;
            }
            // Rows below the fold are not on screen yet.
            final AccessibilityNodeInfo list = find(mUi.getRootInActiveWindow(), n -> n.isScrollable()
                    && !"android.widget.SeekBar".contentEquals(n.getClassName()));
            if (list == null || SystemClock.uptimeMillis() < settle
                    || !list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                SystemClock.sleep(100);
            } else {
                SystemClock.sleep(400);
            }
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Not on screen");
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, Predicate<AccessibilityNodeInfo> wanted) {
        if (node == null || wanted.test(node)) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final AccessibilityNodeInfo found = find(node.getChild(i), wanted);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** The clickable row or button holding a text. */
    private static AccessibilityNodeInfo actionable(AccessibilityNodeInfo node) {
        while (node != null && !node.isClickable()) {
            node = node.getParent();
        }
        return node;
    }

    private void click(AccessibilityNodeInfo node) {
        final AccessibilityNodeInfo target = actionable(node);
        if (!target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            android.util.Log.w("SettingsTalkBackTest", "retry " + target + " refresh " + target.refresh());
            SystemClock.sleep(300);
            assertTrue(target.toString(), target.performAction(AccessibilityNodeInfo.ACTION_CLICK));
        }
        mInstrumentation.waitForIdleSync();
    }

    private String stateOf(AccessibilityNodeInfo node) {
        final CharSequence state = AccessibilityNodeInfoCompat.wrap(node).getStateDescription();
        return state != null ? state.toString() : null;
    }

    private static CharSequence actionLabel(AccessibilityNodeInfo node, int id) {
        for (AccessibilityNodeInfo.AccessibilityAction a : node.getActionList()) {
            if (a.getId() == id) {
                return a.getLabel();
            }
        }
        return null;
    }

    private static boolean hasActionLabelled(AccessibilityNodeInfo node, String label) {
        for (AccessibilityNodeInfo.AccessibilityAction a : node.getActionList()) {
            if (a.getLabel() != null && label.contentEquals(a.getLabel())) {
                return true;
            }
        }
        return false;
    }

    /** Adding a rule crashed in 2.17 and 2.18; Back did nothing in it. */
    @Test
    public void addRuleOpensAndBackLeavesIt() {
        mInstrumentation.runOnMainSync(() -> UserDictionaryScreen.show(mActivity));
        click(await(withText(R.string.dict_add_rule)));
        await(withText(R.string.dict_add_title));
        mUi.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); // may only close the keyboard
        SystemClock.sleep(500);
        if (find(mUi.getRootInActiveWindow(), withText(R.string.dict_add_title)) != null) {
            mUi.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        }
        await(withText(R.string.setting_user_dictionary));
    }

    @Test
    public void ruleRowSaysTheRuleAndOffersItsActions() {
        final UserDictionaryManager rules = UserDictionaryManager.getInstance(mContext);
        final int index = rules.getRules().size();
        rules.addRule(new UserDictionary("talkbacktest", "spoken", false, false, true, "",
                UserDictionary.CATEGORY_MAIN, ""));
        try {
            mInstrumentation.runOnMainSync(() -> UserDictionaryScreen.show(mActivity));
            final AccessibilityNodeInfo row = await(n -> n.getContentDescription() != null
                    && n.getContentDescription().toString().startsWith("talkbacktest"));
            assertEquals(mContext.getString(R.string.accessibility_action_open),
                    String.valueOf(actionLabel(row, AccessibilityNodeInfo.ACTION_CLICK)));
            assertNotNull(row.getCollectionItemInfo());
            assertTrue(hasActionLabelled(row, mContext.getString(R.string.dict_action_delete)));
            for (AccessibilityNodeInfo.AccessibilityAction a : row.getActionList()) {
                if (a.getLabel() != null && mContext.getString(R.string.dict_action_edit).contentEquals(a.getLabel())) {
                    assertTrue(row.performAction(a.getId()));
                }
            }
            await(withText(R.string.dict_edit_title));
        } finally {
            rules.removeRule(index);
        }
    }

    @Test
    public void sliderRowIsAdjustableWithoutOpeningIt() {
        final String title = mContext.getString(R.string.setting_default_pitch);
        final Predicate<AccessibilityNodeInfo> slider = n -> n.getContentDescription() != null
                && title.contentEquals(n.getContentDescription());
        AccessibilityNodeInfo row = await(slider);
        assertEquals("android.widget.SeekBar", row.getClassName().toString());
        assertNull("the row's own texts are stops too", find(row, n -> n.getText() != null && n.isImportantForAccessibility()));
        final String before = stateOf(row);
        final String stored = TtsSettingsActivity.getPrefs().getString("espeak_pitch", null);
        assertNotNull(before);
        assertTrue(row.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD));
        mInstrumentation.waitForIdleSync();
        // The value reaches accessibility services a moment after the action returns.
        final long end = SystemClock.uptimeMillis() + 3000;
        AccessibilityNodeInfo after = await(slider);
        while (before.equals(stateOf(after)) && SystemClock.uptimeMillis() < end) {
            SystemClock.sleep(50);
            after = await(slider);
        }
        assertNotEquals(before, stateOf(after));
        assertNotEquals(stored, TtsSettingsActivity.getPrefs().getString("espeak_pitch", null));
        click(after);
        await(withText(R.string.resetToDefault)); // a double tap still opens the dialog
    }

    @Test
    public void focusComesBackToTheRowThatOpenedADialog() {
        final String title = mContext.getString(R.string.setting_default_pitch);
        final Predicate<AccessibilityNodeInfo> slider = n -> n.getContentDescription() != null
                && title.contentEquals(n.getContentDescription());
        // Without it Android takes no accessibility focus.
        final AccessibilityServiceInfo info = mUi.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE;
        mUi.setServiceInfo(info);
        SystemClock.sleep(500);
        final AccessibilityNodeInfo row = await(slider);
        assertTrue(row.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS));
        click(row);
        final AccessibilityNodeInfo reset = await(withText(R.string.resetToDefault));
        SystemClock.sleep(500); // as long as TalkBack takes
        assertTrue(reset.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS));
        assertTrue(mUi.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK));
        AccessibilityNodeInfo focus = null;
        for (int i = 0; i < 50 && (focus == null || !slider.test(focus)); i++) {
            SystemClock.sleep(100);
            focus = mUi.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
        }
        assertTrue("focus is on " + focus, focus != null && slider.test(focus));
        info.flags &= ~AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE;
        mUi.setServiceInfo(info);
    }

    @Test
    public void pageChangeIsSaidOnce() {
        final String page = mContext.getString(R.string.screen_text_processing_title);
        final AccessibilityNodeInfo row = actionable(await(withText(R.string.screen_text_processing_title)));
        assertNotNull(row.getCollectionItemInfo());
        assertEquals(mContext.getString(R.string.accessibility_action_open),
                String.valueOf(actionLabel(row, AccessibilityNodeInfo.ACTION_CLICK)));
        mPaneTitles.clear();
        mLiveTexts.clear();
        click(row);
        await(withText(R.string.setting_symbol_set));
        SystemClock.sleep(1500);
        assertEquals(1, Collections.frequency(mPaneTitles, page));
        assertFalse(mLiveTexts.contains(page));
    }

    /** A content description on a text field replaces what is in it. */
    @Test
    public void variantFieldsSayTheirValue() {
        click(await(withText(R.string.espeak_variant)));
        final AccessibilityNodeInfo field = await(n -> n.getViewIdResourceName() != null
                && n.getViewIdResourceName().endsWith(":id/variant"));
        assertTrue(field.getText() != null && field.getText().length() > 0);
        assertNull(field.getContentDescription());
    }

    @Test
    public void punctuationCharactersShowOnlyForCustom() {
        click(await(withText(R.string.espeak_speak_punctuation)));
        final Predicate<AccessibilityNodeInfo> field = n -> "android.widget.EditText".contentEquals(n.getClassName());
        final AccessibilityNodeInfo custom = await(n -> n.getContentDescription() != null
                && n.getContentDescription().toString().startsWith(mContext.getString(R.string.punctuation_custom) + "."));
        assertNull(find(mUi.getRootInActiveWindow(), field));
        assertTrue(custom.performAction(AccessibilityNodeInfo.ACTION_CLICK));
        assertNotNull(await(field));
    }

    /** A row another setting hides opens its page, with "Show advanced options" on or off. */
    @Test
    public void searchFindsARowAnotherSettingHides() {
        TtsSettingsActivity.getPrefs().edit().remove("espeak_digit_grouping").commit();
        final SettingsFragment settings = (SettingsFragment) ((TtsSettingsActivity) mActivity)
                .getSupportFragmentManager().findFragmentById(android.R.id.content);
        mInstrumentation.runOnMainSync(() ->
                settings.setSearchQuery(mContext.getString(R.string.setting_digit_threshold), true));
        click(await(withText(R.string.setting_digit_threshold)));
        await(withText(R.string.setting_digit_grouping));
        SystemClock.sleep(2000);
        assertFalse(mActivity.isDestroyed()); // it used to restart without end
    }

    /** A tick box inside a row is a result by its own name, and leads to its row. */
    @Test
    public void searchFindsATickBoxInsideARow() {
        final SettingsFragment settings = (SettingsFragment) ((TtsSettingsActivity) mActivity)
                .getSupportFragmentManager().findFragmentById(android.R.id.content);
        mInstrumentation.runOnMainSync(() -> settings.setSearchQuery("markdown", true));
        click(await(withText(R.string.setting_clean_markdown)));
        final AccessibilityNodeInfo row = actionable(await(withText(R.string.setting_cleanup_set)));
        assertNotNull(row.getCollectionItemInfo());
        click(row);
        final AccessibilityNodeInfo box = await(withText(R.string.setting_clean_markdown));
        assertEquals("android.widget.CheckBox", box.getClassName().toString());
    }

    /** Filled after the page is built, it was hidden as an empty category in 2.20 and before. */
    @Test
    public void voiceForEachLanguageShowsWithoutAdvancedOptions() {
        Assume.assumeTrue("eSpeak-only build", BuildConfig.NATURAL_VOICES); // CI's emulator
        TtsSettingsActivity.getPrefs().edit().putBoolean("show_advanced", false)
                .putBoolean("piper_enabled", true).commit();
        final Instrumentation.ActivityMonitor remade =
                mInstrumentation.addMonitor(TtsSettingsActivity.class.getName(), null, false);
        mInstrumentation.runOnMainSync(mActivity::recreate);
        mActivity = mInstrumentation.waitForMonitorWithTimeout(remade, TIMEOUT_MS);
        click(await(withText(R.string.screen_natural_voices_title)));
        await(withText(R.string.category_piper_languages));
    }

    /** GitHub issue 7: the page changed between the tap on a row and its dialog. A second tap opens no second dialog. */
    @Test
    public void dialogOfARowThatIsGoneStaysClosed() {
        final androidx.fragment.app.FragmentActivity activity = (androidx.fragment.app.FragmentActivity) mActivity;
        final androidx.fragment.app.FragmentManager fragments = activity.getSupportFragmentManager();
        final int[] open = new int[3];
        mInstrumentation.runOnMainSync(() -> {
            final SettingsFragment settings = settings(fragments);
            final androidx.preference.PreferenceScreen page = settings.getPreferenceScreen();
            final androidx.preference.Preference row = settings.findPreference("espeak_rate");
            final androidx.preference.PreferenceScreen other = settings.getPreferenceManager().createPreferenceScreen(activity);
            settings.onDisplayPreferenceDialog(row); // the page changes before the next message
            settings.onDisplayPreferenceDialog(row);
            settings.setPreferenceScreen(other);
            fragments.executePendingTransactions();
            open[0] = dialogs(fragments);
            fragments.getFragments().stream().filter(f -> f instanceof androidx.fragment.app.DialogFragment)
                    .forEach(f -> ((androidx.fragment.app.DialogFragment) f).dismissNow());
            settings.onDisplayPreferenceDialog(row); // the tap came after the page had changed
            fragments.executePendingTransactions();
            open[1] = dialogs(fragments);
            settings.setPreferenceScreen(page);
            settings.onDisplayPreferenceDialog(row);
            open[2] = dialogs(fragments);
        });
        assertEquals("[1, 0, 1]", java.util.Arrays.toString(open));
    }

    private static SettingsFragment settings(androidx.fragment.app.FragmentManager fragments) {
        return (SettingsFragment) fragments.getFragments().stream().filter(f -> f instanceof SettingsFragment).findFirst().get();
    }

    private static int dialogs(androidx.fragment.app.FragmentManager fragments) {
        return (int) fragments.getFragments().stream().filter(f -> f instanceof androidx.fragment.app.DialogFragment).count();
    }

    /** Android ended the app behind an open dialog: coming back must not crash. */
    @Test
    public void openDialogSurvivesTheActivityBeingRemade() {
        click(await(withText(R.string.screen_numbers_title)));
        click(await(withText(R.string.category_number_everyday)));
        await(n -> "OK".contentEquals(n.getText() == null ? "" : n.getText()));
        final Instrumentation.ActivityMonitor remade =
                mInstrumentation.addMonitor(TtsSettingsActivity.class.getName(), null, false);
        mInstrumentation.runOnMainSync(mActivity::recreate);
        mActivity = mInstrumentation.waitForMonitorWithTimeout(remade, TIMEOUT_MS);
        assertNotNull(mActivity);
        await(withText(R.string.category_number_everyday));
    }

    /** Rows of switches: each one a check box TalkBack can step to, and OK keeps the ticks. */
    @Test
    public void switchRowsAreCheckBoxesInOrder() {
        TtsSettingsActivity.getPrefs().edit().putBoolean("espeak_read_dates", false).commit();
        click(await(withText(R.string.screen_numbers_title)));
        click(await(withText(R.string.category_number_everyday)));
        final String[] labels = mContext.getResources().getStringArray(R.array.read_everyday_entries);
        await(n -> labels[0].contentEquals(n.getText() == null ? "" : n.getText()));
        final AccessibilityNodeInfo list = find(mUi.getRootInActiveWindow(),
                n -> n.getCollectionInfo() != null && n.getChildCount() == labels.length);
        assertNotNull(list);
        for (int i = 0; i < labels.length; i++) {
            final AccessibilityNodeInfo row = list.getChild(i);
            assertEquals("android.widget.CheckBox", row.getClassName().toString());
            assertEquals(labels[i], row.getText().toString());
            assertEquals(i, row.getCollectionItemInfo().getRowIndex());
            assertTrue(row.isFocusable() && row.isClickable() && row.isVisibleToUser());
        }
        assertTrue(list.getChild(labels.length - 1).performAction(AccessibilityNodeInfo.ACTION_CLICK));
        click(await(n -> "OK".contentEquals(n.getText() == null ? "" : n.getText())));
        final long end = SystemClock.uptimeMillis() + 3000;
        while (!TtsSettingsActivity.getPrefs().getBoolean("espeak_read_dates", false)
                && SystemClock.uptimeMillis() < end) {
            SystemClock.sleep(50);
        }
        assertTrue(TtsSettingsActivity.getPrefs().getBoolean("espeak_read_dates", false));
    }
}
