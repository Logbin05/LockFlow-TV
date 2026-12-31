package com.local.tvlauncher;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Date;

/**
 * Последний сбой Java — в files/crash.txt; его отдаёт веб-пульт («Экран» → «Журнал сбоев»).
 * Сбои в системных библиотеках (декодер) сюда не попадают — их ядро берёт из журнала Android.
 */
final class CrashLog {
    private static final long STARTED = SystemClock.elapsedRealtime();

    private CrashLog() {
    }

    static void install(Context c, String name, boolean alwaysExit) {
        final File file = new File(c.getFilesDir(), name);
        final Thread.UncaughtExceptionHandler system = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try (FileOutputStream out = new FileOutputStream(file)) {
                String text = new Date() + "\nпоток: " + thread.getName() + "\n" + Log.getStackTraceString(error);
                out.write(text.getBytes("UTF-8"));
            } catch (Throwable ignored) {
                // не удалось записать — важнее корректно завершиться
            }
            Log.e("CrashLog", "uncaught in " + thread.getName(), error);
            // Окно «произошла ошибка» держит процесс, и пульт недоступен, пока его не закроют.
            // Завершаемся сами: Android перезапустит службу пульта. Если сбой случился сразу
            // после запуска, отдаём его системе, чтобы не перезапускаться по кругу.
            if (alwaysExit || system == null || SystemClock.elapsedRealtime() - STARTED > 60000) {
                Process.killProcess(Process.myPid());
                System.exit(10);
            } else {
                system.uncaughtException(thread, error);
            }
        });
    }
}
