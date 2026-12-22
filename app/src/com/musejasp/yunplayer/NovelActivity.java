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
 * 小说页：选小说文件夹 -> 书架（封面从漫画目录下名为 grok 的封面图库文件夹取图，
 * 按书名固定分配；没有封面图时用排版封面）-> 阅读器
 * （智能分章、目录、字号、主题、记住进度）。支持 txt / epub。
 */
public class NovelActivity extends PageController {
    private YunClient client;
    private final ExecutorService ioPool = Executors.newFixedThreadPool(4);
    private final Set<String> loading = ConcurrentHashMap.newKeySet();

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
    private List<YunClient.Entry> grokImages; // null=未加载
    private boolean grokLoading = false;

    // 阅读器
    private Book currentBook;
    private String fullText = "";
    private List<ChapterSplitter.Chapter> chapters = new ArrayList<>();
    private int chapterIndex = 0;
    private ScrollView readerScroll;
    private View readerTopBar;
    private View readerBottomBar;
    private boolean readerBarsVisible = true;
    private TextView readerText;
    private TextView readerTitle;
    private TextView readerProgress;
    private float fontSize;
    private int theme; // 0 深色 1 纸色 2 护眼绿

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

    @Override
    protected void onInit() {
        fontSize = prefs().getFloat("novel_font_size", 18f);
        libraryScrollPos = prefs().getInt("novel_library_scroll_pos", 0);
        libraryScrollOffset = prefs().getInt(
                "novel_library_scroll_offset", 0);
        theme = prefs().getInt("novel_theme", 0);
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
        if (prefs().getString("novel_root_id", null) == null) {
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
        root.addView(text("选择小说文件夹", 22, Ui.TEXT, true));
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
                    .apply();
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
        screen = Screen.LIBRARY;
        if (cachedLibraryRoot != null) {
            if (cachedLibraryRoot.getParent() instanceof ViewGroup) {
                ((ViewGroup) cachedLibraryRoot.getParent())
                        .removeView(cachedLibraryRoot);
            }
            cachedLibraryRoot.setTranslationX(0f);
            setContentView(cachedLibraryRoot);
            if (libraryAdapter != null) {
                libraryAdapter.notifyDataSetChanged();
            }
            if (libraryGrid != null) {
                final int pos = libraryScrollPos;
                final int off = libraryScrollOffset;
                libraryGrid.post(() ->
                        libraryGrid.setSelectionFromTop(pos, off));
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
        Button refresh = smallButton("刷新");
        refresh.setOnClickListener(v -> loadLibrary());
        actions.addView(refresh, weightLp(0));
        Button change = smallButton("换文件夹");
        change.setOnClickListener(v -> showPickRoot());
        actions.addView(change, weightLp(8));
        Button reshuffle = smallButton("换一批封面");
        reshuffle.setOnClickListener(v -> {
            int seed = prefs().getInt("novel_cover_seed", 0) + 1;
            prefs().edit().putInt("novel_cover_seed", seed).apply();
            deleteChildren(coverDir());
            if (libraryAdapter != null) libraryAdapter.notifyDataSetChanged();
            toast("封面已重新分配");
        });
        actions.addView(reshuffle, weightLp(8));

        EditText search = new EditText(this);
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
        grid.setOnItemClickListener((p, v, position, id) -> {
            libraryScrollPos = grid.getFirstVisiblePosition();
            View first = grid.getChildAt(0);
            libraryScrollOffset = first == null ? 0 : first.getTop();
            saveLibraryScroll();
            openBook(shownBooks.get(position));
        });
        grid.setOnItemLongClickListener((p, v, position, id) -> {
            Book book = shownBooks.get(position);
            new AlertDialog.Builder(this)
                    .setTitle(book.title)
                    .setItems(new String[]{"换一张封面（封面图库）",
                            "清除阅读进度"}, (d, which) -> {
                        if (which == 0) {
                            int offset = prefs().getInt(
                                    coverOffsetKey(book), 0) + 1;
                            prefs().edit().putInt(
                                    coverOffsetKey(book), offset).apply();
                            new File(coverDir(),
                                    MangaActivity.sha1(book.entry.fileId)
                                            + ".jpg").delete();
                            libraryAdapter.notifyDataSetChanged();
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
                    + " 本，点封面开始看；长按可换封面");
            ensureGrokImages();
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
        // 书名压在封面底部，封面图当底图也能认出是哪本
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

    private void loadLibrary() {
        try {
            String cached = prefs().getString("novel_library_cache", "");
            if (cached != null && !cached.isEmpty() && books.isEmpty()) {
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
        libraryStatus.setText("正在扫描小说…");
        String rootId = prefs().getString("novel_root_id", "/");
        ioPool.execute(() -> {
            try {
                List<Book> scanned = new ArrayList<>();
                scanNovels(rootId, "", 0, scanned);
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
                            arr.toString()).apply();
                } catch (Exception ignored) {
                }
                runOnUiThread(() -> {
                    boolean same = books.size() == found.size();
                    if (same) {
                        for (int i = 0; i < books.size(); i++) {
                            if (!books.get(i).entry.fileId.equals(
                                    found.get(i).entry.fileId)) {
                                same = false;
                                break;
                            }
                        }
                    }
                    books = found;
                    if (!same) applyFilter();
                    libraryStatus.setText(found.isEmpty()
                            ? "没找到 txt / epub，点「换文件夹」确认位置"
                            : "共 " + found.size() + " 本，点封面开始看；长按可换封面");
                });
            } catch (Exception e) {
                runOnUiThread(() -> libraryStatus.setText(books.isEmpty()
                        ? "扫描失败：" + e.getMessage() + "（点刷新重试）"
                        : "网络不通，显示的是上次的书架（点刷新重试）"));
            }
        });
        ensureGrokImages();
    }

    private void scanNovels(String folderId, String folderName, int depth,
                            List<Book> out) throws Exception {
        if (depth > 3 || out.size() > 2000) return;
        for (YunClient.Entry e : client.listEntries(folderId)) {
            if (e.folder) {
                scanNovels(e.fileId, e.name, depth + 1, out);
            } else if (isNovel(e.name)) {
                Book book = new Book();
                book.entry = e;
                book.title = stripExtension(e.name);
                book.folderName = folderName;
                out.add(book);
            }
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

    // ---------------- 封面：grok 图库 ----------------
    private void ensureGrokImages() {
        if (grokImages != null || grokLoading) return;
        String mangaRoot = prefs().getString("manga_root_id", null);
        if (mangaRoot == null) {
            grokImages = new ArrayList<>();
            return;
        }
        grokLoading = true;
        ioPool.execute(() -> {
            List<YunClient.Entry> images = new ArrayList<>();
            try {
                for (YunClient.Entry e : client.listEntries(mangaRoot)) {
                    if (e.folder && e.name.equalsIgnoreCase("grok")) {
                        collectImages(e.fileId, 1, images);
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
            Collections.sort(images,
                    (a, b) -> MangaActivity.naturalCompare(a.name, b.name));
            grokImages = images;
            grokLoading = false;
            runOnUiThread(() -> {
                if (screen == Screen.LIBRARY && libraryAdapter != null) {
                    libraryAdapter.notifyDataSetChanged();
                }
            });
        });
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
        cover.setTag(book.entry.fileId);
        File coverFile = new File(coverDir(),
                MangaActivity.sha1(book.entry.fileId) + ".jpg");
        if (coverFile.exists()) {
            Bitmap bitmap = BitmapFactory.decodeFile(coverFile.getPath());
            if (bitmap != null) {
                cover.setImageBitmap(bitmap);
                return;
            }
        }
        // 先给排版封面占位，封面图下载好再换上
        cover.setImageBitmap(typographicCover(book.title));
        if (!loading.add("ncover:" + book.entry.fileId)) return;
        ioPool.execute(() -> {
            try {
                ensureGrokImagesSync();
                if (grokImages == null || grokImages.isEmpty()) return;
                int seed = prefs().getInt("novel_cover_seed", 0);
                int offset = prefs().getInt(coverOffsetKey(book), 0);
                int index = Math.floorMod(
                        book.entry.fileId.hashCode() + seed * 131 + offset,
                        grokImages.size());
                File imageFile = downloadFile(grokImages.get(index).fileId,
                        new File(getFilesDir(), "novel-cover-src"));
                Bitmap bitmap = decodeSampled(imageFile, 360);
                if (bitmap == null) return;
                try (FileOutputStream out = new FileOutputStream(coverFile)) {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out);
                }
                Bitmap coverBitmap = bitmap;
                runOnUiThread(() -> {
                    if (book.entry.fileId.equals(cover.getTag())) {
                        cover.setImageBitmap(coverBitmap);
                    }
                });
            } catch (Exception ignored) {
            } finally {
                loading.remove("ncover:" + book.entry.fileId);
            }
        });
    }

    private void ensureGrokImagesSync() {
        ensureGrokImages();
        long deadline = System.currentTimeMillis() + 20000;
        while (grokImages == null && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
        }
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
        Button settings = smallButton("设置");
        settings.setOnClickListener(v -> showReaderSettings());
        LinearLayout.LayoutParams settingsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        settingsLp.leftMargin = dp(8);
        topBar.addView(settings, settingsLp);
        readerTopBar = topBar;
        readerBarsVisible = true;

        readerScroll = new ScrollView(this);
        readerText = new TextView(this);
        readerText.setPadding(dp(20), dp(72), dp(20), dp(84));
        readerText.setLineSpacing(dp(6), 1.15f);
        readerScroll.addView(readerText);
        readerScroll.setOnScrollChangeListener(
                (v, x, y, oldX, oldY) -> updateReaderProgress());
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
        readerBottomBar = bottomBar;

        applyTheme(root, topBar, bottomBar);
        setContentView(root);
    }

    /** 点下半屏翻到下一屏，点上半屏回上一屏；滑动阅读不受影响。 */
    private void setupTapPaging() {
        final float[] downX = {0};
        final float[] downY = {0};
        final long[] downTime = {0};
        readerScroll.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    downX[0] = event.getX();
                    downY[0] = event.getY();
                    downTime[0] = System.currentTimeMillis();
                    break;
                case android.view.MotionEvent.ACTION_UP: {
                    float dx = Math.abs(event.getX() - downX[0]);
                    float dy = Math.abs(event.getY() - downY[0]);
                    long dt = System.currentTimeMillis() - downTime[0];
                    if (dx < dp(14) && dy < dp(14) && dt < 350) {
                        int screenY = (int) event.getY();
                        int pageHeight = (int) (readerScroll.getHeight()
                                * 0.88f);
                        int height = readerScroll.getHeight();
                        if (screenY >= height / 3
                                && screenY <= height * 2 / 3) {
                            // 中间 1/3：显隐上下工具栏（悬浮层淡入淡出，
                            // 正文不重排，不抖动）
                            readerBarsVisible = !readerBarsVisible;
                            animateBar(readerTopBar, true);
                            animateBar(readerBottomBar, false);
                        } else if (screenY > height * 2 / 3) {
                            // 下半屏：下一屏；到章末自动进下一章
                            int max = Math.max(0, readerText.getHeight()
                                    - readerScroll.getHeight());
                            if (readerScroll.getScrollY() >= max - dp(8)
                                    && chapterIndex < chapters.size() - 1) {
                                showChapter(chapterIndex + 1, 0f);
                            } else {
                                readerScroll.smoothScrollBy(0, pageHeight);
                            }
                        } else {
                            int max = Math.max(0, readerText.getHeight()
                                    - readerScroll.getHeight());
                            if (readerScroll.getScrollY() <= dp(8)
                                    && chapterIndex > 0) {
                                showChapter(chapterIndex - 1, 1f);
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
                        String label = chapters.get(chapterIndex).title
                                + " · " + (int) (currentScrollFraction()
                                        * 100) + "%";
                        bookmarks.add(new String[]{
                                String.valueOf(chapterIndex),
                                String.valueOf(currentScrollFraction()),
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

    private void showChapter(int index, float scrollFraction) {
        chapterIndex = index;
        ChapterSplitter.Chapter chapter = chapters.get(index);
        String body = fullText.substring(chapter.start, chapter.end).trim();
        readerText.setText(body);
        readerTitle.setText(currentBook.title + " · " + chapter.title);
        readerScroll.post(() -> {
            int max = Math.max(0, readerText.getHeight()
                    - readerScroll.getHeight());
            readerScroll.scrollTo(0, (int) (max * scrollFraction));
            updateReaderProgress();
        });
        saveProgress();
    }

    private void updateReaderProgress() {
        if (readerProgress == null || chapters.isEmpty()) return;
        int max = Math.max(1, readerText.getHeight()
                - readerScroll.getHeight());
        float fraction = Math.min(1f,
                (float) readerScroll.getScrollY() / max);
        ChapterSplitter.Chapter chapter = chapters.get(chapterIndex);
        int overall = (int) ((chapter.start
                + (chapter.end - chapter.start) * fraction) * 100
                / Math.max(1, fullText.length()));
        readerProgress.setText("第 " + (chapterIndex + 1) + " / "
                + chapters.size() + " 章 · " + overall + "%");
    }

    private void saveProgress() {
        if (currentBook == null || chapters.isEmpty()
                || readerScroll == null) return;
        int max = Math.max(1, readerText.getHeight()
                - readerScroll.getHeight());
        float fraction = Math.min(1f,
                (float) readerScroll.getScrollY() / max);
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
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress,
                                          boolean fromUser) {
                fontSize = 14f + progress;
                label.setText("字号 " + (int) fontSize);
                readerText.setTextSize(fontSize);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {
                prefs().edit().putFloat("novel_font_size", fontSize).apply();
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

    private float currentScrollFraction() {
        if (readerScroll == null) return 0f;
        int max = Math.max(1, readerText.getHeight()
                - readerScroll.getHeight());
        return Math.min(1f, (float) readerScroll.getScrollY() / max);
    }

    public void onBackPressed() {
        if (screen == Screen.READER) {
            saveProgress();
            showLibrary();
        } else if (screen == Screen.PICK_ROOT
                && prefs().getString("novel_root_id", null) != null) {
            showLibrary();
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
        if (!dir.exists()) dir.mkdirs();
        File target = new File(dir, MangaActivity.sha1(fileId));
        if (target.exists() && target.length() > 0) return target;
        Exception last = null;
        for (String url : client.downloadUrls(fileId)) {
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
                File tmp = new File(dir,
                        MangaActivity.sha1(fileId) + ".tmp");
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
        throw last == null ? new Exception("拿不到文件直链") : last;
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

    private String coverOffsetKey(Book book) {
        return "novel_cover_off_" + MangaActivity.sha1(book.entry.fileId);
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
                ? Math.min(99, Math.round(
                        (chapterIndex + ratio) * 100f / total))
                : 0;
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
