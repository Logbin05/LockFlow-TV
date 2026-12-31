package com.local.tvlauncher;

import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * «Пункт управления» как в tvOS: выезжает справа по стрелке вверх с главного
 * экрана. Громкость, сеть, веб-пульт и настройки без поиска по меню.
 */
final class ControlCenter extends Overlays.Modal {
    interface Host {
        void openSettings(String page);

        void showBanner(String title, String text);
    }

    private final LinearLayout panel;
    private final TextView time;
    private final TextView date;
    private final LinearLayout rows;
    private Host host;

    ControlCenter(Context c) {
        super(c);
        setBackgroundColor(0x59000000);
        panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(Ui.px(22), Ui.px(40), Ui.px(22), Ui.px(36));
        panel.setBackground(Ui.glassStrong(36));
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(Ui.px(700), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        plp.topMargin = Ui.px(40);
        plp.rightMargin = Ui.px(40);
        addView(panel, plp);

        time = Ui.text(c, 72, Ui.TEXT, Ui.LIGHT);
        time.setPadding(Ui.px(14), 0, 0, 0);
        panel.addView(time);
        date = Ui.text(c, 26, Ui.TEXT2, Ui.REGULAR);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-2, -2);
        dlp.topMargin = Ui.px(6);
        dlp.leftMargin = Ui.px(14);
        dlp.bottomMargin = Ui.px(28);
        panel.addView(date, dlp);

        rows = new LinearLayout(c);
        rows.setOrientation(LinearLayout.VERTICAL);
        // Увеличенная строка в фокусе должна помещаться в контейнер — без выхода за края
        rows.setPadding(Ui.px(14), Ui.px(4), Ui.px(14), Ui.px(4));
        rows.setClipToPadding(false);
        panel.addView(rows, new LinearLayout.LayoutParams(-1, -2));
    }

    void show(View focusBefore, Host host, Runnable onClose) {
        this.host = host;
        Date now = new Date();
        time.setText(new SimpleDateFormat("H:mm", Locale.getDefault()).format(now));
        date.setText(new SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(now));
        build();
        open(focusBefore, onClose);
        panel.setTranslationX(Ui.px(120));
        panel.setAlpha(0f);
        panel.animate().translationX(0).alpha(1f).setDuration(260).setInterpolator(Ui.EASE).start();
        if (rows.getChildCount() > 0) {
            rows.getChildAt(0).requestFocus();
        }
    }

    private void build() {
        rows.removeAllViews();
        final Context c = getContext();
        final AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        JSONObject state;
        try {
            state = TvSystem.state(c);
        } catch (Exception e) {
            state = new JSONObject();
        }

        final TextView[] volValue = new TextView[1];
        LinearLayout vol = row(Glyph.SPEAKER, "Громкость", volumeText(am), volValue);
        vol.setOnClickListener(v -> {
            try {
                TvSystem.apply(c, new JSONObject().put("muted", am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0));
            } catch (Exception ignored) {
                // громкость — не критично
            }
            volValue[0].setText(volumeText(am));
        });
        vol.setOnKeyListener((v, code, e) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) {
                return false;
            }
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        code == KeyEvent.KEYCODE_DPAD_RIGHT ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
                volValue[0].setText(volumeText(am));
            }
            return true;
        });

        JSONObject wifi = state.optJSONObject("wifi");
        String ssid = wifi == null ? "" : wifi.optString("ssid");
        String ip = state.optString("ip");
        row(Glyph.WIFI, "Сеть", !ssid.isEmpty() ? ssid : (ip.isEmpty() ? "нет подключения" : "кабель"), null)
                .setOnClickListener(v -> openSettings("net"));

        String url = state.optString("url");
        row(Glyph.REMOTE, "Веб-пульт", url.isEmpty() ? "нет сети" : url.replace("http://", ""), null)
                .setOnClickListener(v -> openSettings("remote"));

        JSONObject cfg = Core.config();
        final boolean[] filterOn = {cfg.optBoolean("filter_enabled")};
        final TextView[] filterValue = new TextView[1];
        row(Glyph.SUN, "Фильтр экрана", filterOn[0] ? "вкл" : "выкл", filterValue).setOnClickListener(v -> {
            filterOn[0] = !filterOn[0];
            try {
                Core.cmd("setConfig", new JSONObject().put("filter_enabled", filterOn[0]));
            } catch (Exception ignored) {
                // ключ — литерал
            }
            Bridge.post("config", new JSONObject());
            filterValue[0].setText(filterOn[0] ? "вкл" : "выкл");
        });

        row(Glyph.CURSOR, "Режим мыши", MouseMode.isActive() ? "вкл" : "", null).setOnClickListener(v -> {
            close();
            MouseMode.get(c).setActive(!MouseMode.isActive());
        });

        row(Glyph.PLUS, "Подключить устройство", "", null).setOnClickListener(v -> {
            close();
            JSONObject r = Core.cmd("openPairing", (String) null);
            if (r.has("error") && host != null) {
                host.showBanner("Не получилось", r.optString("error"));
            }
        });

        row(Glyph.GEAR, "Настройки ТВ", "", null).setOnClickListener(v -> openSettings(""));
    }

    private void openSettings(String page) {
        close();
        if (host != null) {
            host.openSettings(page);
        }
    }

    private static String volumeText(AudioManager am) {
        int v = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return v == 0 ? "без звука   ‹ ›" : (v * 100 / Math.max(1, max)) + "%   ‹ ›";
    }

    private LinearLayout row(int glyph, String label, String value, TextView[] valueOut) {
        Context c = getContext();
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Ui.px(24), Ui.px(22), Ui.px(28), Ui.px(22));

        final ImageView icon = new ImageView(c);
        final Glyph normal = new Glyph(glyph, Ui.TEXT);
        final Glyph focused = new Glyph(glyph, Ui.FOCUS_TEXT);
        icon.setImageDrawable(normal);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(Ui.px(40), Ui.px(40));
        ilp.rightMargin = Ui.px(22);
        r.addView(icon, ilp);

        TextView l = Ui.text(c, 30, Ui.TEXT, Ui.REGULAR);
        l.setText(label);
        l.setTag(Ui.TEXT);
        r.addView(l, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView v = Ui.text(c, 26, Ui.TEXT2, Ui.REGULAR);
        v.setTag(Ui.TEXT2);
        v.setText(value);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        v.setMaxWidth(Ui.px(300));
        r.addView(v);
        if (valueOut != null) {
            valueOut[0] = v;
        }
        Ui.focusable(r, new TextView[]{l, v}, 18);
        final View.OnFocusChangeListener base = r.getOnFocusChangeListener();
        r.setOnFocusChangeListener((view, has) -> {
            base.onFocusChange(view, has);
            icon.setImageDrawable(has ? focused : normal);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = rows.getChildCount() == 0 ? 0 : Ui.px(6);
        rows.addView(r, lp);
        return r;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // Пункт управления закрывается и кнопкой Menu
        if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                close();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    static Intent settingsIntent(Context c, String page) {
        Intent i = new Intent(c, SettingsActivity.class);
        if (page != null && !page.isEmpty()) {
            i.putExtra("page", page);
        }
        return i;
    }
}
