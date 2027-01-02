package com.musejasp.yunplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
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
import android.widget.CheckBox;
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
import java.util.WeakHashMap;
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
    /** 动图页绑定：ImageView -> 当前绑的页与动画 drawable。
     *  弱键，条漫行滚走回收后自动清掉，不串图不泄漏。 */
    private final Map<ImageView, AnimBinding> animBindings =
            new WeakHashMap<>();
    private static final int ANIM_STRIP = 0;
    private static final int ANIM_SINGLE = 1;

    private static class AnimBinding {
        String fileId;
        int kind;
        int generation;
        Drawable drawable;
        boolean listenerAdded;
        volatile boolean decoding;
    }
    /** fileId -> 是不是动图，嗅探结果缓存，静态页不反复扫文件。 */
    private final Map<String, Boolean> animatedKnown =
            new ConcurrentHashMap<>();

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
    /** 多选漫画根目录：fileId -> 路径，确认前只是草稿，返回不生效。 */
    private final LinkedHashMap<String, String> pickedRoots =
            new LinkedHashMap<>();
    private Button pickConfirmBtn;
    private Button pickCurrentBtn;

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
    private int chapterScrollOffset = 0;
    /** chapterScrollPos 属于哪部漫画：跨漫画不串用。 */
    private String chapterScrollComicId = null;
    /** 当前阅读器里实际显示的漫画/章节身份（startReader 时快照）。
     *  未缓存章节加载中旧阅读器仍在屏上、chapterIndex 已切到新章，
     *  存进度/标记必须按屏上旧章身份写，不能串到新章。 */
    private String readerComicId = null;
    private String readerChapterId = null;
    private String readerChapterName = "";
    private int readerChapterIndex = -1;
    private final java.util.Set<Integer> animatedChapterCards =
            new java.util.HashSet<>();
    private TextView libraryStatus;
    private TextView librarySubView;
    private Button sortButton;
    private String query = "";
    private boolean sortByRecent = false;
    /** 当前 comics 对应的根集合指纹；与现选根不一致的缓存不装。 */
    private String displayedRootsKey = "";
    /** 书架加载代际：换根/恢复备份后旧异步结果作废。 */
    private int libraryLoadToken = 0;
    /** 恢复备份时不在书架层：下次回书架按新根重建。 */
    private boolean backupRootsPending = false;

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
    /** 条漫缩放层（buildReader 时重建）：跳转重置缩放、算屏中心
     *  页都要读它的缩放/平移状态。 */
    private PinchZoomLayout readerZoom;
    private ZoomImageView pageImage;
    private FrameLayout readerRoot;
    private TextView pageLabel;
    private SeekBar pageSeek;
    private LinearLayout readerBars;
    private boolean barsVisible = true;
    /** 阅读顶/底栏自动隐藏：呼出后几秒完全消失，不半透明遮内容。 */
    private final Handler barsHandler = new Handler(Looper.getMainLooper());
    private final Runnable hideBarsRunnable = () -> {
        if (screen == Screen.READER) hideBars();
    };
    private boolean readerWasScrolling = false;
    private boolean seekFromUser = false;
    /** 流式列目录还没补齐：此时 pages 只是子集，下标不等于真实页码，
     *  不能按下标恢复/保存进度，等补齐后一次性定位。 */
    private boolean pagesIncomplete = false;
    /** 补齐后要跳到的保存页码（-1 无）；用户先手动翻页则取消。 */
    private int pendingResumePage = -1;
    private String pendingResumePageId;
    /** 用户已手动翻/滚过：补齐后不再自动跳到第一页。 */
    private boolean readerUserMoved = false;
    /** 放大平移交还列表滚动后的页码同步是否已排队（防每帧重复 post）。 */
    private boolean zoomScrollSyncPosted = false;
    private boolean readerFreshOpen = false;
    private int readerScrollState = AbsListView.OnScrollListener
            .SCROLL_STATE_IDLE;
    private Button markBtn;
    /** 正在异步保存标记的页 id：连点不重复触发、不竞态写缩略图。 */
    private final java.util.Set<String> markBusy =
            new java.util.HashSet<>();
    /** 从精彩画面总览点进来的待跳转标记，startReader 消费。 */
    private MangaHighlights.Item pendingJump;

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

    /**
     * 横竖切换：条漫行高按绑定时的屏幕宽度算，旋转后必须重绑
     * 才能按新宽度铺满；锚定当前首行并按行高比例恢复偏移，
     * 不跳页。单页模式 ZoomImageView 自行 onSizeChanged 重排。
     */
    @Override
    public void onHostConfigurationChanged() {
        if (screen != Screen.READER || pageMode
                || readerList == null || readerAdapter == null
                || pages.isEmpty()) {
            return;
        }
        int first = Math.max(0, Math.min(
                readerList.getFirstVisiblePosition(), pages.size() - 1));
        View firstView = readerList.getChildAt(0);
        float ratio = 0f;
        if (firstView != null && firstView.getHeight() > 0) {
            ratio = (float) -firstView.getTop() / firstView.getHeight();
        }
        final int anchor = first;
        final float anchorRatio = ratio;
        readerAdapter.notifyDataSetChanged();
        readerList.post(() -> {
            readerList.setSelectionFromTop(anchor, 0);
            readerList.post(() -> {
                View row = readerList.getChildAt(0);
                if (row != null && row.getHeight() > 0
                        && anchorRatio > 0f) {
                    readerList.setSelectionFromTop(anchor,
                            -Math.round(anchorRatio * row.getHeight()));
                }
            });
        });
    }

    @Override
    protected void onInit() {
        pageMode = prefs().getInt("manga_mode", 0) == 1;
        sortByRecent = prefs().getBoolean("manga_sort_recent", false);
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
        if (mangaRoots().isEmpty()) {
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

    /** 清冻结/持久化书架位置（排序、搜索、换根后不被旧位置拽回）。 */
    private void clearLibraryPosition() {
        libraryScrollPos = 0;
        libraryScrollOffset = 0;
        frozenLibraryPos = 0;
        frozenLibraryOffset = 0;
        pendingLibraryRestore = false;
        prefs().edit()
                .putInt("manga_library_scroll_pos", 0)
                .putInt("manga_library_scroll_offset", 0)
                .apply();
    }

    /**
     * 备份恢复后调用：已初始化的漫画页按恢复出的新根刷新
     * 书架与标题；不在书架层时标记待刷新，回书架再重建，
     * 不把正在看的阅读器/章节层顶掉。
     */
    public void refreshAfterBackupRestore() {
        if (!initialized || client == null) return;
        sortByRecent = prefs().getBoolean("manga_sort_recent", false);
        if (sortButton != null) {
            sortButton.setText(sortByRecent ? "最近阅读" : "按名称");
        }
        String key = rootsKey(effectiveRoots(mangaRoots()));
        if (!key.equals(displayedRootsKey)) {
            libraryLoadToken++;
            displayedRootsKey = "";
            cachedLibraryRoot = null;
            cachedChaptersRoot = null;
            comics = new ArrayList<>();
            shownComics.clear();
            query = "";
            clearLibraryPosition();
            if (screen == Screen.LIBRARY) {
                backupRootsPending = false;
                if (mangaRoots().isEmpty()) showPickRoot();
                else showLibrary();
            } else {
                backupRootsPending = true;
            }
        } else if (screen == Screen.LIBRARY) {
            if (librarySubView != null) {
                librarySubView.setText("  " + mangaRootsLabel());
            }
            applyComicFilter();
        }
    }

    private float tabSwipeDownX;
    private android.widget.ImageView adjacentSnapshot;
    private int adjacentTab = -1;
    private float tabSwipeDownY;



    /**
     * 漫画根目录列表（可多个）。新键 manga_roots_json；
     * 旧单选 manga_root_id 自动迁移为列表第一项。
     */
    private LinkedHashMap<String, String> mangaRoots() {
        LinkedHashMap<String, String> roots = new LinkedHashMap<>();
        String json = prefs().getString("manga_roots_json", null);
        if (json != null) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.getJSONObject(i);
                    String id = o.optString("id");
                    if (!id.isEmpty()) {
                        roots.put(id, o.optString("path"));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (roots.isEmpty()) {
            String oldId = prefs().getString("manga_root_id", null);
            if (oldId != null) {
                roots.put(oldId,
                        prefs().getString("manga_root_name", ""));
            }
        }
        return roots;
    }

    /** 根集合指纹（只看 id 集合，顺序变化不算换根）。 */
    private static String rootsKey(Map<String, String> roots) {
        List<String> ids = new ArrayList<>(roots.keySet());
        Collections.sort(ids);
        return sha1(String.join("\n", ids));
    }

    /**
     * 实际生效的根：勾了父文件夹又勾其子/后代文件夹时，
     * 后代已被父文件夹覆盖，不再单独列（否则同一部漫画重复出卡）。
     * 保存的勾选不变，取消父文件夹后子文件夹仍在。
     */
    private static LinkedHashMap<String, String> effectiveRoots(
            Map<String, String> roots) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : roots.entrySet()) {
            String path = e.getValue() == null ? "" : e.getValue();
            boolean covered = false;
            for (Map.Entry<String, String> other : roots.entrySet()) {
                if (other.getKey().equals(e.getKey())) continue;
                String op = other.getValue() == null
                        ? "" : other.getValue();
                if (!op.isEmpty() && path.startsWith(op + "/")) {
                    covered = true;
                    break;
                }
            }
            if (!covered) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private void saveMangaRoots(LinkedHashMap<String, String> roots) {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Map.Entry<String, String> e : roots.entrySet()) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("id", e.getKey());
                o.put("path", e.getValue());
                arr.put(o);
            }
            SharedPreferences.Editor editor = prefs().edit()
                    .putString("manga_roots_json", arr.toString());
            // 旧单选键保留第一项，兼容旧备份/回退旧版
            Map.Entry<String, String> first =
                    roots.entrySet().iterator().next();
            editor.putString("manga_root_id", first.getKey())
                    .putString("manga_root_name", first.getValue());
            editor.apply();
        } catch (Exception ignored) {
        }
    }

    private String mangaRootsLabel() {
        LinkedHashMap<String, String> roots =
                effectiveRoots(mangaRoots());
        if (roots.isEmpty()) return "";
        if (roots.size() == 1) {
            return roots.values().iterator().next();
        }
        return roots.size() + " 个文件夹："
                + String.join("、", roots.values());
    }

    private void updatePickButtons() {
        if (pickConfirmBtn != null) {
            int effective = effectiveRoots(pickedRoots).size();
            pickConfirmBtn.setText(pickedRoots.isEmpty()
                    ? "勾选文件夹后确认"
                    : effective < pickedRoots.size()
                            ? "确认使用这 " + effective
                                    + " 个文件夹（父文件夹已包含子文件夹）"
                            : "确认使用这 " + effective + " 个文件夹");
        }
        if (pickCurrentBtn != null) {
            boolean cur = pickedRoots.containsKey(browseId);
            pickCurrentBtn.setText(cur
                    ? "☑ 当前文件夹已勾选（点取消）"
                    : "☐ 勾选当前文件夹");
            pickCurrentBtn.setEnabled(!"/".equals(browseId));
        }
    }

    // ---------------- 选漫画根目录（可多选） ----------------
    private void showPickRoot() {
        screen = Screen.PICK_ROOT;
        folderStack.clear();
        browseId = "/";
        browsePath = "";
        pickedRoots.clear();
        pickedRoots.putAll(mangaRoots());
        LinearLayout root = pageRoot();
        LinearLayout pickTitleRow = new LinearLayout(this);
        pickTitleRow.setOrientation(LinearLayout.HORIZONTAL);
        pickTitleRow.setGravity(Gravity.CENTER_VERTICAL);
        Button pickBack = smallButton("‹ 返回");
        pickBack.setOnClickListener(v -> exitPickRoot());
        pickTitleRow.addView(pickBack);
        TextView pickTitle = text("选择漫画文件夹（可多选）", 20, Ui.TEXT, true);
        pickTitle.setPadding(dp(10), 0, 0, 0);
        pickTitleRow.addView(pickTitle);
        root.addView(pickTitleRow);
        TextView hint = text("勾选装漫画的文件夹（里面是一部部漫画的文件夹），"
                + "可勾多个、不同层级都行；父文件夹已包含子文件夹，"
                + "重复勾选不会重复显示。点文件夹名进入下一层，"
                + "最后点确认。", 13, Ui.MUTED, false);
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
                LinearLayout row = new LinearLayout(MangaActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(Ui.card(MangaActivity.this));
                row.setPadding(dp(8), dp(6), dp(8), dp(6));
                CheckBox check = new CheckBox(MangaActivity.this);
                check.setChecked(pickedRoots.containsKey(e.fileId));
                check.setOnCheckedChangeListener((btn, checked) -> {
                    String path = browsePath.isEmpty()
                            ? e.name : browsePath + "/" + e.name;
                    if (checked) pickedRoots.put(e.fileId, path);
                    else pickedRoots.remove(e.fileId);
                    updatePickButtons();
                });
                row.addView(check);
                TextView name = text("📁  " + e.name, 15, Ui.TEXT, false);
                name.setPadding(dp(4), dp(10), dp(4), dp(10));
                name.setOnClickListener(v -> {
                    folderStack.push(new String[]{browseId, browsePath});
                    browseId = e.fileId;
                    browsePath = browsePath.isEmpty()
                            ? e.name : browsePath + "/" + e.name;
                    loadBrowse();
                });
                row.addView(name, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView enter = text("进入 ›", 13, Ui.MUTED, false);
                enter.setPadding(dp(8), dp(10), dp(8), dp(10));
                enter.setOnClickListener(v -> name.performClick());
                row.addView(enter);
                return row;
            }
        };
        list.setAdapter(browseAdapter);
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        pickCurrentBtn = smallButton("☐ 勾选当前文件夹");
        pickCurrentBtn.setOnClickListener(v -> {
            if ("/".equals(browseId)) {
                toast("先进入一个文件夹再勾选");
                return;
            }
            if (pickedRoots.containsKey(browseId)) {
                pickedRoots.remove(browseId);
            } else {
                pickedRoots.put(browseId, browsePath);
            }
            browseAdapter.notifyDataSetChanged();
            updatePickButtons();
        });
        LinearLayout.LayoutParams curLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        curLp.topMargin = dp(10);
        root.addView(pickCurrentBtn, curLp);
        Button confirm = smallButton("确认使用这些文件夹");
        pickConfirmBtn = confirm;
        confirm.setBackground(Ui.primaryButton(this));
        confirm.setTextColor(Ui.ON_ACCENT);
        confirm.setTextSize(15);
        confirm.setOnClickListener(v -> {
            if (pickedRoots.isEmpty()) {
                toast("至少勾选一个装漫画的文件夹");
                return;
            }
            saveMangaRoots(new LinkedHashMap<>(pickedRoots));
            // 换根：旧书架缓存与持久化滚动位置一并失效，
            // 新根为空/读不到时不拿旧根漫画冒充，重启也不跳旧位置
            prefs().edit().remove("manga_roots_hash")
                    .remove("manga_library_cache")
                    .remove("manga_library_roots_key")
                    .putInt("manga_library_scroll_pos", 0)
                    .putInt("manga_library_scroll_offset", 0)
                    .apply();
            libraryLoadToken++;
            displayedRootsKey = "";
            // 换了文件夹：旧书架视图和数据作废，否则会一直显示旧文件夹
            cachedLibraryRoot = null;
            cachedChaptersRoot = null;
            comics = new ArrayList<>();
            shownComics.clear();
            query = "";
            libraryScrollPos = 0;
            libraryScrollOffset = 0;
            frozenLibraryPos = 0;
            frozenLibraryOffset = 0;
            chapterScrollPos = 0;
            chapterScrollOffset = 0;
            chapterScrollComicId = null;
            pendingLibraryRestore = false;
            showLibrary();
        });
        LinearLayout.LayoutParams confirmLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        confirmLp.topMargin = dp(8);
        root.addView(confirm, confirmLp);
        updatePickButtons();
        setContentView(root);
        loadBrowse();
    }

    /** 未确认就返回：原根目录不变，回书架（首次未选则回视频页）。 */
    private void exitPickRoot() {
        if (!mangaRoots().isEmpty()) {
            showLibrary();
        } else {
            finish();
        }
    }

    private void loadBrowse() {
        browsePathView.setText(browsePath.isEmpty() ? "根目录" : browsePath);
        updatePickButtons();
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
        barsHandler.removeCallbacks(hideBarsRunnable);
        // 离开阅读器/章节层即作废未完成的流式打开，
        // 后台回调不能再弹 toast 或改已离开的视图
        openToken++;
        // 精彩画面跳转未完成就离开：作废它，免得之后手动打开
        // 同一章被旧标记劫持到标记页、冲掉保存进度
        pendingJump = null;
        Screen prevScreen = screen;
        screen = Screen.LIBRARY;
        if (backupRootsPending) {
            // 恢复备份换了根：旧书架视图/数据作废，按新根重建
            backupRootsPending = false;
            cachedLibraryRoot = null;
            cachedChaptersRoot = null;
            comics = new ArrayList<>();
            shownComics.clear();
            query = "";
            clearLibraryPosition();
            if (mangaRoots().isEmpty()) {
                showPickRoot();
                return;
            }
        }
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
            if (librarySubView != null) {
                librarySubView.setText("  " + mangaRootsLabel());
            }
            boolean orderChanged = false;
            if (sortByRecent
                    && (prevScreen == Screen.READER
                            || prevScreen == Screen.CHAPTERS)) {
                // 最近阅读：回书架按最新进度重排；
                // 顺序变了就回顶部，刚读的排最前且看得见，
                // 不被打开前的冻结位置拽到旧处
                List<String> before = new ArrayList<>();
                for (YunClient.Entry e : shownComics) {
                    before.add(e.fileId);
                }
                applyComicFilter();
                if (before.size() != shownComics.size()) {
                    orderChanged = true;
                } else {
                    for (int i = 0; i < before.size(); i++) {
                        if (!before.get(i).equals(
                                shownComics.get(i).fileId)) {
                            orderChanged = true;
                            break;
                        }
                    }
                }
                if (orderChanged) clearLibraryPosition();
            } else if (libraryAdapter != null) {
                libraryAdapter.notifyDataSetChanged();
            }
            if (orderChanged && libraryGrid != null) {
                libraryGrid.post(() ->
                        libraryGrid.setSelectionFromTop(0, 0));
            } else {
                restoreLibraryPosition();
            }
            precaptureSnapshot();
            return;
        }
        LinearLayout root = pageRoot();
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text("漫画", 26, Ui.TEXT, true));
        String rootName = mangaRootsLabel();
        TextView sub = text("  " + rootName, 12, Ui.MUTED, false);
        librarySubView = sub;
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleRow.addView(sub, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button highlightsBtn = smallButton("✦ 精彩画面");
        highlightsBtn.setOnClickListener(v -> {
            // 跳走前冻结当前书架位置，返回时回这里而不是
            // 上次点漫画卡片的旧位置
            if (libraryGrid != null) {
                libraryScrollPos = libraryGrid
                        .getFirstVisiblePosition();
                View first = libraryGrid.getChildAt(0);
                libraryScrollOffset = first == null ? 0 : first.getTop();
                frozenLibraryPos = libraryScrollPos;
                frozenLibraryOffset = libraryScrollOffset;
                saveLibraryScroll();
            }
            MangaHighlights.showList(
                    this, "全部精彩画面", MangaHighlights.list(this),
                    true, this::jumpToHighlight);
        });
        titleRow.addView(highlightsBtn);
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
        sortButton = sort;
        sort.setOnClickListener(v -> {
            sortByRecent = !sortByRecent;
            prefs().edit().putBoolean("manga_sort_recent", sortByRecent)
                    .apply();
            sort.setText(sortByRecent ? "最近阅读" : "按名称");
            clearLibraryPosition();
            applyComicFilter();
            if (libraryGrid != null) libraryGrid.setSelection(0);
        });
        actions.addView(sort, weightLp(8));
        Button change = smallButton("文件夹");
        change.setOnClickListener(v -> showPickRoot());
        actions.addView(change, weightLp(8));
        Button clear = smallButton("缓存");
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
                clearLibraryPosition();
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
        // 有二级目录（合并漫画）一级黄字只写共多少章，不写百分比；
        // 单本仍写已读百分比，未读灰色标明
        String progress = group != null
                ? "共 " + group.size() + " 章"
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
            // 《我的性感妈妈》各章前3字都是「《我的」，
            // 「我的性奴老板」前3字是「我的性」，不会并到一起。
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
                    () -> {
                        // 与点卡片一样冻结书架位置，返回时回原处；
                        // 弹窗时 grid 还在就取实时位置，取不到用已存的
                        if (libraryGrid != null) {
                            libraryScrollPos = libraryGrid
                                    .getFirstVisiblePosition();
                            View first = libraryGrid.getChildAt(0);
                            libraryScrollOffset = first == null
                                    ? 0 : first.getTop();
                        }
                        frozenLibraryPos = libraryScrollPos;
                        frozenLibraryOffset = libraryScrollOffset;
                        saveLibraryScroll();
                        openComic(comic);
                    }));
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
        LinkedHashMap<String, String> roots =
                effectiveRoots(mangaRoots());
        final String key = rootsKey(roots);
        final int token = ++libraryLoadToken;
        // 先显示上次的书架缓存（无感打开），但缓存必须与当前
        // 根集合匹配：换根后旧缓存不装，不拿旧根漫画冒充新根
        try {
            String cached = prefs().getString("manga_library_cache", "");
            boolean cacheMatches = key.equals(prefs().getString(
                    "manga_library_roots_key", ""));
            if (!cacheMatches) {
                // v98 及以前的缓存没有根集合键：用旧内容哈希里
                // 记录的根 id 集合核对，对得上才装
                String oldHash = prefs().getString(
                        "manga_roots_hash", "");
                if (!oldHash.isEmpty()) {
                    java.util.Set<String> oldIds =
                            new java.util.HashSet<>();
                    for (String part : oldHash.split(";")) {
                        int eq = part.indexOf('=');
                        if (eq > 0) oldIds.add(part.substring(0, eq));
                    }
                    cacheMatches = oldIds.equals(roots.keySet());
                }
            }
            if (cacheMatches && cached != null && !cached.isEmpty()
                    && comics.isEmpty()) {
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
                displayedRootsKey = key;
                applyComicFilter();
            }
        } catch (Exception ignored) {
        }
        libraryStatus.setText("正在核对漫画文件夹…");
        ioPool.execute(() -> {
            try {
                // 每根单独收集，全部成功才替换书架/写缓存；
                // 任一根失败保留上次完整书架，不用部分结果覆盖
                Map<String, List<YunClient.Entry>> perRoot =
                        new LinkedHashMap<>();
                StringBuilder hashParts = new StringBuilder();
                List<String> failedNames = new ArrayList<>();
                for (Map.Entry<String, String> root : roots.entrySet()) {
                    List<YunClient.Entry> rootEntries;
                    try {
                        rootEntries = client.listEntries(root.getKey());
                    } catch (Exception e) {
                        String path = root.getValue() == null
                                ? "" : root.getValue();
                        failedNames.add(path.isEmpty()
                                ? root.getKey() : path);
                        continue;
                    }
                    hashParts.append(root.getKey()).append('=')
                            .append(ScanCache.childHash(rootEntries))
                            .append(';');
                    List<YunClient.Entry> subFolders = new ArrayList<>();
                    int rootImages = 0;
                    for (YunClient.Entry e : rootEntries) {
                        if (e.folder) subFolders.add(e);
                        else if (isImage(e.name)) rootImages++;
                    }
                    if (subFolders.isEmpty() && rootImages > 0) {
                        // 根里直接是图片：这个根本身就是一部漫画
                        YunClient.Entry self = new YunClient.Entry();
                        self.fileId = root.getKey();
                        String path = root.getValue();
                        int slash = path == null ? -1
                                : path.lastIndexOf('/');
                        self.name = path == null || path.isEmpty()
                                ? "漫画"
                                : slash >= 0
                                        ? path.substring(slash + 1)
                                        : path;
                        if (self.name.isEmpty()) self.name = "漫画";
                        self.folder = true;
                        subFolders.add(self);
                    }
                    perRoot.put(root.getKey(), subFolders);
                }
                if (!failedNames.isEmpty()) {
                    // 部分/全部失败：书架与缓存原样保留，只报没读到的
                    final String names =
                            String.join("、", failedNames);
                    runOnUiThread(() -> {
                        if (token != libraryLoadToken) return;
                        libraryStatus.setText(comics.isEmpty()
                                ? "没读到漫画文件夹：" + names
                                        + "（点刷新重试）"
                                : "没读到 " + failedNames.size()
                                        + " 个文件夹（" + names
                                        + "），已保留上次完整书架，"
                                        + "点刷新重试");
                    });
                    return;
                }
                // 父子根兜底去重：某根若已作为子文件夹出现在
                // 另一根的列表里（路径记录失效时），它的内容
                // 已被父根那张卡覆盖，不再重复列
                java.util.Set<String> coveredRoots =
                        new java.util.HashSet<>();
                for (Map.Entry<String, List<YunClient.Entry>> e
                        : perRoot.entrySet()) {
                    for (YunClient.Entry sub : e.getValue()) {
                        if (!sub.fileId.equals(e.getKey())
                                && perRoot.containsKey(sub.fileId)) {
                            coveredRoots.add(sub.fileId);
                        }
                    }
                }
                List<YunClient.Entry> folders = new ArrayList<>();
                Set<String> seenIds = new java.util.HashSet<>();
                for (Map.Entry<String, List<YunClient.Entry>> e
                        : perRoot.entrySet()) {
                    if (coveredRoots.contains(e.getKey())) continue;
                    for (YunClient.Entry sub : e.getValue()) {
                        if (seenIds.add(sub.fileId)) folders.add(sub);
                    }
                }
                String rootsHash = hashParts.toString();
                boolean unchanged = !forceFull && !comics.isEmpty()
                        && key.equals(displayedRootsKey)
                        && rootsHash.equals(prefs().getString(
                                "manga_roots_hash", ""));
                if (unchanged) {
                    runOnUiThread(() -> {
                        if (token != libraryLoadToken) return;
                        libraryStatus.setText(
                                "共 " + comics.size()
                                        + " 部漫画（已核对，无变化，"
                                        + "长按刷新可全量）");
                    });
                    return;
                }
                if (folders.isEmpty() && !comics.isEmpty()
                        && !forceFull && key.equals(displayedRootsKey)) {
                    // 同一根集合核对为空（疑似接口抽风）：保留
                    // 本地书架且不写缓存；换了新根则下面照常
                    // 显示空，不冒充旧根
                    runOnUiThread(() -> {
                        if (token != libraryLoadToken) return;
                        libraryStatus.setText(
                                "核对结果为空，已保留本地书架"
                                        + "（长按刷新全量复核）");
                    });
                    return;
                }
                // 全部成功才写缓存/哈希/根集合键
                try {
                    org.json.JSONArray arr = new org.json.JSONArray();
                    for (YunClient.Entry e : folders) {
                        org.json.JSONObject o = new org.json.JSONObject();
                        o.put("fileId", e.fileId);
                        o.put("name", e.name);
                        arr.put(o);
                    }
                    prefs().edit()
                            .putString("manga_library_cache",
                                    arr.toString())
                            .putString("manga_roots_hash", rootsHash)
                            .putString("manga_library_roots_key", key)
                            .apply();
                } catch (Exception ignored) {
                }
                List<YunClient.Entry> merged =
                        mergeChapterFolders(folders);
                runOnUiThread(() -> {
                    if (token != libraryLoadToken) return;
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
                    int pos = libraryGrid == null ? 0
                            : libraryGrid.getFirstVisiblePosition();
                    View firstChild = libraryGrid == null ? null
                            : libraryGrid.getChildAt(0);
                    int offset = firstChild == null ? 0 : firstChild.getTop();
                    comics = merged;
                    displayedRootsKey = key;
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
                    libraryStatus.setText(comics.isEmpty()
                            ? "所选文件夹里没有漫画，点「文件夹」"
                                    + "确认位置"
                            : "共 " + comics.size()
                                    + " 部漫画，点封面开始看");
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (token != libraryLoadToken) return;
                    libraryStatus.setText(comics.isEmpty()
                            ? "读取失败：" + e.getMessage()
                                    + "（点刷新重试）"
                            : "网络不通，显示的是上次的书架"
                                    + "（点刷新重试）");
                });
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
            Collections.sort(shownComics, (a, b) -> {
                long ta = recentTime(a);
                long tb = recentTime(b);
                if (ta != tb) return Long.compare(tb, ta);
                return naturalCompare(a.name, b.name);
            });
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
                            // 顶层有图片、同时有子章节，且精彩画面
                            // 跳转目标是子章节：直接进目标章，
                            // 不能静默停在顶层阅读器还留着 pending
                            // 劫持下一次手动打开
                            if (!readerStarted[0] && pendingJump != null
                                    && comic.fileId.equals(
                                            pendingJump.comicId)
                                    && !comic.fileId.equals(
                                            pendingJump.chapterId)) {
                                int jumpIdx = chapterIndexOf(
                                        pendingJump.chapterId);
                                if (jumpIdx >= 0) {
                                    cameFromChapters = true;
                                    openChapterForJump(jumpIdx, true);
                                    return;
                                }
                                if (!done) {
                                    // 目标子章节可能还没流式列到，
                                    // 等下一批再判定，不先开顶层
                                    return;
                                }
                                pendingJump = null;
                                toast("标记的章节找不到了，先打开这部漫画");
                            }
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
                                // 从精彩画面总览跳进来：直接进对应章节，
                                // 不停在章节列表
                                int jumpIdx = pendingJump != null
                                        && comic.fileId.equals(
                                                pendingJump.comicId)
                                        ? chapterIndexOf(
                                                pendingJump.chapterId)
                                        : -1;
                                if (jumpIdx >= 0) {
                                    cameFromChapters = true;
                                    openChapterForJump(jumpIdx, true);
                                } else {
                                    boolean hadJump = pendingJump != null
                                            && comic.fileId.equals(
                                                    pendingJump.comicId);
                                    showChapters();
                                    if (hadJump) toast(
                                            "标记的章节找不到了，先打开章节列表");
                                }
                            } else {
                                pendingJump = null;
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
                        pendingJump = null;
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

    /**
     * 章节列表应停的位置：换了一部漫画就重置（有当前章则对齐
     * 当前章，否则回顶部），不串用上一部的滚动位置；同一部
     * 漫画保留刚才滚动到的位置，但当前章已不在保存的视口
     * 范围内（跳章/上一章下一章后返回）时对齐当前章。
     */
    private int chapterListTargetPos() {
        if (currentComic == null) return 0;
        if (!currentComic.fileId.equals(chapterScrollComicId)) {
            chapterScrollComicId = currentComic.fileId;
            chapterScrollPos = chapterIndex >= 0 ? chapterIndex : 0;
            chapterScrollOffset = 0;
            return chapterScrollPos;
        }
        if (chapterIndex >= 0
                && (chapterIndex < chapterScrollPos
                        || chapterIndex > chapterScrollPos + 11)) {
            chapterScrollPos = chapterIndex;
            chapterScrollOffset = 0;
        }
        return Math.max(0, Math.min(chapterScrollPos,
                Math.max(0, chapters.size() - 1)));
    }

    private void showChapters() {
        barsHandler.removeCallbacks(hideBarsRunnable);
        animatedChapterCards.clear();
        openToken++;
        pendingJump = null;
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
                final int pos = chapterListTargetPos();
                final int off = chapterScrollOffset;
                chaptersGrid.post(() -> chaptersGrid
                        .setSelectionFromTop(pos, off));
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
                // 纯滚动也记位置（含行内偏移）：不点章节、
                // 返回书架再进来也停在刚才滚到的地方。
                // 初次布局的 0 会被下面 post 的恢复位置覆盖回
                if (currentComic != null && total > 0) {
                    chapterScrollPos = first;
                    View firstChild = view.getChildAt(0);
                    chapterScrollOffset = firstChild == null
                            ? 0 : firstChild.getTop();
                    chapterScrollComicId = currentComic.fileId;
                }
                updateVisibleCovers(first, visibleCount, chapters);
            }
        });
        final int targetPos = chapterListTargetPos();
        final int targetOffset = chapterScrollOffset;
        grid.post(() -> grid.setSelectionFromTop(targetPos,
                targetOffset));
        grid.setOnItemClickListener((p, v, position, id) -> {
            chapterScrollPos = grid.getFirstVisiblePosition();
            View firstChild = grid.getChildAt(0);
            chapterScrollOffset = firstChild == null
                    ? 0 : firstChild.getTop();
            chapterScrollComicId = currentComic.fileId;
            openChapter(position, true);
        });
        root.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        Button back = smallButton("‹ 回书架");
        back.setOnClickListener(v -> showLibrary());
        bottomRow.addView(back, weightLp(0));
        Button highlightsBtn = smallButton("✦ 精彩画面");
        highlightsBtn.setOnClickListener(v -> {
            if (chaptersGrid != null) {
                chapterScrollPos = chaptersGrid
                        .getFirstVisiblePosition();
                View firstChild = chaptersGrid.getChildAt(0);
                chapterScrollOffset = firstChild == null
                        ? 0 : firstChild.getTop();
                if (currentComic != null) {
                    chapterScrollComicId = currentComic.fileId;
                }
            }
            showComicHighlights();
        });
        bottomRow.addView(highlightsBtn, weightLp(8));
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        backLp.topMargin = dp(10);
        root.addView(bottomRow, backLp);
        cachedChaptersRoot = root;
        cachedChaptersComicId = currentComic.fileId;
        setContentView(root);
        bounceIn(root);
    }

    /** 手动打开章节：作废未完成的精彩画面跳转，免得之后打开
     *  目标章时被旧标记劫持到标记页。 */
    private void openChapter(int index, boolean resume) {
        pendingJump = null;
        openChapterForJump(index, resume);
    }

    private void openChapterForJump(int index, boolean resume) {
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
                                pendingJump = null;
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
                        pendingJump = null;
                        toast("打开失败：" + e.getMessage());
                    }
                });
            }
        });
    }

    /** 流式补页：按 fileId 锚定当前页（条漫/单页都锚），
     *  保留行内滚动偏移；补齐后一次性跳到保存页或第一页。 */
    private void appendPages(List<YunClient.Entry> images, boolean done) {
        if (screen != Screen.READER) return;
        pagesIncomplete = !done;
        if (done) {
            // 页表已补齐（images 为完整有序表）：修正标记真实页码
            final String comicId = currentComic == null ? null
                    : currentComic.fileId;
            final String chapterId = currentChapterId();
            final List<String> ids = new ArrayList<>();
            for (YunClient.Entry page : images) ids.add(page.fileId);
            if (comicId != null) {
                ioPool.execute(() -> MangaHighlights
                        .correctPageIndexes(this, comicId, chapterId,
                                ids));
            }
        }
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

    /** 页表补齐后修正本章标记的真实页码（流式中标记存的是子集下标）。 */
    private void correctMarkPageIndexes() {
        if (currentComic == null || pages.isEmpty()) return;
        final String comicId = currentComic.fileId;
        final String chapterId = currentChapterId();
        final List<String> ids = new ArrayList<>();
        for (YunClient.Entry page : pages) ids.add(page.fileId);
        ioPool.execute(() -> MangaHighlights.correctPageIndexes(
                this, comicId, chapterId, ids));
    }

    // ---------------- 阅读器 ----------------
    private void startReader(List<YunClient.Entry> images, String title,
                             boolean resume) {
        screen = Screen.READER;
        pages = images;
        readerComicId = currentComic == null ? null : currentComic.fileId;
        readerChapterIndex = chapterIndex;
        readerChapterId = chapterIndex >= 0
                && chapterIndex < chapters.size()
                ? chapters.get(chapterIndex).fileId : readerComicId;
        readerChapterName = chapterIndex >= 0
                && chapterIndex < chapters.size()
                ? chapters.get(chapterIndex).name : "";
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
        // 精彩画面跳转优先于保存进度：按页 fileId 锚定，
        // 页表未补齐时走 pendingResume 等补齐再定位
        if (pendingJump != null && currentComic != null
                && pendingJump.comicId.equals(currentComic.fileId)
                && pendingJump.chapterId.equals(chapterId)) {
            readerFreshOpen = false;
            int found = -1;
            for (int i = 0; i < pages.size(); i++) {
                if (pendingJump.pageFileId.equals(pages.get(i).fileId)) {
                    found = i;
                    break;
                }
            }
            if (found >= 0) {
                currentPage = found;
                pendingResumePage = -1;
                pendingResumePageId = null;
            } else if (pagesIncomplete) {
                pendingResumePage = Math.max(0, pendingJump.pageIndex);
                pendingResumePageId = pendingJump.pageFileId;
                currentPage = Math.min(pendingResumePage,
                        pages.size() - 1);
            } else {
                currentPage = Math.max(0, Math.min(
                        pendingJump.pageIndex, pages.size() - 1));
            }
            pendingJump = null;
        }
        if (!pagesIncomplete) correctMarkPageIndexes();
        stopAllAnimated();
        buildReader(title);
        jumpToPage(currentPage);
    }

    private void buildReader(String title) {
        // 新列表不在滚动：清掉旧列表可能残留的 FLING 状态，
        // 免得放大按下时误停一个根本没在滚的列表。
        readerScrollState = AbsListView.OnScrollListener
                .SCROLL_STATE_IDLE;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        readerRoot = root;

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
                    // 滑动中顶/底栏完全隐藏，不遮内容
                    readerWasScrolling = true;
                    hideBars();
                } else if (state == AbsListView.OnScrollListener
                        .SCROLL_STATE_IDLE && readerWasScrolling) {
                    // 松手/惯性滚动停下不呼出：保持隐藏，
                    // 只有单点屏幕才切换顶/底栏显隐
                    readerWasScrolling = false;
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
        readerZoom = pinchZoom;
        // 放大状态按下停惯性用：列表真实滚动状态（交还 fling 时
        // OnScrollListener 会报 FLING，停下报 IDLE）。
        pinchZoom.setListFlingingSupplier(() ->
                readerScrollState
                        == AbsListView.OnScrollListener.SCROLL_STATE_FLING);
        // 条漫单点切换顶/底栏（双击还原、双指缩放、滑动都不触发，
        // 由 PinchZoomLayout 的 onSingleTapConfirmed 区分）
        pinchZoom.setOnSingleTapListener(() -> {
            if (!pageMode && screen == Screen.READER) toggleBars();
        });
        // 开始捏合/屏内平移即算用户已动过：页表未补齐时补齐后
        // 不再自动跳走；同时隐藏顶/底栏（与列表滚动口径一致，
        // 不让栏盖着内容等 3 秒计时）。
        pinchZoom.setOnZoomInteractListener(() -> {
            readerUserMoved = true;
            pendingResumePage = -1;
            pendingResumePageId = null;
            hideBars();
        });
        // 捏合/平移结束：列表没滚过就没有 onScroll 存进度，
        // 按屏上正在看的页落盘（saveProgressNow 取屏中心页）。
        pinchZoom.setOnZoomInteractEndListener(() -> {
            if (!pageMode && screen == Screen.READER) {
                saveProgressNow();
            }
        });
        // 放大平移到边界后交还列表滚动：等同用户手动滚动——
        // 取消待恢复定位、隐藏顶/底栏，布局后同步当前页/进度。
        // scrollListBy 不保证触发 onScroll，这里自己补一次同步。
        pinchZoom.setOnPanScrollListener(() -> {
            readerUserMoved = true;
            pendingResumePage = -1;
            pendingResumePageId = null;
            hideBars();
            if (zoomScrollSyncPosted || readerList == null) return;
            zoomScrollSyncPosted = true;
            ListView listAtPost = readerList;
            listAtPost.post(() -> {
                zoomScrollSyncPosted = false;
                if (pageMode || readerList != listAtPost
                        || pages.isEmpty()) {
                    return;
                }
                int first = readerList.getFirstVisiblePosition();
                if (first >= 0 && first < pages.size()
                        && first != currentPage) {
                    currentPage = first;
                    onPageChanged();
                }
            });
        });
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
        markBtn = smallButton("✦ 标记");
        // 放大贴下边界时 currentPage 是被裁掉的首行，标记要落在
        // 屏上正在看的页（屏中心页），未放大时即 currentPage。
        markBtn.setOnClickListener(v -> toggleMark(screenCenterPage()));
        topBar.addView(markBtn);
        Button highlightsBtn = smallButton("精彩");
        highlightsBtn.setOnClickListener(v -> showComicHighlights());
        LinearLayout.LayoutParams hlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        hlLp.leftMargin = dp(8);
        topBar.addView(highlightsBtn, hlLp);
        Button mode = smallButton(pageMode ? "条漫模式" : "单页模式");
        LinearLayout.LayoutParams modeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        modeLp.leftMargin = dp(8);
        mode.setLayoutParams(modeLp);
        mode.setOnClickListener(v -> {
            // 条漫放大切单页：落到屏上正在看的页（屏中心），
            // 不是被裁掉的首行；须在翻 pageMode 前取
            // （screenCenterPage 按条漫口径算）。
            int target = pageMode ? currentPage : screenCenterPage();
            pageMode = !pageMode;
            prefs().edit().putInt("manga_mode", pageMode ? 1 : 0).apply();
            mode.setText(pageMode ? "条漫模式" : "单页模式");
            applyReaderMode();
            jumpToPage(target);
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
                barsHandler.removeCallbacks(hideBarsRunnable);
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                seekFromUser = false;
                scheduleHideBars();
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
        readerBars.setVisibility(View.VISIBLE);
        setContentView(root);
        applyReaderMode();
        onPageChanged();
        scheduleHideBars();
    }

    private void applyReaderMode() {
        readerList.setVisibility(pageMode ? View.GONE : View.VISIBLE);
        pageImage.setVisibility(pageMode ? View.VISIBLE : View.GONE);
        refreshAnimatedPlayback();
    }

    // ---------------- 动图（动态 WebP / APNG / GIF） ----------------
    /** 该 kind 的动图现在该不该播：条漫只在条漫模式播、单页只在
     *  单页模式播，避免被盖住的图还在后台耗电。 */
    private boolean shouldPlayAnimated(int kind) {
        if (screen != Screen.READER) return false;
        return kind == ANIM_STRIP ? !pageMode : pageMode;
    }

    private boolean animatedApplied(ImageView view, String fileId) {
        AnimBinding binding = animBindings.get(view);
        return binding != null && binding.drawable != null
                && fileId.equals(binding.fileId);
    }

    /**
     * 静态第一帧显示后调用：本地文件是动图就异步解码动画替换上去。
     * 只读已下载的缓存文件，不自己下载（避免与 loadPageBitmap 抢
     * 同一 .tmp）；解码在 pagePool，不堵翻页。API 28 以下直接返回，
     * 保持静态第一帧。onApplied 在 UI 线程、动画已上屏时回调。
     */
    private void bindAnimated(ImageView view, YunClient.Entry page,
                              int kind, Runnable onApplied) {
        if (Build.VERSION.SDK_INT < 28) return;
        AnimBinding binding = animBindings.get(view);
        if (binding == null) {
            binding = new AnimBinding();
            animBindings.put(view, binding);
        }
        if (!binding.listenerAdded) {
            binding.listenerAdded = true;
            view.addOnAttachStateChangeListener(
                    new View.OnAttachStateChangeListener() {
                        @Override
                        public void onViewAttachedToWindow(View v) {
                            AnimBinding b = animBindings.get(v);
                            if (b != null && b.drawable != null
                                    && shouldPlayAnimated(b.kind)) {
                                AnimatedImage.start(b.drawable);
                            }
                        }

                        @Override
                        public void onViewDetachedFromWindow(View v) {
                            // 条漫行滚走/回收、退出阅读器：立刻停，
                            // 只播屏幕上看得见的
                            AnimBinding b = animBindings.get(v);
                            if (b != null && b.drawable != null) {
                                AnimatedImage.stop(b.drawable);
                            }
                        }
                    });
        }
        if (animatedApplied(view, page.fileId)) {
            binding.kind = kind;
            if (shouldPlayAnimated(kind)
                    && view.isAttachedToWindow()) {
                AnimatedImage.start(binding.drawable);
            }
            return;
        }
        if (page.fileId.equals(binding.fileId) && binding.decoding) {
            binding.kind = kind;
            return;
        }
        if (Boolean.FALSE.equals(animatedKnown.get(page.fileId))) {
            // 切到静态页：停掉上一页动画，别在看不见处继续跑
            if (binding.drawable != null) {
                AnimatedImage.stop(binding.drawable);
                binding.drawable = null;
            }
            binding.fileId = page.fileId;
            binding.kind = kind;
            binding.generation++;
            return;
        }
        if (binding.drawable != null) {
            AnimatedImage.stop(binding.drawable);
            binding.drawable = null;
        }
        binding.fileId = page.fileId;
        binding.kind = kind;
        final int generation = ++binding.generation;
        final AnimBinding bound = binding;
        File local = new File(pageDir(), sha1(page.fileId));
        if (!local.exists() || local.length() == 0) return;
        binding.decoding = true;
        pagePool.execute(() -> {
            boolean animated = AnimatedSniff.isAnimated(local);
            animatedKnown.put(page.fileId, animated);
            if (!animated) {
                bound.decoding = false;
                return;
            }
            Drawable drawable = AnimatedImage.decode(local, 1080);
            if (drawable == null) {
                bound.decoding = false;
                return;
            }
            runOnUiThread(() -> {
                // 代际/页码对不上说明已翻走或行被复用，丢弃防串图
                if (bound.generation != generation
                        || !page.fileId.equals(bound.fileId)
                        || animBindings.get(view) != bound) {
                    return;
                }
                bound.decoding = false;
                bound.drawable = drawable;
                if (drawable.getIntrinsicWidth() > 0) {
                    aspects.put(page.fileId,
                            (float) drawable.getIntrinsicHeight()
                                    / drawable.getIntrinsicWidth());
                }
                view.setImageDrawable(drawable);
                if (shouldPlayAnimated(bound.kind)
                        && view.isAttachedToWindow()) {
                    AnimatedImage.start(drawable);
                }
                if (onApplied != null) onApplied.run();
            });
        });
    }

    /** 按当前模式统一启停所有已绑动图。 */
    private void refreshAnimatedPlayback() {
        if (Build.VERSION.SDK_INT < 28) return;
        for (Map.Entry<ImageView, AnimBinding> e
                : animBindings.entrySet()) {
            AnimBinding binding = e.getValue();
            if (binding.drawable == null) continue;
            if (shouldPlayAnimated(binding.kind)
                    && e.getKey().isAttachedToWindow()) {
                AnimatedImage.start(binding.drawable);
            } else {
                AnimatedImage.stop(binding.drawable);
            }
        }
    }

    private void stopAllAnimated() {
        if (Build.VERSION.SDK_INT < 28) return;
        for (AnimBinding binding : animBindings.values()) {
            if (binding.drawable != null) {
                AnimatedImage.stop(binding.drawable);
            }
        }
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
        Runnable bindStripAnimated = () -> bindAnimated(image, page,
                ANIM_STRIP, () -> {
                    loadingText.setVisibility(View.GONE);
                    Float ratio = aspects.get(page.fileId);
                    if (ratio != null) {
                        int realHeight = (int) (screenWidth * ratio);
                        if (Math.abs(realHeight
                                - image.getLayoutParams().height) > 2) {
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
        Bitmap cached = bitmapCache.get(page.fileId);
        if (cached != null) {
            image.setImageBitmap(cached);
            loadingText.setVisibility(View.GONE);
            bindStripAnimated.run();
        } else {
            loadPageBitmap(page, bitmap -> {
                if (screen == Screen.READER && !pageMode) {
                    if (bitmap != null
                            && !animatedApplied(image, page.fileId)) {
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
                    // 文件已落盘（静态解码失败也一样），试动图
                    bindStripAnimated.run();
                }
            });
        }
        prefetch(position + 1, 4);
        return frame;
    }

    private void setupPageGestures() {
        // 单页开始捏合/放大平移同样算用户已动过并隐栏：页表未
        // 补齐时立刻放大看，补齐后不能被自动定位跳走。
        pageImage.setOnZoomInteractListener(() -> {
            readerUserMoved = true;
            pendingResumePage = -1;
            pendingResumePageId = null;
            hideBars();
        });
        pageImage.setListener(new ZoomImageView.Listener() {
            @Override
            public void onTap(float xFraction, float yFraction) {
                if (yFraction < 0.08f || yFraction > 0.92f) {
                    // 屏幕顶部/底部边缘点按呼出/隐藏顶底栏
                    toggleBars();
                } else if (xFraction < 1f / 3f) {
                    readerUserMoved = true;
                    pendingResumePage = -1;
                    pendingResumePageId = null;
                    jumpToPage(currentPage - 1);
                    if (barsVisible) scheduleHideBars();
                } else if (xFraction > 2f / 3f) {
                    readerUserMoved = true;
                    pendingResumePage = -1;
                    pendingResumePageId = null;
                    jumpToPage(currentPage + 1);
                    if (barsVisible) scheduleHideBars();
                }
            }

            @Override
            public void onSwipe(boolean next) {
                readerUserMoved = true;
                pendingResumePage = -1;
                pendingResumePageId = null;
                jumpToPage(currentPage + (next ? 1 : -1));
                if (barsVisible) scheduleHideBars();
            }
        });
    }

    private void showBars() {
        if (readerBars == null) return;
        barsVisible = true;
        readerBars.setVisibility(View.VISIBLE);
        // 栏呼出时按屏上正在看的页刷新标记状态：放大平移期间
        // currentPage 不变，按钮状态可能还停在平移前的页。
        refreshMarkButtons();
        scheduleHideBars();
    }

    private void hideBars() {
        barsHandler.removeCallbacks(hideBarsRunnable);
        barsVisible = false;
        if (readerBars != null) readerBars.setVisibility(View.GONE);
    }

    private void scheduleHideBars() {
        barsHandler.removeCallbacks(hideBarsRunnable);
        barsHandler.postDelayed(hideBarsRunnable, 3000);
    }

    private void toggleBars() {
        if (barsVisible) hideBars();
        else showBars();
    }

    /**
     * 屏上正在看的页：条漫放大时 currentPage 是列表首行，贴下
     * 边界时首行已被裁到屏外，屏中心落在后面 1-2 页，标记/存
     * 进度要落到屏中心这页。未放大/单页时即 currentPage，不改
     * 标签/滑杆的首行语义。按缩放变换把屏中心换算回列表坐标，
     * 落在哪个可见行就是哪页；算不出（未布局）退回 currentPage。
     */
    private int screenCenterPage() {
        if (pageMode || readerZoom == null || !readerZoom.isZoomed()
                || readerList == null || pages.isEmpty()
                || readerZoom.getHeight() <= 0
                || readerList.getChildCount() == 0) {
            return currentPage;
        }
        float scale = readerZoom.zoomScale();
        if (scale <= 0f) return currentPage;
        float listY = (readerZoom.getHeight() / 2f
                - readerZoom.zoomTranslateY()) / scale;
        int first = readerList.getFirstVisiblePosition();
        int found = first + readerList.getChildCount() - 1;
        for (int i = 0; i < readerList.getChildCount(); i++) {
            View child = readerList.getChildAt(i);
            if (listY < child.getBottom()) {
                found = first + i;
                break;
            }
        }
        return Math.max(0, Math.min(found, pages.size() - 1));
    }

    private void jumpToPage(int page) {
        if (pages.isEmpty()) return;
        currentPage = Math.max(0, Math.min(page, pages.size() - 1));
        // 跳转（滑杆/精彩画面/切模式/补齐自动定位/换章重建）先
        // 重置缩放平移再定位：放大贴下边界时只 setSelection 会把
        // 目标页页首裁在屏外、标签与屏上对不上。补齐自动定位走
        // 这里时用户还没动过（捏合/平移已置 readerUserMoved，
        // 自动定位不会发生），重置是空操作，不误伤恢复进度；
        // 批次锚定不走这里，放大阅读中补页不重置缩放。
        if (readerZoom != null) readerZoom.resetZoom();
        if (pageMode) {
            if (pageImage != null) pageImage.resetZoom();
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
            if (!animatedApplied(pageImage, page.fileId)) {
                pageImage.setImageBitmap(cached);
            }
            bindAnimated(pageImage, page, ANIM_SINGLE, null);
        } else {
            if (!animatedApplied(pageImage, page.fileId)) {
                pageImage.setImageBitmap(null);
            }
            final int target = currentPage;
            loadPageBitmap(page, bitmap -> {
                if (pageMode && currentPage == target
                        && screen == Screen.READER
                        && target < pages.size()
                        && pages.get(target).fileId.equals(page.fileId)) {
                    if (bitmap != null && !animatedApplied(
                            pageImage, page.fileId)) {
                        pageImage.setImageBitmap(bitmap);
                    }
                    bindAnimated(pageImage, page, ANIM_SINGLE, null);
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
        refreshMarkButtons();
        saveProgressNow();
    }

    /** 进度落盘：带当前页 fileId 锚定，页表未补齐时也存，
     *  退出重进按 fileId 找回真实页码，不会丢记录。 */
    private void saveProgressNow() {
        if ((pendingResumePage > 0 || pendingResumePageId != null)
                && !readerUserMoved) {
            return;
        }
        // 按屏上实际显示的漫画/章节存：新章加载中 chapterIndex
        // 已切走，旧页进度不能串写到新章
        String comicId = readerComicId != null ? readerComicId
                : currentComic == null ? null : currentComic.fileId;
        if (comicId == null || pages.isEmpty()
                || currentPage < 0 || currentPage >= pages.size()) {
            return;
        }
        String chapterId = readerChapterId != null
                ? readerChapterId : comicId;
        int total = pages.size();
        if (pagesIncomplete) {
            String[] old = savedProgress(comicId);
            if (old != null && chapterId.equals(old[0])) {
                total = Math.max(total, parseInt(old[2]));
            }
        }
        // 放大时存屏上正在看的页（屏中心），不是被裁掉的首行；
        // 跳转路径已先重置缩放，这里取到的就是跳转目标页，
        // 不会把目标存成跳转前的旧页。
        int savePage = screenCenterPage();
        if (savePage < 0 || savePage >= pages.size()) {
            savePage = currentPage;
        }
        String value = chapterId + "|" + savePage + "|" + total
                + "|" + System.currentTimeMillis()
                + "|" + pages.get(savePage).fileId;
        android.content.SharedPreferences.Editor editor = prefs().edit()
                .putString(progressKey(comicId), value);
        // 每章单独存一份，章节卡片才能分别显示该章百分比
        if (!chapterId.equals(comicId)) {
            editor.putString(progressKey(chapterId), value);
        }
        editor.apply();
    }

    /**
     * 只更新最近阅读时间戳，进度记录其余字段（章节/页码/
     * 总页/页锚点）原样保留，绝不覆盖阅读进度页码。
     * 整部与当前章两份记录都刷（最近排序取两者最新）。
     */
    private void touchRecentTimestamp() {
        String comicId = readerComicId != null ? readerComicId
                : currentComic == null ? null : currentComic.fileId;
        if (comicId == null) return;
        String chapterId = readerChapterId != null
                ? readerChapterId : comicId;
        long now = System.currentTimeMillis();
        android.content.SharedPreferences.Editor editor =
                prefs().edit();
        boolean changed = false;
        for (String id : new String[]{comicId, chapterId}) {
            String[] saved = savedProgress(id);
            if (saved == null || saved.length < 4) continue;
            saved[3] = String.valueOf(now);
            editor.putString(progressKey(id),
                    String.join("|", saved));
            changed = true;
        }
        if (changed) editor.apply();
    }

    // ---------------- 精彩画面 ----------------
    /** 屏上阅读器实际显示的章节 id（加载新章期间仍是旧章）。 */
    private String currentChapterId() {
        if (readerChapterId != null) return readerChapterId;
        return chapterIndex >= 0 && chapterIndex < chapters.size()
                ? chapters.get(chapterIndex).fileId
                : currentComic.fileId;
    }

    private int chapterIndexOf(String chapterId) {
        for (int i = 0; i < chapters.size(); i++) {
            if (chapters.get(i).fileId.equals(chapterId)) return i;
        }
        return -1;
    }

    private void refreshMarkButtons() {
        String comicId = readerComicId != null ? readerComicId
                : currentComic == null ? null : currentComic.fileId;
        if (comicId == null || pages.isEmpty()) return;
        // 按钮状态与点击标记同一口径：放大时看屏中心页
        int markPage = screenCenterPage();
        if (markBtn != null && markPage >= 0
                && markPage < pages.size()) {
            boolean marked = MangaHighlights.isMarked(this,
                    comicId, currentChapterId(),
                    pages.get(markPage).fileId);
            markBtn.setText(marked ? "✦ 已标记" : "✦ 标记");
            markBtn.setTextColor(marked ? Ui.ACCENT : Ui.TEXT);
        }
    }

    /** 标记/取消标记某一页（条漫当前页、单页共用）。 */
    private void toggleMark(int pageIndex) {
        // 按屏上旧章身份标记：新章加载中点标记不能串到新章
        String comicId = readerComicId != null ? readerComicId
                : currentComic == null ? null : currentComic.fileId;
        if (comicId == null || pageIndex < 0
                || pageIndex >= pages.size()) return;
        YunClient.Entry page = pages.get(pageIndex);
        String chapterId = currentChapterId();
        String markId = MangaHighlights.makeId(comicId,
                chapterId, page.fileId);
        if (markBusy.contains(markId)) return;
        if (MangaHighlights.isMarked(this, comicId,
                chapterId, page.fileId)) {
            MangaHighlights.Item item = new MangaHighlights.Item();
            item.id = MangaHighlights.makeId(comicId,
                    chapterId, page.fileId);
            MangaHighlights.delete(this, item);
            toast("已取消标记");
            refreshMarkButtons();
            return;
        }
        MangaHighlights.Item item = new MangaHighlights.Item();
        item.comicId = comicId;
        item.comicName = comicId.equals(
                currentComic == null ? null : currentComic.fileId)
                ? currentComic.name : "";
        item.chapterId = chapterId;
        item.chapterName = readerChapterName;
        item.chapterIndex = readerChapterIndex;
        item.pageFileId = page.fileId;
        item.pageName = page.name;
        item.pageIndex = pageIndex;
        Bitmap cached = bitmapCache.get(page.fileId);
        markBusy.add(markId);
        ioPool.execute(() -> {
            try {
                Bitmap thumb = cached;
                if (thumb == null) {
                    File local = new File(pageDir(), sha1(page.fileId));
                    if (local.exists() && local.length() > 0) {
                        thumb = decodeSampled(local, 720);
                    }
                }
                MangaHighlights.add(this, item, thumb);
                runOnUiThread(() -> {
                    markBusy.remove(markId);
                    toast("已标记精彩画面 · 第 " + (pageIndex + 1) + " 页");
                    refreshMarkButtons();
                });
                if (thumb == null) {
                    // 图还没下载到：先存标记，图到了再补缩略图；
                    // 补图前若已被取消标记就不再写回
                    loadPageBitmap(page, bitmap -> {
                        if (bitmap != null && MangaHighlights.isMarked(
                                this, item.comicId, item.chapterId,
                                item.pageFileId)) {
                            ioPool.execute(() -> {
                                try {
                                    MangaHighlights.add(this, item, bitmap);
                                } catch (Exception ignored) { }
                            });
                        }
                    });
                }
            } catch (Exception e) {
                runOnUiThread(() -> {
                    markBusy.remove(markId);
                    toast("标记失败：" + e.getMessage());
                });
            }
        });
    }

    private void showComicHighlights() {
        if (currentComic == null) return;
        // 关闭后刷新标记按钮：列表里删了当前页标记时，
        // 顶栏不能还显示「已标记」
        MangaHighlights.showList(this, "精彩画面 · " + currentComic.name,
                MangaHighlights.listFor(this, currentComic.fileId),
                false, this::jumpToHighlight, this::refreshMarkButtons);
    }

    /** 总览点一条：跨漫画/跨章节跳到标记页。 */
    private void jumpToHighlight(MangaHighlights.Item item) {
        if (currentComic != null
                && item.comicId.equals(currentComic.fileId)
                && item.comicId.equals(readerComicId)
                && screen == Screen.READER) {
            if (item.chapterId.equals(currentChapterId())) {
                int target = Math.max(0, Math.min(item.pageIndex,
                        pages.size() - 1));
                boolean found = false;
                for (int i = 0; i < pages.size(); i++) {
                    if (item.pageFileId.equals(pages.get(i).fileId)) {
                        target = i;
                        found = true;
                        break;
                    }
                }
                if (!found && pagesIncomplete) {
                    // 标记页还没补进页表：先停在近处，补齐后按
                    // fileId 精确跳过去（与跨章路径一致），
                    // 不能落在子集末尾就不管了
                    readerUserMoved = false;
                    pendingResumePage = Math.max(0, item.pageIndex);
                    pendingResumePageId = item.pageFileId;
                } else {
                    readerUserMoved = true;
                    pendingResumePage = -1;
                    pendingResumePageId = null;
                }
                jumpToPage(target);
                return;
            }
            int idx = chapterIndexOf(item.chapterId);
            if (idx >= 0) {
                pendingJump = item;
                openChapterForJump(idx, true);
                return;
            }
        }
        YunClient.Entry comic = null;
        for (YunClient.Entry c : comics) {
            if (c.fileId.equals(item.comicId)) { comic = c; break; }
        }
        if (comic == null) {
            toast(comics.isEmpty()
                    ? "漫画列表还没加载完，稍等再点"
                    : "找不到这部漫画了（可能换了文件夹或已删除）");
            return;
        }
        pendingJump = item;
        List<YunClient.Entry> group = mergedGroups.get(comic.fileId);
        if (group != null) {
            currentComic = comic;
            chapters = group;
            cameFromChapters = true;
            int idx = chapterIndexOf(item.chapterId);
            if (idx >= 0) {
                openChapterForJump(idx, true);
            } else {
                pendingJump = null;
                showChapters();
                toast("标记的章节找不到了，先打开章节列表");
            }
        } else {
            openComic(comic);
        }
    }

    private void backFromReader() {
        stopAllAnimated();
        if (!pageMode && readerList != null && !pages.isEmpty()) {
            int first = readerList.getFirstVisiblePosition();
            if (first >= 0 && first < pages.size()) {
                // 放大退出：进度落屏上正在看的页，不落被裁的首行
                currentPage = readerZoom != null
                        && readerZoom.isZoomed()
                        ? screenCenterPage() : first;
                readerUserMoved = true;
                pendingResumePage = -1;
                pendingResumePageId = null;
            }
        }
        boolean resumePending = (pendingResumePage > 0
                || pendingResumePageId != null) && !readerUserMoved;
        saveProgressNow();
        if (resumePending) {
            // 单页模式打开没翻页就返回：页表未补齐时
            // saveProgressNow 被待恢复拦住（怕子集下标覆盖
            // 真实页码），但已经看过了，最近阅读时间要更新
            // （条漫返回时强制存进度、时间戳会更新，两边一致）
            touchRecentTimestamp();
        }
        pendingJump = null;
        if (cameFromChapters && !chapters.isEmpty()) {
            showChapters();
        } else {
            showLibrary();
        }
    }

    public void onBackPressed() {
        switch (screen) {
            case READER:
                backFromReader();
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


    /** 缓存管理：按每部漫画占用从大到小，可单删；进度保留。 */
    private void confirmClearCache() {
        ioPool.execute(() -> {
            // 页文件 sha1(pageFileId) -> 所属漫画（经页表归属）
            java.util.Map<String, YunClient.Entry> ownerByPageFile =
                    new java.util.HashMap<>();
            java.util.Map<String, List<File>> filesByComic =
                    new java.util.HashMap<>();
            java.util.Map<String, String> nameByComic =
                    new java.util.HashMap<>();
            for (YunClient.Entry comic : comics) {
                List<YunClient.Entry> group =
                        mergedGroups.get(comic.fileId);
                List<YunClient.Entry> folders = group != null
                        ? group : java.util.Collections
                                .singletonList(comic);
                for (YunClient.Entry folder : folders) {
                    for (YunClient.Entry page
                            : loadPageTable(folder.fileId)) {
                        ownerByPageFile.put(sha1(page.fileId), comic);
                    }
                }
                nameByComic.put(comic.fileId, comic.name);
            }
            List<File> unattributed = new ArrayList<>();
            long unattributedBytes = 0;
            File[] pageFiles = pageDir().listFiles();
            if (pageFiles != null) for (File f : pageFiles) {
                YunClient.Entry owner = ownerByPageFile.get(f.getName());
                if (owner == null) {
                    unattributed.add(f);
                    unattributedBytes += f.length();
                } else {
                    filesByComic.computeIfAbsent(owner.fileId,
                            k -> new ArrayList<>()).add(f);
                }
            }
            // 封面归属
            for (YunClient.Entry comic : comics) {
                File cover = new File(coverDir(),
                        sha1(comic.fileId) + ".jpg");
                if (cover.isFile()) {
                    filesByComic.computeIfAbsent(comic.fileId,
                            k -> new ArrayList<>()).add(cover);
                }
                List<YunClient.Entry> group =
                        mergedGroups.get(comic.fileId);
                if (group != null) for (YunClient.Entry ch : group) {
                    File cc = new File(coverDir(),
                            sha1(ch.fileId) + ".jpg");
                    if (cc.isFile()) {
                        filesByComic.computeIfAbsent(comic.fileId,
                                k -> new ArrayList<>()).add(cc);
                    }
                }
            }
            List<MangaCacheRow> rows = new ArrayList<>();
            for (java.util.Map.Entry<String, List<File>> e
                    : filesByComic.entrySet()) {
                MangaCacheRow r = new MangaCacheRow();
                r.id = e.getKey();
                r.label = nameByComic.getOrDefault(e.getKey(), "漫画");
                r.files = e.getValue();
                for (File f : r.files) r.bytes += f.length();
                if (r.bytes > 0) rows.add(r);
            }
            if (unattributedBytes > 0) {
                MangaCacheRow r = new MangaCacheRow();
                r.id = "";
                r.label = "其他（未归属到书架漫画）";
                r.files = unattributed;
                r.bytes = unattributedBytes;
                rows.add(r);
            }
            rows.sort((a, b) -> Long.compare(b.bytes, a.bytes));
            long total = 0;
            for (MangaCacheRow r : rows) total += r.bytes;
            final long totalBytes = total;
            runOnUiThread(() -> {
                if (rows.isEmpty()) {
                    new AlertDialog.Builder(this)
                            .setTitle("漫画缓存")
                            .setMessage("还没有缓存。")
                            .setPositiveButton("知道了", null).show();
                    return;
                }
                String[] items = new String[rows.size() + 1];
                for (int i = 0; i < rows.size(); i++) {
                    items[i] = rows.get(i).label + "\n"
                            + formatSize(rows.get(i).bytes);
                }
                items[rows.size()] = "🗑 清除全部缓存";
                Ui.listDialog(this, "漫画缓存（共 "
                        + formatSize(totalBytes)
                        + "，阅读进度保留）", items, -1, which -> {
                    if (which == rows.size()) {
                        new AlertDialog.Builder(this)
                                .setTitle("清除全部漫画缓存")
                                .setMessage("共 "
                                        + formatSize(totalBytes)
                                        + "，清掉后下次看重新下载，"
                                        + "阅读进度保留。")
                                .setPositiveButton("全部清除",
                                        (d2, w2) -> ioPool.execute(() -> {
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
                        return;
                    }
                    MangaCacheRow row = rows.get(which);
                    new AlertDialog.Builder(this)
                            .setTitle("清除缓存")
                            .setMessage("清除《" + row.label + "》的缓存（"
                                    + formatSize(row.bytes)
                                    + "）？阅读进度保留。")
                            .setPositiveButton("清除", (d2, w2) ->
                                    ioPool.execute(() -> {
                                        for (File f : row.files) {
                                            f.delete();
                                        }
                                        bitmapCache.clear();
                                        coverFailedAt.clear();
                                        runOnUiThread(() -> {
                                            toast("已清除该漫画缓存");
                                            confirmClearCache();
                                        });
                                    }))
                            .setNegativeButton("取消", null)
                            .show();
                }, null);
            });
        });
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

    /** 最近阅读时间：合并漫画取整部与各章进度里最新的。 */
    private long recentTime(YunClient.Entry comic) {
        long t = progressTime(comic.fileId);
        List<YunClient.Entry> group = mergedGroups.get(comic.fileId);
        if (group != null) {
            for (YunClient.Entry member : group) {
                t = Math.max(t, progressTime(member.fileId));
            }
        }
        return t;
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
    private static class MangaCacheRow {
        String id; String label; long bytes; List<File> files;
    }
}
