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
    private Listener listener;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;

    public ZoomImageView(Context context) {
        super(context);
        setScaleType(ScaleType.MATRIX);
        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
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
        gestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        // 等确认不是双击再报单击，否则双击放大前会先翻页
                        if (listener != null) {
                            listener.onTap(e.getX() / Math.max(1, getWidth()),
                                    e.getY() / Math.max(1, getHeight()));
                        }
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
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
        scaleDetector.onTouchEvent(event);
        gestureDetector.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                savedMatrix.set(matrix);
                start.set(event.getX(), event.getY());
                dragging = true;
                moved = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (dragging && event.getPointerCount() == 1
                        && !scaleDetector.isInProgress()) {
                    float dx = event.getX() - start.x;
                    float dy = event.getY() - start.y;
                    if (Math.abs(dx) > 12 || Math.abs(dy) > 12) moved = true;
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
                if (!isZoomed() && listener != null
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
