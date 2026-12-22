package com.musejasp.yunplayer;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 导出音轨。MP4 音视频交错存放，抽完整音轨必须读过整个文件，
 * 所以分两步：
 * 1. 把未缓存的区间按顺序单连接流式补齐到播放缓存（已缓存段跳过，
 *    中断后重导会从断点继续）；
 * 2. 从本地缓存文件抽音频轨，原样封装成 .m4a 存到「下载」目录。
 * 之前用随机读取喂提取器，未缓存段拉取一卡就整条停住且无流量，
 * 改顺序流式下载后和普通下载一样稳定、进度可见。
 */
public class AudioExport {
    public interface Progress {
        void onProgress(int percent, String message);
        boolean isCancelled();
    }

    public static String export(Context context, YunClient client,
                                YunClient.Video video, Progress progress)
            throws Exception {
        if (video.size <= 0) throw new Exception("不知道视频大小，无法导出");
        ensureCached(context, client, video, progress);
        return extractAudio(context, video, progress);
    }

    /** 导出压缩版音轨（16kHz 单声道 24kbps，1 小时约 11MB）。 */
    public static String exportCompressed(Context context, YunClient client,
                                          YunClient.Video video,
                                          Progress progress) throws Exception {
        ensureCached(context, client, video, progress);
        return AudioTranscoder.transcode(context, video, progress,
                (tmp, name) -> saveToDownloads(context, tmp, name));
    }

    /** 把整个视频补齐到播放缓存（已缓存段跳过，断点续传）。 */
    public static void ensureCached(Context context, YunClient client,
                                    YunClient.Video video, Progress progress)
            throws Exception {
        if (video.size <= 0) throw new Exception("不知道视频大小");
        VideoCache.init(context);
        VideoCache.Entry entry = VideoCache.entry(video.fileId, video.name,
                video.size);
        fillCache(client, video, entry, progress);
    }

