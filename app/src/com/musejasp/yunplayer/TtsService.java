package com.musejasp.yunplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 网盘音频听书前台服务：直链流式播放+后台缓存，通知栏/锁屏控制，
 * 断点落盘。退出阅读器不中断。
 */
public class TtsService extends Service {
    public static final String ACTION_PAUSE = "tts.pause";
    public static final String ACTION_RESUME = "tts.resume";
    public static final String ACTION_TOGGLE = "tts.toggle";
    public static final String ACTION_NEXT = "tts.next";
    public static final String ACTION_NEXT_CHAPTER = "tts.next_chapter";
    public static final String ACTION_PREV = "tts.prev";
    public static final String ACTION_STOP = "tts.stop";
    public static final String ACTION_PACK_START = "tts.pack_start";
    public static final String ACTION_SEEK = "tts.seek";
    public static final String ACTION_REWIND = "tts.rewind";
    public static final String ACTION_FORWARD = "tts.forward";
    public static final String ACTION_APPLY_SPEED = "tts.apply_speed";

    public static volatile TtsService instance;

    /** 网盘音频播放状态回调。 */
    public interface PackListener {
        void onPackState(String bookKey, int index, boolean playing,
                         long posMs, long durMs, String status);
    }

    public static volatile PackListener packListener;

    public static java.io.File packBaseDir(Context ctx) {
        return new java.io.File(ctx.getFilesDir(), "audio-packs");
    }

    /** 网盘自动抓取的清单与章节缓存目录（与导入包分开存）。 */
    public static java.io.File cloudBaseDir(Context ctx) {
        return new java.io.File(ctx.getFilesDir(), "cloud-audio");
    }

    public static float speed(Context ctx) {
        float v = packPrefs(ctx).getFloat("tts_speed", 1.0f);
        return Math.max(0.5f, Math.min(2.0f, v));
    }

    public static void setSpeed(Context ctx, float speed) {
        packPrefs(ctx).edit().putFloat("tts_speed", speed).apply();
    }

    /** 章节清单：只认网盘自动抓取（本地导入已删除）。 */
    public static List<AudioPack.Chapter> unifiedChapters(
            Context ctx, String bookKey) {
        return CloudAudio.merge(
                new ArrayList<>(),
                CloudAudio.loadManifest(cloudBaseDir(ctx), bookKey),
                cloudBaseDir(ctx), bookKey);
    }

    // ---------- 听书进度（prefs，进备份；音频文件本身不进备份） ----------
    private static android.content.SharedPreferences packPrefs(Context ctx) {
        return ctx.getSharedPreferences("yunplayer", Context.MODE_PRIVATE);
    }

    public static java.util.Map<String, long[]> loadPackPos(
            Context ctx, String bookKey) {
        java.util.Map<String, long[]> map = new java.util.HashMap<>();
        String raw = packPrefs(ctx).getString("audio_pos_" + bookKey, "");
        if (raw != null) {
            for (String line : raw.split("\n")) {
                String[] parts = line.split("\\|", 3);
                if (parts.length == 3) {
                    try {
                        map.put(parts[0], new long[]{
                                Long.parseLong(parts[1]),
                                Long.parseLong(parts[2])});
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
        return map;
    }

    public static void savePackPos(Context ctx, String bookKey,
            String file, long posMs, long durMs) {
        java.util.Map<String, long[]> map = loadPackPos(ctx, bookKey);
        map.put(file, new long[]{Math.max(0, posMs), Math.max(0, durMs)});
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, long[]> e : map.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.getKey()).append('|').append(e.getValue()[0])
                    .append('|').append(e.getValue()[1]);
        }
        packPrefs(ctx).edit()
                .putString("audio_pos_" + bookKey, sb.toString())
                .putString("audio_last_" + bookKey, file)
                .apply();
        // 已听完的章重听并存下中间位置后，清掉「已听完」标记，
        // 否则下次打开被 done 短路、断点白存（播完时 pos=dur 不清）
        if (posMs > 1000 && (durMs <= 0 || posMs < durMs - 2000)) {
            java.util.Set<String> done = loadPackDone(ctx, bookKey);
            if (done.remove(file)) {
                StringBuilder dsb = new StringBuilder();
                for (String f : done) {
                    if (dsb.length() > 0) dsb.append('\n');
                    dsb.append(f);
                }
                packPrefs(ctx).edit()
                        .putString("audio_done_" + bookKey,
                                dsb.toString())
                        .apply();
            }
        }
    }

    public static java.util.Set<String> loadPackDone(
            Context ctx, String bookKey) {
        java.util.Set<String> set = new java.util.HashSet<>();
        String raw = packPrefs(ctx).getString("audio_done_" + bookKey, "");
        if (raw != null) {
            for (String line : raw.split("\n")) {
                if (!line.isEmpty()) set.add(line);
            }
        }
        return set;
    }

    public static void markPackDone(Context ctx, String bookKey,
            String file) {
        java.util.Set<String> set = loadPackDone(ctx, bookKey);
        if (set.add(file)) {
            StringBuilder sb = new StringBuilder();
            for (String f : set) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(f);
            }
            packPrefs(ctx).edit()
                    .putString("audio_done_" + bookKey, sb.toString())
                    .apply();
        }
    }

    public static String lastPackChapter(Context ctx, String bookKey) {
        return packPrefs(ctx).getString("audio_last_" + bookKey, null);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    private MediaSession session;
    private PowerManager.WakeLock wakeLock;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean resumeOnFocusGain = false;
    /** 用户（或拔耳机/丢焦点）暂停中：此时点上一段/下一段/
     *  上一章/下一章只换位置、保持暂停，不直接出声。
     *  审核拦截/失败不是暂停态，点下一段照旧直接播跳过。 */
    private boolean userPaused = false;
    private boolean noisyRegistered = false;
    /** 拔耳机/断蓝牙：系统广播，立即暂停且不自动续播。 */
    private final BroadcastReceiver noisyReceiver =
            new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (AudioManager.ACTION_AUDIO_BECOMING_NOISY
                            .equals(intent.getAction()) && playing) {
                        pause();
                    }
                }
            };

