package com.musejasp.yunplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** 可双指缩放、拖动平移、双击放大/还原的图片控件。 */
public class ZoomImageView extends ImageView {
    public interface Listener {
        void onTap(float xFraction, float yFraction);
        void onSwipe(boolean next);
    }

    private final Matrix matrix = new Matrix();
    private final Matrix savedMatrix = new Matrix();
    private final PointF start = new PointF();
    private final PointF mid = new PointF();
    private float minScale = 1f;
    private float currentScale = 1f;
    private boolean dragging = false;
    private boolean moved = false;
    /** 本次触摸已是双击（放大/还原）：抬手拖动不再当横滑翻页。 */
    private boolean doubleTapThisTouch = false;
    /** 本次触摸上过第二根手指：抬手不再当横滑翻页。 */
    private boolean multiTouchThisGesture = false;
    /** 本次触摸已是放大平移：平移阈值（12px）小于系统 touch
     *  slop，小幅平移松手后单点确认仍会触发，不抑制会误翻页/
     *  误切栏。 */
    private boolean suppressTapThisTouch = false;
    private boolean interactNotified = false;
    private Listener listener;
    /** 开始捏合/放大平移时回调（上层记用户已动过/隐栏），
     *  一次手势只报一次。 */
    private Runnable zoomInteractListener;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;

