package com.local.tvlauncher;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Держит процесс с веб-пультом живым, даже когда на экране другое приложение. */
public class CoreService extends Service implements Bridge.Listener {
    private ScreenFilter filter;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // Раз в минуту — для включения фильтра по расписанию
            applyFilter();
            Bridge.main.postDelayed(this, 60000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        Core.ensureStarted(this);
        Ui.init(this);
        filter = new ScreenFilter(this);
        Bridge.addListener(this);
        Bridge.main.post(tick);
        // После обновления Android выключает службу «Веб-пульт LockFlow-TV» — включаем обратно
        new Thread(() -> {
            // Android 11+: беспроводная отладка выключается после перезагрузки — включаем снова
            if (AdbDiscovery.ensureWifiDebugging(this)) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
            // После обновления: служба выключена или (Android 6+) не выданы особые разрешения
            if (RemoteAccessibilityService.instance == null || !Compat.canDrawOverlays(this) || !Compat.canWriteSettings(this)) {
                Core.cmd("adbEnsureService", (String) null);
            }
            // Процесс ввода: клавиши и мышь с ПК без специальных возможностей
            Core.cmd("inputWarmup", (String) null);
        }).start();
        try {
            PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, SettingsActivity.class), Compat.immutable());
            String url = TvSystem.webUrl();
            Notification n = Compat.notification(this)
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle("Веб-пульт работает")
                    .setContentText(url.isEmpty() ? "Нет подключения к сети" : url)
                    .setContentIntent(open)
                    .setOngoing(true)
                    .build();
            Compat.startForeground(this, 1, n);
        } catch (RuntimeException e) {
            // Без foreground-режима сервис всё равно работает, просто его проще выгрузить
            android.util.Log.w("CoreService", "startForeground", e);
        }
    }

    private void applyFilter() {
        if (filter != null) {
            filter.apply(Core.config());
        }
    }

    @Override
    public void onBridgeEvent(String type, org.json.JSONObject data) {
        if ("config".equals(type)) {
            applyFilter();
        }
    }

    @Override
    public void onDestroy() {
        Bridge.removeListener(this);
        Bridge.main.removeCallbacks(tick);
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
