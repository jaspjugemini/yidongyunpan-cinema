package com.musejasp.yunplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {
    private static final int BG = Ui.BG;
    private static final int CARD = Ui.CARD;
    private static final int TEXT = Ui.TEXT;
    private static final int MUTED = Ui.MUTED;
    private static final int ACCENT = Ui.ACCENT;

    private YunClient client;
    private final List<YunClient.Video> allVideos = new ArrayList<>();
    private final List<YunClient.Video> shownVideos = new ArrayList<>();
    private GridView grid;
    private int gridScrollPos = 0;
    private int gridScrollOffset = 0;
    private TextView statusView;
    private VideoAdapter adapter;
    private String query = "";
    private boolean scanning = false;
    /** 排序：0 默认(名称) 1 星级 2 最近浏览 3 只看打星 */
    private int sortMode = 0;
    private final java.util.List<Button> sortBtns = new java.util.ArrayList<>();
    /** 封面队列：可见区优先、不可见限并发，不抢播放打开的通道。 */
    private final PriorityTasks posterTasks =
            new PriorityTasks(6, 2, "poster");
    private final java.util.Set<String> visiblePosterIds =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> nearPosterIds =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicInteger postersPending = new AtomicInteger(0);
    private final AtomicInteger postersFailed = new AtomicInteger(0);
    private volatile String lastPosterError = "";

    // 文件夹选择：key = fileId 或 fileId+"|direct"，value = {fileId, path, mode}
    private final Map<String, String[]> selectedFolders = new LinkedHashMap<>();
    private boolean folderPickerOpen = false;
    private final Map<String, String[]> pickerSnapshot = new LinkedHashMap<>();
    private final ArrayDeque<String[]> folderStack = new ArrayDeque<>();
    private String pickerFolderId = "/";
    private String pickerPath = "";
    private List<YunClient.Entry> pickerFolders = new ArrayList<>();
    private int pickerDirectVideoCount = 0;
    private TextView pickerStatusView;
    private TextView pickerPathView;
    private Button pickerConfirmBtn;
    private FolderAdapter folderAdapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        VideoCache.init(this);
        // 旧本地朗读模型清理（释放约140MB）
        new Thread(() -> {
            File model = new File(getFilesDir(), "tts-model");
            File[] kids = model.listFiles();
            if (kids != null) for (File k : kids) {
                File[] sub = k.listFiles();
                if (sub != null) for (File f : sub) f.delete();
                k.delete();
            }
            model.delete();
        }).start();
        android.content.SharedPreferences prefs =
                getSharedPreferences("yunplayer", MODE_PRIVATE);
        if (prefs.getInt("poster_fail_version", 0) != 15) {
            Posters.clearAllFailed(this);
            prefs.edit().putInt("poster_fail_version", 15).apply();
        }
        String auth = AuthStore.loadAuthorization(this);
        if (auth == null || auth.isEmpty()) {
            showAuthScreen();
        } else {
            try {
                client = new YunClient(auth);
                loadSelectedFolders();
                if (selectedFolders.isEmpty()) {
                    showFolderPicker();
                } else {
                    showLibraryScreen();
                    loadCachedLibrary();
                    scanLibrary();
                }
            } catch (Exception e) {
                showAuthScreen();
                toast("已保存的授权无效，请重新登录");
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (novelPage != null) novelPage.onHostPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (adapter != null) applyFilter();
        // 预存视频页快照，第一次左右拖时相邻页贴得上
        if (grid != null) {
            grid.postDelayed(() -> {
            }, 700);
        }
    }

    private YunClient.Video pendingSubtitleVideo;
    private volatile boolean audioExportCancelled;

    /** 获取该视频的临时直链并复制到剪贴板（直链会过期，勿外发）。 */
    private void copyDirectLink(YunClient.Video video) {
        if (client == null) {
            toast("还没有连接云盘");
            return;
        }
        toast("正在获取直链…");
        new Thread(() -> {
            try {
                String url = client.downloadUrls(video.fileId).get(0);
                runOnUiThread(() -> {
                    ClipboardManager cm = (ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    ClipData clip = ClipData.newPlainText("直链", url);
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        android.os.PersistableBundle extras =
                                new android.os.PersistableBundle();
                        extras.putBoolean(
                                android.content.ClipDescription.EXTRA_IS_SENSITIVE,
                                true);
                        clip.getDescription().setExtras(extras);
                    }
                    cm.setPrimaryClip(clip);
                    toast("直链已复制（临时链接，会过期，勿外发）");
                });
            } catch (Exception e) {
                runOnUiThread(() -> showFailureDialog("获取直链失败", e));
            }
        }).start();
    }

    private void cacheVideo(YunClient.Video video) {
        if (client == null) {
            toast("还没有连接云盘");
            return;
        }
        audioExportCancelled = false;
        android.app.ProgressDialog dialog = new android.app.ProgressDialog(this);
        dialog.setTitle("缓存整个视频");
        dialog.setMessage("正在下载…");
        dialog.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        dialog.setMax(100);
        dialog.setCancelable(false);
        dialog.setButton(android.app.ProgressDialog.BUTTON_NEGATIVE, "取消",
                (d, w) -> audioExportCancelled = true);
        dialog.show();
        new Thread(() -> {
            try {
                AudioExport.ensureCached(this, client, video,
                        new AudioExport.Progress() {
                            @Override
                            public void onProgress(int percent, String message) {
                                runOnUiThread(() -> {
                                    dialog.setProgress(percent);
                                    dialog.setMessage(message);
                                });
                            }

                            @Override
                            public boolean isCancelled() {
                                return audioExportCancelled;
                            }
                        });
                runOnUiThread(() -> {
                    dialog.dismiss();
                    toast("已缓存完成，播放和导出音轨都走本地");
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    dialog.dismiss();
                    showFailureDialog("缓存失败", e);
                });
            }
        }).start();
    }

    /** AI 字幕：加入后台队列生成，不用等在原地。没填密钥先让用户填。 */
    private void generateAiSubtitle(YunClient.Video video) {
        if (client == null) {
            toast("还没有连接云盘");
            return;
        }
        String key = AuthStore.loadBailianKey(this);
        if (key == null || key.isEmpty()) {
            showBailianKeyDialog(() -> generateAiSubtitle(video));
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.POST_NOTIFICATIONS}, 7002);
        }
        boolean queued = SubtitleService.enqueue(this, video);
        if (queued) {
            int pending = SubtitleService.pendingCount();
            toast(pending > 1
                    ? "已加入后台队列（共 " + pending
                            + " 个），可以去看别的视频，进度在通知栏"
                    : "已开始后台生成，可以去看别的视频，进度在通知栏");
        } else {
            toast(LiveSubtitle.isRunning(video.fileId)
                    ? "这个视频正在边看边译，不用重复生成"
                    : "这个视频正在生成或已在队列里，进度在通知栏");
        }
    }

    private void showBailianKeyDialog(Runnable afterSave) {
        EditText input = new EditText(this);
        input.setHint("sk- 开头的百炼 API 密钥");
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        String existing = AuthStore.loadBailianKey(this);
        if (existing != null) input.setText(existing);
        new AlertDialog.Builder(this)
                .setTitle("百炼 API 密钥")
                .setMessage("翻译字幕用（模型 qwen-flash，只传识别出的文本，"
                        + "音频不出手机）。密钥加密保存在手机本地，"
                        + "建议在百炼控制台单独建一把给本 App 用。")
                .setView(input)
                .setPositiveButton("保存", (d, w) -> {
                    String key = input.getText().toString().trim();
                    if (key.isEmpty()) {
                        toast("密钥不能为空");
                        return;
                    }
                    AuthStore.saveBailianKey(this, key);
                    toast("密钥已保存");
                    if (afterSave != null) afterSave.run();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showFailureDialog(String title, Exception e) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(String.valueOf(e.getMessage()))
                .setPositiveButton("知道了", null)
                .show();
    }

    private void exportAudio(YunClient.Video video) {
        if (client == null) {
            toast("还没有连接云盘");
            return;
        }
        audioExportCancelled = false;
        android.app.ProgressDialog dialog = new android.app.ProgressDialog(this);
        dialog.setTitle("导出音轨");
        dialog.setMessage("正在抽取音轨…");
        dialog.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        dialog.setMax(100);
        dialog.setCancelable(false);
        dialog.setButton(android.app.ProgressDialog.BUTTON_NEGATIVE, "取消",
                (d, w) -> audioExportCancelled = true);
        dialog.show();
        new Thread(() -> {
            try {
                String saved = AudioExport.exportCompressed(this, client, video,
                        new AudioExport.Progress() {
                            @Override
                            public void onProgress(int percent, String message) {
                                runOnUiThread(() -> {
                                    dialog.setProgress(percent);
                                    dialog.setMessage(message);
                                });
                            }

                            @Override
                            public boolean isCancelled() {
                                return audioExportCancelled;
                            }
                        });
                runOnUiThread(() -> {
                    dialog.dismiss();
                    new AlertDialog.Builder(this)
                            .setTitle("音轨已导出")
                            .setMessage("保存在：" + saved
                                    + "\n\n把这个音频文件发到 Muse 对话里，"
                                    + "就能识别+翻译成双语字幕，"
                                    + "再把发回的 .srt 导入这个视频。")
                            .setPositiveButton("知道了", null)
                            .show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    dialog.dismiss();
                    showFailureDialog("导出音轨失败", e);
                });
            }
        }).start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 7002 && resultCode == RESULT_OK
                && data != null && data.getData() != null
                && pendingSubtitleVideo != null) {
            YunClient.Video video = pendingSubtitleVideo;
            pendingSubtitleVideo = null;
            new Thread(() -> {
                try (java.io.InputStream in = getContentResolver()
                        .openInputStream(data.getData())) {
                    int count = Subtitles.importFrom(this, video.fileId, in);
                    runOnUiThread(() -> toast("字幕已导入，共 " + count
                            + " 条，打开视频即可看到"));
                } catch (Exception e) {
                    runOnUiThread(() -> toast("导入失败：" + e.getMessage()));
                }
            }).start();
        }
        if (requestCode == 7003 && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            runBackupExport(data.getData());
        }
        if (requestCode == 7004 && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            runBackupImport(data.getData());
        }
        if (requestCode == 1001 && resultCode == RESULT_OK) {
            String auth = AuthStore.loadAuthorization(this);
            if (auth != null && !auth.isEmpty()) {
                try {
                    client = new YunClient(auth);
                    // 新登录的账号，旧的文件夹选择不适用，重新选
                    selectedFolders.clear();
                    AuthStore.clearSelectedFolders(this);
                    showFolderPicker();
                } catch (Exception e) {
                    showError("抓取到的授权无效", e);
                }
            }
        }
    }

    // ---------------- 授权输入页 ----------------
    private void showAuthScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(Ui.pageBackground());
        root.setPadding(dp(20), dp(28), dp(20), dp(20));

        TextView title = text("云盘影院", 30, TEXT, true);
        root.addView(title);
        TextView sub = text("接入移动云盘，给个人视频生成第 10 秒封面海报墙", 14, MUTED, false);
        sub.setPadding(0, dp(6), 0, dp(18));
        root.addView(sub);

        Button webLoginBtn = button("在 App 内登录移动云盘（免电脑）", true);
        webLoginBtn.setOnClickListener(v -> startActivityForResult(
                new Intent(this, WebLoginActivity.class), 1001));
        root.addView(webLoginBtn);
        TextView webHint = text(
                "点上面的按钮，在 App 里打开移动云盘网页版登录，"
                        + "登录成功后会自动抓取授权 cookie，不需要电脑。",
                13, MUTED, false);
        webHint.setPadding(0, dp(8), 0, dp(18));
        root.addView(webHint);

        TextView how = text(
                "备选方法（手动粘贴 Authorization）：\n"
                        + "1. 浏览器登录 yun.139.com\n"
                        + "2. 按 F12 打开开发者工具 → 网络（Network）\n"
                        + "3. 刷新页面，点任意一个 hcy/file/list 请求\n"
                        + "4. 在请求标头里找到 Authorization，复制 Basic 后面的完整内容\n"
                        + "5. 粘贴到下面（带 Basic 一起粘贴也可以）\n\n"
                        + "这串内容等同于登录凭证，只保存在你手机本地并加密存储，"
                        + "不要发给任何人，也不要发到聊天里。",
                14, TEXT, false);
        how.setLineSpacing(dp(4), 1.0f);
        root.addView(how);

        final EditText input = new EditText(this);
        input.setHint("粘贴 Authorization");
        input.setHintTextColor(MUTED);
        input.setTextColor(TEXT);
        input.setBackground(Ui.inputBackground(this));
        input.setPadding(dp(16), dp(14), dp(16), dp(14));
        input.setMinLines(3);
        input.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.topMargin = dp(16);
        root.addView(input, inputLp);

        Button pasteBtn = button("从剪贴板粘贴", false);
        pasteBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData.Item item = cm.getPrimaryClip().getItemAt(0);
                if (item != null && item.getText() != null) {
                    input.setText(item.getText().toString());
                    return;
                }
            }
            toast("剪贴板里没有文字");
        });
        root.addView(pasteBtn, marginTop(12));

        final Button connectBtn = button("保存并连接移动云盘", true);
        connectBtn.setOnClickListener(v -> {
            String raw = input.getText().toString();
            if (raw.trim().isEmpty()) {
                toast("先粘贴 Authorization");
                return;
            }
            connectBtn.setEnabled(false);
            connectBtn.setText("正在连接…");
            new Thread(() -> {
                try {
                    YunClient c = new YunClient(raw);
                    c.refreshIfDue();
                    c.listEntries("/"); // 只验证授权，不拉全部视频
                    AuthStore.saveAuthorization(MainActivity.this, c.getAuthorization());
                    runOnUiThread(() -> {
                        client = c;
                        selectedFolders.clear();
                        AuthStore.clearSelectedFolders(MainActivity.this);
                        showFolderPicker();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        connectBtn.setEnabled(true);
                        connectBtn.setText("保存并连接移动云盘");
                        showError("连接失败", e);
                    });
                }
            }).start();
        });
        root.addView(connectBtn, marginTop(12));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(Ui.pageBackground());
        scroll.addView(root);
        setContentView(scroll);
    }

    // ---------------- 文件夹选择 ----------------
    private void showFolderPicker() {
        folderPickerOpen = true;
        pickerSnapshot.clear();
        for (Map.Entry<String, String[]> e : selectedFolders.entrySet()) {
            pickerSnapshot.put(e.getKey(), e.getValue().clone());
        }
        folderStack.clear();
        pickerFolderId = "/";
        pickerPath = "";

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(Ui.pageBackground());
        root.setPadding(dp(14), dp(18), dp(14), dp(12));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        Button backBtn = smallButton("‹ 返回");
        backBtn.setOnClickListener(v -> exitFolderPicker());
        titleRow.addView(backBtn);
        TextView title = text("选择要载入的文件夹", 22, TEXT, true);
        title.setPadding(dp(10), 0, 0, 0);
        titleRow.addView(title);
        root.addView(titleRow);
        TextView hint = text("勾选文件夹后，只载入这些文件夹里的视频（含子文件夹）。"
                + "点文件夹名右边的「进入」可以选更深一层。小于 10MB 的视频会自动过滤。", 13, MUTED, false);
        hint.setPadding(0, dp(6), 0, dp(10));
        root.addView(hint);

        LinearLayout pathRow = new LinearLayout(this);
        pathRow.setOrientation(LinearLayout.HORIZONTAL);
        pathRow.setGravity(Gravity.CENTER_VERTICAL);
        Button upBtn = smallButton("‹ 上级");
        upBtn.setOnClickListener(v -> {
            if (!folderStack.isEmpty()) {
                String[] parent = folderStack.pop();
                pickerFolderId = parent[0];
                pickerPath = parent[1];
                loadPickerFolder();
            } else {
                toast("已经在云盘根目录了");
            }
        });
        pathRow.addView(upBtn);
        pickerPathView = text("根目录", 14, TEXT, true);
        pickerPathView.setPadding(dp(10), 0, 0, 0);
        pathRow.addView(pickerPathView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button selectAllBtn = smallButton("全选本层");
        selectAllBtn.setOnClickListener(v -> {
            for (YunClient.Entry e : pickerFolders) {
                String path = pickerPath.isEmpty() ? e.name : pickerPath + "/" + e.name;
                selectedFolders.put(e.fileId, new String[]{e.fileId, path, "recursive"});
            }
            refreshPickerUi();
        });
        pathRow.addView(selectAllBtn);
        Button clearBtn = smallButton("清空已选");
        clearBtn.setOnClickListener(v -> {
            selectedFolders.clear();
            refreshPickerUi();
        });
        pathRow.addView(clearBtn);
        root.addView(pathRow);

        pickerStatusView = text("", 13, MUTED, false);
        pickerStatusView.setPadding(dp(2), dp(8), dp(2), dp(8));
        root.addView(pickerStatusView);

        ListView list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(
                android.graphics.Color.parseColor("#263242")));
        list.setDividerHeight(Math.max(1, dp(1)));
        list.setDividerHeight(dp(8));
        list.setDivider(null);
        folderAdapter = new FolderAdapter();
        list.setAdapter(folderAdapter);
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        pickerConfirmBtn = button("开始载入所选文件夹的视频", true);
        pickerConfirmBtn.setOnClickListener(v -> {
            if (selectedFolders.isEmpty()) {
                toast("先勾选至少一个文件夹");
                return;
            }
            folderPickerOpen = false;
            saveSelectedFolders();
            showLibraryScreen();
            scanLibrary();
        });
        root.addView(pickerConfirmBtn, marginTop(10));

        setContentView(root);
        loadPickerFolder();
    }

    /** 未确认就返回：恢复打开选择页之前的已选文件夹，回海报墙。 */
    private void exitFolderPicker() {
        folderPickerOpen = false;
        selectedFolders.clear();
        for (Map.Entry<String, String[]> e : pickerSnapshot.entrySet()) {
            selectedFolders.put(e.getKey(), e.getValue().clone());
        }
        showLibraryScreen();
        applyFilter();
    }

    private void loadPickerFolder() {
        pickerPathView.setText(pickerPath.isEmpty() ? "根目录" : pickerPath);
        pickerStatusView.setText("正在读取文件夹…");
        pickerFolders = new ArrayList<>();
        pickerDirectVideoCount = 0;
        if (folderAdapter != null) folderAdapter.notifyDataSetChanged();
        final String folderId = pickerFolderId;
        new Thread(() -> {
            try {
                if (client.refreshIfDue()) {
                    AuthStore.saveAuthorization(this, client.getAuthorization());
                }
                List<YunClient.Entry> entries = client.listEntries(folderId);
                List<YunClient.Entry> folders = new ArrayList<>();
                int directVideos = 0;
                for (YunClient.Entry e : entries) {
                    if (e.folder) {
                        folders.add(e);
                    } else if (YunClient.isImportableVideo(e)) {
                        directVideos++;
                    }
                }
                Collections.sort(folders,
                        Comparator.comparing(e -> e.name.toLowerCase(Locale.ROOT)));
                final int dv = directVideos;
                runOnUiThread(() -> {
                    if (!folderId.equals(pickerFolderId)) return;
                    pickerFolders = folders;
                    pickerDirectVideoCount = dv;
                    refreshPickerUi();
                    if (folders.isEmpty() && dv == 0) {
                        pickerStatusView.setText("这个文件夹里没有子文件夹，也没有视频。");
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> showError("读取文件夹失败", e));
            }
        }).start();
    }

    private void refreshPickerUi() {
        if (folderAdapter != null) folderAdapter.notifyDataSetChanged();
        if (pickerStatusView != null) {
            StringBuilder sb = new StringBuilder();
            sb.append("本层 ").append(pickerFolders.size()).append(" 个文件夹");
            if (pickerDirectVideoCount > 0) {
                sb.append("，直属视频 ").append(pickerDirectVideoCount).append(" 个");
            }
            sb.append("；已选 ").append(selectedFolders.size()).append(" 项");
            pickerStatusView.setText(sb.toString());
        }
        if (pickerConfirmBtn != null) {
            pickerConfirmBtn.setText(selectedFolders.isEmpty()
                    ? "开始载入所选文件夹的视频"
                    : "开始载入（已选 " + selectedFolders.size() + " 项）");
        }
    }

    private class FolderAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return pickerFolders.size() + (pickerDirectVideoCount > 0 ? 1 : 0);
        }

        @Override public Object getItem(int position) { return position; }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(Ui.card(MainActivity.this));
            row.setPadding(dp(12), dp(12), dp(12), dp(12));
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(8);
            row.setLayoutParams(rowLp);

            boolean directRow = pickerDirectVideoCount > 0 && position == 0;
            final String key;
            final String[] selection;
            String label;
            String meta;
            if (directRow) {
                key = pickerFolderId + "|direct";
                selection = new String[]{pickerFolderId, pickerPath, "direct"};
                label = "本文件夹直属视频";
                meta = pickerDirectVideoCount + " 个视频（不含子文件夹）";
            } else {
                YunClient.Entry e = pickerFolders.get(
                        position - (pickerDirectVideoCount > 0 ? 1 : 0));
                String path = pickerPath.isEmpty() ? e.name : pickerPath + "/" + e.name;
                key = e.fileId;
                selection = new String[]{e.fileId, path, "recursive"};
                label = "📁 " + e.name;
                meta = "含子文件夹里的全部视频";
            }

            CheckBox check = new CheckBox(MainActivity.this);
            check.setChecked(selectedFolders.containsKey(key));
            check.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (isChecked) {
                    selectedFolders.put(key, selection);
                } else {
                    selectedFolders.remove(key);
                }
                refreshPickerUi();
            });
            row.addView(check);

            LinearLayout texts = new LinearLayout(MainActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView nameView = text(label, 16, TEXT, false);
            nameView.setMaxLines(2);
            texts.addView(nameView);
            TextView metaView = text(meta, 12, MUTED, false);
            texts.addView(metaView);
            row.addView(texts, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (!directRow) {
                Button enterBtn = smallButton("进入 ›");
                enterBtn.setOnClickListener(v -> {
                    folderStack.push(new String[]{pickerFolderId, pickerPath});
                    pickerFolderId = selection[0];
                    pickerPath = selection[1];
                    loadPickerFolder();
                });
                row.addView(enterBtn);
            }
            return row;
        }
    }

    private void saveSelectedFolders() {
        try {
            JSONArray arr = new JSONArray();
            for (String[] s : selectedFolders.values()) {
                JSONObject o = new JSONObject();
                o.put("fileId", s[0]);
                o.put("path", s[1]);
                o.put("mode", s[2]);
                arr.put(o);
            }
            AuthStore.saveSelectedFolders(this, arr.toString());
        } catch (Exception ignored) {
        }
    }

    private void loadSelectedFolders() {
        selectedFolders.clear();
        try {
            String json = AuthStore.loadSelectedFolders(this);
            if (json == null) return;
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String fileId = o.optString("fileId");
                String path = o.optString("path");
                String mode = o.optString("mode", "recursive");
                if (fileId.isEmpty()) continue;
                String key = "direct".equals(mode) ? fileId + "|direct" : fileId;
                selectedFolders.put(key, new String[]{fileId, path, mode});
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------- 海报墙 ----------------
    private void showLibraryScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(Ui.pageBackground());
        root.setPadding(dp(14), dp(14), dp(14), dp(8));

        // 标题独占一行，操作按钮单独一行等宽排布，
        // 避免标题被按钮挤压换行、把头部撑得老高
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("云盘影院", 26, TEXT, true);
        titleRow.addView(title);
        TextView subtitle = text("  个人视频 · 移动云盘", 12, MUTED, false);
        titleRow.addView(subtitle);
        header.addView(titleRow);
        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        headerActionsRow = actionsRow;
        android.widget.HorizontalScrollView actionsScroll =
                new android.widget.HorizontalScrollView(this);
        headerActionsScroll = actionsScroll;
        actionsScroll.setHorizontalScrollBarEnabled(false);
        actionsScroll.addView(actionsRow);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
        actionsLp.topMargin = dp(12);
        header.addView(actionsScroll, actionsLp);
        Ui.fadeSlideIn(header, 0);
        Button randomBtn = smallButton("🎲 随机");
        randomBtn.setOnClickListener(v -> showRandomVideo());
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
            lp.leftMargin = 0;
            actionsRow.addView(randomBtn, lp); }
        Button framesBtn = smallButton("✦ 精彩帧");
        framesBtn.setOnClickListener(v -> showAllHighlights());
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
            lp.leftMargin = dp(8);
            actionsRow.addView(framesBtn, lp); }
        Button foldersBtn = smallButton("选文件夹");
        foldersBtn.setOnClickListener(v -> showFolderPicker());
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
            lp.leftMargin = dp(8);
            actionsRow.addView(foldersBtn, lp); }
        Button refreshBtn = smallButton("刷新");
        refreshBtn.setOnClickListener(v -> scanLibrary(false));
        refreshBtn.setOnLongClickListener(v -> {
            toast("全量刷新：逐个文件夹重新核对");
            scanLibrary(true);
            return true;
        });
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
            lp.leftMargin = dp(8);
            actionsRow.addView(refreshBtn, lp); }
        Button cacheBtn = smallButton("数据");
        cacheBtn.setOnClickListener(v -> showDataMenu());
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
            lp.leftMargin = dp(8);
            actionsRow.addView(cacheBtn, lp); }
        Button authBtn = smallButton("更换授权");
        authBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("更换授权")
                .setMessage("清除当前 Authorization 并重新登录？已生成的封面和播放进度会保留。")
                .setPositiveButton("清除并重登", (d, w) -> {
                    AuthStore.clearAuthorization(this);
                    AuthStore.clearSelectedFolders(this);
                    selectedFolders.clear();
                    client = null;
                    showAuthScreen();
                })
                .setNegativeButton("取消", null)
                .show());
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
            lp.leftMargin = dp(8);
            actionsRow.addView(authBtn, lp); }
        root.addView(header);

        EditText search = new EditText(this);
        search.setHint("搜索视频名称或文件夹");
        search.setHintTextColor(MUTED);
        search.setTextColor(TEXT);
        search.setBackground(Ui.inputBackground(this));
        search.setPadding(dp(16), dp(12), dp(16), dp(12));
        search.setTextSize(15);
        search.setSingleLine(true);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s.toString().trim().toLowerCase(Locale.ROOT);
                applyFilter();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        root.addView(search, marginTop(12));

        sortMode = AuthStore.loadSortMode(this);
        LinearLayout sortRow = headerActionsRow;
        sortBtns.clear();
        String[] sortLabels = {"默认排序", "★ 星级", "最近浏览", "只看打星"};
        for (int i = 0; i < sortLabels.length; i++) {
            final int mode = i;
            Button b = smallButton(sortLabels[i]);
            b.setOnClickListener(v -> {
                sortMode = mode;
                AuthStore.saveSortMode(this, mode);
                refreshSortButtons();
                applyFilter();
            });
            if (mode == 2) {
                b.setOnLongClickListener(v -> {
                    new AlertDialog.Builder(this)
                            .setTitle("清除浏览记录")
                            .setMessage("清除全部近期浏览记录？星级和播放进度不受影响。")
                            .setPositiveButton("清除", (d, w) -> {
                                AuthStore.clearRecent(this);
                                applyFilter();
                                toast("已清除浏览记录");
                            })
                            .setNegativeButton("取消", null)
                            .show();
                    return true;
                });
            }
            sortBtns.add(b);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
            lp.leftMargin = dp(8);
            sortRow.addView(b, lp);
        }
        refreshSortButtons();

        statusView = text("", 12, MUTED, false);
        statusView.setPadding(dp(2), dp(8), dp(2), dp(4));
        root.addView(statusView);

        grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(12));
        grid.setVerticalSpacing(dp(16));
        grid.setVerticalScrollBarEnabled(false);
        grid.setPadding(0, dp(4), 0, dp(24));
        grid.setClipToPadding(false);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        adapter = new VideoAdapter();
        grid.setAdapter(adapter);
        grid.setOnScrollListener(new android.widget.AbsListView
                .OnScrollListener() {
            @Override
            public void onScrollStateChanged(
                    android.widget.AbsListView view, int state) { }
            @Override
            public void onScroll(android.widget.AbsListView view,
                    int first, int visibleCount, int total) {
                updateVisiblePosters(first, visibleCount);
            }
        });
        grid.post(() -> grid.setSelectionFromTop(gridScrollPos,
                gridScrollOffset));
        grid.setOnItemClickListener((parent, view, position, id) -> {
            gridScrollPos = grid.getFirstVisiblePosition();
            View first = grid.getChildAt(0);
            gridScrollOffset = first == null ? 0 : first.getTop();
            YunClient.Video video = shownVideos.get(position);
            Intent intent = new Intent(this, PlayerActivity.class);
            intent.putExtra("fileId", video.fileId);
            intent.putExtra("name", video.name);
            intent.putExtra("path", video.path);
            intent.putExtra("size", video.size);
            Ui.pressEffect(view);
            startActivity(intent);
            overridePendingTransition(R.anim.fade_slide_in, R.anim.fade_out);
        });
        grid.setOnItemLongClickListener((parent, view, position, id) -> {
            YunClient.Video video = shownVideos.get(position);
            int stars = AuthStore.loadStars(this, video.fileId);
            boolean hasSubtitle = Subtitles.has(this, video.fileId);
            String[] options = {
                    "打星评分" + (stars > 0 ? "（当前 " + stars + " 星）" : ""),
                    "重新截取第10秒封面",
                    hasSubtitle ? "重新导入字幕" : "导入字幕（.srt/.vtt）",
                    "缓存整个视频",
                    "导出音轨压缩版（发给 Muse 翻译）",
                    "复制直链",
                    "生成 AI 字幕（本地识别+百炼翻译）",
                    "设置百炼 API 密钥",
                    "清除此视频缓存"};
            new AlertDialog.Builder(this)
                    .setTitle(stripExtension(video.name))
                    .setItems(options, (d, which) -> {
                        if (which == 0) {
                            showStarDialog(video);
                        } else if (which == 1) {
                            AuthStore.clearManualPoster(this, video.fileId);
                            Posters.posterFile(this, video.fileId).delete();
                            adapter.notifyDataSetChanged();
                            enqueuePoster(video, true);
                        } else if (which == 2) {
                            pendingSubtitleVideo = video;
                            Intent intent = new Intent(
                                    Intent.ACTION_OPEN_DOCUMENT);
                            intent.addCategory(Intent.CATEGORY_OPENABLE);
                            intent.setType("*/*");
                            startActivityForResult(intent, 7002);
                        } else if (which == 3) {
                            cacheVideo(video);
                        } else if (which == 4) {
                            exportAudio(video);
                        } else if (which == 5) {
                            copyDirectLink(video);
                        } else if (which == 6) {
                            generateAiSubtitle(video);
                        } else if (which == 7) {
                            showBailianKeyDialog(null);
                        } else {
                            new Thread(() -> {
                                VideoCache.clear(video.fileId);
                                runOnUiThread(() -> toast("已清除该视频的播放缓存"));
                            }).start();
                        }
                    })
                    .setNegativeButton("关闭", null)
                    .show();
            return true;
        });
        root.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 三页平级容器：视频 | 漫画 | 小说并排，底部页签固定
        if (mangaPage == null) mangaPage = new MangaActivity(this);
        if (novelPage == null) novelPage = new NovelActivity(this);
        pager = new PagerLayout(this);
        pager.addView(root);
        detachFromParent(mangaPage.getContainer());
        detachFromParent(novelPage.getContainer());
        pager.addView(mangaPage.getContainer());
        pager.addView(novelPage.getContainer());
        LinearLayout hostRoot = new LinearLayout(this);
        hostRoot.setOrientation(LinearLayout.VERTICAL);
        hostRoot.setBackground(Ui.pageBackground());
        hostRoot.setPadding(0, 0, 0, dp(8));
        hostRoot.addView(pager, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        tabBarView = new TabBarView(this, currentTab, this::switchToTab);
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        tabLp.topMargin = dp(8);
        tabLp.leftMargin = dp(14);
        tabLp.rightMargin = dp(14);
        hostRoot.addView(tabBarView, tabLp);
        setContentView(hostRoot);
        pageFraction = currentTab;
        pager.post(() -> pager.scrollToPageFraction(currentTab));
        if (currentTab == 1) mangaPage.ensureInit();
        if (currentTab == 2) novelPage.ensureInit();
    }

    private static void detachFromParent(View view) {
        if (view.getParent() instanceof ViewGroup) {
            ((ViewGroup) view.getParent()).removeView(view);
        }
    }

    // ---------------- 三页平级滑动 ----------------
    private PagerLayout pager;
    private MangaActivity mangaPage;
    private NovelActivity novelPage;
    private int currentTab = 0;
    private float pageFraction = 0f;
    private TabBarView tabBarView;
    private LinearLayout headerActionsRow;
    private android.widget.HorizontalScrollView headerActionsScroll;
    /** 本次手势始于页签栏/头部横滑行：整段放行，不参与切页签拖动。 */
    private boolean tabSwipeExempt = false;
    private float tabSwipeDownX;
    private float tabSwipeDownY;
    private boolean tabDragging = false;
    private android.view.VelocityTracker velocityTracker;
    private android.animation.ValueAnimator pageAnimator;

    /** 平滑滑到目标页（页签点击 / 吸附共用）。 */
    public void switchToTab(int tab) {
        if (pager == null) return;
        tab = Math.max(0, Math.min(2, tab));
        if (tab == 1 && mangaPage != null) mangaPage.ensureInit();
        if (tab == 2 && novelPage != null) novelPage.ensureInit();
        currentTab = tab;
        refreshTabBarVisibility();
        if (tabBarView != null) tabBarView.animateTo(tab);
        animatePageTo(tab);
    }

    /**
     * 横竖屏切换：Activity 不重建（configChanges），三页容器页宽变了，
     * 旧 scrollX 像素停在两页之间，漫画/小说阅读器横屏只占右半屏、
     * 左侧露出视频页。吸附到当前页并按新宽度重算偏移，再通知各页
     * 按新宽度重排（条漫行高、阅读器铺满）。
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (pageAnimator != null) pageAnimator.cancel();
        tabDragging = false;
        pageFraction = currentTab;
        if (pager != null) {
            pager.post(() -> pager.scrollToPageFraction(currentTab));
        }
        if (tabBarView != null) tabBarView.setTabPosition(currentTab);
        if (mangaPage != null) mangaPage.onHostConfigurationChanged();
        if (novelPage != null) novelPage.onHostConfigurationChanged();
    }

    private void animatePageTo(int tab) {
        if (pageAnimator != null) pageAnimator.cancel();
        float start = pageFraction;
        pageAnimator = android.animation.ValueAnimator.ofFloat(start, tab);
        pageAnimator.setDuration(340);
        pageAnimator.setInterpolator(new android.view.animation
                .DecelerateInterpolator(1.6f));
        pageAnimator.addUpdateListener(a -> {
            pageFraction = (float) a.getAnimatedValue();
            if (pager != null) pager.scrollToPageFraction(pageFraction);
        });
        pageAnimator.start();
    }

    /** 阅读器内隐藏底部页签，其余时候显示。 */
    public void refreshTabBarVisibility() {
        if (tabBarView == null) return;
        boolean hide = (currentTab == 1 && mangaPage != null
                && mangaPage.isInReader())
                || (currentTab == 2 && novelPage != null
                && novelPage.isInReader());
        tabBarView.setVisibility(hide ? View.GONE : View.VISIBLE);
    }

    private boolean currentPageAtLibrary() {
        if (currentTab == 1) {
            return mangaPage != null && mangaPage.isAtLibrary();
        }
        if (currentTab == 2) {
            return novelPage != null && novelPage.isAtLibrary();
        }
        return grid != null && grid.isShown();
    }

    private boolean touchInside(View view,
            android.view.MotionEvent event) {
        if (view == null || !view.isShown()) return false;
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        return event.getRawX() >= loc[0]
                && event.getRawX() < loc[0] + view.getWidth()
                && event.getRawY() >= loc[1]
                && event.getRawY() < loc[1] + view.getHeight();
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent event) {
        int action = event.getActionMasked();
        if (action == android.view.MotionEvent.ACTION_DOWN) {
            tabSwipeExempt = false;
        }
        if (tabSwipeExempt && action != android.view.MotionEvent.ACTION_DOWN) {
            if (action == android.view.MotionEvent.ACTION_UP
                    || action == android.view.MotionEvent.ACTION_CANCEL) {
                tabSwipeExempt = false;
            }
            return super.dispatchTouchEvent(event);
        }
        if (pager != null && pager.isShown() && currentPageAtLibrary()) {
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    // 落在底部页签栏或头部横滑按钮行的触摸整段放行：
                    // 前者保证页签点击，后者保证按钮行能横滑
                    // （否则横拖会被切页签手势抢走，按钮行永远滑不动）
                    if (touchInside(tabBarView, event)
                            || (currentTab == 0
                                    && touchInside(headerActionsScroll,
                                            event))) {
                        tabSwipeExempt = true;
                        tabDragging = false;
                        return super.dispatchTouchEvent(event);
                    }
                    tabSwipeDownX = event.getX();
                    tabSwipeDownY = event.getY();
                    tabDragging = false;
                    if (velocityTracker == null) {
                        velocityTracker =
                                android.view.VelocityTracker.obtain();
                    } else {
                        velocityTracker.clear();
                    }
                    velocityTracker.addMovement(event);
                    break;
                case android.view.MotionEvent.ACTION_MOVE: {
                    if (velocityTracker != null) {
                        velocityTracker.addMovement(event);
                    }
                    float dx = event.getX() - tabSwipeDownX;
                    float dy = event.getY() - tabSwipeDownY;
                    if (!tabDragging && Math.abs(dx) > dp(18)
                            && Math.abs(dx) > Math.abs(dy) * 1.6f) {
                        tabDragging = true;
                        if (pageAnimator != null) pageAnimator.cancel();
                        // 预初始化相邻页，拖过去就是真实页面
                        if (dx < 0 && currentTab < 2) {
                            if (currentTab + 1 == 1 && mangaPage != null) {
                                mangaPage.ensureInit();
                            }
                            if (currentTab + 1 == 2 && novelPage != null) {
                                novelPage.ensureInit();
                            }
                        }
                        if (dx > 0 && currentTab > 0) {
                            if (currentTab - 1 == 1 && mangaPage != null) {
                                mangaPage.ensureInit();
                            }
                        }
                        // 取消子控件的按压/点击，避免误触
                        android.view.MotionEvent cancel =
                                android.view.MotionEvent.obtain(event);
                        cancel.setAction(
                                android.view.MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                    }
                    if (tabDragging) {
                        float width = Math.max(1, pager.pageWidth());
                        float fraction = currentTab - dx / width;
                        // 边缘阻尼
                        if (fraction < 0) fraction *= 0.35f;
                        if (fraction > 2) {
                            fraction = 2 + (fraction - 2) * 0.35f;
                        }
                        pageFraction = fraction;
                        pager.scrollToPageFraction(fraction);
                        if (tabBarView != null) {
                            tabBarView.setTabPosition(
                                    Math.max(0f, Math.min(2f, fraction)));
                        }
                        return true;
                    }
                    break;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL: {
                    if (tabDragging) {
                        float dx = event.getX() - tabSwipeDownX;
                        float velocity = 0;
                        if (velocityTracker != null) {
                            velocityTracker.addMovement(event);
                            velocityTracker.computeCurrentVelocity(1000);
                            velocity = velocityTracker.getXVelocity();
                        }
                        int target = currentTab;
                        if (event.getActionMasked()
                                == android.view.MotionEvent.ACTION_UP) {
                            if (dx < -dp(70) || velocity < -900) {
                                target = currentTab + 1;
                            } else if (dx > dp(70) || velocity > 900) {
                                target = currentTab - 1;
                            }
                        }
                        tabDragging = false;
                        switchToTab(target);
                        return true;
                    }
                    break;
                }
                default:
                    break;
            }
        }
        return super.dispatchTouchEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (folderPickerOpen) {
            if (!folderStack.isEmpty()) {
                String[] parent = folderStack.pop();
                pickerFolderId = parent[0];
                pickerPath = parent[1];
                loadPickerFolder();
            } else {
                exitFolderPicker();
            }
            return;
        }
        if (pager != null && pager.isShown()) {
            if (currentTab == 1 && mangaPage != null
                    && mangaPage.handleBack()) {
                return;
            }
            if (currentTab == 2 && novelPage != null
                    && novelPage.handleBack()) {
                return;
            }
            if (currentTab != 0) {
                switchToTab(0);
                return;
            }
        }
        super.onBackPressed();
    }

    /** 数据：播放缓存管理 + 个人数据备份/恢复。 */
    /** 随机来一部（视频）：优先无播放进度的，没有未看再全库抽。 */
    private void showRandomVideo() {
        List<YunClient.Video> unread = new ArrayList<>();
        for (YunClient.Video v : allVideos) {
            if (AuthStore.loadPosition(this, v.fileId) <= 0) unread.add(v);
        }
        boolean preferUnread = !unread.isEmpty();
        List<YunClient.Video> pool = preferUnread ? unread : allVideos;
        List<RandomPicker.Candidate> candidates = new ArrayList<>();
        for (YunClient.Video v : pool) {
            final YunClient.Video video = v;
            candidates.add(new RandomPicker.Candidate(
                    video.fileId,
                    stripExtension(video.name),
                    (preferUnread ? "未看" : "已看过")
                            + (video.path == null || video.path.isEmpty()
                                    ? "" : " · " + video.path),
                    cover -> {
                        Bitmap poster = cachedPoster(video.fileId);
                        if (poster != null) cover.setImageBitmap(poster);
                    },
                    () -> openVideo(video, -1)));
        }
        RandomPicker.show(this, "🎲 随机来一部", "random_last_video",
                preferUnread
                        ? "未看优先 · 共 " + unread.size() + " 部未看"
                        : "都看过了，从全库 " + pool.size() + " 部里抽",
                candidates);
    }

    private void openVideo(YunClient.Video video, int startMs) {
        Intent intent = new Intent(this, PlayerActivity.class);
        intent.putExtra("fileId", video.fileId);
        intent.putExtra("name", video.name);
        intent.putExtra("path", video.path);
        intent.putExtra("size", video.size);
        if (startMs >= 0) intent.putExtra("startMs", startMs);
        startActivity(intent);
        overridePendingTransition(R.anim.fade_slide_in, R.anim.fade_out);
    }

    /** 跨视频精彩帧总览：点帧进播放器跳到该时间点。 */
    private void showAllHighlights() {
        Highlights.showList(this, "全部精彩帧", Highlights.list(this),
                true, item -> {
                    YunClient.Video video = new YunClient.Video();
                    video.fileId = item.fileId;
                    video.name = item.name;
                    video.size = item.size;
                    openVideo(video, item.posMs);
                });
    }

    private void showDataMenu() {
        String[] options = {"播放缓存", "导出备份", "从备份恢复"};
        new AlertDialog.Builder(this)
                .setTitle("数据")
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        showCacheManager();
                    } else if (which == 1) {
                        startBackupExport();
                    } else {
                        startBackupImport();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private boolean backupBlockedBySubtitleJob() {
        if (SubtitleService.pendingCount() <= 0) return false;
        new AlertDialog.Builder(this)
                .setTitle("后台正在生成字幕")
                .setMessage("等字幕队列跑完（或在通知栏取消）再备份/恢复，"
                        + "避免字幕文件写到一半被打包或覆盖。")
                .setPositiveButton("知道了", null)
                .show();
        return true;
    }

    private void startBackupExport() {
        if (backupBlockedBySubtitleJob()) return;
        new AlertDialog.Builder(this)
                .setTitle("导出备份")
                .setMessage("备份包含打星、播放进度、近期浏览、选定文件夹、"
                        + "字幕设置、已生成的字幕与识别缓存、封面图。\n\n"
                        + "不包含移动云盘授权和百炼密钥（换机后重新登录、重新填），"
                        + "也不包含播放缓存和识别模型"
                        + "（听书进度包含，音频包需重新导入）。\n\n"
                        + "选个位置保存 zip，建议再存一份到云盘。")
                .setPositiveButton("选位置保存", (d, w) -> {
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("application/zip");
                    String stamp = new java.text.SimpleDateFormat(
                            "yyyyMMdd-HHmm", Locale.ROOT)
                            .format(new java.util.Date());
                    intent.putExtra(Intent.EXTRA_TITLE,
                            "云盘影院备份-" + stamp + ".zip");
                    startActivityForResult(intent, 7003);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void startBackupImport() {
        if (backupBlockedBySubtitleJob()) return;
        if (scanning) {
            toast("正在同步云盘，等扫描完再恢复");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("从备份恢复")
                .setMessage("恢复是合并覆盖：备份里有的打星、进度、字幕、封面等"
                        + "会覆盖同名项，备份里没有的现有数据保留。\n\n"
                        + "当前登录授权和百炼密钥不会被改动。")
                .setPositiveButton("选备份文件", (d, w) -> {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(intent, 7004);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void runBackupExport(android.net.Uri uri) {
        toast("正在导出备份…");
        new Thread(() -> {
            try (java.io.OutputStream out = getContentResolver()
                    .openOutputStream(uri, "wt")) {
                if (out == null) throw new Exception("打不开保存位置");
                Backup.Summary summary = Backup.exportTo(this, out);
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("备份已导出")
                        .setMessage(summary.describe() + "\n文件大小 "
                                + VideoCache.formatBytes(summary.bytes)
                                + "\n\n建议把这个 zip 再存一份到云盘，"
                                + "换机或重装后用「数据 → 从备份恢复」选它即可。")
                        .setPositiveButton("知道了", null)
                        .show());
            } catch (Exception e) {
                runOnUiThread(() -> showFailureDialog("导出备份失败", e));
            }
        }).start();
    }

    private void runBackupImport(android.net.Uri uri) {
        toast("正在恢复备份…");
        new Thread(() -> {
            try (java.io.InputStream in = getContentResolver()
                    .openInputStream(uri)) {
                if (in == null) throw new Exception("打不开备份文件");
                Backup.Summary summary = Backup.importFrom(this, in);
                runOnUiThread(() -> {
                    loadSelectedFolders();
                    sortMode = AuthStore.loadSortMode(this);
                    refreshSortButtons();
                    loadCachedLibrary();
                    applyFilter();
                    if (adapter != null) adapter.notifyDataSetChanged();
                    // 已初始化的漫画页按恢复出的新根刷新书架与标题
                    if (mangaPage != null) {
                        mangaPage.refreshAfterBackupRestore();
                    }
                    if (novelPage != null) {
                        novelPage.refreshAfterBackupRestore();
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("恢复完成")
                            .setMessage(summary.describe()
                                    + "\n\n登录授权和百炼密钥未改动。")
                            .setPositiveButton("知道了", null)
                            .show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> showFailureDialog("恢复失败", e));
            }
        }).start();
    }

    /** 缓存管理：列出每个已缓存视频及占用，可单个清除或全部清除。 */
    private void showCacheManager() {
        new Thread(() -> {
            java.util.List<VideoCache.Entry> cached = VideoCache.listCached();
            cached.sort((a, b) -> Long.compare(
                    b.cachedBytes(), a.cachedBytes()));
            long total = 0;
            for (VideoCache.Entry e : cached) total += e.cachedBytes();
            final long totalBytes = total;
            runOnUiThread(() -> {
                if (cached.isEmpty()) {
                    new AlertDialog.Builder(this)
                            .setTitle("播放缓存")
                            .setMessage("还没有播放缓存。看过的视频会自动缓存到手机，"
                                    + "拖回去和重播都不再重复下载。")
                            .setPositiveButton("知道了", null)
                            .show();
                    return;
                }
                String[] items = new String[cached.size() + 1];
                for (int i = 0; i < cached.size(); i++) {
                    VideoCache.Entry e = cached.get(i);
                    String name = e.name == null || e.name.isEmpty()
                            ? "未命名视频" : stripExtension(e.name);
                    items[i] = name + "\n已缓存 "
                            + VideoCache.formatBytes(e.cachedBytes())
                            + (e.total > 0
                                    ? " / "
                                            + VideoCache.formatBytes(e.total)
                                    : "");
                }
                items[cached.size()] = "🗑 清除全部缓存";
                Ui.listDialog(this,
                        "播放缓存（共 " + VideoCache.formatBytes(totalBytes)
                                + "，按占用从大到小）",
                        items, -1, which -> {
                            if (which == cached.size()) {
                                new AlertDialog.Builder(this)
                                        .setTitle("清除全部播放缓存")
                                        .setMessage("共 "
                                                + VideoCache.formatBytes(
                                                        totalBytes)
                                                + "，清除后所有视频下次播放"
                                                + "都要重新下载。")
                                        .setPositiveButton("全部清除",
                                                (d2, w2) -> {
                                                    new Thread(() -> {
                                                        VideoCache.clearAll();
                                                        runOnUiThread(() -> {
                                                            toast("已清除全部"
                                                                    + "播放缓存");
                                                            showCacheManager();
                                                        });
                                                    }).start();
                                                })
                                        .setNegativeButton("取消", null)
                                        .show();
                                return;
                            }
                            VideoCache.Entry e = cached.get(which);
                            new AlertDialog.Builder(this)
                                    .setTitle("清除缓存")
                                    .setMessage("清除《" + stripExtension(
                                            e.name == null ? "" : e.name)
                                            + "》的播放缓存（"
                                            + VideoCache.formatBytes(
                                                    e.cachedBytes())
                                            + "）？下次播放会重新下载。")
                                    .setPositiveButton("清除", (d2, w2) -> {
                                        new Thread(() -> {
                                            VideoCache.clear(e.fileId);
                                            runOnUiThread(
                                                    this::showCacheManager);
                                        }).start();
                                    })
                                    .setNegativeButton("取消", null)
                                    .show();
                        }, null);
            });
        }).start();
    }


    private void loadCachedLibrary() {
        try {
            String json = AuthStore.loadLibrary(this);
            if (json == null || json.isEmpty()) return;
            JSONArray arr = new JSONArray(json);
            List<YunClient.Video> videos = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                YunClient.Video v = YunClient.Video.fromJson(
                        arr.getJSONObject(i));
                if (v.size >= YunClient.MIN_VIDEO_BYTES) videos.add(v);
            }
            if (!videos.isEmpty()) {
                setVideos(videos);
                setStatus("共 " + videos.size() + " 个视频（缓存），正在同步…");
            }
        } catch (Exception ignored) {
        }
    }

    private void scanLibrary() {
        scanLibrary(false);
    }

    /**
     * 增量核对（默认）：本地列表先秒开，后台只深入指纹变化的文件夹；
     * forceFull 时逐个文件夹重新列（长按刷新）。核对失败保留旧列表，
     * 绝不清空；增量结果为空但本地原有视频时自动全量复核一次，
     * 全量也确认为空才接受删除。
     */
    private void scanLibrary(boolean forceFull) {
        if (scanning || client == null) return;
        scanning = true;
        setStatus(forceFull ? "正在全量扫描所选文件夹…"
                : "正在增量核对所选文件夹…");
        List<String[]> roots = new ArrayList<>(selectedFolders.values());
        final boolean hadVideos = !allVideos.isEmpty();
        new Thread(() -> {
            try {
                ScanCache.Store oldStore = ScanCache.load(this, "video");
                ScanCache.Store newStore = new ScanCache.Store();
                YunClient.ScanResult result = client
                        .scanVideosIncremental(roots, oldStore, newStore,
                                forceFull,
                                (foldersDone, found, path) ->
                                        runOnUiThread(() -> setStatus(
                                                "正在核对…已找到 " + found
                                                        + " 个视频")));
                boolean confirmedFull = forceFull;
                if (result.videos.isEmpty() && hadVideos && !forceFull) {
                    // 增量说全删了：全量复核确认，防接口异常误删整库
                    ScanCache.Store fullStore = new ScanCache.Store();
                    result = client.scanVideosIncremental(roots, oldStore,
                            fullStore, true, null);
                    newStore = fullStore;
                    confirmedFull = true;
                }
                ScanCache.save(this, "video", newStore);
                final List<YunClient.Video> videos = result.videos;
                final int skipped = result.skippedFolders;
                final boolean wasFull = confirmedFull;
                runOnUiThread(() -> {
                    scanning = false;
                    setVideos(videos);
                    saveLibraryCache();
                    setStatus("共 " + videos.size() + " 个视频"
                            + (wasFull ? "（全量核对）"
                                    : skipped > 0
                                            ? "（增量核对，跳过 " + skipped
                                                    + " 个未变化文件夹，"
                                                    + "长按刷新可全量）"
                                            : "（增量核对）")
                            + "，正在生成缺失的封面…");
                    generateMissingPosters();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    scanning = false;
                    if (allVideos.isEmpty()) {
                        showError("扫描失败", e);
                    } else {
                        setStatus("同步失败，显示的是缓存：" + e.getMessage());
                    }
                });
            }
        }).start();
    }

    private void setVideos(List<YunClient.Video> videos) {
        Collections.sort(videos, Comparator.comparing(v -> v.name.toLowerCase(Locale.ROOT)));
        // 增量更新不重置滚动位置
        final int pos = grid == null ? 0 : grid.getFirstVisiblePosition();
        View first = grid == null ? null : grid.getChildAt(0);
        final int offset = first == null ? 0 : first.getTop();
        allVideos.clear();
        allVideos.addAll(videos);
        applyFilter();
        if (grid != null && pos > 0) {
            grid.post(() -> grid.setSelectionFromTop(
                    Math.min(pos, Math.max(0, shownVideos.size() - 1)),
                    offset));
        }
    }

    private void refreshSortButtons() {
        for (int i = 0; i < sortBtns.size(); i++) {
            Button b = sortBtns.get(i);
            boolean active = i == sortMode;
            b.setBackground(Ui.pillButton(this, active));
            b.setTextColor(active ? Ui.ON_ACCENT : TEXT);
        }
    }

    private void showStarDialog(YunClient.Video video) {
        int current = AuthStore.loadStars(this, video.fileId);
        String[] items = new String[current > 0 ? 6 : 5];
        for (int i = 1; i <= 5; i++) {
            items[i - 1] = starText(i) + "  " + i + " 星"
                    + (i == current ? "（当前）" : "");
        }
        if (current > 0) items[5] = "清除星级";
        new AlertDialog.Builder(this)
                .setTitle("给《" + stripExtension(video.name) + "》打星")
                .setItems(items, (d, which) -> {
                    int stars = which < 5 ? which + 1 : 0;
                    AuthStore.saveStars(this, video.fileId, stars);
                    applyFilter();
                    toast(stars > 0 ? "已打 " + stars + " 星" : "已清除星级");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    static String starText(int stars) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 5; i++) sb.append(i <= stars ? "★" : "☆");
        return sb.toString();
    }

    private void applyFilter() {
        java.util.Map<String, Integer> stars = AuthStore.loadAllStars(this);
        java.util.Map<String, Long> recent = AuthStore.loadAllRecent(this);
        shownVideos.clear();
        for (YunClient.Video v : allVideos) {
            if (sortMode == 3 && stars.getOrDefault(v.fileId, 0) <= 0) continue;
            if (query.isEmpty()
                    || v.name.toLowerCase(Locale.ROOT).contains(query)
                    || (v.path != null && v.path.toLowerCase(Locale.ROOT).contains(query))) {
                shownVideos.add(v);
            }
        }
        Comparator<YunClient.Video> byName =
                Comparator.comparing(v -> v.name.toLowerCase(Locale.ROOT));
        if (sortMode == 1 || sortMode == 3) {
            // 星级高到低，同星级按最近浏览、再按名称
            shownVideos.sort(Comparator
                    .comparingInt((YunClient.Video v) -> -stars.getOrDefault(v.fileId, 0))
                    .thenComparingLong(v -> -recent.getOrDefault(v.fileId, 0L))
                    .thenComparing(byName));
        } else if (sortMode == 2) {
            shownVideos.sort(Comparator
                    .comparingLong((YunClient.Video v) -> -recent.getOrDefault(v.fileId, 0L))
                    .thenComparing(byName));
        } else {
            shownVideos.sort(byName);
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void saveLibraryCache() {
        try {
            JSONArray arr = new JSONArray();
            for (YunClient.Video v : allVideos) arr.put(v.toJson());
            AuthStore.saveLibrary(this, arr.toString());
        } catch (Exception ignored) {
        }
    }

    // ---------------- 封面生成（可见区优先） ----------------

    /** 滚动时更新可见/临近集合，队列取任务时现算优先级自动插队/降级。 */
    private void updateVisiblePosters(int first, int visibleCount) {
        visiblePosterIds.clear();
        nearPosterIds.clear();
        int last = first + visibleCount - 1;
        for (int i = Math.max(0, first);
                i <= Math.min(last, shownVideos.size() - 1); i++) {
            visiblePosterIds.add(shownVideos.get(i).fileId);
        }
        for (int i = Math.max(0, first - 12);
                i <= Math.min(last + 12, shownVideos.size() - 1); i++) {
            String id = shownVideos.get(i).fileId;
            if (!visiblePosterIds.contains(id)) nearPosterIds.add(id);
        }
        // 新可见区缺封面的立刻入队（已在队列的靠优先级插队）
        for (int i = Math.max(0, first);
                i <= Math.min(last, shownVideos.size() - 1); i++) {
            enqueuePoster(shownVideos.get(i), false);
        }
    }

    private int posterPriority(String fileId) {
        if (visiblePosterIds.contains(fileId)) return 0;
        if (nearPosterIds.contains(fileId)) return 1;
        return 2;
    }

    private void generateMissingPosters() {
        int skippedFailed = 0;
        int queued = 0;
        // 先按当前显示顺序入队，可见的靠优先级先跑，其余后台慢慢补
        for (YunClient.Video v : allVideos) {
            if (Posters.hasPoster(this, v.fileId)) continue;
            if (Posters.recentlyFailed(this, v.fileId)) {
                skippedFailed++;
                continue;
            }
            if (enqueuePoster(v, false)) queued++;
        }
        if (queued == 0 && postersPending.get() == 0) {
            if (skippedFailed > 0) {
                setStatus("共 " + allVideos.size() + " 个视频，已生成封面 "
                        + (allVideos.size() - skippedFailed) + " 个，失败 "
                        + skippedFailed + " 个（长按海报可重试）");
            } else {
                setStatus("共 " + allVideos.size()
                        + " 个视频，封面已缓存到本地");
            }
        }
    }

    /**
     * 入队生成封面。失败过的在退避期内不自动重试（不饿死可见区新任务），
     * 手动长按重试（single）绕过退避并提到最高优先级。
     */
    private boolean enqueuePoster(YunClient.Video video, boolean single) {
        if (video == null || client == null) return false;
        if (!single && Posters.hasPoster(this, video.fileId)) return false;
        if (!single && Posters.recentlyFailed(this, video.fileId)) {
            return false;
        }
        if (single) {
            Posters.clearFailed(this, video.fileId);
            posterTasks.boost(video.fileId);
        }
        boolean submitted = posterTasks.submit(video.fileId,
                () -> posterPriority(video.fileId),
                () -> doGeneratePoster(video, single));
        if (submitted) {
            if (postersPending.incrementAndGet() == 1) {
                postersFailed.set(0);
                lastPosterError = "";
            }
        }
        return submitted;
    }

    private void doGeneratePoster(YunClient.Video video, boolean single) {
        boolean ok = false;
        try {
            long duration = Posters.generateWithClient(this, client, video);
            if (duration > 0) video.durationMs = duration;
            ok = true;
        } catch (Exception e) {
            // 失败记退避标记，退避期内滚动回来也不反复重试
            Posters.markFailed(this, video.fileId);
            postersFailed.incrementAndGet();
            lastPosterError = e.getMessage() == null
                    ? e.toString() : e.getMessage();
            if (single) {
                runOnUiThread(() -> showError("封面生成失败", e));
            }
        }
        final boolean success = ok;
        runOnUiThread(() -> {
            // 只更新这一张封面，不整页刷新（避免闪烁/丢滚动位置）
            if (success && grid != null) {
                Bitmap poster = cachedPoster(video.fileId);
                for (int i = 0; i < grid.getChildCount(); i++) {
                    View cell = grid.getChildAt(i);
                    if (cell instanceof LinearLayout
                            && ((LinearLayout) cell).getChildCount() > 0) {
                        View img = ((LinearLayout) cell).getChildAt(0);
                        if (video.fileId.equals(img.getTag())
                                && img instanceof ImageView
                                && poster != null) {
                            ((ImageView) img).setImageBitmap(poster);
                        }
                    }
                }
            }
            int pending = postersPending.decrementAndGet();
            if (pending <= 0) {
                postersPending.set(0);
                int failed = postersFailed.get();
                if (failed > 0) {
                    setStatus("共 " + allVideos.size() + " 个视频，封面失败 "
                            + failed + " 个：" + lastPosterError
                            + "（长按海报可重试）");
                } else {
                    setStatus("共 " + allVideos.size()
                            + " 个视频，封面已生成并缓存到本地");
                }
                saveLibraryCache();
            } else if (pending % 5 == 0 || pending < 5) {
                setStatus("正在生成封面（可见区优先），剩余 " + pending
                        + " 个…");
            }
        });
    }

    // ---------------- 列表适配器 ----------------
    private final java.util.Map<String, Bitmap> posterMemoryCache =
            new java.util.HashMap<>();

    private Bitmap cachedPoster(String fileId) {
        java.io.File f = Posters.posterFile(this, fileId);
        if (!f.exists()) {
            posterMemoryCache.remove(fileId);
            return null;
        }
        String key = fileId + "@" + f.lastModified();
        Bitmap bitmap = posterMemoryCache.get(key);
        if (bitmap == null) {
            if (posterMemoryCache.size() > 80) posterMemoryCache.clear();
            bitmap = Posters.loadPoster(this, fileId);
            if (bitmap != null) posterMemoryCache.put(key, bitmap);
        }
        return bitmap;
    }

    private static String relativeTime(long atMs) {
        long diff = System.currentTimeMillis() - atMs;
        if (diff < 60_000) return "刚刚看过";
        if (diff < 3600_000) return (diff / 60_000) + "分钟前看过";
        if (diff < 86400_000) return (diff / 3600_000) + "小时前看过";
        if (diff < 30L * 86400_000) return (diff / 86400_000) + "天前看过";
        return new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
                .format(new java.util.Date(atMs)) + "看过";
    }

    private class VideoAdapter extends BaseAdapter {
        private final java.util.Set<Integer> animatedPositions =
                new java.util.HashSet<>();
        @Override public int getCount() { return shownVideos.size(); }
        @Override public Object getItem(int position) { return shownVideos.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell;
            ImageView image;
            TextView name;
            TextView meta;
            TextView progressView;
            TextView starView;
            if (convertView instanceof LinearLayout
                    && ((LinearLayout) convertView).getChildCount() >= 5) {
                cell = (LinearLayout) convertView;
                image = (ImageView) cell.getChildAt(0);
                name = (TextView) cell.getChildAt(1);
                meta = (TextView) cell.getChildAt(2);
                progressView = (TextView) cell.getChildAt(3);
                starView = (TextView) cell.getChildAt(4);
            } else {
                cell = new LinearLayout(MainActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setBackground(Ui.card(MainActivity.this));
                cell.setClipToOutline(true);
                cell.setElevation(dp(4));
                image = new ImageView(MainActivity.this);
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                image.setBackgroundColor(Ui.CARD_LIGHT);
                cell.addView(image, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(94)));
                name = text("", 13, TEXT, true);
                name.setLines(1);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                name.setPadding(dp(10), dp(6), dp(10), 0);
                cell.addView(name);
                meta = text("", 11, MUTED, false);
                meta.setSingleLine(true);
                meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
                meta.setPadding(dp(10), dp(1), dp(10), 0);
                cell.addView(meta);
                progressView = text(" ", 11, ACCENT, false);
                progressView.setSingleLine(true);
                progressView.setPadding(dp(10), dp(1), dp(10), 0);
                cell.addView(progressView);
                starView = text("", 14, ACCENT, false);
                starView.setMaxLines(1);
                starView.setLetterSpacing(0.15f);
                starView.setPadding(dp(10), dp(2), dp(10), dp(8));
                cell.addView(starView);
            }
            YunClient.Video video = shownVideos.get(position);
            image.setTag(video.fileId);
            Bitmap poster = cachedPoster(video.fileId);
            if (poster != null) {
                image.setImageBitmap(poster);
            } else {
                // 可见格子缺封面：入队并靠可见优先级插队生成
                visiblePosterIds.add(video.fileId);
                enqueuePoster(video, false);
                image.setImageBitmap(null);
            }
            name.setText(stripExtension(video.name));
            StringBuilder m = new StringBuilder();
            if (video.durationMs > 0) m.append(formatDuration(video.durationMs)).append(" · ");
            m.append(formatSize(video.size));
            int pos = AuthStore.loadPosition(MainActivity.this, video.fileId);
            if (pos > 5000 && video.durationMs > 0) {
                progressView.setTextColor(ACCENT);
                progressView.setText(pos >= video.durationMs - 5000
                        ? "已看完"
                        : "已看 " + Math.max(1L,
                                pos * 100L / video.durationMs) + "%");
            } else if (pos > 5000) {
                // 时长未知时至少显示已看位置，不留空白
                progressView.setTextColor(ACCENT);
                progressView.setText("已看 " + formatDuration(pos));
            } else {
                progressView.setTextColor(MUTED);
                progressView.setText("未看");
            }
            long recentAt = AuthStore.loadRecent(MainActivity.this, video.fileId);
            if (recentAt > 0) {
                m.append(" · ").append(relativeTime(recentAt));
            }
            meta.setText(m.toString());
            int stars = AuthStore.loadStars(MainActivity.this, video.fileId);
            starView.setText(starText(stars));
            starView.setTextColor(stars > 0 ? ACCENT : MUTED);
            // 点海报下方的星星直接打星，不用长按找入口
            starView.setOnClickListener(v -> showStarDialog(video));
            if (animatedPositions.add(position)) {
                Ui.fadeSlideIn(cell, (position % 9) * 40L);
            }
            return cell;
        }
    }

    // ---------------- 工具 ----------------
    private TextView text(String s, int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private Button button(String s, boolean primary) {
        Button b = new Button(this);
        Ui.bounce(b);
        b.setText(s);
        b.setTextSize(16);
        b.setAllCaps(false);
        b.setTextColor(primary ? Ui.ON_ACCENT : TEXT);
        b.setBackground(primary ? Ui.primaryButton(this)
                : Ui.pillButton(this, false));
        b.setPadding(dp(16), dp(13), dp(16), dp(13));
        Ui.pressEffect(b);
        return b;
    }

    private Button smallButton(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setMinHeight(0);
        b.setMinWidth(0);
        b.setTextColor(TEXT);
        b.setBackground(Ui.pillButton(this, false));
        b.setPadding(dp(14), dp(7), dp(14), dp(7));
        Ui.pressEffect(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout.LayoutParams marginTop(int dpValue) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dpValue);
        return lp;
    }

    private void setStatus(String s) {
        if (statusView != null) statusView.setText(s);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void showError(String title, Exception e) {
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message + "\n\n把这段错误发给我（不含授权信息）就能帮你排查。")
                .setPositiveButton("复制错误", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("error", title + "：" + message));
                        toast("已复制");
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    static String formatSize(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0);
    }

    static String formatDuration(long ms) {
        long totalSec = ms / 1000;
        long h = totalSec / 3600;
        long m = (totalSec % 3600) / 60;
        long s = totalSec % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%d:%02d", m, s);
    }
}