    public ZoomImageView(Context context) {
        super(context);
        setScaleType(ScaleType.MATRIX);
        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(
                            ScaleGestureDetector detector) {
                        notifyZoomInteract();
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        float factor = detector.getScaleFactor();
                        float target = currentScale * factor;
                        if (target < minScale) factor = minScale / currentScale;
                        if (target > minScale * 6f) {
                            factor = minScale * 6f / currentScale;
                        }
                        matrix.postScale(factor, factor,
                                detector.getFocusX(), detector.getFocusY());
                        currentScale *= factor;
                        clampTranslation();
                        setImageMatrix(matrix);
                        return true;
                    }
                });
        // 关掉 quick scale（targetSdk 34 默认开）：双击还原后
        // 第二下不抬手拖动会被当成单指缩放重新放大/拖死。
        scaleDetector.setQuickScaleEnabled(false);
        gestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        // 等确认不是双击再报单击，否则双击放大前会先翻页。
                        // 放大平移/双击/双指过的触摸不是单击，不报。
                        if (suppressTapThisTouch || doubleTapThisTouch
                                || multiTouchThisGesture) {
                            return true;
                        }
                        if (listener != null) {
                            listener.onTap(e.getX() / Math.max(1, getWidth()),
                                    e.getY() / Math.max(1, getHeight()));
                        }
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        doubleTapThisTouch = true;
                        if (currentScale > minScale * 1.05f) {
                            resetZoom();
                        } else {
                            float factor = 2.5f;
                            matrix.postScale(factor, factor,
                                    e.getX(), e.getY());
                            currentScale *= factor;
                            clampTranslation();
                            setImageMatrix(matrix);
                        }
                        return true;
                    }
                });
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setOnZoomInteractListener(Runnable listener) {
        zoomInteractListener = listener;
    }

    private void notifyZoomInteract() {
        if (interactNotified) return;
        interactNotified = true;
        if (zoomInteractListener != null) zoomInteractListener.run();
    }

    public boolean isZoomed() {
        return currentScale > minScale * 1.05f;
    }

    @Override
    public void setImageBitmap(Bitmap bitmap) {
        super.setImageBitmap(bitmap);
        resetZoom();
    }

    /** 动图 drawable 上屏同样按内在尺寸适配并还原缩放。 */
    @Override
    public void setImageDrawable(Drawable drawable) {
        super.setImageDrawable(drawable);
        resetZoom();
    }

    public void resetZoom() {
        matrix.reset();
        currentScale = minScale;
        fitCenter();
        setImageMatrix(matrix);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        resetZoom();
    }

    private void fitCenter() {
        if (getDrawable() == null || getWidth() == 0) return;
        RectF viewRect = new RectF(0, 0, getWidth(), getHeight());
        RectF drawableRect = new RectF(0, 0,
                getDrawable().getIntrinsicWidth(),
                getDrawable().getIntrinsicHeight());
        matrix.setRectToRect(drawableRect, viewRect,
                Matrix.ScaleToFit.CENTER);
        float[] values = new float[9];
        matrix.getValues(values);
        minScale = values[Matrix.MSCALE_X];
        currentScale = minScale;
    }

    private void clampTranslation() {
        if (getDrawable() == null) return;
        RectF rect = new RectF(0, 0, getDrawable().getIntrinsicWidth(),
                getDrawable().getIntrinsicHeight());
        matrix.mapRect(rect);
        float dx = 0;
        float dy = 0;
        if (rect.width() <= getWidth()) {
            dx = (getWidth() - rect.width()) / 2f - rect.left;
        } else if (rect.left > 0) {
            dx = -rect.left;
        } else if (rect.right < getWidth()) {
            dx = getWidth() - rect.right;
        }
        if (rect.height() <= getHeight()) {
            dy = (getHeight() - rect.height()) / 2f - rect.top;
        } else if (rect.top > 0) {
            dy = -rect.top;
        } else if (rect.bottom < getHeight()) {
            dy = getHeight() - rect.bottom;
        }
        matrix.postTranslate(dx, dy);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        // 双击在第二下 DOWN 时由 gestureDetector 报出，必须在喂
        // 检测器之前清标记，清晚了会把刚报的双击标记抹掉。
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            doubleTapThisTouch = false;
            multiTouchThisGesture = false;
            suppressTapThisTouch = false;
            interactNotified = false;
        }
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                savedMatrix.set(matrix);
                start.set(event.getX(), event.getY());
                dragging = true;
                moved = false;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                // 第二根手指落下即捏合开始：记用户已动过/隐栏
                multiTouchThisGesture = true;
                notifyZoomInteract();
                break;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerCount() == 2) {
                    // 捏合抬起一指、剩一根手指：以剩余手指当前位置
                    // 为新的平移起点、当前矩阵为基准，继续拖不跳
                    // 一截（旧起点是捏合前的位置）。
                    int remaining = event.getActionIndex() == 0 ? 1 : 0;
                    savedMatrix.set(matrix);
                    start.set(event.getX(remaining),
                            event.getY(remaining));
                    dragging = true;
                    moved = true;
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (dragging && event.getPointerCount() == 1
                        && !scaleDetector.isInProgress()) {
                    float dx = event.getX() - start.x;
                    float dy = event.getY() - start.y;
                    if (!moved && (Math.abs(dx) > 12
                            || Math.abs(dy) > 12)) {
                        moved = true;
                        // 放大平移开始：记用户已动过/隐栏，并抑制
                        // 松手后的单点确认（小幅平移未超 touch
                        // slop 时仍会确认，不抑制会误翻页）。
                        // 未放大横拖是翻页手势，不走这里。
                        if (isZoomed()) {
                            suppressTapThisTouch = true;
                            notifyZoomInteract();
                        }
                    }
                    if (isZoomed() && moved) {
                        matrix.set(savedMatrix);
                        matrix.postTranslate(dx, dy);
                        clampTranslation();
                        setImageMatrix(matrix);
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
                dragging = false;
                float dx = event.getX() - start.x;
                float dy = event.getY() - start.y;
                // 双击还原后同指横拖、捏合抬指后横拖都不翻页：
                // 这次触摸的意图已经是缩放，不是横滑。
                if (!isZoomed() && !doubleTapThisTouch
                        && !multiTouchThisGesture && listener != null
                        && Math.abs(dx) > 90 && Math.abs(dx) > Math.abs(dy)) {
                    listener.onSwipe(dx < 0);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                break;
            default:
                break;
        }
        return true;
    }
}
