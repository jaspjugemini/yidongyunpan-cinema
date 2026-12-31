package com.musejasp.yunplayer;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 个人数据备份/恢复（zip）。
 *
 * 只带可恢复的个人数据：打星、播放进度、近期浏览、选定文件夹、媒体库缓存、
 * 字幕设置、已导入/生成的字幕与识别缓存、封面图与手动封面标记、
 * 视频精彩帧、漫画精彩画面索引与缩略图。
 * 明确不带：移动云盘授权、百炼 API 密钥（换机后重新登录/填写）、
 * 播放缓存（体积大、可重新拉取）、识别模型（可重新下载）。
 *
 * 恢复是合并覆盖：备份里有的覆盖同名项，备份里没有的现有数据保留。
 * 导入先全部解到临时目录并校验，通过后才落到正式位置，
 * 坏包/伪造包不会把现有数据弄坏一半；授权与密钥类键即使被塞进包里也拒绝导入。
 */
public class Backup {
    static final String FORMAT = "yun139-player-backup";
    static final int VERSION = 3; // v2 增加精彩帧，v3 增加漫画精彩画面，导入兼容 v1/v2

    private static final long MAX_TOTAL_BYTES = 600L * 1024 * 1024;
    private static final long MAX_FILE_BYTES = 32L * 1024 * 1024;
    private static final long MAX_JSON_BYTES = 16L * 1024 * 1024;
    private static final int MAX_ENTRIES = 6000;
    /** 精彩帧缩略图是 480px 小图，单张上限远小于字幕/封面。 */
    private static final long MAX_HIGHLIGHT_BYTES = 2L * 1024 * 1024;
    private static final int MAX_HIGHLIGHTS = 2000;

    public static class Summary {
        public int stars;
        public int positions;
        public int recents;
        public int subtitles;
        public int cueCaches;
        public int posters;
        public int mangaProgress;
        public int highlights;
        public int mangaHighlights;
        public long bytes;

        public String describe() {
            return "打星 " + stars + " 个、播放进度 " + positions
                    + " 个、近期浏览 " + recents + " 个、字幕 " + subtitles
                    + " 个（识别缓存 " + cueCaches + " 个）、封面 " + posters + " 张"
                    + (mangaProgress > 0
                            ? "、漫画进度 " + mangaProgress + " 部" : "")
                    + (highlights > 0
                            ? "、精彩帧 " + highlights + " 个" : "")
                    + (mangaHighlights > 0
                            ? "、漫画精彩画面 " + mangaHighlights + " 个"
                            : "");
        }
    }

    // ---------------- 导出 ----------------