    private final Runnable renewWakeLock = new Runnable() {
        @Override
        public void run() {
            if (playing || preparing) {
                acquireWakeLock();
                main.postDelayed(this, 25L * 60 * 1000);
            }
        }
    };

    // 网盘音频播放状态（packMode 恒 true，保留字段少改播放逻辑）
    private boolean packMode = true;
    private String packBookKey;
    private String packTitle = "";
    private List<AudioPack.Chapter> packChapters = new ArrayList<>();
    private int packIndex = 0;
    private long packDurationMs = 0;
    private boolean packPrepared = false;
    private long pendingSeekMs = -1;
    private volatile boolean packStopped = false;
    private Runnable packPrepareTimeout;
    // 网盘章：直链获取与后台缓存分开线程，缓存不堵起播
    private final ExecutorService cloudFetchPool =
            Executors.newSingleThreadExecutor();
    private final ExecutorService cloudDownloadPool =
            Executors.newSingleThreadExecutor();
    private final java.util.Set<String> cloudQueued =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile String lastCloudCacheError = "";
    private int packTickCount = 0;
    private final Runnable packTick = new Runnable() {
        @Override public void run() {
            if (!packMode || !playing || player == null) return;
            packTickCount++;
            if (packTickCount % 5 == 0) {
                savePackProgress();
                updatePackNotification();
            }
            notifyPack();
            main.postDelayed(this, 1000);
        }
    };

