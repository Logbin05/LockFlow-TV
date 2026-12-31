package com.local.tvlauncher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Установленные приложения: иконки, цвета плиток (считает Rust-ядро),
 * PNG-иконки для веб-пульта. Раскладку собирает ядро.
 */
final class AppRepository {
    static final String SETTINGS_ID = "launcher:settings";

    static final class AppInfo {
        final String id;
        final String label;
        final Drawable icon;
        final int color;

        AppInfo(String id, String label, Drawable icon, int color) {
            this.id = id;
            this.label = label;
            this.icon = icon;
            this.color = color;
        }

        /**
         * Отдельный экземпляр иконки для каждого места показа. Drawable хранит
         * свои размеры и позицию: общий объект в плитке, меню и витрине
         * «уезжал» туда, где его нарисовали последним.
         */
        Drawable newIcon() {
            if (SETTINGS_ID.equals(id)) {
                return new GearDrawable(0xFFFFFFFF);
            }
            Drawable.ConstantState cs = icon == null ? null : icon.getConstantState();
            return cs != null ? cs.newDrawable().mutate() : icon;
        }
    }

    interface Callback {
        void onLayout(JSONObject layout);
    }

    private static final Map<String, AppInfo> apps = new ConcurrentHashMap<>();
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final int ICON_PX = 192;

    private AppRepository() {
    }

    static AppInfo get(String id) {
        return apps.get(id);
    }

    static void reload(final Context context, final Callback callback) {
        final Context c = context.getApplicationContext();
        worker.execute(() -> {
            JSONObject layout = load(c);
            Bridge.main.post(() -> callback.onLayout(layout));
        });
    }

    private static JSONObject load(Context c) {
        PackageManager pm = c.getPackageManager();
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> infos = new java.util.ArrayList<>(pm.queryIntentActivities(query, 0));
        if (Compat.SDK >= 21) {
            // Приложения для Android TV часто видны только в ТВ-лаунчере (LEANBACK_LAUNCHER).
            // Если у пакета есть обычный значок — оставляем его, чтобы не сбить избранное.
            java.util.Set<String> known = new java.util.HashSet<>();
            for (ResolveInfo ri : infos) {
                known.add(ri.activityInfo.packageName);
            }
            Intent tv = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
            for (ResolveInfo ri : pm.queryIntentActivities(tv, 0)) {
                if (known.add(ri.activityInfo.packageName)) {
                    infos.add(ri);
                }
            }
        }
        File iconDir = new File(c.getCacheDir(), "icons");
        iconDir.mkdirs();
        JSONArray list = new JSONArray();

        for (ResolveInfo ri : infos) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(c.getPackageName())) {
                continue;
            }
            String id = pkg + "/" + ri.activityInfo.name;
            try {
                String label = ri.loadLabel(pm).toString();
                Drawable icon = loadIcon(pm, ri);
                PackageInfo pi = pm.getPackageInfo(pkg, 0);
                int color = colorAndExport(icon, new File(iconDir, iconFileName(id)), pi.lastUpdateTime);
                apps.put(id, new AppInfo(id, label, icon, color));
                boolean system = (ri.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                list.put(new JSONObject()
                        .put("id", id).put("pkg", pkg).put("label", label)
                        .put("system", system)
                        .put("version", pi.versionName == null ? "" : pi.versionName)
                        .put("color", String.format("#%06X", color & 0xFFFFFF)));
            } catch (Exception ignored) {
                // Приложение удалили во время загрузки — пропускаем
            }
        }

        Drawable gear = new GearDrawable(0xFFFFFFFF);
        colorAndExport(gear, new File(iconDir, iconFileName(SETTINGS_ID)), 0);
        apps.put(SETTINGS_ID, new AppInfo(SETTINGS_ID, "Настройки ТВ", gear, 0xFF45546E));

        return Core.cmd("setApps", list.toString());
    }

    /** Иконка в высоком разрешении: на ТВ плитки крупные, обычная выглядит мыльной. */
    private static Drawable loadIcon(PackageManager pm, ResolveInfo ri) {
        int res = ri.getIconResource();
        if (res != 0) {
            try {
                Resources r = pm.getResourcesForApplication(ri.activityInfo.applicationInfo);
                Drawable d = r.getDrawableForDensity(res, DisplayMetrics.DENSITY_XXHIGH);
                if (d != null) {
                    return d;
                }
            } catch (Exception ignored) {
                // упадём на обычную загрузку
            }
        }
        return ri.loadIcon(pm);
    }

    private static int colorAndExport(Drawable icon, File png, long updated) {
        Bitmap b = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(b);
        icon.setBounds(0, 0, ICON_PX, ICON_PX);
        icon.draw(canvas);
        int[] px = new int[ICON_PX * ICON_PX];
        b.getPixels(px, 0, ICON_PX, 0, 0, ICON_PX, ICON_PX);
        int color = Core.color(px);
        if (!png.exists() || png.lastModified() < updated || updated == 0) {
            try (FileOutputStream out = new FileOutputStream(png)) {
                b.compress(Bitmap.CompressFormat.PNG, 100, out);
            } catch (Exception ignored) {
                // без иконки в вебе — не страшно
            }
        }
        b.recycle();
        return color;
    }

    /** То же правило, что util::icon_file_name в ядре. */
    static String iconFileName(String id) {
        StringBuilder sb = new StringBuilder(id.length() + 4);
        for (int i = 0; i < id.length(); i++) {
            char ch = id.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '.' || ch == '-';
            sb.append(ok ? ch : '_');
        }
        return sb.append(".png").toString();
    }
}
