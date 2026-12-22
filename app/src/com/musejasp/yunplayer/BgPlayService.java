package com.musejasp.yunplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * 视频后台播放前台服务：MediaPlayer 本体仍在 PlayerActivity，
 * 本服务只负责把进程提到前台优先级（退后台/息屏不被系统杀）、
 * 持有唤醒锁并定期续期、通知栏暂停/继续/停止控制。
 * 通知按钮通过静态 Listener 回调 PlayerActivity。
 */
public class BgPlayService extends Service {
    public static final String ACTION_START = "bgplay.start";
    public static final String ACTION_UPDATE = "bgplay.update";
    public static final String ACTION_TOGGLE = "bgplay.toggle";
    public static final String ACTION_STOP = "bgplay.stop";

    public interface Listener {
        void onToggle();
        void onStop();
    }

    public static volatile Listener listener;
    private static volatile BgPlayService instance;

    private static final int NOTIFICATION_ID = 2002;
    private static final long WAKE_LOCK_MS = 60L * 60 * 1000;
    private static final long RENEW_MS = 25L * 60 * 1000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private String title = "云盘影院";
    private String fileId;
    private String videoName;
    private long fileSize = -1;
    private boolean playing = true;

    private final Runnable renewWakeLock = new Runnable() {
        @Override
        public void run() {
            acquireWakeLock();
            main.postDelayed(this, RENEW_MS);
        }
    };

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    "bgplay", "视频后台播放",
                    NotificationManager.IMPORTANCE_LOW));
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "yunpan:bgplay");
            wakeLock.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_TOGGLE.equals(action)) {
            Listener l = listener;
            if (l != null) l.onToggle();
            return START_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            Listener l = listener;
            if (l != null) l.onStop();
            stopSelfClean();
            return START_NOT_STICKY;
        }
        if (intent != null) {
            String t = intent.getStringExtra("title");
            if (t != null && !t.isEmpty()) title = t;
            String fid = intent.getStringExtra("fileId");
            if (fid != null) fileId = fid;
            String vn = intent.getStringExtra("name");
            if (vn != null) videoName = vn;
            long fs = intent.getLongExtra("size", -1);
            if (fs > 0) fileSize = fs;
            playing = intent.getBooleanExtra("playing", playing);
        }
        acquireWakeLock();
        main.removeCallbacks(renewWakeLock);
        main.postDelayed(renewWakeLock, RENEW_MS);
        updateNotification();
        return START_STICKY;
    }

    private void acquireWakeLock() {
        if (wakeLock != null) {
            try {
                wakeLock.acquire(WAKE_LOCK_MS);
            } catch (Exception ignored) {
            }
        }
    }

    private void stopSelfClean() {
        if (instance == this) instance = null;
        main.removeCallbacks(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(true);
        stopSelf();
    }

    /**
     * 开启/刷新后台播放。服务已在运行时直接同进程更新通知，
     * 不再 startService——App 在后台时系统会拦启动调用，
     * 通知栏暂停/继续的状态同步不能靠它。首次开启必须在前台调用。
     */
    public static void startOrUpdate(Context ctx, String title,
                                     String fileId, String name, long size,
                                     boolean playing) {
        BgPlayService running = instance;
        if (running != null) {
            running.applyUpdate(title, fileId, name, size, playing);
            return;
        }
        Intent i = new Intent(ctx, BgPlayService.class)
                .setAction(ACTION_START);
        i.putExtra("title", title);
        i.putExtra("fileId", fileId);
        i.putExtra("name", name);
        i.putExtra("size", size);
        i.putExtra("playing", playing);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception ignored) {
            // 后台启动前台服务被系统拦时不崩，播放本身不受影响
        }
    }

    private void applyUpdate(String title, String fileId, String name,
                             long size, boolean playing) {
        if (title != null && !title.isEmpty()) this.title = title;
        if (fileId != null) this.fileId = fileId;
        if (name != null) this.videoName = name;
        if (size > 0) this.fileSize = size;
        this.playing = playing;
        acquireWakeLock();
        main.removeCallbacks(renewWakeLock);
        main.postDelayed(renewWakeLock, RENEW_MS);
        updateNotification();
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, BgPlayService.class));
        } catch (Exception ignored) {
        }
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, BgPlayService.class).setAction(action);
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private void updateNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "bgplay")
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(playing ? "后台播放中（只听声音）" : "已暂停")
                .setOngoing(playing)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (fileId != null) {
            Intent open = new Intent(this, PlayerActivity.class);
            open.putExtra("fileId", fileId);
            open.putExtra("name", videoName);
            open.putExtra("size", fileSize);
            open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            b.setContentIntent(PendingIntent.getActivity(this, 10, open,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE));
        }
        b.addAction(new Notification.Action.Builder(null,
                playing ? "暂停" : "继续",
                actionIntent(ACTION_TOGGLE, 11)).build());
        b.addAction(new Notification.Action.Builder(null, "停止",
                actionIntent(ACTION_STOP, 12)).build());
        try {
            startForeground(NOTIFICATION_ID, b.build());
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        main.removeCallbacks(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }
}