    public static Summary exportTo(Context ctx, OutputStream rawOut) throws Exception {
        Summary summary = new Summary();
        JSONObject prefsJson = collectPrefs(ctx, summary);
        List<File> subtitleFiles = listFiles(new File(ctx.getFilesDir(), "subtitles"),
                ".srt", ".cues.json", ".coverage.json");
        List<File> posterFiles = listFiles(new File(ctx.getFilesDir(), "posters"), ".jpg");
        List<File> highlightFiles = listFiles(
                new File(ctx.getFilesDir(), "highlights"), ".jpg");
        summary.highlights = highlightFiles.size();
        List<File> mangaHighlightFiles = listFiles(
                new File(ctx.getFilesDir(), "manga-highlights"), ".jpg");
        summary.mangaHighlights = mangaHighlightFiles.size();
        for (File f : subtitleFiles) {
            if (f.getName().endsWith(".cues.json")) summary.cueCaches++;
            else if (!f.getName().endsWith(".coverage.json")) summary.subtitles++;
        }
        summary.posters = posterFiles.size();

        JSONObject manifest = new JSONObject();
        manifest.put("format", FORMAT);
        manifest.put("version", VERSION);
        manifest.put("createdAt", System.currentTimeMillis());
        manifest.put("stars", summary.stars);
        manifest.put("positions", summary.positions);
        manifest.put("recents", summary.recents);
        manifest.put("subtitles", summary.subtitles);
        manifest.put("cueCaches", summary.cueCaches);
        manifest.put("posters", summary.posters);
        manifest.put("highlights", summary.highlights);
        manifest.put("mangaHighlights", summary.mangaHighlights);

        CountingOutputStream counting = new CountingOutputStream(rawOut);
        try (ZipOutputStream zip = new ZipOutputStream(counting)) {
            writeEntry(zip, "manifest.json",
                    manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            writeEntry(zip, "prefs.json",
                    prefsJson.toString().getBytes(StandardCharsets.UTF_8));
            for (File f : subtitleFiles) {
                writeFileEntry(zip, "subtitles/" + f.getName(), f);
            }
            for (File f : posterFiles) {
                writeFileEntry(zip, "posters/" + f.getName(), f);
            }
            for (File f : highlightFiles) {
                writeFileEntry(zip, "highlights/" + f.getName(), f);
            }
            for (File f : mangaHighlightFiles) {
                writeFileEntry(zip, "manga-highlights/" + f.getName(), f);
            }
            zip.finish();
        }
        summary.bytes = counting.count;
        return summary;
    }

    /** 只收集白名单键；授权/密钥永不进备份。 */
    private static JSONObject collectPrefs(Context ctx, Summary summary) throws Exception {
        SharedPreferences prefs = ctx.getSharedPreferences("yunplayer",
                Context.MODE_PRIVATE);
        JSONObject out = new JSONObject();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            if (key.startsWith("star_") && value instanceof Integer) {
                out.put(key, value);
                summary.stars++;
            } else if (key.startsWith("pos_") && value instanceof Integer) {
                out.put(key, value);
                summary.positions++;
            } else if (key.startsWith("recent_") && value instanceof Long) {
                out.put(key, value);
                summary.recents++;
            } else if ((key.startsWith("manga_prog_")
                    || key.startsWith("novel_prog_")
                    || key.startsWith("novel_bookmarks_"))
                    && value instanceof String) {
                out.put(key, value);
                summary.mangaProgress++;
            } else if ((key.startsWith("audio_last_")
                    || key.startsWith("audio_pos_")
                    || key.startsWith("audio_done_")
                    || key.startsWith("cloud_audio_manual_"))
                    && value instanceof String) {
                // 听书进度进备份，导入的音频文件本身不进（体积大）
                out.put(key, value);
            } else if ((key.equals("highlights_index")
                    || key.equals("manga_highlights_index"))
                    && value instanceof String) {
                out.put(key, value);
            } else if (key.startsWith("novel_cover_off_")
                    && value instanceof Integer) {
                out.put(key, value);
            } else if (key.equals("manual_posters") && value instanceof Set) {
                JSONArray arr = new JSONArray();
                for (Object item : (Set<?>) value) arr.put(String.valueOf(item));
                out.put(key, arr);
            } else if (isAllowedScalarKey(key)
                    && (value instanceof String || value instanceof Integer
                    || value instanceof Long || value instanceof Float
                    || value instanceof Boolean)) {
                out.put(key, value);
            }
            // auth_enc / bailian_key_enc / poster_fail_version 等一律不导出
        }
        return out;
    }

    private static boolean isAllowedScalarKey(String key) {
        return key.equals("selected_folders")
                || key.equals("library_json")
                || key.equals("sort_mode")
                || key.equals("subtitle_text_size")
                || key.equals("subtitle_bottom_frac")
                || key.equals("subtitle_locked")
                || key.equals("player_brightness")
                || key.equals("manga_root_id")
                || key.equals("manga_root_name")
                || key.equals("manga_roots_json")
                || key.equals("manga_mode")
                || key.equals("manga_sort_recent")
                || key.equals("novel_root_id")
                || key.equals("novel_root_name")
                || key.equals("novel_font_size")
                || key.equals("novel_theme")
                || key.equals("novel_cover_seed")
                || key.equals("cloud_audio_root_id")
                || key.equals("cloud_audio_root_path")
                || key.equals("novel_cover_root_id")
                || key.equals("novel_cover_root_path")
                || key.equals("novel_sort_mode");
    }

