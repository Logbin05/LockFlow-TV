package com.local.tvlauncher;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Точка входа в Rust-ядро LockFlow-TV (liblockflow.so).
 *
 * Если библиотека не загрузилась, лаунчер работает в безопасном режиме:
 * простая сетка приложений без веб-пульта — домашний экран не должен падать.
 */
final class Core {
    static final String loadError;

    static {
        String error = null;
        try {
            System.loadLibrary("lockflow");
        } catch (Throwable t) {
            error = t.toString();
            Log.e("Core", "liblockflow не загрузилась", t);
        }
        loadError = error;
    }

    private static int port = -1;
    private static JSONObject fallbackLayout;

    private Core() {
    }

    static boolean available() {
        return loadError == null;
    }

    static synchronized void ensureStarted(Context context) {
        if (port >= 0) {
            return;
        }
        CrashLog.install(context, "crash.txt", false);
        Bridge.init(context);
        if (!available()) {
            port = 0;
            return;
        }
        File icons = new File(context.getCacheDir(), "icons");
        icons.mkdirs();
        // APK — во внутренней памяти: на прошивках ТВ запись во внешнюю папку
        // приложения без WRITE_EXTERNAL_STORAGE даёт «Permission denied (os error 13)».
        // Установщик (другой процесс) читает файл, потому что ядро делает
        // папку и файл доступными на чтение всем (0755 / 0644).
        File upload = new File(context.getFilesDir(), "upload");
        upload.mkdirs();
        upload.setReadable(true, false);
        upload.setExecutable(true, false);
        removeOldExternalUploads(context);
        port = Math.max(0, start(context.getFilesDir().getAbsolutePath(), icons.getAbsolutePath(), upload.getAbsolutePath()));
    }

    /** Версии до 2.3.1 складывали APK во внешнюю папку — освобождаем место. */
    private static void removeOldExternalUploads(Context context) {
        try {
            File old = context.getExternalCacheDir();
            File[] files = old == null ? null : old.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.getName().endsWith(".apk")) {
                        f.delete();
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // внешняя память недоступна — нечего чистить
        }
    }

    static int port() {
        return port;
    }

    static JSONObject cmd(String name, String args) {
        if (!available()) {
            return fallback(name, args);
        }
        String out = nativeCmd(name, args == null ? "{}" : args);
        try {
            if (out != null && out.startsWith("[")) {
                // Списки оборачиваем, чтобы у cmd() был один тип результата
                return new JSONObject().put("__list", new JSONArray(out));
            }
            return new JSONObject(out == null ? "{}" : out);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    static JSONObject cmd(String name, JSONObject args) {
        return cmd(name, args == null ? null : args.toString());
    }

    static JSONObject config() {
        return cmd("getConfig", (String) null);
    }

    static int color(int[] pixels) {
        return available() ? dominantColor(pixels) : 0xFF3A3A3E;
    }

    static void blurPixels(int[] pixels, int w, int h, int radius) {
        if (available()) {
            blur(pixels, w, h, radius);
        }
    }

    static int[] wallpaper(String id, int w, int h) {
        return available() ? renderWallpaper(id, w, h) : null;
    }

    /** Безопасный режим: все приложения по алфавиту, настройки по умолчанию. */
    private static JSONObject fallback(String name, String args) {
        try {
            switch (name) {
                case "setApps":
                    JSONArray in = new JSONArray(args);
                    List<JSONObject> apps = new ArrayList<>();
                    for (int i = 0; i < in.length(); i++) {
                        apps.add(in.getJSONObject(i));
                    }
                    Collections.sort(apps, (a, b) -> a.optString("label").compareToIgnoreCase(b.optString("label")));
                    JSONArray grid = new JSONArray();
                    for (JSONObject a : apps) {
                        grid.put(a);
                    }
                    grid.put(new JSONObject().put("id", AppRepository.SETTINGS_ID).put("label", "Настройки ТВ").put("color", "#4A4A50"));
                    fallbackLayout = new JSONObject().put("dock", new JSONArray()).put("grid", grid)
                            .put("hidden", new JSONArray()).put("columns", 5);
                    return fallbackLayout;
                case "layout":
                    return fallbackLayout != null ? fallbackLayout : new JSONObject();
                case "getConfig":
                    return new JSONObject().put("tv_name", "Телевизор").put("wallpaper", "aurora")
                            .put("columns", 5).put("labels", "always").put("top_shelf", false).put("clock_24h", true);
                default:
                    return new JSONObject().put("error", "Ядро не загрузилось: " + loadError);
            }
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static native int start(String filesDir, String iconsDir, String uploadDir);

    private static native String nativeCmd(String name, String args);

    private static native int dominantColor(int[] pixels);

    private static native void blur(int[] pixels, int w, int h, int radius);

    private static native int[] renderWallpaper(String id, int w, int h);
}
