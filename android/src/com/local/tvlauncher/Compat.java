package com.local.tvlauncher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.provider.Settings;
import android.view.WindowManager;

/**
 * Различия Android 4.4 … 16 в одном месте. Новые API вызываются только
 * после проверки версии — на старых ТВ этих классов просто нет.
 */
final class Compat {
    static final int SDK = Build.VERSION.SDK_INT;
    private static final String CHANNEL = "remote";

    private Compat() {
    }

    /** Тип окна поверх приложений: с Android 8 — только TYPE_APPLICATION_OVERLAY. */
    @SuppressWarnings("deprecation")
    static int overlayType() {
        return SDK >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY;
    }

    /** Разрешено ли рисовать поверх приложений (Android 6+ — особое разрешение). */
    static boolean canDrawOverlays(Context c) {
        return SDK < 23 || Settings.canDrawOverlays(c);
    }

    /** Можно ли менять системные настройки (яркость, тайм-аут экрана). */
    static boolean canWriteSettings(Context c) {
        return SDK < 23 || Settings.System.canWrite(c);
    }

    static boolean hasPermission(Context c, String permission) {
        return SDK < 23 ? c.getPackageManager().checkPermission(permission, c.getPackageName()) == PackageManager.PERMISSION_GRANTED
                : c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** Запуск службы веб-пульта из фона (после загрузки, обновления): Android 8+ — foreground. */
    static void startCoreService(Context c) {
        Intent i = new Intent(c, CoreService.class);
        try {
            if (SDK >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
        } catch (RuntimeException e) {
            android.util.Log.w("Compat", "start service", e);
        }
    }

    static int immutable() {
        return SDK >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
    }

    /** Для PendingIntent, в который система дописывает данные (результат установки). */
    static int mutable() {
        return SDK >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
    }

    @SuppressWarnings("deprecation")
    static Notification.Builder notification(Context c) {
        if (SDK >= 26) {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Веб-пульт", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            return new Notification.Builder(c, CHANNEL);
        }
        return new Notification.Builder(c).setPriority(Notification.PRIORITY_MIN);
    }

    static void startForeground(Service s, int id, Notification n) {
        if (SDK >= 34) {
            s.startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            s.startForeground(id, n);
        }
    }
}
