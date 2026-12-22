package com.musejasp.yunplayer;

import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.animation.OvershootInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/** 底部三页签：选中态是一颗会滑动、拉伸、回弹的水珠胶囊。 */
public class TabBarView extends FrameLayout {
    public interface OnTabClick {
        void onTab(int tab);
    }

    private final View indicator;
    private final Button[] buttons = new Button[3];
    private float position;
    private int activeTab;

    public TabBarView(Context context, int activeTab, OnTabClick listener) {
        super(context);
        this.activeTab = activeTab;
        this.position = activeTab;
        float density = context.getResources().getDisplayMetrics().density;
        indicator = new View(context);
        indicator.setBackground(Ui.pillButton(context, true));
        addView(indicator, new LayoutParams(0,
                LayoutParams.MATCH_PARENT));
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = {"🎬 视频", "📚 漫画", "📖 小说"};
        for (int i = 0; i < 3; i++) {
            Button button = new Button(context);
            button.setText(labels[i]);
            button.setTextSize(15);
            button.setAllCaps(false);
            button.setBackgroundColor(Color.TRANSPARENT);
            button.setMinHeight(0);
            button.setMinWidth(0);
            button.setPadding(0, 0, 0, 0);
            final int tab = i;
            // 永远回调宿主，不靠本地 activeTab 判断（滑动后可能不一致，
            // 曾导致漫画/小说页点「视频」无反应）
            button.setOnClickListener(v -> listener.onTab(tab));
            buttons[i] = button;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LayoutParams.MATCH_PARENT, 1f);
            if (i > 0) lp.leftMargin = (int) (8 * density);
            row.addView(button, lp);
        }
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.MATCH_PARENT));
        updateColors();
        post(this::layoutIndicator);
    }

    private void updateColors() {
        for (int i = 0; i < 3; i++) {
            buttons[i].setTextColor(i == Math.round(position)
                    ? Ui.ON_ACCENT : Ui.TEXT);
        }
    }

    private void layoutIndicator() {
        int width = getWidth();
        if (width == 0) return;
        float density = getResources().getDisplayMetrics().density;
        float gap = 8 * density;
        float cell = (width - gap * 2) / 3f;
        float stretch = 1f + Math.min(0.35f,
                Math.abs(position - Math.round(position)) * 0.7f);
        LayoutParams lp = (LayoutParams) indicator.getLayoutParams();
        lp.width = (int) (cell * stretch);
        indicator.setLayoutParams(lp);
        indicator.setTranslationX(position * (cell + gap)
                - (cell * (stretch - 1f)) / 2f);
        indicator.setScaleY(2f - stretch > 1f ? 1f : 2f - stretch);
        updateColors();
    }

    /** 跟手拖动时调用：position 为 0..2 的连续值。 */
    public void setTabPosition(float pos) {
        position = Math.max(0f, Math.min(2f, pos));
        layoutIndicator();
    }

    public float getTabPosition() {
        return position;
    }

    private android.animation.ValueAnimator animator;

    /** 松手吸附：带回弹地滑到目标页签，带一点挤压感。 */
    public void animateTo(int tab) {
        activeTab = tab;
        // 连点不同页签时取消上一个动画，避免两个动画抢 position 抖动
        if (animator != null) animator.cancel();
        float start = position;
        animator =
                android.animation.ValueAnimator.ofFloat(start, tab);
        animator.setDuration(380);
        animator.setInterpolator(new OvershootInterpolator(1.6f));
        animator.addUpdateListener(a -> {
            position = (float) a.getAnimatedValue();
            layoutIndicator();
        });
        animator.start();
    }
}
