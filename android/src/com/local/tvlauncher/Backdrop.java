package com.local.tvlauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.util.LruCache;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Фон главного экрана как в tvOS 17: пока выбрано приложение из верхнего ряда,
 * весь экран занимает его «витрина» — размытая крупная иконка на фирменном
 * цвете; в сетке приложений — обои.
 */
final class Backdrop extends FrameLayout {
    private static final int ART_W = 256;
    private static final int ART_H = 144;

    private final ImageView wallpaper;
    private final ImageView[] art = new ImageView[2];
    private int front;
    private String shownId;
    private boolean artVisible;
    private final LruCache<String, Bitmap> cache = new LruCache<>(12);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    Backdrop(Context c) {
        super(c);
        setBackgroundColor(0xFF000000);
        wallpaper = image(c);
        addView(wallpaper, match());
        for (int i = 0; i < 2; i++) {
            art[i] = image(c);
            art[i].setAlpha(0f);
            addView(art[i], match());
        }
        // Затемнение снизу и слева: на нём читаются название и плитки
        View bottom = new View(c);
        bottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0x22000000, 0xB0000000}));
        addView(bottom, match());
        View left = new View(c);
        left.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x99000000, 0x33000000, 0x00000000}));
        addView(left, match());
    }

    private static ImageView image(Context c) {
        ImageView v = new ImageView(c);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        return v;
    }

    private static LayoutParams match() {
        return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
    }

    void setWallpaper(Bitmap b) {
        Drawable next = new BitmapDrawable(getResources(), b);
        Drawable current = wallpaper.getDrawable();
        if (current == null) {
            wallpaper.setImageDrawable(next);
            wallpaper.setAlpha(0f);
            wallpaper.animate().alpha(1f).setDuration(500).start();
            return;
        }
        Drawable from = current instanceof TransitionDrawable ? ((TransitionDrawable) current).getDrawable(1) : current;
        TransitionDrawable t = new TransitionDrawable(new Drawable[]{from, next});
        t.setCrossFadeEnabled(true);
        wallpaper.setImageDrawable(t);
        t.startTransition(600);
    }

    void showApp(final AppRepository.AppInfo app) {
        if (app == null) {
            hideArt();
            return;
        }
        if (app.id.equals(shownId) && artVisible) {
            return;
        }
        shownId = app.id;
        artVisible = true;
        Bitmap cached = cache.get(app.id);
        if (cached != null) {
            present(cached);
            return;
        }
        worker.execute(() -> {
            final Bitmap b = render(app);
            cache.put(app.id, b);
            post(() -> {
                if (app.id.equals(shownId) && artVisible) {
                    present(b);
                }
            });
        });
    }

    void hideArt() {
        artVisible = false;
        for (ImageView v : art) {
            v.animate().alpha(0f).setDuration(380).start();
        }
    }

    private void present(Bitmap b) {
        ImageView next = art[1 - front];
        ImageView prev = art[front];
        front = 1 - front;
        next.setImageBitmap(b);
        next.animate().cancel();
        next.setAlpha(0f);
        next.animate().alpha(1f).setDuration(420).start();
        prev.animate().alpha(0f).setDuration(420).setStartDelay(200).start();
    }

    /** Абстрактная «витрина»: иконка на градиенте фирменного цвета, сильно размытая. */
    private static Bitmap render(AppRepository.AppInfo app) {
        Bitmap b = Bitmap.createBitmap(ART_W, ART_H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint bg = new Paint();
        bg.setShader(new LinearGradient(0, 0, ART_W, ART_H,
                Ui.shade(app.color, 1.25f), Ui.shade(app.color, 0.35f), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, ART_W, ART_H, bg);
        if (app.icon != null) {
            int big = Math.round(ART_H * 1.3f);
            drawIcon(c, app.newIcon(), Math.round(ART_W * 0.7f), Math.round(ART_H * 0.45f), big, 235);
            drawIcon(c, app.newIcon(), Math.round(ART_W * 0.18f), Math.round(ART_H * 0.95f), big / 2, 110);
        }
        int[] px = new int[ART_W * ART_H];
        b.getPixels(px, 0, ART_W, 0, 0, ART_W, ART_H);
        Core.blurPixels(px, ART_W, ART_H, ART_H / 9);
        b.setPixels(px, 0, ART_W, 0, 0, ART_W, ART_H);
        c.drawColor(0x33000000);
        return b;
    }

    private static void drawIcon(Canvas c, Drawable d, int cx, int cy, int size, int alpha) {
        d.setBounds(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2);
        d.setAlpha(alpha);
        d.draw(c);
    }
}