    // ---------------- 恢复 ----------------

    public static Summary importFrom(Context ctx, InputStream rawIn) throws Exception {
        File staging = new File(ctx.getCacheDir(), "backup-restore");
        deleteRecursively(staging);
        if (!staging.mkdirs()) throw new Exception("无法创建恢复临时目录");
        try {
            JSONObject manifest = null;
            JSONObject prefsJson = null;
            List<File> stagedSubtitles = new ArrayList<>();
            List<File> stagedPosters = new ArrayList<>();
            List<File> stagedHighlights = new ArrayList<>();
            List<File> stagedMangaHighlights = new ArrayList<>();
            long total = 0;
            int entries = 0;
            Set<String> seen = new HashSet<>();

            try (ZipInputStream zip = new ZipInputStream(rawIn)) {
                ZipEntry entry;
                byte[] buffer = new byte[64 * 1024];
                while ((entry = zip.getNextEntry()) != null) {
                    entries++;
                    if (entries > MAX_ENTRIES) {
                        throw new Exception("备份包条目过多，已拒绝恢复");
                    }
                    String name = entry.getName();
                    if (entry.isDirectory()) continue;
                    if (!seen.add(name)) {
                        throw new Exception("备份包有重复条目：" + name);
                    }
                    if (!isAllowedEntry(name)) {
                        throw new Exception("备份包包含不允许的文件：" + name);
                    }
                    boolean isJson = name.endsWith(".json")
                            && !name.endsWith(".cues.json")
                            && !name.endsWith(".coverage.json");
                    long cap = isJson ? MAX_JSON_BYTES
                            : name.startsWith("highlights/")
                                    || name.startsWith("manga-highlights/")
                                    ? MAX_HIGHLIGHT_BYTES : MAX_FILE_BYTES;
                    ByteArrayOutputStream memory = isJson
                            ? new ByteArrayOutputStream() : null;
                    File target = null;
                    FileOutputStream fileOut = null;
                    if (!isJson) {
                        target = new File(staging, name);
                        File parent = target.getParentFile();
                        if (parent != null && !parent.exists()) parent.mkdirs();
                        fileOut = new FileOutputStream(target);
                    }
                    long entryBytes = 0;
                    try {
                        int n;
                        while ((n = zip.read(buffer)) > 0) {
                            entryBytes += n;
                            total += n;
                            if (entryBytes > cap) {
                                throw new Exception("备份包中文件过大：" + name);
                            }
                            if (total > MAX_TOTAL_BYTES) {
                                throw new Exception("备份包解压后过大，已拒绝恢复");
                            }
                            if (memory != null) memory.write(buffer, 0, n);
                            else fileOut.write(buffer, 0, n);
                        }
                    } finally {
                        if (fileOut != null) fileOut.close();
                    }
                    if (name.equals("manifest.json")) {
                        manifest = new JSONObject(
                                memory.toString(StandardCharsets.UTF_8.name()));
                    } else if (name.equals("prefs.json")) {
                        prefsJson = new JSONObject(
                                memory.toString(StandardCharsets.UTF_8.name()));
                    } else if (name.startsWith("subtitles/")) {
                        stagedSubtitles.add(target);
                    } else if (name.startsWith("posters/")) {
                        stagedPosters.add(target);
                    } else if (name.startsWith("highlights/")) {
                        stagedHighlights.add(target);
                    } else if (name.startsWith("manga-highlights/")) {
                        stagedMangaHighlights.add(target);
                    }
                    zip.closeEntry();
                }
            }

            if (manifest == null || !FORMAT.equals(manifest.optString("format"))) {
                throw new Exception("这不是云盘影院的备份包");
            }
            int version = manifest.optInt("version", -1);
            if (version < 1 || version > VERSION) {
                throw new Exception("备份包版本 " + version + " 不受支持");
            }
            if (prefsJson == null) throw new Exception("备份包缺少 prefs.json");

            // 先校验 prefs 全部合法，再动任何现有数据
            Summary summary = new Summary();
            SharedPreferences.Editor editor = ctx.getSharedPreferences("yunplayer",
                    Context.MODE_PRIVATE).edit();
            applyPrefs(prefsJson, editor, summary);
            summary.subtitles = countSuffix(stagedSubtitles, ".srt");
            summary.cueCaches = countSuffix(stagedSubtitles, ".cues.json");
            summary.posters = stagedPosters.size();
            if (stagedHighlights.size() > MAX_HIGHLIGHTS) {
                throw new Exception("备份包精彩帧过多，已拒绝恢复");
            }
            for (File f : stagedHighlights) {
                if (!isJpegFile(f)) {
                    throw new Exception("备份包精彩帧缩略图不合法："
                            + f.getName());
                }
            }
            summary.highlights = stagedHighlights.size();
            if (stagedMangaHighlights.size() > MAX_HIGHLIGHTS) {
                throw new Exception("备份包漫画精彩画面过多，已拒绝恢复");
            }
            for (File f : stagedMangaHighlights) {
                if (!isJpegFile(f)) {
                    throw new Exception("备份包漫画精彩画面缩略图不合法："
                            + f.getName());
                }
            }
            summary.mangaHighlights = stagedMangaHighlights.size();
            summary.bytes = total;

            // 文件落位（同名覆盖），最后才提交 prefs
            moveInto(stagedSubtitles, new File(ctx.getFilesDir(), "subtitles"));
            moveInto(stagedPosters, new File(ctx.getFilesDir(), "posters"));
            moveInto(stagedHighlights,
                    new File(ctx.getFilesDir(), "highlights"));
            moveInto(stagedMangaHighlights,
                    new File(ctx.getFilesDir(), "manga-highlights"));
            if (!editor.commit()) throw new Exception("恢复设置时写入失败");
            return summary;
        } finally {
            deleteRecursively(staging);
        }
    }

