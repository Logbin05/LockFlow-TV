package com.local.tvlauncher;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * Полноэкранный показ трансляции с ПК. «Назад» останавливает трансляцию.
 * Работает в процессе «:mirror»: Core, Bridge и TvSystem здесь не запущены.
 */
public class MirrorActivity extends Activity implements MirrorPlayer.Listener {
    private SurfaceView surface;
    private LinearLayout waiting;
    private TextView badge;
    private int videoW;
    private int videoH;
    private MirrorPlayer player;
    private int mode;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this, "crash-mirror.txt", true);
        Ui.init(this);
        String sender = getIntent().getStringExtra(MirrorLink.EXTRA_FROM);
        sender = sender == null ? "" : sender;
        String socket = getIntent().getStringExtra(MirrorLink.EXTRA_SOCKET);
        if (socket == null) {
            finish();
            return;
        }
        mode = getIntent().getIntExtra(MirrorLink.EXTRA_MODE, MirrorLink.NORMAL);
        player = new MirrorPlayer(socket, getIntent().getIntExtra(MirrorLink.EXTRA_SESSION, 0), mode,
                getIntent().getIntExtra(MirrorLink.EXTRA_BUFFER, MirrorLink.DEFAULT_BUFFER_MS), this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                player.attach(holder.getSurface());
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                player.detach();
            }
        });

        waiting = new LinearLayout(this);
        waiting.setOrientation(LinearLayout.VERTICAL);
        waiting.setGravity(Gravity.CENTER);
        ProgressBar spinner = new ProgressBar(this);
        waiting.addView(spinner, new LinearLayout.LayoutParams(Ui.px(90), Ui.px(90)));
        TextView title = Ui.text(this, 44, Ui.TEXT, Ui.LIGHT);
        title.setText("Подключение экрана…");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
        tlp.topMargin = Ui.px(40);
        waiting.addView(title, tlp);
        TextView from = Ui.text(this, 28, Ui.TEXT2, Ui.REGULAR);
        from.setText(sender.isEmpty() ? "" : "с устройства «" + sender + "»");
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(-2, -2);
        flp.topMargin = Ui.px(16);
        waiting.addView(from, flp);
        root.addView(waiting, new FrameLayout.LayoutParams(-1, -1));

        badge = Ui.text(this, 24, Ui.TEXT, Ui.REGULAR);
        badge.setPadding(Ui.px(28), Ui.px(16), Ui.px(28), Ui.px(16));
        badge.setBackground(Ui.rounded(0xCC1C1C1E, 22));
        badge.setText("Трансляция с «" + sender + "» · «Назад» — остановить");
        badge.setAlpha(0f);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        blp.topMargin = Ui.px(40);
        root.addView(badge, blp);

        setContentView(root);
    }

    @Override
    public void onVideoSize(int width, int height) {
        videoW = width;
        videoH = height;
        fitSurface();
    }

    /** Вписываем видео в экран с сохранением пропорций (чёрные поля по краям). */
    private void fitSurface() {
        if (mode != MirrorLink.NORMAL || videoW <= 0 || videoH <= 0) {
            return;
        }
        int sw = Ui.screenW;
        int sh = Ui.screenH;
        int w = sw;
        int h = Math.round(sw * videoH / (float) videoW);
        if (h > sh) {
            h = sh;
            w = Math.round(sh * videoW / (float) videoH);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        if (lp.width != w || lp.height != h) {
            lp.width = w;
            lp.height = h;
            surface.setLayoutParams(lp);
        }
    }

    @Override
    public void onFirstFrame() {
        waiting.animate().alpha(0f).setDuration(250).withEndAction(() -> waiting.setVisibility(View.GONE)).start();
        badge.animate().alpha(1f).setDuration(300).start();
        badge.postDelayed(() -> badge.animate().alpha(0f).setDuration(600).start(), 4000);
    }

    @Override
    public void onEnd() {
        finish();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                player.stopLocally();
                finish();
            }
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP && code != KeyEvent.KEYCODE_VOLUME_UP
                && code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_MUTE) {
            // Любая кнопка пульта ненадолго показывает подсказку
            badge.animate().cancel();
            badge.setAlpha(1f);
            badge.postDelayed(() -> badge.animate().alpha(0f).setDuration(600).start(), 3000);
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Ушли с экрана (Home, другое приложение) — трансляция больше не видна
        if (player != null) {
            player.stopLocally();
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        if (player != null) {
            player.close();
        }
        super.onDestroy();
    }
}
