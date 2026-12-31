package com.local.tvlauncher;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

/** Плитка приложения в стиле tvOS: цветная карточка, увеличение, блик и тень в фокусе. */
final class TileView extends FrameLayout {
    static final float FOCUS_SCALE = 1.13f;

    final String appId;
    private final View card;
    private final ImageView shadow;
    private final View shine;
    private final TextView label;
    private final boolean labelAlways;
    private ObjectAnimator wiggle;

    TileView(Context c, AppRepository.AppInfo app, String fallbackLabel, int fallbackColor,
             int cardW, int cardH, int labelSpace, boolean labelAlways, boolean showLabel) {
        super(c);
        this.appId = app != null ? app.id : "";
        this.labelAlways = labelAlways;
        setClipChildren(false);
        setClipToPadding(false);
        setFocusable(true);
        setClickable(true);
        setLongClickable(true);
        Ui.noSystemHighlight(this);
        setLayoutParams(new ViewGroup.LayoutParams(cardW, cardH + labelSpace));
        setPivotX(cardW / 2f);
        setPivotY(cardH / 2f);

        float radius = Math.max(Ui.px(10), cardW * 0.045f);
        int color = app != null ? app.color : fallbackColor;

        Bitmap sb = Ui.shadow(cardW, cardH, radius);
        int pad = (sb.getWidth() - cardW) / 2;
        shadow = new ImageView(c);
        shadow.setImageBitmap(sb);
        LayoutParams slp = new LayoutParams(sb.getWidth(), sb.getHeight());
        slp.leftMargin = -pad;
        slp.topMargin = -pad + Ui.px(18);
        shadow.setAlpha(0f);
        addView(shadow, slp);

        card = new View(c);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Ui.shade(color, 1.18f), Ui.shade(color, 0.82f)});
        bg.setCornerRadius(radius);
        card.setBackground(bg);
        addView(card, new LayoutParams(cardW, cardH));

        ImageView icon = new ImageView(c);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (app != null) {
            icon.setImageDrawable(app.newIcon());
        }
        int iconSize = (int) Math.min(cardH * 0.62f, cardW * 0.42f);
        LayoutParams ilp = new LayoutParams(iconSize, iconSize);
        ilp.leftMargin = (cardW - iconSize) / 2;
        ilp.topMargin = (cardH - iconSize) / 2;
        addView(icon, ilp);

        // Блик сверху-слева, как на «стеклянных» иконках tvOS
        shine = new View(c);
        GradientDrawable sh = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0x55FFFFFF, 0x10FFFFFF, 0x00FFFFFF});
        sh.setCornerRadius(radius);
        shine.setBackground(sh);
        shine.setAlpha(0f);
        addView(shine, new LayoutParams(cardW, cardH));

        label = Ui.text(c, 26, Ui.TEXT, Ui.REGULAR);
        label.setText(app != null ? app.label : fallbackLabel);
        label.setGravity(Gravity.CENTER_HORIZONTAL);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setShadowLayer(Ui.px(6), 0, Ui.px(2), 0x80000000);
        LayoutParams llp = new LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = cardH + Ui.px(22);
        label.setAlpha(labelAlways ? 0.85f : 0f);
        // В верхнем ряду название крупно показывает витрина — подпись не нужна
        label.setVisibility(showLabel ? VISIBLE : GONE);
        addView(label, llp);
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        float s = gainFocus ? FOCUS_SCALE : 1f;
        // Плитка в фокусе приподнимается, как в веб-пульте
        animate().scaleX(s).scaleY(s).translationY(gainFocus ? -Ui.px(8) : 0)
                .setDuration(200).setInterpolator(Ui.EASE).start();
        shadow.animate().alpha(gainFocus ? 1f : 0f).setDuration(200).start();
        shine.animate().alpha(gainFocus ? 1f : 0f).setDuration(260).start();
        label.animate().alpha(gainFocus ? 1f : (labelAlways ? 0.85f : 0f))
                .translationY(gainFocus ? Ui.px(10) : 0).setDuration(200).start();
        if (getParent() instanceof View) {
            ((View) getParent()).invalidate();
        }
    }

    void pulse() {
        animate().scaleX(1.0f).scaleY(1.0f).setDuration(90).withEndAction(() ->
                animate().scaleX(FOCUS_SCALE).scaleY(FOCUS_SCALE).setDuration(160).start()).start();
    }

    void setWiggle(boolean on) {
        if (on && wiggle == null) {
            wiggle = ObjectAnimator.ofFloat(this, "rotation", -1.6f, 1.6f);
            wiggle.setDuration(130);
            wiggle.setRepeatMode(ValueAnimator.REVERSE);
            wiggle.setRepeatCount(ValueAnimator.INFINITE);
            wiggle.start();
        } else if (!on && wiggle != null) {
            wiggle.cancel();
            wiggle = null;
            setRotation(0f);
        }
    }
}
