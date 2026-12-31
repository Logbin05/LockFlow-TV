package com.local.tvlauncher;

import android.content.Context;
import android.graphics.PixelFormat;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.util.Calendar;

/**
 * Фильтр экрана поверх всех приложений — аналог «Ночной подсветки» (Android 7)
 * и «Сверхтёмного режима» (Android 12). Окно не принимает нажатий и фокуса,
 * поэтому пульт и приложения работают как обычно.
 */
final class ScreenFilter {
    /** Тёплый оттенок ~2700K: приглушает синий в изображении. */
    private static final int WARM = 0xB5561C;

    private final WindowManager wm;
    private final FrameLayout root;
    private final View warm;
    private final View dim;
    private boolean attached;
    private boolean shown;

    ScreenFilter(Context c) {
        wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
        root = new FrameLayout(c);
        warm = new View(c);
        dim = new View(c);
        root.addView(warm, new FrameLayout.LayoutParams(-1, -1));
        root.addView(dim, new FrameLayout.LayoutParams(-1, -1));
        root.setAlpha(0f);
    }

    @SuppressWarnings("deprecation")
    private void attach() {
        if (attached || !Compat.canDrawOverlays(root.getContext())) {
            return;
        }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                Compat.overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        try {
            wm.addView(root, lp);
            attached = true;
        } catch (RuntimeException e) {
            android.util.Log.w("ScreenFilter", "overlay not allowed", e);
        }
    }

    /** Применить настройки; вызывать на главном потоке (при смене настроек и раз в минуту). */
    void apply(JSONObject cfg) {
        boolean on = cfg.optBoolean("filter_enabled")
                && (!cfg.optBoolean("filter_schedule") || inWindow(cfg.optString("filter_from", "22:00"), cfg.optString("filter_to", "07:00")));
        int warmth = Math.max(0, Math.min(100, cfg.optInt("filter_warmth", 50)));
        int dimLevel = Math.max(0, Math.min(90, cfg.optInt("filter_dim", 0)));
        warm.setBackgroundColor(Ui.withAlpha(WARM, Math.round(warmth * 1.3f)));
        dim.setBackgroundColor(Ui.withAlpha(0x000000, Math.round(dimLevel * 2.3f)));
        if (on == shown) {
            return;
        }
        shown = on;
        if (on) {
            attach();
            root.animate().alpha(1f).setDuration(800).start();
        } else {
            root.animate().alpha(0f).setDuration(800).start();
        }
    }

    /** Попадает ли текущее время в интервал (через полночь тоже: 22:00–07:00). */
    static boolean inWindow(String from, String to) {
        int now = minutes(Calendar.getInstance());
        int a = parse(from);
        int b = parse(to);
        if (a < 0 || b < 0 || a == b) {
            return true;
        }
        return a < b ? now >= a && now < b : now >= a || now < b;
    }

    private static int minutes(Calendar c) {
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
    }

    private static int parse(String hhmm) {
        try {
            String[] p = hhmm.split(":");
            return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
