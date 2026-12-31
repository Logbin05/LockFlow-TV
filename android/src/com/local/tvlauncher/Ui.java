package com.local.tvlauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.widget.TextView;

/**
 * Размеры интерфейса задаются в «точках макета» 1920×1080 и пересчитываются
 * под реальный экран, поэтому вид одинаков на 720p и 1080p телевизорах.
 */
final class Ui {
    static int screenW = 1920;
    static int screenH = 1080;
    private static float scale = 1f;

    static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface BOLD = Typeface.create("sans-serif", Typeface.BOLD);
    static final Interpolator EASE = new DecelerateInterpolator(1.6f);

    static final int TEXT = 0xFFFFFFFF;
    static final int TEXT2 = 0xB3FFFFFF;
    static final int TEXT3 = 0x80FFFFFF;
    static final int GLASS = 0x26FFFFFF;
    static final int FOCUS_TEXT = 0xFF111114;

    private static final LruCache<String, Bitmap> shadows = new LruCache<>(8);

    private Ui() {
    }

    static void init(Context c) {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) c.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        screenW = Math.max(dm.widthPixels, dm.heightPixels);
        screenH = Math.min(dm.widthPixels, dm.heightPixels);
        scale = Math.min(screenW / 1920f, screenH / 1080f);
    }

    /** Точки макета 1080p → пиксели. */
    static int px(float design) {
        return Math.round(design * scale);
    }

    static TextView text(Context c, float size, int color, Typeface face) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size));
        t.setTextColor(color);
        t.setTypeface(face);
        t.setIncludeFontPadding(false);
        return t;
    }

    static GradientDrawable rounded(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(px(radius));
        return d;
    }

    /** «Стеклянная» панель как в веб-пульте: полупрозрачная, со светлой рамкой. */
    static GradientDrawable glass(float radius) {
        GradientDrawable d = rounded(0xA61C1C20, radius);
        d.setStroke(Math.max(1, px(1.5f)), 0x1FFFFFFF);
        return d;
    }

    /** Плотное стекло — для панелей поверх насыщенного фона и текста. */
    static GradientDrawable glassStrong(float radius) {
        GradientDrawable d = rounded(0xEB1C1C20, radius);
        d.setStroke(Math.max(1, px(1.5f)), 0x24FFFFFF);
        return d;
    }

    /** Квадрат-значок в акцентном цвете (как логотип в веб-пульте). */
    static GradientDrawable accentSquare(int accent) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{shade(accent, 0.6f), accent});
        d.setCornerRadius(px(16));
        return d;
    }

    static int parseColor(String s, int fallback) {
        try {
            return s == null || s.isEmpty() ? fallback : Color.parseColor(s);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    static int shade(int color, float factor) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[2] = Math.max(0f, Math.min(1f, hsv[2] * factor));
        return Color.HSVToColor(Color.alpha(color), hsv);
    }

    static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    /** Мягкая тень под карточкой; размытие считает Rust-ядро. */
    static Bitmap shadow(int w, int h, float radius) {
        String key = w + "x" + h + "r" + radius;
        Bitmap cached = shadows.get(key);
        if (cached != null) {
            return cached;
        }
        int blur = Math.max(2, w / 14);
        int pad = blur * 2;
        int bw = w + pad * 2;
        int bh = h + pad * 2;
        Bitmap b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xB0000000);
        new Canvas(b).drawRoundRect(new RectF(pad, pad, pad + w, pad + h), radius, radius, p);
        int[] pixels = new int[bw * bh];
        b.getPixels(pixels, 0, bw, 0, 0, bw, bh);
        Core.blurPixels(pixels, bw, bh, blur / 2);
        b.setPixels(pixels, 0, bw, 0, 0, bw, bh);
        shadows.put(key, b);
        return b;
    }

    /**
     * Android 8+ рисует поверх элементов в фокусе свою подсветку. На ТВ с 4.4
     * её нет, но в эмуляторе она закрывает наш эффект фокуса — отключаем.
     */
    static void noSystemHighlight(View v) {
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                View.class.getMethod("setDefaultFocusHighlightEnabled", boolean.class).invoke(v, false);
            } catch (Exception ignored) {
                // нет метода — нечего отключать
            }
        }
    }

    /** Фон по состоянию: свой скруглённый прямоугольник для фокуса и для обычного вида. */
    static StateListDrawable focusBackground(int normal, int focused, float radius) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, rounded(focused, radius));
        s.addState(new int[]{}, rounded(normal, radius));
        return s;
    }

    /** Фокус в стиле tvOS: белая подложка, тёмный текст, лёгкое увеличение. */
    static void focusable(final View v, final TextView[] labels, final float radius) {
        noSystemHighlight(v);
        v.setFocusable(true);
        v.setClickable(true);
        v.setBackground(focusBackground(0x00FFFFFF, 0xFFFFFFFF, radius));
        v.setOnFocusChangeListener((view, has) -> {
            if (labels != null) {
                for (TextView t : labels) {
                    if (t != null) {
                        Object tag = t.getTag();
                        int normal = tag instanceof Integer ? (Integer) tag : TEXT;
                        t.setTextColor(has ? FOCUS_TEXT : normal);
                    }
                }
            }
            view.animate().scaleX(has ? 1.03f : 1f).scaleY(has ? 1.03f : 1f)
                    .setDuration(160).setInterpolator(EASE).start();
        });
    }
}
