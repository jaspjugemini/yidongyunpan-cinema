package com.musejasp.yunplayer;

import android.content.Context;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 边看边翻译：打开视频后从当前播放位往前一段段生成中文字幕，
 * 生成一段显示一段，领先播放约 5 分钟就停下等。
 * 已生成区间落盘（覆盖文件），拖回去/重开直接复用不重复收费；
 * 拖到未生成处生成起点跟随，旧段任务丢弃不堆积。
 */
public class LiveSubtitle {
    static final long CHUNK_MS = 60_000;       // 每段 1 分钟
    static final long LEAD_TARGET_MS = 5 * 60_000; // 领先目标 5 分钟

    public interface Listener {
        /** text 为 null 表示隐藏状态条；error 非空时点状态条展开全文。 */
        void onStatus(String text, String error, boolean actionable);
    }

    private static final Set<String> RUNNING = ConcurrentHashMap.newKeySet();

    public static boolean isRunning(String fileId) {
        return fileId != null && RUNNING.contains(fileId);
    }

    private final Context ctx;
    private final YunClient.Video video;
    private final Listener listener;
    private volatile boolean stopped = false;
    private volatile long positionMs = 0;
    private volatile long durationMs = 0;
    private volatile boolean playing = true;
    private volatile float speed = 1f;
    private volatile int generation = 0;
    private volatile long inflightStart = -1;
    private volatile long inflightEnd = -1;
    /** 暂停后允许再生成几段就停（当前段不算，另加 1 段）。 */
    private volatile int pauseChunksLeft = 0;
    private volatile boolean actionRequested = false;
    private Thread thread;

    public LiveSubtitle(Context ctx, YunClient.Video video, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.video = video;
        this.listener = listener;
    }

    public void start(long startPositionMs, long durationMs) {
        positionMs = startPositionMs;
        this.durationMs = durationMs;
        if (!RUNNING.add(video.fileId)) return;
        thread = new Thread(this::run, "live-subtitle");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        stopped = true;
        generation++;
        RUNNING.remove(video.fileId);
        if (thread != null) thread.interrupt();
    }

    /** 播放器每 250ms 同步一次状态。 */
    public void update(long posMs, boolean isPlaying, float speed, long durMs) {
        positionMs = posMs;
        if (durMs > 0) durationMs = durMs;
        this.speed = speed;
        if (playing && !isPlaying) pauseChunksLeft = 1; // 暂停后再生成一段就停
        playing = isPlaying;
    }

    /** 拖动跳转：目标未覆盖且不在当前段内，丢弃旧任务起点跟随。 */
    public void onSeek(long targetMs) {
        positionMs = targetMs;
        long frontier = AutoSubtitle.frontierFrom(
                AutoSubtitle.loadCoverage(ctx, video.fileId), targetMs);
        boolean coveredAhead = frontier >= targetMs + CHUNK_MS;
        boolean inflightUseful = inflightStart >= 0
                && inflightEnd > targetMs
                && inflightStart < targetMs + LEAD_TARGET_MS;
        if (!coveredAhead && !inflightUseful) generation++;
    }

    /** 点状态条：下载模型 / 失败重试。 */
    public void requestAction() {
        actionRequested = true;
    }

    private void status(String text) {
        listener.onStatus(text, null, false);
    }

