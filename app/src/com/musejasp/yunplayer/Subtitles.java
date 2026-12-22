package com.musejasp.yunplayer;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地字幕：导入的 .srt/.vtt 按视频 fileId 绑定存 App 私有目录，
 * 播放时按时间轴显示。字幕文件本身只是带时间戳的文本。
 */
public class Subtitles {
    public static class Cue {
        public final long startMs;
        public final long endMs;
        public final String text;

        Cue(long startMs, long endMs, String text) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
    }

    public static File subtitleFile(Context context, String fileId) {
        File dir = new File(context.getFilesDir(), "subtitles");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, sha1(fileId) + ".srt");
    }

    public static boolean has(Context context, String fileId) {
        return fileId != null && subtitleFile(context, fileId).exists();
    }

    public static void delete(Context context, String fileId) {
        subtitleFile(context, fileId).delete();
    }

    /** 把用户选中的字幕文件复制进来并校验能解析，返回字幕条数。 */
    public static int importFrom(Context context, String fileId, InputStream in)
            throws Exception {
        File target = subtitleFile(context, fileId);
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 5L * 1024 * 1024) {
                    tmp.delete();
                    throw new Exception("文件太大，不像字幕文件");
                }
                out.write(buf, 0, n);
            }
        }
        List<Cue> cues = parse(tmp);
        if (cues.isEmpty()) {
            tmp.delete();
            throw new Exception("没解析出字幕条目，请确认是 .srt 或 .vtt 文件");
        }
        if (target.exists()) target.delete();
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new Exception("保存字幕失败");
        }
        return cues.size();
    }

    public static List<Cue> load(Context context, String fileId) {
        File file = subtitleFile(context, fileId);
        if (!file.exists()) return new ArrayList<>();
        try {
            return parse(file);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** 解析 SRT 与 WebVTT（时间格式 00:01:02,500 或 00:01:02.500）。 */
    public static List<Cue> parse(File file) throws Exception {
        List<Cue> cues = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            long start = -1;
            long end = -1;
            StringBuilder text = new StringBuilder();
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.contains("-->")) {
                    if (start >= 0 && text.length() > 0) {
                        cues.add(new Cue(start, end, text.toString().trim()));
                    }
                    String[] parts = trimmed.split("-->");
                    start = parseTime(parts[0].trim());
                    end = parts.length > 1
                            ? parseTime(parts[1].trim().split("\\s+")[0]) : -1;
                    text.setLength(0);
                } else if (trimmed.isEmpty()) {
                    if (start >= 0 && text.length() > 0) {
                        cues.add(new Cue(start, end, text.toString().trim()));
                        start = -1;
                        end = -1;
                        text.setLength(0);
                    }
                } else if (start >= 0) {
                    // 去掉 SRT 的序号行与 VTT 头
                    if (text.length() == 0 && trimmed.matches("\\d+")) continue;
                    String clean = trimmed.replaceAll("<[^>]+>", "");
                    if (text.length() > 0) text.append('\n');
                    text.append(clean);
                }
            }
            if (start >= 0 && text.length() > 0) {
                cues.add(new Cue(start, end, text.toString().trim()));
            }
        }
        cues.sort((a, b) -> Long.compare(a.startMs, b.startMs));
        return cues;
    }

    private static long parseTime(String value) {
        try {
            String normalized = value.replace(',', '.');
            String[] hms = normalized.split(":");
            double seconds;
            if (hms.length == 3) {
                seconds = Integer.parseInt(hms[0]) * 3600
                        + Integer.parseInt(hms[1]) * 60
                        + Double.parseDouble(hms[2]);
            } else if (hms.length == 2) {
                seconds = Integer.parseInt(hms[0]) * 60
                        + Double.parseDouble(hms[1]);
            } else {
                return -1;
            }
            return (long) (seconds * 1000);
        } catch (Exception e) {
            return -1;
        }
    }

    /** 二分查找当前时间应显示的字幕，没有返回 null。 */
    public static String textAt(List<Cue> cues, long positionMs) {
        int lo = 0;
        int hi = cues.size() - 1;
        int found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) / 2;
            if (cues.get(mid).startMs <= positionMs) {
                found = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (found < 0) return null;
        Cue cue = cues.get(found);
        long end = cue.endMs > cue.startMs ? cue.endMs : cue.startMs + 4000;
        return positionMs <= end ? cue.text : null;
    }

    private static String sha1(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(value.hashCode());
        }
    }
}