    /** 白名单 + 类型/范围校验；不认识或不合法的键直接拒绝整个包。 */
    private static void applyPrefs(JSONObject json, SharedPreferences.Editor editor,
                                   Summary summary) throws Exception {
        JSONArray names = json.names();
        if (names == null) return;
        // 旧版备份只有 manga_root_id/name、没有 manga_roots_json：
        // 必须清掉现存多选，否则旧单选会被现存多选盖住不生效
        if (json.has("manga_root_id") && !json.has("manga_roots_json")) {
            editor.remove("manga_roots_json");
        }
        for (int i = 0; i < names.length(); i++) {
            String key = names.getString(i);
            if (key.startsWith("star_")) {
                int v = requireInt(json, key);
                if (v < 1 || v > 5) throw badValue(key);
                editor.putInt(key, v);
                summary.stars++;
            } else if (key.startsWith("pos_")) {
                int v = requireInt(json, key);
                if (v < 0) throw badValue(key);
                editor.putInt(key, v);
                summary.positions++;
            } else if (key.startsWith("recent_")) {
                long v = requireLong(json, key);
                if (v <= 0) throw badValue(key);
                editor.putLong(key, v);
                summary.recents++;
            } else if (key.equals("highlights_index")) {
                String v = json.optString(key, null);
                if (v == null || v.length() > 2000000) throw badValue(key);
                JSONArray arr;
                try {
                    arr = new JSONArray(v);
                } catch (Exception e) {
                    throw badValue(key);
                }
                if (arr.length() > MAX_HIGHLIGHTS) throw badValue(key);
                for (int j = 0; j < arr.length(); j++) {
                    JSONObject o = arr.optJSONObject(j);
                    if (o == null) throw badValue(key);
                    if (!isSha1Name(o.optString("id", ""), "")) {
                        throw badValue(key);
                    }
                    String fid = o.optString("fileId", "");
                    String nm = o.optString("name", "");
                    if (fid.isEmpty() || fid.length() > 512
                            || nm.length() > 512
                            || hasControlChar(fid) || hasControlChar(nm)) {
                        throw badValue(key);
                    }
                    Object pos = o.opt("posMs");
                    Object created = o.opt("createdAt");
                    Object size = o.opt("size");
                    if (!(pos instanceof Number)
                            || !(created instanceof Number)
                            || (size != null && !(size instanceof Number))) {
                        throw badValue(key);
                    }
                    long posMs = ((Number) pos).longValue();
                    if (posMs < 0 || posMs > 7L * 24 * 3600 * 1000
                            || ((Number) created).longValue() <= 0
                            || (size != null
                                    && ((Number) size).longValue() < -1)) {
                        throw badValue(key);
                    }
                }
                editor.putString(key, v);
            } else if (key.equals("manga_highlights_index")) {
                String v = json.optString(key, null);
                if (v == null || v.length() > 2000000) throw badValue(key);
                JSONArray arr;
                try {
                    arr = new JSONArray(v);
                } catch (Exception e) {
                    throw badValue(key);
                }
                if (arr.length() > MAX_HIGHLIGHTS) throw badValue(key);
                for (int j = 0; j < arr.length(); j++) {
                    JSONObject o = arr.optJSONObject(j);
                    if (o == null) throw badValue(key);
                    if (!isSha1Name(o.optString("id", ""), "")) {
                        throw badValue(key);
                    }
                    for (String field : new String[]{"comicId",
                            "comicName", "chapterId", "chapterName",
                            "pageFileId", "pageName"}) {
                        String fv = o.optString(field, "");
                        if (fv.length() > 512 || hasControlChar(fv)) {
                            throw badValue(key);
                        }
                    }
                    if (o.optString("comicId", "").isEmpty()
                            || o.optString("pageFileId", "").isEmpty()) {
                        throw badValue(key);
                    }
                    Object chapterIndex = o.opt("chapterIndex");
                    Object pageIndex = o.opt("pageIndex");
                    Object created = o.opt("createdAt");
                    if (!(chapterIndex instanceof Number)
                            || !(pageIndex instanceof Number)
                            || !(created instanceof Number)
                            || ((Number) chapterIndex).longValue() < -1
                            || ((Number) chapterIndex).longValue() > 100000
                            || ((Number) pageIndex).longValue() < 0
                            || ((Number) pageIndex).longValue() > 1000000
                            || ((Number) created).longValue() <= 0) {
                        throw badValue(key);
                    }
                }
                editor.putString(key, v);
            } else if (key.startsWith("audio_last_")
                    || key.startsWith("audio_pos_")
                    || key.startsWith("audio_done_")) {
                String prefix = key.startsWith("audio_last_")
                        ? "audio_last_"
                        : key.startsWith("audio_pos_")
                                ? "audio_pos_" : "audio_done_";
                if (!isSha1Name(key.substring(prefix.length()), "")) {
                    throw badValue(key);
                }
                String v = json.optString(key, null);
                if (v == null || v.length() > 500000) {
                    throw badValue(key);
                }
                if (prefix.equals("audio_last_")) {
                    if (v.isEmpty() || v.length() > 512
                            || v.contains("\n") || v.contains("|")
                            || hasControlChar(v)) {
                        throw badValue(key);
                    }
                } else if (!v.isEmpty()) {
                    for (String line : v.split("\n")) {
                        if (prefix.equals("audio_pos_")) {
                            String[] parts = line.split("\\|", 3);
                            if (parts.length != 3 || parts[0].isEmpty()
                                    || parts[0].length() > 512) {
                                throw badValue(key);
                            }
                            try {
                                if (Long.parseLong(parts[1]) < 0
                                        || Long.parseLong(parts[2]) < 0) {
                                    throw badValue(key);
                                }
                            } catch (NumberFormatException e) {
                                throw badValue(key);
                            }
                        } else if (line.isEmpty() || line.length() > 512
                                || hasControlChar(line)) {
                            throw badValue(key);
                        }
                    }
                }
                editor.putString(key, v);
            } else if (key.startsWith("cloud_audio_manual_")) {
                String rest = key.substring(
                        "cloud_audio_manual_".length());
                String bookKey = rest.startsWith("path_")
                        ? rest.substring(5) : rest;
                if (!isSha1Name(bookKey, "")) throw badValue(key);
                String v = json.optString(key, null);
                if (v == null || v.isEmpty() || v.length() > 512
                        || hasControlChar(v)) {
                    throw badValue(key);
                }
                editor.putString(key, v);
            } else if (key.equals("manual_posters")) {
                JSONArray arr = json.optJSONArray(key);
                if (arr == null) throw badValue(key);
                Set<String> set = new HashSet<>();
                for (int j = 0; j < arr.length(); j++) {
                    String item = arr.optString(j, "");
                    if (item.isEmpty()) throw badValue(key);
                    set.add(item);
                }
                editor.putStringSet(key, set);
            } else if (key.equals("selected_folders")
                    || key.equals("library_json")) {
                String v = json.optString(key, null);
                if (v == null) throw badValue(key);
                new JSONArray(v); // 必须是合法 JSON 数组
                editor.putString(key, v);
            } else if (key.equals("sort_mode")) {
                int v = requireInt(json, key);
                if (v < 0 || v > 3) throw badValue(key);
                editor.putInt(key, v);
            } else if (key.equals("subtitle_text_size")) {
                float v = requireFloat(json, key);
                if (v < 8f || v > 48f) throw badValue(key);
                editor.putFloat(key, v);
            } else if (key.equals("subtitle_bottom_frac")) {
                float v = requireFloat(json, key);
                if (v < 0f || v > 1f) throw badValue(key);
                editor.putFloat(key, v);
            } else if (key.equals("player_brightness")) {
                float v = requireFloat(json, key);
                if (v < 0f || v > 1f) throw badValue(key);
                editor.putFloat(key, v);
            } else if (key.startsWith("novel_bookmarks_")) {
                if (!isSha1Name(key.substring("novel_bookmarks_".length()),
                        "")) {
                    throw badValue(key);
                }
                String v = json.optString(key, null);
                if (v == null || v.length() > 200000) throw badValue(key);
                if (!v.isEmpty()) {
                    for (String item : v.split("\n")) {
                        String[] parts = item.split("\\|", 4);
                        if (parts.length != 4) throw badValue(key);
                        try {
                            if (Integer.parseInt(parts[0]) < 0
                                    || Double.parseDouble(parts[1]) < 0
                                    || Double.parseDouble(parts[1]) > 1
                                    || Long.parseLong(parts[3]) <= 0) {
                                throw badValue(key);
                            }
                        } catch (NumberFormatException e) {
                            throw badValue(key);
                        }
                    }
                }
                editor.putString(key, v);
            } else if (key.startsWith("novel_cover_off_")) {
                if (!isSha1Name(key.substring("novel_cover_off_".length()),
                        "")) {
                    throw badValue(key);
                }
                editor.putInt(key, requireInt(json, key));
            } else if (key.startsWith("manga_prog_")
                    || key.startsWith("novel_prog_")) {
                String prefix = key.startsWith("manga_prog_")
                        ? "manga_prog_" : "novel_prog_";
                if (!isSha1Name(key.substring(prefix.length()), "")) {
                    throw badValue(key);
                }
                String v = json.optString(key, null);
                if (v == null) throw badValue(key);
                String[] parts = v.split("\\|");
                // 漫画进度是 5 段（多一段当前页 fileId 锚点），小说 4 段
                if ((parts.length != 4 && parts.length != 5)
                        || parts[0].isEmpty()
                        || (parts.length == 5
                                && (parts[4].length() > 512
                                        || hasControlChar(parts[4])))) {
                    throw badValue(key);
                }
                try {
                    // 漫画进度 parts[1] 是页码整数，小说进度是滚动比例小数
                    double second = Double.parseDouble(parts[1]);
                    if (second < 0
                            || Integer.parseInt(parts[2]) < 0
                            || Long.parseLong(parts[3]) <= 0) {
                        throw badValue(key);
                    }
                } catch (NumberFormatException e) {
                    throw badValue(key);
                }
                editor.putString(key, v);
                summary.mangaProgress++;
            } else if (key.equals("manga_roots_json")) {
                String v = json.optString(key, null);
                if (v == null || v.length() > 20000) throw badValue(key);
                try {
                    JSONArray arr = new JSONArray(v);
                    if (arr.length() > 50) throw badValue(key);
                    for (int ri = 0; ri < arr.length(); ri++) {
                        JSONObject o = arr.getJSONObject(ri);
                        String id = o.optString("id", null);
                        String path = o.optString("path", null);
                        if (id == null || id.isEmpty() || id.length() > 512
                                || path == null || path.length() > 512
                                || hasControlChar(id)
                                || hasControlChar(path)) {
                            throw badValue(key);
                        }
                    }
                } catch (org.json.JSONException e) {
                    throw badValue(key);
                }
                editor.putString(key, v);
                // 备份只有多选、没有旧单选键时，用第一项回填旧键，
                // 免得残留的旧单选与多选不一致；多选为空则清旧键
                if (!json.has("manga_root_id")) {
                    try {
                        JSONArray arr = new JSONArray(v);
                        if (arr.length() > 0) {
                            JSONObject first = arr.getJSONObject(0);
                            editor.putString("manga_root_id",
                                    first.optString("id"));
                            editor.putString("manga_root_name",
                                    first.optString("path"));
                        } else {
                            editor.remove("manga_root_id");
                            editor.remove("manga_root_name");
                        }
                    } catch (org.json.JSONException ignored) {
                    }
                }
            } else if (key.equals("manga_root_id")
                    || key.equals("manga_root_name")
                    || key.equals("novel_root_id")
                    || key.equals("novel_root_name")
                    || key.equals("cloud_audio_root_id")
                    || key.equals("cloud_audio_root_path")
                    || key.equals("novel_cover_root_id")
                    || key.equals("novel_cover_root_path")) {
                String v = json.optString(key, null);
                if (v == null || v.isEmpty() || v.length() > 512) {
                    throw badValue(key);
                }
                editor.putString(key, v);
            } else if (key.equals("manga_mode")
                    || key.equals("novel_theme")) {
                int v = requireInt(json, key);
                if (v < 0 || v > 2) throw badValue(key);
                editor.putInt(key, v);
            } else if (key.equals("novel_sort_mode")) {
                String v = json.optString(key, null);
                if (!"title".equals(v) && !"recent".equals(v)) {
                    throw badValue(key);
                }
                editor.putString(key, v);
            } else if (key.equals("novel_cover_seed")) {
                editor.putInt(key, requireInt(json, key));
            } else if (key.equals("novel_font_size")) {
                float v = requireFloat(json, key);
                if (v < 12f || v > 32f) throw badValue(key);
                editor.putFloat(key, v);
            } else if (key.equals("subtitle_locked")
                    || key.equals("manga_sort_recent")) {
                // 旧备份没有 manga_sort_recent 时不进这里，
                // 现有值原样保留，不报错不清值
                Object v = json.opt(key);
                if (!(v instanceof Boolean)) throw badValue(key);
                editor.putBoolean(key, (Boolean) v);
            } else {
                // 含 auth_enc / bailian_key_enc 在内的未知键一律拒绝
                throw new Exception("备份包包含不允许的设置项：" + key);
            }
        }
    }

