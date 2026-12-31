package com.musejasp.yunplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 播放器：双击暂停/播放、长按 2 倍速、横向滑动拖动进度、倍速菜单、
 * 播放中手动截取当前帧为封面、记住播放进度。
 */
public class PlayerActivity extends Activity implements TextureView.SurfaceTextureListener {
    private String fileId;
    private String videoName;
    private long fileSize = -1;
    private TextureView textureView;
    private FrameLayout videoContainer;
    private MediaPlayer player;
    private CacheDataSource currentDataSource;
    private boolean prepared = false;
    private boolean surfaceReady = false;
    private String playUrl;
    private YunClient client;
    private final java.util.List<String[]> playAttempts = new java.util.ArrayList<>();
    private int attemptIndex = 0;
    private String probeLog = "";
    private final Runnable prepareTimeoutRunnable = () -> {
        if (!prepared) {
            tryNextAttempt("加载超时");
        }
    };

    private TextView titleView;
    private TextView centerHint;
    private TextView subtitleView;
    private FrameLayout subtitleRoot;
    private static final String SUBTITLE_DRAG_HINT = "按住拖动字幕位置";
    private java.util.List<Subtitles.Cue> subtitleCues =
            new java.util.ArrayList<>();
    private boolean subtitlesOn = true;
    private long subtitleFileMtime = 0;
    private TextView liveSubStatus;
    private LiveSubtitle liveSubtitle;
    private String liveSubError;
    private boolean liveSubActionable;
    private TextView timeView;
    private ProgressBarView seekBar;
    private Button playBtn;
    private Button speedBtn;
    private Button fillBtn;
    private Button bgBtn;
    /** 后台播放开关（持久化，默认关）：开时退后台/息屏只出声音不暂停。 */
    private boolean bgPlayEnabled = false;
    /** 精彩帧/总览点进来的目标时间点，优先于保存进度。 */
    private int startMs = -1;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean resumeOnFocusGain = false;
    private BgPlayService.Listener bgListener;
    private LinearLayout controlsBar;
    private LinearLayout topBar;
    private View drawerScrim;
    private LinearLayout speedDrawer;
    private final java.util.List<Button> speedOptionBtns = new java.util.ArrayList<>();
    /** 横屏默认铺满（裁切填满屏幕）；false 为完整显示（留黑边不裁切）。 */
    private boolean fillScreen = true;

