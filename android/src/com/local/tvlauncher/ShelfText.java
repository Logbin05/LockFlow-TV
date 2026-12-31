package com.local.tvlauncher;

import android.content.Context;
import android.text.TextUtils;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Calendar;

/** Крупное название выбранного приложения поверх витрины (tvOS 17). */
final class ShelfText extends LinearLayout {
    private final TextView title;
    private final TextView subtitle;
    private final TextView hint;
    private String shownKey = "";
    private boolean visible = true;

    ShelfText(Context c) {
        super(c);
        setOrientation(VERTICAL);
        title = Ui.text(c, 92, Ui.TEXT, Ui.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setShadowLayer(Ui.px(20), 0, Ui.px(4), 0x66000000);
        addView(title);
        subtitle = Ui.text(c, 32, Ui.TEXT2, Ui.REGULAR);
        LayoutParams slp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        slp.topMargin = Ui.px(18);
        addView(subtitle, slp);
        hint = Ui.text(c, 24, Ui.TEXT3, Ui.REGULAR);
        LayoutParams hlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.px(36);
        addView(hint, hlp);
        hint.setText("OK — открыть   ·   удерживайте OK — действия   ·   ↑ — меню");
    }

    void showApp(AppRepository.AppInfo app) {
        if (app == null || shownKey.equals(app.id)) {
            return;
        }
        shownKey = app.id;
        final String name = app.label;
        final String sub = AppRepository.SETTINGS_ID.equals(app.id) ? "Оформление, звук, сеть и веб-пульт" : "";
        swap(() -> {
            title.setText(name);
            subtitle.setText(sub);
            subtitle.setVisibility(sub.isEmpty() ? GONE : VISIBLE);
        });
    }

    void showHome(String tvName) {
        String key = "home:" + tvName;
        if (shownKey.equals(key)) {
            return;
        }
        shownKey = key;
        swap(() -> {
            title.setText(greeting());
            subtitle.setText(tvName);
            subtitle.setVisibility(VISIBLE);
        });
    }

    void reset() {
        shownKey = "";
    }

    /** В сетке приложений название уходит вверх и исчезает, как в tvOS. */
    void setShown(boolean show) {
        if (visible == show) {
            return;
        }
        visible = show;
        animate().cancel();
        animate().alpha(show ? 1f : 0f).translationY(show ? 0 : -Ui.px(60))
                .setDuration(show ? 320 : 220).setInterpolator(Ui.EASE).start();
    }

    private void swap(final Runnable update) {
        if (!visible) {
            update.run();
            return;
        }
        title.animate().cancel();
        title.animate().alpha(0f).setDuration(100).withEndAction(() -> {
            update.run();
            title.setTranslationX(Ui.px(24));
            title.animate().alpha(1f).translationX(0).setDuration(260).setInterpolator(Ui.EASE).start();
            subtitle.setAlpha(0f);
            subtitle.animate().alpha(1f).setDuration(320).setStartDelay(60).start();
        }).start();
    }

    private static String greeting() {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        if (h < 5) {
            return "Доброй ночи";
        } else if (h < 12) {
            return "Доброе утро";
        } else if (h < 18) {
            return "Добрый день";
        }
        return "Добрый вечер";
    }
}