    private static Exception badValue(String key) {
        return new Exception("备份包中设置项不合法：" + key);
    }

    private static int requireInt(JSONObject json, String key) throws Exception {
        Object v = json.opt(key);
        if (!(v instanceof Number)) throw badValue(key);
        double d = ((Number) v).doubleValue();
        if (d != Math.floor(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
            throw badValue(key);
        }
        return (int) d;
    }

    private static long requireLong(JSONObject json, String key) throws Exception {
        Object v = json.opt(key);
        if (!(v instanceof Number)) throw badValue(key);
        return ((Number) v).longValue();
    }

    private static float requireFloat(JSONObject json, String key) throws Exception {
        Object v = json.opt(key);
        if (!(v instanceof Number)) throw badValue(key);
        float f = ((Number) v).floatValue();
        if (Float.isNaN(f) || Float.isInfinite(f)) throw badValue(key);
        return f;
    }

    /**
     * 只允许固定结构，且字幕/封面文件名必须是 sha1 十六进制，
     * 从源头挡住 ../ 路径穿越和任意文件写入。
     */
    static boolean isAllowedEntry(String name) {
        if (name == null) return false;
        if (name.equals("manifest.json") || name.equals("prefs.json")) return true;
        if (name.startsWith("subtitles/")) {
            String base = name.substring("subtitles/".length());
            return isSha1Name(base, ".srt") || isSha1Name(base, ".cues.json")
                    || isSha1Name(base, ".coverage.json");
        }
        if (name.startsWith("posters/")) {
            return isSha1Name(name.substring("posters/".length()), ".jpg");
        }
        if (name.startsWith("highlights/")) {
            return isSha1Name(
                    name.substring("highlights/".length()), ".jpg");
        }
        if (name.startsWith("manga-highlights/")) {
            return isSha1Name(
                    name.substring("manga-highlights/".length()), ".jpg");
        }
        return false;
    }

    private static boolean isSha1Name(String base, String suffix) {
        if (!base.endsWith(suffix)) return false;
        String stem = base.substring(0, base.length() - suffix.length());
        if (stem.length() != 40) return false;
        for (int i = 0; i < stem.length(); i++) {
            char c = stem.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return false;
        }
        return true;
    }

    // ---------------- 工具 ----------------

    private static List<File> listFiles(File dir, String... suffixes) {
        List<File> out = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files == null) return out;
        for (File f : files) {
            if (!f.isFile() || f.length() == 0) continue;
            for (String suffix : suffixes) {
                if (f.getName().endsWith(suffix)
                        && isAllowedEntry(entryPrefix(dir, suffix)
                                + f.getName())) {
                    out.add(f);
                    break;
                }
            }
        }
        out.sort((a, b) -> a.getName().compareTo(b.getName()));
        return out;
    }