    private final float[] speeds = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f};
    private int speedIndex = 2;
    private boolean longPressSpeed = false;
    private boolean controlsVisible = true;
    private boolean seekingByBar = false;
    private int bufferedPercent = 0;
    private int pendingResumeMs = 0;
    private int pendingSeekMs = -1;
    private int queuedSeekMs = -1;
    private long pendingSeekSinceMs = 0;
    private long lastPositionSaveMs = 0;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            handler.postDelayed(this, 250);
        }
    };
    private final Runnable hideControlsRunnable = () -> setControlsVisible(false);
    private final Runnable resumeStartFallback = () -> {
        if (prepared && player != null && pendingResumeMs > 0) {
            pendingResumeMs = 0;
            try {
                if (!player.isPlaying()) {
                    player.start();
                    playBtn.setText("暂停");
                    applySpeed();
                }
            } catch (Exception ignored) {
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        float savedBrightness = getSharedPreferences("yunplayer", MODE_PRIVATE)
                .getFloat("player_brightness", -1f);
        if (savedBrightness > 0) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = savedBrightness;
            getWindow().setAttributes(lp);
        }
        fileId = getIntent().getStringExtra("fileId");
        videoName = getIntent().getStringExtra("name");
        fileSize = getIntent().getLongExtra("size", -1);
        startMs = getIntent().getIntExtra("startMs", -1);
        bgPlayEnabled = getSharedPreferences("yunplayer", MODE_PRIVATE)
                .getBoolean("player_bg_play", false);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        VideoCache.init(this);
        if (fileId != null) AuthStore.recordRecent(this, fileId);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        videoContainer = new FrameLayout(this);
        textureView = new TextureView(this);
        textureView.setSurfaceTextureListener(this);
        videoContainer.addView(textureView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        root.addView(videoContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 容器尺寸一变（旋转、沉浸式显隐系统栏）就按新尺寸重算画面，
        // 避免沿用竖屏时算出的小尺寸，横屏后画面缩在中间。
        videoContainer.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (right - left != oldRight - oldLeft
                            || bottom - top != oldBottom - oldTop) {
                        adjustAspectRatio();
                    }
                });

        centerHint = new TextView(this);
        centerHint.setTextColor(Color.WHITE);
        centerHint.setTextSize(20);
        centerHint.setGravity(Gravity.CENTER);
        centerHint.setBackground(Ui.rounded(
                Color.parseColor("#B31A222E"), 999, this));
        centerHint.setPadding(dp(22), dp(10), dp(22), dp(10));
        centerHint.setVisibility(View.GONE);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        root.addView(centerHint, hintLp);

        subtitleView = new TextView(this);
        subtitleView.setTextColor(Color.WHITE);
        subtitleView.setTextSize(getSharedPreferences("yunplayer", MODE_PRIVATE)
                .getFloat("subtitle_text_size", 17f));
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setPadding(dp(14), dp(7), dp(14), dp(7));
        android.graphics.drawable.GradientDrawable subtitleBg =
                new android.graphics.drawable.GradientDrawable();
        subtitleBg.setColor(Color.parseColor("#99000000"));
        subtitleBg.setCornerRadius(dp(10));
        subtitleView.setBackground(subtitleBg);
        subtitleView.setVisibility(View.GONE);
        FrameLayout.LayoutParams subtitleLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        subtitleLp.leftMargin = dp(16);
        subtitleLp.rightMargin = dp(16);
        subtitleLp.bottomMargin = dp(88);
        root.addView(subtitleView, subtitleLp);
        subtitleRoot = root;
        liveSubStatus = new TextView(this);
        liveSubStatus.setTextColor(Color.parseColor("#F5B544"));
        liveSubStatus.setTextSize(12);
        liveSubStatus.setPadding(dp(12), dp(5), dp(12), dp(5));
        liveSubStatus.setBackground(Ui.rounded(
                Color.parseColor("#99000000"), 999, this));
        liveSubStatus.setVisibility(View.GONE);
        FrameLayout.LayoutParams liveLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        liveLp.topMargin = dp(64);
        liveLp.leftMargin = dp(16);
        liveLp.rightMargin = dp(16);
        root.addView(liveSubStatus, liveLp);
        liveSubStatus.setOnClickListener(v -> {
            if (liveSubError != null) {
                new AlertDialog.Builder(this)
                        .setTitle("边看边译报错")
                        .setMessage(liveSubError)
                        .setPositiveButton("复制", (d, w) -> {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager)
                                            getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(android.content.ClipData
                                        .newPlainText("error", liveSubError));
                            }
                            toast("已复制");
                        })
                        .setNegativeButton("重试", (d, w) -> {
                            if (liveSubtitle != null) {
                                liveSubtitle.requestAction();
                            }
                        })
                        .setNeutralButton("关闭", null)
                        .show();
            } else if (liveSubActionable && liveSubtitle != null) {
                liveSubtitle.requestAction();
            }
        });
        // 恢复上次拖到的位置（按屏幕高度比例存）；旋转后容器高度变了，
        // 必须按新高度重算，否则横屏位置比例会跑偏。
        root.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (bottom - top != oldBottom - oldTop) {
                        applySubtitlePosition();
                    }
                });
        root.post(this::applySubtitlePosition);
        setupSubtitleDrag(root, subtitleLp);
        // 旧版生成的双语字幕：有识别缓存时直接按中文重写，不用重新生成
        if (fileId != null) AutoSubtitle.refreshChineseOnly(this, fileId);
        subtitleCues = Subtitles.load(this, fileId);

        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#CC000000"),
                        Color.parseColor("#00000000")}));
        topBar.setPadding(dp(6), dp(8), dp(8), dp(12));
        Button backBtn = barButton("‹ 返回");
        backBtn.setOnClickListener(v -> {
            finish();
            overridePendingTransition(R.anim.fade_slide_in, R.anim.fade_out);
        });
        topBar.addView(backBtn);
        titleView = new TextView(this);
        titleView.setText(videoName == null ? "" : MainActivity.stripExtension(videoName));
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(17);
        titleView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titleView.setMaxLines(1);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setMinWidth(0);
        topBar.addView(titleView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button starBtn = barButton(starLabel());
        starBtn.setOnClickListener(v -> showStarDialog(starBtn));
        topBar.addView(starBtn);
        Button subtitleBtn = barButton("字幕");
        subtitleBtn.setOnClickListener(v -> showSubtitleMenu());
        topBar.addView(subtitleBtn);
        Button captureBtn = barButton("截为封面");
        captureBtn.setOnClickListener(v -> capturePoster());
        topBar.addView(captureBtn);
        Button rotateBtn = barButton("横屏");
        rotateBtn.setOnClickListener(v -> {
            int orientation = getResources().getConfiguration().orientation;
            if (orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
            } else {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            }
        });
        topBar.addView(rotateBtn);
        topBar.setOnTouchListener((v, event) -> true);
        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        controlsBar = new LinearLayout(this);
        controlsBar.setOrientation(LinearLayout.VERTICAL);
        controlsBar.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{Color.parseColor("#D9000000"),
                        Color.parseColor("#00000000")}));
        controlsBar.setPadding(dp(10), dp(10), dp(10), dp(8));

        seekBar = new ProgressBarView(this);
        controlsBar.addView(seekBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(32)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        playBtn = barButton("暂停");
        playBtn.setOnClickListener(v -> togglePlay());
        row.addView(playBtn);
        timeView = new TextView(this);
        timeView.setTextColor(Color.WHITE);
        timeView.setTextSize(13);
        timeView.setText("0:00 / 0:00");
        timeView.setSingleLine(true);
        LinearLayout.LayoutParams timeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        timeLp.leftMargin = dp(8);
        timeLp.rightMargin = dp(4);
        row.addView(timeView, timeLp);
        fillBtn = barButton("铺满");
        fillBtn.setOnClickListener(v -> {
            fillScreen = !fillScreen;
            fillBtn.setText(fillScreen ? "铺满" : "完整");
            adjustAspectRatio();
            showHint(fillScreen ? "铺满屏幕（边缘会裁切）" : "完整画面（保留黑边）", false);
            scheduleHideControls();
        });
        row.addView(fillBtn);
        speedBtn = barButton("1.0x");
        speedBtn.setOnClickListener(v -> showSpeedDrawer());
        row.addView(speedBtn);
        Button markBtn = barButton("✦ 标记帧");
        markBtn.setOnClickListener(v -> markHighlight());
        row.addView(markBtn);
        Button framesBtn = barButton("精彩帧");
        framesBtn.setOnClickListener(v -> showHighlights());
        row.addView(framesBtn);
        bgBtn = barButton(bgPlayEnabled ? "后台：开" : "后台：关");
        bgBtn.setOnClickListener(v -> toggleBgPlay());
        row.addView(bgBtn);
        // 底部一行紧凑布局：横屏不占两行，竖屏横向可滑不挤压
        android.widget.HorizontalScrollView rowScroll =
                new android.widget.HorizontalScrollView(this);
        rowScroll.setHorizontalScrollBarEnabled(false);
        rowScroll.addView(row, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        controlsBar.addView(rowScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        controlsBar.setOnTouchListener((v, event) -> true);
        root.addView(controlsBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));

        buildSpeedDrawer(root);

        root.setOnTouchListener(new GestureHandler());
        setContentView(root);
        bgListener = new BgPlayService.Listener() {
            @Override public void onToggle() {
                runOnUiThread(() -> togglePlay());
            }
            @Override public void onStop() {
                runOnUiThread(() -> {
                    if (player != null && prepared && player.isPlaying()) {
                        player.pause();
                        playBtn.setText("播放");
                    }
                    savePosition();
                });
            }
        };
        BgPlayService.listener = bgListener;
        updateImmersive();

        // 有本地缓存（文件头已缓存）就立刻用缓存起播，直链后台并行拿；
        // 没缓存才等直链。进度处未缓存时数据源拉取会等直链注入。
        boolean cacheStart = fileSize > 0 && VideoCache
                .entry(fileId, videoName, fileSize)
                .contiguousCachedFrom(0) > 0;
        if (cacheStart) {
            playAttempts.clear();
            playAttempts.add(new String[]{"缓存", null});
            attemptIndex = 0;
            showHint("从本地缓存打开…", true);
            preparePlayer();
        } else {
            showHint("正在获取播放直链…", true);
        }
        fetchUrlAndPrepare(cacheStart);
    }

    private void fetchUrlAndPrepare(boolean cacheStart) {
        new Thread(() -> {
            try {
                String auth = AuthStore.loadAuthorization(this);
                if (auth == null) throw new IllegalStateException("授权已清除，请返回重新登录");
                client = new YunClient(auth);
                if (client.refreshIfDue()) {
                    AuthStore.saveAuthorization(this, client.getAuthorization());
                }
                java.util.List<String> urls = client.downloadUrls(fileId);
                playUrl = urls.get(0);
                // 先探测每条直链能不能拉到数据，决定尝试顺序，
                // 也把探测结果留作失败时的诊断信息。
                StringBuilder log = new StringBuilder();
                java.util.List<String> working = new java.util.ArrayList<>();
                java.util.List<String> notWorking = new java.util.ArrayList<>();
                for (String url : urls) {
                    String probe = YunClient.probeUrl(url);
                    log.append(probe).append("\n");
                    if (probe.startsWith("OK")) {
                        working.add(url);
                    } else {
                        notWorking.add(url);
                    }
                }
                probeLog = log.toString().trim();
                if (fileSize <= 0) {
                    long cachedTotal = VideoCache.entry(fileId, videoName, -1).total;
                    if (cachedTotal > 0) fileSize = cachedTotal;
                }
                if (fileSize <= 0) {
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("range=bytes \\d+-\\d+/(\\d+)")
                            .matcher(probeLog);
                    if (m.find()) fileSize = Long.parseLong(m.group(1));
                }
                playAttempts.clear();
                // 先走本地缓存随机读取数据源（跳转可靠、拖回去不重复下载），
                // 失败再直连兜底；探测不通的直链最后试。
                // 注意：不再用本地 HTTP 代理播放，实测 MediaPlayer 走代理时
                // 点进度条（含已缓存段）跳不过去，位置只会继续往前走。
                if (fileSize > 0) {
                    for (String url : working) {
                        playAttempts.add(new String[]{"缓存", url});
                    }
                }
                for (String url : working) {
                    playAttempts.add(new String[]{"直连", url});
                }
                if (fileSize > 0) {
                    for (String url : notWorking) {
                        playAttempts.add(new String[]{"缓存", url});
                    }
                }
                for (String url : notWorking) {
                    playAttempts.add(new String[]{"直连", url});
                }
                if (cacheStart) {
                    // 已在用缓存播放：只注入直链供未缓存段拉取，
                    // attempts 留作失败兜底，不打断当前播放
                    if (currentDataSource != null && !urls.isEmpty()) {
                        currentDataSource.setUrl(urls.get(0));
                    }
                    return;
                }
                attemptIndex = 0;
                runOnUiThread(this::preparePlayer);
            } catch (Exception e) {
                // 缓存起播时直链后台获取失败不打断播放，
                // 真需要拉未缓存段时 refresher 还会再试
                if (!cacheStart) {
                    runOnUiThread(() -> showPlayError(e));
                }
            }
        }).start();
    }

    private void tryNextAttempt(String reason) {
        handler.removeCallbacks(prepareTimeoutRunnable);
        if (attemptIndex + 1 < playAttempts.size()) {
            attemptIndex++;
            showHint(reason + "，换一种方式加载（" + (attemptIndex + 1)
                    + "/" + playAttempts.size() + "）…", true);
            preparePlayer();
        } else {
            showPlayError(new IllegalStateException(reason
                    + "，所有方式都试过了。\n直链探测：\n" + probeLog
                    + "\n代理状态：" + LocalProxy.getLastLog()));
        }
    }

    private void preparePlayer() {
        if (!surfaceReady) return; // onSurfaceTextureAvailable 会再调用
        if (playAttempts.isEmpty()) return;
        try {
            if (player != null) {
                player.release();
                player = null;
            }
            prepared = false;
            player = new MediaPlayer();
            String[] attempt = playAttempts.get(attemptIndex);
            if ("缓存".equals(attempt[0])) {
                currentDataSource = new CacheDataSource(attempt[1], fileId,
                        videoName, fileSize, () -> {
                    try {
                        java.util.List<String> fresh = client.downloadUrls(fileId);
                        return fresh.isEmpty() ? null : fresh.get(0);
                    } catch (Exception e) {
                        return null;
                    }
                });
                player.setDataSource(currentDataSource);
            } else {
                player.setDataSource(attempt[1]);
            }
            player.setSurface(new Surface(textureView.getSurfaceTexture()));
            player.setOnPreparedListener(mp -> {
                prepared = true;
                handler.removeCallbacks(prepareTimeoutRunnable);
                adjustAspectRatio();
                boolean fromHighlight = startMs >= 0;
                int resume = fromHighlight ? startMs
                        : AuthStore.loadPosition(this, fileId);
                startMs = -1;
                long cached = VideoCache.entry(fileId, videoName, fileSize).cachedBytes();
                String cacheNote = cached > 0
                        ? "已缓存 " + VideoCache.formatBytes(cached) : "";
                if ((fromHighlight ? resume >= 0 : resume > 3000)
                        && resume < mp.getDuration() - 5000) {
                    pendingResumeMs = Math.max(1, resume);
                    showHint("从 " + formatTime(resume) + " 继续播放"
                            + (cacheNote.isEmpty() ? "" : " · " + cacheNote), false);
                    mp.setOnSeekCompleteListener(seekPlayer -> {
                        pendingResumeMs = 0;
                        handler.removeCallbacks(resumeStartFallback);
                        if (player == seekPlayer && prepared) {
                            seekPlayer.start();
                            playBtn.setText("暂停");
                            applySpeed();
                        }
                    });
                    mp.seekTo(resume);
                    // seek 完成回调万一不来，3 秒后兜底开始播放
                    handler.postDelayed(resumeStartFallback, 3000);
                } else if (!cacheNote.isEmpty()) {
                    showHint(cacheNote + "，拖回已看部分不重复下载", false);
                    mp.start();
                } else {
                    hideHint();
                    mp.start();
                }
                playBtn.setText("暂停");
                applySpeed();
                if (bgPlayEnabled) {
                    requestAudioFocus();
                    BgPlayService.startOrUpdate(this,
                            MainActivity.stripExtension(
                                    videoName == null ? "" : videoName),
                            fileId, videoName, fileSize, true);
                }
                stopLiveSubtitle();
        handler.removeCallbacks(progressTicker);
        handler.removeCallbacks(prepareTimeoutRunnable);
                handler.post(progressTicker);
                startLiveSubtitle(resume > 0 ? resume : 0);
                scheduleHideControls();
            });
            player.setOnCompletionListener(mp -> {
                BgPlayService.stop(this);
                AuthStore.clearPosition(this, fileId);
                playBtn.setText("播放");
                setControlsVisible(true);
                showHint("播放完毕", false);
            });
            player.setOnErrorListener((mp, what, extra) -> {
                if (!prepared) {
                    tryNextAttempt("播放器错误 what=" + what + " extra=" + extra);
                } else {
                    showPlayError(new IllegalStateException(
                            "播放中断 what=" + what + " extra=" + extra
                                    + "\n数据源：" + (currentDataSource != null
                                            ? currentDataSource.getLastStatus() : "直连")
                                    + "\n直链探测：\n" + probeLog));
                }
                return true;
            });
            player.setOnBufferingUpdateListener((mp, percent) -> {
                bufferedPercent = percent;
                if (seekBar != null) seekBar.invalidate();
            });
            player.setOnInfoListener((mp, what, extra) -> {
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    showHint("缓冲中…", true);
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    hideHint();
                } else if (what == MediaPlayer.MEDIA_INFO_NOT_SEEKABLE) {
                    showHint("这个视频被播放器判定为不可跳转", true);
                }
                return false;
            });
            showHint("加载中（" + attempt[0] + " "
                    + (attemptIndex + 1) + "/" + playAttempts.size() + "）…", true);
            handler.removeCallbacks(prepareTimeoutRunnable);
            handler.postDelayed(prepareTimeoutRunnable,
                    "缓存".equals(attempt[0]) ? 30000 : 15000);
            player.prepareAsync();
        } catch (Exception e) {
            showPlayError(e);
        }
    }

    private void showPlayError(Exception e) {
        BgPlayService.stop(this);
        hideHint();
        new AlertDialog.Builder(this)
                .setTitle("播放失败")
                .setMessage(e.getMessage() + "\n\n可以重试一次（重新获取直链），"
                        + "还不行就把这段错误发给我排查。")
                .setPositiveButton("重试", (d, w) -> fetchUrlAndPrepare(false))
                .setNegativeButton("返回", (d, w) -> finish())
                .show();
    }

    private int seekGeneration = 0;

    private void seekToTarget(int targetMs) {
        if (!prepared || player == null) return;
        // 每次都立刻真正 seek，最新目标覆盖旧目标。
        // 旧版把连续点击排队、等上一次 OnSeekComplete 才执行，
        // 回调不来或位置不对时，后面的跳转就全被吞掉。
        final int generation = ++seekGeneration;
        if (liveSubtitle != null) liveSubtitle.onSeek(targetMs);
        pendingSeekMs = targetMs;
        pendingSeekSinceMs = System.currentTimeMillis();
        player.setOnSeekCompleteListener(mp -> {
            if (generation == seekGeneration) {
                pendingSeekMs = -1;
                hideHint();
                if (seekBar != null) seekBar.invalidate();
            }
        });
        player.seekTo(targetMs);
        showHint("跳到 " + formatTime(targetMs) + "…", true);
        if (targetMs > 1000) {
            AuthStore.savePosition(this, fileId, targetMs);
        }
        if (seekBar != null) seekBar.invalidate();
        // 校验跳转真的生效：3 秒后位置还离目标很远，
        // 用最近关键帧模式重试一次（只重试最新一次跳转）
        handler.postDelayed(() -> {
            if (!prepared || player == null || generation != seekGeneration
                    || seekingByBar) return;
            try {
                int pos = player.getCurrentPosition();
                if (Math.abs(pos - targetMs) > 15000) {
                    player.seekTo(targetMs, MediaPlayer.SEEK_CLOSEST_SYNC);
                }
            } catch (Exception ignored) {
            }
        }, 3000);
        // 10 秒还没跳过去就把数据源状态显示出来，方便定位
        // （播放已不走本地代理，旧版这里显示的是无关的代理日志）
        handler.postDelayed(() -> {
            if (generation == seekGeneration && pendingSeekMs == targetMs) {
                showHint("跳转加载中：" + (currentDataSource != null
                        ? currentDataSource.getLastStatus() : "直连模式"), true);
            }
        }, 10000);
    }

    private void togglePlay() {
        if (!prepared || player == null) return;
        if (player.isPlaying()) {
            player.pause();
            playBtn.setText("播放");
            savePosition();
            showHint("已暂停", false);
            setControlsVisible(true);
            syncBgNotification(false);
        } else {
            if (bgPlayEnabled) requestAudioFocus();
            player.start();
            playBtn.setText("暂停");
            hideHint();
            scheduleHideControls();
            syncBgNotification(true);
        }
    }

    private void syncBgNotification(boolean playing) {
        if (!bgPlayEnabled) return;
        BgPlayService.startOrUpdate(this,
                MainActivity.stripExtension(
                        videoName == null ? "" : videoName),
                fileId, videoName, fileSize, playing);
    }

    // ---------------- 后台播放 ----------------

    private void toggleBgPlay() {
        bgPlayEnabled = !bgPlayEnabled;
        getSharedPreferences("yunplayer", MODE_PRIVATE).edit()
                .putBoolean("player_bg_play", bgPlayEnabled).apply();
        bgBtn.setText(bgPlayEnabled ? "后台：开" : "后台：关");
        if (bgPlayEnabled) {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(
                            android.Manifest.permission.POST_NOTIFICATIONS)
                            != android.content.pm.PackageManager
                                    .PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        android.Manifest.permission.POST_NOTIFICATIONS},
                        7005);
            }
            requestAudioFocus();
            boolean playing = player != null && prepared
                    && player.isPlaying();
            BgPlayService.startOrUpdate(this,
                    MainActivity.stripExtension(
                            videoName == null ? "" : videoName),
                    fileId, videoName, fileSize, playing);
            showHint("后台播放已开：退到后台/息屏只听声音", false);
            boolean tipShown = getSharedPreferences("yunplayer",
                    MODE_PRIVATE).getBoolean("bg_play_tip_shown", false);
            if (!tipShown) {
                getSharedPreferences("yunplayer", MODE_PRIVATE).edit()
                        .putBoolean("bg_play_tip_shown", true).apply();
                new AlertDialog.Builder(this)
                        .setTitle("后台播放小提示")
                        .setMessage("小米手机请把云盘影院的省电策略设为"
                                + "「无限制」，否则息屏久了系统可能杀掉"
                                + "后台播放：手机设置 → 应用设置 → "
                                + "应用管理 → 云盘影院 → 省电策略 → "
                                + "无限制。小说听书同理。")
                        .setPositiveButton("知道了", null)
                        .setNegativeButton("去应用设置", (d, w) -> {
                            try {
                                Intent intent = new Intent(
                                        android.provider.Settings
                                                .ACTION_APPLICATION_DETAILS_SETTINGS);
                                intent.setData(android.net.Uri.parse(
                                        "package:" + getPackageName()));
                                startActivity(intent);
                            } catch (Exception ignored) {
                            }
                        })
                        .show();
            }
        } else {
            BgPlayService.stop(this);
            abandonAudioFocus();
            showHint("后台播放已关：退到后台将暂停", false);
        }
        scheduleHideControls();
    }

    private void requestAudioFocus() {
        if (audioManager == null) return;
        try {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(
                                        AudioAttributes.CONTENT_TYPE_MOVIE)
                                .build())
                        .setOnAudioFocusChangeListener(
                                this::onAudioFocusChange, handler)
                        .build();
            }
            audioManager.requestAudioFocus(focusRequest);
        } catch (Exception ignored) {
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null || focusRequest == null) return;
        try {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } catch (Exception ignored) {
        }
    }

    private void onAudioFocusChange(int change) {
        if (!bgPlayEnabled || player == null || !prepared) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnFocusGain = false;
            if (player.isPlaying()) togglePlay();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (player.isPlaying()) {
                resumeOnFocusGain = true;
                player.pause();
                playBtn.setText("播放");
                savePosition();
                syncBgNotification(false);
            }
        } else if (change
                == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            try { player.setVolume(0.2f, 0.2f); } catch (Exception ignored) { }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            try { player.setVolume(1f, 1f); } catch (Exception ignored) { }
            if (resumeOnFocusGain) {
                resumeOnFocusGain = false;
                player.start();
                playBtn.setText("暂停");
                syncBgNotification(true);
            }
        }
    }

    // ---------------- 精彩帧 ----------------

    private void markHighlight() {
        if (!prepared || player == null || fileId == null) {
            toast("视频还没开始播放，稍等再标记");
            return;
        }
        final int posMs;
        final Bitmap bitmap;
        try {
            posMs = player.getCurrentPosition();
            bitmap = textureView.getBitmap();
        } catch (Exception e) {
            toast("标记失败：" + e.getMessage());
            return;
        }
        if (bitmap == null) {
            toast("当前画面还没准备好，稍等再标记");
            return;
        }
        final String fid = fileId;
        final String name = videoName;
        final long size = fileSize;
        new Thread(() -> {
            try {
                Highlights.add(this, fid, name, size, posMs, bitmap);
                runOnUiThread(() -> showHint(
                        "已标记精彩帧 " + Highlights.formatTime(posMs),
                        false));
            } catch (Exception e) {
                runOnUiThread(() -> toast("标记失败：" + e.getMessage()));
            } finally {
                bitmap.recycle();
            }
        }).start();
        scheduleHideControls();
    }

    private void showHighlights() {
        handler.removeCallbacks(hideControlsRunnable);
        Highlights.showList(this, "精彩帧",
                Highlights.listFor(this, fileId), false, item -> {
                    seekToTarget(item.posMs);
                    if (prepared && player != null && !player.isPlaying()) {
                        if (bgPlayEnabled) requestAudioFocus();
                        player.start();
                        playBtn.setText("暂停");
                        syncBgNotification(true);
                    }
                    scheduleHideControls();
                });
    }

    private String formatSpeed(float speed) {
        return String.format(Locale.ROOT, "%.2gx", speed).replace(".00", ".0");
    }

    /** 右侧倍速抽屉：点倍速按钮弹出，点选某一档后关闭；点抽屉外关闭不改速度。 */
    private void buildSpeedDrawer(FrameLayout root) {
        drawerScrim = new View(this);
        drawerScrim.setBackgroundColor(Color.parseColor("#66000000"));
        drawerScrim.setVisibility(View.GONE);
        drawerScrim.setOnClickListener(v -> hideSpeedDrawer());
        root.addView(drawerScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        speedDrawer = new LinearLayout(this);
        speedDrawer.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable drawerBg =
                new android.graphics.drawable.GradientDrawable();
        drawerBg.setColor(Color.parseColor("#F2161E29"));
        drawerBg.setCornerRadii(new float[]{dp(20), dp(20), 0, 0, 0, 0,
                dp(20), dp(20)});
        speedDrawer.setBackground(drawerBg);
        speedDrawer.setPadding(dp(16), dp(20), dp(16), dp(20));
        speedDrawer.setVisibility(View.GONE);
        // 吃掉抽屉内的触摸，避免冒泡到根布局触发手势（暂停/长按倍速等）
        speedDrawer.setOnTouchListener((v, event) -> true);

        TextView drawerTitle = new TextView(this);
        drawerTitle.setText("播放速度");
        drawerTitle.setTextColor(Color.WHITE);
        drawerTitle.setTextSize(17);
        drawerTitle.setPadding(dp(8), 0, dp(8), dp(14));
        speedDrawer.addView(drawerTitle);

        ScrollView scroll = new ScrollView(this);
        LinearLayout options = new LinearLayout(this);
        options.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < speeds.length; i++) {
            final int index = i;
            Button option = new Button(this);
            option.setText(formatSpeed(speeds[i]));
            option.setTextSize(16);
            option.setGravity(Gravity.CENTER_VERTICAL);
            option.setPadding(dp(16), dp(12), dp(16), dp(12));
            option.setOnClickListener(v -> selectSpeed(index));
            speedOptionBtns.add(option);
            options.addView(option, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        scroll.addView(options);
        speedDrawer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(
                dp(220), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.RIGHT);
        root.addView(speedDrawer, drawerLp);
        refreshSpeedDrawerHighlight();
    }

    private void refreshSpeedDrawerHighlight() {
        for (int i = 0; i < speedOptionBtns.size(); i++) {
            Button option = speedOptionBtns.get(i);
            boolean current = i == speedIndex;
            option.setText(formatSpeed(speeds[i]) + (current ? "   ✓" : ""));
            option.setTextColor(current ? Ui.ACCENT : Color.WHITE);
            option.setBackground(current
                    ? Ui.rounded(Color.parseColor("#33F5B544"), 12,
                            PlayerActivity.this)
                    : null);
        }
    }

    private void showSpeedDrawer() {
        handler.removeCallbacks(hideControlsRunnable);
        refreshSpeedDrawerHighlight();
        drawerScrim.setVisibility(View.VISIBLE);
        speedDrawer.setVisibility(View.VISIBLE);
        speedDrawer.setTranslationX(dp(220));
        speedDrawer.animate().translationX(0).setDuration(180).start();
    }

    private void hideSpeedDrawer() {
        drawerScrim.setVisibility(View.GONE);
        speedDrawer.animate().translationX(dp(220)).setDuration(150)
                .withEndAction(() -> speedDrawer.setVisibility(View.GONE)).start();
        scheduleHideControls();
    }

    private void selectSpeed(int index) {
        speedIndex = index;
        applySpeed();
        speedBtn.setText(formatSpeed(speeds[speedIndex]));
        hideSpeedDrawer();
        showHint("倍速 " + speedBtn.getText(), false);
    }

    private void applySpeed() {
        if (player == null || !prepared) return;
        try {
            float speed = longPressSpeed ? 2.0f : speeds[speedIndex];
            player.setPlaybackParams(new PlaybackParams().setSpeed(speed));
        } catch (Exception ignored) {
        }
    }

    private String starLabel() {
        int stars = AuthStore.loadStars(this, fileId);
        return stars > 0 ? "★" + stars : "☆打星";
    }

    private void showStarDialog(Button starBtn) {
        handler.removeCallbacks(hideControlsRunnable);
        int current = AuthStore.loadStars(this, fileId);
        String[] items = new String[current > 0 ? 6 : 5];
        for (int i = 1; i <= 5; i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = 1; j <= 5; j++) sb.append(j <= i ? "★" : "☆");
            items[i - 1] = sb + "  " + i + " 星" + (i == current ? "（当前）" : "");
        }
        if (current > 0) items[5] = "清除星级";
        new AlertDialog.Builder(this)
                .setTitle("给这个视频打星")
                .setItems(items, (d, which) -> {
                    int stars = which < 5 ? which + 1 : 0;
                    AuthStore.saveStars(this, fileId, stars);
                    starBtn.setText(starLabel());
                    showHint(stars > 0 ? "已打 " + stars + " 星" : "已清除星级", false);
                    scheduleHideControls();
                })
                .setNegativeButton("取消", (d, w) -> scheduleHideControls())
                .show();
    }

    private void capturePoster() {
        try {
            Bitmap bitmap = textureView.getBitmap();
            if (bitmap == null) {
                toast("当前画面还没准备好，稍等再截");
                return;
            }
            Posters.savePoster(this, fileId, bitmap);
            AuthStore.markManualPoster(this, fileId);
            bitmap.recycle();
            toast("已把当前画面设为封面");
            showHint("封面已更新", false);
        } catch (Exception e) {
            toast("截封面失败：" + e.getMessage());
        }
    }

    private boolean subtitleLocked() {
        return getSharedPreferences("yunplayer", MODE_PRIVATE)
                .getBoolean("subtitle_locked", true);
    }

    private void applySubtitlePosition() {
        if (subtitleRoot == null || subtitleView == null
                || subtitleRoot.getHeight() <= 0) return;
        float frac = getSharedPreferences("yunplayer", MODE_PRIVATE)
                .getFloat("subtitle_bottom_frac", -1f);
        if (frac < 0) return;
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) subtitleView.getLayoutParams();
        int max = (int) (subtitleRoot.getHeight() * 0.85f);
        lp.bottomMargin = Math.max(0,
                Math.min(max, (int) (frac * subtitleRoot.getHeight())));
        subtitleView.setLayoutParams(lp);
    }

    /** 解锁状态下没有台词时也要留一个可拖的占位框，否则无从下手。 */
    private void showSubtitleDragHintIfUnlocked() {
        if (subtitleLocked() || subtitleView == null) return;
        CharSequence current = subtitleView.getText();
        if (subtitleView.getVisibility() != View.VISIBLE
                || current == null || current.length() == 0) {
            subtitleView.setText(SUBTITLE_DRAG_HINT);
        }
        subtitleView.setVisibility(View.VISIBLE);
    }

    private void updateSubtitleLockStyle() {
        boolean locked = subtitleLocked();
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.parseColor("#99000000"));
        bg.setCornerRadius(dp(10));
        if (!locked) bg.setStroke(dp(2), Color.parseColor("#F5B544"));
        subtitleView.setBackground(bg);
    }

    private void setupSubtitleDrag(FrameLayout root,
                                   FrameLayout.LayoutParams lp) {
        updateSubtitleLockStyle();
        final float[] lastY = {0};
        subtitleView.setOnTouchListener((v, event) -> {
            boolean locked = getSharedPreferences("yunplayer", MODE_PRIVATE)
                    .getBoolean("subtitle_locked", true);
            if (locked) return false;
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    lastY[0] = event.getRawY();
                    return true;
                case android.view.MotionEvent.ACTION_MOVE: {
                    float dy = event.getRawY() - lastY[0];
                    lastY[0] = event.getRawY();
                    int max = (int) (root.getHeight() * 0.85f);
                    lp.bottomMargin = Math.max(0,
                            Math.min(max, lp.bottomMargin - (int) dy));
                    subtitleView.setLayoutParams(lp);
                    return true;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    if (root.getHeight() > 0) {
                        getSharedPreferences("yunplayer", MODE_PRIVATE)
                                .edit().putFloat("subtitle_bottom_frac",
                                        (float) lp.bottomMargin
                                                / root.getHeight()).apply();
                    }
                    return true;
                default:
                    return true;
            }
        });
    }

    private void showSubtitleSizeDialog() {
        float current = getSharedPreferences("yunplayer", MODE_PRIVATE)
                .getFloat("subtitle_text_size", 17f);
        android.widget.SeekBar seek = new android.widget.SeekBar(this);
        seek.setMax(24); // 12..36sp
        seek.setProgress(Math.max(0, Math.min(24, Math.round(current) - 12)));
        int pad = dp(24);
        seek.setPadding(pad, dp(16), pad, dp(8));
        TextView preview = new TextView(this);
        preview.setText("字幕大小预览");
        preview.setTextColor(Color.WHITE);
        preview.setGravity(Gravity.CENTER);
        preview.setTextSize(current);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(preview);
        box.addView(seek);
        seek.setOnSeekBarChangeListener(
                new android.widget.SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(android.widget.SeekBar bar,
                                                  int progress,
                                                  boolean fromUser) {
                        float size = 12f + progress;
                        preview.setTextSize(size);
                        subtitleView.setTextSize(size);
                    }

                    @Override
                    public void onStartTrackingTouch(
                            android.widget.SeekBar bar) {
                    }

                    @Override
                    public void onStopTrackingTouch(
                            android.widget.SeekBar bar) {
                        getSharedPreferences("yunplayer", MODE_PRIVATE)
                                .edit().putFloat("subtitle_text_size",
                                        12f + bar.getProgress()).apply();
                    }
                });
        new AlertDialog.Builder(this)
                .setTitle("字幕大小")
                .setView(box)
                .setPositiveButton("完成", null)
                .show();
    }

    private void showSubtitleMenu() {
        boolean has = !subtitleCues.isEmpty();
        java.util.List<String> options = new java.util.ArrayList<>();
        options.add(has ? "重新导入字幕文件" : "导入字幕文件（.srt/.vtt）");
        if (has) {
            options.add(subtitlesOn ? "隐藏字幕" : "显示字幕");
        }
        // 大小/位置/锁定不依赖当前视频有没有字幕，生成前也能先调好
        options.add("字幕大小");
        options.add(subtitleLocked() ? "解锁字幕（可拖动位置）" : "锁定字幕位置");
        options.add("字幕位置重置");
        boolean liveOn = getSharedPreferences("yunplayer", MODE_PRIVATE)
                .getBoolean("live_subtitle_enabled", true);
        options.add(liveOn ? "边看边翻译：开（点此关）"
                : "边看边翻译：关（点此开）");
        if (has) {
            options.add("删除已导入字幕");
        }
        new AlertDialog.Builder(this)
                .setTitle(has ? "字幕（已导入 " + subtitleCues.size() + " 条）"
                        : "字幕（未导入）")
                .setItems(options.toArray(new String[0]), (d, which) -> {
                    String picked = options.get(which);
                    if (picked.startsWith("导入") || picked.startsWith("重新导入")) {
                        android.content.Intent intent =
                                new android.content.Intent(
                                        android.content.Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(
                                android.content.Intent.CATEGORY_OPENABLE);
                        intent.setType("*/*");
                        startActivityForResult(intent, 7001);
                    } else if (picked.equals("隐藏字幕")
                            || picked.equals("显示字幕")) {
                        subtitlesOn = !subtitlesOn;
                        if (!subtitlesOn) subtitleView.setVisibility(View.GONE);
                    } else if (picked.equals("字幕大小")) {
                        showSubtitleSizeDialog();
                    } else if (picked.startsWith("解锁字幕")
                            || picked.startsWith("锁定字幕")) {
                        boolean nowLocked = picked.startsWith("锁定");
                        getSharedPreferences("yunplayer", MODE_PRIVATE)
                                .edit().putBoolean("subtitle_locked", nowLocked)
                                .apply();
                        updateSubtitleLockStyle();
                        if (nowLocked) {
                            if (SUBTITLE_DRAG_HINT.equals(
                                    subtitleView.getText().toString())) {
                                subtitleView.setText("");
                                subtitleView.setVisibility(View.GONE);
                            }
                        } else {
                            showSubtitleDragHintIfUnlocked();
                        }
                        toast(nowLocked ? "字幕已锁定"
                                : "已解锁，按住字幕上下拖动调整位置");
                    } else if (picked.equals("字幕位置重置")) {
                        getSharedPreferences("yunplayer", MODE_PRIVATE)
                                .edit().remove("subtitle_bottom_frac").apply();
                        FrameLayout.LayoutParams lp =
                                (FrameLayout.LayoutParams)
                                        subtitleView.getLayoutParams();
                        lp.bottomMargin = dp(88);
                        subtitleView.setLayoutParams(lp);
                        toast("字幕位置已重置");
                    } else if (picked.startsWith("边看边翻译")) {
                        boolean nowOn = !getSharedPreferences("yunplayer",
                                MODE_PRIVATE)
                                .getBoolean("live_subtitle_enabled", true);
                        getSharedPreferences("yunplayer", MODE_PRIVATE).edit()
                                .putBoolean("live_subtitle_enabled", nowOn)
                                .apply();
                        if (nowOn) {
                            int pos = 0;
                            try {
                                if (prepared && player != null) {
                                    pos = player.getCurrentPosition();
                                }
                            } catch (Exception ignored) {}
                            startLiveSubtitle(pos);
                            toast("边看边翻译已开");
                        } else {
                            stopLiveSubtitle();
                            toast("边看边翻译已关");
                        }
                    } else if (picked.equals("删除已导入字幕")) {
                        Subtitles.delete(this, fileId);
                        subtitleCues = new java.util.ArrayList<>();
                        subtitleView.setVisibility(View.GONE);
                        toast("已删除字幕");
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 7001 && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            new Thread(() -> {
                try (java.io.InputStream in = getContentResolver()
                        .openInputStream(data.getData())) {
                    int count = Subtitles.importFrom(this, fileId, in);
                    subtitleCues = Subtitles.load(this, fileId);
                    subtitlesOn = true;
                    runOnUiThread(() -> toast("字幕已导入，共 " + count + " 条"));
                } catch (Exception e) {
                    runOnUiThread(() -> toast("导入失败：" + e.getMessage()));
                }
            }).start();
        }
    }

    private void startLiveSubtitle(long startPosMs) {
        if (fileId == null || liveSubtitle != null) return;
        if (!getSharedPreferences("yunplayer", MODE_PRIVATE)
                .getBoolean("live_subtitle_enabled", true)) return;
        YunClient.Video video = new YunClient.Video();
        video.fileId = fileId;
        video.name = videoName;
        video.size = fileSize;
        try {
            if (prepared && player != null) {
                video.durationMs = player.getDuration();
            }
        } catch (Exception ignored) {}
        liveSubtitle = new LiveSubtitle(this, video,
                (text, error, actionable) -> runOnUiThread(() -> {
                    liveSubError = error;
                    liveSubActionable = actionable;
                    if (text == null) {
                        liveSubStatus.setVisibility(View.GONE);
                    } else {
                        liveSubStatus.setText(text);
                        liveSubStatus.setVisibility(View.VISIBLE);
                    }
                }));
        liveSubtitle.start(startPosMs, video.durationMs);
    }

    private void stopLiveSubtitle() {
        if (liveSubtitle != null) {
            liveSubtitle.stop();
            liveSubtitle = null;
        }
        liveSubError = null;
        if (liveSubStatus != null) liveSubStatus.setVisibility(View.GONE);
    }

    private void updateProgress() {
        if (seekBar != null) seekBar.invalidate();
        // AI 字幕后台生成完会原子替换字幕文件，mtime 变了就重新加载
        if (fileId != null) {
            long mtime = Subtitles.subtitleFile(this, fileId).lastModified();
            if (mtime != subtitleFileMtime) {
                subtitleFileMtime = mtime;
                subtitleCues = Subtitles.load(this, fileId);
                if (!subtitleCues.isEmpty()) subtitlesOn = true;
            }
        }
        showSubtitleDragHintIfUnlocked();
        if (!prepared || player == null || seekingByBar) return;
        try {
            int duration = player.getDuration();
            int position = player.getCurrentPosition();
            if (liveSubtitle != null) {
                liveSubtitle.update(position, player.isPlaying(),
                        longPressSpeed ? 2.0f : speeds[speedIndex], duration);
            }
            if (subtitlesOn && !subtitleCues.isEmpty()
                    && subtitleView != null) {
                String text = Subtitles.textAt(subtitleCues, position);
                if (text == null) {
                    if (!subtitleLocked()) {
                        subtitleView.setText(SUBTITLE_DRAG_HINT);
                        subtitleView.setVisibility(View.VISIBLE);
                    } else if (subtitleView.getVisibility() == View.VISIBLE) {
                        subtitleView.setVisibility(View.GONE);
                    }
                } else {
                    if (!text.equals(subtitleView.getText().toString())) {
                        subtitleView.setText(text);
                    }
                    if (subtitleView.getVisibility() != View.VISIBLE) {
                        subtitleView.setVisibility(View.VISIBLE);
                    }
                }
            }
            if (duration > 0) {
                int shown = pendingSeekMs >= 0 ? pendingSeekMs : position;
                timeView.setText(formatTime(shown) + " / " + formatTime(duration));
            }
            // 播放中每 5 秒保存一次进度，杀进程/崩溃也不丢
            long now = System.currentTimeMillis();
            if (player.isPlaying() && now - lastPositionSaveMs > 5000) {
                lastPositionSaveMs = now;
                savePosition();
            }
        } catch (Exception ignored) {
        }
    }

    private void savePosition() {
        if (!prepared || player == null) return;
        try {
            int position = player.getCurrentPosition();
            int duration = player.getDuration();
            // 跳转还没完成：保存目标位置，别被旧位置覆盖
            if (pendingSeekMs > 1000
                    && Math.abs(position - pendingSeekMs) > 5000) {
                AuthStore.savePosition(this, fileId, pendingSeekMs);
                return;
            }
            // 恢复跳转还没完成就退出：保存目标位置，别被 0 覆盖
            if (pendingResumeMs > 0 && position < pendingResumeMs - 5000) {
                AuthStore.savePosition(this, fileId, pendingResumeMs);
                return;
            }
            if (position <= 1000) return;
            if (duration > 0 && position > duration - 5000) {
                AuthStore.clearPosition(this, fileId);
            } else {
                AuthStore.savePosition(this, fileId, position);
            }
        } catch (Exception ignored) {
        }
    }

    private void adjustAspectRatio() {
        if (player == null) return;
        int videoW = player.getVideoWidth();
        int videoH = player.getVideoHeight();
        if (videoW <= 0 || videoH <= 0) return;
        // 直接用容器当前尺寸算（布局变化监听保证旋转后会再调用），
        // 不 post 延后，避免读到旋转前的旧尺寸。
        int containerW = videoContainer.getWidth();
        int containerH = videoContainer.getHeight();
        if (containerW <= 0 || containerH <= 0) return;
        float videoRatio = (float) videoW / videoH;
        float containerRatio = (float) containerW / containerH;
        boolean landscape = containerW > containerH;
        int w;
        int h;
        if (landscape && fillScreen) {
            // 铺满：等比放大到盖住整个屏幕，超出部分居中裁切，不拉伸变形
            if (videoRatio > containerRatio) {
                h = containerH;
                w = (int) (containerH * videoRatio);
            } else {
                w = containerW;
                h = (int) (containerW / videoRatio);
            }
        } else {
            // 完整：等比缩放进屏幕，比例不一致处留黑边
            if (videoRatio > containerRatio) {
                w = containerW;
                h = (int) (containerW / videoRatio);
            } else {
                h = containerH;
                w = (int) (containerH * videoRatio);
            }
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.CENTER);
        textureView.setLayoutParams(lp);
    }

    /** 横屏隐藏状态栏/导航栏，画面真正占满；竖屏恢复。 */
    private void updateImmersive() {
        int orientation = getResources().getConfiguration().orientation;
        View decor = getWindow().getDecorView();
        if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateImmersive();
        // 布局完成后再算一次，容器尺寸变化监听也会兜底
        videoContainer.post(this::adjustAspectRatio);
    }

    private void setControlsVisible(boolean visible) {
        controlsVisible = visible;
        if (visible) {
            topBar.setVisibility(View.VISIBLE);
            controlsBar.setVisibility(View.VISIBLE);
            topBar.setAlpha(0f);
            topBar.setTranslationY(-dp(16));
            topBar.animate().alpha(1f).translationY(0f).setDuration(220).start();
            controlsBar.setAlpha(0f);
            controlsBar.setTranslationY(dp(16));
            controlsBar.animate().alpha(1f).translationY(0f)
                    .setDuration(220).start();
        } else {
            topBar.animate().alpha(0f).translationY(-dp(16)).setDuration(180)
                    .withEndAction(() -> {
                        if (!controlsVisible) topBar.setVisibility(View.GONE);
                    }).start();
            controlsBar.animate().alpha(0f).translationY(dp(16)).setDuration(180)
                    .withEndAction(() -> {
                        if (!controlsVisible) {
                            controlsBar.setVisibility(View.GONE);
                        }
                    }).start();
        }
    }

    private void scheduleHideControls() {
        handler.removeCallbacks(hideControlsRunnable);
        handler.postDelayed(hideControlsRunnable, 3500);
    }

    private void showHint(String text, boolean sticky) {
        boolean wasVisible = centerHint.getVisibility() == View.VISIBLE;
        centerHint.setText(text);
        centerHint.setVisibility(View.VISIBLE);
        if (!wasVisible) {
            centerHint.setAlpha(0f);
            centerHint.setScaleX(0.92f);
            centerHint.setScaleY(0.92f);
            centerHint.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(180).start();
        }
        if (!sticky) {
            handler.postDelayed(this::hideHint, 900);
        }
    }

    private void hideHint() {
        if (centerHint.getVisibility() != View.VISIBLE) return;
        centerHint.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f)
                .setDuration(150)
                .withEndAction(() -> centerHint.setVisibility(View.GONE))
                .start();
    }

    // ---------------- 手势 ----------------
    private class GestureHandler implements View.OnTouchListener {
        private float downX;
        private float downY;
        private long downTime;
        private long lastTapTime = 0;
        private boolean dragging = false;
        private boolean longPressed = false;
        // 0 未定方向，1 横滑调进度，2 左侧竖滑调亮度，
        // 3 右侧竖滑调音量，4 中间竖滑无功能
        private int gestureMode = 0;
        private float startBrightness = 0.5f;
        private float startVolumeFraction = 0.5f;
        private int dragStartPosition = 0;
        private int dragTargetPosition = 0;
        private final Runnable longPressRunnable = () -> {
            longPressed = true;
            longPressSpeed = true;
            applySpeed();
            showHint("2.0x 倍速中，松手恢复", true);
        };

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getX();
                    downY = event.getY();
                    if (controlsVisible && controlsBar != null
                            && downY >= controlsBar.getTop() - dp(24)) {
                        return false;
                    }
                    if (controlsVisible && topBar != null
                            && downY <= topBar.getBottom() + dp(8)) {
                        return false;
                    }
                    downTime = System.currentTimeMillis();
                    dragging = false;
                    longPressed = false;
                    gestureMode = 0;
                    float currentBrightness =
                            getWindow().getAttributes().screenBrightness;
                    if (currentBrightness > 0) {
                        startBrightness = currentBrightness;
                    } else {
                        try {
                            int system = android.provider.Settings.System.getInt(
                                    getContentResolver(),
                                    android.provider.Settings.System
                                            .SCREEN_BRIGHTNESS);
                            startBrightness = Math.max(0.05f,
                                    Math.min(1f, system / 255f));
                        } catch (Exception e) {
                            startBrightness = 0.5f;
                        }
                    }
                    AudioManager audio = (AudioManager)
                            getSystemService(android.content.Context.AUDIO_SERVICE);
                    if (audio != null) {
                        int max = audio.getStreamMaxVolume(
                                AudioManager.STREAM_MUSIC);
                        startVolumeFraction = max > 0
                                ? (float) audio.getStreamVolume(
                                        AudioManager.STREAM_MUSIC) / max
                                : 0.5f;
                    }
                    if (prepared && player != null) {
                        dragStartPosition = player.getCurrentPosition();
                        dragTargetPosition = dragStartPosition;
                    }
                    handler.postDelayed(longPressRunnable, 450);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getX() - downX;
                    float dy = event.getY() - downY;
                    if (Math.abs(dx) > dp(10) || Math.abs(dy) > dp(10)) {
                        handler.removeCallbacks(longPressRunnable);
                    }
                    if (gestureMode == 0
                            && (Math.abs(dx) > dp(24) || Math.abs(dy) > dp(24))) {
                        handler.removeCallbacks(longPressRunnable);
                        if (Math.abs(dx) > Math.abs(dy) * 1.2) {
                            gestureMode = 1;
                            dragging = true;
                        } else if (Math.abs(dy) > Math.abs(dx) * 1.2) {
                            float third = v.getWidth() / 3f;
                            if (downX < third) {
                                gestureMode = 2;
                            } else if (downX > third * 2) {
                                gestureMode = 3;
                            } else {
                                gestureMode = 4;
                            }
                        }
                    }
                    if (gestureMode == 2) {
                        float fraction = clamp01(startBrightness
                                - dy / Math.max(1, v.getHeight()));
                        WindowManager.LayoutParams lp =
                                getWindow().getAttributes();
                        lp.screenBrightness = Math.max(0.01f, fraction);
                        getWindow().setAttributes(lp);
                        showHint("☀ 亮度 " + percentBar(fraction) + " "
                                + Math.round(fraction * 100) + "%", true);
                        return true;
                    }
                    if (gestureMode == 3) {
                        float fraction = clamp01(startVolumeFraction
                                - dy / Math.max(1, v.getHeight()));
                        AudioManager audioManager = (AudioManager)
                                getSystemService(android.content.Context.AUDIO_SERVICE);
                        if (audioManager != null) {
                            int max = audioManager.getStreamMaxVolume(
                                    AudioManager.STREAM_MUSIC);
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC,
                                    Math.round(fraction * max), 0);
                        }
                        showHint((fraction <= 0 ? "🔇 音量 " : "🔊 音量 ")
                                + percentBar(fraction) + " "
                                + Math.round(fraction * 100) + "%", true);
                        return true;
                    }
                    if (gestureMode == 4) {
                        return true;
                    }
                    if (dragging && prepared && player != null) {
                        int duration = player.getDuration();
                        // 横滑全屏宽度约等于 120 秒
                        float ratio = dx / Math.max(1, v.getWidth());
                        int offset = (int) (ratio * 120_000);
                        dragTargetPosition = clamp(dragStartPosition + offset, 0, duration);
                        int deltaSec = (dragTargetPosition - dragStartPosition) / 1000;
                        showHint((deltaSec >= 0 ? "+" : "") + deltaSec + "s  →  "
                                + formatTime(dragTargetPosition) + " / "
                                + formatTime(duration), true);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    handler.removeCallbacks(longPressRunnable);
                    if (longPressed) {
                        longPressSpeed = false;
                        applySpeed();
                        hideHint();
                        return true;
                    }
                    if (dragging) {
                        seekToTarget(dragTargetPosition);
                        return true;
                    }
                    if (gestureMode == 2) {
                        float brightness =
                                getWindow().getAttributes().screenBrightness;
                        if (brightness > 0) {
                            getSharedPreferences("yunplayer", MODE_PRIVATE)
                                    .edit()
                                    .putFloat("player_brightness", brightness)
                                    .apply();
                        }
                        handler.postDelayed(PlayerActivity.this::hideHint, 500);
                        return true;
                    }
                    if (gestureMode == 3 || gestureMode == 4) {
                        handler.postDelayed(PlayerActivity.this::hideHint, 500);
                        return true;
                    }
                    long now = System.currentTimeMillis();
                    if (now - downTime < 300) {
                        if (now - lastTapTime < 350) {
                            lastTapTime = 0;
                            togglePlay();
                        } else {
                            lastTapTime = now;
                            // 单击：切换控制栏（延迟确认不是双击）
                            handler.postDelayed(() -> {
                                if (lastTapTime == now) {
                                    setControlsVisible(!controlsVisible);
                                    if (controlsVisible) scheduleHideControls();
                                }
                            }, 360);
                        }
                    }
                    return true;
                }
                default:
                    return false;
            }
        }
    }

    private float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private String percentBar(float fraction) {
        int filled = Math.round(fraction * 10);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            sb.append(i < filled ? "▓" : "░");
        }
        return sb.toString();
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // ---------------- SurfaceTexture ----------------
    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        surfaceReady = true;
        if (!playAttempts.isEmpty() && player == null) {
            preparePlayer();
        } else if (player != null) {
            try {
                player.setSurface(new Surface(surface));
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        adjustAspectRatio();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        surfaceReady = false;
        savePosition();
        if (player != null) {
            try {
                player.setSurface(null);
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // 通知栏点回已在播的同一视频：什么都不做，别重开
        String fid = intent.getStringExtra("fileId");
        int target = intent.getIntExtra("startMs", -1);
        if (fid != null && fid.equals(fileId) && target > 0
                && prepared && player != null) {
            seekToTarget(target);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 后台播放回前台：画面由 onSurfaceTextureAvailable 重新挂上，
        // 这里只同步按钮与通知状态
        if (player != null && prepared) {
            playBtn.setText(player.isPlaying() ? "暂停" : "播放");
            if (bgPlayEnabled) syncBgNotification(player.isPlaying());
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        savePosition();
        if (bgPlayEnabled && player != null && prepared
                && player.isPlaying()) {
            // 后台播放开着：不暂停，只出声音（画面 Surface 销毁时已摘掉），
            // 前台服务+唤醒锁在开启/起播时已就位，这里再刷新一次通知
            syncBgNotification(true);
            return;
        }
        if (player != null && player.isPlaying()) {
            player.pause();
            playBtn.setText("播放");
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (BgPlayService.listener == bgListener) {
            BgPlayService.listener = null;
        }
        BgPlayService.stop(this);
        abandonAudioFocus();
        handler.removeCallbacks(progressTicker);
        handler.removeCallbacks(hideControlsRunnable);
        handler.removeCallbacks(resumeStartFallback);
        savePosition();
        if (player != null) {
            player.release();
            player = null;
        }
    }

    private Button barButton(String s) {
        Button b = new Button(this);
        Ui.bounce(b);
        b.setText(s);
        b.setTextSize(13);
        b.setSingleLine(true);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackground(Ui.rounded(Color.parseColor("#33FFFFFF"), 999, this));
        b.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(4);
        b.setLayoutParams(lp);
        Ui.pressEffect(b);
        return b;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    /**
     * 自绘进度条：灰色轨道 + 白色已缓存段 + 青色已播放段 + 圆点。
     * 点击直接跳到该位置，按住拖动实时预览时间、松手跳转。
     * （系统 SeekBar 在这台机器上点/拖都没反应，改成完全自己处理触摸。）
     */
    private class ProgressBarView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean scrubbing = false;
        private float scrubFraction = 0f;

        ProgressBarView(android.content.Context context) {
            super(context);
            setClickable(true);
        }

        private float fractionForX(float x) {
            float pad = dp(10);
            float width = Math.max(1f, getWidth() - pad * 2);
            return Math.max(0f, Math.min(1f, (x - pad) / width));
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE:
                    scrubbing = true;
                    seekingByBar = true;
                    scrubFraction = fractionForX(event.getX());
                    handler.removeCallbacks(hideControlsRunnable);
                    if (prepared && player != null && player.getDuration() > 0) {
                        int target = (int) (player.getDuration() * scrubFraction);
                        timeView.setText(formatTime(target) + " / "
                                + formatTime(player.getDuration()));
                        showHint(formatTime(target), true);
                    }
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    scrubFraction = fractionForX(event.getX());
                    scrubbing = false;
                    seekingByBar = false;
                    if (prepared && player != null && player.getDuration() > 0) {
                        int target = (int) (player.getDuration() * scrubFraction);
                        seekToTarget(target);
                    }
                    scheduleHideControls();
                    invalidate();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    scrubbing = false;
                    seekingByBar = false;
                    hideHint();
                    scheduleHideControls();
                    invalidate();
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        private void hideHintDelayed() {
            handler.postDelayed(PlayerActivity.this::hideHint, 700);
        }

        private void savePositionSoon(int targetMs) {
            // 跳转后立刻把目标位置记为进度，马上退出也能恢复到这里
            if (targetMs > 1000) {
                AuthStore.savePosition(PlayerActivity.this, fileId, targetMs);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float pad = dp(10);
            float left = pad;
            float right = getWidth() - pad;
            float width = Math.max(1f, right - left);
            float centerY = getHeight() / 2f;
            float trackH = dp(6);

            // 轨道
            paint.setColor(Color.parseColor("#55FFFFFF"));
            canvas.drawRoundRect(left, centerY - trackH / 2, right,
                    centerY + trackH / 2, trackH / 2, trackH / 2, paint);

            // 白色段 = 已缓存到本地的部分（按字节区间占文件总长的比例）
            paint.setColor(Color.WHITE);
            if (bufferedPercent > 0) {
                float bufferedEndX = left + width * Math.min(bufferedPercent, 100) / 100f;
                canvas.drawRect(left, centerY - trackH / 2, bufferedEndX,
                        centerY + trackH / 2, paint);
            }
            boolean drewCache = false;
            try {
                VideoCache.Entry entry = VideoCache.entry(fileId, videoName, fileSize);
                long total = entry.total > 0 ? entry.total : fileSize;
                if (total > 0) {
                    for (long[] interval : entry.intervalsSnapshot()) {
                        float startX = left + width * interval[0] / total;
                        float endX = left + width * Math.min(interval[1], total) / total;
                        if (endX > startX) {
                            canvas.drawRect(startX, centerY - trackH / 2, endX,
                                    centerY + trackH / 2, paint);
                            drewCache = true;
                        }
                    }
                }
            } catch (Exception ignored) {
            }

            // 青色段 = 已播放
            float fraction = 0f;
            if (scrubbing) {
                fraction = scrubFraction;
            } else if (pendingSeekMs >= 0 && prepared && player != null
                    && player.getDuration() > 0) {
                fraction = (float) pendingSeekMs / player.getDuration();
            } else if (prepared && player != null) {
                try {
                    int duration = player.getDuration();
                    if (duration > 0) {
                        fraction = (float) player.getCurrentPosition() / duration;
                    }
                } catch (Exception ignored) {
                }
            }
            fraction = Math.max(0f, Math.min(1f, fraction));
            float playedX = left + width * fraction;
            paint.setColor(Ui.ACCENT);
            if (playedX > left) {
                canvas.drawRoundRect(left, centerY - trackH / 2, playedX,
                        centerY + trackH / 2, trackH / 2, trackH / 2, paint);
            }
            // 圆点
            paint.setColor(Color.WHITE);
            canvas.drawCircle(playedX, centerY, dp(scrubbing ? 9 : 7), paint);
            paint.setColor(Ui.ACCENT);
            canvas.drawCircle(playedX, centerY, dp(scrubbing ? 5 : 4), paint);
        }
    }

    static String formatTime(int ms) {
        int totalSec = Math.max(0, ms / 1000);
        int h = totalSec / 3600;
        int m = (totalSec % 3600) / 60;
        int s = totalSec % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%d:%02d", m, s);
    }
}
