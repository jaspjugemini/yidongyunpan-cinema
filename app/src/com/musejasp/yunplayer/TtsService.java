package com.musejasp.yunplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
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
 * 小说朗读前台服务：逐段合成（预合成下一段）逐段播放，通知栏/锁屏控制，
 * 章节读完自动下一章，断点（书/章/段）落盘。退出阅读器不中断。
 */
public class TtsService extends Service {
    public static final String ACTION_START = "tts.start";
    public static final String ACTION_PAUSE = "tts.pause";
    public static final String ACTION_RESUME = "tts.resume";
    public static final String ACTION_TOGGLE = "tts.toggle";
    public static final String ACTION_NEXT = "tts.next";
    public static final String ACTION_NEXT_CHAPTER = "tts.next_chapter";
    public static final String ACTION_PREV = "tts.prev";
    public static final String ACTION_STOP = "tts.stop";
    public static final String ACTION_JUMP_TO = "tts.jump_to";

    /** 由 NovelActivity 注入的当前书数据（进程内）。 */
    public static class BookData {
        public String bookKey;
        public String title;
        public List<String> chapterTitles = new ArrayList<>();
        public List<String> chapterTexts = new ArrayList<>();
    }

    public static volatile BookData bookData;
    public static volatile TtsService instance;

    public interface Listener {
        void onTtsState(String bookKey, int chapter, int segment,
                        boolean playing, String status);
    }

    public static volatile Listener listener;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService synthPool = Executors.newSingleThreadExecutor();
    // 预合成单独线程：跳段时主合成不排在预合成任务后面
    private final ExecutorService prefetchPool =
            Executors.newSingleThreadExecutor();
    private java.util.concurrent.Future<?> synthFuture;
    private java.util.concurrent.Future<?> prefetchFuture;
    private MediaPlayer player;
    private MediaSession session;
    private PowerManager.WakeLock wakeLock;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean resumeOnFocusGain = false;

    private final Runnable renewWakeLock = new Runnable() {
        @Override
        public void run() {
            if (playing || preparing) {
                acquireWakeLock();
                main.postDelayed(this, 25L * 60 * 1000);
            }
        }
    };

