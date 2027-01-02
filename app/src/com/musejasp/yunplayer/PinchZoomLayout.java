package com.musejasp.yunplayer;

import android.content.Context;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.AbsListView;
import android.widget.FrameLayout;

import java.util.function.BooleanSupplier;

/**
 * 包住条漫列表的双指缩放层：双指捏合整体放大/缩小，
 * 放大后单指拖动平移，双击还原。未放大时触摸原样交给列表滚动。
 * 单点（确认不是双击/滑动/双指后）回调上层切换顶/底栏。
 *
 * 放大平移的边界只有当前一屏：纵向平移到上/下边界后继续拖，
 * 多余的拖动量交还给列表滚动（按缩放比换算成列表像素），
 * 这样放大状态下也能连续往下/往上读到后续页，不会卡在放大前
 * 那一屏里滑不动。松手时若正贴着边界且有速度，惯性同样交还
 * 列表 fling。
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
    /** 放大平移到边界后交还列表滚动时回调（上层据此记用户已翻页/隐栏）。 */
    private Runnable panScrollListener;
    /** 开始捏合/屏内平移时回调（上层据此记用户已动过/隐栏），
     *  一次手势只报一次。 */
    private Runnable zoomInteractListener;
    /** 捏合/平移手势结束时回调（上层据此按屏上页存进度）。 */
    private Runnable zoomInteractEndListener;
    private boolean interactNotified = false;
    private boolean wasPinching = false;
    /** 按下时列表正在惯性滚动：这一下是抓住惯性，不是单点切栏，
     *  抑制随后确认的单点回调，免得栏弹不弹看按压时长。 */
    private boolean suppressSingleTap = false;
    /** 本次手势是抓住惯性：整段不喂 GestureDetector。只抑制
     *  单点确认不够——抓住后紧接着点按想呼栏，会被检测器当成
     *  双击（放大时误还原、未放大时点按被吞）。不喂则下一次
     *  点按是干净的单点。 */
    private boolean suppressGestureFeed = false;
    private VelocityTracker velocityTracker;
    /** 交还列表滚动的不足 1 像素余量累积，慢拖时不丢量。 */
    private float scrollRemainder = 0f;
    /** 捏合缩回 1 倍后剩一根手指：同一手指继续拖直接滚动列表，
     *  不用先抬手再拖。捏合抬指时置位，抬手/再加手指时清除。 */
    private boolean pinchToOneDrag = false;
    /** 列表当前是否在惯性滚动（上层 OnScrollListener 的真实状态）。
     *  放大状态按下时据此决定要不要停惯性：没在滚就不碰列表，
     *  免得 fling(0) 误报滚动状态、把单点显隐栏弄反。 */
    private BooleanSupplier listFlingingSupplier;
    private final int maxFlingVelocity;

    public void setOnSingleTapListener(Runnable listener) {
        singleTapListener = listener;
    }

    public void setOnPanScrollListener(Runnable listener) {
        panScrollListener = listener;
    }

    public void setOnZoomInteractListener(Runnable listener) {
        zoomInteractListener = listener;
    }

    public void setOnZoomInteractEndListener(Runnable listener) {
        zoomInteractEndListener = listener;
    }

    private void notifyZoomInteract() {
        if (interactNotified) return;
        interactNotified = true;
        if (zoomInteractListener != null) zoomInteractListener.run();
    }

    /** 当前缩放倍数（上层算屏中心页用）。 */
    public float zoomScale() {
        return scale;
    }

    /** 当前纵向平移量（上层算屏中心页用）。 */
    public float zoomTranslateY() {
        return translateY;
    }

    public void setListFlingingSupplier(BooleanSupplier supplier) {
        listFlingingSupplier = supplier;
    }

    private AbsListView listChild() {
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof AbsListView) {
                return (AbsListView) child;
            }
        }
        return null;
    }

    public PinchZoomLayout(Context context) {
        super(context);
        maxFlingVelocity = ViewConfiguration.get(context)
                .getScaledMaximumFlingVelocity();
        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(
                            ScaleGestureDetector detector) {
                        wasPinching = true;
                        notifyZoomInteract();
                        return true;
                    }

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
        // 关掉 quick scale（targetSdk 34 默认开）：双击后第二下不
        // 抬手拖动会被当成单指缩放——向下拖重新放大、向上拖整段
        // 拖死；单点切栏后 300ms 内抢拖也会被误判。关掉后双击
        // 只走下面的 onDoubleTap 还原，同指拖动直接滚列表。
        scaleDetector.setQuickScaleEnabled(false);
        gestureDetector = new GestureDetector(context,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        // 已确认不是双击：单点切换顶/底栏。
                        // 滑动/双指/平移不会走到这里。按下时列表在
                        // 惯性滚动的这一下是抓住惯性，不切栏。
                        if (suppressSingleTap) return true;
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
                            // 第二下不抬手继续拖：与捏回 1 倍同指拖
                            // 一致，直接把拖动量交还列表滚动，
                            // 不用先抬手再拖（quick scale 已关，
                            // 向下拖不会重新放大）。
                            pinchToOneDrag = true;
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
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w == oldw && h == oldh) return;
        // 横竖屏切换（Activity 自己处理 configChanges，不重建）：
        // 旧尺寸下贴边界的平移量在新尺寸下可能越界，留着会露黑边，
        // 且第一次拖动会把陈旧偏移算成交还量让列表跳页。按新尺寸
        // clamp 回边界内，保留缩放倍数，不重置。
        if (isZoomed()) {
            translateX = Math.max(w * (1f - scale),
                    Math.min(0f, translateX));
            translateY = Math.max(h * (1f - scale),
                    Math.min(0f, translateY));
        }
        applyTransform();
    }

    /**
     * 把平移边界外的纵向拖动量交还列表滚动。
     * deltaListPx 为列表坐标：正数向后（内容上移），负数向前。
     * 不足 1 像素的余量累积到下一次，慢拖也不丢量、不卡住。
     */
    private void handOffScroll(float deltaListPx) {
        AbsListView list = listChild();
        if (list == null) return;
        float pending = scrollRemainder + deltaListPx;
        int by = (int) pending;
        scrollRemainder = pending - by;
        if (by == 0) return;
        if (panScrollListener != null) {
            panScrollListener.run();
        }
        list.scrollListBy(by);
    }

    private void recycleVelocityTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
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
            scrollRemainder = 0f;
            pinchToOneDrag = false;
            interactNotified = false;
            wasPinching = false;
            // 按下时列表在惯性滚动：这一下是抓住惯性（放大/未放大
            // 都算），抑制单点切栏。未放大时列表自己收 DOWN 停
            // 惯性，这里只记抑制标记，不碰列表。
            boolean listFlinging = listFlingingSupplier != null
                    && listFlingingSupplier.getAsBoolean();
            suppressSingleTap = listFlinging;
            suppressGestureFeed = listFlinging;
            if (velocityTracker != null) velocityTracker.recycle();
            velocityTracker = VelocityTracker.obtain();
            if (isZoomed() && listFlinging) {
                // 放大贴边界甩手后列表在惯性滚动：按下先抓住停下。
                // 放大状态触摸不下发列表，列表自己收不到 DOWN 停不
                // 下来。fling(0) 把 scroller 速度清零，下一帧 delta
                // 为 0 并报 IDLE，不跳位置。只在真在滚时调用：没在
                // 滚时 fling(0) 会误报 FLING 状态隐栏、弄反单点切换。
                AbsListView list = listChild();
                if (list != null) list.fling(0);
            }
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            pinchToOneDrag = false;
            // 第二根手指落下即捏合开始：立刻记用户已动过/隐栏，
            // 不等缩放量够了才报（页表未补齐时补齐后不能再跳走）。
            wasPinching = true;
            // 捏合手势不是单点：抬指后不许单点确认切栏
            suppressSingleTap = true;
            notifyZoomInteract();
        }
        if (velocityTracker != null) {
            velocityTracker.addMovement(event);
        }
        scaleDetector.onTouchEvent(event);
        if (!suppressGestureFeed) {
            gestureDetector.onTouchEvent(event);
        }
        if (action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_CANCEL) {
            suppressGestureFeed = false;
        }
        if (doubleTapReset) {
            // 双击还原的这一次触摸也自己吃掉，不让它落到页面上
            gestureConsumed = true;
        }
        if (action == MotionEvent.ACTION_POINTER_UP
                && event.getPointerCount() == 2) {
            // 捏合抬起一指、剩一根手指：必须在下面双指拦截之前
            // 处理——此刻 getPointerCount() 仍是 2，进了双指分支
            // 重置就永远执行不到，继续拖会用捏合前的旧 lastX/lastY
            // 算 dx/dy，画面/列表跳一截。剩余手指是 actionIndex
            // 不是的那根；以它当前位置为新的平移起点，清掉速度
            // 记录免得捏合速度误触发松手 fling。
            int remaining = event.getActionIndex() == 0 ? 1 : 0;
            downX = lastX = event.getX(remaining);
            downY = lastY = event.getY(remaining);
            panning = false;
            scrollRemainder = 0f;
            if (velocityTracker != null) velocityTracker.clear();
            gestureConsumed = true;
            // 已缩回 1 倍：同一手指继续拖直接滚列表，不用抬手重拖
            pinchToOneDrag = !isZoomed();
            return true;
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
            if (action == MotionEvent.ACTION_CANCEL) {
                // 双指捏合中被系统取消（下拉通知栏/来电等）：
                // CANCEL 的 pointerCount 仍 >=2，进了这个分支就
                // 到不了下面手势结束处理，进度不会落盘、状态
                // 残留到下一次 DOWN。在这里补齐结束处理。
                if ((panning || wasPinching)
                        && zoomInteractEndListener != null) {
                    zoomInteractEndListener.run();
                }
                gestureConsumed = false;
                panning = false;
                pinchToOneDrag = false;
                wasPinching = false;
                recycleVelocityTracker();
            }
            return true;
        }
        if (gestureConsumed) {
            if (action == MotionEvent.ACTION_MOVE
                    && (isZoomed() || pinchToOneDrag)) {
                if (!panning && (Math.abs(event.getX() - downX) > 4
                        || Math.abs(event.getY() - downY) > 4)) {
                    panning = true;
                    // 平移阈值（4px）小于系统 touch slop：小幅
                    // 平移松手后 GestureDetector 仍会确认单点，
                    // 刚隐的栏会立刻弹回。平移开始即抑制单点。
                    suppressSingleTap = true;
                    // 屏内平移开始：记用户已动过/隐栏（与列表
                    // 滚动口径一致），不等平移到边界交还滚动。
                    notifyZoomInteract();
                    lastX = event.getX();
                    lastY = event.getY();
                } else if (panning) {
                    float dx = event.getX() - lastX;
                    float dy = event.getY() - lastY;
                    lastX = event.getX();
                    lastY = event.getY();
                    if (!isZoomed()) {
                        // 捏合缩回 1 倍后同一手指拖动：列表已收到
                        // CANCEL 接不回这次手势，直接把纵向量交还
                        // 列表滚动（倍数 1，不换算）。
                        if (dy != 0f) handOffScroll(-dy);
                    } else {
                        translateX += dx;
                        // 纵向先平移当前一屏；顶到边界后多余的量
                        // 交还列表滚动，放大状态也能连续读下去。
                        float minY = getHeight() * (1f - scale);
                        float desiredY = translateY + dy;
                        float clampedY = Math.max(minY,
                                Math.min(0f, desiredY));
                        float excess = desiredY - clampedY;
                        translateY = clampedY;
                        applyTransform();
                        if (excess != 0f) {
                            handOffScroll(-excess / scale);
                        }
                    }
                }
            }
            if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && panning
                        && (isZoomed() || pinchToOneDrag)
                        && velocityTracker != null) {
                    // 放大贴着上/下边界松手且有速度：惯性交还列表，
                    // 不在边界时只停平移（与原来一致）。捏合缩回
                    // 1 倍后拖动松手同理，惯性直接交还列表。
                    velocityTracker.computeCurrentVelocity(1000,
                            maxFlingVelocity);
                    // 按抬起这根手指的 id 取速度：捏合抬指时 clear
                    // 过 tracker，无参 getYVelocity 的 active id
                    // 可能已失效，取不到剩余手指的速度。
                    float vy = velocityTracker.getYVelocity(
                            event.getPointerId(0));
                    boolean handOff;
                    if (isZoomed()) {
                        float minY = getHeight() * (1f - scale);
                        boolean atBottom = translateY <= minY + 1f;
                        boolean atTop = translateY >= -1f;
                        handOff = (atBottom && vy < -400f)
                                || (atTop && vy > 400f);
                    } else {
                        handOff = Math.abs(vy) > 400f;
                    }
                    if (handOff) {
                        AbsListView list = listChild();
                        if (list != null) {
                            if (panScrollListener != null) {
                                panScrollListener.run();
                            }
                            list.fling((int) (-vy / scale));
                        }
                    }
                }
                if ((panning || wasPinching)
                        && zoomInteractEndListener != null) {
                    // 捏合/屏内平移结束：列表没滚过就没有 onScroll
                    // 存进度，上层据此按屏上正在看的页落盘。
                    zoomInteractEndListener.run();
                }
                gestureConsumed = false;
                panning = false;
                pinchToOneDrag = false;
                wasPinching = false;
            }
            if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                recycleVelocityTracker();
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_CANCEL) {
            recycleVelocityTracker();
        }
        return super.dispatchTouchEvent(event);
    }
}
