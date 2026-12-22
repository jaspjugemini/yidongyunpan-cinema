package com.musejasp.yunplayer;

import android.content.Context;
import android.content.SharedPreferences;


import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 小说朗读：百炼 qwen3-tts-flash 云端。
 * 合成结果按段缓存到本地，重听不重复合成/计费。
 */
public class NovelTts {
    private static final String CLOUD_URL =
            "https://dashscope.aliyuncs.com/api/v1/services/aigc/"
                    + "multimodal-generation/generation";
    public static final String CLOUD_MODEL = "qwen3-tts-flash";
    public static final String[] CLOUD_VOICES = {"Cherry", "Serena", "Ethan", "Chelsie"};
    public static final String[] CLOUD_VOICE_NAMES = {
            "芊悦（女）", "苏瑶（女）", "晨煦（男）", "千雪（女）"};

    public static class BlockedException extends Exception {
        public BlockedException(String msg) { super(msg); }
    }

    public interface Progress {
        void onProgress(int percent, String message);
        boolean isCancelled();
    }

    // ---------- 设置 ----------
    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("yunplayer", Context.MODE_PRIVATE);
    }

    public static String cloudVoice(Context ctx) {
        String v = prefs(ctx).getString("tts_cloud_voice", "Cherry");
        for (String c : CLOUD_VOICES) if (c.equals(v)) return v;
        return "Cherry";
    }

    public static void setCloudVoice(Context ctx, String voice) {
        prefs(ctx).edit().putString("tts_cloud_voice", voice).apply();
    }

    public static float speed(Context ctx) {
        float s = prefs(ctx).getFloat("tts_speed", 1.0f);
        return Math.max(0.5f, Math.min(2.0f, s));
    }

    public static void setSpeed(Context ctx, float speed) {
        prefs(ctx).edit().putFloat("tts_speed", speed).apply();
    }

    // ---------- 分段 ----------
    /** 一段朗读文本及其在章节正文中的字符范围（供点段跳读/高亮定位）。 */
    public static class Seg {
        public final String text;
        public final int start;
        public final int end;
        Seg(String text, int start, int end) {
            this.text = text;
            this.start = start;
            this.end = end;
        }
    }

    private static final int MAX_SEGMENT_CHARS = 150;

    /**
     * 按段落切分并记录每段在正文中的偏移。旧实现只返回文本，
     * 界面再用段首30字在正文里 indexOf 反查位置，但段文本是多段落
     * 用单个换行拼接的，与正文原始间隔（空行等）不一致，反查经常
     * 失败，导致点段跳读总是落到第1段、高亮消失。范围分段从源头
     * 记录偏移，点段与高亮都直接用偏移，不再反查。
     * 段长上限150字：首声更快，也远低于云端上限。
     */
    public static List<Seg> splitSegmentRanges(String chapterText) {
        List<Seg> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int curStart = -1;
        int curEnd = -1;
        int pos = 0;
        for (String rawPara : chapterText.split("\n", -1)) {
            int paraStart = pos;
            pos += rawPara.length() + 1;
            String p = rawPara.trim();
            if (p.isEmpty()) continue;
            int lead = 0;
            while (lead < rawPara.length()
                    && Character.isWhitespace(rawPara.charAt(lead))) lead++;
            int pStart = paraStart + lead;
            // 超长段落先按句号切成小块（带偏移）
            while (p.length() > MAX_SEGMENT_CHARS) {
                int cut = MAX_SEGMENT_CHARS;
                for (int i = MAX_SEGMENT_CHARS; i > 70; i--) {
                    char c = p.charAt(i - 1);
                    if ("。！？；…".indexOf(c) >= 0) { cut = i; break; }
                }
                if (cur.length() > 0) {
                    out.add(new Seg(cur.toString().trim(), curStart, curEnd));
                    cur.setLength(0);
                    curStart = -1;
                }
                String piece = p.substring(0, cut).trim();
                out.add(new Seg(piece, pStart, pStart + cut));
                int restLead = cut;
                while (restLead < p.length()
                        && Character.isWhitespace(p.charAt(restLead))) {
                    restLead++;
                }
                pStart += restLead;
                p = p.substring(restLead);
            }
            if (cur.length() + p.length() > MAX_SEGMENT_CHARS
                    && cur.length() > 0) {
                out.add(new Seg(cur.toString().trim(), curStart, curEnd));
                cur.setLength(0);
                curStart = -1;
            }
            if (curStart < 0) curStart = pStart;
            if (cur.length() > 0) cur.append('\n');
            cur.append(p);
            curEnd = pStart + p.length();
        }
        if (cur.length() > 0) {
            out.add(new Seg(cur.toString().trim(), curStart, curEnd));
        }
        return out;
    }

    public static List<String> splitSegments(String chapterText) {
        List<String> out = new ArrayList<>();
        for (Seg seg : splitSegmentRanges(chapterText)) out.add(seg.text);
        return out;
    }

    // ---------- 缓存 ----------
    private static File cacheDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "tts-cache");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File segmentFile(Context ctx, int engine, String voiceKey,
                                   String text) {
        String key = engine + "|" + voiceKey + "|" + text;
        return new File(cacheDir(ctx), sha1(key) + ".wav");
    }

    public static String sha1(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 自动清理旧版已下载的本地朗读模型（约140MB），只删 tts-model 目录。 */
    public static void cleanupLocalModel(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "tts-model");
        deleteRecursively(dir);
        prefs(ctx).edit().remove("tts_engine").remove("tts_local_sid").apply();
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursively(k);
        f.delete();
    }

    // ---------- 合成 ----------
    /** 已缓存的段音频文件，没有返回 null（供跳段时免排队直接播）。 */
    public static File cachedSegment(Context ctx, String text) {
        File out = segmentFile(ctx, 1, cloudVoice(ctx), text);
        return out.exists() && out.length() > 1000 ? out : null;
    }

    // 预合成与主合成在不同线程，可能同时合成同一段：
    // 按缓存文件加锁，第二个等第一个写完后直接命中缓存，
    // 避免并发写同一 tmp 写坏缓存、云端重复计费。
    private static final java.util.concurrent.ConcurrentHashMap<String, Object>
            synthLocks = new java.util.concurrent.ConcurrentHashMap<>();

    /** 合成一段到缓存 wav 并返回文件；已缓存直接返回。 */
    public static File synthesize(Context ctx, String text,
                                  Progress progress) throws Exception {
        // 音色只读一次：合成中途用户改音色时，缓存键与实际音色保持一致
        final String voice = cloudVoice(ctx);
        File out = segmentFile(ctx, 1, voice, text);
        if (out.exists() && out.length() > 1000) return out;
        Object lock = synthLocks.computeIfAbsent(out.getName(),
                k -> new Object());
        synchronized (lock) {
            try {
                return synthesizeLocked(ctx, text, progress, voice, out);
            } finally {
                synthLocks.remove(out.getName(), lock);
            }
        }
    }

    private static File synthesizeLocked(Context ctx, String text,
                                         Progress progress,
                                         String voice, File out)
            throws Exception {
        if (out.exists() && out.length() > 1000) return out;
        File tmp = new File(out.getParent(), out.getName() + "."
                + Thread.currentThread().getId() + "-"
                + System.nanoTime() + ".tmp");
        synthesizeCloud(ctx, text, tmp, progress, voice);
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) throw new Exception("朗读音频保存失败");
        return out;
    }

    private static void synthesizeCloud(Context ctx, String text, File tmp,
                                        Progress progress, String voice)
            throws Exception {
        String key = AuthStore.loadBailianKey(ctx);
        if (key == null || key.trim().isEmpty()) {
            throw new Exception("还没有设置百炼 API 密钥（在视频页长按菜单里设置）");
        }
        JSONObject input = new JSONObject();
        input.put("text", text);
        input.put("voice", voice);
        input.put("language_type", "Chinese");
        JSONObject body = new JSONObject();
        body.put("model", CLOUD_MODEL);
        body.put("input", input);
        HttpURLConnection conn = (HttpURLConnection)
                new URL(CLOUD_URL).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + key.trim());
        conn.setRequestProperty("Content-Type", "application/json");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (progress != null && progress.isCancelled()) {
            conn.disconnect();
            throw new Exception("已取消");
        }
        int code = conn.getResponseCode();
        if (progress != null && progress.isCancelled()) {
            conn.disconnect();
            throw new Exception("已取消");
        }
        String resp = readAll(code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream());
        conn.disconnect();
        JSONObject json = new JSONObject(resp);
        if (code < 200 || code >= 300) {
            String errCode = json.optString("code", "");
            String msg = json.optString("message", resp);
            if (errCode.contains("data_inspection") || code == 400
                    && msg.contains("inspection")) {
                throw new BlockedException("百炼内容审核拦截了这一段");
            }
            if (code == 401 || code == 403) {
                throw new Exception("百炼密钥无效或无权限（HTTP " + code + "）");
            }
            throw new Exception("百炼合成失败 HTTP " + code + "：" + msg);
        }
        JSONObject audio = json.optJSONObject("output") == null ? null
                : json.optJSONObject("output").optJSONObject("audio");
        String url = audio == null ? "" : audio.optString("url", "");
        if (url.isEmpty()) throw new Exception("百炼没有返回音频地址");
        if (url.startsWith("http://")) {
            url = "https://" + url.substring(7);
        }
        HttpURLConnection dl = openFollowingHttps(url);
        int dlCode = dl.getResponseCode();
        if (dlCode < 200 || dlCode >= 300) {
            dl.disconnect();
            throw new Exception("百炼音频下载失败 HTTP " + dlCode);
        }
        long expected = dl.getContentLengthLong();
        long received = 0;
        try (InputStream in = dl.getInputStream();
             FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (progress != null && progress.isCancelled()) {
                    throw new Exception("已取消");
                }
                fos.write(buf, 0, n);
                received += n;
            }
        } finally {
            dl.disconnect();
        }
        if (tmp.length() < 1000
                || (expected > 0 && received != expected)) {
            throw new Exception("百炼音频下载不完整");
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    /** 手动跟随重定向，http 跳转自动升级 https，避免明文被拦截。 */
    private static HttpURLConnection openFollowingHttps(String url)
            throws Exception {
        String current = url;
        for (int hop = 0; hop < 8; hop++) {
            if (current.startsWith("http://")) {
                current = "https://" + current.substring(7);
            }
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new Exception("下载重定向无地址 HTTP " + code);
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return conn;
        }
        throw new Exception("下载重定向次数过多");
    }

}
