package com.musejasp.yunplayer;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** 全局视觉语言：深空底色 + 琥珀强调，圆角卡片、胶囊按钮、轻动效。 */
public class Ui {
    public static final int BG = Color.parseColor("#0A0E13");
    public static final int BG_TOP = Color.parseColor("#131C2A");
    public static final int CARD = Color.parseColor("#171F2B");
    public static final int CARD_LIGHT = Color.parseColor("#1F2A3A");
    public static final int STROKE = Color.parseColor("#263242");
    public static final int TEXT = Color.parseColor("#F5F7FA");
    public static final int MUTED = Color.parseColor("#93A1B3");
    public static final int ACCENT = Color.parseColor("#F5B544");
    public static final int ACCENT2 = Color.parseColor("#FF8A3D");
    public static final int ON_ACCENT = Color.parseColor("#1A1206");
    public interface ListClick {
        void onClick(int which);
    }

    /** 带分界线和充足行高的列表弹窗，避免长标题上下粘连点错。 */
    public static android.app.AlertDialog listDialog(
            android.content.Context activity, String title, String[] labels,
            int highlightIndex, ListClick click, ListClick longClick) {
        android.widget.ListView list = new android.widget.ListView(activity);
        float density = activity.getResources().getDisplayMetrics().density;
        list.setDivider(new android.graphics.drawable.ColorDrawable(
                android.graphics.Color.parseColor("#3A4656")));
        list.setDividerHeight(Math.max(1, (int) density));
        list.setAdapter(new android.widget.BaseAdapter() {
            @Override public int getCount() { return labels.length; }
            @Override public Object getItem(int p) { return labels[p]; }
            @Override public long getItemId(int p) { return p; }
            @Override
            public android.view.View getView(int position,
                    android.view.View convert,
                    android.view.ViewGroup parent) {
                android.widget.TextView row =
                        new android.widget.TextView(activity);
                row.setText(labels[position]);
                row.setTextSize(15);
                row.setTextColor(position == highlightIndex
                        ? ACCENT : TEXT);
                row.setLineSpacing(0, 1.25f);
                int padH = (int) (20 * density);
                int padV = (int) (14 * density);
                row.setPadding(padH, padV, padH, padV);
                row.setBackgroundColor(position == highlightIndex
                        ? android.graphics.Color.parseColor("#26303F")
                        : android.graphics.Color.TRANSPARENT);
                return row;
            }
        });
        android.app.AlertDialog dialog =
                new android.app.AlertDialog.Builder(activity)
                        .setTitle(title)
                        .setView(list)
                        .setNegativeButton("关闭", null)
                        .create();
        list.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            if (click != null) click.onClick(position);
        });
        if (longClick != null) {
            list.setOnItemLongClickListener((parent, view, position, id) -> {
                longClick.onClick(position);
                return true;
            });
        }
        dialog.show();
        if (highlightIndex > 2) {
            // 等弹窗布局完成再滚动，保证长列表里当前选中项可见
            list.post(() -> list.setSelection(highlightIndex - 2));
        }
        return dialog;
    }


    public static int dp(Context ctx, int value) {
        return (int) (value * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 页面背景：顶部微亮的深色渐变，避免一整块死黑。 */
    public static Drawable pageBackground() {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG, BG});
        return g;
    }

    public static GradientDrawable rounded(int color, float radiusDp, Context ctx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(ctx, (int) radiusDp));
        return g;
    }

    public static GradientDrawable card(Context ctx) {
        GradientDrawable g = rounded(CARD, 16, ctx);
        g.setStroke(Math.max(1, dp(ctx, 1) / 2), STROKE);
        return g;
    }

    public static GradientDrawable inputBackground(Context ctx) {
        GradientDrawable g = rounded(CARD, 14, ctx);
        g.setStroke(Math.max(1, dp(ctx, 1) / 2), STROKE);
        return g;
    }

    /** 主按钮：琥珀渐变 + 涟漪。 */
    public static Drawable primaryButton(Context ctx) {
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{ACCENT, ACCENT2});
        g.setCornerRadius(dp(ctx, 14));
        return ripple(g, Color.parseColor("#33FFFFFF"));
    }

    /** 次按钮/胶囊：深色表面 + 细描边 + 涟漪。 */
    public static Drawable pillButton(Context ctx, boolean active) {
        GradientDrawable g;
        if (active) {
            g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{ACCENT, ACCENT2});
        } else {
            g = rounded(CARD_LIGHT, 999, ctx);
            g.setStroke(Math.max(1, dp(ctx, 1) / 2), STROKE);
        }
        g.setCornerRadius(dp(ctx, 999));
        return ripple(g, Color.parseColor("#33F5B544"));
    }

    private static Drawable ripple(Drawable content, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }

    /** 按下轻微缩小，松开弹回。 */
    public static void pressEffect(View view) {
        view.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.animate().scaleX(1f).scaleY(1f).setDuration(320)
                            .setInterpolator(new android.view.animation
                                    .OvershootInterpolator(3.2f)).start();
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    /** 入场：淡入 + 轻微上浮，delayMs 做交错。 */
    public static void fadeSlideIn(View view, long delayMs) {
        view.setAlpha(0f);
        view.setTranslationY(36f);
        view.setScaleX(0.92f);
        view.setScaleY(0.92f);
        view.animate().alpha(1f).translationY(0f)
                .scaleX(1f).scaleY(1f)
                .setStartDelay(delayMs)
                .setDuration(480)
                .setInterpolator(new android.view.animation
                        .OvershootInterpolator(1.4f))
                .start();
    }

    /** 给按钮加 Duang 的按压回弹（不吞点击）。 */
    public static void bounce(android.widget.Button button) {
        button.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().scaleX(0.92f).scaleY(0.92f)
                            .setDuration(80).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(380)
                            .setInterpolator(new android.view.animation
                                    .OvershootInterpolator(3.5f))
                            .start();
                    break;
                default:
                    break;
            }
            return false;
        });
    }
}
