package com.musejasp.yunplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** 封面缓存：默认截取视频第 10 秒，存手机本地；手动截取的封面不会被覆盖。 */
public class Posters {
    public static File posterFile(Context ctx, String fileId) {
        File dir = new File(ctx.getFilesDir(), "posters");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, sha1(fileId) + ".jpg");
    }

    public static boolean hasPoster(Context ctx, String fileId) {
        File f = posterFile(ctx, fileId);
        return f.exists() && f.length() > 0;
    }

    public static Bitmap loadPoster(Context ctx, String fileId) {
        File f = posterFile(ctx, fileId);
        if (!f.exists() || f.length() == 0) return null;
        // 海报墙格子不大，降采样解码，打开软件时加载更快
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (bounds.outWidth / (options.inSampleSize * 2) >= 360) {
            options.inSampleSize *= 2;
        }
        return BitmapFactory.decodeFile(f.getAbsolutePath(), options);
    }

    // ---- 封面生成失败标记：24 小时内不重复重试，避免每次打开都重新加载 ----
    private static File failFile(Context ctx, String fileId) {
        File dir = new File(ctx.getFilesDir(), "posters");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, sha1(fileId) + ".fail");
    }

    public static void markFailed(Context ctx, String fileId) {
        try {
            File f = failFile(ctx, fileId);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
            }
        } catch (Exception ignored) {
        }
    }

    public static boolean recentlyFailed(Context ctx, String fileId) {
        File f = failFile(ctx, fileId);
        return f.exists()
                && System.currentTimeMillis() - f.lastModified() < 24L * 3600 * 1000;
    }

    public static void clearFailed(Context ctx, String fileId) {
        failFile(ctx, fileId).delete();
    }

    public static void clearAllFailed(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "posters");
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.getName().endsWith(".fail")) f.delete();
        }
    }

    public static void savePoster(Context ctx, String fileId, Bitmap bitmap) throws Exception {
        Bitmap scaled = scaleToWidth(bitmap, 640);
        File f = posterFile(ctx, fileId);
        try (FileOutputStream out = new FileOutputStream(f)) {
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, out);
        }
        if (scaled != bitmap) scaled.recycle();
        if (!f.exists() || f.length() == 0) {
            throw new IllegalStateException("封面保存失败（本地文件为空）");
        }
        clearFailed(ctx, fileId);
    }

    /**
     * 从直链截取第 10 秒画面（视频不足 10 秒时取中间帧）。
     * 返回视频时长毫秒；失败抛异常。
     */
    public static long generateFromUrl(Context ctx, String fileId, String url) throws Exception {
        java.util.List<String> urls = new java.util.ArrayList<>();
        urls.add(url);
        return generateFromUrls(ctx, fileId, urls);
    }

    private static final Object apiPaceLock = new Object();
    private static long lastApiCallMs = 0;

    /** 10 并行时给取直链接口限速，避免瞬间打爆被云盘限流。 */
    private static void paceApiCall() {
        synchronized (apiPaceLock) {
            long now = System.currentTimeMillis();
            long wait = lastApiCallMs + 80 - now;
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ignored) {
                }
            }
            lastApiCallMs = System.currentTimeMillis();
        }
    }

    /**
     * 封面生成主入口：优先用播放同款的随机读取数据源（CacheDataSource）
     * 喂截帧器——播放跳转已实测这条路能按偏移拉数据；截帧器自己直连
     * CDN 时大量失败（492/527）。数据源方式失败再退回直连/代理。
     */
    public static long generateWithClient(Context ctx, YunClient client,
                                          YunClient.Video video) throws Exception {
        VideoCache.init(ctx);
        paceApiCall();
        java.util.List<String> urls = client.downloadUrls(video.fileId);
        StringBuilder errors = new StringBuilder();
        if (video.size > 0) {
            for (String url : urls) {
                CacheDataSource dataSource = new CacheDataSource(url, video.fileId,
                        video.name, video.size,
                        () -> {
                            try {
                                paceApiCall();
                                return client.downloadUrl(video.fileId);
                            } catch (Exception e) {
                                return null;
                            }
                        },
                        512L * 1024);
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    retriever.setDataSource(dataSource);
                    return extractFrame(ctx, video.fileId, retriever);
                } catch (Exception e) {
                    errors.append("[数据源] ").append(e.getMessage())
                            .append("（").append(dataSource.getLastStatus())
                            .append("）；");
                } finally {
                    try {
                        retriever.release();
                    } catch (Exception ignored) {
                    }
                    dataSource.close();
                }
            }
        }
        try {
            return generateFromUrls(ctx, video.fileId, urls);
        } catch (Exception e) {
            errors.append(e.getMessage());
            throw new IllegalStateException(errors.toString());
        }
    }

    /**
     * 截帧提速：
     * - 不再每条直链先发探路请求（探路只在全部失败后做一次，用于诊断）；
     * - 记住上次成功的方式（直连/代理），之后优先用它，
     *   避免每个视频都先在注定失败的方式上耗时间。
     */
    public static long generateFromUrls(Context ctx, String fileId,
                                        java.util.List<String> urls) throws Exception {
        android.content.SharedPreferences prefs =
                ctx.getSharedPreferences("yunplayer", Context.MODE_PRIVATE);
        boolean hasPreferred = prefs.contains("poster_use_proxy");
        boolean preferredProxy = prefs.getBoolean("poster_use_proxy", false);
        boolean[] methodOrder = hasPreferred
                ? new boolean[]{preferredProxy, !preferredProxy}
                : new boolean[]{false, true};
        StringBuilder errors = new StringBuilder();
        for (boolean useProxy : methodOrder) {
            for (String url : urls) {
                try {
                    long duration = tryGenerate(ctx, fileId, url, useProxy);
                    if (!hasPreferred || preferredProxy != useProxy) {
                        prefs.edit().putBoolean("poster_use_proxy", useProxy).apply();
                    }
                    return duration;
                } catch (Exception e) {
                    errors.append(useProxy ? "[代理] " : "[直连] ")
                            .append(e.getMessage()).append("；");
                }
            }
        }
        if (!urls.isEmpty()) {
            errors.append("探测:").append(YunClient.probeUrl(urls.get(0)));
        }
        throw new IllegalStateException(errors.toString());
    }

    private static long tryGenerate(Context ctx, String fileId, String url,
                                    boolean useProxy) throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            if (useProxy) {
                retriever.setDataSource(LocalProxy.register(url),
                        new HashMap<String, String>());
            } else {
                java.util.Map<String, String> headers = new HashMap<>();
                headers.put("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
                headers.put("Referer", "https://yun.139.com/");
                retriever.setDataSource(url, headers);
            }
            return extractFrame(ctx, fileId, retriever);
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static long extractFrame(Context ctx, String fileId,
                                     MediaMetadataRetriever retriever) throws Exception {
        {
            long durationMs = 0;
            String dur = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (dur != null) {
                try {
                    durationMs = Long.parseLong(dur);
                } catch (NumberFormatException ignored) {
                }
            }
            long targetUs;
            if (durationMs > 10000) {
                targetUs = 10_000_000L;
            } else if (durationMs > 0) {
                targetUs = durationMs * 500L; // 中间帧
            } else {
                targetUs = 10_000_000L;
            }
            Bitmap frame = null;
            if (android.os.Build.VERSION.SDK_INT >= 27) {
                try {
                    String w = retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                    String h = retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                    String rotation = retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                    int videoW = w == null ? 0 : Integer.parseInt(w);
                    int videoH = h == null ? 0 : Integer.parseInt(h);
                    boolean rotated = "90".equals(rotation) || "270".equals(rotation);
                    if (!rotated && videoW > 640 && videoH > 0) {
                        frame = retriever.getScaledFrameAtTime(targetUs,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                640, Math.max(1, videoH * 640 / videoW));
                    }
                } catch (Exception ignored) {
                    frame = null;
                }
            }
            if (frame == null) {
                frame = retriever.getFrameAtTime(targetUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) {
                frame = retriever.getFrameAtTime(targetUs,
                        MediaMetadataRetriever.OPTION_CLOSEST);
            }
            if (frame == null) {
                frame = retriever.getFrameAtTime(0,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) {
                frame = retriever.getFrameAtTime();
            }
            if (frame == null) throw new IllegalStateException("截帧失败（解码器没有返回画面）");
            savePoster(ctx, fileId, frame);
            frame.recycle();
            return durationMs;
        }
    }

    public static Bitmap scaleToWidth(Bitmap src, int maxWidth) {
        if (src.getWidth() <= maxWidth) return src;
        int h = Math.max(1, src.getHeight() * maxWidth / src.getWidth());
        return Bitmap.createScaledBitmap(src, maxWidth, h, true);
    }

    private static String sha1(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }
}
