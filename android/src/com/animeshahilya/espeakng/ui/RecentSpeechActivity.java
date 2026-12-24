/*
 * Copyright (C) 2026 eSpeak NG contributors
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

import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.speech.tts.TextToSpeech;
import android.text.format.DateUtils;
import android.util.Log;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.animeshahilya.espeakng.EspeakApp;
import com.animeshahilya.espeakng.R;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.BreakIterator;
import java.util.List;

/**
 * Recent speech (from {@link RecentSpeechTile} or Settings): the last things
 * said, newest first; one opens Say again / Say slowly / Spell / Copy. Speech
 * goes through this engine as this app, so it keeps the main settings and is
 * not itself kept ({@link AppCards#callerPackage}).
 */
public class RecentSpeechActivity extends AppCompatActivity {
    private static final String TAG = "RecentSpeechActivity";
    private static final float SLOW_RATE = 0.6f;
    private static final int MAX_SPELLED = 300;
    private static final int LABEL_CHARS = 160;
    private static final int SPACE_PAUSE_MS = 250;

    private TextToSpeech mTts;
    private boolean mTtsReady;
    private Runnable mPending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mTts = new TextToSpeech(this, status -> {
            mTtsReady = status == TextToSpeech.SUCCESS;
            if (mTtsReady && mPending != null) {
                mPending.run();
            }
            mPending = null;
        }, getPackageName());
        showList();
    }

    @Override
    protected void onDestroy() {
        if (mTts != null) {
            mTts.shutdown();
        }
        super.onDestroy();
    }

    private void showList() {
        final long now = System.currentTimeMillis();
        final List<RecentSpeech.Item> items = RecentSpeech.items(now);
        final MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recent_speech_title)
                .setOnCancelListener(d -> finish());
        if (!EspeakApp.prefs(this).getBoolean(RecentSpeech.PREF_ON, false)) {
            builder.setMessage(R.string.recent_speech_add_tile)
                    .setPositiveButton(android.R.string.ok, (d, w) -> finish());
        } else if (items.isEmpty()) {
            builder.setMessage(R.string.recent_speech_empty)
                    .setPositiveButton(android.R.string.ok, (d, w) -> finish());
        } else {
            // Rows show a shortened label, but TalkBack reads the full text
            // from the row's description (160 chars truncated the reviewable
            // text, while Say again still spoke it whole).
            final android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<String>(
                    this, android.R.layout.simple_list_item_1) {
                @Override
                public android.view.View getView(int position, android.view.View convertView,
                                                 android.view.ViewGroup parent) {
                    final android.view.View row = super.getView(position, convertView, parent);
                    final RecentSpeech.Item item = items.get(position);
                    row.setContentDescription(getString(R.string.recent_speech_item, item.text,
                            DateUtils.getRelativeTimeSpanString(item.at, now, DateUtils.SECOND_IN_MILLIS)));
                    return row;
                }
            };
            for (RecentSpeech.Item item : items) {
                adapter.add(shorten(item.text));
            }
            builder.setAdapter(adapter, (d, which) -> showActions(items.get(which).text, -1))
                    .setNegativeButton(R.string.dialog_close, (d, w) -> finish());
        }
        SettingsDialogs.show(builder);
    }

    /**
     * @param focusAction action to land focus on when reopening after one
     *                    ran (-1: the title, as on first open), so returning
     *                    does not talk over speech that just started
     */
    private void showActions(String text, int focusAction) {
        final CharSequence[] actions = {getString(R.string.recent_speech_again),
                getString(R.string.recent_speech_slowly), getString(R.string.recent_speech_spell),
                getString(R.string.recent_speech_copy)};
        final androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                // A plain title, not the (possibly truncated) text: entry focus
                // reads the title, and the full text is already heard in the list.
                .setTitle(R.string.recent_speech_title)
                .setItems(actions, (d, which) -> {
                    switch (which) {
                        case 0: speak(text, 1f); break;
                        case 1: speak(text, SLOW_RATE); break;
                        case 2: spell(text); break;
                        default: copy(text); break;
                    }
                    // Stay on the item (spell it again, copy the same text...),
                    // landing back on the action just used.
                    showActions(text, which);
                })
                .setNegativeButton(R.string.dialog_back, (d, w) -> showList())
                .setOnCancelListener(d -> showList())
                .create();
        if (focusAction >= 0) {
            dialog.setOnShowListener(d -> focusActionRow(dialog, focusAction));
        }
        SettingsDialogs.show(dialog);
    }

    private void focusActionRow(androidx.appcompat.app.AlertDialog dialog, int index) {
        try {
            final android.widget.ListView list = dialog.getListView();
            if (list != null && index >= 0 && index < list.getCount()) {
                final android.view.View row = list.getChildAt(index - list.getFirstVisiblePosition());
                if (row != null) {
                    SettingsDialogs.focusForTalkBack(row);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not move TalkBack focus", e);
        }
    }

    private void whenReady(Runnable action) {
        if (mTtsReady) {
            action.run();
        } else {
            mPending = action;
        }
    }

    private void speak(String text, float rate) {
        whenReady(() -> {
            mTts.setSpeechRate(rate); // read at speak(), so resetting after is safe
            mTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "recent_speech");
            mTts.setSpeechRate(1f);
        });
    }

    /** One character at a time, as a screen reader spells: each its own request. */
    private void spell(String text) {
        whenReady(() -> {
            mTts.stop();
            final BreakIterator chars = BreakIterator.getCharacterInstance();
            chars.setText(text);
            int count = 0;
            for (int start = chars.first(), end = chars.next(); end != BreakIterator.DONE
                    && count < MAX_SPELLED; start = end, end = chars.next(), count++) {
                final String c = text.substring(start, end);
                if (c.trim().isEmpty()) {
                    mTts.playSilentUtterance(SPACE_PAUSE_MS, TextToSpeech.QUEUE_ADD, null);
                } else {
                    mTts.speak(c, TextToSpeech.QUEUE_ADD, null, "recent_speech_spell");
                }
            }
        });
    }

    private void copy(String text) {
        final ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            return;
        }
        final ClipData clip = ClipData.newPlainText(getString(R.string.recent_speech_title), text);
        // Often a code or a message: keep it out of clipboard previews
        // (ClipDescription.EXTRA_IS_SENSITIVE, Android 13; older ones ignore it).
        final PersistableBundle extras = new PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        clipboard.setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, R.string.recent_speech_copied, Toast.LENGTH_SHORT).show();
        } else {
            // The system's own clipboard preview is not reliably spoken, and
            // silence here reads as failure.
            announceCopied();
        }
    }

    private android.widget.TextView mAnnouncer;

    private void announceCopied() {
        if (mAnnouncer == null && getWindow() != null && getWindow().getDecorView() instanceof android.view.ViewGroup) {
            mAnnouncer = SettingsDialogs.hiddenLiveRegion(this);
            ((android.view.ViewGroup) getWindow().getDecorView()).addView(mAnnouncer);
        }
        SettingsDialogs.announceLive(mAnnouncer, getString(R.string.recent_speech_copied));
    }

    private static String shorten(String text) {
        if (text.length() <= LABEL_CHARS) {
            return text;
        }
        int end = LABEL_CHARS;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + "…";
    }
}
