package com.local.tvlauncher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;

import org.json.JSONObject;

/**
 * Режим мыши: курсор поверх всех приложений для программ, сделанных под
 * сенсорный экран. Водят стрелками пульта (через службу специальных
 * возможностей) или тачпадом веб-пульта; нажатие — через расширенный доступ.
 */
final class MouseMode {
    private static MouseMode instance;

    private final Context app;
    private final WindowManager wm;
    private final CursorView cursor;
    private final WindowManager.LayoutParams lp;
    private boolean active;
    private float x;
    private float y;
    private int repeat;
    private long lastMove;

    private MouseMode(Context c) {
        app = c.getApplicationContext();
        wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        cursor = new CursorView(app);
        int size = Ui.px(44);
        lp = new WindowManager.LayoutParams(size, size,
                Compat.overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        x = Ui.screenW / 2f;
        y = Ui.screenH / 2f;
    }

    static synchronized MouseMode get(Context c) {
        if (instance == null) {
            instance = new MouseMode(c);
        }
        return instance;
    }

    /** Режим включён — служба специальных возможностей отдаёт стрелки сюда. */
    static boolean isActive() {
        return instance != null && instance.active;
    }

    void setActive(boolean on) {
        if (on == active) {
            return;
        }
        active = on;
        if (on && !Compat.canDrawOverlays(app)) {
            active = false;
            Bridge.post("toast", toast("Режим мыши недоступен",
                    "Нужно разрешение «Поверх других окон» — включите расширенный доступ"));
            return;
        }
        if (on) {
            place();
            try {
                wm.addView(cursor, lp);
            } catch (RuntimeException e) {
                active = false;
                android.util.Log.w("MouseMode", "overlay not allowed", e);
                return;
            }
            Bridge.post("toast", toast("Режим мыши", RemoteAccessibilityService.instance != null
                    ? "Стрелки двигают курсор, OK — нажатие, Menu — выход"
                    : "Водите тачпадом в веб-пульте. Для стрелок пульта включите «Веб-пульт LockFlow-TV»"));
        } else {
            try {
                wm.removeView(cursor);
            } catch (RuntimeException ignored) {
                // уже убран
            }
        }
    }

    private static JSONObject toast(String text, String detail) {
        try {
            return new JSONObject().put("text", text).put("detail", detail);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    void move(float dx, float dy) {
        if (!active) {
            return;
        }
        float ox = x;
        float oy = y;
        x = Math.max(0, Math.min(Ui.screenW - 1, x + dx));
        y = Math.max(0, Math.min(Ui.screenH - 1, y + dy));
        place();
        // Упёрлись в верх или низ экрана — прокручиваем, как колесом мыши
        if (dy != 0 && y == oy && (y <= 0 || y >= Ui.screenH - 1)) {
            scroll(dy > 0 ? 1 : -1);
        }
        if (dx == 0 && dy == 0 && ox == x) {
            cursor.invalidate();
        }
    }

    private void place() {
        lp.x = Math.round(x);
        lp.y = Math.round(y);
        if (active) {
            try {
                wm.updateViewLayout(cursor, lp);
            } catch (RuntimeException ignored) {
                // окно ещё не добавлено
            }
        }
    }

    /** Нажатие в точке курсора: через ADB точно в координаты, иначе — по элементу под курсором. */
    void click() {
        if (!active) {
            return;
        }
        cursor.pulse();
        final int cx = Math.round(x);
        final int cy = Math.round(y);
        new Thread(() -> {
            JSONObject r;
            try {
                r = Core.cmd("adbInput", new JSONObject().put("kind", "tap").put("x", cx).put("y", cy));
            } catch (Exception e) {
                r = new JSONObject();
            }
            if (r.has("error")) {
                RemoteAccessibilityService s = RemoteAccessibilityService.instance;
                boolean ok = s != null && s.clickAt(cx, cy);
                if (!ok) {
                    Bridge.post("toast", toast("Нажатие не выполнено", "Включите расширенный доступ: Настройки ТВ → Расширенный доступ"));
                }
            }
        }).start();
    }

    /** Прокрутка: направление 1 — вниз по странице, -1 — вверх. */
    void scroll(final int direction) {
        if (!active) {
            return;
        }
        final int cx = Math.round(x);
        final int cy = Math.round(Math.max(Ui.screenH * 0.25f, Math.min(Ui.screenH * 0.75f, y)));
        final int dist = Math.round(Ui.screenH * 0.3f) * (direction > 0 ? -1 : 1);
        new Thread(() -> {
            JSONObject r;
            try {
                r = Core.cmd("adbInput", new JSONObject().put("kind", "swipe")
                        .put("x", cx).put("y", cy).put("x2", cx).put("y2", Math.max(0, cy + dist)).put("ms", 250));
            } catch (Exception e) {
                r = new JSONObject();
            }
            if (r.has("error")) {
                RemoteAccessibilityService s = RemoteAccessibilityService.instance;
                if (s != null) {
                    s.scrollAt(cx, cy, direction > 0);
                }
            }
        }).start();
    }

    /**
     * Клавиши пульта в режиме мыши. Возвращает true, если клавиша обработана.
     * Курсор ускоряется, пока стрелку держат.
     */
    boolean onKey(KeyEvent e) {
        if (!active) {
            return false;
        }
        int code = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) {
                    long now = SystemClock.uptimeMillis();
                    repeat = now - lastMove < 250 ? Math.min(repeat + 1, 30) : 0;
                    lastMove = now;
                    float step = Ui.px(14) + repeat * Ui.px(5);
                    final float dx = code == KeyEvent.KEYCODE_DPAD_LEFT ? -step : code == KeyEvent.KEYCODE_DPAD_RIGHT ? step : 0;
                    final float dy = code == KeyEvent.KEYCODE_DPAD_UP ? -step : code == KeyEvent.KEYCODE_DPAD_DOWN ? step : 0;
                    Bridge.main.post(() -> move(dx, dy));
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (!down) {
                    Bridge.main.post(this::click);
                }
                return true;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
                if (down) {
                    Bridge.main.post(() -> scroll(-1));
                }
                return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                if (down) {
                    Bridge.main.post(() -> scroll(1));
                }
                return true;
            case KeyEvent.KEYCODE_MENU:
                if (!down) {
                    Bridge.main.post(() -> setActive(false));
                }
                return true;
            default:
                return false;
        }
    }

    /** Стрелка-курсор: белая с тёмной обводкой, видна на любом фоне. */
    private static final class CursorView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();

        CursorView(Context c) {
            super(c);
            fill.setColor(0xFFFFFFFF);
            stroke.setColor(0xE6000000);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            float s = Math.min(w, h);
            stroke.setStrokeWidth(Math.max(2f, s * 0.06f));
            arrow.reset();
            arrow.moveTo(s * 0.08f, s * 0.05f);
            arrow.lineTo(s * 0.08f, s * 0.82f);
            arrow.lineTo(s * 0.28f, s * 0.64f);
            arrow.lineTo(s * 0.44f, s * 0.95f);
            arrow.lineTo(s * 0.58f, s * 0.88f);
            arrow.lineTo(s * 0.43f, s * 0.58f);
            arrow.lineTo(s * 0.70f, s * 0.58f);
            arrow.close();
        }

        @Override
        protected void onDraw(Canvas c) {
            c.drawPath(arrow, fill);
            c.drawPath(arrow, stroke);
        }

        void pulse() {
            animate().cancel();
            setScaleX(0.8f);
            setScaleY(0.8f);
            animate().scaleX(1f).scaleY(1f).setDuration(180).start();
        }
    }
}