    private boolean playing = false;
    private boolean preparing = false;
    private String status = "";
    private volatile int generation = 0;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    "tts", "网盘听书", NotificationManager.IMPORTANCE_LOW));
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yunpan:tts");
            wakeLock.setReferenceCounted(false);
        }
        session = new MediaSession(this, "yunpan-tts");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resume(); }
            @Override public void onPause() { pause(); }
            @Override public void onStop() { stopAll(); }
            @Override public void onSkipToNext() { jump(1); }
            @Override public void onSkipToPrevious() { jump(-1); }
            @Override public void onSeekTo(long pos) {
                if (packMode) seekPack(pos);
            }
            @Override public void onRewind() { seekPackBy(-5000); }
            @Override public void onFastForward() { seekPackBy(5000); }
        });
        session.setActive(true);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        try {
            registerReceiver(noisyReceiver, new IntentFilter(
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            noisyRegistered = true;
        } catch (Exception ignored) {
        }
    }

    private void acquireWakeLock() {
        if (wakeLock != null) {
            try {
                wakeLock.acquire(60L * 60 * 1000);
            } catch (Exception ignored) {
            }
        }
        main.removeCallbacks(renewWakeLock);
        main.postDelayed(renewWakeLock, 25L * 60 * 1000);
    }

    private void requestAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    focusRequest = new AudioFocusRequest.Builder(
                            AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(
                                            AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build())
                            .setOnAudioFocusChangeListener(
                                    this::onAudioFocusChange, main)
                            .build();
                }
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(this::onAudioFocusChange,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(this::onAudioFocusChange);
            }
        } catch (Exception ignored) {
        }
    }

    private void onAudioFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnFocusGain = false;
            if (playing) {
                userPaused = true;
                pauseInternal();
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (playing) {
                resumeOnFocusGain = true;
                userPaused = true;
                pauseInternal();
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (player != null) {
                try { player.setVolume(0.2f, 0.2f); } catch (Exception ignored) { }
            }
        } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (player != null) {
                try { player.setVolume(1f, 1f); } catch (Exception ignored) { }
            }
            if (resumeOnFocusGain) {
                resumeOnFocusGain = false;
                resume();
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return START_STICKY;
        switch (action) {
            case ACTION_PAUSE: pause(); break;
            case ACTION_RESUME: resume(); break;
            case ACTION_TOGGLE: if (playing) pause(); else resume(); break;
            case ACTION_NEXT: jump(1); break;
            case ACTION_NEXT_CHAPTER: nextChapter(); break;
            case ACTION_PREV: jump(-1); break;
            case ACTION_STOP: stopAll(); break;
            case ACTION_PACK_START:
                startPackFrom(intent.getStringExtra("bookKey"),
                        intent.getStringExtra("title"),
                        intent.getIntExtra("index", 0),
                        intent.getLongExtra("posMs", 0));
                break;
            case ACTION_SEEK:
                seekPack(intent.getLongExtra("posMs", 0));
                break;
            case ACTION_REWIND: seekPackBy(-5000); break;
            case ACTION_FORWARD: seekPackBy(5000); break;
            case ACTION_APPLY_SPEED:
                applySpeedToPlayer();
                break;
            default: break;
        }
        return START_STICKY;
    }



    public static void startPack(Context ctx, String bookKey,
            String title, int index, long posMs) {
        Intent i = new Intent(ctx, TtsService.class)
                .setAction(ACTION_PACK_START);
        i.putExtra("bookKey", bookKey);
        i.putExtra("title", title);
        i.putExtra("index", index);
        i.putExtra("posMs", posMs);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void seekPackTo(Context ctx, long posMs) {
        Intent i = new Intent(ctx, TtsService.class)
                .setAction(ACTION_SEEK);
        i.putExtra("posMs", posMs);
        ctx.startService(i);
    }

    /** 导入新包后刷新已加载的章节列表，不打断正在播的章节。 */
    public static void refreshPackIfLoaded(String bookKey) {
        TtsService svc = instance;
        if (svc != null) {
            svc.main.post(() -> svc.reloadPackChapters(bookKey));
        }
    }

    public static void command(Context ctx, String action) {
        Intent i = new Intent(ctx, TtsService.class).setAction(action);
        ctx.startService(i);
    }









    private void jump(int delta) { packJump(delta); }


    private void nextChapter() { packJump(1); }

    /** 手动暂停（按钮/通知/拔耳机）：清掉焦点恢复自动续播，
     *  之后音频焦点回来也不能自己出声。 */
    private void pause() {
        resumeOnFocusGain = false;
        userPaused = true;
        pauseInternal();
    }

    private void pauseInternal() {
        savePackProgress();
        playing = false;
        main.removeCallbacks(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (player != null) {
            try {
                if (player.isPlaying()) player.pause();
            } catch (Exception ignored) {
                // 网盘流式还在准备中：playing 标记已置 false，
                // 备好后不会自动出声，不用硬 pause
            }
        }
        status = "已暂停";
        notifyPack();
        updatePackNotification();
    }


    private void resume() {
        userPaused = false;
        resumePack();
    }

    private void stopAll() {
        packStopped = true;
        userPaused = false;
        resumeOnFocusGain = false;
        savePackProgress();
        main.removeCallbacks(packTick);
        generation++;
        playing = false;
        preparing = false;
        status = "已停止";
        releasePlayer();
        main.removeCallbacks(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        abandonAudioFocus();
        notifyPack();
        removeNotificationCard();
        stopSelf();
    }

    /** 失败/播完时释放唤醒锁与音频焦点，不白耗电、不占焦点。 */
    private void releaseWakeAndFocus() {
        main.removeCallbacks(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        abandonAudioFocus();
    }

    /** 全部播完：撤卡后停服务并把媒体会话置为 stopped，
     *  锁屏/弹窗不再残留「正在听」假状态。 */
    private void finishService() {
        releaseWakeAndFocus();
        if (session != null) {
            session.setPlaybackState(new PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, 0, 0f)
                    .build());
        }
        removeNotificationCard();
        stopSelf();
    }

    private void removeNotificationCard() {
        try { stopForeground(true); } catch (Exception ignored) { }
        NotificationManager nm =
                getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(2001);
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) { }
            player.release();
            player = null;
        }
    }


    public boolean isPlaying() { return playing; }
    public String currentStatus() { return status; }



    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, TtsService.class).setAction(action);
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }



    /** 媒体通知卡片基础样式：下拉通知栏/锁屏可直接操控。 */
    private Notification.Builder mediaNotification(String title,
                                                   String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "tts")
                : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 100, open, PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        b.setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(contentIntent)
                // 播放中 ongoing 防误划；暂停后可划掉（与百炼卡一致）
                .setOngoing(playing)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        return b;
    }


    // ---------------- 网盘音频播放 ----------------
    public boolean isPackMode() { return packMode; }
    public String packBookKey() { return packBookKey; }
    public int packIndex() { return packIndex; }
    public long packDurationMs() { return packDurationMs; }
    public long packPositionMs() {
        if (packMode && player != null && packPrepared) {
            try { return player.getCurrentPosition(); }
            catch (Exception ignored) { }
        }
        if (packMode && pendingSeekMs >= 0) return pendingSeekMs;
        return 0;
    }

    private void startPackFrom(String bookKey, String title,
            int index, long posMs) {
        generation++;
        savePackProgress();
        releasePlayer();
        preparing = false;
        packMode = true;
        packStopped = false;
        packBookKey = bookKey;
        packTitle = title == null ? "" : title;
        packChapters = unifiedChapters(this, bookKey);
        if (packChapters.isEmpty()) {
            playing = false;
            status = "这本书在网盘里还没有音频";
            updatePackNotification();
            notifyPack();
            stopForeground(true);
            stopSelf();
            return;
        }
        packIndex = Math.max(0,
                Math.min(index, packChapters.size() - 1));
        userPaused = false;
        playPackChapter(posMs);
    }

    private long savedPackPos(String file) {
        if (loadPackDone(this, packBookKey).contains(file)) return 0;
        long[] pos = loadPackPos(this, packBookKey).get(file);
        return pos == null ? 0 : pos[0];
    }

    private void playPackChapter(long posMs) {
        playPackChapter(posMs, true);
    }

    /** 本地可直接播的文件：大小对得上的网盘缓存。 */
    private java.io.File usableLocalFile(AudioPack.Chapter ch) {
        java.io.File f = ch.localFile;
        if (f == null) return null;
        if (!f.isFile() || f.length() == 0) return null;
        if (ch.cloudCached && ch.cloudSize > 0
                && f.length() != ch.cloudSize) {
            return null; // 缓存不完整/网盘已更新，走流式并重新缓存
        }
        return f;
    }

    /** autoplay=false 为暂停态换章：备好新章停在断点，
     *  点继续才出声，不抢焦点不持唤醒锁。 */
    private void playPackChapter(long posMs, boolean autoplay) {
        final int gen = ++generation;
        releasePlayer();
        main.removeCallbacks(packTick);
        if (packPrepareTimeout != null) {
            main.removeCallbacks(packPrepareTimeout);
            packPrepareTimeout = null;
        }
        AudioPack.Chapter ch = packChapters.get(packIndex);
        playing = autoplay;
        status = autoplay ? "播放中" : "已暂停";
        packDurationMs = 0;
        packPrepared = false;
        pendingSeekMs = -1;
        packTickCount = 0;
        if (autoplay) {
            acquireWakeLock();
            requestAudioFocus();
        }
        java.io.File local = usableLocalFile(ch);
        if (local != null) {
            updatePackNotification();
            notifyPack();
            playPackFile(local, ch, posMs, gen);
        } else if (ch.cloudFileId != null && !ch.cloudFileId.isEmpty()) {
            // 网盘章：直链流式先播，不等整章下完；后台限速缓存本章
            status = "正在连接网盘音频…";
            updatePackNotification();
            notifyPack();
            enqueueCloudCache(packIndex);
            fetchAndPlayStream(ch, posMs, gen, false,
                    new ArrayList<>());
        } else {
            failPackChapter(ch, "音频播放失败：" + ch.title
                    + "（网盘上没有这一章）");
            return;
        }
        // 下一章后台预缓存，播到时不用等
        enqueueCloudCache(packIndex + 1);
    }

    private interface PackErrorHandler {
        /** 返回 true 表示已处理（换直链重试等），不再走默认失败。 */
        boolean handle(int what, int extra);
    }

    private void playPackFile(java.io.File file, AudioPack.Chapter ch,
            long posMs, int gen) {
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            player.setDataSource(file.getAbsolutePath());
            setupPackListeners(ch, posMs, gen, null);
            player.prepareAsync();
        } catch (Exception e) {
            failPackChapter(ch, "音频播放失败：" + ch.title + "（"
                    + e.getMessage() + "）");
        }
    }

    private YunClient cloudClient() throws Exception {
        String auth = AuthStore.loadAuthorization(this);
        if (auth == null) {
            throw new IllegalStateException(
                    "云盘授权已清除，请回视频页重新登录");
        }
        YunClient client = new YunClient(auth);
        if (client.refreshIfDue()) {
            AuthStore.saveAuthorization(this, client.getAuthorization());
        }
        return client;
    }

    /** 拿直链后流式播放；refreshed 表示直链已刷新重试过一轮。 */
    private void fetchAndPlayStream(AudioPack.Chapter ch, long posMs,
            int gen, boolean refreshed, List<String> errors) {
        cloudFetchPool.execute(() -> {
            if (gen != generation || packStopped) return;
            try {
                List<String> urls = cloudClient()
                        .downloadUrls(ch.cloudFileId);
                main.post(() -> {
                    if (gen != generation || !packMode || packStopped) {
                        return;
                    }
                    playPackStreamAttempt(ch, urls, 0, posMs, gen,
                            refreshed, errors);
                });
            } catch (Exception e) {
                String detail = "拿不到直链：" + e.getMessage();
                main.post(() -> {
                    if (gen != generation || !packMode || packStopped) {
                        return;
                    }
                    errors.add(detail);
                    failPackChapter(ch, "网盘音频失败：" + ch.title
                            + "（" + String.join("；", errors)
                            + "）点继续可重试");
                });
            }
        });
    }

    private void playPackStreamAttempt(AudioPack.Chapter ch,
            List<String> urls, int attempt, long posMs, int gen,
            boolean refreshed, List<String> errors) {
        if (gen != generation || !packMode || packStopped) return;
        if (attempt >= urls.size()) {
            releasePlayer();
            if (!refreshed) {
                // 直链可能过期：重新拿一轮再试，不静默失败
                status = "直链可能过期，正在重新获取…";
                updatePackNotification();
                notifyPack();
                fetchAndPlayStream(ch, posMs, gen, true, errors);
            } else {
                failPackChapter(ch, "网盘音频失败：" + ch.title
                        + "（" + String.join("；", errors)
                        + "）点继续可重试");
            }
            return;
        }
        releasePlayer();
        packPrepared = false;
        final String url = urls.get(attempt);
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            java.util.Map<String, String> headers =
                    new java.util.HashMap<>();
            headers.put("Referer", "https://yun.139.com/");
            headers.put("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                            + "AppleWebKit/537.36 Chrome/120 Safari/537.36");
            player.setDataSource(this, android.net.Uri.parse(url),
                    headers);
            final MediaPlayer attemptPlayer = player;
            setupPackListeners(ch, posMs, gen, (what, extra) -> {
                errors.add("直链 " + (attempt + 1) + "/" + urls.size()
                        + "（" + CloudAudio.hostOf(url)
                        + "）播放器错误 " + what + "/" + extra);
                playPackStreamAttempt(ch, urls, attempt + 1, posMs,
                        gen, refreshed, errors);
                return true;
            });
            player.setOnInfoListener((mp, what, extra) -> {
                if (gen != generation || !packMode) return true;
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    status = "网盘缓冲中…";
                    notifyPack();
                    updatePackNotification();
                } else if (what
                        == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    status = playing ? "播放中" : "已暂停";
                    notifyPack();
                    updatePackNotification();
                }
                return true;
            });
            // 流式 prepare 卡住不能无限等：30 秒没备好换下一条直链
            if (packPrepareTimeout != null) {
                main.removeCallbacks(packPrepareTimeout);
            }
            packPrepareTimeout = () -> {
                if (gen == generation && packMode && !packStopped
                        && !packPrepared && player == attemptPlayer) {
                    errors.add("直链 " + (attempt + 1) + "/"
                            + urls.size() + "（"
                            + CloudAudio.hostOf(url)
                            + "）30 秒没加载出来");
                    playPackStreamAttempt(ch, urls, attempt + 1, posMs,
                            gen, refreshed, errors);
                }
            };
            main.postDelayed(packPrepareTimeout, 30000);
            player.prepareAsync();
        } catch (Exception e) {
            errors.add("直链 " + (attempt + 1) + "/" + urls.size()
                    + "（" + CloudAudio.hostOf(url) + "）："
                    + e.getMessage());
            playPackStreamAttempt(ch, urls, attempt + 1, posMs, gen,
                    refreshed, errors);
        }
    }

    private void setupPackListeners(AudioPack.Chapter ch, long posMs,
            int gen, PackErrorHandler errorHandler) {
        player.setOnPreparedListener(mp -> {
            if (gen != generation || !packMode || packStopped) return;
            packPrepared = true;
            if (packPrepareTimeout != null) {
                main.removeCallbacks(packPrepareTimeout);
                packPrepareTimeout = null;
            }
            packDurationMs = mp.getDuration();
            long target = pendingSeekMs >= 0 ? pendingSeekMs : posMs;
            pendingSeekMs = -1;
            if (target > 1000 && target < packDurationMs - 1000) {
                mp.seekTo((int) target);
            }
            try {
                mp.setPlaybackParams(new PlaybackParams()
                        .setSpeed(speed(this)));
            } catch (Exception ignored) { }
            status = playing ? "播放中" : "已暂停";
            if (playing) {
                mp.start();
                main.removeCallbacks(packTick);
                main.postDelayed(packTick, 1000);
            }
            // 直接存目标位置：seek 是异步的，此刻读
            // getCurrentPosition 可能还是 0，会把断点覆盖没。
            savePackPos(this, packBookKey, ch.file,
                    Math.max(0, Math.min(target, packDurationMs)),
                    packDurationMs);
            notifyPack();
            updatePackNotification();
        });
        player.setOnCompletionListener(mp -> {
            if (gen != generation || !packMode || packStopped) return;
            main.removeCallbacks(packTick);
            markPackDone(this, packBookKey, ch.file);
            savePackPos(this, packBookKey, ch.file,
                    packDurationMs, packDurationMs);
            if (packIndex + 1 < packChapters.size()) {
                packIndex++;
                playPackChapter(savedPackPos(
                        packChapters.get(packIndex).file));
            } else {
                playing = false;
                status = "全部听完";
                releasePlayer();
                notifyPack();
                finishService();
            }
        });
        player.setOnErrorListener((mp, what, extra) -> {
            if (gen == generation && packMode && !packStopped) {
                if (packPrepareTimeout != null) {
                    main.removeCallbacks(packPrepareTimeout);
                    packPrepareTimeout = null;
                }
                if (errorHandler != null
                        && errorHandler.handle(what, extra)) {
                    return true;
                }
                failPackChapter(ch, "音频播放失败：" + ch.title
                        + "（文件可能损坏，可重新导入这一章）");
            }
            return true;
        });
    }

    /** 播放失败统一收尾：保留通知卡与断点，点继续走重建路径。 */
    private void failPackChapter(AudioPack.Chapter ch, String message) {
        playing = false;
        userPaused = false;
        status = message;
        main.removeCallbacks(packTick);
        // 释放坏播放器：之后点「继续」走重建路径，
        // 不在 Error 状态上 start() 崩溃
        releasePlayer();
        releaseWakeAndFocus();
        notifyPack();
        updatePackNotification();
    }

    /** 后台缓存一章网盘音频（限速，不抢流式播放带宽）。 */
    private void enqueueCloudCache(int index) {
        if (index < 0 || index >= packChapters.size()) return;
        AudioPack.Chapter ch = packChapters.get(index);
        if (ch.cloudFileId == null || ch.cloudFileId.isEmpty()) return;
        java.io.File dest = CloudAudio.cacheFile(
                cloudBaseDir(this), packBookKey, ch.file);
        if (CloudAudio.isCached(dest, ch.cloudSize)) return;
        if (!cloudQueued.add(ch.cloudFileId)) return;
        final String bookKey = packBookKey;
        final String fileId = ch.cloudFileId;
        cloudDownloadPool.execute(() -> {
            try {
                List<String> urls = cloudClient().downloadUrls(fileId);
                CloudAudio.download(urls, ch.cloudSize, dest,
                        1536L * 1024,
                        () -> packMode && !packStopped
                                && bookKey != null
                                && bookKey.equals(packBookKey)
                                && isCacheWanted(fileId));
                main.post(() -> {
                    if (!packMode || bookKey == null
                            || !bookKey.equals(packBookKey)) {
                        return;
                    }
                    for (AudioPack.Chapter c : packChapters) {
                        if (fileId.equals(c.cloudFileId)
                                && (c.localFile == null
                                        || c.cloudCached)) {
                            c.localFile = dest;
                            c.cloudCached = true;
                        }
                    }
                    // 通知界面刷新「已缓存」标记，不打断正在播的流
                    notifyPack();
                });
            } catch (CloudAudio.CancelledException ignored) {
                // 切书/停止/跳远了：.part 保留，下次接着下
            } catch (Exception e) {
                // 预缓存失败不打扰播放；播到这一章时流式+下载会重试，
                // 真失败会在那时把完整原因显示出来
                lastCloudCacheError = ch.title + "：" + e.getMessage();
            } finally {
                cloudQueued.remove(fileId);
            }
        });
    }

    /** 只缓存当前章和下一章：跳远了的旧预缓存停下，不占带宽。 */
    private boolean isCacheWanted(String fileId) {
        try {
            List<AudioPack.Chapter> chapters = packChapters;
            int index = packIndex;
            for (int i = index; i <= index + 1; i++) {
                if (i >= 0 && i < chapters.size()
                        && fileId.equals(chapters.get(i).cloudFileId)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public String lastCloudCacheError() {
        return lastCloudCacheError;
    }

    private void resumePack() {
        if (packChapters.isEmpty()) return;
        requestAudioFocus();
        acquireWakeLock();
        if (player != null && !packPrepared) {
            // 网盘流式还在连接/准备：只置播放标记，备好后
            // onPrepared 自动出声，不重建播放器丢 pendingSeek
            playing = true;
            status = "正在连接网盘音频…";
            notifyPack();
            updatePackNotification();
        } else if (player != null) {
            applySpeedToPlayer();
            try {
                player.start();
            } catch (Exception e) {
                // 上次播放失败/未准备好：重建播放器从断点播，
                // 不能让 IllegalStateException 把应用崩掉
                playPackChapter(savedPackPos(
                        packChapters.get(packIndex).file));
                return;
            }
            playing = true;
            status = "播放中";
            main.removeCallbacks(packTick);
            main.postDelayed(packTick, 1000);
            notifyPack();
            updatePackNotification();
        } else {
            playPackChapter(savedPackPos(
                    packChapters.get(packIndex).file));
        }
    }

    private void packJump(int delta) {
        if (packChapters.isEmpty()) return;
        savePackProgress();
        int target = packIndex + delta;
        if (target < 0) {
            target = 0;
        } else if (target >= packChapters.size()) {
            status = "已经是最后一章";
            notifyPack();
            updatePackNotification();
            return;
        }
        packIndex = target;
        if (userPaused && !playing) {
            playPackChapter(
                    savedPackPos(packChapters.get(packIndex).file),
                    false);
        } else {
            playPackChapter(
                    savedPackPos(packChapters.get(packIndex).file));
        }
    }

    /** ±5 秒目标位置钳制：不越章首，章末留 1 秒余量
     *  （暂停 seek 到正好章末时断点会失效、下次从头播）。 */
    static long seekTarget(long posMs, long deltaMs, long durMs) {
        long target = posMs + deltaMs;
        if (durMs > 1000) target = Math.min(target, durMs - 1000);
        else if (durMs > 0) target = Math.min(target, durMs);
        return Math.max(0, target);
    }

    /** 导入音频 ±5 秒：钳制在当前章内，暂停时也生效。 */
    private void seekPackBy(long deltaMs) {
        if (!packMode) return;
        long dur = packDurationMs;
        if (dur <= 0 && player != null) {
            try { dur = player.getDuration(); } catch (Exception ignored) { }
        }
        long base = packPositionMs();
        if (base <= 0 && pendingSeekMs >= 0) base = pendingSeekMs;
        if (base <= 0 && packIndex >= 0
                && packIndex < packChapters.size()) {
            base = savedPackPos(packChapters.get(packIndex).file);
        }
        seekPack(seekTarget(base, deltaMs, dur));
    }

    private void seekPack(long posMs) {
        if (!packMode) return;
        long target = Math.max(0, posMs);
        if (!packPrepared && packDurationMs <= 0 && target == 0) {
            // 还在连接、时长未知时 seek 到 0 多半是拖动条按
            // 时长 0 算出的假目标：不执行、不存断点，保住
            // 上次听到位置；真想回章首出声后再拖即可
            return;
        }
        if (packDurationMs > 1000) {
            target = Math.min(target, packDurationMs - 1000);
        } else if (packDurationMs > 0) {
            target = Math.min(target, packDurationMs);
        }
        if (player == null || !packPrepared) {
            // 还在连接网盘/准备中：先记目标，备好后跳过去，
            // 拖动不白拖、断点也按目标存
            pendingSeekMs = target;
        } else {
            try {
                player.seekTo((int) target);
            } catch (Exception ignored) { }
        }
        // 同上：存拖动目标，不读异步 seek 完成前的位置
        if (packIndex >= 0 && packIndex < packChapters.size()) {
            savePackPos(this, packBookKey,
                    packChapters.get(packIndex).file,
                    packDurationMs > 0
                            ? Math.min(target, packDurationMs) : target,
                    packDurationMs);
        }
        // seek 异步：先按目标位置刷新显示，稍后再校准一次，
        // 暂停状态下 ±5 秒的进度显示也不会停在旧位置
        PackListener l = packListener;
        if (l != null && packBookKey != null) {
            l.onPackState(packBookKey, packIndex, playing,
                    target, packDurationMs, status);
        }
        updatePackNotification();
        main.postDelayed(() -> {
            if (packMode) {
                notifyPack();
                updatePackNotification();
            }
        }, 350);
    }

    private void applySpeedToPlayer() {
        if (player != null) {
            try {
                player.setPlaybackParams(new PlaybackParams()
                        .setSpeed(speed(this)));
            } catch (Exception ignored) { }
        }
    }

    private void savePackProgress() {
        if (!packMode || packBookKey == null
                || packIndex < 0 || packIndex >= packChapters.size()) {
            return;
        }
        // 播放失败后播放器已释放、位置读回 0：不能把断点清零
        // （显式 seek/备播路径已单独存目标位置，不靠这里存 0）
        if (player == null) return;
        long pos = packPositionMs();
        if (pos <= 0) return;
        savePackPos(this, packBookKey,
                packChapters.get(packIndex).file, pos, packDurationMs);
    }

    private void reloadPackChapters(String bookKey) {
        if (!packMode || bookKey == null
                || !bookKey.equals(packBookKey)) return;
        AudioPack.Chapter current = packIndex >= 0
                && packIndex < packChapters.size()
                ? packChapters.get(packIndex) : null;
        packChapters = unifiedChapters(this, bookKey);
        if (current != null) {
            for (int i = 0; i < packChapters.size(); i++) {
                AudioPack.Chapter c = packChapters.get(i);
                if (c.file.equals(current.file)
                        || (current.seq > 0 && c.seq == current.seq)
                        || (current.cloudFileId != null
                                && current.cloudFileId
                                        .equals(c.cloudFileId))) {
                    packIndex = i;
                    break;
                }
            }
        }
        packIndex = Math.max(0,
                Math.min(packIndex, Math.max(0, packChapters.size() - 1)));
        notifyPack();
        updatePackNotification();
    }

    public String packChapterTitle() {
        if (packIndex < 0 || packIndex >= packChapters.size()) return "";
        return packChapters.get(packIndex).title;
    }

    private void notifyPack() {
        PackListener l = packListener;
        if (l != null && packBookKey != null) {
            l.onPackState(packBookKey, packIndex, playing,
                    packPositionMs(), packDurationMs, status);
        }
        if (session != null && packMode) {
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, packTitle)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                            packChapterTitle())
                    .putLong(MediaMetadata.METADATA_KEY_DURATION,
                            packDurationMs)
                    .build());
            session.setPlaybackState(new PlaybackState.Builder()
                    .setState(playing ? PlaybackState.STATE_PLAYING
                                    : PlaybackState.STATE_PAUSED,
                            packPositionMs(), speed(this))
                    .setActions(PlaybackState.ACTION_PLAY
                            | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_NEXT
                            | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackState.ACTION_SEEK_TO
                            | PlaybackState.ACTION_REWIND
                            | PlaybackState.ACTION_FAST_FORWARD
                            | PlaybackState.ACTION_STOP)
                    .build());
        }
    }

    private void updatePackNotification() {
        String text = packChapterTitle()
                + (packChapters.isEmpty() ? ""
                        : " · 第 " + (packIndex + 1) + "/"
                                + packChapters.size() + " 章")
                + (status.isEmpty() || "播放中".equals(status)
                        ? "" : " · " + status);
        Notification.Builder b = mediaNotification(
                packTitle.isEmpty() ? "听书" : packTitle, text);
        if (packDurationMs > 0) {
            b.setProgress((int) Math.min(Integer.MAX_VALUE,
                            packDurationMs),
                    (int) Math.min(Integer.MAX_VALUE,
                            packPositionMs()), false);
        }
        b.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_media_previous, "上一章",
                actionIntent(ACTION_PREV, 11)).build());
        b.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_media_rew, "-5秒",
                actionIntent(ACTION_REWIND, 15)).build());
        b.addAction(new Notification.Action.Builder(
                playing ? android.R.drawable.ic_media_pause
                        : android.R.drawable.ic_media_play,
                playing ? "暂停" : "继续",
                actionIntent(ACTION_TOGGLE, 12)).build());
        b.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_media_ff, "+5秒",
                actionIntent(ACTION_FORWARD, 16)).build());
        b.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_media_next, "下一章",
                actionIntent(ACTION_NEXT, 13)).build());
        b.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "停止",
                actionIntent(ACTION_STOP, 14)).build());
        b.setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(1, 2, 3));
        try {
            startForeground(2001, b.build());
        } catch (Exception ignored) { }
    }

    @Override
    public void onDestroy() {
        if (noisyRegistered) {
            try { unregisterReceiver(noisyReceiver); }
            catch (Exception ignored) { }
            noisyRegistered = false;
        }
        savePackProgress();
        main.removeCallbacks(packTick);
        generation++;
        main.removeCallbacks(renewWakeLock);
        abandonAudioFocus();
        releasePlayer();
        if (session != null) session.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        cloudFetchPool.shutdownNow();
        cloudDownloadPool.shutdownNow();
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
