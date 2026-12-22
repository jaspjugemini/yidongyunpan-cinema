package com.musejasp.yunplayer;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/**
 * 三页平级横向容器：三页并排布局，靠 scrollX 整排移动。
 * 拖动时相邻页自然露出，没有快照、没有黑屏。
 */
public class PagerLayout extends ViewGroup {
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
    }

    public int pageWidth() {
        return getWidth();
    }

    public void scrollToPageFraction(float fraction) {
        scrollTo(Math.round(fraction * getWidth()), 0);
    }
}
