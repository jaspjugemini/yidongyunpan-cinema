package com.musejasp.yunplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 后台生成 AI 字幕：前台服务 + 队列。可以一边看其他视频一边生成，
 * 也可以切到别的 App；进度和结果走通知栏，通知里可取消当前任务。
 */
public class SubtitleService extends Service {
    private static final String CHANNEL_ID = "ai_subtitle";
    private static final int NOTIFY_ID = 4201;
    public static final String ACTION_CANCEL =
            "com.musejasp.yunplayer.SUBTITLE_CANCEL";

    private static final LinkedBlockingQueue<YunClient.Video> QUEUE =
            new LinkedBlockingQueue<>();
    private static final Set<String> QUEUED_IDS = ConcurrentHashMap.newKeySet();
    private static volatile String runningId;
    private static volatile boolean cancelCurrent;
    private static volatile boolean workerAlive;
    /**
     * 入队、取消、worker 启停共用一把锁。否则 worker 刚跑空收尾时
     * 新排的一集可能既不起新 worker、又被旧 worker 的 stopSelf 带走，
     * 滞留在队列里直到下次入队。
     */
    private static final Object LOCK = new Object();
    private static int lastStartId;

    /** 入队。已在队列/正在生成返回 false。 */
    public static boolean isActive(String fileId) {
        return fileId != null && (fileId.equals(runningId)
                || QUEUED_IDS.contains(fileId));
    }

    public static boolean enqueue(Context ctx, YunClient.Video video) {
        // 边看边译正在生成同一视频时不重复入队整集任务
        if (LiveSubtitle.isRunning(video.fileId)) return false;
        synchronized (LOCK) {
            if (video.fileId.equals(runningId)
                    || !QUEUED_IDS.add(video.fileId)) {
                return false;
            }
            QUEUE.offer(video);
        }
        Intent intent = new Intent(ctx, SubtitleService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent);
        else ctx.startService(intent);
        return true;
    }

    public static int pendingCount() {
        return QUEUE.size() + (runningId != null ? 1 : 0);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        synchronized (LOCK) {
            lastStartId = startId;
            createChannel();
            startForegroundCompat(buildNotification("AI 字幕后台生成中",
                    "准备中…", -1));
            if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
                cancelCurrent = true;
                QUEUE.clear();
                QUEUED_IDS.clear();
            }
            if (!workerAlive) {
                workerAlive = true;
                new Thread(this::runQueue, "ai-subtitle-worker").start();
            }
        }
        return START_NOT_STICKY;
    }

    /**
     * Android 15 起 dataSync 前台服务有累计时限，系统到点会回调这里
     * 并要求尽快 stopSelf（targetSdk 升到 35 后强制；先把收尾补上，
     * 免得整夜排很多集时被系统停掉却一声不吭）。编译 SDK 34 里
     * 还没有这个方法，所以不加 @Override，运行时系统照样会调到。
     */
    public void onTimeout(int startId, int fgsType) {
        synchronized (LOCK) {
            cancelCurrent = true;
            QUEUE.clear();
            QUEUED_IDS.clear();
        }
        notifyResult("AI 字幕生成",
                "系统限制了后台运行时间，队列已暂停。已完成识别的视频"
                        + "结果已保存，重新长按「生成 AI 字幕」会接着补翻。");
        stopForeground(true);
        stopSelf();
    }

    private void runQueue() {
        PowerManager.WakeLock wakeLock = null;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "yunplayer:ai-subtitle");
                // 非引用计数：每集无条件 acquire 即续期，
                // 不会因计数叠加导致 release 后仍被持有。
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(4L * 60 * 60 * 1000);
            }
            while (true) {
                YunClient.Video video;
                // 取任务与重置取消标记必须和「取消全部」互斥，
                // 否则取消恰好落在两者之间会被重置掉、任务照跑。
                synchronized (LOCK) {
                    video = QUEUE.poll();
                    if (video != null) {
                        QUEUED_IDS.remove(video.fileId);
                        runningId = video.fileId;
                        cancelCurrent = false;
                    }
                }
                if (video == null) break;
                // 排很多集时单次 4 小时唤醒锁可能在一集中间到期，
                // 每集开始无条件续满 4 小时（非引用计数，重复 acquire 只是续期）。
                if (wakeLock != null) {
                    wakeLock.acquire(4L * 60 * 60 * 1000);
                }
                process(video);
                runningId = null;
            }
        } finally {
            int stopId;
            synchronized (LOCK) {
                if (!QUEUE.isEmpty()) {
                    // 收尾瞬间新排进来的任务：接着跑，别把它晾在队列里。
                    new Thread(this::runQueue, "ai-subtitle-worker").start();
                    if (wakeLock != null && wakeLock.isHeld()) {
                        wakeLock.release();
                    }
                    return;
                }
                workerAlive = false;
                runningId = null;
                stopId = lastStartId;
                // 与 onStartCommand 的 startForeground 同锁，
                // 避免旧 worker 把新 worker 的前台通知摘掉。
                stopForeground(true);
            }
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            // 只停自己这一代 start；之后新入队的 start 不受影响。
            stopSelf(stopId);
        }
    }

    private void process(YunClient.Video video) {
        String name = video.name == null ? "视频" : video.name;
        try {
            String auth = AuthStore.loadAuthorization(this);
            if (auth == null) throw new Exception("云盘授权已失效，请重新登录");
            YunClient client = new YunClient(auth);
            String key = AuthStore.loadBailianKey(this);
            long[] lastNotify = {0};
            int count = AutoSubtitle.generate(this, client, video, key,
                    new AudioExport.Progress() {
                        @Override
                        public void onProgress(int percent, String message) {
                            long now = System.currentTimeMillis();
                            if (now - lastNotify[0] < 1000) return;
                            lastNotify[0] = now;
                            int waiting = QUEUE.size();
                            notifyProgress("AI 字幕生成中：" + name,
                                    message + (waiting > 0
                                            ? "（后面还排了 " + waiting + " 个）"
                                            : ""),
                                    percent);
                        }

                        @Override
                        public boolean isCancelled() {
                            return cancelCurrent;
                        }
                    });
            notifyResult(name, "AI 字幕已生成，共 " + count + " 条中文字幕");
        } catch (Exception e) {
            if (cancelCurrent) {
                notifyResult(name, "AI 字幕生成已取消");
            } else {
                notifyResult(name, "AI 字幕生成失败：" + e.getMessage());
            }
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                    "AI 字幕生成", NotificationManager.IMPORTANCE_LOW));
        }
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFY_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFY_ID, notification);
        }
    }

    private Notification buildNotification(String title, String text,
                                           int percent) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Intent cancel = new Intent(this, SubtitleService.class);
        cancel.setAction(ACTION_CANCEL);
        PendingIntent cancelPi = PendingIntent.getService(this, 1, cancel,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(percent >= 0)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "取消全部", cancelPi).build());
        if (percent >= 0) builder.setProgress(100, percent, false);
        return builder.build();
    }

    private void notifyProgress(String title, String text, int percent) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIFY_ID,
                buildNotification(title, text, percent));
    }

    private void notifyResult(String name, String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(name)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openPi)
                .setAutoCancel(true);
        nm.notify(NOTIFY_ID + 1 + (int) (System.currentTimeMillis() % 1000),
                builder.build());
    }
}