    private int chapter = 0;
    private int segment = 0;
    private List<String> segments = new ArrayList<>();
    private boolean playing = false;
    private boolean preparing = false;
    private String status = "";
    private int generation = 0;
    // 合成完成时正处于暂停、等继续时再播的段音频
    private File pendingFile;
    private int pendingGen = -1;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    "tts", "小说朗读", NotificationManager.IMPORTANCE_LOW));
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
        });
        session.setActive(true);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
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
            if (playing) pause();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (playing) {
                resumeOnFocusGain = true;
                pause();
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
            case ACTION_START: {
                int ch = intent.getIntExtra("chapter", 0);
                int seg = intent.getIntExtra("segment", 0);
                startFrom(ch, seg);
                break;
            }
            case ACTION_PAUSE: pause(); break;
            case ACTION_RESUME: resume(); break;
            case ACTION_TOGGLE: if (playing) pause(); else resume(); break;
            case ACTION_NEXT: jump(1); break;
            case ACTION_NEXT_CHAPTER: nextChapter(); break;
            case ACTION_PREV: jump(-1); break;
            case ACTION_STOP: stopAll(); break;
            case ACTION_JUMP_TO:
                startFrom(intent.getIntExtra("chapter", chapter),
                        intent.getIntExtra("segment", 0));
                break;
            default: break;
        }
        return START_STICKY;
    }

    public static void start(Context ctx, int chapter, int segment) {
        Intent i = new Intent(ctx, TtsService.class).setAction(ACTION_START);
        i.putExtra("chapter", chapter);
        i.putExtra("segment", segment);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void jumpTo(Context ctx, int chapter, int segment) {
        Intent i = new Intent(ctx, TtsService.class)
                .setAction(ACTION_JUMP_TO);
        i.putExtra("chapter", chapter);
        i.putExtra("segment", segment);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void command(Context ctx, String action) {
        Intent i = new Intent(ctx, TtsService.class).setAction(action);
        ctx.startService(i);
    }

    private void startFrom(int ch, int seg) {
        if (bookData == null || bookData.chapterTexts.isEmpty()) {
            // 可能由 startForegroundService 拉起（进程重启后点正文），
            // 必须先 startForeground 再停，否则系统抛
            // ForegroundServiceDidNotStartInTimeException 崩溃。
            updateNotification();
            stopForeground(true);
            stopSelf();
            return;
        }
        chapter = Math.max(0, Math.min(ch, bookData.chapterTexts.size() - 1));
        loadSegments();
        segment = Math.max(0, Math.min(seg, Math.max(0, segments.size() - 1)));
        playCurrent();
    }

    private void loadSegments() {
        segments = NovelTts.splitSegments(bookData.chapterTexts.get(chapter));
        if (segments.isEmpty()) segments.add("（本章无正文）");
    }

    private void playCurrent() {
        final int gen = ++generation;
        // 新任务使旧任务作废：排队中的直接取消，不堆积
        if (synthFuture != null) synthFuture.cancel(false);
        if (prefetchFuture != null) prefetchFuture.cancel(false);
        // 立即停掉上一段音频：跳段/切段合成期间不再继续读旧段，
        // 也避免暂停后恢复时把上一段重播一遍并跳过当前段。
        releasePlayer();
        pendingFile = null;
        pendingGen = -1;
        playing = true;
        preparing = true;
        status = "合成中…";
        saveBreakpoint();
        notifyUi();
        updateNotification();
        acquireWakeLock();
        requestAudioFocus();
        final int ch = chapter;
        final int seg = segment;
        final String text = segments.get(seg);
        File cached = NovelTts.cachedSegment(this, text);
        if (cached != null) {
            preparing = false;
            playFile(cached, gen);
            return;
        }
        final long synthStart = System.currentTimeMillis();
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (gen != generation || !preparing) return;
                long waited = (System.currentTimeMillis() - synthStart) / 1000;
                if (waited >= 180) {
                    generation++;
                    preparing = false;
                    playing = false;
                    status = "朗读失败：合成超时（已等待 " + waited
                            + " 秒）。请检查网络，或停止后重试。";
                    notifyUi();
                    updateNotification();
                    return;
                }
                if (waited >= 15) {
                    status = "云端合成中"
                            + "…已等待 " + waited + " 秒";
                    notifyUi();
                    updateNotification();
                }
                main.postDelayed(this, 10000);
            }
        }, 10000);
        synthFuture = synthPool.submit(() -> {
            if (gen != generation) return;
            try {
                File file = NovelTts.synthesize(this, text,
                        new NovelTts.Progress() {
                            @Override public void onProgress(int p, String m) {
                                main.post(() -> {
                                    if (gen == generation) {
                                        status = m;
                                        notifyUi();
                                        updateNotification();
                                    }
                                });
                            }
                            @Override public boolean isCancelled() {
                                return gen != generation;
                            }
                        });
                main.post(() -> {
                    if (gen != generation) return;
                    preparing = false;
                    if (!playing) {
                        // 合成期间用户点了暂停：存下这段，继续时播它，
                        // 而不是恢复上一段的播放器。
                        pendingFile = file;
                        pendingGen = gen;
                        status = "已暂停";
                        notifyUi();
                        try { stopForeground(true); }
                        catch (Exception ignored) { }
                        return;
                    }
                    playFile(file, gen);
                });
            } catch (NovelTts.BlockedException e) {
                main.post(() -> {
                    if (gen != generation) return;
                    preparing = false;
                    playing = false;
                    status = "百炼审核拦截了这一段，可点下一段跳过";
                    notifyUi();
                    updateNotification(true);
                });
            } catch (Throwable e) {
                // 异常也要显示出来而不是让服务直接崩掉。
                main.post(() -> {
                    if (gen != generation) return;
                    preparing = false;
                    playing = false;
                    status = "朗读失败：" + (e.getMessage() == null
                            ? e.getClass().getName() : e.getMessage());
                    notifyUi();
                    updateNotification();
                });
            }
        });
    }

    /** 当前段一开始播放就预合成下两段，段间无缝；代际变化即丢弃。 */
    private void prefetchNext(int ch, int seg, int gen) {
        if (prefetchFuture != null) prefetchFuture.cancel(false);
        final List<String> texts = new ArrayList<>();
        List<String> cur = segments;
        int ahead = 2;
        for (int i = seg + 1; i <= seg + ahead; i++) {
            if (i < cur.size()) {
                texts.add(cur.get(i));
            } else if (ch + 1 < bookData.chapterTexts.size()) {
                List<String> next = NovelTts.splitSegments(
                        bookData.chapterTexts.get(ch + 1));
                int idx = i - cur.size();
                if (idx < next.size()) texts.add(next.get(idx));
            }
        }
        if (texts.isEmpty()) return;
        prefetchFuture = prefetchPool.submit(() -> {
            for (String t : texts) {
                if (gen != generation) return;
                try {
                    NovelTts.synthesize(this, t,
                            new NovelTts.Progress() {
                                @Override public void onProgress(int p,
                                        String m) { }
                                @Override public boolean isCancelled() {
                                    return gen != generation;
                                }
                            });
                } catch (Exception ignored) {
                    // 预合成失败不影响当前段，轮到时再报
                }
            }
        });
    }

    private void playFile(File file, int gen) {
        releasePlayer();
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            player.setDataSource(file.getAbsolutePath());
            player.setOnPreparedListener(mp -> {
                if (gen != generation || !playing) return;
                try {
                    mp.setPlaybackParams(new PlaybackParams()
                            .setSpeed(NovelTts.speed(this)));
                } catch (Exception ignored) { }
                mp.start();
                playing = true;
                prefetchNext(chapter, segment, gen);
                status = "朗读中";
                notifyUi();
                updateNotification();
            });
            player.setOnCompletionListener(mp -> {
                if (gen != generation) return;
                advance();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                if (gen == generation) {
                    status = "播放失败，跳到下一段";
                    advance();
                }
                return true;
            });
            player.prepareAsync();
        } catch (Exception e) {
            status = "播放失败：" + e.getMessage();
            playing = false;
            notifyUi();
            updateNotification();
        }
    }

    private void advance() {
        if (segment + 1 < segments.size()) {
            segment++;
            playCurrent();
        } else if (chapter + 1 < bookData.chapterTexts.size()) {
            chapter++;
            loadSegments();
            segment = 0;
            playCurrent();
        } else {
            status = "全书朗读完毕";
            playing = false;
            releasePlayer();
            main.removeCallbacks(renewWakeLock);
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            abandonAudioFocus();
            saveBreakpoint();
            notifyUi();
            updateNotification();
        }
    }

    private void jump(int delta) {
        if (bookData == null) return;
        int target = segment + delta;
        if (target < 0) {
            if (chapter > 0) {
                chapter--;
                loadSegments();
                segment = segments.size() - 1;
            } else {
                segment = 0;
            }
        } else if (target >= segments.size()) {
            if (chapter + 1 < bookData.chapterTexts.size()) {
                chapter++;
                loadSegments();
                segment = 0;
            } else {
                segment = segments.size() - 1;
            }
        } else {
            segment = target;
        }
        playCurrent();
    }

    private void nextChapter() {
        if (bookData == null) return;
        if (chapter + 1 < bookData.chapterTexts.size()) {
            chapter++;
            loadSegments();
            segment = 0;
            playCurrent();
        } else {
            status = "已经是最后一章";
            notifyUi();
            updateNotification();
        }
    }

    private void pause() {
        playing = false;
        main.removeCallbacks(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (player != null && player.isPlaying()) player.pause();
        status = "已暂停";
        saveBreakpoint();
        notifyUi();
        // 暂停后撤掉通知栏/锁屏卡片，不一直挂着；
        // 继续播放时 updateNotification 会重新挂上。
        try { stopForeground(true); } catch (Exception ignored) { }
    }

    private void resume() {
        if (bookData == null) return;
        requestAudioFocus();
        acquireWakeLock();
        if (preparing) {
            playing = true;
            status = "合成中…";
            notifyUi();
            updateNotification();
        } else if (pendingFile != null && pendingGen == generation) {
            File file = pendingFile;
            int gen = pendingGen;
            pendingFile = null;
            pendingGen = -1;
            playing = true;
            playFile(file, gen);
        } else if (player != null) {
            try {
                player.setPlaybackParams(new PlaybackParams()
                        .setSpeed(NovelTts.speed(this)));
            } catch (Exception ignored) { }
            player.start();
            playing = true;
            status = "朗读中";
            notifyUi();
            updateNotification();
        } else {
            playCurrent();
        }
    }

    private void stopAll() {
        generation++;
        playing = false;
        preparing = false;
        pendingFile = null;
        pendingGen = -1;
        status = "已停止";
        saveBreakpoint();
        releasePlayer();
        main.removeCallbacks(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        abandonAudioFocus();
        notifyUi();
        stopForeground(true);
        stopSelf();
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) { }
            player.release();
            player = null;
        }
    }

    private void saveBreakpoint() {
        if (bookData == null) return;
        getSharedPreferences("yunplayer", MODE_PRIVATE).edit()
                .putString("tts_break_" + bookData.bookKey,
                        chapter + "|" + segment).apply();
    }

    public boolean isPlaying() { return playing; }
    public int currentChapter() { return chapter; }
    public int currentSegment() { return segment; }
    public String currentStatus() { return status; }

    private void notifyUi() {
        Listener l = listener;
        if (l != null && bookData != null) {
            l.onTtsState(bookData.bookKey, chapter, segment, playing, status);
        }
        if (session != null && bookData != null) {
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE,
                            bookData.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                            chapterTitle())
                    .build());
            session.setPlaybackState(new PlaybackState.Builder()
                    .setState(playing ? PlaybackState.STATE_PLAYING
                                    : PlaybackState.STATE_PAUSED,
                            0, NovelTts.speed(this))
                    .setActions(PlaybackState.ACTION_PLAY
                            | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_NEXT
                            | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackState.ACTION_STOP)
                    .build());
        }
    }

    private String chapterTitle() {
        if (bookData == null || chapter >= bookData.chapterTitles.size()) {
            return "";
        }
        return bookData.chapterTitles.get(chapter);
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, TtsService.class).setAction(action);
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private void updateNotification() { updateNotification(false); }

    private void updateNotification(boolean blocked) {
        String title = bookData == null ? "小说朗读" : bookData.title;
        String text = chapterTitle() + " · 第 " + (segment + 1) + "/"
                + segments.size() + " 段"
                + (status.isEmpty() ? "" : " · " + status);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "tts")
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(playing)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        b.addAction(new Notification.Action.Builder(null, "上一段",
                actionIntent(ACTION_PREV, 1)).build());
        b.addAction(new Notification.Action.Builder(null,
                playing ? "暂停" : "继续",
                actionIntent(ACTION_TOGGLE, 2)).build());
        b.addAction(new Notification.Action.Builder(null, "下一段",
                actionIntent(ACTION_NEXT, 3)).build());
        b.addAction(new Notification.Action.Builder(null, "下一章",
                actionIntent(ACTION_NEXT_CHAPTER, 6)).build());
        b.addAction(new Notification.Action.Builder(null, "停止",
                actionIntent(ACTION_STOP, 4)).build());
        try {
            startForeground(2001, b.build());
        } catch (Exception ignored) { }
    }

    @Override
    public void onDestroy() {
        generation++;
        main.removeCallbacks(renewWakeLock);
        abandonAudioFocus();
        releasePlayer();
        if (session != null) session.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        synthPool.shutdownNow();
        prefetchPool.shutdownNow();
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
