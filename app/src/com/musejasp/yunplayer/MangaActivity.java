package com.musejasp.yunplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 漫画页：漫画根目录 -> 每部漫画一个文件夹（封面取第一页）-> 阅读器。
 * 阅读器两种模式：条漫上下连续滚动（默认）、单页左右翻。
 * 图片按 fileId 缓存在本地，预取后面几页；阅读进度按漫画记住。
 */
public class MangaActivity extends PageController {
    private YunClient client;
    private final ExecutorService ioPool = Executors.newFixedThreadPool(4);
    /** 封面队列：可见区优先、不可见限并发，与打开漫画的 openPool 分开。 */
    private final PriorityTasks coverTasks =
            new PriorityTasks(3, 1, "manga-cover");
    private final Set<String> visibleCoverIds =
            ConcurrentHashMap.newKeySet();
    private final Set<String> nearCoverIds = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> coverFailedAt =
            new ConcurrentHashMap<>();
    /** 打开漫画专用线程：不能和封面/页面下载共用队列，
     *  否则点漫画会被几百个封面任务堵在后面进不去。 */
    private final ExecutorService openPool =
            Executors.newSingleThreadExecutor();
    /** 阅读页下载专用，和封面队列分开，翻页不被封面堵。 */
    private final ExecutorService pagePool =
            Executors.newFixedThreadPool(4);
    /** 同一页正在下载时后来者的回调也要排队，不能丢弃（否则翻到该页会一直停在加载中）。 */
    private final Map<String, List<BitmapCallback>> pendingCallbacks =
            new HashMap<>();
    private final Map<String, Bitmap> bitmapCache =
            Collections.synchronizedMap(new LinkedHashMap<String, Bitmap>(
                    32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, Bitmap> eldest) {
                    return size() > 28;
                }
            });
    private final Map<String, Float> aspects = new ConcurrentHashMap<>();

    private enum Screen { PICK_ROOT, LIBRARY, CHAPTERS, READER }
    private int openToken = 0;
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
    private List<YunClient.Entry> comics = new ArrayList<>();
    /** 合并后的漫画 fileId -> 章节文件夹列表。 */
    private final Map<String, List<YunClient.Entry>> mergedGroups =
            new HashMap<>();
    private final List<YunClient.Entry> shownComics = new ArrayList<>();
    private BaseAdapter libraryAdapter;
    private GridView libraryGrid;
    private View cachedLibraryRoot;
    private View cachedChaptersRoot;
    private String cachedChaptersComicId;
    private BaseAdapter chaptersAdapter;
    private GridView chaptersGrid;
    private boolean pendingLibraryRestore = true;
    private int libraryScrollPos = 0;
    private int frozenLibraryPos = 0;
    private int frozenLibraryOffset = 0;
    private int libraryScrollOffset = 0;
    private int chapterScrollPos = 0;
    private final java.util.Set<Integer> animatedChapterCards =
            new java.util.HashSet<>();
    private TextView libraryStatus;
    private String query = "";
    private boolean sortByRecent = false;

    // 章节/阅读
    private YunClient.Entry currentComic;
    private List<YunClient.Entry> chapters = new ArrayList<>();
    private int chapterIndex = -1;
    private boolean cameFromChapters = false;
    private List<YunClient.Entry> pages = new ArrayList<>();
    private int currentPage = 0;
    private boolean pageMode;
    private ListView readerList;
    private BaseAdapter readerAdapter;
    private ZoomImageView pageImage;
    private FrameLayout readerRoot;
    private FrameLayout zoomOverlay;
    private TextView pageLabel;
    private SeekBar pageSeek;
    private LinearLayout readerBars;
    private boolean barsVisible = true;
    private boolean seekFromUser = false;
    /** 流式列目录还没补齐：此时 pages 只是子集，下标不等于真实页码，
     *  不能按下标恢复/保存进度，等补齐后一次性定位。 */
    private boolean pagesIncomplete = false;
    /** 补齐后要跳到的保存页码（-1 无）；用户先手动翻页则取消。 */
    private int pendingResumePage = -1;
    private String pendingResumePageId;
    /** 用户已手动翻/滚过：补齐后不再自动跳到第一页。 */
    private boolean readerUserMoved = false;
    private boolean readerFreshOpen = false;
    private int readerScrollState = AbsListView.OnScrollListener
            .SCROLL_STATE_IDLE;
    private int zoomPageIndex = -1;
    private String zoomPageId = null;
    private TextView zoomLabel;

    public MangaActivity(MainActivity host) {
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

    @Override
    protected void onInit() {
        pageMode = prefs().getInt("manga_mode", 0) == 1;
        libraryScrollPos = prefs().getInt("manga_library_scroll_pos", 0);
        libraryScrollOffset = prefs().getInt(
                "manga_library_scroll_offset", 0);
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
        if (prefs().getString("manga_root_id", null) == null) {
            showPickRoot();
        } else {
            showLibrary();
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("yunplayer", MODE_PRIVATE);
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

    /** 底部三页签：视频 | 漫画 | 小说。 */
    private TabBarView tabBarView;

    private View tabBar(boolean mangaActive) {
        tabBarView = new TabBarView(this, 1, this::switchToTab);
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
                .putInt("manga_library_scroll_pos", libraryScrollPos)
                .putInt("manga_library_scroll_offset", libraryScrollOffset)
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

    private float tabSwipeDownX;
    private android.widget.ImageView adjacentSnapshot;
    private int adjacentTab = -1;
    private float tabSwipeDownY;


    // ---------------- 选漫画根目录 ----------------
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
        TextView pickTitle = text("选择漫画文件夹", 22, Ui.TEXT, true);
        pickTitle.setPadding(dp(10), 0, 0, 0);
        pickTitleRow.addView(pickTitle);
        root.addView(pickTitleRow);
        TextView hint = text("进入装漫画的那个文件夹（里面是一部部漫画的文件夹），"
                + "然后点下面的按钮确认。", 13, Ui.MUTED, false);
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
                row.setBackground(Ui.card(MangaActivity.this));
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
        Button confirm = smallButton("就用这个文件夹放漫画");
        confirm.setBackground(Ui.primaryButton(this));
        confirm.setTextColor(Ui.ON_ACCENT);
        confirm.setTextSize(15);
        confirm.setOnClickListener(v -> {
            if ("/".equals(browseId)) {
                toast("先进入装漫画的文件夹再确认");
                return;
            }
            prefs().edit()
                    .putString("manga_root_id", browseId)
                    .putString("manga_root_name", browsePath)
                    .apply();
            // 换了文件夹：旧书架视图和数据作废，否则会一直显示旧文件夹
            cachedLibraryRoot = null;
            cachedChaptersRoot = null;
            comics = new ArrayList<>();
            shownComics.clear();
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
        if (prefs().getString("manga_root_id", null) != null) {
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
                int images = 0;
                for (YunClient.Entry e : client.listEntries(folderId)) {
                    if (e.folder) folders.add(e);
                    else if (isImage(e.name)) images++;
                }
                Collections.sort(folders, (a, b) -> naturalCompare(a.name, b.name));
                final int imageCount = images;
                runOnUiThread(() -> {
                    if (!folderId.equals(browseId)) return;
                    browseFolders = folders;
                    browseAdapter.notifyDataSetChanged();
                    browseStatus.setText("本层 " + folders.size() + " 个文件夹"
                            + (imageCount > 0
                                    ? "，" + imageCount + " 张图片" : ""));
                });
            } catch (Exception e) {
                runOnUiThread(() -> browseStatus.setText(
                        "读取失败：" + e.getMessage()));
            }
        });
    }

    // ---------------- 书架 ----------------
    private LinearLayout pageRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(Ui.pageBackground());
        root.setPadding(dp(14), dp(14), dp(14), dp(8));
        return root;
    }

    /** 书架显示后预先存一份快照，第一次左右拖时相邻页就贴得上，不露黑边。 */
    private void precaptureSnapshot() {
        View root = cachedLibraryRoot;
        if (root == null) return;
        root.postDelayed(() -> {
        }, 700);
    }

    private void showLibrary() {
        // 离开阅读器/章节层即作废未完成的流式打开，
        // 后台回调不能再弹 toast 或改已离开的视图
        openToken++;
        screen = Screen.LIBRARY;
        if (cachedLibraryRoot != null) {
            // 复用已有书架视图，滚动位置原样保留（同视频页做法）
            if (cachedLibraryRoot.getParent() instanceof ViewGroup) {
                ((ViewGroup) cachedLibraryRoot.getParent())
                        .removeView(cachedLibraryRoot);
            }
            cachedLibraryRoot.setTranslationX(0f);
            setContentView(cachedLibraryRoot);
            // 返回书架不播入场动画，避免缩放布局吞掉位置恢复
            cachedLibraryRoot.setAlpha(1f);
            cachedLibraryRoot.setScaleX(1f);
            cachedLibraryRoot.setScaleY(1f);
            if (libraryAdapter != null) {
                libraryAdapter.notifyDataSetChanged();
            }
            restoreLibraryPosition();
            precaptureSnapshot();
            return;
        }
        LinearLayout root = pageRoot();
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text("漫画", 26, Ui.TEXT, true));
        String rootName = prefs().getString("manga_root_name", "");
        TextView sub = text("  " + rootName, 12, Ui.MUTED, false);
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
        random.setOnClickListener(v -> showRandomComic());
        actions.addView(random, weightLp(0));
        Button refresh = smallButton("刷新");
        refresh.setOnClickListener(v -> loadLibrary(false));
        refresh.setOnLongClickListener(v -> {
            toast("全量刷新：重新核对漫画文件夹");
            loadLibrary(true);
            return true;
        });
        actions.addView(refresh, weightLp(8));
        Button sort = smallButton(sortByRecent ? "最近阅读" : "按名称");
        sort.setOnClickListener(v -> {
            sortByRecent = !sortByRecent;
            sort.setText(sortByRecent ? "最近阅读" : "按名称");
            applyComicFilter();
            if (libraryGrid != null) libraryGrid.setSelection(0);
        });
        actions.addView(sort, weightLp(8));
        Button change = smallButton("换文件夹");
        change.setOnClickListener(v -> showPickRoot());
        actions.addView(change, weightLp(8));
        Button clear = smallButton("清缓存");
        clear.setOnClickListener(v -> confirmClearCache());
        actions.addView(clear, weightLp(8));

        EditText search = new EditText(this);
        search.setHint("搜索漫画名");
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
                applyComicFilter();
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
            @Override public int getCount() { return shownComics.size(); }
            @Override public Object getItem(int p) { return p; }
            @Override public long getItemId(int p) { return p; }
            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                return comicCard(shownComics.get(position));
            }
        };
        grid.setAdapter(libraryAdapter);
        libraryGrid = grid;
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int state) { }
            @Override
            public void onScroll(AbsListView view, int first,
                    int visibleCount, int total) {
                updateVisibleCovers(first, visibleCount, shownComics);
            }
        });
        grid.post(() -> grid.setSelectionFromTop(libraryScrollPos,
                libraryScrollOffset));
        grid.setOnItemClickListener((p, v, position, id) -> {
            libraryScrollPos = grid.getFirstVisiblePosition();
            View first = grid.getChildAt(0);
            libraryScrollOffset = first == null ? 0 : first.getTop();
            frozenLibraryPos = libraryScrollPos;
            frozenLibraryOffset = libraryScrollOffset;
            saveLibraryScroll();
            openComic(shownComics.get(position));
        });
        root.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        cachedLibraryRoot = root;
        setContentView(root);
        precaptureSnapshot();
        if (!comics.isEmpty()) {
            // 返回书架：直接用已加载数据并恢复位置，不重新读云盘
            applyComicFilter();
            libraryStatus.setText("共 " + comics.size()
                    + " 部漫画，点封面开始看");
        } else {
            loadLibrary();
        }
    }

    private void restoreLibraryPosition() {
        if (libraryGrid == null) return;
        // 以点击时冻结的位置为准，章节流程不得覆盖
        final int pos = frozenLibraryPos > 0
                ? frozenLibraryPos : libraryScrollPos;
        final int off = frozenLibraryPos > 0
                ? frozenLibraryOffset : libraryScrollOffset;
        if (pos <= 0) return;
        libraryGrid.addOnLayoutChangeListener(
                new View.OnLayoutChangeListener() {
                    @Override
                    public void onLayoutChange(View v, int l, int t,
                            int r, int b, int ol, int ot, int orr,
                            int ob) {
                        if (b - t <= 0) return;
                        libraryGrid.removeOnLayoutChangeListener(this);
                        libraryGrid.setSelectionFromTop(pos, off);
                    }
                });
        // notifyDataSetChanged 会把 GridView 打回顶部，
        // 布局后多重延迟定位兜底（用户已手动滚动则不再干预）
        for (long delay : new long[]{0, 60, 180, 400}) {
            libraryGrid.postDelayed(() -> {
                if (screen == Screen.LIBRARY
                        && Math.abs(libraryGrid.getFirstVisiblePosition()
                                - pos) > 3) {
                    libraryGrid.setSelectionFromTop(pos, off);
                }
            }, delay);
        }
    }

    private View comicCard(YunClient.Entry comic) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.card(this));
        card.setPadding(dp(6), dp(6), dp(6), dp(8));
        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackground(Ui.rounded(Ui.CARD_LIGHT, 10, this));
        int width = (getResources().getDisplayMetrics().widthPixels
                - dp(14 * 2 + 12 * 2)) / 3;
        card.addView(cover, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (width * 1.35f)));
        TextView name = text(comic.name, 13, Ui.TEXT, true);
        name.setLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(dp(2), dp(6), dp(2), 0);
        card.addView(name);
        List<YunClient.Entry> group = mergedGroups.get(comic.fileId);
        // 一级目录统一只写已读百分比（合并漫画按整部算），未读灰色标明
        String progress = group != null
                ? mergedProgressLabel(comic, group)
                : progressLabel(comic.fileId);
        boolean hasProgress = !progress.isEmpty();
        TextView p = text(hasProgress ? progress : "未读", 11,
                hasProgress ? Ui.ACCENT : Ui.MUTED, false);
        p.setSingleLine(true);
        p.setEllipsize(android.text.TextUtils.TruncateAt.END);
        p.setPadding(dp(2), dp(2), dp(2), 0);
        card.addView(p);
        loadCover(comic, cover);
        Ui.fadeSlideIn(card, 0);
        return card;
    }

    /**
     * 同一本漫画的章节文件夹自动合并成一张卡片。
     * 规则：去掉书名后的章节标记（第X章/话/回/集/卷、（上/下）、
     * Chapter X、卷X、尾部括号说明）后同名的，视为同一部；
     * 只有一个文件夹的保持原样，不误合并。
     */
    private List<YunClient.Entry> mergeChapterFolders(
            List<YunClient.Entry> folders) {
        Map<String, List<YunClient.Entry>> groups =
                new LinkedHashMap<>();
        for (YunClient.Entry folder : folders) {
            // 严格按文件名前 3 个字符分组，不做任何清洗：
            // 《示例漫画甲》各章前3字都是「《示例」，
            // 「示例漫画乙」前3字是「示例漫」，不会并到一起。
            String name = folder.name;
            String key = name.length() > 3 ? name.substring(0, 3) : name;
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(folder);
        }
        mergedGroups.clear();
        List<YunClient.Entry> result = new ArrayList<>();
        for (Map.Entry<String, List<YunClient.Entry>> group
                : groups.entrySet()) {
            List<YunClient.Entry> members = group.getValue();
            if (members.size() == 1) {
                result.add(members.get(0));
                continue;
            }
            Collections.sort(members,
                    (a, b) -> naturalCompare(a.name, b.name));
            YunClient.Entry merged = new YunClient.Entry();
            merged.fileId = "merge:" + sha1(group.getKey());
            merged.name = commonPrefixName(members);
            merged.folder = true;
            mergedGroups.put(merged.fileId, members);
            result.add(merged);
        }
        return result;
    }

    /** 合并卡片名：成员的共同前缀（去掉尾部分隔符），太短就用第一章的书名。 */
    private static String commonPrefixName(List<YunClient.Entry> members) {
        String prefix = members.get(0).name;
        for (YunClient.Entry member : members) {
            int i = 0;
            while (i < prefix.length() && i < member.name.length()
                    && prefix.charAt(i) == member.name.charAt(i)) {
                i++;
            }
            prefix = prefix.substring(0, i);
        }
        prefix = prefix.replaceAll("[\\s\\-—_·:：]+$", "").trim();
        if (prefix.length() < 3) return mergeKey(members.get(0).name);
        return prefix;
    }

    static String mergeKey(String name) {
        String key = name.trim();
        // 《书名》第X章 -> 书名
        java.util.regex.Matcher book = java.util.regex.Pattern
                .compile("^《([^》]+)》.*$").matcher(key);
        if (book.matches()) key = book.group(1).trim();
        // 去掉章节标记及其后内容
        key = key.replaceAll(
                "[\\s\\-—_·:：]*第\\s*[0-9０-９一二三四五六七八九十百千零〇两]+"
                        + "\\s*[章话回集卷部篇幕夜天].*$", "");
        key = key.replaceAll(
                "(?i)[\\s\\-—_·:：]*(chapter|episode|part|vol\\.?|volume)"
                        + "\\s*[0-9]+.*$", "");
        key = key.replaceAll(
                "[\\s\\-—_·:：]*[上下中]?卷\\s*[0-9一二三四五六七八九十]+.*$",
                "");
        // 去掉尾部（上）（下）【完结】等括号说明
        key = key.replaceAll("[\\s]*[（(【\\[][^）)】\\]]*[）)】\\]]\\s*$",
                "");
        key = key.replaceAll("[\\s\\-—_·:：]+$", "").trim();
        return key.isEmpty() ? name.trim() : key;
    }

    /** 随机来一部（漫画）：优先无阅读进度的，没有未读再全库抽。 */
    private void showRandomComic() {
        List<YunClient.Entry> unread = new ArrayList<>();
        for (YunClient.Entry comic : comics) {
            List<YunClient.Entry> group = mergedGroups.get(comic.fileId);
            String progress = group != null
                    ? mergedProgressLabel(comic, group)
                    : progressLabel(comic.fileId);
            if (progress.isEmpty()) unread.add(comic);
        }
        boolean preferUnread = !unread.isEmpty();
        List<YunClient.Entry> pool = preferUnread ? unread : comics;
        List<RandomPicker.Candidate> candidates = new ArrayList<>();
        for (YunClient.Entry e : pool) {
            final YunClient.Entry comic = e;
            List<YunClient.Entry> group = mergedGroups.get(comic.fileId);
            String progress = group != null
                    ? mergedProgressLabel(comic, group)
                    : progressLabel(comic.fileId);
            String subtitle = progress.isEmpty() ? "未读" : progress;
            if (group != null) subtitle += " · 共 " + group.size() + " 章";
            candidates.add(new RandomPicker.Candidate(
                    comic.fileId, comic.name, subtitle,
                    cover -> loadCover(comic, cover),
                    () -> openComic(comic)));
        }
        RandomPicker.show(this, "🎲 随机来一部", "random_last_manga",
                preferUnread
                        ? "未读优先 · 共 " + unread.size() + " 部未读"
                        : "都读过了，从全库 " + pool.size() + " 部里抽",
                candidates);
    }

    private void updateVisibleCovers(int first, int visibleCount,
                                     List<YunClient.Entry> items) {
        visibleCoverIds.clear();
        nearCoverIds.clear();
        int last = first + visibleCount - 1;
        for (int i = Math.max(0, first);
                i <= Math.min(last, items.size() - 1); i++) {
            visibleCoverIds.add(items.get(i).fileId);
        }
        for (int i = Math.max(0, first - 12);
                i <= Math.min(last + 12, items.size() - 1); i++) {
            String id = items.get(i).fileId;
            if (!visibleCoverIds.contains(id)) nearCoverIds.add(id);
        }
    }

    private int coverPriority(String fileId) {
        if (visibleCoverIds.contains(fileId)) return 0;
        if (nearCoverIds.contains(fileId)) return 1;
        return 2;
    }

    private void loadLibrary() {
        loadLibrary(false);
    }

    /**
     * 增量核对：本地书架秒开，后台只列漫画根目录一层并比对子项哈希
     * （fileId/名称/size/updatedAt）；没变化就不重建列表、不动滚动位置，
     * 删除/改名会让哈希变化从而反映到书架。列目录失败保留旧书架，
     * 绝不清空。forceFull（长按刷新）跳过哈希比对强制重建。
     */
    private void loadLibrary(boolean forceFull) {
        // 先显示上次的书架缓存，网络失败也不空白
        try {
            String cached = prefs().getString("manga_library_cache", "");
            if (cached != null && !cached.isEmpty() && comics.isEmpty()) {
                org.json.JSONArray arr = new org.json.JSONArray(cached);
                List<YunClient.Entry> folders = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.getJSONObject(i);
                    YunClient.Entry e = new YunClient.Entry();
                    e.fileId = o.optString("fileId");
                    e.name = o.optString("name");
                    e.folder = true;
                    folders.add(e);
                }
                comics = mergeChapterFolders(folders);
                applyComicFilter();
            }
        } catch (Exception ignored) {
        }
        libraryStatus.setText("正在核对漫画文件夹…");
        String rootId = prefs().getString("manga_root_id", "/");
        ioPool.execute(() -> {
            try {
                List<YunClient.Entry> folders = new ArrayList<>();
                List<YunClient.Entry> rootImages = new ArrayList<>();
                List<YunClient.Entry> rootEntries =
                        client.listEntries(rootId);
                String rootHash = ScanCache.childHash(rootEntries);
                boolean unchanged = !forceFull && !comics.isEmpty()
                        && rootHash.equals(prefs().getString(
                                "manga_root_hash", ""));
                if (unchanged) {
                    runOnUiThread(() -> libraryStatus.setText(
                            "共 " + comics.size()
                                    + " 部漫画（已核对，无变化，"
                                    + "长按刷新可全量）"));
                    return;
                }
                for (YunClient.Entry e : rootEntries) {
                    if (e.folder) folders.add(e);
                    else if (isImage(e.name)) rootImages.add(e);
                }
                if (folders.isEmpty() && !rootImages.isEmpty()) {
                    YunClient.Entry self = new YunClient.Entry();
                    self.fileId = rootId;
                    self.name = prefs().getString("manga_root_name", "漫画");
                    self.folder = true;
                    folders.add(self);
                }
                try {
                    org.json.JSONArray arr = new org.json.JSONArray();
                    for (YunClient.Entry e : folders) {
                        org.json.JSONObject o = new org.json.JSONObject();
                        o.put("fileId", e.fileId);
                        o.put("name", e.name);
                        arr.put(o);
                    }
                    prefs().edit().putString("manga_library_cache",
                            arr.toString()).apply();
                } catch (Exception ignored) {
                }
                if (folders.isEmpty() && !comics.isEmpty() && !forceFull) {
                    // 增量核对说全删了但本地原有书架：不采信这次空结果，
                    // 保留旧书架提示全量复核，防接口异常误删
                    runOnUiThread(() -> libraryStatus.setText(
                            "核对结果为空，已保留本地书架"
                                    + "（长按刷新全量复核）"));
                    return;
                }
                prefs().edit().putString("manga_root_hash", rootHash)
                        .apply();
                List<YunClient.Entry> merged = mergeChapterFolders(folders);
                runOnUiThread(() -> {
                    boolean same = comics.size() == merged.size();
                    if (same) {
                        for (int i = 0; i < comics.size(); i++) {
                            if (!comics.get(i).fileId.equals(
                                    merged.get(i).fileId)
                                    || !comics.get(i).name.equals(
                                            merged.get(i).name)) {
                                same = false;
                                break;
                            }
                        }
                    }
                    // 增量更新保留滚动位置
                    int pos = libraryGrid == null ? 0
                            : libraryGrid.getFirstVisiblePosition();
                    View firstChild = libraryGrid == null ? null
                            : libraryGrid.getChildAt(0);
                    int offset = firstChild == null ? 0 : firstChild.getTop();
                    comics = merged;
                    if (!same) {
                        applyComicFilter();
                        if (libraryGrid != null && pos > 0) {
                            libraryGrid.post(() ->
                                    libraryGrid.setSelectionFromTop(
                                            Math.min(pos, Math.max(0,
                                                    shownComics.size() - 1)),
                                            offset));
                        }
                    }
                    libraryStatus.setText("共 " + comics.size()
                            + " 部漫画，点封面开始看");
                });
            } catch (Exception e) {
                runOnUiThread(() -> libraryStatus.setText(comics.isEmpty()
                        ? "读取失败：" + e.getMessage() + "（点刷新重试）"
                        : "网络不通，显示的是上次的书架（点刷新重试）"));
            }
        });
    }

    private void applyComicFilter() {
        shownComics.clear();
        for (YunClient.Entry e : comics) {
            if (query.isEmpty()
                    || e.name.toLowerCase(Locale.ROOT).contains(query)) {
                shownComics.add(e);
            }
        }
        if (sortByRecent) {
            Collections.sort(shownComics, (a, b) -> Long.compare(
                    progressTime(b.fileId), progressTime(a.fileId)));
        } else {
            Collections.sort(shownComics,
                    (a, b) -> naturalCompare(a.name, b.name));
        }
        if (libraryAdapter != null) libraryAdapter.notifyDataSetChanged();
        // 只在首次打开/切回页面数据到达时恢复位置；
        // 搜索、排序、刷新时不要把用户拽回旧位置
        if (pendingLibraryRestore && libraryGrid != null
                && !shownComics.isEmpty()) {
            pendingLibraryRestore = false;
            final int targetPos = Math.min(libraryScrollPos,
                    shownComics.size() - 1);
            final int targetOffset = libraryScrollOffset;
            libraryGrid.post(() -> {
                libraryGrid.setSelectionFromTop(targetPos, targetOffset);
                libraryGrid.postDelayed(() ->
                        libraryGrid.setSelectionFromTop(targetPos,
                                targetOffset), 80);
            });
        }
    }

    // ---------------- 打开漫画 / 章节 ----------------
    // ---- 页表缓存：打开过一次就存本地，下次点开秒进阅读器 ----
    private File pageTableFile(String folderId) {
        File dir = new File(getFilesDir(), "manga-pagetables");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, sha1(folderId) + ".txt");
    }

    private List<YunClient.Entry> loadPageTable(String folderId) {
        List<YunClient.Entry> result = new ArrayList<>();
        try {
            File file = pageTableFile(folderId);
            if (!file.exists()) return result;
            String text = new String(java.nio.file.Files.readAllBytes(
                    file.toPath()), StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                YunClient.Entry e = new YunClient.Entry();
                e.fileId = line.substring(0, tab);
                e.name = line.substring(tab + 1);
                e.folder = false;
                result.add(e);
            }
        } catch (Exception ignored) {
            result.clear();
        }
        return result;
    }

    private void savePageTable(String folderId,
                               List<YunClient.Entry> images) {
        try {
            // 增量落盘：与已有缓存取并集，部分页表不覆盖更完整的
            java.util.Map<String, YunClient.Entry> merged =
                    new java.util.LinkedHashMap<>();
            for (YunClient.Entry e : loadPageTable(folderId)) {
                merged.put(e.fileId, e);
            }
            for (YunClient.Entry e : images) merged.put(e.fileId, e);
            images = imagesOf(new ArrayList<>(merged.values()));
            StringBuilder sb = new StringBuilder();
            for (YunClient.Entry e : images) {
                sb.append(e.fileId).append('\t')
                        .append(e.name.replace('\t', ' ')
                                .replace('\n', ' '))
                        .append('\n');
            }
            java.nio.file.Files.write(pageTableFile(folderId).toPath(),
                    sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private void openComic(YunClient.Entry comic) {
        final YunClient.Entry prevComic = currentComic;
        currentComic = comic;
        cameFromChapters = false;
        chapterIndex = -1;
        List<YunClient.Entry> group = mergedGroups.get(comic.fileId);
        if (group != null) {
            chapters = group;
            showChapters();
            return;
        }
        final int token = ++openToken;
        final List<YunClient.Entry> all = new ArrayList<>();
        final boolean[] readerStarted = {false};
        List<YunClient.Entry> cachedPages = loadPageTable(comic.fileId);
        if (!cachedPages.isEmpty()) {
            // 本地页表秒进阅读器恢复上次页码，后台流式刷新补齐
            chapters = new ArrayList<>();
            chapterIndex = -1;
            pagesIncomplete = true;
            readerStarted[0] = true;
            startReader(cachedPages, comic.name, true);
        } else {
            toast("正在打开《" + comic.name + "》…");
        }
        openPool.execute(() -> {
            try {
                client.listEntriesStreaming(comic.fileId, (pageEntries, done) -> {
                    synchronized (all) { all.addAll(pageEntries); }
                    List<YunClient.Entry> snapshot;
                    synchronized (all) { snapshot = new ArrayList<>(all); }
                    List<YunClient.Entry> images = imagesOf(snapshot);
                    if (!images.isEmpty()) {
                        runOnUiThread(() -> {
                            if (token != openToken) return;
                            chapters = foldersOf(snapshot);
                            chapterIndex = -1;
                            pagesIncomplete = !done;
                            if (!readerStarted[0]) {
                                readerStarted[0] = true;
                                startReader(images, comic.name, true);
                                if (!done) toast("已先打开 " + images.size()
                                        + " 页，其余加载中…");
                            } else {
                                appendPages(images, done);
                            }
                            savePageTable(comic.fileId, images);
                        });
                    } else if (done) {
                        runOnUiThread(() -> {
                            if (token != openToken) return;
                            List<YunClient.Entry> folders =
                                    foldersOf(snapshot);
                            if (!folders.isEmpty()) {
                                chapters = folders;
                                showChapters();
                            } else {
                                toast("这个文件夹里没有图片");
                            }
                        });
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (token != openToken) return;
                    if (readerStarted[0]) {
                        // 已先打开的部分可继续看，但要明说没补齐；
                        // pagesIncomplete 保持 true，避免把部分下标存成进度
                        toast("其余页加载失败，当前共 " + pages.size()
                                + " 页，退出重进可重试");
                    } else {
                        currentComic = prevComic;
                        toast("打开失败：" + e.getMessage());
                    }
                });
            }
        });
    }

    /** 页面切换轻微缩放+淡入弹跳，不生硬打开。 */
    private void bounceIn(View root) {
        root.setAlpha(0f);
        root.setScaleX(0.96f);
        root.setScaleY(0.96f);
        root.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(360)
                .setInterpolator(new android.view.animation
                        .OvershootInterpolator(1.2f))
                .start();
    }

    private void showChapters() {
        animatedChapterCards.clear();
        openToken++;
        screen = Screen.CHAPTERS;
        cameFromChapters = true;
        if (cachedChaptersRoot != null && currentComic != null
                && currentComic.fileId.equals(cachedChaptersComicId)) {
            if (cachedChaptersRoot.getParent() instanceof ViewGroup) {
                ((ViewGroup) cachedChaptersRoot.getParent())
                        .removeView(cachedChaptersRoot);
            }
            setContentView(cachedChaptersRoot);
            if (chaptersAdapter != null) {
                // 章节卡片的「读到第X页」是建卡时读的 saved，
                // 缓存复用时必须重建适配器数据才能刷新标注
                cachedChaptersRoot = null;
                showChapters();
                return;
            }
            if (chaptersGrid != null) {
                final int pos = chapterScrollPos;
                chaptersGrid.post(() -> chaptersGrid.setSelection(pos));
            }
            return;
        }
        LinearLayout root = pageRoot();
        root.addView(text(currentComic.name, 20, Ui.TEXT, true));
        TextView hint = text("共 " + chapters.size() + " 章，点封面开始看；"
                + "看完一章底部可切下一章。", 13, Ui.MUTED, false);
        hint.setPadding(0, dp(6), 0, dp(10));
        root.addView(hint);
        String[] saved = savedProgress(currentComic.fileId);
        GridView grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(12));
        grid.setVerticalSpacing(dp(16));
        grid.setVerticalScrollBarEnabled(false);
        grid.setPadding(0, dp(4), 0, dp(24));
        grid.setClipToPadding(false);
        chaptersGrid = grid;
        chaptersAdapter = new BaseAdapter() {
            @Override public int getCount() { return chapters.size(); }
            @Override public Object getItem(int p) { return p; }
            @Override public long getItemId(int p) { return p; }
            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                YunClient.Entry chapter = chapters.get(position);
                LinearLayout card = new LinearLayout(MangaActivity.this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(Ui.card(MangaActivity.this));
                card.setPadding(dp(6), dp(6), dp(6), dp(8));
                ImageView cover = new ImageView(MangaActivity.this);
                cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cover.setBackground(Ui.rounded(Ui.CARD_LIGHT, 10,
                        MangaActivity.this));
                int width = (getResources().getDisplayMetrics().widthPixels
                        - dp(14 * 2 + 12 * 2)) / 3;
                card.addView(cover, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (int) (width * 1.35f)));
                TextView name = text(chapter.name, 12, Ui.TEXT, true);
                name.setLines(2);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                name.setPadding(dp(2), dp(6), dp(2), 0);
                card.addView(name);
                String[] chapterSaved = savedProgress(chapter.fileId);
                if (chapterSaved == null && saved != null
                        && chapter.fileId.equals(saved[0])) {
                    chapterSaved = saved;
                }
                String chapterProgress = percentLabel(chapterSaved);
                boolean chapterHasProgress = !chapterProgress.isEmpty();
                TextView p = text(
                        chapterHasProgress ? chapterProgress : "未读", 11,
                        chapterHasProgress ? Ui.ACCENT : Ui.MUTED, false);
                p.setSingleLine(true);
                p.setEllipsize(android.text.TextUtils.TruncateAt.END);
                p.setPadding(dp(2), dp(2), dp(2), 0);
                card.addView(p);
                loadCover(chapter, cover);
                // 章节卡片交错弹性入场，只在首次出现时播，滚动回收不重播
                if (animatedChapterCards.add(position)) {
                    Ui.fadeSlideIn(card, Math.min(position, 12) * 35L);
                }
                return card;
            }
        };
        grid.setAdapter(chaptersAdapter);
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int state) { }
            @Override
            public void onScroll(AbsListView view, int first,
                    int visibleCount, int total) {
                updateVisibleCovers(first, visibleCount, chapters);
            }
        });
        grid.post(() -> grid.setSelection(chapterScrollPos));
        grid.setOnItemClickListener((p, v, position, id) -> {
            chapterScrollPos = grid.getFirstVisiblePosition();
            openChapter(position, true);
        });
        root.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        Button back = smallButton("‹ 回书架");
        back.setOnClickListener(v -> showLibrary());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        backLp.topMargin = dp(10);
        root.addView(back, backLp);
        cachedChaptersRoot = root;
        cachedChaptersComicId = currentComic.fileId;
        setContentView(root);
        bounceIn(root);
    }

    private void openChapter(int index, boolean resume) {
        final int prevChapterIndex = chapterIndex;
        final boolean prevIncomplete = pagesIncomplete;
        chapterIndex = index;
        YunClient.Entry chapter = chapters.get(index);
        final int token = ++openToken;
        final List<YunClient.Entry> all = new ArrayList<>();
        final boolean[] readerStarted = {false};
        List<YunClient.Entry> cachedPages = loadPageTable(chapter.fileId);
        if (!cachedPages.isEmpty()) {
            pagesIncomplete = true;
            readerStarted[0] = true;
            startReader(cachedPages, currentComic.name
                    + " · " + chapter.name, resume);
        } else {
            toast("正在打开 " + chapter.name + "…");
        }
        openPool.execute(() -> {
            try {
                client.listEntriesStreaming(chapter.fileId,
                        (pageEntries, done) -> {
                    synchronized (all) { all.addAll(pageEntries); }
                    List<YunClient.Entry> snapshot;
                    synchronized (all) { snapshot = new ArrayList<>(all); }
                    List<YunClient.Entry> images = imagesOf(snapshot);
                    if (images.isEmpty()) {
                        if (done) {
                            runOnUiThread(() -> {
                                if (token != openToken) return;
                                // 没打开成：恢复旧章节下标，
                                // 否则旧阅读器的进度会串存到这一章
                                chapterIndex = prevChapterIndex;
                                pagesIncomplete = prevIncomplete;
                                toast("这一章里没有图片");
                            });
                        }
                        return;
                    }
                    runOnUiThread(() -> {
                        if (token != openToken) return;
                        pagesIncomplete = !done;
                        if (!readerStarted[0]) {
                            readerStarted[0] = true;
                            startReader(images, currentComic.name
                                    + " · " + chapter.name, resume);
                            if (!done) toast("已先打开 " + images.size()
                                    + " 页，其余加载中…");
                        } else {
                            appendPages(images, done);
                        }
                        savePageTable(chapter.fileId, images);
                    });
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (token != openToken) return;
                    if (readerStarted[0]) {
                        toast("其余页加载失败，当前共 " + pages.size()
                                + " 页，退出重进可重试");
                    } else {
                        chapterIndex = prevChapterIndex;
                        pagesIncomplete = prevIncomplete;
                        toast("打开失败：" + e.getMessage());
                    }
                });
            }
        });
    }

    /** 流式补页：按 fileId 锚定当前页（条漫/单页/放大层都锚），
     *  保留行内滚动偏移；补齐后一次性跳到保存页或第一页。 */
    private void appendPages(List<YunClient.Entry> images, boolean done) {
        if (screen != Screen.READER) return;
        pagesIncomplete = !done;
        String anchorId = currentPage >= 0 && currentPage < pages.size()
                ? pages.get(currentPage).fileId : null;
        int firstVisible = -1;
        int topOffset = 0;
        if (!pageMode && readerList != null && !pages.isEmpty()) {
            firstVisible = Math.max(0, Math.min(
                    readerList.getFirstVisiblePosition(), pages.size() - 1));
            anchorId = pages.get(firstVisible).fileId;
            View first = readerList.getChildAt(0);
            topOffset = first == null ? 0 : first.getTop();
        }
        // 后台核对静默进行：未补齐前只与现有页表取并集，
        // 绝不用部分快照（100/200页）覆盖本地完整页表，
        // 否则总页数跳动、位置被推着变
        if (!done && images.size() < pages.size()) {
            java.util.Set<String> have = new java.util.HashSet<>();
            for (YunClient.Entry e : pages) have.add(e.fileId);
            boolean added = false;
            for (YunClient.Entry e : images) {
                if (have.add(e.fileId)) added = true;
            }
            if (!added) {
                // 核对结果与本地一致：什么都不动
                return;
            }
            java.util.Map<String, YunClient.Entry> union =
                    new java.util.LinkedHashMap<>();
            for (YunClient.Entry e : pages) union.put(e.fileId, e);
            for (YunClient.Entry e : images) union.put(e.fileId, e);
            images = imagesOf(new ArrayList<>(union.values()));
        }
        // 核对完成且与本地页表完全一致（同页同序）时也静默：
        // 不 notify、不重置列表，避免最后一次核对把条漫位置
        // 推回顶部再靠 post 恢复（肉眼可见的一跳）。
        // 待恢复定位 / 全新打开需回第一页时不走这里。
        if (done && images.size() == pages.size()
                && pendingResumePage < 0 && pendingResumePageId == null
                && !(readerFreshOpen && !readerUserMoved
                        && currentPage != 0)) {
            boolean identical = true;
            for (int i = 0; i < pages.size(); i++) {
                if (!pages.get(i).fileId.equals(images.get(i).fileId)) {
                    identical = false;
                    break;
                }
            }
            if (identical) return;
        }
        pages = images;
        if (readerAdapter != null) readerAdapter.notifyDataSetChanged();
        if (anchorId != null) {
            for (int i = 0; i < pages.size(); i++) {
                if (anchorId.equals(pages.get(i).fileId)) {
                    currentPage = i;
                    if (!pageMode && readerList != null
                            && firstVisible >= 0) {
                        // notifyDataSetChanged 会把 ListView 位置重置回
                        // 顶部，每批都必须在布局后恢复锚定页
                        final int anchorIndex = i;
                        final int anchorTop = topOffset;
                        readerList.post(() -> readerList
                                .setSelectionFromTop(anchorIndex,
                                        anchorTop));
                    }
                    break;
                }
            }
        }
        if (zoomOverlay != null && zoomPageId != null) {
            for (int i = 0; i < pages.size(); i++) {
                if (zoomPageId.equals(pages.get(i).fileId)) {
                    zoomPageIndex = i;
                    if (zoomLabel != null) {
                        zoomLabel.setText("第 " + (i + 1) + " / "
                                + pages.size() + " 页 · 双指缩放");
                    }
                    break;
                }
            }
        }
        if (!readerUserMoved && (pendingResumePage >= 0 || pendingResumePageId != null)) {
            int target = -1;
            if (pendingResumePageId != null) {
                for (int i = 0; i < pages.size(); i++) {
                    if (pendingResumePageId.equals(pages.get(i).fileId)) {
                        target = i;
                        break;
                    }
                }
            }
            if (target < 0 && done) {
                target = Math.max(0, pendingResumePage);
            }
            if (target >= 0) {
                pendingResumePage = -1;
                pendingResumePageId = null;
                jumpToPage(target);
                return;
            }
            // 保存页还没补到：留在当前位置等下一批，不清待恢复、
            // 不存进度（saveProgressNow 已被 pending 拦住）
            if (pageLabel != null && pendingResumePage > 0) {
                pageLabel.setText("正在定位到第 "
                        + (pendingResumePage + 1) + " 页… 已加载 "
                        + pages.size() + " 页");
            }
            return;
        }
        if (done && readerFreshOpen && !readerUserMoved
                && currentPage != 0) {
            // 首批是按更新时间取的子集，未必含第一页；
            // 用户还没动过时，补齐后回到真正的第一页
            jumpToPage(0);
            return;
        }
        onPageChanged();
    }

    // ---------------- 阅读器 ----------------
    private void startReader(List<YunClient.Entry> images, String title,
                             boolean resume) {
        screen = Screen.READER;
        pages = images;
        readerUserMoved = false;
        pendingResumePage = -1;
        pendingResumePageId = null;
        String chapterId = chapterIndex >= 0
                ? chapters.get(chapterIndex).fileId : currentComic.fileId;
        String[] saved = resume ? savedProgress(currentComic.fileId) : null;
        readerFreshOpen = saved == null
                || !chapterId.equals(saved[0])
                || parseInt(saved[1]) == 0;
        currentPage = 0;
        if (saved != null && chapterId.equals(saved[0])) {
            if (pagesIncomplete) {
                // 先定位到保存页：fileId 在已缓存页表内就精确跳，
                // 不在就先停在页表末尾附近，补齐到该页再跳过去
                pendingResumePage = parseInt(saved[1]);
                pendingResumePageId = saved.length >= 5 ? saved[4] : null;
                currentPage = Math.min(pendingResumePage,
                        pages.size() - 1);
                if (pendingResumePageId != null) {
                    for (int i = 0; i < pages.size(); i++) {
                        if (pendingResumePageId.equals(
                                pages.get(i).fileId)) {
                            currentPage = i;
                            // 保存页已在本地页表内：直接定位，
                            // 不再等补齐，批次只锚定当前页
                            pendingResumePage = -1;
                            pendingResumePageId = null;
                            break;
                        }
                    }
                }
            } else if (saved.length >= 5 && !saved[4].isEmpty()) {
                currentPage = Math.min(parseInt(saved[1]),
                        pages.size() - 1);
                for (int i = 0; i < pages.size(); i++) {
                    if (saved[4].equals(pages.get(i).fileId)) {
                        currentPage = i;
                        break;
                    }
                }
            } else {
                currentPage = Math.min(parseInt(saved[1]),
                        pages.size() - 1);
            }
        }
        buildReader(title);
        jumpToPage(currentPage);
    }

    private void buildReader(String title) {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        readerRoot = root;
        zoomOverlay = null;

        readerList = new ListView(this);
        readerList.setDivider(null);
        readerList.setDividerHeight(0);
        readerList.setVerticalScrollBarEnabled(false);
        readerAdapter = new BaseAdapter() {
            @Override public int getCount() { return pages.size(); }
            @Override public Object getItem(int p) { return p; }
            @Override public long getItemId(int p) { return p; }
            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                return pageView(position);
            }
        };
        readerList.setAdapter(readerAdapter);
        readerList.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView v, int state) {
                readerScrollState = state;
                if (state == AbsListView.OnScrollListener
                        .SCROLL_STATE_TOUCH_SCROLL
                        || state == AbsListView.OnScrollListener
                                .SCROLL_STATE_FLING) {
                    // 用户已自己翻页：补齐后不要再自动跳走
                    readerUserMoved = true;
                    pendingResumePage = -1;
                    pendingResumePageId = null;
                }
            }
            @Override
            public void onScroll(AbsListView v, int first, int count,
                                 int total) {
                if (!pageMode && first != currentPage
                        && (readerUserMoved
                        || readerScrollState != AbsListView
                                .OnScrollListener.SCROLL_STATE_IDLE)) {
                    currentPage = first;
                    onPageChanged();
                }
            }
        });
        PinchZoomLayout pinchZoom = new PinchZoomLayout(this);
        pinchZoom.addView(readerList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(pinchZoom, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        pageImage = new ZoomImageView(this);
        pageImage.setBackgroundColor(Color.BLACK);
        root.addView(pageImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setupPageGestures();

        readerBars = new LinearLayout(this);
        readerBars.setOrientation(LinearLayout.VERTICAL);
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#CC000000"));
        topBar.setPadding(dp(10), dp(8), dp(10), dp(8));
        Button back = smallButton("‹ 返回");
        back.setOnClickListener(v -> backFromReader());
        topBar.addView(back);
        TextView titleView = text(title, 14, Ui.TEXT, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setPadding(dp(10), 0, dp(6), 0);
        topBar.addView(titleView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button mode = smallButton(pageMode ? "条漫模式" : "单页模式");
        mode.setOnClickListener(v -> {
            pageMode = !pageMode;
            prefs().edit().putInt("manga_mode", pageMode ? 1 : 0).apply();
            mode.setText(pageMode ? "条漫模式" : "单页模式");
            applyReaderMode();
            jumpToPage(currentPage);
        });
        topBar.addView(mode);
        readerBars.addView(topBar);

        View spacer = new View(this);
        readerBars.addView(spacer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundColor(Color.parseColor("#CC000000"));
        bottomBar.setPadding(dp(12), dp(6), dp(12), dp(10));
        LinearLayout sliderRow = new LinearLayout(this);
        sliderRow.setOrientation(LinearLayout.HORIZONTAL);
        sliderRow.setGravity(Gravity.CENTER_VERTICAL);
        pageLabel = text("", 13, Ui.TEXT, false);
        sliderRow.addView(pageLabel);
        pageSeek = new SeekBar(this);
        pageSeek.setMax(Math.max(0, pages.size() - 1));
        pageSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress,
                                          boolean fromUser) {
                if (fromUser) {
                    pageLabel.setText((progress + 1) + " / " + pages.size());
                }
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {
                seekFromUser = true;
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                seekFromUser = false;
                readerUserMoved = true;
                pendingResumePage = -1;
                pendingResumePageId = null;
                jumpToPage(bar.getProgress());
            }
        });
        sliderRow.addView(pageSeek, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bottomBar.addView(sliderRow);
        if (!chapters.isEmpty()) {
            LinearLayout chapterRow = new LinearLayout(this);
            chapterRow.setOrientation(LinearLayout.HORIZONTAL);
            Button prev = smallButton("‹ 上一章");
            prev.setEnabled(chapterIndex > 0);
            prev.setOnClickListener(v -> openChapter(chapterIndex - 1, false));
            chapterRow.addView(prev, weightLp(0));
            Button listBtn = smallButton("章节列表");
            listBtn.setOnClickListener(v -> showChapters());
            chapterRow.addView(listBtn, weightLp(8));
            Button next = smallButton("下一章 ›");
            next.setEnabled(chapterIndex >= 0
                    && chapterIndex < chapters.size() - 1);
            next.setOnClickListener(v -> openChapter(chapterIndex + 1, false));
            chapterRow.addView(next, weightLp(8));
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
            rowLp.topMargin = dp(6);
            bottomBar.addView(chapterRow, rowLp);
        }
        readerBars.addView(bottomBar);
        root.addView(readerBars, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        barsVisible = true;
        setContentView(root);
        applyReaderMode();
        onPageChanged();
    }

    private void applyReaderMode() {
        readerList.setVisibility(pageMode ? View.GONE : View.VISIBLE);
        pageImage.setVisibility(pageMode ? View.VISIBLE : View.GONE);
    }

    private View pageView(int position) {
        YunClient.Entry page = pages.get(position);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.parseColor("#111111"));
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        Float known = aspects.get(page.fileId);
        if (known == null) {
            // 本地已缓存的页直接读图片头拿真实比例，首帧就不拉长
            File local = new File(pageDir(), sha1(page.fileId));
            if (local.exists() && local.length() > 0) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(local.getPath(), bounds);
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    known = (float) bounds.outHeight / bounds.outWidth;
                    aspects.put(page.fileId, known);
                }
            }
        }
        float aspect = known != null ? known : 1.4f;
        int height = (int) (screenWidth * aspect);
        ImageView image = new ImageView(this);
        // FIT_CENTER 永不拉伸：比例未知的页先留黑边，真实尺寸到后只调本行高
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        frame.addView(image, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height));
        TextView loadingText = text("第 " + (position + 1) + " 页加载中…",
                13, Ui.MUTED, false);
        loadingText.setGravity(Gravity.CENTER);
        frame.addView(loadingText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height));
        Bitmap cached = bitmapCache.get(page.fileId);
        if (cached != null) {
            image.setImageBitmap(cached);
            loadingText.setVisibility(View.GONE);
        } else {
            loadPageBitmap(page, bitmap -> {
                if (bitmap != null && screen == Screen.READER
                        && !pageMode) {
                    image.setImageBitmap(bitmap);
                    loadingText.setVisibility(View.GONE);
                    int realHeight = (int) (screenWidth
                            * (float) bitmap.getHeight()
                            / Math.max(1, bitmap.getWidth()));
                    if (Math.abs(realHeight - height) > 2) {
                        ViewGroup.LayoutParams ilp =
                                image.getLayoutParams();
                        ilp.height = realHeight;
                        image.setLayoutParams(ilp);
                        ViewGroup.LayoutParams llp =
                                loadingText.getLayoutParams();
                        llp.height = realHeight;
                        loadingText.setLayoutParams(llp);
                    }
                }
            });
        }
        prefetch(position + 1, 4);
        frame.setOnClickListener(v -> openZoomOverlay(position));
        return frame;
    }

    private void setupPageGestures() {
        pageImage.setListener(new ZoomImageView.Listener() {
            @Override
            public void onTap(float xFraction, float yFraction) {
                if (xFraction < 1f / 3f) {
                    readerUserMoved = true;
                    pendingResumePage = -1;
                    pendingResumePageId = null;
                    jumpToPage(currentPage - 1);
                } else if (xFraction > 2f / 3f) {
                    readerUserMoved = true;
                    pendingResumePage = -1;
                    pendingResumePageId = null;
                    jumpToPage(currentPage + 1);
                } else {
                    toggleBars();
                }
            }

            @Override
            public void onSwipe(boolean next) {
                readerUserMoved = true;
                pendingResumePage = -1;
                pendingResumePageId = null;
                jumpToPage(currentPage + (next ? 1 : -1));
            }
        });
    }

    /** 条漫模式点某一页：全屏放大观赏，双指缩放/拖动/双击还原。 */
    private void openZoomOverlay(int position) {
        if (readerRoot == null || position < 0
                || position >= pages.size()) return;
        readerUserMoved = true;
        pendingResumePage = -1;
        pendingResumePageId = null;
        closeZoomOverlay();
        zoomOverlay = new FrameLayout(this);
        zoomOverlay.setBackgroundColor(Color.BLACK);
        ZoomImageView zoom = new ZoomImageView(this);
        TextView label = text("", 13, Ui.TEXT, false);
        zoomLabel = label;
        label.setBackgroundColor(Color.parseColor("#99000000"));
        label.setPadding(dp(12), dp(6), dp(12), dp(6));
        Button close = smallButton("✕ 关闭");
        close.setOnClickListener(v -> closeZoomOverlay());
        // 用字段存当前放大页，流式补页时 appendPages 按 fileId 修正下标
        zoomPageIndex = position;
        zoomPageId = pages.get(position).fileId;
        Runnable show = () -> {
            if (zoomPageIndex < 0 || zoomPageIndex >= pages.size()) return;
            YunClient.Entry entry = pages.get(zoomPageIndex);
            zoomPageId = entry.fileId;
            label.setText("第 " + (zoomPageIndex + 1) + " / " + pages.size()
                    + " 页 · 双指缩放");
            Bitmap cached = bitmapCache.get(entry.fileId);
            if (cached != null) {
                zoom.setImageBitmap(cached);
            } else {
                zoom.setImageBitmap(null);
                loadPageBitmap(entry, bitmap -> {
                    if (bitmap != null && zoomOverlay != null
                            && entry.fileId.equals(zoomPageId)) {
                        zoom.setImageBitmap(bitmap);
                    }
                });
            }
            prefetch(zoomPageIndex + 1, 3);
        };
        zoom.setListener(new ZoomImageView.Listener() {
            @Override
            public void onTap(float xFraction, float yFraction) {
                if (xFraction < 1f / 3f && zoomPageIndex > 0) {
                    zoomPageIndex--;
                    show.run();
                } else if (xFraction > 2f / 3f
                        && zoomPageIndex < pages.size() - 1) {
                    zoomPageIndex++;
                    show.run();
                }
            }

            @Override
            public void onSwipe(boolean next) {
                int target = zoomPageIndex + (next ? 1 : -1);
                if (target >= 0 && target < pages.size()) {
                    zoomPageIndex = target;
                    show.run();
                }
            }
        });
        zoomOverlay.addView(zoom, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams labelLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        labelLp.bottomMargin = dp(18);
        zoomOverlay.addView(label, labelLp);
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        closeLp.topMargin = dp(14);
        closeLp.rightMargin = dp(14);
        zoomOverlay.addView(close, closeLp);
        readerRoot.addView(zoomOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        show.run();
    }

    private void closeZoomOverlay() {
        if (zoomOverlay != null && readerRoot != null) {
            readerRoot.removeView(zoomOverlay);
        }
        zoomOverlay = null;
        zoomPageId = null;
        zoomLabel = null;
    }

    private void toggleBars() {
        barsVisible = !barsVisible;
        readerBars.setVisibility(barsVisible ? View.VISIBLE : View.GONE);
    }

    private void jumpToPage(int page) {
        if (pages.isEmpty()) return;
        currentPage = Math.max(0, Math.min(page, pages.size() - 1));
        if (pageMode) {
            showSinglePage();
        } else if (readerList != null) {
            readerList.setSelection(currentPage);
            // 补齐批次的 notify 布局可能覆盖定位，布局后再定一次
            final int target = currentPage;
            readerList.post(() -> {
                if (!pageMode && currentPage == target) {
                    readerList.setSelection(target);
                }
            });
        }
        onPageChanged();
        prefetch(currentPage + 1, 5);
    }

    private void showSinglePage() {
        YunClient.Entry page = pages.get(currentPage);
        Bitmap cached = bitmapCache.get(page.fileId);
        if (cached != null) {
            pageImage.setImageBitmap(cached);
        } else {
            pageImage.setImageBitmap(null);
            final int target = currentPage;
            loadPageBitmap(page, bitmap -> {
                if (bitmap != null && pageMode && currentPage == target
                        && screen == Screen.READER
                        && target < pages.size()
                        && pages.get(target).fileId.equals(page.fileId)) {
                    pageImage.setImageBitmap(bitmap);
                }
            });
        }
    }

    private void onPageChanged() {
        if (pageLabel != null) {
            pageLabel.setText((currentPage + 1) + " / " + pages.size());
        }
        if (pageSeek != null) {
            // 补页后总数变大，滑杆上限必须跟着变
            pageSeek.setMax(Math.max(0, pages.size() - 1));
            if (!seekFromUser) pageSeek.setProgress(currentPage);
        }
        saveProgressNow();
    }

    /** 进度落盘：带当前页 fileId 锚定，页表未补齐时也存，
     *  退出重进按 fileId 找回真实页码，不会丢记录。 */
    private void saveProgressNow() {
        if ((pendingResumePage > 0 || pendingResumePageId != null)
                && !readerUserMoved) {
            return;
        }
        if (currentComic == null || pages.isEmpty()
                || currentPage < 0 || currentPage >= pages.size()) {
            return;
        }
        String chapterId = chapterIndex >= 0
                && chapterIndex < chapters.size()
                ? chapters.get(chapterIndex).fileId : currentComic.fileId;
        int total = pages.size();
        if (pagesIncomplete) {
            String[] old = savedProgress(currentComic.fileId);
            if (old != null && chapterId.equals(old[0])) {
                total = Math.max(total, parseInt(old[2]));
            }
        }
        String value = chapterId + "|" + currentPage + "|" + total
                + "|" + System.currentTimeMillis()
                + "|" + pages.get(currentPage).fileId;
        android.content.SharedPreferences.Editor editor = prefs().edit()
                .putString(progressKey(currentComic.fileId), value);
        // 每章单独存一份，章节卡片才能分别显示该章百分比
        if (!chapterId.equals(currentComic.fileId)) {
            editor.putString(progressKey(chapterId), value);
        }
        editor.apply();
    }

    private void backFromReader() {
        if (!pageMode && readerList != null && !pages.isEmpty()) {
            int first = readerList.getFirstVisiblePosition();
            if (first >= 0 && first < pages.size()) {
                currentPage = first;
                readerUserMoved = true;
                pendingResumePage = -1;
                pendingResumePageId = null;
            }
        }
        saveProgressNow();
        if (cameFromChapters && !chapters.isEmpty()) {
            showChapters();
        } else {
            showLibrary();
        }
    }

    public void onBackPressed() {
        switch (screen) {
            case READER:
                if (zoomOverlay != null) {
                    closeZoomOverlay();
                } else {
                    backFromReader();
                }
                break;
            case CHAPTERS:
                showLibrary();
                break;
            case PICK_ROOT:
                if (!folderStack.isEmpty()) {
                    String[] parent = folderStack.pop();
                    browseId = parent[0];
                    browsePath = parent[1];
                    loadBrowse();
                } else {
                    exitPickRoot();
                }
                break;
            default:
                finish();
        }
    }

    // ---------------- 图片下载与缓存 ----------------
    private interface BitmapCallback {
        void onBitmap(Bitmap bitmap);
    }

    private void prefetch(int from, int count) {
        for (int i = from; i < Math.min(pages.size(), from + count); i++) {
            YunClient.Entry page = pages.get(i);
            if (!bitmapCache.containsKey(page.fileId)) {
                loadPageBitmap(page, bitmap -> {});
            }
        }
    }

    private void loadPageBitmap(YunClient.Entry page, BitmapCallback callback) {
        Bitmap cached = bitmapCache.get(page.fileId);
        if (cached != null) {
            callback.onBitmap(cached);
            return;
        }
        synchronized (pendingCallbacks) {
            List<BitmapCallback> waiting = pendingCallbacks.get(page.fileId);
            if (waiting != null) {
                waiting.add(callback);
                return;
            }
            List<BitmapCallback> first = new ArrayList<>();
            first.add(callback);
            pendingCallbacks.put(page.fileId, first);
        }
        pagePool.execute(() -> {
            Bitmap bitmap = null;
            try {
                File file = downloadImage(page.fileId);
                bitmap = decodeSampled(file, 1080);
                if (bitmap != null) {
                    aspects.put(page.fileId,
                            (float) bitmap.getHeight() / bitmap.getWidth());
                    bitmapCache.put(page.fileId, bitmap);
                }
            } catch (Exception ignored) {
            }
            List<BitmapCallback> callbacks;
            synchronized (pendingCallbacks) {
                callbacks = pendingCallbacks.remove(page.fileId);
            }
            final Bitmap result = bitmap;
            if (callbacks != null) {
                runOnUiThread(() -> {
                    for (BitmapCallback cb : callbacks) cb.onBitmap(result);
                });
            }
        });
    }

    private void loadCover(YunClient.Entry comic, ImageView cover) {
        cover.setTag(comic.fileId);
        File coverFile = new File(coverDir(), sha1(comic.fileId) + ".jpg");
        if (coverFile.exists()) {
            Bitmap bitmap = BitmapFactory.decodeFile(coverFile.getPath());
            if (bitmap != null) {
                cover.setImageBitmap(bitmap);
                return;
            }
        }
        // 失败退避 10 分钟：滚动反复经过也不重试，不饿死可见区新封面
        Long failedAt = coverFailedAt.get(comic.fileId);
        if (failedAt != null
                && System.currentTimeMillis() - failedAt < 10L * 60 * 1000) {
            return;
        }
        visibleCoverIds.add(comic.fileId);
        coverTasks.submit("cover:" + comic.fileId,
                () -> coverPriority(comic.fileId), () -> {
            boolean ok = false;
            try {
                List<YunClient.Entry> group = mergedGroups.get(comic.fileId);
                String coverSourceId = group != null && !group.isEmpty()
                        ? group.get(0).fileId : comic.fileId;
                YunClient.Entry first = firstImage(coverSourceId, 2);
                if (first == null) return;
                File pageFile = downloadImage(first.fileId);
                Bitmap full = decodeSampled(pageFile, 360);
                if (full == null) return;
                try (FileOutputStream out = new FileOutputStream(coverFile)) {
                    full.compress(Bitmap.CompressFormat.JPEG, 82, out);
                }
                ok = true;
                Bitmap coverBitmap = full;
                // 只更新这一张封面，不整页刷新
                runOnUiThread(() -> {
                    if (comic.fileId.equals(cover.getTag())) {
                        cover.setImageBitmap(coverBitmap);
                    }
                });
            } catch (Exception ignored) {
            } finally {
                if (ok) coverFailedAt.remove(comic.fileId);
                else coverFailedAt.put(comic.fileId,
                        System.currentTimeMillis());
            }
        });
    }

    private YunClient.Entry firstImage(String folderId, int depth)
            throws Exception {
        List<YunClient.Entry> entries = client.listEntries(folderId);
        List<YunClient.Entry> images = imagesOf(entries);
        if (!images.isEmpty()) return images.get(0);
        if (depth > 0) {
            for (YunClient.Entry folder : foldersOf(entries)) {
                YunClient.Entry found = firstImage(folder.fileId, depth - 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private File downloadImage(String fileId) throws Exception {
        File target = new File(pageDir(), sha1(fileId));
        if (target.exists() && target.length() > 0) return target;
        Exception last = null;
        for (String url : client.downloadUrls(fileId)) {
            try {
                HttpURLConnection conn =
                        (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(60000);
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                                + "AppleWebKit/537.36 Chrome/120 Safari/537.36");
                conn.setRequestProperty("Referer", "https://yun.139.com/");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new Exception("HTTP " + code);
                }
                File tmp = new File(pageDir(), sha1(fileId) + ".tmp");
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                }
                if (tmp.length() == 0) throw new Exception("下载到空文件");
                if (target.exists()) target.delete();
                if (!tmp.renameTo(target)) throw new Exception("缓存保存失败");
                return target;
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new Exception("拿不到图片直链") : last;
    }

    private Bitmap decodeSampled(File file, int maxWidth) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        if (bounds.outWidth <= 0) return null;
        int sample = 1;
        // 宽度限到阅读尺寸，高度也封顶，防超长条漫图整张解码爆内存
        while (bounds.outWidth / (sample * 2) >= maxWidth
                || bounds.outHeight / (sample * 2) >= 8192) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        return BitmapFactory.decodeFile(file.getPath(), options);
    }

    private File pageDir() {
        File dir = new File(getFilesDir(), "manga-pages");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File coverDir() {
        File dir = new File(getFilesDir(), "manga-covers");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void confirmClearCache() {
        long bytes = dirSize(pageDir()) + dirSize(coverDir());
        new AlertDialog.Builder(this)
                .setTitle("清理漫画缓存")
                .setMessage("已缓存图片约 " + formatSize(bytes)
                        + "。清掉后下次看会重新下载，阅读进度保留。")
                .setPositiveButton("清理", (d, w) -> ioPool.execute(() -> {
                    deleteChildren(pageDir());
                    deleteChildren(coverDir());
                    bitmapCache.clear();
                    coverFailedAt.clear();
                    runOnUiThread(() -> {
                        toast("漫画缓存已清理");
                        loadLibrary();
                    });
                }))
                .setNegativeButton("取消", null)
                .show();
    }

    private long dirSize(File dir) {
        long total = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) total += f.length();
        }
        return total;
    }

    private void deleteChildren(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
    }

    private String formatSize(long bytes) {
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
        }
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0);
    }

    // ---------------- 工具 ----------------
    private List<YunClient.Entry> imagesOf(List<YunClient.Entry> entries) {
        List<YunClient.Entry> images = new ArrayList<>();
        for (YunClient.Entry e : entries) {
            if (!e.folder && isImage(e.name)) images.add(e);
        }
        Collections.sort(images, (a, b) -> naturalCompare(a.name, b.name));
        return images;
    }

    private List<YunClient.Entry> foldersOf(List<YunClient.Entry> entries) {
        List<YunClient.Entry> folders = new ArrayList<>();
        for (YunClient.Entry e : entries) {
            if (e.folder) folders.add(e);
        }
        Collections.sort(folders, (a, b) -> naturalCompare(a.name, b.name));
        return folders;
    }

    static boolean isImage(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".png") || n.endsWith(".webp")
                || n.endsWith(".gif") || n.endsWith(".bmp")
                || n.endsWith(".avif");
    }

    /** 自然排序：1、2、10 而不是 1、10、2。 */
    static int naturalCompare(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            char ca = a.charAt(i);
            char cb = b.charAt(j);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int startA = i;
                int startB = j;
                while (i < a.length() && Character.isDigit(a.charAt(i))) i++;
                while (j < b.length() && Character.isDigit(b.charAt(j))) j++;
                String numA = stripZeros(a.substring(startA, i));
                String numB = stripZeros(b.substring(startB, j));
                if (numA.length() != numB.length()) {
                    return numA.length() - numB.length();
                }
                int cmp = numA.compareTo(numB);
                if (cmp != 0) return cmp;
            } else {
                int cmp = Character.compare(
                        Character.toLowerCase(ca), Character.toLowerCase(cb));
                if (cmp != 0) return cmp;
                i++;
                j++;
            }
        }
        return (a.length() - i) - (b.length() - j);
    }

    private static String stripZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') i++;
        return s.substring(i);
    }

    private String progressKey(String comicId) {
        return "manga_prog_" + sha1(comicId);
    }

    private String[] savedProgress(String comicId) {
        String value = prefs().getString(progressKey(comicId), null);
        if (value == null) return null;
        String[] parts = value.split("\\|");
        return parts.length >= 4 ? parts : null;
    }

    private long progressTime(String comicId) {
        String[] saved = savedProgress(comicId);
        if (saved == null) return 0;
        try {
            return Long.parseLong(saved[3]);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String progressLabel(String comicId) {
        return percentLabel(savedProgress(comicId));
    }

    /**
     * 合并漫画一级卡片的整部百分比：以读到的章节在组内的位置，
     * 加该章内页码比例，再除以总章数。合并进度缺失时回退到
     * 各章单独存的进度，取读得最靠后的一章。
     */
    private String mergedProgressLabel(YunClient.Entry comic,
            List<YunClient.Entry> group) {
        if (group == null || group.isEmpty()) return "";
        int bestIndex = -1;
        String[] bestSaved = null;
        String[] mergedSaved = savedProgress(comic.fileId);
        if (mergedSaved != null) {
            for (int i = 0; i < group.size(); i++) {
                if (group.get(i).fileId.equals(mergedSaved[0])) {
                    bestIndex = i;
                    bestSaved = mergedSaved;
                    break;
                }
            }
        }
        if (bestSaved == null) {
            for (int i = 0; i < group.size(); i++) {
                String[] saved = savedProgress(group.get(i).fileId);
                if (saved != null && i > bestIndex) {
                    bestIndex = i;
                    bestSaved = saved;
                }
            }
        }
        if (bestSaved == null || bestIndex < 0) return "";
        int page = parseInt(bestSaved[1]) + 1;
        int total = parseInt(bestSaved[2]);
        float chapterFraction = total > 0
                ? Math.min(1f, page / (float) total) : 0f;
        if (bestIndex == group.size() - 1 && total > 0 && page >= total) {
            return "已看完";
        }
        int percent = Math.max(1, Math.min(99, Math.round(
                (bestIndex + chapterFraction) * 100f / group.size())));
        return "已读 " + percent + "%";
    }

    /** 黄色小字只写百分比，不写页数。 */
    private String percentLabel(String[] saved) {
        if (saved == null) return "";
        int page = parseInt(saved[1]) + 1;
        int total = parseInt(saved[2]);
        if (total <= 0) return "已读";
        if (page >= total) return "已看完";
        int percent = Math.max(1, page * 100 / total);
        return "已读 " + percent + "%";
    }

    private int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }

    static String sha1(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(value.hashCode());
        }
    }
}
