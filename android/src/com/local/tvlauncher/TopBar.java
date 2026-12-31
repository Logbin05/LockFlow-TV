package com.local.tvlauncher;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Верхняя панель главного экрана в стиле веб-пульта: слева название ТВ и адрес
 * пульта, в центре стеклянная «таблетка» разделов, справа часы.
 */
final class TopBar extends FrameLayout {
    static final int HOME = 0;
    static final int APPS = 1;
    static final int CONTROL = 2;
    static final int SETTINGS = 3;

    interface Listener {
        void onTab(int tab);
    }

    private final TextView name;
    private final TextView status;
    private final View statusDot;
    final TextView clock;
    private final TextView[] tabs = new TextView[4];
    private final GradientDrawable[] tabBg = new GradientDrawable[4];
    private int current = HOME;
    private Listener listener;

    TopBar(Context c, int side) {
        super(c);
        setPadding(side, Ui.px(36), side, 0);

        // Слева: значок и название телевизора, под ним адрес веб-пульта
        LinearLayout brand = new LinearLayout(c);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(c);
        icon.setImageDrawable(new Glyph(Glyph.TV, 0xFFFFFFFF));
        int pad = Ui.px(12);
        icon.setPadding(pad, pad, pad, pad);
        icon.setBackground(Ui.accentSquare(0xFF0A84FF));
        icon.setTag("brand-icon");
        brand.addView(icon, new LinearLayout.LayoutParams(Ui.px(64), Ui.px(64)));
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
        tlp.leftMargin = Ui.px(18);
        brand.addView(texts, tlp);
        name = Ui.text(c, 30, Ui.TEXT, Ui.BOLD);
        name.setSingleLine(true);
        texts.addView(name);
        LinearLayout statusRow = new LinearLayout(c);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(c);
        statusDot.setBackground(Ui.rounded(0xFF30D158, 6));
        statusRow.addView(statusDot, new LinearLayout.LayoutParams(Ui.px(11), Ui.px(11)));
        status = Ui.text(c, 22, Ui.TEXT2, Ui.REGULAR);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.leftMargin = Ui.px(10);
        statusRow.addView(status, slp);
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(-2, -2);
        srlp.topMargin = Ui.px(4);
        texts.addView(statusRow, srlp);
        addView(brand, new LayoutParams(-2, -2, Gravity.START | Gravity.CENTER_VERTICAL));

        // Центр: разделы — белый выбранный, как вкладки веб-пульта
        LinearLayout pill = new LinearLayout(c);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        int pp = Ui.px(7);
        pill.setPadding(pp, pp, pp, pp);
        pill.setBackground(Ui.glass(36));
        String[] labels = {"Главная", "Приложения", "Управление", "Настройки"};
        for (int i = 0; i < labels.length; i++) {
            final int tab = i;
            final TextView t = Ui.text(c, 26, Ui.TEXT2, Ui.BOLD);
            t.setText(labels[i]);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.px(30), 0, Ui.px(30), 0);
            tabBg[i] = Ui.rounded(0x00FFFFFF, 29);
            t.setBackground(tabBg[i]);
            t.setFocusable(true);
            t.setClickable(true);
            Ui.noSystemHighlight(t);
            t.setOnFocusChangeListener((v, has) -> paint());
            t.setOnClickListener(v -> {
                if (listener != null) {
                    listener.onTab(tab);
                }
            });
            tabs[i] = t;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.px(58));
            if (i > 0) {
                lp.leftMargin = Ui.px(4);
            }
            pill.addView(t, lp);
        }
        addView(pill, new LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL));

        clock = Ui.text(c, 40, Ui.TEXT, Ui.REGULAR);
        clock.setShadowLayer(Ui.px(8), 0, Ui.px(2), 0x80000000);
        addView(clock, new LayoutParams(-2, -2, Gravity.END | Gravity.CENTER_VERTICAL));
        paint();
    }

    void setListener(Listener l) {
        listener = l;
    }

    void setInfo(String tvName, String url, int accent) {
        name.setText(tvName);
        boolean online = !url.isEmpty();
        status.setText(online ? "Веб-пульт: " + url.replace("http://", "") : "Нет сети");
        statusDot.setBackground(Ui.rounded(online ? 0xFF30D158 : 0xFFFF453A, 6));
        View icon = findViewWithTag("brand-icon");
        if (icon != null) {
            icon.setBackground(Ui.accentSquare(accent));
        }
    }

    /** Раздел, в котором сейчас пользователь (подсвечивается, даже без фокуса). */
    void setCurrent(int tab) {
        current = tab;
        paint();
    }

    boolean hasTabFocus() {
        for (TextView t : tabs) {
            if (t.isFocused()) {
                return true;
            }
        }
        return false;
    }

    void focusTab(int tab) {
        tabs[tab].requestFocus();
    }

    /** Влево/вправо — только между разделами, без «прыжка» в сетку приложений. */
    boolean moveFocus(boolean right) {
        for (int i = 0; i < tabs.length; i++) {
            if (tabs[i].isFocused()) {
                int next = i + (right ? 1 : -1);
                if (next >= 0 && next < tabs.length) {
                    tabs[next].requestFocus();
                }
                return true;
            }
        }
        return false;
    }

    private void paint() {
        boolean anyFocused = hasTabFocus();
        for (int i = 0; i < tabs.length; i++) {
            boolean focused = tabs[i].isFocused();
            boolean active = !anyFocused && i == current;
            tabBg[i].setColor(focused ? 0xFFFFFFFF : active ? 0x2EFFFFFF : 0x00FFFFFF);
            tabs[i].setTextColor(focused ? Ui.FOCUS_TEXT : active ? Ui.TEXT : Ui.TEXT2);
            float s = focused ? 1.06f : 1f;
            tabs[i].animate().scaleX(s).scaleY(s).setDuration(160).setInterpolator(Ui.EASE).start();
        }
    }
}
