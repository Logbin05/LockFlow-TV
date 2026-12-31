package com.local.tvlauncher;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.Rect;
import android.view.KeyEvent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Управление чужими приложениями с ПК. На Android 4.4 нельзя посылать нажатия
 * в другие приложения, но служба специальных возможностей может двигать фокус,
 * нажимать на элементы, выполнять «Назад»/«Домой» и вставлять текст.
 */
public class RemoteAccessibilityService extends AccessibilityService {
    static volatile RemoteAccessibilityService instance;

    @Override
    protected void onServiceConnected() {
        instance = this;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
    }

    /** В режиме мыши стрелки пульта двигают курсор в любом приложении. */
    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        return MouseMode.isActive() && MouseMode.get(this).onKey(event);
    }

    /** Самый «глубокий» нажимаемый элемент под точкой экрана — когда нет ADB. */
    boolean clickAt(int x, int y) {
        AccessibilityNodeInfo node = nodeAt(getRootInActiveWindow(), x, y, false);
        return node != null && node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    boolean scrollAt(int x, int y, boolean forward) {
        AccessibilityNodeInfo node = nodeAt(getRootInActiveWindow(), x, y, true);
        return node != null && node.performAction(forward
                ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
    }

    private AccessibilityNodeInfo nodeAt(AccessibilityNodeInfo node, int x, int y, boolean scrollable) {
        if (node == null) {
            return null;
        }
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (!r.contains(x, y)) {
            return null;
        }
        for (int i = node.getChildCount() - 1; i >= 0; i--) {
            AccessibilityNodeInfo found = nodeAt(node.getChild(i), x, y, scrollable);
            if (found != null) {
                return found;
            }
        }
        boolean fits = scrollable ? node.isScrollable() : node.isClickable();
        return fits && node.isVisibleToUser() ? node : null;
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    boolean handleKey(String key) {
        switch (key) {
            case "back":
                return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home":
                return performGlobalAction(GLOBAL_ACTION_HOME);
            case "menu":
                return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "ok":
                return click();
            case "up":
                return move(View.FOCUS_UP, false);
            case "down":
                return move(View.FOCUS_DOWN, true);
            case "left":
                return move(View.FOCUS_LEFT, false);
            case "right":
                return move(View.FOCUS_RIGHT, true);
            default:
                return false;
        }
    }

    private AccessibilityNodeInfo focused() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return null;
        }
        AccessibilityNodeInfo node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        return node != null ? node : root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
    }

    private boolean move(int direction, boolean forward) {
        AccessibilityNodeInfo node = focused();
        if (node == null) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            AccessibilityNodeInfo first = root == null ? null : firstFocusable(root, 0);
            return first != null && first.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        }
        AccessibilityNodeInfo next = node.focusSearch(direction);
        if (next != null && next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            return true;
        }
        // Дошли до края списка — прокручиваем ближайший прокручиваемый контейнер
        for (AccessibilityNodeInfo p = node.getParent(); p != null; p = p.getParent()) {
            if (p.isScrollable()) {
                return p.performAction(forward
                        ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
            }
        }
        return false;
    }

    private AccessibilityNodeInfo firstFocusable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) {
            return null;
        }
        if (node.isFocusable() && node.isVisibleToUser()) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = firstFocusable(node.getChild(i), depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private boolean click() {
        for (AccessibilityNodeInfo n = focused(); n != null; n = n.getParent()) {
            if (n.isClickable()) {
                return n.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
        }
        return false;
    }

    boolean typeText(String text, boolean replace) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo node = root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (node == null || !node.isEditable()) {
            return false;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("remote", text));
        CharSequence current = node.getText();
        int end = current == null ? 0 : current.length();
        Bundle sel = new Bundle();
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, replace ? 0 : end);
        sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end);
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
    }
}
