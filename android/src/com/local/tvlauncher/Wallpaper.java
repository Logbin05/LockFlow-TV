package com.local.tvlauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONObject;

import java.io.File;

final class Wallpaper {
    private Wallpaper() {
    }

    /** Вызывать в фоновом потоке. */
    static Bitmap load(Context c, JSONObject config) {
        String id = config.optString("wallpaper", "aurora");
        if ("custom".equals(id)) {
            Bitmap custom = decode(new File(c.getFilesDir(), "wallpaper.img"));
            if (custom != null) {
                return soften(custom);
            }
            id = "aurora";
        }
        // Обои рисуются в 1/4 разрешения, ImageView растягивает их с фильтрацией
        int w = Math.max(16, Ui.screenW / 4);
        int h = Math.max(9, Ui.screenH / 4);
        int[] px = Core.wallpaper(id, w, h);
        if (px == null) {
            px = Core.wallpaper("aurora", w, h);
        }
        return px == null ? null : Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    /** Мягкое размытие фото: на нём лучше читаются плитки и текст (как фон веб-пульта). */
    private static Bitmap soften(Bitmap src) {
        int w = Math.max(64, Ui.screenW / 3);
        int h = Math.max(36, Math.round(w * src.getHeight() / (float) src.getWidth()));
        Bitmap small = Bitmap.createScaledBitmap(src, w, h, true);
        if (small != src) {
            src.recycle();
        }
        Bitmap out = small.isMutable() ? small : small.copy(Bitmap.Config.ARGB_8888, true);
        int[] px = new int[w * h];
        out.getPixels(px, 0, w, 0, 0, w, h);
        Core.blurPixels(px, w, h, Math.max(2, w / 90));
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    private static Bitmap decode(File f) {
        if (!f.exists()) {
            return null;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        if (o.outWidth <= 0) {
            return null;
        }
        int sample = 1;
        while (o.outWidth / (sample * 2) >= Ui.screenW && o.outHeight / (sample * 2) >= Ui.screenH) {
            sample *= 2;
        }
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        d.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), d);
    }
}
