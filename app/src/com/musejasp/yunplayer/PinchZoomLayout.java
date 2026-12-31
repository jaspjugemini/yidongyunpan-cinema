package com.musejasp.yunplayer;

import android.content.Context;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.FrameLayout;

/**
 * 包住条漫列表的双指缩放层：双指捏合整体放大/缩小，
 * 放大后单指拖动平移，双击还原。未放大时触摸原样交给列表滚动。
 * 单点（确认不是双击/滑动/双指后）回调上层切换顶/底栏。
 */
public class PinchZoomLayout extends FrameLayout {
    private float scale = 1f;
    private float translateX = 0f;
    private float translateY = 0f;
    private float lastX;
    private float lastY;
    private boolean panning = false;
    private float downX;
    private float downY;
    /** 本次手势已被缩放接管：不再把触摸交给列表，避免平移松手或双击时误点开单页。 */
    private boolean gestureConsumed = false;
    private boolean cancelSent = false;
    private boolean doubleTapReset = false;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private Runnable singleTapListener;

    public void setOnSingleTapListener(Runnable listener) {
        singleTapListener = listener;
    }

    public PinchZoomLayout(Context context) {
        super(context);
        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        float factor = detector.getScaleFactor();
                        float target = Math.max(1f,
                                Math.min(4f, scale * factor));
                        factor = target / scale;
                        float focusX = detector.getFocusX();
                        float focusY = detector.getFocusY();
                        translateX = focusX
                                - (focusX - translateX) * factor;
                        translateY = focusY
                                - (focusY - translateY) * factor;
                        scale = target;
                        applyTransform();
                        return true;
                    }
                });
        gestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        // 已确认不是双击：单点切换顶/底栏。
                        // 滑动/双指/平移不会走到这里。
                        if (singleTapListener != null) {
                            singleTapListener.run();
                        }
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        if (scale > 1.01f) {
                            resetZoom();
                            doubleTapReset = true;
                        }
                        return true;
                    }
                });
    }

    public boolean isZoomed() {
        return scale > 1.01f;
    }

    public void resetZoom() {
        scale = 1f;
        translateX = 0f;
        translateY = 0f;
        applyTransform();
    }

    private void applyTransform() {
        if (scale <= 1.01f) {
            scale = 1f;
            translateX = 0f;
            translateY = 0f;
        } else {
            float maxX = 0f;
            float minX = getWidth() * (1f - scale);
            float maxY = 0f;
            float minY = getHeight() * (1f - scale);
            translateX = Math.max(minX, Math.min(maxX, translateX));
            translateY = Math.max(minY, Math.min(maxY, translateY));
        }
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            child.setPivotX(0f);
            child.setPivotY(0f);
            child.setScaleX(scale);
            child.setScaleY(scale);
            child.setTranslationX(translateX);
            child.setTranslationY(translateY);
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = lastX = event.getX();
            downY = lastY = event.getY();
            panning = false;
            cancelSent = false;
            doubleTapReset = false;
            gestureConsumed = isZoomed();
        }
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);
        if (doubleTapReset) {
            // 双击还原的这一次触摸也自己吃掉，不让它落到页面上
            gestureConsumed = true;
        }
        if (event.getPointerCount() >= 2
                || scaleDetector.isInProgress()) {
            // 双指手势不交给列表，避免一边缩放一边滚动
            gestureConsumed = true;
            if (!cancelSent) {
                cancelSent = true;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
            }
            return true;
        }
        if (gestureConsumed) {
            if (action == MotionEvent.ACTION_POINTER_UP) {
                // 捏合后剩一根手指：以它的当前位置为平移起点，避免画面跳一下
                int remaining = event.getActionIndex() == 0 ? 1 : 0;
                if (remaining < event.getPointerCount()) {
                    downX = lastX = event.getX(remaining);
                    downY = lastY = event.getY(remaining);
                    panning = false;
                }
            } else if (action == MotionEvent.ACTION_MOVE
                    && isZoomed()) {
                if (!panning && (Math.abs(event.getX() - downX) > 4
                        || Math.abs(event.getY() - downY) > 4)) {
                    panning = true;
                    lastX = event.getX();
                    lastY = event.getY();
                } else if (panning) {
                    translateX += event.getX() - lastX;
                    translateY += event.getY() - lastY;
                    lastX = event.getX();
                    lastY = event.getY();
                    applyTransform();
                }
            }
            if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                gestureConsumed = false;
                panning = false;
            }
            return true;
        }
        return super.dispatchTouchEvent(event);
    }
}