    private String fmt(long ms) {
        long s = Math.max(0, ms / 1000);
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private void run() {
        AutoSubtitle.Session session = null;
        try {
            // 手动导入的字幕（无识别缓存/覆盖记录）视为完整，不自动生成覆盖它
            if (Subtitles.has(ctx, video.fileId)
                    && !AutoSubtitle.hasCueCache(ctx, video.fileId)
                    && !AutoSubtitle.hasCoverage(ctx, video.fileId)) {
                listener.onStatus(null, null, false);
                return;
            }
            String auth = AuthStore.loadAuthorization(ctx);
            if (auth == null) {
                listener.onStatus("边看边译：云盘授权已失效，点此查看",
                        "云盘授权已失效，请返回重新登录后再打开视频。", true);
                return;
            }
            YunClient client = new YunClient(auth);
            String apiKey = AuthStore.loadBailianKey(ctx);

            while (!stopped) {
                // 整集后台队列在跑同一视频：不重复生成，等它完成
                if (SubtitleService.isActive(video.fileId)) {
                    status("字幕后台整集生成中…");
                    sleep(2000);
                    continue;
                }
                long pos = positionMs;
                long dur = durationMs > 0 ? durationMs : video.durationMs;
                List<long[]> coverage =
                        AutoSubtitle.loadCoverage(ctx, video.fileId);
                long frontier = AutoSubtitle.frontierFrom(coverage, pos);
                long generatedUntil = frontier >= 0 ? frontier : pos;
                if (dur > 0 && frontier >= dur - 3000) {
                    status("字幕已生成到片尾");
                    sleep(2000);
                    continue;
                }
                long lead = generatedUntil - pos;
                if (frontier >= 0 && lead >= LEAD_TARGET_MS) {
                    status("字幕已生成到 " + fmt(generatedUntil)
                            + "，领先 " + Math.max(1, lead / 60000) + " 分钟");
                    sleep(1000);
                    continue;
                }
                if (!playing && pauseChunksLeft <= 0) {
                    status("字幕已生成到 " + fmt(generatedUntil)
                            + "（暂停中，播放后继续生成）");
                    sleep(1000);
                    continue;
                }
                // 模型未下载：不擅自下 229MB，点状态条确认后才下
                if (!AutoSubtitle.modelReady(ctx)) {
                    if (!actionRequested) {
                        listener.onStatus("边看边译：需下载识别模型（约229MB），点此下载",
                                null, true);
                        sleep(1000);
                        continue;
                    }
                    actionRequested = false;
                    try {
                        AutoSubtitle.ensureModel(ctx,
                                new AudioExport.Progress() {
                                    @Override public void onProgress(
                                            int p, String m) {
                                        status("边看边译：" + m);
                                    }
                                    @Override public boolean isCancelled() {
                                        return stopped;
                                    }
                                });
                    } catch (Exception e) {
                        // 下载失败别让线程退出：退出后状态条的「重试」
                        // 点了没人响应，只能退出视频重进。用户已确认
                        // 过下载，重试直接再下，不用再点一次提示。
                        waitRetry(e);
                        if (!stopped) actionRequested = true;
                        continue;
                    }
                }
                if (session == null) {
                    status("边看边译：加载识别模型…");
                    try {
                        session = new AutoSubtitle.Session(ctx);
                    } catch (Exception e) {
                        waitRetry(e);
                        continue;
                    }
                }
                long chunkStart = frontier >= 0 ? frontier
                        : Math.max(0, pos - 2000);
                long chunkEnd = chunkStart + CHUNK_MS;
                if (dur > 0) chunkEnd = Math.min(chunkEnd, dur);
                if (chunkEnd - chunkStart < 1000) {
                    sleep(1000);
                    continue;
                }
                int gen = generation;
                inflightStart = chunkStart;
                inflightEnd = chunkEnd;
                String speedNote = speed > 1.01f && lead < 2 * 60_000
                        ? "（倍速消耗领先，追赶中）" : "";
                status("边看边译：生成到 " + fmt(chunkEnd) + speedNote
                        + (apiKey == null || apiKey.trim().isEmpty()
                                ? "（未填百炼密钥，显示原文）" : ""));
                try {
                    List<AutoSubtitle.Cue> cues = session.recognizeRange(
                            client, video, chunkStart, chunkEnd,
                            () -> stopped || gen != generation);
                    if (stopped || gen != generation) continue; // 旧段丢弃
                    if (apiKey != null && !apiKey.trim().isEmpty()
                            && !cues.isEmpty()) {
                        AutoSubtitle.translate(cues, apiKey.trim(),
                                new AudioExport.Progress() {
                                    @Override public void onProgress(int p, String m) {}
                                    @Override public boolean isCancelled() {
                                        return stopped || gen != generation;
                                    }
                                });
                    }
                    if (stopped || gen != generation) continue;
                    AutoSubtitle.mergeChunk(ctx, video.fileId,
                            chunkStart, chunkEnd, cues);
                    if (!playing && pauseChunksLeft > 0) pauseChunksLeft--;
                } catch (Exception e) {
                    if (stopped || gen != generation
                            || "已取消".equals(e.getMessage())) {
                        continue;
                    }
                    // 失败不弹窗不刷屏：状态条提示，点开看全文/复制，
                    // 点「重试」或拖动到新位置后自动再试
                    waitRetry(e);
                } finally {
                    inflightStart = -1;
                    inflightEnd = -1;
                }
            }
        } catch (Exception e) {
            if (!stopped) {
                listener.onStatus("边看边译失败，点此查看",
                        String.valueOf(e.getMessage()), true);
            }
        } finally {
            if (session != null) session.close();
            RUNNING.remove(video.fileId);
        }
    }

    /** 失败后挂状态条等用户点重试或拖动到新位置；已停止返回 false。 */
    private boolean waitRetry(Exception e) {
        if (stopped) return false;
        int errGen = generation;
        listener.onStatus("边看边译失败，点此查看",
                String.valueOf(e.getMessage()), true);
        while (!stopped && !actionRequested && generation == errGen) {
            sleep(1000);
        }
        actionRequested = false;
        return !stopped;
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