    /** 顺序补齐所有未缓存区间。 */
    private static void fillCache(YunClient client, YunClient.Video video,
                                  VideoCache.Entry entry, Progress progress)
            throws Exception {
        List<long[]> gaps = computeGaps(entry, video.size);
        if (gaps.isEmpty()) return;
        List<String> urls = client.downloadUrls(video.fileId);
        int urlIndex = 0;
        String url = urls.get(0);
        int generation = entry.generation;
        RandomAccessFile raf = VideoCache.openData(video.fileId);
        try {
            for (long[] gap : gaps) {
                long pos = gap[0];
                int failures = 0;
                while (pos < gap[1]) {
                    if (progress != null && progress.isCancelled()) {
                        throw new Exception("已取消（已下载部分保留在缓存里，"
                                + "下次导出从断点继续）");
                    }
                    try {
                        long chunkEnd = Math.min(gap[1] - 1,
                                pos + 8L * 1024 * 1024 - 1);
                        pos = downloadRange(url, pos, chunkEnd, raf, video,
                                entry, generation, progress);
                        failures = 0;
                    } catch (Exception e) {
                        if (++failures > 5) {
                            throw new Exception("下载到 "
                                    + (pos / 1024 / 1024) + "MB 处失败："
                                    + e.getMessage()
                                    + "（已下载部分保留，重导可断点继续）");
                        }
                        Thread.sleep(1000L * failures);
                        try {
                            List<String> fresh =
                                    client.downloadUrls(video.fileId);
                            if (!fresh.isEmpty()) {
                                urls = fresh;
                                urlIndex = (urlIndex + 1) % urls.size();
                                url = urls.get(urlIndex);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        } finally {
            try {
                raf.close();
            } catch (Exception ignored) {
            }
            VideoCache.flush(video.fileId, generation);
        }
    }

    private static List<long[]> computeGaps(VideoCache.Entry entry, long total) {
        List<long[]> gaps = new ArrayList<>();
        long cursor = 0;
        for (long[] interval : entry.intervalsSnapshot()) {
            if (interval[0] > cursor) {
                gaps.add(new long[]{cursor, Math.min(interval[0], total)});
            }
            cursor = Math.max(cursor, interval[1]);
            if (cursor >= total) break;
        }
        if (cursor < total) gaps.add(new long[]{cursor, total});
        return gaps;
    }

    /** 单连接流式下载 [start,end] 写进缓存，返回实际写到的位置。 */
    private static long downloadRange(String url, long start, long end,
                                      RandomAccessFile raf,
                                      YunClient.Video video,
                                      VideoCache.Entry entry, int generation,
                                      Progress progress) throws Exception {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                            + "AppleWebKit/537.36");
            conn.setRequestProperty("Referer", "https://yun.139.com/");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
            int status = conn.getResponseCode();
            if (status >= 300 && status < 400) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IllegalStateException("跳转无 Location");
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            if (status == 200 && start > 0) {
                conn.disconnect();
                throw new IllegalStateException("服务器忽略 Range 返回整文件");
            }
            if (status != 206 && status != 200) {
                conn.disconnect();
                throw new IllegalStateException("云盘返回 HTTP " + status);
            }
            long pos = start;
            int lastPercent = -1;
            try (InputStream in = conn.getInputStream()) {
                byte[] buffer = new byte[256 * 1024];
                int n;
                while (pos <= end && (n = in.read(buffer)) != -1) {
                    if (progress != null && progress.isCancelled()) {
                        throw new Exception("已取消（已下载部分保留在缓存里，"
                                + "下次导出从断点继续）");
                    }
                    int write = (int) Math.min(n, end - pos + 1);
                    raf.seek(pos);
                    raf.write(buffer, 0, write);
                    VideoCache.record(video.fileId, generation, pos,
                            pos + write);
                    pos += write;
                    if (progress != null) {
                        int percent = (int) (entry.cachedBytes() * 100
                                / video.size);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            progress.onProgress(percent,
                                    "下载视频数据 " + percent + "%（"
                                            + (entry.cachedBytes() / 1024 / 1024)
                                            + " / " + (video.size / 1024 / 1024)
                                            + " MB）");
                        }
                    }
                }
            } finally {
                conn.disconnect();
                VideoCache.flush(video.fileId, generation);
            }
            if (pos <= start) {
                throw new IllegalStateException("连接没有返回数据");
            }
            return pos;
        }
        throw new IllegalStateException("跳转次数过多");
    }

    /** 从本地缓存文件抽音频轨封装为 .m4a。 */
    private static String extractAudio(Context context, YunClient.Video video,
                                       Progress progress) throws Exception {
        if (progress != null) progress.onProgress(100, "抽取音轨中…");
        MediaExtractor extractor = new MediaExtractor();
        File tmp = new File(context.getCacheDir(),
                "audio-export-" + System.currentTimeMillis() + ".m4a");
        try {
            extractor.setDataSource(
                    VideoCache.dataFilePath(video.fileId).getAbsolutePath());
            int audioTrack = -1;
            MediaFormat audioFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    audioFormat = format;
                    break;
                }
            }
            if (audioTrack < 0) throw new Exception("这个视频没有音轨");
            String mime = audioFormat.getString(MediaFormat.KEY_MIME);
            if (!"audio/mp4a-latm".equals(mime)) {
                throw new Exception("音轨编码是 " + mime
                        + "，暂不支持直接导出（只支持 AAC）");
            }
            extractor.selectTrack(audioTrack);
            MediaMuxer muxer = new MediaMuxer(tmp.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int muxTrack = muxer.addTrack(audioFormat);
                muxer.start();
                ByteBuffer buffer = ByteBuffer.allocate(512 * 1024);
                android.media.MediaCodec.BufferInfo info =
                        new android.media.MediaCodec.BufferInfo();
                while (true) {
                    int size = extractor.readSampleData(buffer, 0);
                    if (size < 0) break;
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = extractor.getSampleTime();
                    info.flags = (extractor.getSampleFlags()
                            & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            ? android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                    muxer.writeSampleData(muxTrack, buffer, info);
                    extractor.advance();
                }
            } finally {
                try {
                    muxer.stop();
                } catch (Exception ignored) {
                }
                muxer.release();
            }
            String displayName = MainActivity.stripExtension(video.name)
                    .replaceAll("[\\\\/:*?\"<>|]", "_") + ".m4a";
            return saveToDownloads(context, tmp, displayName);
        } finally {
            extractor.release();
            tmp.delete();
        }
    }

    private static String saveToDownloads(Context context, File tmp,
                                          String displayName) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
            values.put(MediaStore.Downloads.MIME_TYPE, "audio/mp4");
            values.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS);
            Uri uri = context.getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new Exception("写入下载目录失败");
            try (OutputStream out = context.getContentResolver()
                    .openOutputStream(uri);
                 java.io.FileInputStream in = new java.io.FileInputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return "下载/" + displayName;
        }
        File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) dir = context.getFilesDir();
        File target = new File(dir, displayName);
        try (OutputStream out = new FileOutputStream(target);
             java.io.FileInputStream in = new java.io.FileInputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return target.getAbsolutePath();
    }
}
