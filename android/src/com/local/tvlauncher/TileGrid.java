package com.local.tvlauncher;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/** Сетка плиток с фиксированным числом колонок; плитка в фокусе рисуется поверх соседей. */
final class TileGrid extends ViewGroup {
    private int columns = 5;
    private int cellW;
    private int cellH;
    private int gapX;
    private int gapY;

    TileGrid(Context c) {
        super(c);
        setClipChildren(false);
        setClipToPadding(false);
        setChildrenDrawingOrderEnabled(true);
    }

    void setGeometry(int columns, int cellW, int cellH, int gapX, int gapY) {
        this.columns = Math.max(1, columns);
        this.cellW = cellW;
        this.cellH = cellH;
        this.gapX = gapX;
        this.gapY = gapY;
        requestLayout();
    }

    int columns() {
        return columns;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int n = getChildCount();
        int rows = n == 0 ? 0 : (n + columns - 1) / columns;
        int w = columns * cellW + (columns - 1) * gapX + getPaddingLeft() + getPaddingRight();
        int h = rows * cellH + Math.max(0, rows - 1) * gapY + getPaddingTop() + getPaddingBottom();
        int cw = MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY);
        int ch = MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY);
        for (int i = 0; i < n; i++) {
            getChildAt(i).measure(cw, ch);
        }
        setMeasuredDimension(resolveSize(w, widthSpec), h);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        for (int i = 0; i < getChildCount(); i++) {
            int col = i % columns;
            int row = i / columns;
            int x = getPaddingLeft() + col * (cellW + gapX);
            int y = getPaddingTop() + row * (cellH + gapY);
            getChildAt(i).layout(x, y, x + cellW, y + cellH);
        }
    }

    @Override
    protected int getChildDrawingOrder(int count, int i) {
        View focused = getFocusedChild();
        if (focused == null) {
            return i;
        }
        int f = indexOfChild(focused);
        if (i == count - 1) {
            return f;
        }
        return i >= f ? i + 1 : i;
    }
}
