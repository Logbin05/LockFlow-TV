package com.local.tvlauncher;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * Линейные иконки разделов в духе SF Symbols.
 *
 * Фигуры описаны в координатах 0..1 и при смене размера переводятся в пиксели
 * (Path.transform). Масштабировать сам Canvas нельзя: аппаратная отрисовка
 * Android 4.4 растрирует фигуры в исходном крошечном размере и растягивает их.
 */
final class Glyph extends Drawable {
    static final int TV = 0;
    static final int SPEAKER = 1;
    static final int WIFI = 2;
    static final int PALETTE = 3;
    static final int REMOTE = 4;
    static final int GRID = 5;
    static final int INFO = 6;
    static final int SHIELD = 7;
    static final int PLUS = 8;
    static final int SLIDERS = 9;
    static final int GEAR = 10;
    static final int MUTE = 11;
    static final int SUN = 12;
    static final int CURSOR = 13;
    static final int ACCESS = 14;

    private static final Path.Direction CW = Path.Direction.CW;

    private final int kind;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path strokePath = new Path();
    private final Path fillPath = new Path();
    private final GearDrawable gear;

    Glyph(int kind, int color) {
        this.kind = kind;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(color);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(color);
        gear = kind == GEAR ? new GearDrawable(color) : null;
    }

