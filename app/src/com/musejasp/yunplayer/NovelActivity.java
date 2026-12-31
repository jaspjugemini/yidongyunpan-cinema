package com.musejasp.yunplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 小说页：选小说文件夹 -> 书架（封面从网盘 splarrow/小说封面取图，
 * 按书名哈希固定分配；找不到/没图时用排版封面，可在封面设置里
 * 手动选封面文件夹）-> 阅读器
 * （智能分章、目录、字号、主题、记住进度）。支持 txt / epub。
 */
public class NovelActivity extends PageController {
    private YunClient client;
    private final ExecutorService ioPool = Executors.newFixedThreadPool(4);
    /** 封面队列：可见区优先、不可见限并发，不与打开小说抢通道。 */
    private final PriorityTasks coverTasks =
            new PriorityTasks(3, 1, "novel-cover");
    private final Set<String> visibleCoverIds =
            ConcurrentHashMap.newKeySet();
    private final Set<String> nearCoverIds = ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, Long> coverFailedAt =
            new ConcurrentHashMap<>();
    /** 同一源图被多本书共用时串行下载，避免并发写同一临时文件花屏。 */
    private final java.util.Map<String, Object> downloadLocks =
            new ConcurrentHashMap<>();
    /** 批量刷新中已强制重拉过的源图（batchId:fileId），整批只拉一次。 */
    private final Set<String> batchSourceForce =
            ConcurrentHashMap.newKeySet();
    /** 强制刷新（单本长按/批量）撞上在途任务时登记补跑：
     *  在途任务可能用旧图库/旧源图，不能吞掉强制刷新；
     *  批量进度也等补跑真正完成才计。同一本书可排多个。 */
    private static class CoverRerun {
        Book book;
        long batchId;
        java.util.function.Consumer<Boolean> onDone;
        long deadlineMs;
    }
    private final java.util.Map<String, List<CoverRerun>>
            coverForceAgain = new ConcurrentHashMap<>();
    /** 补跑等待用单线程调度轮询，不占 ioPool（书架扫描/
     *  图库定位还要用），批量几十本在途也不堆线程。 */
    private final java.util.concurrent.ScheduledExecutorService
            coverRerunScheduler =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        Thread t = new Thread(r, "novel-cover-rerun");
                        t.setDaemon(true);
                        return t;
                    });
    private boolean coverRerunCheckerActive = false; // coverForceAgain 守护
    /** 当前书架/封面图库对应的根 id：备份恢复换根时比对。 */
    private String displayedNovelRootId;
    private String displayedCoverRootId;
    /** 恢复备份时不在书架层：下次回书架按新根重建。 */
    private boolean backupRootPending = false;
    /** 书架扫描代际：换根/恢复备份后旧异步结果作废。 */
    private int libraryLoadToken = 0;
    private TextView librarySubView;
    private Button librarySortBtn;

    private enum Screen { PICK_ROOT, LIBRARY, READER }
    private Screen screen = Screen.LIBRARY;

    // 选根目录
    private final ArrayDeque<String[]> folderStack = new ArrayDeque<>();
    private String browseId = "/";
    private String browsePath = "";
    private List<YunClient.Entry> browseFolders = new ArrayList<>();
    private BaseAdapter browseAdapter;
    private TextView browsePathView;
    private TextView browseStatus;

    // 书架
    private static class Book {
        YunClient.Entry entry;
        String title;
        String folderName;
    }
    private List<Book> books = new ArrayList<>();
    private final List<Book> shownBooks = new ArrayList<>();
    private BaseAdapter libraryAdapter;
    private GridView libraryGrid;
    private View cachedLibraryRoot;
    private boolean pendingLibraryRestore = true;
    private int libraryScrollPos = 0;
    private int libraryScrollOffset = 0;
    private TextView libraryStatus;
    private String query = "";
    private volatile List<YunClient.Entry> coverImages; // null=未加载
    private volatile boolean coverLoading = false;
    private volatile long coverLoadedAt = 0;
    private volatile int coverGeneration = 0;
    private final Object coverStateLock = new Object();
    private boolean coverReloadPending = false; // coverStateLock 守护
    private String coverSourcePath = ""; // 实际命中的封面文件夹路径
    private String coverLoadError = "";
    private EditText searchBox;

    // 阅读器
    private Book currentBook;
    private String fullText = "";
    private List<ChapterSplitter.Chapter> chapters = new ArrayList<>();
    private int chapterIndex = 0;
    // 章节拼接窗口：只渲染 winStart..winEnd 章，滑动时增删，
    // 章节之间不断开，也不把整本书塞进一个 TextView
    private int winStart = 0;
    private int winEnd = -1;
    private List<NovelWindow.Block> winBlocks = new ArrayList<>();
    private boolean windowAdjusting = false;
    /** 手指是否正按在正文上（慢滑拖动）：拖动中窗口增删照旧立即做；
     *  松手后的 smoothScroll/fling 动画期间则延迟到滚动停稳再增删，
     *  否则 Scroller 还按旧绝对 Y 动画，落点会跳掉一整章。 */
    private boolean readerTouching = false;
    private long lastReaderScrollMs = 0;
    private final Runnable deferredExtend = this::maybeExtendWindow;
    private ScrollView readerScroll;
    private View readerTopBar;
    private View readerBottomBar;
    private boolean readerBarsVisible = true;
    private TextView readerText;
    private TextView readerTitle;
    private TextView readerProgress;
    private float fontSize;
    // 朗读悬浮圆球 + 果冻展开卡
    private FrameLayout readerRootView;
    private FrameLayout ballView;
    private TextView ballIcon;
    private BallRingView ballRing;
    private LinearLayout ballCard;
    private TextView ballCardTitle;
    private Button ballPlayBtn;
    private Button ballRewBtn;
    private Button ballFwdBtn;
    private Button ballSpeedBtn;
    private boolean ballActive = false;
    private boolean ballExpanded = false;
    private boolean ballPackMode = false;
    private boolean ballPlaying = false;
    private String ballStatus = "";

    /** 圆球外圈进度环（章内进度）。 */
    static class BallRingView extends View {
        float progress = -1f;
        private final android.graphics.Paint paint =
                new android.graphics.Paint(
                        android.graphics.Paint.ANTI_ALIAS_FLAG);
        BallRingView(android.content.Context ctx) {
            super(ctx);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setColor(Ui.ACCENT);
        }
        @Override protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            if (progress < 0f) return;
            float stroke = Ui.dp(getContext(), 3);
            paint.setStrokeWidth(stroke);
            float inset = stroke / 2f + 1f;
            android.graphics.RectF rect = new android.graphics.RectF(
                    inset, inset, getWidth() - inset, getHeight() - inset);
            paint.setAlpha(70);
            canvas.drawArc(rect, 0, 360, false, paint);
            paint.setAlpha(255);
            canvas.drawArc(rect, -90,
                    360f * Math.max(0f, Math.min(1f, progress)),
                    false, paint);
        }
    }
    private int theme; // 0 深色 1 纸色 2 护眼绿

    private AlertDialog packDialog;
    private String packDialogBookKey;
    private List<AudioPack.Chapter> packDialogChapters = new ArrayList<>();
    private TextView packNowTitle;
    private TextView packTime;
    private Button packPlayBtn;
    private SeekBar packSeek;
    private BaseAdapter packAdapter;
    private boolean packSeekDragging = false;
    private int lastPackUiIndex = -1;
    // 网盘音频自动抓取状态（按 bookKey）
    private final java.util.Map<String, String> cloudStatus =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, String> cloudErrorFull =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> cloudResolving =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, Long> cloudResolvedAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    private TextView packHeaderView;
    private Book packDialogBook;
    private boolean packDialogHadChapters = false;
    private int lastCachedSig = -1;
    private String lastPackErrorShown = "";

    public NovelActivity(MainActivity host) {
        super(host);
    }

    @Override
    public boolean isAtLibrary() {
        return screen == Screen.LIBRARY;
    }

    @Override
    public boolean isInReader() {
        return screen == Screen.READER;
    }

    @Override
    public boolean handleBack() {
        if (screen == Screen.LIBRARY) return false;
        onBackPressed();
        return true;
    }

    /**
     * 横竖切换：正文按新宽度重排后行高全变，按切换前视口顶部
     * 字符偏移锚定恢复，不跳位置（阅读页铺满由容器宽度保证）。
     */
    @Override
    public void onHostConfigurationChanged() {
        if (screen != Screen.READER || readerScroll == null
                || readerText == null) {
            return;
        }
        int offset = topCharOffset();
        if (offset < 0) return;
        readerScroll.post(() -> {
            if (screen == Screen.READER) {
                scrollToCharOffset(offset, -dp(72));
            }
        });
    }

    @Override
    protected void onInit() {
        TtsService.packListener = this::onPackStateUi;
        fontSize = prefs().getFloat("novel_font_size", 18f);
        libraryScrollPos = prefs().getInt("novel_library_scroll_pos", 0);
        libraryScrollOffset = prefs().getInt(
                "novel_library_scroll_offset", 0);
        theme = prefs().getInt("novel_theme", 0);
        displayedNovelRootId = prefs().getString("novel_root_id", null);
        displayedCoverRootId =
                prefs().getString("novel_cover_root_id", null);
        String auth = AuthStore.loadAuthorization(this);
        if (auth == null) {
            toast("还没有连接云盘，先回视频页登录");
            finish();
            return;
        }
        try {
            client = new YunClient(auth);
        } catch (Exception e) {
            toast("授权读取失败：" + e.getMessage());
            finish();
            return;
        }
        migrateCoverSource();
        if (prefs().getString("novel_root_id", null) == null) {
            showPickRoot();
        } else {
            showLibrary();
        }
    }

    /**
     * 备份恢复后调用：已初始化的小说页按恢复出的根目录/排序/
     * 字号/主题/封面根刷新；不在书架层时标记待刷新，回书架
     * 再重建，不把正在看的阅读器顶掉。未初始化直接返回，
     * 首次进入时 onInit 读到的就是恢复后的值。
     */
    public void refreshAfterBackupRestore() {
        if (!initialized || client == null) return;
        fontSize = prefs().getFloat("novel_font_size", 18f);
        theme = prefs().getInt("novel_theme", 0);
        if (screen == Screen.READER && readerRootView != null
                && readerTopBar != null && readerBottomBar != null
                && readerText != null && readerScroll != null) {
            int offset = topCharOffset();
            applyTheme(readerRootView, readerTopBar, readerBottomBar);
            if (offset >= 0) {
                readerScroll.post(() -> {
                    if (screen == Screen.READER) {
                        scrollToCharOffset(offset, -dp(72));
                    }
                });
            }
        }
        String coverRootId =
                prefs().getString("novel_cover_root_id", null);
        if (!java.util.Objects.equals(coverRootId,
                displayedCoverRootId)) {
            displayedCoverRootId = coverRootId;
            // 封面来源换了：旧成品按旧图库分配，必须失效重拉
            resetCovers(null);
        }
        String rootId = prefs().getString("novel_root_id", null);
        if (!java.util.Objects.equals(rootId, displayedNovelRootId)) {
            displayedNovelRootId = rootId;
            libraryLoadToken++;
            // 旧根书单缓存不能冒充新根，扫描完成前也不显示
            prefs().edit().remove("novel_library_cache")
                    .remove("novel_library_cache_root").apply();
            cachedLibraryRoot = null;
            books = new ArrayList<>();
            shownBooks.clear();
            query = "";
            clearLibraryPosition();
            if (screen == Screen.LIBRARY) {
                backupRootPending = false;
                if (rootId == null) showPickRoot();
                else showLibrary();
            } else {
                backupRootPending = true;
            }
            return;
        }
        // 标题/排序按钮不在书架层也先更新，回书架不显示旧值
        if (librarySubView != null) {
            librarySubView.setText("  " + prefs().getString(
                    "novel_root_name", ""));
        }
        String label = sortLabel();
        if (librarySortBtn != null
                && !label.equals(
                        librarySortBtn.getText().toString())) {
            librarySortBtn.setText(label);
            // 排序变了落点回顶部，与手动切排序一致
            clearLibraryPosition();
            if (screen == Screen.LIBRARY && libraryGrid != null) {
                libraryGrid.setSelection(0);
            }
        }
        if (screen == Screen.LIBRARY) {
            // 重套排序并重绑卡片（恢复出的进度标注一并刷新）
            applyFilter();
            ensureCoverImages(true);
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("yunplayer", MODE_PRIVATE);
    }

    /**
     * v94 封面改版迁移：旧封面来自漫画 grok 文件夹，缓存一律失效，
     * 旧的换封面 seed/offset 一并清掉，避免新图库还按旧偏移分配。
     */
    private void migrateCoverSource() {
        if (prefs().getInt("novel_cover_source_version", 0) >= 2) return;
        deleteCoverChildren(coverDir());
        deleteCoverChildren(new File(getFilesDir(), "novel-cover-src"));
        SharedPreferences.Editor editor = prefs().edit()
                .putInt("novel_cover_source_version", 2)
                .remove("novel_cover_seed");
        for (String key : prefs().getAll().keySet()) {
            if (key.startsWith("novel_cover_off_")) editor.remove(key);
        }
        editor.apply();
    }

    /** 封面来源变化后：清成品/源图缓存，重新定位图库并刷新书架。 */
    private void resetCovers(String toastText) {
        synchronized (coverStateLock) {
            coverGeneration++;
            coverImages = null;
            coverLoadedAt = 0;
            coverSourcePath = "";
            coverLoadError = "";
        }
        deleteCoverChildren(coverDir());
        deleteCoverChildren(new File(getFilesDir(), "novel-cover-src"));
        coverFailedAt.clear();
        if (libraryAdapter != null) libraryAdapter.notifyDataSetChanged();
        ensureCoverImages(true);
        if (toastText != null) toast(toastText);
    }

    /**
     * 清封面目录：正在下载/写入的 .tmp 不删（删了在途任务会
     * 写坏/复活），只清超过 10 分钟确认陈旧的临时文件。
     */
    private void deleteCoverChildren(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        long staleBefore = System.currentTimeMillis() - 10L * 60 * 1000;
        for (File f : files) {
            if (f.getName().contains(".tmp")
                    && f.lastModified() > staleBefore) {
                continue;
            }
            f.delete();
        }
    }

    /** 封面设置：看当前来源、手动选文件夹、恢复自动、刷新。 */
    private void showCoverSettings() {
        String manualId = prefs().getString("novel_cover_root_id", null);
        String manualPath = prefs().getString("novel_cover_root_path", "");
        StringBuilder msg = new StringBuilder();
        if (manualId != null) {
            msg.append("当前：手动选定的封面文件夹\n")
                    .append(manualPath.isEmpty() ? manualId : manualPath);
        } else {
            msg.append("当前：自动找网盘 splarrow/小说封面");
            if (!coverSourcePath.isEmpty()) {
                msg.append("\n已定位：").append(coverSourcePath);
            }
        }
        if (coverImages != null) {
            msg.append("\n图库图片：").append(coverImages.size())
                    .append(" 张");
            if (coverImages.isEmpty()) {
                msg.append("（没找到图片时封面用排版占位，"
                        + "把图片放进该文件夹后点刷新封面）");
            }
        } else {
            msg.append("\n图库图片：正在定位…");
        }
        if (!coverLoadError.isEmpty()) {
            msg.append("\n定位失败：").append(coverLoadError);
        }
        msg.append("\n\n封面按书名固定分配，同一本书每次都是同一张。");
        String[] items = manualId != null
                ? new String[]{"刷新损坏/失败的封面", "手动选封面文件夹",
                        "恢复自动（splarrow/小说封面）", "全部封面重新拉取"}
                : new String[]{"刷新损坏/失败的封面",
                        "手动选封面文件夹", "全部封面重新拉取"};
        new AlertDialog.Builder(this)
                .setTitle("小说封面设置")
                .setMessage(msg.toString())
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        refreshBrokenCovers();
                    } else if (which == 1) {
                        showCloudFolderPicker("选择小说封面文件夹",
                                "进入放封面图片的那个文件夹确认，"
                                        + "里面（含一层子文件夹）的图片"
                                        + "会按书名固定分配给各本书。",
                                (id, path) -> {
                                    prefs().edit()
                                            .putString("novel_cover_root_id", id)
                                            .putString("novel_cover_root_path", path)
                                            .apply();
                                    displayedCoverRootId = id;
                                    resetCovers("已记住封面文件夹：" + path);
                                });
                    } else if (manualId != null && which == 2) {
                        prefs().edit()
                                .remove("novel_cover_root_id")
                                .remove("novel_cover_root_path")
                                .apply();
                        displayedCoverRootId = null;
                        resetCovers("已恢复自动找 splarrow/小说封面");
                    } else {
                        resetCovers("封面已刷新，正在重新定位图库");
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
        ensureCoverImages();
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button smallButton(String label) {
        Button b = new Button(this);
        Ui.bounce(b);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(Ui.TEXT);
        b.setBackground(Ui.pillButton(this, false));
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        Ui.pressEffect(b);
        return b;
    }

    private LinearLayout.LayoutParams weightLp(int leftMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.leftMargin = dp(leftMarginDp);
        return lp;
    }

    private LinearLayout pageRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(Ui.pageBackground());
        root.setPadding(dp(14), dp(14), dp(14), dp(8));
        return root;
    }

    /** 底部三页签：视频 | 漫画 | 小说。 */
    private TabBarView tabBarView;

    private View tabBar() {
        tabBarView = new TabBarView(this, 2, this::switchToTab);
        tabBarView.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        return tabBarView;
    }

    private void saveLibraryScroll() {
        if (libraryGrid != null && screen == Screen.LIBRARY) {
            libraryScrollPos = libraryGrid.getFirstVisiblePosition();
            View first = libraryGrid.getChildAt(0);
            libraryScrollOffset = first == null ? 0 : first.getTop();
        }
        prefs().edit()
                .putInt("novel_library_scroll_pos", libraryScrollPos)
                .putInt("novel_library_scroll_offset", libraryScrollOffset)
                .apply();
    }

    private View contentView() {
        ViewGroup content = getWindow().getDecorView()
                .findViewById(android.R.id.content);
        return content != null && content.getChildCount() > 0
                ? content.getChildAt(0) : null;
    }

    private void switchToTab(int tab) {
        host.switchToTab(tab);
    }

    /** 清持久化书架位置（排序/搜索/最近阅读返回时不被旧位置拽回）。 */
    private void clearLibraryPosition() {
        libraryScrollPos = 0;
        libraryScrollOffset = 0;
        pendingLibraryRestore = false;
        prefs().edit()
                .putInt("novel_library_scroll_pos", 0)
                .putInt("novel_library_scroll_offset", 0)
                .apply();
    }

    private float tabSwipeDownX;
    private android.widget.ImageView adjacentSnapshot;
    private int adjacentTab = -1;
    private float tabSwipeDownY;


    // ---------------- 选小说根目录 ----------------
    private void showPickRoot() {
        screen = Screen.PICK_ROOT;
        folderStack.clear();
        browseId = "/";
        browsePath = "";
        LinearLayout root = pageRoot();
        LinearLayout pickTitleRow = new LinearLayout(this);
        pickTitleRow.setOrientation(LinearLayout.HORIZONTAL);
        pickTitleRow.setGravity(Gravity.CENTER_VERTICAL);
        Button pickBack = smallButton("‹ 返回");
        pickBack.setOnClickListener(v -> exitPickRoot());
        pickTitleRow.addView(pickBack);
        TextView pickTitle = text("选择小说文件夹", 22, Ui.TEXT, true);
        pickTitle.setPadding(dp(10), 0, 0, 0);
        pickTitleRow.addView(pickTitle);
        root.addView(pickTitleRow);
        TextView hint = text("进入装小说的那个文件夹，点下面按钮确认。"
                + "里面和子文件夹里的 txt / epub 都会收进书架。",
                13, Ui.MUTED, false);
        hint.setPadding(0, dp(6), 0, dp(10));
        root.addView(hint);
        LinearLayout pathRow = new LinearLayout(this);
        pathRow.setOrientation(LinearLayout.HORIZONTAL);
        pathRow.setGravity(Gravity.CENTER_VERTICAL);
        Button up = smallButton("‹ 上级");
        up.setOnClickListener(v -> {
            if (!folderStack.isEmpty()) {
                String[] parent = folderStack.pop();
                browseId = parent[0];
                browsePath = parent[1];
                loadBrowse();
            } else {
                toast("已经在云盘根目录了");
            }
        });
        pathRow.addView(up);
        browsePathView = text("根目录", 14, Ui.TEXT, true);
        browsePathView.setPadding(dp(10), 0, 0, 0);
        pathRow.addView(browsePathView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(pathRow);
        browseStatus = text("", 13, Ui.MUTED, false);
        browseStatus.setPadding(dp(2), dp(8), dp(2), dp(8));
        root.addView(browseStatus);
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(dp(8));
        browseAdapter = new BaseAdapter() {
            @Override public int getCount() { return browseFolders.size(); }
            @Override public Object getItem(int p) { return p; }
            @Override public long getItemId(int p) { return p; }
            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                YunClient.Entry e = browseFolders.get(position);
                TextView row = text("📁  " + e.name, 15, Ui.TEXT, false);
                row.setBackground(Ui.card(NovelActivity.this));
                row.setPadding(dp(14), dp(14), dp(14), dp(14));
                row.setOnClickListener(v -> {
                    folderStack.push(new String[]{browseId, browsePath});
                    browseId = e.fileId;
                    browsePath = browsePath.isEmpty()
                            ? e.name : browsePath + "/" + e.name;
                    loadBrowse();
                });
                return row;
            }
        };
        list.setAdapter(browseAdapter);
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        Button confirm = smallButton("就用这个文件夹放小说");
        confirm.setBackground(Ui.primaryButton(this));
        confirm.setTextColor(Ui.ON_ACCENT);
        confirm.setTextSize(15);
        confirm.setOnClickListener(v -> {
            if ("/".equals(browseId)) {
                toast("先进入装小说的文件夹再确认");
                return;
            }
            prefs().edit()
                    .putString("novel_root_id", browseId)
                    .putString("novel_root_name", browsePath)
                    // 换根：旧书架缓存与持久化滚动位置一并失效，
                    // 新根扫描完成前/失败时不拿旧根书单冒充
                    .remove("novel_library_cache")
                    .remove("novel_library_cache_root")
                    .putInt("novel_library_scroll_pos", 0)
                    .putInt("novel_library_scroll_offset", 0)
                    .apply();
            displayedNovelRootId = browseId;
            libraryLoadToken++;
            backupRootPending = false;
            cachedLibraryRoot = null;
            books = new ArrayList<>();
            shownBooks.clear();
            query = "";
            libraryScrollPos = 0;
            libraryScrollOffset = 0;
            pendingLibraryRestore = false;
            showLibrary();
        });
        LinearLayout.LayoutParams confirmLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        confirmLp.topMargin = dp(10);
        root.addView(confirm, confirmLp);
        setContentView(root);
        loadBrowse();
    }

    /** 未确认就返回：原根目录不变，回书架（首次未选则回视频页）。 */
    private void exitPickRoot() {
        if (prefs().getString("novel_root_id", null) != null) {
            showLibrary();
        } else {
            finish();
        }
    }

    private void loadBrowse() {
        browsePathView.setText(browsePath.isEmpty() ? "根目录" : browsePath);
        browseStatus.setText("正在读取…");
        browseFolders = new ArrayList<>();
        browseAdapter.notifyDataSetChanged();
        final String folderId = browseId;
        ioPool.execute(() -> {
            try {
                List<YunClient.Entry> folders = new ArrayList<>();
                int novels = 0;
                for (YunClient.Entry e : client.listEntries(folderId)) {
                    if (e.folder) folders.add(e);
                    else if (isNovel(e.name)) novels++;
                }
                Collections.sort(folders,
                        (a, b) -> MangaActivity.naturalCompare(a.name, b.name));
                final int novelCount = novels;
                runOnUiThread(() -> {
                    if (!folderId.equals(browseId)) return;
                    browseFolders = folders;
                    browseAdapter.notifyDataSetChanged();
                    browseStatus.setText("本层 " + folders.size() + " 个文件夹"
                            + (novelCount > 0
                                    ? "，" + novelCount + " 本小说" : ""));
                });
            } catch (Exception e) {
                runOnUiThread(() -> browseStatus.setText(
                        "读取失败：" + e.getMessage()));
            }
        });
    }

    // ---------------- 书架 ----------------
    private void precaptureSnapshot() {
        View root = cachedLibraryRoot;
        if (root == null) return;
        root.postDelayed(() -> {
        }, 700);
    }

    private void showLibrary() {
        Screen prevScreen = screen;
        screen = Screen.LIBRARY;
        if (backupRootPending) {
            // 恢复备份换了根：旧书架视图/数据作废，按新根重建
            backupRootPending = false;
            cachedLibraryRoot = null;
            books = new ArrayList<>();
            shownBooks.clear();
            query = "";
            clearLibraryPosition();
            if (prefs().getString("novel_root_id", null) == null) {
                showPickRoot();
                return;
            }
        }
        if (cachedLibraryRoot != null) {
            if (cachedLibraryRoot.getParent() instanceof ViewGroup) {
                ((ViewGroup) cachedLibraryRoot.getParent())
                        .removeView(cachedLibraryRoot);
            }
            cachedLibraryRoot.setTranslationX(0f);
            setContentView(cachedLibraryRoot);
            // 回书架重新套排序（最近阅读时刚读的书排到最前）
            boolean recentReturn = prevScreen == Screen.READER
                    && "recent".equals(prefs().getString(
                            "novel_sort_mode", "title"));
            if (recentReturn) {
                // 落点与排序一致：回顶部，刚读的书排最前且
                // 看得见，不恢复打开前的旧锚点。顶栏返回与
                // 系统返回都走这里，不再各走各的
                clearLibraryPosition();
            }
            applyFilter();
            if (recentReturn && currentBook != null
                    && !shownBooks.contains(currentBook)
                    && !query.isEmpty()) {
                // 刚读的书被搜索词挡住（如随机打开）：清搜索
                // 让它出现在最前，搜索框文字一并清掉保持一致
                query = "";
                if (searchBox != null
                        && searchBox.getText().length() > 0) {
                    searchBox.setText("");
                } else {
                    applyFilter();
                }
            }
            if (libraryGrid != null) {
                final int pos = recentReturn ? 0 : libraryScrollPos;
                final int off = recentReturn ? 0 : libraryScrollOffset;
                libraryGrid.post(() -> {
                    libraryGrid.setSelectionFromTop(pos, off);
                    if (recentReturn) {
                        libraryGrid.postDelayed(() ->
                                libraryGrid.setSelectionFromTop(0, 0),
                                80);
                    }
                });
            }
            precaptureSnapshot();
            return;
        }
        LinearLayout root = pageRoot();
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text("小说", 26, Ui.TEXT, true));
        TextView sub = text("  " + prefs().getString("novel_root_name", ""),
                12, Ui.MUTED, false);
        librarySubView = sub;
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleRow.addView(sub, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(titleRow);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        actionsLp.topMargin = dp(12);
        root.addView(actions, actionsLp);
        Button random = smallButton("🎲随机");
        random.setOnClickListener(v -> showRandomBook());
        actions.addView(random, weightLp(0));
        Button refresh = smallButton("刷新");
        refresh.setOnClickListener(v -> loadLibrary(false));
        refresh.setOnLongClickListener(v -> {
            toast("全量刷新：逐层重新核对小说文件夹");
            loadLibrary(true);
            return true;
        });
        actions.addView(refresh, weightLp(8));
        Button change = smallButton("换文件夹");
        change.setOnClickListener(v -> showPickRoot());
        actions.addView(change, weightLp(8));
        Button sortBtn = smallButton(sortLabel());
        librarySortBtn = sortBtn;
        sortBtn.setOnClickListener(v -> {
            String[] modes = {"按书名", "最近阅读"};
            int cur = "recent".equals(prefs().getString(
                    "novel_sort_mode", "title")) ? 1 : 0;
            Ui.listDialog(this, "书架排序", modes, cur, which -> {
                prefs().edit().putString("novel_sort_mode",
                        which == 1 ? "recent" : "title").apply();
                sortBtn.setText(sortLabel());
                clearLibraryPosition();
                applyFilter();
                if (libraryGrid != null) libraryGrid.setSelection(0);
            }, null);
        });
        actions.addView(sortBtn, weightLp(8));
        Button coverBtn = smallButton("封面");
        coverBtn.setOnClickListener(v -> showCoverSettings());
        coverBtn.setOnLongClickListener(v -> {
            refreshBrokenCovers();
            return true;
        });
        actions.addView(coverBtn, weightLp(8));
        Button cacheBtn = smallButton("缓存");
        cacheBtn.setOnClickListener(v -> showNovelCacheManager());
        actions.addView(cacheBtn, weightLp(8));

        EditText search = new EditText(this);
        searchBox = search;
        search.setHint("搜索书名");
        search.setHintTextColor(Ui.MUTED);
        search.setTextColor(Ui.TEXT);
        search.setBackground(Ui.inputBackground(this));
        search.setPadding(dp(16), dp(12), dp(16), dp(12));
        search.setTextSize(15);
        search.setSingleLine(true);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s.toString().trim().toLowerCase(Locale.ROOT);
                clearLibraryPosition();
                applyFilter();
                if (libraryGrid != null) libraryGrid.setSelection(0);
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = dp(12);
        root.addView(search, searchLp);

        libraryStatus = text("", 12, Ui.MUTED, false);
        libraryStatus.setPadding(dp(2), dp(8), dp(2), dp(4));
        root.addView(libraryStatus);

        GridView grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(12));
        grid.setVerticalSpacing(dp(16));
        grid.setVerticalScrollBarEnabled(false);
        grid.setPadding(0, dp(4), 0, dp(24));
        grid.setClipToPadding(false);
        libraryAdapter = new BaseAdapter() {
            @Override public int getCount() { return shownBooks.size(); }
            @Override public Object getItem(int p) { return p; }
            @Override public long getItemId(int p) { return p; }
            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                return bookCard(shownBooks.get(position));
            }
        };
        grid.setAdapter(libraryAdapter);
        libraryGrid = grid;
        grid.setOnScrollListener(new android.widget.AbsListView
                .OnScrollListener() {
            @Override
            public void onScrollStateChanged(
                    android.widget.AbsListView view, int state) { }
            @Override
            public void onScroll(android.widget.AbsListView view,
                    int first, int visibleCount, int total) {
                visibleCoverIds.clear();
                nearCoverIds.clear();
                int last = first + visibleCount - 1;
                for (int i = Math.max(0, first);
                        i <= Math.min(last, shownBooks.size() - 1); i++) {
                    visibleCoverIds.add(shownBooks.get(i).entry.fileId);
                }
                for (int i = Math.max(0, first - 12);
                        i <= Math.min(last + 12,
                                shownBooks.size() - 1); i++) {
                    String id = shownBooks.get(i).entry.fileId;
                    if (!visibleCoverIds.contains(id)) {
                        nearCoverIds.add(id);
                    }
                }
            }
        });
        grid.setOnItemClickListener((p, v, position, id) -> {
            libraryScrollPos = grid.getFirstVisiblePosition();
            View first = grid.getChildAt(0);
            libraryScrollOffset = first == null ? 0 : first.getTop();
            saveLibraryScroll();
            openBook(shownBooks.get(position));
        });
        grid.setOnItemLongClickListener((p, v, position, id) -> {
            Book book = shownBooks.get(position);
            int packCount = unifiedChapters(book).size();
            new AlertDialog.Builder(this)
                    .setTitle(book.title)
                    .setItems(new String[]{"清除阅读进度",
                            packCount > 0
                                    ? "🎧 音频章节（"
                                            + packCount + " 章）"
                                    : "🎧 音频章节（网盘）",
                            "刷新这本的封面"},
                            (d, which) -> {
                        if (which == 2) {
                            refreshOneCover(book);
                        } else if (which == 1) {
                            showAudioPackDialog(book);
                        } else {
                            prefs().edit().remove(progressKey(book)).apply();
                            libraryAdapter.notifyDataSetChanged();
                            toast("阅读进度已清除");
                        }
                    })
                    .show();
            return true;
        });
        root.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        cachedLibraryRoot = root;
        setContentView(root);
        precaptureSnapshot();
        if (!books.isEmpty()) {
            applyFilter();
            libraryStatus.setText("共 " + books.size()
                    + " 本，点封面开始看");
            ensureCoverImages();
        } else {
            loadLibrary();
        }
    }

    private View bookCard(Book book) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.card(this));
        card.setPadding(dp(6), dp(6), dp(6), dp(8));
        FrameLayout coverFrame = new FrameLayout(this);
        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackground(Ui.rounded(Ui.CARD_LIGHT, 10, this));
        int width = (getResources().getDisplayMetrics().widthPixels
                - dp(14 * 2 + 12 * 2)) / 3;
        int height = (int) (width * 1.4f);
        coverFrame.addView(cover, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height));
        // 书名压在封面底部，图当底图也能认出是哪本
        TextView titleOnCover = text(book.title, 12, Color.WHITE, true);
        titleOnCover.setMaxLines(3);
        titleOnCover.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleOnCover.setBackgroundColor(Color.parseColor("#99000000"));
        titleOnCover.setPadding(dp(6), dp(4), dp(6), dp(4));
        FrameLayout.LayoutParams titleLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        coverFrame.addView(titleOnCover, titleLp);
        card.addView(coverFrame);
        // 底部行固定预留一行，保证卡片等高
        String progress = progressLabel(book);
        boolean hasProgress = !progress.isEmpty();
        TextView p = text(hasProgress ? progress : book.folderName, 11,
                hasProgress ? Ui.ACCENT : Ui.MUTED, false);
        p.setSingleLine(true);
        p.setEllipsize(android.text.TextUtils.TruncateAt.END);
        p.setPadding(dp(2), dp(4), dp(2), 0);
        card.addView(p);
        loadCover(book, cover);
        Ui.fadeSlideIn(card, 0);
        return card;
    }

    /** 随机来一部（小说）：优先无阅读进度的，没有未读再全库抽。 */
    private void showRandomBook() {
        List<Book> unread = new ArrayList<>();
        for (Book book : books) {
            if (savedProgress(book) == null) unread.add(book);
        }
        boolean preferUnread = !unread.isEmpty();
        List<Book> pool = preferUnread ? unread : books;
        List<RandomPicker.Candidate> candidates = new ArrayList<>();
        for (Book b : pool) {
            final Book book = b;
            String progress = progressLabel(book);
            candidates.add(new RandomPicker.Candidate(
                    book.entry.fileId, book.title,
                    (progress.isEmpty() ? "未读" : progress)
                            + (book.folderName == null
                                    || book.folderName.isEmpty()
                                    ? "" : " · " + book.folderName),
                    cover -> loadCover(book, cover),
                    () -> openBook(book)));
        }
        RandomPicker.show(this, "🎲 随机来一部", "random_last_novel",
                preferUnread
                        ? "未读优先 · 共 " + unread.size() + " 本未读"
                        : "都读过了，从全库 " + pool.size() + " 本里抽",
                candidates);
    }

    private void loadLibrary() {
        loadLibrary(false);
    }

    /**
     * 增量核对：本地书架秒开，后台逐层核对，指纹未变的文件夹跳过深入；
     * 删除/改名在被列到的层级反映。任一层失败保留旧书架绝不清空；
     * 增量结果为空但本地原有书时自动全量复核确认。长按刷新全量。
     */
    private void loadLibrary(boolean forceFull) {
        final int token = ++libraryLoadToken;
        final String rootId = prefs().getString("novel_root_id", "/");
        try {
            String cached = prefs().getString("novel_library_cache", "");
            // 缓存必须属于当前根：换根/恢复备份前的旧书单不装
            // （旧版缓存没有根标记，升级后第一次靠扫描重建）
            if (cached != null && !cached.isEmpty() && books.isEmpty()
                    && rootId.equals(prefs().getString(
                            "novel_library_cache_root", null))) {
                org.json.JSONArray arr = new org.json.JSONArray(cached);
                List<Book> cachedBooks = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.getJSONObject(i);
                    Book book = new Book();
                    book.entry = new YunClient.Entry();
                    book.entry.fileId = o.optString("fileId");
                    book.entry.name = o.optString("name");
                    book.entry.size = o.optLong("size");
                    book.title = stripExtension(book.entry.name);
                    book.folderName = o.optString("folderName");
                    cachedBooks.add(book);
                }
                books = cachedBooks;
                applyFilter();
            }
        } catch (Exception ignored) {
        }
        libraryStatus.setText(forceFull ? "正在全量扫描小说…"
                : "正在增量核对小说…");
        final boolean hadBooks = !books.isEmpty();
        ioPool.execute(() -> {
            try {
                ScanCache.Store oldStore = ScanCache.load(this, "novel");
                ScanCache.Store newStore = new ScanCache.Store();
                int[] skipped = {0};
                List<Book> scanned = new ArrayList<>();
                scanNovelsIncremental(rootId, "", 0, null, oldStore,
                        newStore, forceFull, skipped,
                        new java.util.HashSet<>(), scanned);
                if (scanned.isEmpty() && hadBooks && !forceFull) {
                    ScanCache.Store fullStore = new ScanCache.Store();
                    List<Book> full = new ArrayList<>();
                    scanNovelsIncremental(rootId, "", 0, null, oldStore,
                            fullStore, true, skipped,
                            new java.util.HashSet<>(), full);
                    scanned = full;
                    newStore = fullStore;
                }
                ScanCache.save(this, "novel", newStore);
                final int skippedCount = skipped[0];
                List<Book> found = new ArrayList<>();
                Set<String> seen = new java.util.HashSet<>();
                for (Book book : scanned) {
                    String key = book.entry.fileId + "|"
                            + book.title + "|" + book.entry.size;
                    String titleKey = "t|" + book.title.toLowerCase(
                            Locale.ROOT) + "|" + book.entry.size;
                    if (seen.add(key) && seen.add(titleKey)) {
                        found.add(book);
                    }
                }
                Collections.sort(found, (a, b) ->
                        MangaActivity.naturalCompare(a.title, b.title));
                if (token != libraryLoadToken) return;
                try {
                    org.json.JSONArray arr = new org.json.JSONArray();
                    for (Book book : found) {
                        org.json.JSONObject o = new org.json.JSONObject();
                        o.put("fileId", book.entry.fileId);
                        o.put("name", book.entry.name);
                        o.put("size", book.entry.size);
                        o.put("folderName",
                                book.folderName == null ? "" : book.folderName);
                        arr.put(o);
                    }
                    prefs().edit().putString("novel_library_cache",
                            arr.toString())
                            .putString("novel_library_cache_root", rootId)
                            .apply();
                } catch (Exception ignored) {
                }
                runOnUiThread(() -> {
                    if (token != libraryLoadToken) return;
                    boolean same = books.size() == found.size();
                    if (same) {
                        for (int i = 0; i < books.size(); i++) {
                            Book old = books.get(i);
                            Book now = found.get(i);
                            if (!old.entry.fileId.equals(now.entry.fileId)
                                    || !old.entry.name.equals(now.entry.name)
                                    || old.entry.size != now.entry.size) {
                                same = false;
                                break;
                            }
                        }
                    }
                    int pos = libraryGrid == null ? 0
                            : libraryGrid.getFirstVisiblePosition();
                    View firstChild = libraryGrid == null ? null
                            : libraryGrid.getChildAt(0);
                    int offset = firstChild == null ? 0 : firstChild.getTop();
                    books = found;
                    if (!same) {
                        applyFilter();
                        if (libraryGrid != null && pos > 0) {
                            libraryGrid.post(() ->
                                    libraryGrid.setSelectionFromTop(
                                            Math.min(pos, Math.max(0,
                                                    shownBooks.size() - 1)),
                                            offset));
                        }
                    }
                    libraryStatus.setText(found.isEmpty()
                            ? "没找到 txt / epub，点「换文件夹」确认位置"
                            : "共 " + found.size() + " 本"
                                    + (skippedCount > 0
                                            ? "（增量核对，跳过 "
                                                    + skippedCount
                                                    + " 个未变化文件夹，"
                                                    + "长按刷新可全量）"
                                            : "")
                                    + "，点封面开始看");
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (token != libraryLoadToken) return;
                    libraryStatus.setText(books.isEmpty()
                            ? "扫描失败：" + e.getMessage()
                                    + "（点刷新重试）"
                            : "网络不通，显示的是上次的书架"
                                    + "（点刷新重试）");
                });
            }
        });
        ensureCoverImages();
    }

    /**
     * 增量扫描小说（3 层内）：根目录永远列，子文件夹指纹未变跳过深入
     * 复用快照；分页重叠由 listEntries 按 fileId 去重，文件夹再按
     * fileId 防重复进入。任一层列目录失败抛异常，调用方保留旧书架。
     */
    private void scanNovelsIncremental(String folderId, String folderName,
            int depth, YunClient.Entry entryInfo,
            ScanCache.Store oldStore, ScanCache.Store newStore,
            boolean forceFull, int[] skipped, Set<String> visited,
            List<Book> out) throws Exception {
        if (depth > 3 || out.size() > 2000) return;
        if (!visited.add(folderId)) return;
        ScanCache.Snap snap = oldStore.get(folderId);
        if (!forceFull && entryInfo != null
                && ScanCache.fingerprintMatches(snap, entryInfo.name,
                        entryInfo.updatedAt, entryInfo.size,
                        "novel", depth)) {
            skipped[0]++;
            newStore.put(snap);
            for (int i = 0; i < snap.items.length(); i++) {
                org.json.JSONObject o = snap.items.getJSONObject(i);
                Book book = new Book();
                book.entry = new YunClient.Entry();
                book.entry.fileId = o.optString("fileId");
                book.entry.name = o.optString("name");
                book.entry.size = o.optLong("size");
                book.entry.updatedAt = o.optString("updatedAt");
                book.title = stripExtension(book.entry.name);
                book.folderName = folderName;
                if (!book.entry.fileId.isEmpty()) out.add(book);
            }
            for (YunClient.Entry sub : snap.subs) {
                scanNovelsIncremental(sub.fileId, sub.name, depth + 1,
                        sub, oldStore, newStore, forceFull, skipped,
                        visited, out);
            }
            return;
        }
        List<YunClient.Entry> entries = client.listEntries(folderId);
        ScanCache.Snap fresh = new ScanCache.Snap();
        fresh.folderId = folderId;
        fresh.name = entryInfo == null ? folderName : entryInfo.name;
        fresh.updatedAt = entryInfo == null || entryInfo.updatedAt == null
                ? "" : entryInfo.updatedAt;
        fresh.size = entryInfo == null ? 0 : entryInfo.size;
        fresh.mode = "novel";
        fresh.depth = depth;
        fresh.childCount = entries.size();
        fresh.childHash = ScanCache.childHash(entries);
        fresh.listedAt = System.currentTimeMillis();
        List<YunClient.Entry> subs = new ArrayList<>();
        for (YunClient.Entry e : entries) {
            if (e.folder) {
                fresh.subs.add(e);
                subs.add(e);
            } else if (isNovel(e.name)) {
                Book book = new Book();
                book.entry = e;
                book.title = stripExtension(e.name);
                book.folderName = folderName;
                out.add(book);
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("fileId", e.fileId);
                o.put("name", e.name);
                o.put("size", e.size);
                o.put("updatedAt",
                        e.updatedAt == null ? "" : e.updatedAt);
                fresh.items.put(o);
            }
        }
        newStore.put(fresh);
        for (YunClient.Entry sub : subs) {
            scanNovelsIncremental(sub.fileId, sub.name, depth + 1, sub,
                    oldStore, newStore, forceFull, skipped, visited, out);
        }
    }

    private String sortLabel() {
        return "recent".equals(prefs().getString(
                "novel_sort_mode", "title")) ? "最近阅读" : "按书名";
    }

    /** 上次阅读时间（进度记录第 4 段），未读为 0。 */
    private long lastReadAt(Book book) {
        String[] saved = savedProgress(book);
        if (saved == null || saved.length < 4) return 0L;
        try {
            return Long.parseLong(saved[3]);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private void applyFilter() {
        shownBooks.clear();
        for (Book book : books) {
            if (query.isEmpty()
                    || book.title.toLowerCase(Locale.ROOT).contains(query)) {
                shownBooks.add(book);
            }
        }
        if ("recent".equals(prefs().getString(
                "novel_sort_mode", "title"))) {
            // 最近阅读倒序，未读（0）排后；同时间按书名自然序稳定
            Collections.sort(shownBooks, (a, b) -> {
                long ta = lastReadAt(a);
                long tb = lastReadAt(b);
                if (ta != tb) return Long.compare(tb, ta);
                return MangaActivity.naturalCompare(a.title, b.title);
            });
        } else {
            Collections.sort(shownBooks, (a, b) ->
                    MangaActivity.naturalCompare(a.title, b.title));
        }
        if (libraryAdapter != null) libraryAdapter.notifyDataSetChanged();
        if (pendingLibraryRestore && libraryGrid != null
                && !shownBooks.isEmpty()) {
            pendingLibraryRestore = false;
            final int targetPos = Math.min(libraryScrollPos,
                    shownBooks.size() - 1);
            final int targetOffset = libraryScrollOffset;
            libraryGrid.post(() -> {
                libraryGrid.setSelectionFromTop(targetPos, targetOffset);
                libraryGrid.postDelayed(() ->
                        libraryGrid.setSelectionFromTop(targetPos,
                                targetOffset), 80);
            });
        }
    }

    // ---------------- 封面：splarrow/小说封面 ----------------
    /**
     * 定位封面图库：手动选定的文件夹优先；否则自动找
     * splarrow/小说封面（再兜底根目录 小说封面）。
     * 找不到/没图时 coverImages 为空，封面走排版占位，
     * 用户可在书架「封面」设置里手动选文件夹。
     */
    private void ensureCoverImages() {
        ensureCoverImages(false);
    }

    /**
     * 定位封面图库。失败/为空不永久缓存：空结果 60 秒后自动
     * 重试，成功结果 30 分钟后过期重定位（新加的图片能被
     * 发现）；force（长按单本刷新/刷新损坏封面）立即重新
     * 定位，正在加载时排队再加载一次，不吃旧列表。
     * 加载完成（哪怕等超时后才完成）通知可见卡片重绑。
     */
    private void ensureCoverImages(boolean force) {
        final int generation;
        synchronized (coverStateLock) {
            if (client == null) {
                if (coverImages == null) {
                    coverImages = new ArrayList<>();
                    coverLoadedAt = System.currentTimeMillis();
                }
                return;
            }
            if (coverLoading) {
                if (force) coverReloadPending = true;
                return;
            }
            if (!force && coverImages != null) {
                long age = System.currentTimeMillis() - coverLoadedAt;
                if (!coverImages.isEmpty() && age < 30L * 60 * 1000) {
                    return;
                }
                if (coverImages.isEmpty() && age < 60L * 1000) {
                    return;
                }
            }
            coverLoading = true;
            generation = coverGeneration;
        }
        ioPool.execute(() -> loadCoverImagesOnce(generation));
    }

    private void loadCoverImagesOnce(int generation) {
        List<YunClient.Entry> images = new ArrayList<>();
        String foundPath = "";
        String error = "";
        try {
            String manualId = prefs().getString(
                    "novel_cover_root_id", null);
            if (manualId != null) {
                collectImages(manualId, 1, images);
                foundPath = prefs().getString(
                        "novel_cover_root_path", "");
            } else {
                YunClient.Entry dir = findCoverDirAuto();
                if (dir != null) {
                    collectImages(dir.fileId, 1, images);
                    foundPath = coverSourcePath;
                }
            }
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
            images = new ArrayList<>();
        }
        Collections.sort(images,
                (a, b) -> MangaActivity.naturalCompare(a.name, b.name));
        boolean again;
        int nextGeneration;
        synchronized (coverStateLock) {
            if (generation == coverGeneration) {
                coverSourcePath = foundPath;
                coverLoadError = error;
                coverImages = images;
                coverLoadedAt = System.currentTimeMillis();
            }
            // 来源已切换的旧结果丢弃；排队中的重定位照常再跑
            again = coverReloadPending;
            coverReloadPending = false;
            coverLoading = again;
            nextGeneration = coverGeneration;
        }
        // 图库就绪后可见卡片重绑：之前等超时/图库为空时
        // 停在排版封面的卡片现在能拿到真封面
        runOnUiThread(this::rebindVisibleCovers);
        if (again) {
            ioPool.execute(() -> loadCoverImagesOnce(nextGeneration));
        }
    }

    private void rebindVisibleCovers() {
        if (libraryGrid == null) return;
        for (Book book : shownBooks) {
            ImageView cover = findVisibleCover(book.entry.fileId);
            if (cover == null) continue;
            // 已有在途任务的卡片等任务完成时回填，不重复提交
            if (coverTasks.isActive("ncover:" + book.entry.fileId)) {
                continue;
            }
            loadCover(book, cover, false);
        }
    }

    /** 自动定位：根目录 -> splarrow -> 小说封面；兜底根目录小说封面。 */
    private YunClient.Entry findCoverDirAuto() throws Exception {
        YunClient.Entry splarrow = null;
        YunClient.Entry rootCover = null;
        for (YunClient.Entry e : client.listEntries("/")) {
            if (!e.folder) continue;
            if (e.name.equalsIgnoreCase("splarrow")) splarrow = e;
            else if (e.name.equals("小说封面")) rootCover = e;
        }
        if (splarrow != null) {
            for (YunClient.Entry e : client.listEntries(splarrow.fileId)) {
                if (e.folder && e.name.equals("小说封面")) {
                    coverSourcePath = splarrow.name + "/小说封面";
                    return e;
                }
            }
        }
        if (rootCover != null) coverSourcePath = "小说封面";
        return rootCover;
    }

    private void collectImages(String folderId, int depth,
                               List<YunClient.Entry> out) throws Exception {
        if (depth < 0 || out.size() > 500) return;
        for (YunClient.Entry e : client.listEntries(folderId)) {
            if (e.folder) collectImages(e.fileId, depth - 1, out);
            else if (MangaActivity.isImage(e.name)) out.add(e);
        }
    }

    private void loadCover(Book book, ImageView cover) {
        loadCover(book, cover, false);
    }

    private void loadCover(Book book, ImageView cover, boolean force) {
        cover.setTag(book.entry.fileId);
        File coverFile = new File(coverDir(),
                MangaActivity.sha1(book.entry.fileId) + ".jpg");
        Bitmap existing = coverFile.exists()
                ? decodeValidCover(coverFile) : null;
        if (existing != null) {
            // 强制刷新时也先保留能看的旧封面，新封面成功
            // 才替换，失败不先换排版封面
            cover.setImageBitmap(existing);
            if (!force) return;
        } else {
            if (coverFile.exists()) coverFile.delete();
            cover.setImageBitmap(typographicCover(book.title));
        }
        enqueueCover(book, cover, force, 0, null);
    }

    /**
     * 封面生成任务（可见卡片与批量后台共用）。
     * force 时清失败退避并重新定位图库，手动重试不被退避挡住；
     * batchId>0 时同一源图在整批里只强制重拉一次。
     * 完成时按 fileId 找当前可见卡片回填：下载中滚走再滚回
     * 的新卡片也能更新（同 key 去重时旧回调不丢新卡片）。
     */
    private boolean enqueueCover(Book book, ImageView cover,
                                 boolean force, long batchId,
                                 java.util.function.Consumer<Boolean>
                                         onDone) {
        if (force) {
            coverFailedAt.remove(book.entry.fileId);
            if (batchId == 0) ensureCoverImages(true);
        }
        // 失败退避 10 分钟，滚动反复经过不重试（手动刷新可绕过）
        Long failedAt = coverFailedAt.get(book.entry.fileId);
        if (!force && failedAt != null
                && System.currentTimeMillis() - failedAt
                        < 10L * 60 * 1000) {
            if (onDone != null) onDone.accept(false);
            return false;
        }
        if (cover != null) visibleCoverIds.add(book.entry.fileId);
        final int generation = coverGeneration;
        boolean submitted = coverTasks.submit(
                "ncover:" + book.entry.fileId,
                () -> visibleCoverIds.contains(book.entry.fileId) ? 0
                        : nearCoverIds.contains(book.entry.fileId)
                                ? 1 : 2,
                () -> {
            boolean ok = false;
            boolean galleryIssue = false;
            try {
                if (!ensureCoverImagesSync()) {
                    // 图库还在加载：不记失败，加载完成会重绑
                    // 可见卡片再试
                    galleryIssue = true;
                    return;
                }
                List<YunClient.Entry> images = coverImages;
                if (images == null || images.isEmpty()) {
                    // 图库没定位到/为空：不记单本失败退避，
                    // 图库恢复后立刻能加载
                    galleryIssue = true;
                    return;
                }
                int index = Math.floorMod(book.title.hashCode(),
                        images.size());
                YunClient.Entry image = images.get(index);
                boolean forceSource = force && (batchId == 0
                        || batchSourceForce.add(batchId + ":"
                                + image.fileId));
                Bitmap bitmap = null;
                // 共用源图：下载/解码/删坏图全程同一把锁，
                // 强制刷新与别的书的下载替换互斥，
                // 不竞态删掉刚下好的新文件
                Object lock = downloadLocks.computeIfAbsent(
                        new File(getFilesDir(), "novel-cover-src")
                                .getPath() + "/" + image.fileId,
                        k -> new Object());
                synchronized (lock) {
                    for (int attempt = 0; attempt < 2
                            && bitmap == null; attempt++) {
                        File imageFile = downloadFile(image.fileId,
                                new File(getFilesDir(),
                                        "novel-cover-src"),
                                attempt > 0 || forceSource);
                        if (!isCompleteImage(imageFile)) {
                            imageFile.delete();
                            continue;
                        }
                        bitmap = decodeSampled(imageFile, 360);
                        if (bitmap == null) imageFile.delete();
                    }
                }
                if (bitmap == null) return;
                if (generation != coverGeneration) {
                    // 封面来源已切换，旧任务结果作废不落盘
                    galleryIssue = true;
                    return;
                }
                File coverFile = new File(coverDir(),
                        MangaActivity.sha1(book.entry.fileId) + ".jpg");
                writeCoverAtomic(coverFile, bitmap);
                ok = true;
                Bitmap coverBitmap = bitmap;
                runOnUiThread(() -> {
                    ImageView current =
                            findVisibleCover(book.entry.fileId);
                    if (current != null) {
                        current.setImageBitmap(coverBitmap);
                    } else if (cover != null && book.entry.fileId
                            .equals(cover.getTag())) {
                        cover.setImageBitmap(coverBitmap);
                    }
                });
            } catch (Exception ignored) {
            } finally {
                if (ok || galleryIssue) {
                    coverFailedAt.remove(book.entry.fileId);
                } else {
                    coverFailedAt.put(book.entry.fileId,
                            System.currentTimeMillis());
                }
                if (onDone != null) onDone.accept(ok);
            }
        });
        if (!submitted) {
            // 同 key 已在途：完成时按 fileId 回填当前可见卡片；
            // 强制刷新（单本/批量都一样）不能被在途的普通任务
            // 吞掉——在途任务可能用旧图库/旧源图——登记补跑，
            // 等在途结束再强制重拉一次；批量进度只在补跑真正
            // 完成时计，不提前报完成
            coverTasks.boost("ncover:" + book.entry.fileId);
            if (force) {
                registerCoverRerun(book, batchId, onDone);
            } else if (onDone != null) {
                onDone.accept(false);
            }
        } else if (force && batchId == 0) {
            // 单本手动刷新即时优先，不排在批量后台任务后面
            coverTasks.boost("ncover:" + book.entry.fileId);
        }
        return submitted;
    }

    /**
     * 登记一次强制刷新补跑：等同 key 在途任务结束（最多等
     * 20 秒，超时就尝试提交、仍撞上则重新登记）后重新
     * enqueueCover(force)。单本长按与批量刷新可同时登记，
     * 互不吞掉对方的回调；批量进度等补跑完成才计。
     */
    private void registerCoverRerun(Book book, long batchId,
            java.util.function.Consumer<Boolean> onDone) {
        CoverRerun rerun = new CoverRerun();
        rerun.book = book;
        rerun.batchId = batchId;
        rerun.onDone = onDone;
        rerun.deadlineMs = System.currentTimeMillis() + 20000;
        synchronized (coverForceAgain) {
            coverForceAgain.computeIfAbsent(book.entry.fileId,
                    k -> new ArrayList<>()).add(rerun);
            if (!coverRerunCheckerActive) {
                coverRerunCheckerActive = true;
                coverRerunScheduler.schedule(this::checkCoverReruns,
                        500, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
    }

    /** 轮询补跑登记表：在途已结束（或等超时）的拿出来提交。 */
    private void checkCoverReruns() {
        List<CoverRerun> ready = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (coverForceAgain) {
            java.util.Iterator<java.util.Map.Entry<String,
                    List<CoverRerun>>> it =
                    coverForceAgain.entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<String, List<CoverRerun>> e =
                        it.next();
                boolean active = coverTasks.isActive(
                        "ncover:" + e.getKey());
                java.util.Iterator<CoverRerun> rit =
                        e.getValue().iterator();
                while (rit.hasNext()) {
                    CoverRerun r = rit.next();
                    if (!active || now >= r.deadlineMs) {
                        ready.add(r);
                        rit.remove();
                    }
                }
                if (e.getValue().isEmpty()) it.remove();
            }
            if (coverForceAgain.isEmpty()) {
                coverRerunCheckerActive = false;
            } else {
                coverRerunScheduler.schedule(this::checkCoverReruns,
                        500, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
        for (CoverRerun r : ready) {
            enqueueCover(r.book, null, true, r.batchId, r.onDone);
        }
    }

    /** 成品封面校验：JPEG 尾标完整且能解码，才算可用。 */
    private Bitmap decodeValidCover(File file) {
        if (!isCompleteImage(file)) return null;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath());
        return bitmap != null && bitmap.getWidth() > 0
                && bitmap.getHeight() > 0 ? bitmap : null;
    }

    /**
     * 图片完整性：按格式查尾标/声明长度，截断传输的图
     * （解码出半张黑图/花屏）在这里拦下，不进缓存。
     */
    static boolean isCompleteImage(File file) {
        try {
            long len = file.length();
            if (len < 32) return false;
            byte[] head = new byte[16];
            byte[] tail = new byte[16];
            try (FileInputStream in = new FileInputStream(file)) {
                if (in.read(head) < 16) return false;
                if (in.skip(len - 32) < len - 32) return false;
                if (in.read(tail) < 16) return false;
            }
            // JPEG: FF D8 ... FF D9
            if ((head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8) {
                return (tail[14] & 0xFF) == 0xFF
                        && (tail[15] & 0xFF) == 0xD9;
            }
            // PNG: 签名 + 尾部 IEND
            if ((head[0] & 0xFF) == 0x89 && head[1] == 'P'
                    && head[2] == 'N' && head[3] == 'G') {
                String t = new String(tail, StandardCharsets.ISO_8859_1);
                return t.contains("IEND");
            }
            // GIF: 头 GIF8，尾 0x3B
            if (head[0] == 'G' && head[1] == 'I' && head[2] == 'F') {
                return tail[15] == 0x3B;
            }
            // WebP: RIFF 声明长度 == 文件长-8
            if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F'
                    && head[3] == 'F' && head[8] == 'W' && head[9] == 'E') {
                long declared = (head[4] & 0xFFL)
                        | ((head[5] & 0xFFL) << 8)
                        | ((head[6] & 0xFFL) << 16)
                        | ((head[7] & 0xFFL) << 24);
                return declared + 8 == len;
            }
            // BMP: 头部声明长度
            if (head[0] == 'B' && head[1] == 'M') {
                long declared = (head[2] & 0xFFL)
                        | ((head[3] & 0xFFL) << 8)
                        | ((head[4] & 0xFFL) << 16)
                        | ((head[5] & 0xFFL) << 24);
                return declared == len;
            }
            // 未知格式：至少能解出尺寸
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), bounds);
            return bounds.outWidth > 0 && bounds.outHeight > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 封面先写临时文件校验，再原子改名，写一半被杀不留坏图。 */
    private void writeCoverAtomic(File coverFile, Bitmap bitmap)
            throws Exception {
        File tmp = new File(coverFile.getParentFile(),
                coverFile.getName() + ".tmp"
                        + Thread.currentThread().getId()
                        + "-" + System.nanoTime());
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)) {
                throw new Exception("封面编码失败");
            }
            out.flush();
        }
        if (!isCompleteImage(tmp)) {
            tmp.delete();
            throw new Exception("封面写入不完整");
        }
        if (coverFile.exists()) coverFile.delete();
        if (!tmp.renameTo(coverFile)) {
            tmp.delete();
            throw new Exception("封面保存失败");
        }
    }

    /**
     * 长按单本刷新封面：重新定位图库、清失败退避，
     * 旧封面保留到新封面成功才替换；不在可见区也后台刷新。
     */
    private void refreshOneCover(Book book) {
        coverFailedAt.remove(book.entry.fileId);
        ImageView cover = findVisibleCover(book.entry.fileId);
        if (cover != null) {
            loadCover(book, cover, true);
            toast("正在刷新这本的封面…");
        } else {
            enqueueCover(book, null, true, 0, null);
            toast("正在后台刷新这本的封面");
        }
    }

    /**
     * 刷新损坏/失败的封面：重新定位图库（新加图片能被发现），
     * 清校验不过的成品/源图（在途 .tmp 不删），然后全部书
     * 后台分批重拉——包括非可见区完整性校验通过但可能花屏
     * 的成品。可见区优先、其余低优先级限并发，进度显示在
     * 书架状态行，不阻塞操作；单本长按仍即时刷新。
     */
    private void refreshBrokenCovers() {
        toast("正在检查封面…");
        ensureCoverImages(true);
        ioPool.execute(() -> {
            // 等图库重定位完成再排队，免得整批吃旧列表
            boolean galleryReady = ensureCoverImagesSync();
            List<YunClient.Entry> gallery = coverImages;
            if (!galleryReady) {
                // 图库定位超时：整批根本没刷新，不能报完成，
                // 也不删任何已有封面文件
                runOnUiThread(() -> {
                    if (libraryStatus != null) {
                        libraryStatus.setText("封面图库定位超时，"
                                + "这次没有刷新封面（旧封面保留），"
                                + "稍后再点刷新");
                    }
                    toast("封面图库定位超时，未刷新，稍后再试");
                });
                return;
            }
            if (gallery == null || gallery.isEmpty()) {
                runOnUiThread(() -> {
                    if (libraryStatus != null) {
                        libraryStatus.setText("封面图库没定位到图片"
                                + (coverLoadError.isEmpty() ? ""
                                        : "：" + coverLoadError)
                                + "，把图片放进 splarrow/小说封面"
                                + "后再点刷新");
                    }
                    toast("封面图库没定位到图片，先确认图片位置");
                });
                return;
            }
            int removed = 0;
            long staleBefore =
                    System.currentTimeMillis() - 10L * 60 * 1000;
            for (File dir : new File[]{coverDir(),
                    new File(getFilesDir(), "novel-cover-src")}) {
                File[] files = dir.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (f.getName().contains(".tmp")) {
                        // 在途下载/写入的临时文件不删，
                        // 只清确认陈旧的
                        if (f.lastModified() < staleBefore
                                && f.delete()) {
                            removed++;
                        }
                    } else if (!isCompleteImage(f) && f.delete()) {
                        removed++;
                    }
                }
            }
            coverFailedAt.clear();
            List<Book> all = new ArrayList<>(books);
            // 可见区排前面提交，其余靠低优先级限并发后台跑
            all.sort((a, b) -> Boolean.compare(
                    !visibleCoverIds.contains(a.entry.fileId),
                    !visibleCoverIds.contains(b.entry.fileId)));
            final int total = all.size();
            final int removedCount = removed;
            if (total == 0) {
                runOnUiThread(() -> toast(removedCount > 0
                        ? "已清掉 " + removedCount + " 张损坏封面"
                        : "没发现损坏封面"));
                return;
            }
            long batchId = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicInteger done =
                    new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger succeeded =
                    new java.util.concurrent.atomic.AtomicInteger();
            runOnUiThread(() -> {
                if (libraryStatus != null) {
                    libraryStatus.setText("封面后台刷新 0/" + total
                            + "（可见区优先，可继续操作）");
                }
                toast(removedCount > 0
                        ? "已清掉 " + removedCount
                                + " 张损坏封面，全部后台重拉中"
                        : "全部封面后台重拉中（可见区优先）");
            });
            for (Book book : all) {
                ImageView cover = null;
                // 可见卡片走 loadCover 保留旧图占位；
                // 非可见直接后台任务，不等滚到才修
                final Book target = book;
                java.util.function.Consumer<Boolean> onDone = ok -> {
                    if (ok) succeeded.incrementAndGet();
                    int finished = done.incrementAndGet();
                    if (finished == total || finished % 10 == 0) {
                        runOnUiThread(() -> {
                            if (finished >= total) {
                                int okCount = succeeded.get();
                                int failed = total - okCount;
                                String result = failed == 0
                                        ? "封面刷新完成，共 " + total
                                                + " 本"
                                        : okCount == 0
                                                ? "封面刷新失败，"
                                                        + total
                                                        + " 本都没刷新，"
                                                        + "稍后重试"
                                                : "封面刷新结束：成功 "
                                                        + okCount
                                                        + " 本，失败 "
                                                        + failed + " 本";
                                if (libraryStatus != null
                                        && screen == Screen.LIBRARY) {
                                    libraryStatus.setText(result);
                                }
                                batchSourceForce.removeIf(k -> k
                                        .startsWith(batchId + ":"));
                                toast(result);
                            } else if (libraryStatus != null
                                    && screen == Screen.LIBRARY) {
                                libraryStatus.setText("封面后台刷新 "
                                        + finished + "/" + total
                                        + "（可见区优先，可继续操作）");
                            }
                        });
                    }
                };
                // UI 线程外找可见卡片不安全：统一后台任务，
                // 完成时按 fileId 回填当前可见卡片
                enqueueCover(target, cover, true, batchId, onDone);
            }
        });
    }

    private ImageView findVisibleCover(String fileId) {
        if (libraryGrid == null) return null;
        for (int i = 0; i < libraryGrid.getChildCount(); i++) {
            ImageView found = findCoverIn(libraryGrid.getChildAt(i), fileId);
            if (found != null) return found;
        }
        return null;
    }

    private ImageView findCoverIn(View view, String fileId) {
        if (view instanceof ImageView
                && fileId.equals(view.getTag())) {
            return (ImageView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                ImageView found = findCoverIn(group.getChildAt(i), fileId);
                if (found != null) return found;
            }
        }
        return null;
    }

    /**
     * 等图库定位完成（最多 20 秒）。@return false 表示超时
     * 仍在加载，调用方不要记失败，加载完成会重绑可见卡片。
     */
    private boolean ensureCoverImagesSync() {
        ensureCoverImages(false);
        long deadline = System.currentTimeMillis() + 20000;
        while (coverLoading
                && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return !coverLoading;
    }

    /** 没有封面图时的排版封面：配色按书名固定。 */
    private Bitmap typographicCover(String title) {
        int w = 300;
        int h = 420;
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        int[][] palettes = {
                {0xFF2B1B3D, 0xFFF5B544}, {0xFF12262B, 0xFF7FD1C0},
                {0xFF3D1B1B, 0xFFF2C9A0}, {0xFF1B2A3D, 0xFFA8C5F2},
                {0xFF2E2A1B, 0xFFE8D98A}, {0xFF33182E, 0xFFF2A0C4},
        };
        int[] palette = palettes[Math.floorMod(title.hashCode(),
                palettes.length)];
        canvas.drawColor(palette[0]);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(palette[1]);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3);
        canvas.drawRect(18, 18, w - 18, h - 18, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextSize(34);
        // 竖排感：逐行排书名，每行最多 6 字
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < title.length() && lines.size() < 6; i += 6) {
            lines.add(title.substring(i, Math.min(title.length(), i + 6)));
        }
        float y = h / 2f - lines.size() * 24f;
        for (String line : lines) {
            canvas.drawText(line, w / 2f, y, paint);
            y += 48;
        }
        paint.setTextSize(20);
        canvas.drawText("✦", w / 2f, h - 52, paint);
        return bitmap;
    }

    // ---------------- 阅读器 ----------------
    private void openBook(Book book) {
        currentBook = book;
        toast("正在打开《" + book.title + "》…");
        ioPool.execute(() -> {
            try {
                File file = downloadFile(book.entry.fileId, bookDir());
                String text = readBookText(file, book.entry.name);
                if (text.trim().isEmpty()) {
                    throw new Exception("文件里没有读到文字");
                }
                List<ChapterSplitter.Chapter> split =
                        ChapterSplitter.split(text);
                runOnUiThread(() -> {
                    fullText = text;
                    chapters = split;
                    String[] saved = savedProgress(book);
                    chapterIndex = saved == null ? 0
                            : Math.min(parseInt(saved[0]),
                                    chapters.size() - 1);
                    buildReader();
                    showChapter(chapterIndex,
                            saved == null ? 0f : parseFloat(saved[1]));
                    // 打开书就后台去网盘找这本书的音频，
                    // 找到后音频章节里直接能听，不用导入
                    resolveCloudAudio(book, false, null);
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast("打开失败：" + e.getMessage()));
            }
        });
    }

    private void buildReader() {
        screen = Screen.READER;
        FrameLayout root = new FrameLayout(this);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(10), dp(8), dp(10), dp(8));
        Button back = smallButton("‹ 书架");
        back.setOnClickListener(v -> {
            saveProgress();
            showLibrary();
        });
        topBar.addView(back);
        readerTitle = text(currentBook.title, 14, Ui.TEXT, true);
        readerTitle.setSingleLine(true);
        readerTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        readerTitle.setPadding(dp(10), 0, dp(6), 0);
        topBar.addView(readerTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button toc = smallButton("目录");
        toc.setOnClickListener(v -> showToc());
        topBar.addView(toc);
        Button bookmark = smallButton("🔖 书签");
        bookmark.setOnClickListener(v -> showBookmarks());
        LinearLayout.LayoutParams bookmarkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        bookmarkLp.leftMargin = dp(8);
        topBar.addView(bookmark, bookmarkLp);
        Button ttsBtn = smallButton("🎧 听书");
        ttsBtn.setOnClickListener(v -> showAudioDialog());
        LinearLayout.LayoutParams ttsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ttsLp.leftMargin = dp(8);
        topBar.addView(ttsBtn, ttsLp);
        Button settings = smallButton("设置");
        settings.setOnClickListener(v -> showReaderSettings());
        LinearLayout.LayoutParams settingsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        settingsLp.leftMargin = dp(8);
        topBar.addView(settings, settingsLp);
        readerTopBar = topBar;
        // 工具栏空白处吃掉点按，不穿透到正文翻页
        topBar.setClickable(true);
        readerBarsVisible = true;

        readerScroll = new ScrollView(this);
        readerText = new TextView(this);
        readerText.setPadding(dp(20), dp(72), dp(20), dp(84));
        readerText.setLineSpacing(dp(6), 1.15f);
        readerScroll.addView(readerText);
        readerScroll.setOnScrollChangeListener(
                (v, x, y, oldX, oldY) -> onReaderScrolled());
        setupTapPaging();
        root.addView(readerScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setPadding(dp(12), dp(8), dp(12), dp(10));
        Button prev = smallButton("‹ 上一章");
        prev.setOnClickListener(v -> {
            if (chapterIndex > 0) showChapter(chapterIndex - 1, 0f);
            else toast("已经是第一章了");
        });
        bottomBar.addView(prev, weightLp(0));
        readerProgress = text("", 12, Ui.MUTED, false);
        readerProgress.setGravity(Gravity.CENTER);
        bottomBar.addView(readerProgress, weightLp(8));
        Button next = smallButton("下一章 ›");
        next.setOnClickListener(v -> {
            if (chapterIndex < chapters.size() - 1) {
                showChapter(chapterIndex + 1, 0f);
            } else {
                toast("已经是最后一章了");
            }
        });
        bottomBar.addView(next, weightLp(8));
        root.addView(bottomBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        bottomBar.setClickable(true);
        readerBottomBar = bottomBar;

        readerRootView = root;
        buildBall(root);

        applyTheme(root, topBar, bottomBar);
        setContentView(root);
    }

    // ---------------- 朗读悬浮圆球 ----------------
    private Button ballButton(String label) {
        Button b = smallButton(label);
        b.setPadding(dp(2), dp(6), dp(2), dp(6));
        return b;
    }

    private void buildBall(FrameLayout root) {
        ballExpanded = false;
        ballActive = false;
        ballView = new FrameLayout(this);
        android.graphics.drawable.GradientDrawable ballBg =
                new android.graphics.drawable.GradientDrawable();
        ballBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        ballBg.setColor(0xE61B2636);
        ballBg.setStroke(Math.max(1, dp(1)), 0x66F5B544);
        ballView.setBackground(ballBg);
        ballView.setElevation(dp(6));
        ballRing = new BallRingView(this);
        ballView.addView(ballRing, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        ballIcon = text("▶", 20, Ui.ACCENT, true);
        ballIcon.setGravity(Gravity.CENTER);
        ballView.addView(ballIcon, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        ballView.setVisibility(View.GONE);
        FrameLayout.LayoutParams ballLp = new FrameLayout.LayoutParams(
                dp(56), dp(56), Gravity.TOP | Gravity.START);
        root.addView(ballView, ballLp);
        setupBallTouch();

        ballCard = new LinearLayout(this);
        ballCard.setOrientation(LinearLayout.VERTICAL);
        ballCard.setBackground(Ui.rounded(0xF21B2636, 24, this));
        ballCard.setElevation(dp(8));
        ballCard.setPadding(dp(14), dp(8), dp(14), dp(10));
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        ballCardTitle = text("", 13, Ui.TEXT, true);
        ballCardTitle.setSingleLine(true);
        ballCardTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ballCardTitle.setOnClickListener(v -> {
            String full = ballStatus;
            if (full != null && !full.isEmpty()) {
                new android.app.AlertDialog.Builder(this)
                        .setTitle("听书状态")
                        .setMessage(full)
                        .setPositiveButton("知道了", null)
                        .setNeutralButton("复制", (d, w) -> {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager)
                                            getSystemService(
                                                    CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(android.content.ClipData
                                        .newPlainText("听书状态", full));
                                toast("已复制");
                            }
                        })
                        .show();
            }
        });
        titleRow.addView(ballCardTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button collapseBtn = ballButton("收起");
        collapseBtn.setOnClickListener(v -> collapseBall());
        titleRow.addView(collapseBtn);
        ballCard.addView(titleRow);
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams controlsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        controlsLp.topMargin = dp(4);
        ballCard.addView(controls, controlsLp);
        Button prevBtn = ballButton("⏮");
        prevBtn.setContentDescription("上一章");
        prevBtn.setOnClickListener(v ->
                TtsService.command(this, TtsService.ACTION_PREV));
        controls.addView(prevBtn, weightLp(0));
        ballRewBtn = ballButton("-5s");
        ballRewBtn.setContentDescription("后退5秒");
        ballRewBtn.setOnClickListener(v ->
                TtsService.command(this, TtsService.ACTION_REWIND));
        controls.addView(ballRewBtn, weightLp(4));
        ballPlayBtn = ballButton("⏸");
        ballPlayBtn.setTextSize(16);
        ballPlayBtn.setOnClickListener(v ->
                TtsService.command(this, TtsService.ACTION_TOGGLE));
        controls.addView(ballPlayBtn, weightLp(4));
        ballFwdBtn = ballButton("+5s");
        ballFwdBtn.setContentDescription("前进5秒");
        ballFwdBtn.setOnClickListener(v ->
                TtsService.command(this, TtsService.ACTION_FORWARD));
        controls.addView(ballFwdBtn, weightLp(4));
        Button nextBtn = ballButton("⏭");
        nextBtn.setContentDescription("下一章");
        nextBtn.setOnClickListener(v ->
                TtsService.command(this, TtsService.ACTION_NEXT));
        controls.addView(nextBtn, weightLp(4));
        ballSpeedBtn = ballButton("");
        ballSpeedBtn.setTextSize(11);
        ballSpeedBtn.setOnClickListener(v -> cycleBallSpeed());
        controls.addView(ballSpeedBtn, weightLp(4));
        Button listBtn = ballButton("🎧");
        listBtn.setContentDescription("音频章节");
        listBtn.setOnClickListener(v -> showAudioPackDialog(currentBook));
        controls.addView(listBtn, weightLp(4));
        Button menuBtn = ballButton("☰");
        menuBtn.setContentDescription("听书");
        menuBtn.setOnClickListener(v -> showAudioDialog());
        controls.addView(menuBtn, weightLp(4));
        Button stopBtn = ballButton("⏹");
        stopBtn.setContentDescription("停止听书");
        stopBtn.setOnClickListener(v -> {
            TtsService.command(this, TtsService.ACTION_STOP);
            setBallActive(false, ballPackMode, false, "", -1f);
        });
        controls.addView(stopBtn, weightLp(4));
        ballCard.setVisibility(View.GONE);
        root.addView(ballCard, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START));
        refreshBallSpeedLabel();

        root.addOnLayoutChangeListener((v, l, t, r, b,
                ol, ot, orr, ob) -> {
            if (r - l != orr - ol || b - t != ob - ot) {
                placeBall();
                if (ballExpanded) positionBallCard();
            }
        });
        root.post(this::placeBall);
        // 进阅读器时若本书正在听书，圆球直接出现且状态一致
        String bookKey = MangaActivity.sha1(currentBook.entry.fileId);
        TtsService svc = TtsService.instance;
        if (svc != null && svc.isPackMode()
                && bookKey.equals(svc.packBookKey())
                && !"已停止".equals(svc.currentStatus())
                && !"全部听完".equals(svc.currentStatus())) {
            long dur = svc.packDurationMs();
            setBallActive(true, true, svc.isPlaying(),
                    "🎧 " + svc.packChapterTitle(),
                    dur > 0 ? (float) svc.packPositionMs() / dur : -1f);
        }
    }

    private void refreshBallSpeedLabel() {
        if (ballSpeedBtn != null) {
            ballSpeedBtn.setText(String.format(Locale.US, "%.2gx",
                    TtsService.speed(this)).replace(".00x", "x")
                    .replace("0x", "x"));
        }
    }

    private void cycleBallSpeed() {
        float[] speeds = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f};
        float cur = TtsService.speed(this);
        float next = speeds[0];
        for (float sp : speeds) {
            if (sp > cur + 0.01f) { next = sp; break; }
        }
        TtsService.setSpeed(this, next);
        refreshBallSpeedLabel();
        if (TtsService.instance != null) {
            TtsService.command(this, TtsService.ACTION_APPLY_SPEED);
        }
        toast("倍速 " + next + "x");
    }

    /** 同步圆球显隐/图标/进度环/展开卡内容。 */
    private void setBallActive(boolean active, boolean packMode,
                               boolean playing, String status,
                               float progress) {
        ballActive = active;
        ballPackMode = packMode;
        ballPlaying = playing;
        ballStatus = status == null ? "" : status;
        if (ballView == null) return;
        if (!active) {
            ballExpanded = false;
            // 取消展开/收起动画并复位透明度缩放：否则展开状态下
            // 停止、再不退出阅读器重播，圆球会停在 alpha=0 看不见
            ballView.animate().cancel();
            ballCard.animate().cancel();
            ballView.setAlpha(1f);
            ballView.setScaleX(1f);
            ballView.setScaleY(1f);
            ballCard.setAlpha(1f);
            ballCard.setScaleX(1f);
            ballCard.setScaleY(1f);
            ballCard.setVisibility(View.GONE);
            ballView.setVisibility(View.GONE);
            return;
        }
        ballIcon.setText(playing ? "⏸" : "▶");
        ballRing.progress = progress;
        ballRing.invalidate();
        if (!ballExpanded) {
            // 展开动画把圆球藏掉后重播：恢复可见与不透明；
            // 收起动画进行中圆球已可见，不打断它
            if (ballView.getVisibility() != View.VISIBLE
                    || ballView.getAlpha() < 0.01f) {
                ballView.animate().cancel();
                ballView.setAlpha(1f);
                ballView.setScaleX(1f);
                ballView.setScaleY(1f);
            }
            ballView.setVisibility(View.VISIBLE);
        }
        ballCardTitle.setText(ballStatus);
        ballPlayBtn.setText(playing ? "⏸" : "▶");
        ballRewBtn.setVisibility(View.VISIBLE);
        ballFwdBtn.setVisibility(View.VISIBLE);
        refreshBallSpeedLabel();
    }

    /** 按保存的屏幕比例放圆球，钳制在可视区内（避开上下工具栏）。 */
    private void placeBall() {
        if (ballView == null || readerRootView == null) return;
        int rootW = readerRootView.getWidth();
        int rootH = readerRootView.getHeight();
        if (rootW <= 0 || rootH <= 0) return;
        float fx = prefs().getFloat("novel_ball_x", 0.88f);
        float fy = prefs().getFloat("novel_ball_y", 0.80f);
        int size = dp(56);
        int left = clampBallLeft((int) (fx * rootW) - size / 2, rootW);
        int top = clampBallTop((int) (fy * rootH) - size / 2, rootH);
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) ballView.getLayoutParams();
        if (lp.leftMargin != left || lp.topMargin != top) {
            lp.leftMargin = left;
            lp.topMargin = top;
            ballView.setLayoutParams(lp);
        }
    }

    private int clampBallLeft(int left, int rootW) {
        return Math.max(dp(8), Math.min(left, rootW - dp(56) - dp(8)));
    }

    private int clampBallTop(int top, int rootH) {
        return Math.max(dp(64),
                Math.min(top, rootH - dp(56) - dp(64)));
    }

    /** 点按弹开/收起；长按拖动放位置，拖动不误触发弹开、不滚正文。 */
    private void setupBallTouch() {
        final float[] downRaw = new float[2];
        final int[] startMargin = new int[2];
        final boolean[] dragging = {false};
        final boolean[] moved = {false};
        final long[] downTime = {0};
        final Runnable[] longPress = new Runnable[1];
        longPress[0] = () -> {
            dragging[0] = true;
            ballView.performHapticFeedback(
                    android.view.HapticFeedbackConstants.LONG_PRESS);
            ballView.animate().scaleX(1.15f).scaleY(1.15f)
                    .setDuration(150).start();
        };
        ballView.setOnTouchListener((v, event) -> {
            int rootW = readerRootView.getWidth();
            int rootH = readerRootView.getHeight();
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downRaw[0] = event.getRawX();
                    downRaw[1] = event.getRawY();
                    FrameLayout.LayoutParams lp =
                            (FrameLayout.LayoutParams)
                                    ballView.getLayoutParams();
                    startMargin[0] = lp.leftMargin;
                    startMargin[1] = lp.topMargin;
                    dragging[0] = false;
                    moved[0] = false;
                    downTime[0] = System.currentTimeMillis();
                    ballView.postDelayed(longPress[0], 350);
                    return true;
                case android.view.MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downRaw[0];
                    float dy = event.getRawY() - downRaw[1];
                    if (!dragging[0]
                            && Math.hypot(dx, dy) > dp(10)) {
                        moved[0] = true;
                        ballView.removeCallbacks(longPress[0]);
                    }
                    if (dragging[0]) {
                        FrameLayout.LayoutParams mlp =
                                (FrameLayout.LayoutParams)
                                        ballView.getLayoutParams();
                        mlp.leftMargin = clampBallLeft(
                                startMargin[0] + (int) dx, rootW);
                        mlp.topMargin = clampBallTop(
                                startMargin[1] + (int) dy, rootH);
                        ballView.setLayoutParams(mlp);
                    }
                    return true;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    ballView.removeCallbacks(longPress[0]);
                    if (dragging[0]) {
                        dragging[0] = false;
                        ballView.animate().scaleX(1f).scaleY(1f)
                                .setDuration(180)
                                .setInterpolator(new android.view.animation
                                        .OvershootInterpolator(2f))
                                .start();
                        FrameLayout.LayoutParams ulp =
                                (FrameLayout.LayoutParams)
                                        ballView.getLayoutParams();
                        if (rootW > 0 && rootH > 0) {
                            prefs().edit()
                                    .putFloat("novel_ball_x",
                                            (ulp.leftMargin + dp(28))
                                                    / (float) rootW)
                                    .putFloat("novel_ball_y",
                                            (ulp.topMargin + dp(28))
                                                    / (float) rootH)
                                    .apply();
                        }
                    } else if (!moved[0]
                            && System.currentTimeMillis() - downTime[0]
                                    < 400
                            && event.getActionMasked()
                                    == android.view.MotionEvent
                                            .ACTION_UP) {
                        expandBall();
                    }
                    return true;
                default:
                    return true;
            }
        });
    }

    /** 展开卡以圆球为锚向屏幕内展开，不溢出四边。 */
    private void positionBallCard() {
        if (ballCard == null || readerRootView == null) return;
        int rootW = readerRootView.getWidth();
        int rootH = readerRootView.getHeight();
        if (rootW <= 0 || rootH <= 0) return;
        int width = Math.min(rootW - dp(24), dp(430));
        ballCard.measure(
                View.MeasureSpec.makeMeasureSpec(width,
                        View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0,
                        View.MeasureSpec.UNSPECIFIED));
        int height = ballCard.getMeasuredHeight();
        FrameLayout.LayoutParams ballLp =
                (FrameLayout.LayoutParams) ballView.getLayoutParams();
        int ballCenterX = ballLp.leftMargin + dp(28);
        int ballCenterY = ballLp.topMargin + dp(28);
        int left = ballCenterX <= rootW / 2
                ? ballLp.leftMargin
                : ballLp.leftMargin + dp(56) - width;
        left = Math.max(dp(12), Math.min(left, rootW - width - dp(12)));
        int top = ballCenterY > rootH * 0.55f
                ? ballLp.topMargin - height - dp(10)
                : ballLp.topMargin + dp(56) + dp(10);
        top = Math.max(dp(64),
                Math.min(top, Math.max(dp(64), rootH - height - dp(64))));
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) ballCard.getLayoutParams();
        lp.width = width;
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        lp.leftMargin = left;
        lp.topMargin = top;
        ballCard.setLayoutParams(lp);
        // 果冻动画的缩放中心对准圆球
        ballCard.setPivotX(ballCenterX - left);
        ballCard.setPivotY(ballCenterY - top);
    }

    /** 果冻弹开：圆球横向拉伸成横向长卡片，弹性过冲。 */
    private void expandBall() {
        if (ballExpanded || !ballActive) return;
        ballExpanded = true;
        positionBallCard();
        int width = ballCard.getLayoutParams().width;
        int height = Math.max(dp(56), ballCard.getMeasuredHeight());
        ballCard.setVisibility(View.VISIBLE);
        ballCard.setAlpha(0f);
        ballCard.setScaleX((float) dp(56) / Math.max(1, width));
        ballCard.setScaleY((float) dp(56) / height);
        ballView.animate().cancel();
        ballCard.animate().cancel();
        ballView.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f)
                .setDuration(140)
                .withEndAction(() -> {
                    if (ballExpanded) ballView.setVisibility(View.GONE);
                }).start();
        ballCard.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(420)
                .setInterpolator(new android.view.animation
                        .OvershootInterpolator(1.7f))
                .start();
    }

    /** 果冻缩回圆球。 */
    private void collapseBall() {
        if (!ballExpanded) return;
        ballExpanded = false;
        int width = Math.max(1, ballCard.getWidth());
        int height = Math.max(dp(56), ballCard.getHeight());
        ballCard.animate().alpha(0f)
                .scaleX((float) dp(56) / width)
                .scaleY((float) dp(56) / height)
                .setDuration(300)
                .setInterpolator(new android.view.animation
                        .OvershootInterpolator(1.2f))
                .withEndAction(() -> {
                    if (!ballExpanded) {
                        ballCard.setVisibility(View.GONE);
                    }
                }).start();
        ballView.animate().cancel();
        ballView.setVisibility(View.VISIBLE);
        ballView.setAlpha(0f);
        ballView.setScaleX(0.6f);
        ballView.setScaleY(0.6f);
        ballView.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(380)
                .setInterpolator(new android.view.animation
                        .OvershootInterpolator(2f))
                .start();
    }

    /** 点下半屏翻到下一屏，点上半屏回上一屏；滑动阅读不受影响。 */
    private void setupTapPaging() {
        final float[] downX = {0};
        final float[] downY = {0};
        final long[] downTime = {0};
        final boolean[] suppressTap = {false};
        readerScroll.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    readerTouching = true;
                    downX[0] = event.getX();
                    downY[0] = event.getY();
                    downTime[0] = System.currentTimeMillis();
                    // 点展开卡外区域：果冻收回，这一下不触发翻页
                    suppressTap[0] = ballExpanded;
                    if (ballExpanded) collapseBall();
                    break;
                case android.view.MotionEvent.ACTION_CANCEL:
                    readerTouching = false;
                    break;
                case android.view.MotionEvent.ACTION_UP: {
                    readerTouching = false;
                    float dx = Math.abs(event.getX() - downX[0]);
                    float dy = Math.abs(event.getY() - downY[0]);
                    long dt = System.currentTimeMillis() - downTime[0];
                    if (suppressTap[0]) {
                        suppressTap[0] = false;
                        if (dx < dp(14) && dy < dp(14)) return true;
                    }
                    if (dx < dp(14) && dy < dp(14) && dt < 350) {
                        int screenY = (int) event.getY();
                        int pageHeight = (int) (readerScroll.getHeight()
                                * 0.88f);
                        int height = readerScroll.getHeight();
                        boolean middle = screenY >= height / 3
                                && screenY <= height * 2 / 3;
                        if (middle) {
                            // 中间 1/3：显隐上下工具栏（悬浮层淡入淡出，
                            // 正文不重排，不抖动）
                            readerBarsVisible = !readerBarsVisible;
                            animateBar(readerTopBar, true);
                            animateBar(readerBottomBar, false);
                        } else if (screenY > height * 2 / 3) {
                            // 下一屏：章节已拼接，滑过去就是下一章；
                            // 只有全书末尾才到头
                            int max = Math.max(0, readerText.getHeight()
                                    - readerScroll.getHeight());
                            if (readerScroll.getScrollY() >= max - dp(8)) {
                                if (winEnd < chapters.size() - 1) {
                                    maybeExtendWindow();
                                } else {
                                    toast("已经是最后一章了");
                                }
                            } else {
                                readerScroll.smoothScrollBy(0, pageHeight);
                            }
                        } else {
                            if (readerScroll.getScrollY() <= dp(8)) {
                                if (winStart > 0) {
                                    maybeExtendWindow();
                                } else {
                                    toast("已经是第一章了");
                                }
                            } else {
                                readerScroll.smoothScrollBy(0, -pageHeight);
                            }
                        }
                        readerScroll.postDelayed(this::saveProgress, 450);
                        return true;
                    }
                    break;
                }
                default:
                    break;
            }
            return false;
        });
    }


    private void animateBar(View bar, boolean top) {
        if (bar == null) return;
        bar.animate().cancel();
        if (readerBarsVisible) {
            bar.setVisibility(View.VISIBLE);
            bar.setAlpha(0f);
            bar.setTranslationY(top ? -bar.getHeight() : bar.getHeight());
            bar.animate().alpha(1f).translationY(0f)
                    .setDuration(220).start();
        } else {
            bar.animate().alpha(0f)
                    .translationY(top ? -bar.getHeight() : bar.getHeight())
                    .setDuration(220)
                    .withEndAction(() -> {
                        if (!readerBarsVisible) {
                            bar.setVisibility(View.GONE);
                        }
                    }).start();
        }
    }

    // ---------------- 书签 ----------------
    private String bookmarksKey() {
        return "novel_bookmarks_"
                + MangaActivity.sha1(currentBook.entry.fileId);
    }

    private java.util.List<String[]> loadBookmarks() {
        java.util.List<String[]> list = new ArrayList<>();
        String raw = prefs().getString(bookmarksKey(), "");
        if (raw == null || raw.isEmpty()) return list;
        for (String item : raw.split("\n")) {
            String[] parts = item.split("\\|", 4);
            if (parts.length == 4) list.add(parts);
        }
        return list;
    }

    private void storeBookmarks(java.util.List<String[]> list) {
        StringBuilder sb = new StringBuilder();
        for (String[] parts : list) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(parts[0]).append('|').append(parts[1]).append('|')
                    .append(parts[2]).append('|').append(parts[3]);
        }
        prefs().edit().putString(bookmarksKey(), sb.toString()).apply();
    }

    private void showBookmarks() {
        java.util.List<String[]> bookmarks = loadBookmarks();
        String[] labels = new String[bookmarks.size() + 1];
        labels[0] = "＋ 在当前位置加书签";
        for (int i = 0; i < bookmarks.size(); i++) {
            String[] b = bookmarks.get(i);
            labels[i + 1] = "🔖 " + b[2];
        }
        final android.app.AlertDialog[] holder =
                new android.app.AlertDialog[1];
        holder[0] = Ui.listDialog(this, "书签（长按删除）", labels, -1,
                which -> {
                    if (which == 0) {
                        // 先算比例（内部会同步 chapterIndex），
                        // 标签与存储用同一章，避免标题串章
                        float fraction = currentScrollFraction();
                        String label = chapters.get(chapterIndex).title
                                + " · " + (int) (fraction * 100) + "%";
                        bookmarks.add(new String[]{
                                String.valueOf(chapterIndex),
                                String.valueOf(fraction),
                                label.replace('|', ' ').replace('\n', ' '),
                                String.valueOf(System.currentTimeMillis())});
                        storeBookmarks(bookmarks);
                        toast("书签已加：" + label);
                    } else {
                        String[] b = bookmarks.get(which - 1);
                        int chapter = Math.min(parseInt(b[0]),
                                chapters.size() - 1);
                        showChapter(chapter, parseFloat(b[1]));
                    }
                },
                position -> {
                    if (position > 0) {
                        bookmarks.remove(position - 1);
                        storeBookmarks(bookmarks);
                        if (holder[0] != null) holder[0].dismiss();
                        toast("书签已删除");
                        showBookmarks();
                    }
                });
    }

    private void applyTheme(View root, View topBar, View bottomBar) {
        int bg;
        int fg;
        int barBg;
        if (theme == 1) {
            bg = Color.parseColor("#F5EFE0");
            fg = Color.parseColor("#33302A");
            barBg = Color.parseColor("#EAE1CC");
        } else if (theme == 2) {
            bg = Color.parseColor("#DCE8D4");
            fg = Color.parseColor("#2E3B2E");
            barBg = Color.parseColor("#CBDCC0");
        } else {
            bg = Color.parseColor("#101418");
            fg = Color.parseColor("#D8DEE6");
            barBg = Color.parseColor("#171E26");
        }
        root.setBackgroundColor(bg);
        topBar.setBackgroundColor(barBg);
        bottomBar.setBackgroundColor(barBg);
        readerText.setTextColor(fg);
        readerText.setTextSize(fontSize);
        readerTitle.setTextColor(fg);
    }

    private String bodyOf(int chapterIdx) {
        ChapterSplitter.Chapter chapter = chapters.get(chapterIdx);
        return fullText.substring(chapter.start, chapter.end).trim();
    }

    /** 跳到某章某比例处：窗口重置为上一章+本章+下一章，
     *  之后上下滑动自然跨章（目录跳中间章也能往上滑回上一章）。 */
    private void showChapter(int index, float scrollFraction) {
        if (chapters.isEmpty()) return;
        index = Math.max(0, Math.min(index, chapters.size() - 1));
        chapterIndex = index;
        windowAdjusting = true;
        renderWindow(Math.max(0, index - 1),
                Math.min(chapters.size() - 1, index + 1));
        readerTitle.setText(currentBook.title + " · "
                + chapters.get(index).title);
        final int targetChapter = index;
        final float fraction = scrollFraction;
        readerText.post(() -> {
            NovelWindow.Block block =
                    NovelWindow.blockForChapter(winBlocks, targetChapter);
            if (block != null && readerText.getLayout() != null) {
                int offset = fraction <= 0f ? block.titleStart
                        : NovelWindow.offsetForFraction(block, fraction);
                scrollToCharOffset(offset, -dp(72));
            }
            windowAdjusting = false;
            updateReaderProgress();
            saveProgress();
            maybeExtendWindow();
        });
    }

    /** 正文首行与章标题相同（去空白比较）时返回应剥掉的字符数。 */
    private static int headingLead(String body, String title) {
        int nl = body.indexOf('\n');
        String first = (nl < 0 ? body : body.substring(0, nl)).trim();
        String normFirst = first.replaceAll("\\s+", "");
        String normTitle = title.replaceAll("\\s+", "");
        if (normFirst.isEmpty() || !normFirst.equals(normTitle)) return 0;
        int lead = nl < 0 ? body.length() : nl + 1;
        while (lead < body.length()
                && (body.charAt(lead) == '\n'
                        || body.charAt(lead) == '\r')) {
            lead++;
        }
        return lead;
    }

    /** 把窗口内章节拼进 readerText（标题分隔 + 朗读高亮重挂）。 */
    private void renderWindow(int start, int end) {
        winStart = start;
        winEnd = end;
        List<Integer> idx = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        List<Integer> leads = new ArrayList<>();
        for (int i = start; i <= end; i++) {
            idx.add(i);
            titles.add(chapters.get(i).title);
            String body = bodyOf(i);
            // 正文首行就是章标题时剥掉，避免与分隔标题重复；
            // 剥掉长度记在 block.bodyLead，朗读偏移换算用
            int lead = headingLead(body, chapters.get(i).title);
            leads.add(lead);
            bodies.add(body.substring(lead));
        }
        NovelWindow.Rendered rendered = NovelWindow.render(idx, titles,
                bodies, leads, end >= chapters.size() - 1);
        winBlocks = rendered.blocks;
        android.text.SpannableStringBuilder span =
                new android.text.SpannableStringBuilder(rendered.text);
        int titleColor = theme == 1 ? Color.parseColor("#8A5A00")
                : theme == 2 ? Color.parseColor("#3E6B2E") : Ui.ACCENT;
        for (NovelWindow.Block block : winBlocks) {
            span.setSpan(new android.text.style.StyleSpan(
                            android.graphics.Typeface.BOLD),
                    block.titleStart, block.titleEnd,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new android.text.style.RelativeSizeSpan(1.2f),
                    block.titleStart, block.titleEnd,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            span.setSpan(new android.text.style.ForegroundColorSpan(
                            titleColor),
                    block.titleStart, block.titleEnd,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        readerText.setText(span);
    }

    /** 滚动到某字符偏移所在行，extraPx 为行顶相对视口顶的偏移。 */
    private void scrollToCharOffset(int offset, int extraPx) {
        android.text.Layout layout = readerText.getLayout();
        if (layout == null) return;
        int line = layout.getLineForOffset(
                Math.max(0, Math.min(offset,
                        readerText.getText().length())));
        int y = layout.getLineTop(line) + readerText.getPaddingTop()
                + extraPx;
        int max = Math.max(0, readerText.getHeight()
                - readerScroll.getHeight());
        readerScroll.scrollTo(0, Math.max(0, Math.min(y, max)));
    }

    /** 视口顶部（工具栏下方）第一个字符的拼接文本偏移，-1 表示无布局。 */
    private int topCharOffset() {
        if (readerText == null || readerScroll == null) return -1;
        android.text.Layout layout = readerText.getLayout();
        if (layout == null) return -1;
        int textY = readerScroll.getScrollY() + dp(72)
                - readerText.getPaddingTop();
        int line = layout.getLineForVertical(Math.max(0, textY));
        return layout.getLineStart(line);
    }

    private void onReaderScrolled() {
        lastReaderScrollMs = System.currentTimeMillis();
        if (windowAdjusting || chapters.isEmpty()
                || screen != Screen.READER) return;
        updateCurrentFromScroll();
        updateReaderProgress();
        maybeExtendWindow();
    }

    /** 已滚到全书底部且窗口含最后一章：最后一章不足一屏时
     *  视口顶部还在上一章，按顶部判定会把章号/进度翻回上一章，
     *  此时应归最后一章。整书不足一屏（maxScroll=0）不算，
     *  免得刚打开就跳到末章。 */
    private boolean atBookBottom() {
        if (readerScroll == null || readerText == null
                || chapters.isEmpty()
                || winEnd != chapters.size() - 1) return false;
        int maxScroll = readerText.getHeight()
                - readerScroll.getHeight();
        return maxScroll > dp(8)
                && readerScroll.getScrollY() >= maxScroll - dp(8);
    }

    /** 当前可见位置归属哪一章：更新 chapterIndex 与标题。 */
    private void updateCurrentFromScroll() {
        if (atBookBottom()) {
            int last = chapters.size() - 1;
            if (chapterIndex != last) {
                chapterIndex = last;
                readerTitle.setText(currentBook.title + " · "
                        + chapters.get(last).title);
            }
            return;
        }
        int offset = topCharOffset();
        if (offset < 0 || winBlocks.isEmpty()) return;
        NovelWindow.Block block = winBlocks.get(
                NovelWindow.blockIndexAt(winBlocks, offset));
        if (block.chapter != chapterIndex) {
            chapterIndex = block.chapter;
            readerTitle.setText(currentBook.title + " · "
                    + chapters.get(chapterIndex).title);
        }
    }

    /** 当前可见位置在本章内的比例（进度/书签共用）。 */
    private float currentChapterFraction() {
        if (atBookBottom()) return 1f;
        int offset = topCharOffset();
        if (offset < 0 || winBlocks.isEmpty()) return 0f;
        NovelWindow.Block block = winBlocks.get(
                NovelWindow.blockIndexAt(winBlocks, offset));
        return NovelWindow.fractionInBlock(block, offset);
    }

    /**
     * 接近窗口上下边缘时把相邻章拼进来；窗口超过 5 章时卸掉
     * 远离当前阅读位置的一端。增删都锚定当前可见字符，
     * 画面不跳。第一章/最后一章到头不再扩展。
     */
    private void maybeExtendWindow() {
        if (windowAdjusting || chapters.isEmpty()
                || readerScroll == null || winEnd < winStart) return;
        int height = readerScroll.getHeight();
        if (height <= 0) return;
        int scrollY = readerScroll.getScrollY();
        int maxScroll = Math.max(0,
                readerText.getHeight() - height);
        boolean nearTop = scrollY < height * 3 / 2;
        boolean nearBottom = scrollY > maxScroll - height * 3 / 2;
        int[] plan = NovelWindow.planWindow(winStart, winEnd,
                chapterIndex, nearTop, nearBottom, chapters.size());
        int newStart = plan[0];
        int newEnd = plan[1];
        if (newStart == winStart && newEnd == winEnd) return;
        // 点按翻页 smoothScroll / 快速 fling 动画中（手指已松开、
        // 滚动还在变）：延迟到停稳再增删窗口。动画期间重建会让
        // Scroller 按旧绝对 Y 继续动画，落点跳掉一整章，向下
        // fling 还会因锚定 scrollTo 把动画顶掉显得不延长。
        // 慢滑拖动（手指按着）不走这里，照旧立即拼接。
        if (!readerTouching
                && System.currentTimeMillis() - lastReaderScrollMs < 120) {
            readerScroll.removeCallbacks(deferredExtend);
            readerScroll.postDelayed(deferredExtend, 130);
            return;
        }
        rebuildPreservingAnchor(newStart, newEnd);
    }

    /** 换窗口但保持当前可见字符在视口中的位置不变。 */
    private void rebuildPreservingAnchor(int newStart, int newEnd) {
        int offset = topCharOffset();
        android.text.Layout layout = readerText.getLayout();
        if (offset < 0 || layout == null || winBlocks.isEmpty()) {
            windowAdjusting = true;
            renderWindow(newStart, newEnd);
            readerText.post(() -> {
                windowAdjusting = false;
                maybeExtendWindow();
            });
            return;
        }
        NovelWindow.Block oldBlock = winBlocks.get(
                NovelWindow.blockIndexAt(winBlocks, offset));
        int rel = offset - oldBlock.titleStart;
        int anchorChapter = oldBlock.chapter;
        int line = layout.getLineForOffset(offset);
        int delta = readerScroll.getScrollY()
                - (layout.getLineTop(line) + readerText.getPaddingTop());
        windowAdjusting = true;
        renderWindow(newStart, newEnd);
        readerText.post(() -> {
            NovelWindow.Block block = NovelWindow.blockForChapter(
                    winBlocks, anchorChapter);
            if (block != null) {
                // extraPx 相对行顶：delta 即原画面偏移，原样恢复
                scrollToCharOffset(block.titleStart + rel, delta);
            }
            windowAdjusting = false;
            updateCurrentFromScroll();
            updateReaderProgress();
            maybeExtendWindow();
        });
    }

    private void updateReaderProgress() {
        if (readerProgress == null || chapters.isEmpty()) return;
        float fraction = currentChapterFraction();
        ChapterSplitter.Chapter chapter = chapters.get(chapterIndex);
        int overall = (int) ((chapter.start
                + (chapter.end - chapter.start) * fraction) * 100
                / Math.max(1, fullText.length()));
        readerProgress.setText("第 " + (chapterIndex + 1) + " / "
                + chapters.size() + " 章 · " + overall + "%");
    }

    private void saveProgress() {
        if (currentBook == null || chapters.isEmpty()
                || readerScroll == null || winBlocks.isEmpty()) return;
        updateCurrentFromScroll();
        float fraction = currentChapterFraction();
        prefs().edit().putString(progressKey(currentBook),
                chapterIndex + "|" + fraction + "|" + chapters.size()
                        + "|" + System.currentTimeMillis()).apply();
    }

    @Override
    public void onHostPause() {
        if (screen == Screen.READER) saveProgress();
    }

    private void showToc() {
        String[] titles = new String[chapters.size()];
        for (int i = 0; i < chapters.size(); i++) {
            titles[i] = (i == chapterIndex ? "▶ " : "")
                    + chapters.get(i).title;
        }
        Ui.listDialog(this, "目录（共 " + chapters.size() + " 章）",
                titles, chapterIndex,
                which -> showChapter(which, 0f), null);
    }


    // ---------------- 网盘听书 ----------------
    /** 听书弹窗：只显示网盘音频状态与章节入口。 */
    private void showAudioDialog() {
        final Book book = currentBook;
        if (book == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        TextView note = text(packNoteText(book), 13, Ui.MUTED, false);
        box.addView(note);
        TextView bgNote = text("息屏/后台可持续听，通知栏可暂停、"
                + "下一章。小米手机请把云盘影院省电策略设为「无限制」，"
                + "避免息屏被杀。", 12, Ui.MUTED, false);
        bgNote.setPadding(0, dp(12), 0, 0);
        box.addView(bgNote);
        Button listBtn = smallButton("");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        box.addView(listBtn, lp);
        final android.app.AlertDialog[] holder =
                new android.app.AlertDialog[1];
        Runnable refresh = () -> {
            int count = unifiedChapters(book).size();
            note.setText(packNoteText(book));
            listBtn.setText(count == 0 ? "音频章节"
                    : "音频章节（" + count + "）");
        };
        refresh.run();
        listBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            showAudioPackDialog(book);
        });
        resolveCloudAudio(book, false, () -> {
            if (holder[0] != null && holder[0].isShowing()) {
                refresh.run();
            }
        });
        holder[0] = new android.app.AlertDialog.Builder(this)
                .setTitle("🎧 网盘听书")
                .setView(box)
                .setNegativeButton("关闭", null)
                .show();
    }






    // ---------------- 网盘音频 ----------------
    private String packKeyOf(Book book) {
        return MangaActivity.sha1(book.entry.fileId);
    }

    /** 章节清单：只认网盘自动抓取。 */
    private List<AudioPack.Chapter> unifiedChapters(Book book) {
        return TtsService.unifiedChapters(this, packKeyOf(book));
    }

    private String packNoteText(Book book) {
        String bookKey = packKeyOf(book);
        CloudAudio.Result cloud = CloudAudio.loadManifest(
                TtsService.cloudBaseDir(this), bookKey);
        int cloudCount = cloud == null ? 0 : cloud.chapters.size();
        String status = cloudStatus.get(bookKey);
        StringBuilder sb = new StringBuilder();
        if (cloudCount > 0) {
            sb.append("网盘里已自动找到 ").append(cloudCount)
                    .append(" 章（").append(cloud.path)
                    .append("），点「音频章节」直接听；")
                    .append("播过的章会缓存到本地。");
        } else {
            sb.append("会自动去网盘找 splarrow/小说音频/")
                    .append(book.title)
                    .append("，找到就能直接听。");
        }
        if (status != null && !status.isEmpty()) {
            sb.append("\n").append(status);
        }
        return sb.toString();
    }

    /**
     * 后台去网盘找这本书的音频文件夹并落清单。
     * 找不到/失败都不覆盖已有清单；onDone 在 UI 线程回调。
     */
    private void resolveCloudAudio(Book book, boolean force,
            Runnable onDone) {
        if (book == null || client == null) return;
        final String bookKey = packKeyOf(book);
        if (cloudResolving.contains(bookKey)) return;
        long last = cloudResolvedAt.containsKey(bookKey)
                ? cloudResolvedAt.get(bookKey) : 0L;
        if (!force && System.currentTimeMillis() - last < 10000) {
            if (onDone != null) runOnUiThread(onDone);
            return;
        }
        cloudResolving.add(bookKey);
        cloudStatus.put(bookKey, "正在网盘里找这本书的音频…");
        refreshPackHeader(book);
        ioPool.execute(() -> {
            CloudAudio.Result old = CloudAudio.loadManifest(
                    TtsService.cloudBaseDir(this), bookKey);
            try {
                CloudAudio.Lister lister = parentId -> {
                    List<CloudAudio.Entry> out = new ArrayList<>();
                    for (YunClient.Entry e
                            : client.listEntries(parentId)) {
                        out.add(new CloudAudio.Entry(e.fileId,
                                e.name, e.folder, e.size,
                                e.updatedAt));
                    }
                    return out;
                };
                // 优先级：手动对应本书 > 选定的小说音频文件夹
                // > 固定位置自动找（splarrow/小说音频、小说音频）
                String manualId = prefs().getString(
                        "cloud_audio_manual_" + bookKey, null);
                String manualPath = prefs().getString(
                        "cloud_audio_manual_path_" + bookKey, "");
                String rootId = prefs().getString(
                        "cloud_audio_root_id", null);
                String rootPath = prefs().getString(
                        "cloud_audio_root_path", "小说音频");
                CloudAudio.Result result;
                if (manualId != null) {
                    result = CloudAudio.resolveFolder(lister,
                            manualId, manualPath);
                } else if (rootId != null) {
                    result = CloudAudio.resolveIn(lister, rootId,
                            rootPath, book.title);
                    if (result.chapters.isEmpty()) {
                        CloudAudio.Result auto = CloudAudio.resolve(
                                lister, book.title);
                        auto.tried.addAll(0, result.tried);
                        result = auto;
                    }
                } else {
                    result = CloudAudio.resolve(lister, book.title);
                }
                if (!result.chapters.isEmpty()) {
                    CloudAudio.saveManifest(
                            TtsService.cloudBaseDir(this), bookKey,
                            result);
                    cloudErrorFull.remove(bookKey);
                    cloudStatus.put(bookKey, "网盘音频：已自动找到 "
                            + result.chapters.size() + " 章（"
                            + result.path + "）");
                } else if (old != null) {
                    // 空结果不覆盖旧清单：继续用上次找到的
                    cloudStatus.put(bookKey, "网盘音频：这次没核对到，"
                            + "继续用上次找到的 " + old.chapters.size()
                            + " 章（" + old.path + "）。找过："
                            + String.join("；", result.tried));
                } else {
                    cloudStatus.put(bookKey, "网盘音频：没找到。找过："
                            + String.join("；", result.tried));
                }
            } catch (Exception e) {
                String detail = "查找网盘音频（《" + book.title
                        + "》）失败：" + e.getMessage();
                cloudErrorFull.put(bookKey, detail);
                cloudStatus.put(bookKey, old != null
                        ? "网盘音频：核对失败，继续用上次找到的 "
                                + old.chapters.size() + " 章（"
                                + old.path + "）。" + detail
                                + "（点这里复制完整信息）"
                        : "网盘音频：查找失败。" + detail
                                + "（点这里复制完整信息）");
            } finally {
                cloudResolving.remove(bookKey);
                cloudResolvedAt.put(bookKey,
                        System.currentTimeMillis());
                runOnUiThread(() -> {
                    TtsService.refreshPackIfLoaded(bookKey);
                    refreshPackDialog(book);
                    if (onDone != null) onDone.run();
                });
            }
        });
    }

    private void refreshPackHeader(Book book) {
        if (packDialog != null && packDialog.isShowing()
                && packKeyOf(book).equals(packDialogBookKey)
                && packHeaderView != null) {
            packHeaderView.setText(packHeaderText(book));
        }
    }

    private String packHeaderText(Book book) {
        String bookKey = packKeyOf(book);
        List<AudioPack.Chapter> chapters = unifiedChapters(book);
        CloudAudio.Result cloud = CloudAudio.loadManifest(
                TtsService.cloudBaseDir(this), bookKey);
        int cloudCount = cloud == null ? 0 : cloud.chapters.size();
        int cached = CloudAudio.cachedCount(chapters);
        StringBuilder sb = new StringBuilder();
        if (chapters.isEmpty()) {
            sb.append("还没有音频。网盘里会自动找 splarrow/小说音频/")
                    .append(book.title)
                    .append("，找到点章节就能听。");
        } else {
            sb.append("共 ").append(chapters.size()).append(" 章");
            if (cloudCount > 0) {
                sb.append(" · 网盘 ").append(cloudCount).append(" 章");
                if (cached > 0) {
                    sb.append("（已缓存 ").append(cached).append(" 章，占用 ")
                            .append(VideoCache.formatBytes(
                                    CloudAudio.cacheSize(
                                            TtsService.cloudBaseDir(this),
                                            bookKey)))
                            .append("）");
                }
            }
            sb.append("。点开直接播、后台缓存。");
        }
        String status = cloudStatus.get(bookKey);
        if (status != null && !status.isEmpty()) {
            sb.append("\n").append(status);
        }
        return sb.toString();
    }

    /** 查找完成后刷新音频章节弹窗（从无到有时重建出播放控件）。 */
    private void refreshPackDialog(Book book) {
        if (packDialog == null || !packDialog.isShowing()
                || !packKeyOf(book).equals(packDialogBookKey)) {
            return;
        }
        List<AudioPack.Chapter> chapters = unifiedChapters(book);
        if (!packDialogHadChapters && !chapters.isEmpty()) {
            packDialog.dismiss();
            showAudioPackDialog(book);
            return;
        }
        packDialogChapters = chapters;
        lastCachedSig = CloudAudio.cachedCount(chapters);
        refreshPackHeader(book);
        if (packAdapter != null) packAdapter.notifyDataSetChanged();
        syncPackDialogControls(packDialogBookKey);
    }




    /** 书名粗匹配：去标点空格后互为包含即算对得上（如文件名简称）。 */
    private static boolean bookTitleMatches(String bookTitle,
            String manifestBook) {
        String a = normalizeBookTitle(bookTitle);
        String b = normalizeBookTitle(manifestBook);
        return a.isEmpty() || b.isEmpty()
                || a.contains(b) || b.contains(a);
    }

    private static String normalizeBookTitle(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s《》【】\\[\\]（）()\\-_—·:：,，.。!！?？]",
                "").toLowerCase(java.util.Locale.ROOT);
    }

    private void showCopyableError(String title, String message) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .setNeutralButton("复制", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager)
                                    getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData
                                .newPlainText(title, message));
                        toast("已复制完整报错");
                    }
                })
                .show();
    }

    private static String formatMs(long ms) {
        long sec = Math.max(0, ms / 1000);
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    private boolean packServiceActive(String bookKey) {
        return TtsService.instance != null
                && TtsService.instance.isPackMode()
                && bookKey.equals(TtsService.instance.packBookKey());
    }

    private long savedPackStartPos(String bookKey, String file) {
        if (TtsService.loadPackDone(this, bookKey).contains(file)) {
            return 0;
        }
        long[] pos = TtsService.loadPackPos(this, bookKey).get(file);
        return pos == null ? 0 : pos[0];
    }

    private void playPackChapter(Book book, int index) {
        String bookKey = packKeyOf(book);
        List<AudioPack.Chapter> chapters = unifiedChapters(book);
        if (index < 0 || index >= chapters.size()) return;
        if (android.os.Build.VERSION.SDK_INT >= 33
                && host.checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager
                                .PERMISSION_GRANTED) {
            host.requestPermissions(new String[]{
                    android.Manifest.permission.POST_NOTIFICATIONS}, 7006);
        }
        if (currentBook != null && screen == Screen.READER
                && packKeyOf(currentBook).equals(bookKey)) {
            setBallActive(true, true, true,
                    "🎧 " + chapters.get(index).title, -1f);
        }
        TtsService.startPack(this, bookKey, book.title, index,
                savedPackStartPos(bookKey, chapters.get(index).file));
    }


    // ---------------- 小说缓存管理 ----------------
    private static class CacheRow {
        String label; long bytes; Runnable delete;
        CacheRow(String l, long b, Runnable d) {
            label = l; bytes = b; delete = d;
        }
    }

    private static long treeSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long total = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) total += treeSize(k);
        return total;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    /** 缓存管理：按占用从大到小，可单删/全清；进度书签不删。 */
    private void showNovelCacheManager() {
        ioPool.execute(() -> {
            java.util.Map<String, String> titleByKey =
                    new java.util.HashMap<>();
            for (Book b : books) {
                titleByKey.put(packKeyOf(b), b.title);
            }
            List<CacheRow> rows = new ArrayList<>();
            // 网盘音频缓存（保留清单与断点）
            File cloudBase = TtsService.cloudBaseDir(this);
            File[] cloudDirs = cloudBase.listFiles();
            if (cloudDirs != null) for (File d : cloudDirs) {
                if (!d.isDirectory()) continue;
                String key = d.getName();
                long bytes = treeSize(new File(d, "cache"));
                if (bytes <= 0) continue;
                String title = titleByKey.getOrDefault(key, "未知书");
                rows.add(new CacheRow("🎧《" + title + "》网盘音频缓存",
                        bytes, () -> CloudAudio.clearCache(
                                cloudBase, key)));
            }
            // 旧本地导入音频（功能已删除，数据可在此清理）
            File packBase = TtsService.packBaseDir(this);
            File[] packDirs = packBase.listFiles();
            if (packDirs != null) for (File d : packDirs) {
                long bytes = treeSize(d);
                if (bytes <= 0) continue;
                String title = titleByKey.getOrDefault(
                        d.getName(), "未知书");
                final File target = d;
                rows.add(new CacheRow("🗂《" + title + "》旧本地导入音频",
                        bytes, () -> deleteTree(target)));
            }
            // 正文 + 封面（按书）
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (Book b : books) {
                String key = packKeyOf(b);
                if (!seen.add(key)) continue;
                File body = new File(bookDir(), key);
                File cover = new File(coverDir(), key + ".jpg");
                long bytes = treeSize(body) + treeSize(cover);
                if (bytes <= 0) continue;
                rows.add(new CacheRow("📖《" + b.title + "》正文+封面",
                        bytes, () -> {
                            deleteTree(body);
                            deleteTree(cover);
                        }));
            }
            // 封面源图（小说封面图库）
            File srcDir = new File(getFilesDir(), "novel-cover-src");
            long srcBytes = treeSize(srcDir);
            if (srcBytes > 0) {
                rows.add(new CacheRow("🖼 封面源图（小说封面）", srcBytes,
                        () -> deleteChildren(srcDir)));
            }
            rows.sort((a, b) -> Long.compare(b.bytes, a.bytes));
            long total = 0;
            for (CacheRow r : rows) total += r.bytes;
            final long totalBytes = total;
            runOnUiThread(() -> {
                if (rows.isEmpty()) {
                    new AlertDialog.Builder(this)
                            .setTitle("小说缓存")
                            .setMessage("还没有缓存。")
                            .setPositiveButton("知道了", null).show();
                    return;
                }
                String[] items = new String[rows.size() + 1];
                for (int i = 0; i < rows.size(); i++) {
                    items[i] = rows.get(i).label + "\n"
                            + VideoCache.formatBytes(rows.get(i).bytes);
                }
                items[rows.size()] = "🗑 清除全部缓存";
                Ui.listDialog(this, "小说缓存（共 "
                        + VideoCache.formatBytes(totalBytes)
                        + "，进度书签保留）", items, -1, which -> {
                    if (which == rows.size()) {
                        new AlertDialog.Builder(this)
                                .setTitle("清除全部小说缓存")
                                .setMessage("共 "
                                        + VideoCache.formatBytes(
                                                totalBytes)
                                        + "，含旧本地导入音频；"
                                        + "阅读进度、书签、听书断点保留。")
                                .setPositiveButton("全部清除",
                                        (d2, w2) -> ioPool.execute(() -> {
                                            for (CacheRow r : rows) {
                                                r.delete.run();
                                            }
                                            runOnUiThread(() -> {
                                                toast("小说缓存已清理");
                                                showNovelCacheManager();
                                            });
                                        }))
                                .setNegativeButton("取消", null)
                                .show();
                        return;
                    }
                    CacheRow row = rows.get(which);
                    new AlertDialog.Builder(this)
                            .setTitle("清除缓存")
                            .setMessage("清除 " + row.label + "（"
                                    + VideoCache.formatBytes(row.bytes)
                                    + "）？进度书签保留。")
                            .setPositiveButton("清除", (d2, w2) ->
                                    ioPool.execute(() -> {
                                        row.delete.run();
                                        runOnUiThread(
                                                this::showNovelCacheManager);
                                    }))
                            .setNegativeButton("取消", null)
                            .show();
                }, null);
            });
        });
    }

    private void showAudioPackDialog(Book book) {
        final String bookKey = packKeyOf(book);
        packDialogBook = book;
        packDialogBookKey = bookKey;
        packDialogChapters = unifiedChapters(book);
        packDialogHadChapters = !packDialogChapters.isEmpty();
        lastCachedSig = CloudAudio.cachedCount(packDialogChapters);
        lastPackUiIndex = -1;
        java.util.Map<String, long[]> posMap =
                TtsService.loadPackPos(this, bookKey);
        java.util.Set<String> doneSet =
                TtsService.loadPackDone(this, bookKey);
        String lastFile = TtsService.lastPackChapter(this, bookKey);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        TextView header = text(packHeaderText(book),
                13, Ui.MUTED, false);
        packHeaderView = header;
        header.setOnClickListener(v -> {
            String err = cloudErrorFull.get(bookKey);
            showCopyableError("网盘音频查找",
                    err != null ? err + "\n\n" + packHeaderText(book)
                            : packHeaderText(book));
        });
        box.addView(header);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(10);
        box.addView(row, rowLp);
        Button recheckBtn = smallButton("查找网盘");
        recheckBtn.setBackground(Ui.primaryButton(this));
        recheckBtn.setTextColor(Ui.ON_ACCENT);
        recheckBtn.setOnClickListener(v ->
                resolveCloudAudio(book, true, null));
        row.addView(recheckBtn, weightLp(0));
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = dp(8);
        box.addView(row2, row2Lp);
        Button rootBtn = smallButton("选音频文件夹");
        rootBtn.setOnClickListener(v -> showCloudFolderPicker(
                "选择「小说音频」文件夹",
                "进入装各本书音频子文件夹的那个文件夹确认，"
                        + "之后每本书按书名自动对应。",
                (id, path) -> {
                    prefs().edit()
                            .putString("cloud_audio_root_id", id)
                            .putString("cloud_audio_root_path", path)
                            .apply();
                    toast("已记住音频文件夹：" + path);
                    resolveCloudAudio(book, true, null);
                }));
        row2.addView(rootBtn, weightLp(0));
        boolean hasManual = prefs().getString(
                "cloud_audio_manual_" + bookKey, null) != null;
        Button manualBtn = smallButton(
                hasManual ? "取消手动对应" : "手动对应本书");
        manualBtn.setOnClickListener(v -> {
            if (hasManual) {
                prefs().edit()
                        .remove("cloud_audio_manual_" + bookKey)
                        .remove("cloud_audio_manual_path_" + bookKey)
                        .apply();
                toast("已取消手动对应，恢复自动查找");
                resolveCloudAudio(book, true, null);
                if (packDialog != null) packDialog.dismiss();
                showAudioPackDialog(book);
            } else {
                showCloudFolderPicker("手动对应《" + book.title + "》",
                        "进入这本书音频所在的文件夹确认，"
                                + "里面应是 001-…mp3 散装章节。",
                        (id, path) -> {
                            prefs().edit()
                                    .putString("cloud_audio_manual_"
                                            + bookKey, id)
                                    .putString(
                                            "cloud_audio_manual_path_"
                                                    + bookKey, path)
                                    .apply();
                            toast("已手动对应：" + path);
                            resolveCloudAudio(book, true, null);
                            if (packDialog != null) {
                                packDialog.dismiss();
                            }
                            showAudioPackDialog(book);
                        });
            }
        });
        row2.addView(manualBtn, weightLp(8));
        if (CloudAudio.cacheSize(TtsService.cloudBaseDir(this),
                bookKey) > 0) {
            Button clearBtn = smallButton("清网盘缓存");
            clearBtn.setOnClickListener(v ->
                    confirmClearCloudCache(book));
            row2.addView(clearBtn, weightLp(8));
        }

        if (!packDialogChapters.isEmpty()) {
            packNowTitle = text("", 14, Ui.TEXT, true);
            packNowTitle.setPadding(0, dp(14), 0, dp(2));
            packNowTitle.setSingleLine(true);
            packNowTitle.setEllipsize(
                    android.text.TextUtils.TruncateAt.END);
            box.addView(packNowTitle);
            packSeek = new SeekBar(this);
            packSeek.setMax(1000);
            packSeek.setOnSeekBarChangeListener(
                    new SeekBar.OnSeekBarChangeListener() {
                        @Override public void onProgressChanged(
                                SeekBar sb, int p, boolean fromUser) {
                            if (fromUser && packServiceActive(bookKey)) {
                                long dur = TtsService.instance
                                        .packDurationMs();
                                // 连接中时长未知：不按 0 算目标，
                                // 免得松手 seek 到 0 清掉断点
                                packTime.setText(dur > 0
                                        ? formatMs(dur * p / 1000)
                                                + " / " + formatMs(dur)
                                        : "正在连接，稍等再拖…");
                            }
                        }
                        @Override public void onStartTrackingTouch(
                                SeekBar sb) {
                            packSeekDragging = true;
                        }
                        @Override public void onStopTrackingTouch(
                                SeekBar sb) {
                            packSeekDragging = false;
                            if (packServiceActive(bookKey)) {
                                long dur = TtsService.instance
                                        .packDurationMs();
                                if (dur <= 0) {
                                    // 还在连接网盘、时长未知：
                                    // 这次拖动不 seek、不清断点，
                                    // 出声后再拖（记住比例待备好
                                    // 再跳更易串章/串操作，不取）
                                    toast("正在连接网盘音频，"
                                            + "出声后再拖进度");
                                    syncPackDialogControls(bookKey);
                                    return;
                                }
                                TtsService.seekPackTo(
                                        NovelActivity.this,
                                        dur * sb.getProgress() / 1000);
                            }
                        }
                    });
            box.addView(packSeek);
            packTime = text("0:00 / 0:00", 12, Ui.MUTED, false);
            box.addView(packTime);
            LinearLayout controls = new LinearLayout(this);
            controls.setOrientation(LinearLayout.HORIZONTAL);
            controls.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams controlsLp =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            controlsLp.topMargin = dp(4);
            box.addView(controls, controlsLp);
            Button prevBtn = smallButton("⏮ 上一章");
            prevBtn.setOnClickListener(v -> {
                if (packServiceActive(bookKey)) {
                    TtsService.command(this, TtsService.ACTION_PREV);
                }
            });
            controls.addView(prevBtn, weightLp(0));
            packPlayBtn = smallButton("▶");
            packPlayBtn.setOnClickListener(v -> {
                if (packServiceActive(bookKey)) {
                    TtsService.command(this, TtsService.ACTION_TOGGLE);
                } else {
                    int start = 0;
                    if (lastFile != null) {
                        for (int i = 0;
                                i < packDialogChapters.size(); i++) {
                            if (packDialogChapters.get(i).file
                                    .equals(lastFile)) {
                                start = i;
                                break;
                            }
                        }
                    }
                    playPackChapter(book, start);
                }
            });
            controls.addView(packPlayBtn, weightLp(8));
            Button nextBtn = smallButton("下一章 ⏭");
            nextBtn.setOnClickListener(v -> {
                if (packServiceActive(bookKey)) {
                    TtsService.command(this, TtsService.ACTION_NEXT);
                }
            });
            controls.addView(nextBtn, weightLp(8));
            LinearLayout seekRow = new LinearLayout(this);
            seekRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams seekRowLp =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            seekRowLp.topMargin = dp(8);
            box.addView(seekRow, seekRowLp);
            Button rewBtn = smallButton("⏪ -5秒");
            rewBtn.setOnClickListener(v -> {
                if (packServiceActive(bookKey)) {
                    TtsService.command(this, TtsService.ACTION_REWIND);
                }
            });
            seekRow.addView(rewBtn, weightLp(0));
            Button fwdBtn = smallButton("+5秒 ⏩");
            fwdBtn.setOnClickListener(v -> {
                if (packServiceActive(bookKey)) {
                    TtsService.command(this, TtsService.ACTION_FORWARD);
                }
            });
            seekRow.addView(fwdBtn, weightLp(8));

            TextView speedLabel = text("", 13, Ui.TEXT, true);
            speedLabel.setPadding(0, dp(10), 0, 0);
            box.addView(speedLabel);
            SeekBar speedSeek = new SeekBar(this);
            speedSeek.setMax(15);
            speedSeek.setProgress(
                    Math.round((TtsService.speed(this) - 0.5f) * 10));
            Runnable refreshSpeed = () -> speedLabel.setText("倍速 "
                    + String.format(Locale.US, "%.1f",
                            0.5f + speedSeek.getProgress() * 0.1f) + "x");
            speedSeek.setOnSeekBarChangeListener(
                    new SeekBar.OnSeekBarChangeListener() {
                        @Override public void onProgressChanged(
                                SeekBar sb, int p, boolean fromUser) {
                            refreshSpeed.run();
                            TtsService.setSpeed(NovelActivity.this,
                                    0.5f + p * 0.1f);
                            if (TtsService.instance != null) {
                                TtsService.command(NovelActivity.this,
                                        TtsService.ACTION_APPLY_SPEED);
                            }
                        }
                        @Override public void onStartTrackingTouch(
                                SeekBar sb) { }
                        @Override public void onStopTrackingTouch(
                                SeekBar sb) { }
                    });
            refreshSpeed.run();
            box.addView(speedSeek);

            ListView list = new ListView(this);
            list.setDivider(new android.graphics.drawable.ColorDrawable(
                    Color.parseColor("#3A4656")));
            list.setDividerHeight(Math.max(1, dp(1)));
            packAdapter = new BaseAdapter() {
                @Override public int getCount() {
                    return packDialogChapters.size();
                }
                @Override public Object getItem(int p) { return p; }
                @Override public long getItemId(int p) { return p; }
                @Override public View getView(int position, View convert,
                        ViewGroup parent) {
                    AudioPack.Chapter ch =
                            packDialogChapters.get(position);
                    boolean active = packServiceActive(bookKey)
                            && TtsService.instance.packIndex() == position;
                    StringBuilder label = new StringBuilder();
                    label.append(active ? "▶ " : "")
                            .append(position + 1).append(". ")
                            .append(ch.title);
                    if (TtsService.loadPackDone(
                            NovelActivity.this, bookKey)
                            .contains(ch.file)) {
                        label.append("  ✓ 已听完");
                    } else {
                        long[] pos = TtsService.loadPackPos(
                                NovelActivity.this, bookKey)
                                .get(ch.file);
                        if (pos != null && pos[0] > 5000) {
                            label.append("  听到 ")
                                    .append(formatMs(pos[0]));
                            if (pos[1] > 0) {
                                label.append(" / ")
                                        .append(formatMs(pos[1]));
                            }
                        }
                    }
                    if (ch.file.equals(TtsService.lastPackChapter(
                            NovelActivity.this, bookKey)) && !active) {
                        label.append("  · 上次听到这里");
                    }
                    if (ch.cloudCached) {
                        label.append("  · 网盘·已缓存");
                    } else if (ch.cloudFileId != null) {
                        label.append("  · 网盘");
                    }
                    TextView rowView = text(label.toString(), 15,
                            active ? Ui.ACCENT : Ui.TEXT, active);
                    rowView.setPadding(dp(6), dp(13), dp(6), dp(13));
                    return rowView;
                }
            };
            list.setAdapter(packAdapter);
            list.setOnItemClickListener((parent, view, position, id) ->
                    playPackChapter(book, position));
            LinearLayout.LayoutParams listLp =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(300));
            listLp.topMargin = dp(8);
            box.addView(list, listLp);
            int scrollTo = 0;
            if (packServiceActive(bookKey)) {
                scrollTo = TtsService.instance.packIndex();
            } else if (lastFile != null) {
                for (int i = 0; i < packDialogChapters.size(); i++) {
                    if (packDialogChapters.get(i).file.equals(lastFile)) {
                        scrollTo = i;
                        break;
                    }
                }
            }
            final int target = scrollTo;
            list.post(() -> list.setSelection(
                    Math.max(0, target - 2)));
            syncPackDialogControls(bookKey);
        }

        packDialog = new AlertDialog.Builder(this)
                .setTitle("🎧 音频章节 · " + book.title)
                .setView(box)
                .setNegativeButton("关闭", null)
                .show();
        // 打开音频入口就后台核对网盘音频（刚找过则跳过），
        // 找到后列表自动刷新，不用用户选文件夹或导入
        resolveCloudAudio(book, false, null);
    }

    private void syncPackDialogControls(String bookKey) {
        if (packNowTitle == null) return;
        if (packServiceActive(bookKey)) {
            TtsService svc = TtsService.instance;
            packNowTitle.setText("正在听：" + svc.packChapterTitle());
            packPlayBtn.setText(svc.isPlaying() ? "⏸" : "▶");
            long dur = svc.packDurationMs();
            long pos = svc.packPositionMs();
            if (!packSeekDragging && dur > 0) {
                packSeek.setProgress((int) (pos * 1000 / dur));
            }
            packTime.setText(dur > 0
                    ? formatMs(pos) + " / " + formatMs(dur)
                    : "正在连接网盘音频…");
        } else {
            String lastFile = TtsService.lastPackChapter(this, bookKey);
            String lastTitle = null;
            long[] lastPos = null;
            for (AudioPack.Chapter ch : packDialogChapters) {
                if (ch.file.equals(lastFile)) {
                    lastTitle = ch.title;
                    lastPos = TtsService.loadPackPos(this, bookKey)
                            .get(ch.file);
                }
            }
            packNowTitle.setText(lastTitle == null
                    ? "点下面任意一章开始听"
                    : "上次听到：" + lastTitle);
            packPlayBtn.setText("▶ 继续听");
            if (lastPos != null && lastPos[1] > 0) {
                packSeek.setProgress(
                        (int) (lastPos[0] * 1000 / lastPos[1]));
                packTime.setText(formatMs(lastPos[0]) + " / "
                        + formatMs(lastPos[1]));
            } else {
                packSeek.setProgress(0);
                packTime.setText("0:00 / 0:00");
            }
        }
    }

    private interface CloudFolderPick {
        void onPick(String folderId, String path);
    }

    /** 网盘文件夹浏览器（选音频根/手动对应共用）：逐级进入，
     *  返回/取消不改原选择，确认才回调。 */
    private void showCloudFolderPicker(String title, String hint,
            CloudFolderPick pick) {
        if (client == null) {
            toast("云盘还没登录，先回视频页登录");
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        TextView hintView = text(hint, 13, Ui.MUTED, false);
        box.addView(hintView);
        LinearLayout pathRow = new LinearLayout(this);
        pathRow.setOrientation(LinearLayout.HORIZONTAL);
        pathRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams pathLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pathLp.topMargin = dp(8);
        box.addView(pathRow, pathLp);
        final java.util.ArrayDeque<String[]> stack =
                new java.util.ArrayDeque<>();
        final String[] curId = {"/"};
        final String[] curPath = {""};
        final List<YunClient.Entry> folders = new ArrayList<>();
        TextView pathView = text("根目录", 14, Ui.TEXT, true);
        pathView.setSingleLine(true);
        pathView.setEllipsize(android.text.TextUtils.TruncateAt.START);
        Button upBtn = smallButton("‹ 上级");
        pathRow.addView(upBtn);
        pathView.setPadding(dp(10), 0, 0, 0);
        pathRow.addView(pathView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView status = text("", 13, Ui.MUTED, false);
        status.setPadding(dp(2), dp(8), dp(2), dp(8));
        box.addView(status);
        ListView list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(
                Color.parseColor("#3A4656")));
        list.setDividerHeight(Math.max(1, dp(1)));
        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return folders.size(); }
            @Override public Object getItem(int p) { return p; }
            @Override public long getItemId(int p) { return p; }
            @Override public View getView(int position, View convert,
                    ViewGroup parent) {
                TextView row = text("📁  " + folders.get(position).name,
                        15, Ui.TEXT, false);
                row.setPadding(dp(6), dp(13), dp(6), dp(13));
                return row;
            }
        };
        list.setAdapter(adapter);
        box.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));
        final Runnable[] load = new Runnable[1];
        load[0] = () -> {
            pathView.setText(curPath[0].isEmpty()
                    ? "根目录" : curPath[0]);
            status.setText("正在读取…");
            folders.clear();
            adapter.notifyDataSetChanged();
            final String folderId = curId[0];
            ioPool.execute(() -> {
                try {
                    List<YunClient.Entry> found = new ArrayList<>();
                    int audios = 0;
                    int images = 0;
                    for (YunClient.Entry e
                            : client.listEntries(folderId)) {
                        if (e.folder) found.add(e);
                        else if (AudioPack.isAudio(e.name)) audios++;
                        else if (MangaActivity.isImage(e.name)) images++;
                    }
                    Collections.sort(found, (a, b) ->
                            MangaActivity.naturalCompare(a.name, b.name));
                    final int audioCount = audios;
                    final int imageCount = images;
                    runOnUiThread(() -> {
                        if (!folderId.equals(curId[0])) return;
                        folders.clear();
                        folders.addAll(found);
                        adapter.notifyDataSetChanged();
                        status.setText("本层 " + found.size()
                                + " 个文件夹"
                                + (audioCount > 0 ? "，" + audioCount
                                        + " 个音频文件" : "")
                                + (imageCount > 0 ? "，" + imageCount
                                        + " 张图片" : ""));
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        if (!folderId.equals(curId[0])) return;
                        status.setText("读取失败（点这里看完整信息）："
                                + e.getMessage());
                        status.setOnClickListener(v ->
                                showCopyableError("读取网盘文件夹失败",
                                        String.valueOf(e.getMessage())));
                    });
                }
            });
        };
        upBtn.setOnClickListener(v -> {
            if (!stack.isEmpty()) {
                String[] parent = stack.pop();
                curId[0] = parent[0];
                curPath[0] = parent[1];
                load[0].run();
            } else {
                toast("已经在云盘根目录了");
            }
        });
        list.setOnItemClickListener((parent, view, position, id) -> {
            YunClient.Entry e = folders.get(position);
            stack.push(new String[]{curId[0], curPath[0]});
            curId[0] = e.fileId;
            curPath[0] = curPath[0].isEmpty()
                    ? e.name : curPath[0] + "/" + e.name;
            load[0].run();
        });
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("就用这个文件夹", (d, w) -> {
                    if ("/".equals(curId[0])) {
                        toast("先进入目标文件夹再确认");
                        return;
                    }
                    pick.onPick(curId[0], curPath[0]);
                })
                .show();
        load[0].run();
    }

    private void confirmClearCloudCache(Book book) {
        final String bookKey = packKeyOf(book);
        long size = CloudAudio.cacheSize(
                TtsService.cloudBaseDir(this), bookKey);
        new AlertDialog.Builder(this)
                .setTitle("清除网盘音频缓存")
                .setMessage("清除《" + book.title + "》已缓存的网盘"
                        + "音频（占用 " + VideoCache.formatBytes(size)
                        + "）？章节列表和听书进度保留，之后点章"
                        + "重新流式播放并缓存。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清除", (d, w) -> {
                    if (packServiceActive(bookKey)) {
                        TtsService.command(this, TtsService.ACTION_STOP);
                    }
                    ioPool.execute(() -> {
                        long freed = CloudAudio.clearCache(
                                TtsService.cloudBaseDir(this), bookKey);
                        TtsService.refreshPackIfLoaded(bookKey);
                        runOnUiThread(() -> {
                            toast("已清除缓存 "
                                    + VideoCache.formatBytes(freed));
                            if (packDialog != null
                                    && packDialog.isShowing()) {
                                packDialog.dismiss();
                            }
                            showAudioPackDialog(book);
                        });
                    });
                })
                .show();
    }


    private void onPackStateUi(String bookKey, int index,
            boolean playing, long posMs, long durMs, String status) {
        runOnUiThread(() -> {
            // 播放失败把完整原因弹出来可复制，不静默失败；
            // 同一条失败只弹一次，恢复播放后清掉
            if (status != null && (status.startsWith("网盘音频失败")
                    || status.startsWith("音频播放失败"))) {
                boolean visible = (packDialog != null
                        && packDialog.isShowing())
                        || (screen == Screen.READER
                                && host.hasWindowFocus());
                if (visible && !status.equals(lastPackErrorShown)) {
                    lastPackErrorShown = status;
                    showCopyableError("音频播放失败", status
                            + "\n\n断点已保留，点继续可重试。");
                }
            } else if ("播放中".equals(status)) {
                lastPackErrorShown = "";
            }
            if (currentBook != null && screen == Screen.READER
                    && packKeyOf(currentBook).equals(bookKey)) {
                if ("已停止".equals(status)
                        || "全部听完".equals(status)) {
                    setBallActive(false, true, false, "", -1f);
                } else {
                    String title = TtsService.instance == null ? ""
                            : TtsService.instance.packChapterTitle();
                    String label = "🎧 " + title
                            + (durMs > 0
                                    ? "  " + formatMs(posMs)
                                            + " / " + formatMs(durMs)
                                    : "")
                            + (status == null || status.isEmpty()
                                    || "播放中".equals(status)
                                    ? "" : " · " + status);
                    setBallActive(true, true, playing, label,
                            durMs > 0 ? (float) posMs / durMs : -1f);
                }
            }
            if (packDialog != null && packDialog.isShowing()
                    && bookKey.equals(packDialogBookKey)) {
                if ("已停止".equals(status)) {
                    syncPackDialogControls(bookKey);
                } else if (packNowTitle != null) {
                    String title = TtsService.instance == null ? ""
                            : TtsService.instance.packChapterTitle();
                    packNowTitle.setText("正在听：" + title
                            + (status == null || status.isEmpty()
                                    || "播放中".equals(status)
                                    ? "" : " · " + status));
                    packPlayBtn.setText(playing ? "⏸" : "▶");
                    if (!packSeekDragging && durMs > 0) {
                        packSeek.setProgress(
                                (int) (posMs * 1000 / durMs));
                    }
                    packTime.setText(formatMs(posMs) + " / "
                            + formatMs(durMs));
                }
                if (packAdapter != null && packDialogBook != null) {
                    // 章节切换或有新章缓存完后刷新列表标记
                    List<AudioPack.Chapter> fresh =
                            unifiedChapters(packDialogBook);
                    int sig = CloudAudio.cachedCount(fresh);
                    if (index != lastPackUiIndex || sig != lastCachedSig
                            || fresh.size()
                                    != packDialogChapters.size()) {
                        lastPackUiIndex = index;
                        lastCachedSig = sig;
                        packDialogChapters = fresh;
                        packAdapter.notifyDataSetChanged();
                        refreshPackHeader(packDialogBook);
                    }
                }
            }
        });
    }

    private void showReaderSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        TextView label = text("字号 " + (int) fontSize, 14, Ui.TEXT, false);
        box.addView(label);
        SeekBar seek = new SeekBar(this);
        seek.setMax(16); // 14..30
        seek.setProgress(Math.max(0, Math.min(16,
                Math.round(fontSize) - 14)));
        final int[] fontAnchor = {-1, 0};
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress,
                                          boolean fromUser) {
                fontSize = 14f + progress;
                label.setText("字号 " + (int) fontSize);
                readerText.setTextSize(fontSize);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {
                // 改字号前锚定当前可见字符，改完滚回同一处
                int offset = topCharOffset();
                if (offset >= 0 && !winBlocks.isEmpty()) {
                    NovelWindow.Block block = winBlocks.get(
                            NovelWindow.blockIndexAt(winBlocks, offset));
                    fontAnchor[0] = block.chapter;
                    fontAnchor[1] = offset - block.titleStart;
                }
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                prefs().edit().putFloat("novel_font_size", fontSize).apply();
                if (fontAnchor[0] >= 0) {
                    readerText.post(() -> {
                        NovelWindow.Block block =
                                NovelWindow.blockForChapter(winBlocks,
                                        fontAnchor[0]);
                        if (block != null) {
                            scrollToCharOffset(
                                    block.titleStart + fontAnchor[1],
                                    -dp(72));
                        }
                    });
                }
            }
        });
        box.addView(seek);
        String[] themes = {"深色", "纸色", "护眼绿"};
        new AlertDialog.Builder(this)
                .setTitle("阅读设置")
                .setView(box)
                .setItems(themes, (d, which) -> {
                    theme = which;
                    prefs().edit().putInt("novel_theme", theme).apply();
                    float fraction = currentScrollFraction();
                    buildReader();
                    showChapter(chapterIndex, fraction);
                })
                .setPositiveButton("完成", null)
                .show();
    }

    /** 当前章内比例（书签/主题切换/清高亮恢复位置共用）。 */
    private float currentScrollFraction() {
        if (readerScroll == null) return 0f;
        updateCurrentFromScroll();
        return currentChapterFraction();
    }

    public void onBackPressed() {
        if (screen == Screen.READER) {
            saveProgress();
            if ("recent".equals(prefs().getString(
                    "novel_sort_mode", "title"))) {
                libraryScrollPos = 0;
                libraryScrollOffset = 0;
                saveLibraryScroll();
            }
            showLibrary();
        } else if (screen == Screen.PICK_ROOT) {
            if (!folderStack.isEmpty()) {
                String[] parent = folderStack.pop();
                browseId = parent[0];
                browsePath = parent[1];
                loadBrowse();
            } else {
                exitPickRoot();
            }
        } else {
            finish();
        }
    }

    // ---------------- 文件读取 ----------------
    private String readBookText(File file, String name) throws Exception {
        byte[] bytes = readAll(file);
        if (name.toLowerCase(Locale.ROOT).endsWith(".epub")) {
            return readEpub(bytes);
        }
        return decodeText(bytes);
    }

    private byte[] readAll(File file) throws Exception {
        try (InputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            return out.toByteArray();
        }
    }

    /** 编码探测：BOM -> UTF-8 严格解码 -> GB18030 兜底。 */
    static String decodeText(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3,
                    StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, StandardCharsets.UTF_16LE);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("GB18030"));
        }
    }

    private String readEpub(byte[] bytes) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (ZipInputStream zip = new ZipInputStream(
                new java.io.ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            List<String[]> htmlFiles = new ArrayList<>();
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (name.endsWith(".html") || name.endsWith(".xhtml")
                        || name.endsWith(".htm")) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[32 * 1024];
                    int read;
                    while ((read = zip.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                    htmlFiles.add(new String[]{entry.getName(),
                            decodeText(out.toByteArray())});
                }
            }
            Collections.sort(htmlFiles, (a, b) ->
                    MangaActivity.naturalCompare(a[0], b[0]));
            for (String[] html : htmlFiles) {
                sb.append(htmlToText(html[1])).append("\n\n");
            }
        }
        return sb.toString();
    }

    static String htmlToText(String html) {
        String text = html
                .replaceAll("(?is)<script.*?</script>", "")
                .replaceAll("(?is)<style.*?</style>", "")
                .replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</(p|div|h[1-6]|li|tr)>", "\n\n")
                .replaceAll("<[^>]+>", "");
        return text.replace("&nbsp;", " ")
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&amp;", "&")
                .replaceAll("\n{3,}", "\n\n")
                .trim();
    }

    private File downloadFile(String fileId, File dir) throws Exception {
        return downloadFile(fileId, dir, false);
    }

    private File downloadFile(String fileId, File dir, boolean force)
            throws Exception {
        if (!dir.exists()) dir.mkdirs();
        // 同一文件并发下载串行化：多本书共用一张源图时
        // 不再互相覆盖临时文件导致花屏
        Object lock = downloadLocks.computeIfAbsent(
                dir.getPath() + "/" + fileId, k -> new Object());
        synchronized (lock) {
            File target = new File(dir, MangaActivity.sha1(fileId));
            if (!force && target.exists() && target.length() > 0) {
                return target;
            }
            Exception last = null;
            for (String url : client.downloadUrls(fileId)) {
                File tmp = new File(dir, MangaActivity.sha1(fileId)
                        + ".tmp" + Thread.currentThread().getId()
                        + "-" + System.nanoTime());
                try {
                    HttpURLConnection conn =
                            (HttpURLConnection) new URL(url).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(120000);
                    conn.setRequestProperty("User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                                    + "AppleWebKit/537.36 Chrome/120 Safari/537.36");
                    conn.setRequestProperty("Referer", "https://yun.139.com/");
                    int code = conn.getResponseCode();
                    if (code < 200 || code >= 300) {
                        throw new Exception("HTTP " + code);
                    }
                    long expected = conn.getContentLengthLong();
                    long total = 0;
                    try (InputStream in = conn.getInputStream();
                         FileOutputStream out = new FileOutputStream(tmp)) {
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            out.write(buffer, 0, read);
                            total += read;
                        }
                        out.flush();
                    }
                    if (total == 0) throw new Exception("下载到空文件");
                    if (expected > 0 && total != expected) {
                        throw new Exception("下载不完整 " + total
                                + "/" + expected);
                    }
                    if (target.exists()) target.delete();
                    if (!tmp.renameTo(target)) {
                        throw new Exception("缓存保存失败");
                    }
                    return target;
                } catch (Exception e) {
                    tmp.delete();
                    last = e;
                }
            }
            throw last == null ? new Exception("拿不到文件直链") : last;
        }
    }

    private Bitmap decodeSampled(File file, int maxWidth) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        if (bounds.outWidth <= 0) return null;
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        return BitmapFactory.decodeFile(file.getPath(), options);
    }

    private File coverDir() {
        File dir = new File(getFilesDir(), "novel-covers");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File bookDir() {
        File dir = new File(getFilesDir(), "novel-books");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void deleteChildren(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
    }

    // ---------------- 工具 ----------------
    static boolean isNovel(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".txt") || n.endsWith(".epub");
    }

    private String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private String progressKey(Book book) {
        return "novel_prog_" + MangaActivity.sha1(book.entry.fileId);
    }


    private String[] savedProgress(Book book) {
        String value = prefs().getString(progressKey(book), null);
        if (value == null) return null;
        String[] parts = value.split("\\|");
        return parts.length >= 4 ? parts : null;
    }

    private String progressLabel(Book book) {
        String[] saved = savedProgress(book);
        if (saved == null) return "";
        int chapterIndex = parseInt(saved[0]);
        int total = parseInt(saved[2]);
        float ratio = parseFloat(saved[1]);
        if (total > 0 && chapterIndex >= total - 1 && ratio > 0.95f) {
            return "已看完";
        }
        int percent = total > 0
                ? Math.max(1, Math.min(99, Math.round(
                        (chapterIndex + ratio) * 100f / total)))
                : 1;
        return "已读 " + percent + "%";
    }

    private int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private float parseFloat(String s) {
        try {
            return Float.parseFloat(s);
        } catch (Exception e) {
            return 0f;
        }
    }
}