    private static String entryPrefix(File dir, String suffix) {
        if ("highlights".equals(dir.getName())) return "highlights/";
        if ("manga-highlights".equals(dir.getName())) {
            return "manga-highlights/";
        }
        return suffix.equals(".jpg") ? "posters/" : "subtitles/";
    }

    private static boolean hasControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < 0x20) return true;
        }
        return false;
    }

    /** 精彩帧缩略图必须是真 JPEG（FF D8 开头），挡住改名塞任意文件。 */
    private static boolean isJpegFile(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            return in.read() == 0xFF && in.read() == 0xD8;
        } catch (Exception e) {
            return false;
        }
    }

    private static int countSuffix(List<File> files, String suffix) {
        int n = 0;
        for (File f : files) if (f.getName().endsWith(suffix)) n++;
        return n;
    }

    private static void moveInto(List<File> staged, File destDir) throws Exception {
        if (staged.isEmpty()) return;
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new Exception("无法创建目录：" + destDir.getName());
        }
        byte[] buffer = new byte[64 * 1024];
        for (File src : staged) {
            File dest = new File(destDir, src.getName());
            File tmp = new File(destDir, src.getName() + ".restore-tmp");
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = new FileOutputStream(tmp)) {
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            }
            if (!tmp.renameTo(dest)) {
                tmp.delete();
                throw new Exception("恢复文件失败：" + src.getName());
            }
        }
    }

    private static void writeEntry(ZipOutputStream zip, String name, byte[] data)
            throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private static void writeFileEntry(ZipOutputStream zip, String name, File file)
            throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) > 0) zip.write(buffer, 0, n);
        }
        zip.closeEntry();
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        long count;

        CountingOutputStream(OutputStream delegate) {
            this.delegate = delegate;
        }

        @Override public void write(int b) throws java.io.IOException {
            delegate.write(b);
            count++;
        }

        @Override public void write(byte[] b, int off, int len)
                throws java.io.IOException {
            delegate.write(b, off, len);
            count += len;
        }

        @Override public void flush() throws java.io.IOException {
            delegate.flush();
        }

        @Override public void close() throws java.io.IOException {
            delegate.close();
        }
    }
}
