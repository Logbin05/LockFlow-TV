package com.local.tvlauncher;

import android.content.Context;
import android.os.CountDownTimer;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Всплывающие элементы поверх экрана: меню действий, код сопряжения, уведомления. */
final class Overlays {
    private Overlays() {
    }

    /** Базовый оверлей: затемняет экран и забирает фокус, «Назад» закрывает. */
    abstract static class Modal extends FrameLayout {
        private Runnable onClose;
        private View restoreFocus;

        Modal(Context c) {
            super(c);
            setBackgroundColor(0xA6000000);
            setVisibility(GONE);
            setClickable(true);
            setFocusable(false);
        }

        boolean isShown2() {
            return getVisibility() == VISIBLE;
        }

        void open(View focusBefore, Runnable onClose) {
            this.restoreFocus = focusBefore;
            this.onClose = onClose;
            setAlpha(0f);
            setVisibility(VISIBLE);
            animate().alpha(1f).setDuration(180).start();
        }

        void close() {
            if (getVisibility() != VISIBLE) {
                return;
            }
            setVisibility(GONE);
            Runnable r = onClose;
            onClose = null;
            if (r != null) {
                r.run();
            }
            if (restoreFocus != null) {
                restoreFocus.requestFocus();
            }
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK || event.getKeyCode() == KeyEvent.KEYCODE_ESCAPE) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    close();
                }
                return true;
            }
            return super.dispatchKeyEvent(event);
        }
    }

    // ---------- меню действий ----------

    static final class ActionSheet extends Modal {
        interface Action {
            void run();
        }

        private final LinearLayout box;
        private final ImageView icon;
        private final TextView title;
        private final LinearLayout buttons;

        ActionSheet(Context c) {
            super(c);
            box = new LinearLayout(c);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(Ui.px(40), Ui.px(36), Ui.px(40), Ui.px(30));
            box.setBackground(Ui.glass(40));
            addView(box, new LayoutParams(Ui.px(760), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

            icon = new ImageView(c);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            box.addView(icon, new LinearLayout.LayoutParams(Ui.px(96), Ui.px(96)));
            title = Ui.text(c, 40, Ui.TEXT, Ui.REGULAR);
            title.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = Ui.px(18);
            tlp.bottomMargin = Ui.px(26);
            box.addView(title, tlp);

            buttons = new LinearLayout(c);
            buttons.setOrientation(LinearLayout.VERTICAL);
            // Поля по бокам — место для увеличенной кнопки в фокусе внутри контейнера
            buttons.setPadding(Ui.px(20), Ui.px(6), Ui.px(20), Ui.px(6));
            buttons.setClipToPadding(false);
            box.addView(buttons, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        ActionSheet begin(AppRepository.AppInfo app, String fallbackTitle) {
            buttons.removeAllViews();
            icon.setVisibility(app != null ? VISIBLE : GONE);
            if (app != null) {
                icon.setImageDrawable(app.newIcon());
            }
            title.setText(app != null ? app.label : fallbackTitle);
            return this;
        }

        ActionSheet add(String text, boolean destructive, final Action action) {
            final TextView b = Ui.text(getContext(), 30, destructive ? 0xFFFF6961 : Ui.TEXT, Ui.REGULAR);
            b.setTag(destructive ? 0xFFFF6961 : Ui.TEXT);
            b.setText(text);
            b.setGravity(Gravity.CENTER);
            b.setPadding(0, Ui.px(19), 0, Ui.px(19));
            b.setBackground(Ui.focusBackground(0x1FFFFFFF, 0xFFFFFFFF, 37));
            b.setFocusable(true);
            b.setClickable(true);
            Ui.noSystemHighlight(b);
            b.setOnFocusChangeListener((v, has) -> {
                b.setTextColor(has ? (destructive ? 0xFFD70015 : Ui.FOCUS_TEXT) : (Integer) b.getTag());
                v.animate().scaleX(has ? 1.04f : 1f).scaleY(has ? 1.04f : 1f).setDuration(150).setInterpolator(Ui.EASE).start();
            });
            b.setOnClickListener(v -> {
                close();
                action.run();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = buttons.getChildCount() == 0 ? 0 : Ui.px(10);
            buttons.addView(b, lp);
            return this;
        }

        void show(View focusBefore, Runnable onClose) {
            open(focusBefore, onClose);
            box.setScaleX(0.94f);
            box.setScaleY(0.94f);
            box.animate().scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(Ui.EASE).start();
            if (buttons.getChildCount() > 0) {
                buttons.getChildAt(0).requestFocus();
            }
        }
    }

    // ---------- код сопряжения ----------

    static final class PairOverlay extends Modal {
        private final TextView title;
        private final TextView code;
        private boolean waiting;
        private final TextView hint;
        private final TextView timer;
        private final View focusSink;
        private CountDownTimer countdown;

        PairOverlay(Context c) {
            super(c);
            LinearLayout box = new LinearLayout(c);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(Ui.px(90), Ui.px(70), Ui.px(90), Ui.px(70));
            box.setBackground(Ui.glass(40));
            addView(box, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

            title = Ui.text(c, 40, Ui.TEXT, Ui.REGULAR);
            title.setText("Подключение веб-пульта");
            title.setGravity(Gravity.CENTER);
            box.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            code = Ui.text(c, 150, Ui.TEXT, Ui.LIGHT);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.topMargin = Ui.px(40);
            clp.bottomMargin = Ui.px(40);
            box.addView(code, clp);

            hint = Ui.text(c, 28, Ui.TEXT2, Ui.REGULAR);
            hint.setGravity(Gravity.CENTER);
            box.addView(hint);

            timer = Ui.text(c, 24, Ui.TEXT3, Ui.REGULAR);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = Ui.px(24);
            box.addView(timer, tlp);

            // Невидимая точка фокуса, чтобы стрелки не уводили фокус на плитки под оверлеем
            focusSink = new View(c);
            focusSink.setFocusable(true);
            box.addView(focusSink, new LinearLayout.LayoutParams(1, 1));
        }

        boolean isWaiting() {
            return isShown2() && waiting;
        }

        /** Окно подключения открыто — ждём, пока новое устройство запросит код. */
        void showWaiting(String url, int ttlSeconds, View focusBefore, int accent, Runnable onClose) {
            waiting = true;
            title.setText("Подключение нового устройства");
            code.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Ui.px(64));
            code.setText(url.isEmpty() ? "Нет сети" : url);
            code.setTextColor(accent);
            hint.setText("Откройте этот адрес на компьютере или телефоне\nи нажмите «Показать код на телевизоре»");
            present(ttlSeconds, focusBefore, onClose, "Окно подключения открыто ещё ");
        }

        void show(String digits, int ttlSeconds, View focusBefore, int accent, Runnable onClose) {
            waiting = false;
            title.setText("Код подключения");
            code.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Ui.px(150));
            StringBuilder spaced = new StringBuilder();
            for (int i = 0; i < digits.length(); i++) {
                if (i > 0) {
                    spaced.append(i == digits.length() / 2 ? "   " : " ");
                }
                spaced.append(digits.charAt(i));
            }
            code.setText(spaced);
            code.setTextColor(accent);
            hint.setText("Введите этот код в браузере на компьютере или телефоне.\nНикому не сообщайте его, если не подключали устройство сами");
            present(ttlSeconds, focusBefore, onClose, "Код действует ещё ");
        }

        private void present(int ttlSeconds, View focusBefore, Runnable onClose, final String timerPrefix) {
            if (!isShown2()) {
                open(focusBefore, onClose);
            }
            focusSink.requestFocus();
            if (countdown != null) {
                countdown.cancel();
            }
            countdown = new CountDownTimer(ttlSeconds * 1000L, 1000) {
                @Override
                public void onTick(long left) {
                    long s = left / 1000;
                    timer.setText(timerPrefix + (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60));
                }

                @Override
                public void onFinish() {
                    close();
                }
            }.start();
        }

        @Override
        void close() {
            if (countdown != null) {
                countdown.cancel();
                countdown = null;
            }
            boolean wasShown = isShown2();
            super.close();
            if (wasShown) {
                // «Назад» или таймер на ТВ закрывают и окно подключения
                Core.cmd("closePairing", (String) null);
            }
        }
    }

    // ---------- уведомление ----------

    static final class Banner extends LinearLayout {
        private final TextView title;
        private final TextView body;
        private final Runnable hide = this::hideNow;

        Banner(Context c) {
            super(c);
            setOrientation(VERTICAL);
            setPadding(Ui.px(36), Ui.px(26), Ui.px(36), Ui.px(26));
            setBackground(Ui.glass(26));
            setVisibility(GONE);
            title = Ui.text(c, 28, Ui.TEXT, Ui.BOLD);
            addView(title);
            body = Ui.text(c, 24, Ui.TEXT2, Ui.REGULAR);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.px(8);
            addView(body, lp);
        }

        void show(String head, String text) {
            title.setText(head);
            body.setText(text);
            body.setVisibility(text == null || text.isEmpty() ? GONE : VISIBLE);
            removeCallbacks(hide);
            if (getVisibility() != VISIBLE) {
                setVisibility(VISIBLE);
                setAlpha(0f);
                setTranslationX(Ui.px(60));
            }
            animate().alpha(1f).translationX(0).setDuration(260).setInterpolator(Ui.EASE).start();
            postDelayed(hide, 4000);
        }

        private void hideNow() {
            animate().alpha(0f).translationX(Ui.px(60)).setDuration(220).withEndAction(() -> setVisibility(GONE)).start();
        }
    }
}
