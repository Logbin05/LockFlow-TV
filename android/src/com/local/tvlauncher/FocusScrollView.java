package com.local.tvlauncher;

import android.content.Context;
import android.graphics.Rect;
import android.view.View;
import android.widget.ScrollView;

/**
 * Прокрутка как на tvOS: в Избранном видна Top Shelf, в сетке ряд с фокусом
 * держится на одной высоте экрана, а не «прилипает» к краю.
 */
final class FocusScrollView extends ScrollView {
    interface Target {
        int scrollFor(View focused);
    }

    private Target target;

    FocusScrollView(Context c) {
        super(c);
        setVerticalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setFillViewport(true);
        setSmoothScrollingEnabled(true);
    }

    void setTarget(Target t) {
        target = t;
    }

    @Override
    protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect) {
        return target == null ? super.computeScrollDeltaToGetChildRectOnScreen(rect) : 0;
    }

    @Override
    public void requestChildFocus(View child, View focused) {
        super.requestChildFocus(child, focused);
        if (target != null && focused != null) {
            smoothScrollTo(0, Math.max(0, target.scrollFor(focused)));
        }
    }

    /** Отступ view от начала содержимого прокрутки. */
    int offsetOf(View v) {
        int y = 0;
        View cur = v;
        while (cur != null && cur.getParent() != this) {
            y += cur.getTop();
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
        return cur == null ? 0 : y + cur.getTop();
    }
}
