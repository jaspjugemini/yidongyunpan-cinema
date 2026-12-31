package com.musejasp.yunplayer;

import android.app.Activity;
import android.content.ContextWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;

/**
 * 页面控制器基类：漫画/小说不再是独立 Activity，而是宿主 MainActivity
 * 三页平级容器里的一页。setContentView 只替换本页容器内容，
 * finish() 切回视频页，其余 Context 能力委托宿主。
 */
public abstract class PageController extends ContextWrapper {
    protected final MainActivity host;
    protected final FrameLayout container;
    protected boolean initialized = false;

    protected PageController(MainActivity host) {
        super(host);
        this.host = host;
        this.container = new FrameLayout(host);
    }

    public FrameLayout getContainer() {
        return container;
    }

    /** 首次进入该页时初始化（加载书架等）。 */
    public final void ensureInit() {
        if (initialized) return;
        initialized = true;
        onInit();
    }

    protected abstract void onInit();

    /** 当前是否停在书架层（决定横滑切页是否生效）。 */
    public abstract boolean isAtLibrary();

    public boolean isInReader() {
        return false;
    }

    /** 返回键处理，返回 true 表示已消费。 */
    public abstract boolean handleBack();

    public void onHostPause() {
    }

    /** 横竖屏切换（宿主不重建）：页内按新宽度重排的入口。 */
    public void onHostConfigurationChanged() {
    }

    protected final void setContentView(View view) {
        if (view.getParent() instanceof ViewGroup) {
            ((ViewGroup) view.getParent()).removeView(view);
        }
        container.removeAllViews();
        container.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        container.post(host::refreshTabBarVisibility);
    }

    protected final void finish() {
        host.switchToTab(0);
    }

    protected final void runOnUiThread(Runnable action) {
        host.runOnUiThread(action);
    }

    protected final Window getWindow() {
        return host.getWindow();
    }

    protected final void overridePendingTransition(int enter, int exit) {
        // 页内切换无 Activity 转场，忽略
    }
}
