package com.animeshahilya.espeakng.ui;

import android.os.Bundle;
import android.view.View;
import android.widget.ListView;

import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * Extra entries in TalkBack's actions menu for a ListView's rows. A row with
 * its own delegate doesn't get ListView's, which is what makes it clickable
 * for TalkBack and says its position; so this one does both.
 */
public final class ListRowActions extends AccessibilityDelegateCompat {
    /** Custom action ids must lie outside the framework's (the low 24 bits). */
    private static final int FIRST_ID = 0x5eed0100;

    private final ListView mList;
    private final int mClickLabel;
    private final List<CharSequence> mLabels = new ArrayList<>();
    private final List<IntConsumer> mActions = new ArrayList<>();

    /** @param clickLabel what a double tap does ("Open"), or 0 for the usual hint */
    public ListRowActions(ListView list, int clickLabel) {
        mList = list;
        mClickLabel = clickLabel;
    }

    /** @param action receives the row's position in the list */
    public ListRowActions add(CharSequence label, IntConsumer action) {
        mLabels.add(label);
        mActions.add(action);
        return this;
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
        super.onInitializeAccessibilityNodeInfo(host, info);
        final int position = mList.getPositionForView(host);
        if (position == ListView.INVALID_POSITION) {
            return;
        }
        mList.onInitializeAccessibilityNodeInfoForItem(host, position, info.unwrap());
        if (mClickLabel != 0) {
            info.addAction(new AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_CLICK,
                    host.getContext().getString(mClickLabel)));
        }
        for (int i = 0; i < mLabels.size(); i++) {
            info.addAction(new AccessibilityActionCompat(FIRST_ID + i, mLabels.get(i)));
        }
    }

    @Override
    public boolean performAccessibilityAction(View host, int action, Bundle args) {
        final int position = mList.getPositionForView(host);
        if (position != ListView.INVALID_POSITION) {
            if (action == AccessibilityNodeInfoCompat.ACTION_CLICK) {
                return mList.performItemClick(host, position, mList.getItemIdAtPosition(position));
            }
            if (action >= FIRST_ID && action < FIRST_ID + mActions.size()) {
                mActions.get(action - FIRST_ID).accept(position);
                return true;
            }
        }
        return super.performAccessibilityAction(host, action, args);
    }
}