    @Override
    protected void onBoundsChange(Rect b) {
        if (gear != null) {
            int inset = b.width() / 10;
            gear.setBounds(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
            return;
        }
        float s = Math.min(b.width(), b.height());
        strokePath.reset();
        fillPath.reset();
        build(strokePath, fillPath);
        Matrix m = new Matrix();
        m.setScale(s, s);
        m.postTranslate(b.left + (b.width() - s) / 2f, b.top + (b.height() - s) / 2f);
        strokePath.transform(m);
        fillPath.transform(m);
        stroke.setStrokeWidth(Math.max(1.5f, s * 0.075f));
    }

    private static RectF r(float l, float t, float rt, float bt) {
        return new RectF(l, t, rt, bt);
    }

    private static void line(Path p, float x1, float y1, float x2, float y2) {
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
    }

    private void build(Path st, Path fl) {
        switch (kind) {
            case TV:
                st.addRoundRect(r(0.1f, 0.2f, 0.9f, 0.72f), 0.06f, 0.06f, CW);
                line(st, 0.35f, 0.86f, 0.65f, 0.86f);
                break;
            case SPEAKER:
            case MUTE:
                st.moveTo(0.12f, 0.38f);
                st.lineTo(0.3f, 0.38f);
                st.lineTo(0.5f, 0.2f);
                st.lineTo(0.5f, 0.8f);
                st.lineTo(0.3f, 0.62f);
                st.lineTo(0.12f, 0.62f);
                st.close();
                if (kind == SPEAKER) {
                    st.addArc(r(0.38f, 0.33f, 0.72f, 0.67f), -50, 100);
                    st.addArc(r(0.3f, 0.18f, 0.9f, 0.82f), -50, 100);
                } else {
                    line(st, 0.64f, 0.38f, 0.88f, 0.62f);
                    line(st, 0.88f, 0.38f, 0.64f, 0.62f);
                }
                break;
            case WIFI:
                for (int i = 1; i <= 3; i++) {
                    float rad = 0.19f * i;
                    st.addArc(r(0.5f - rad, 0.8f - rad, 0.5f + rad, 0.8f + rad), -135, 90);
                }
                fl.addCircle(0.5f, 0.8f, 0.05f, CW);
                break;
            case PALETTE:
                st.addCircle(0.5f, 0.5f, 0.38f, CW);
                fl.addCircle(0.36f, 0.38f, 0.06f, CW);
                fl.addCircle(0.56f, 0.3f, 0.06f, CW);
                fl.addCircle(0.7f, 0.48f, 0.06f, CW);
                st.addCircle(0.42f, 0.64f, 0.08f, CW);
                break;
            case REMOTE:
                st.addRoundRect(r(0.32f, 0.08f, 0.68f, 0.92f), 0.18f, 0.18f, CW);
                st.addCircle(0.5f, 0.32f, 0.09f, CW);
                fl.addCircle(0.5f, 0.6f, 0.04f, CW);
                fl.addCircle(0.5f, 0.74f, 0.04f, CW);
                break;
            case GRID:
                for (int i = 0; i < 4; i++) {
                    float x = 0.14f + (i % 2) * 0.4f;
                    float y = 0.14f + (i / 2) * 0.4f;
                    fl.addRoundRect(r(x, y, x + 0.32f, y + 0.32f), 0.08f, 0.08f, CW);
                }
                break;
            case INFO:
                st.addCircle(0.5f, 0.5f, 0.4f, CW);
                line(st, 0.5f, 0.46f, 0.5f, 0.7f);
                fl.addCircle(0.5f, 0.32f, 0.05f, CW);
                break;
            case SHIELD:
                st.moveTo(0.5f, 0.08f);
                st.lineTo(0.84f, 0.2f);
                st.lineTo(0.84f, 0.46f);
                st.cubicTo(0.84f, 0.7f, 0.69f, 0.85f, 0.5f, 0.92f);
                st.cubicTo(0.31f, 0.85f, 0.16f, 0.7f, 0.16f, 0.46f);
                st.lineTo(0.16f, 0.2f);
                st.close();
                st.moveTo(0.36f, 0.5f);
                st.lineTo(0.47f, 0.61f);
                st.lineTo(0.66f, 0.4f);
                break;
            case PLUS:
                line(st, 0.5f, 0.2f, 0.5f, 0.8f);
                line(st, 0.2f, 0.5f, 0.8f, 0.5f);
                break;
            case SLIDERS:
                float[] knobs = {0.65f, 0.35f, 0.55f};
                for (int i = 0; i < 3; i++) {
                    float y = 0.25f + i * 0.25f;
                    line(st, 0.14f, y, 0.86f, y);
                    fl.addCircle(knobs[i], y, 0.08f, CW);
                }
                break;
            case SUN:
                st.addCircle(0.5f, 0.5f, 0.17f, CW);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI * i / 4;
                    float cx = (float) Math.cos(a);
                    float cy = (float) Math.sin(a);
                    line(st, 0.5f + cx * 0.29f, 0.5f + cy * 0.29f, 0.5f + cx * 0.4f, 0.5f + cy * 0.4f);
                }
                break;
            case CURSOR:
                st.moveTo(0.25f, 0.12f);
                st.lineTo(0.25f, 0.8f);
                st.lineTo(0.42f, 0.64f);
                st.lineTo(0.55f, 0.9f);
                st.lineTo(0.66f, 0.84f);
                st.lineTo(0.53f, 0.59f);
                st.lineTo(0.76f, 0.58f);
                st.close();
                break;
            case ACCESS:
                fl.addCircle(0.5f, 0.17f, 0.08f, CW);
                st.moveTo(0.18f, 0.34f);
                st.quadTo(0.5f, 0.42f, 0.82f, 0.34f);
                line(st, 0.5f, 0.4f, 0.5f, 0.62f);
                st.moveTo(0.36f, 0.9f);
                st.lineTo(0.5f, 0.62f);
                st.lineTo(0.64f, 0.9f);
                break;
            default:
                break;
        }
    }

    @Override
    public void draw(Canvas c) {
        if (gear != null) {
            gear.draw(c);
            return;
        }
        c.drawPath(strokePath, stroke);
        c.drawPath(fillPath, fill);
    }

    @Override
    public void setAlpha(int alpha) {
        stroke.setAlpha(alpha);
        fill.setAlpha(alpha);
        if (gear != null) {
            gear.setAlpha(alpha);
        }
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        stroke.setColorFilter(cf);
        fill.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
