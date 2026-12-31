package com.musejasp.yunplayer;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/**
 * 三页平级横向容器：三页并排布局，靠 scrollX 整排移动。
 * 拖动时相邻页自然露出，没有快照、没有黑屏。
 *
 * 位置以「页分数」为准而不是像素：横竖屏切换（configChanges 不重建
 * Activity）时页宽变了，旧 scrollX 像素值会停在两页之间串页
 * （如漫画页左侧露出视频页）。尺寸变化时按分数乘新宽度重算。
 */
public class PagerLayout extends ViewGroup {
    private float pageFraction = 0f;

    public PagerLayout(Context context) {
        super(context);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        for (int i = 0; i < getChildCount(); i++) {
            getChildAt(i).measure(
                    MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        }
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = r - l;
        int height = b - t;
        for (int i = 0; i < getChildCount(); i++) {
            getChildAt(i).layout(i * width, 0, (i + 1) * width, height);
        }
        if (changed && width > 0) {
            // 宽度变化后旧 scrollX 已失效，按页分数对齐当前页
            scrollTo(Math.round(pageFraction * width), 0);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (w > 0 && w != oldW) {
            scrollTo(Math.round(pageFraction * w), 0);
        }
    }

    public int pageWidth() {
        return getWidth();
    }

    public void scrollToPageFraction(float fraction) {
        pageFraction = fraction;
        scrollTo(Math.round(fraction * getWidth()), 0);
    }
}
