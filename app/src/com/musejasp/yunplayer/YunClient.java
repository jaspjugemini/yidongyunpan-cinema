package com.musejasp.yunplayer;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * 移动云盘网页版（personal_new）内部接口客户端。
 * 协议形状参考社区项目 cloud139（MIT）与 OpenList 139 驱动的公开文档，
 * 本文件为独立实现。Authorization 只保存在用户手机本地。
 */
public class YunClient {
    private static final String ROUTE_POLICY_URL =
            "https://user-njs.yun.139.com/user/route/qryRoutePolicy";
    private static final String REFRESH_URL =
            "https://aas.caiyun.feixin.10086.cn/tellin/authTokenRefresh.do";

    public interface ScanCallback {
        void onProgress(int foldersDone, int videosFound, String currentPath);
    }

    public static class Video {
        public String fileId;
        public String name;
        public String path;
        public long size;
        public long durationMs;
        public String updatedAt;

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("fileId", fileId);
            o.put("name", name);
            o.put("path", path);
            o.put("size", size);
            o.put("durationMs", durationMs);
            o.put("updatedAt", updatedAt == null ? "" : updatedAt);
            return o;
        }

        public static Video fromJson(JSONObject o) {
            Video v = new Video();
            v.fileId = o.optString("fileId");
            v.name = o.optString("name");
            v.path = o.optString("path");
            v.size = o.optLong("size");
            v.durationMs = o.optLong("durationMs");
            v.updatedAt = o.optString("updatedAt");
            return v;
        }
    }

    public static class Entry {
        public String fileId;
        public String name;
        public boolean folder;
        public long size;
        public String updatedAt;
    }

    private String authorization;
    private final String account;
    private String refreshToken;
    private long expireTimeMs;
    private String personalHost;

    public YunClient(String rawAuthorization) throws Exception {
        String token = normalize(rawAuthorization);
        String decoded = new String(Base64.decode(token, Base64.DEFAULT), StandardCharsets.UTF_8);
        String[] parts = decoded.split(":", 3);
        if (parts.length < 3 || parts[1].isEmpty()) {
            throw new IllegalArgumentException("Authorization 格式不正确：应复制 Basic 后面的完整内容");
        }
        this.authorization = token;
        this.account = parts[1];
        this.refreshToken = parts[2];
        String[] tokenParts = parts[2].split("\\|");
        if (tokenParts.length >= 4) {
            try {
                this.expireTimeMs = Long.parseLong(tokenParts[3].trim());
            } catch (NumberFormatException ignored) {
                this.expireTimeMs = 0;
            }
        }
    }

    public static String normalize(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.regionMatches(true, 0, "Basic ", 0, 6)) t = t.substring(6).trim();
        if (t.regionMatches(true, 0, "Authorization:", 0, 14)) {
            t = t.substring(14).trim();
            if (t.regionMatches(true, 0, "Basic ", 0, 6)) t = t.substring(6).trim();
        }
        return t.replaceAll("\\s+", "");
    }

    public String getAuthorization() {
        return authorization;
    }

    public long getExpireTimeMs() {
        return expireTimeMs;
    }

    /** 有效期不足 7 天时尝试续期；成功返回 true，调用方需持久化新 Authorization。 */
    public boolean refreshIfDue() {
        long now = System.currentTimeMillis();
        if (expireTimeMs > 0 && expireTimeMs - now > 7L * 24 * 3600 * 1000) return false;
        try {
            String body = "<root><token>" + escapeXml(refreshToken) + "</token><account>"
                    + escapeXml(account) + "</account><clienttype>656</clienttype></root>";
            HttpURLConnection conn = open(REFRESH_URL);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/xml;charset=UTF-8");
            conn.setRequestProperty("Referer", "https://yun.139.com/");
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
            writeBody(conn, body);
            String text = readBody(conn);
            String code = xmlTag(text, "return");
            String newToken = xmlTag(text, "token");
            String expire = xmlTag(text, "expiretime");
            if (!"0".equals(code) || newToken == null || newToken.trim().isEmpty()) return false;
            long expireSeconds = Long.parseLong(expire.trim());
            String plain = "pc:" + account + ":" + newToken.trim();
            authorization = Base64.encodeToString(plain.getBytes(StandardCharsets.UTF_8),
                    Base64.NO_WRAP);
            refreshToken = newToken.trim();
            expireTimeMs = now + expireSeconds * 1000L;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private synchronized String ensureHost() throws Exception {
        if (personalHost != null && !personalHost.isEmpty()) return personalHost;
        JSONObject userInfo = new JSONObject();
        userInfo.put("userType", 1);
        userInfo.put("accountType", 1);
        userInfo.put("accountName", account);
        JSONObject body = new JSONObject();
        body.put("userInfo", userInfo);
        body.put("modAddrType", 1);
        JSONObject resp = signedPost(ROUTE_POLICY_URL, body, false);
        checkSuccess(resp, "获取个人云地址失败");
        JSONArray list = resp.getJSONObject("data").getJSONArray("routePolicyList");
        for (int i = 0; i < list.length(); i++) {
            JSONObject p = list.getJSONObject(i);
            if ("personal".equals(p.optString("modName"))) {
                personalHost = p.optString("httpsUrl");
                break;
            }
        }
        if (personalHost == null || personalHost.isEmpty()) {
            throw new IllegalStateException("未找到个人云地址（routePolicy 里没有 personal）");
        }
        while (personalHost.endsWith("/")) {
            personalHost = personalHost.substring(0, personalHost.length() - 1);
        }
        return personalHost;
    }

    /** 列出某个文件夹的直接子项（文件夹选择页用）。 */
    public List<Entry> listEntries(String parentId) throws Exception {
        return listFolder(parentId);
    }

    /** 分页流式列出：每拿到一页就回调（后台线程），长漫画先看前几页。 */
    public interface PageCallback {
        void onPage(List<Entry> pageEntries, boolean done);
    }

    public List<Entry> listEntriesStreaming(String parentId,
            PageCallback callback) throws Exception {
        return listFolder(parentId, callback);
    }

    private List<Entry> listFolder(String parentId) throws Exception {
        return listFolder(parentId, null);
    }

    private List<Entry> listFolder(String parentId,
            PageCallback callback) throws Exception {
        List<Entry> all = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        String cursor = "";
        Set<String> seenCursors = new HashSet<>();
        while (true) {
            if (!seenCursors.add(cursor)) {
                // cursor 重复说明服务端不再推进，按已列完收尾，
                // 必须给流式回调一个 done，否则阅读器永远等不到
                if (callback != null) {
                    callback.onPage(new ArrayList<>(), true);
                }
                break;
            }
            JSONObject pageInfo = new JSONObject();
            pageInfo.put("pageCursor", cursor);
            pageInfo.put("pageSize", 100);
            JSONObject body = new JSONObject();
            body.put("orderBy", "updated_at");
            body.put("orderDirection", "DESC");
            body.put("pageInfo", pageInfo);
            body.put("parentFileId", parentId);
            body.put("imageThumbnailStyleList", new JSONArray(Arrays.asList("Small", "Large")));
            JSONObject resp = signedPost(ensureHost() + "/file/list", body, true);
            checkSuccess(resp, "获取目录列表失败");
            JSONObject data = resp.optJSONObject("data");
            if (data == null) throw new IllegalStateException("获取目录列表失败：响应无 data");
            JSONArray items = data.optJSONArray("items");
            List<Entry> pageEntries = new ArrayList<>();
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject o = items.getJSONObject(i);
                    Entry e = new Entry();
                    e.fileId = o.optString("fileId");
                    e.name = o.optString("name");
                    e.folder = "folder".equalsIgnoreCase(o.optString("type"));
                    e.size = o.optLong("size");
                    e.updatedAt = o.optString("updatedAt");
                    // 云盘分页偶尔重叠，按 fileId 去重，避免数量翻倍
                    if (!e.fileId.isEmpty() && !e.name.isEmpty()
                            && seenIds.add(e.fileId)) {
                        all.add(e);
                        pageEntries.add(e);
                    }
                }
            }
            cursor = data.optString("nextPageCursor", "");
            // JSON 里的 null 会被 optString 变成字符串 "null"，不是真 cursor
            if ("null".equals(cursor)) cursor = "";
            boolean done = cursor == null || cursor.isEmpty();
            // 每页都回调（包括空页/全重复页）：done 信号不能丢，
            // 否则空文件夹、纯章节文件夹永远等不到收尾
            if (callback != null) {
                callback.onPage(pageEntries, done);
            }
            if (done) break;
        }
        return all;
    }

    /**
     * 扫描用户选定的文件夹，收集视频文件。
     * roots 每项为 {fileId, path, mode}，mode 为 "recursive"（含子文件夹）
     * 或 "direct"（只取该文件夹直属视频）。结果按 fileId 去重。
     */
    public List<Video> scanVideos(List<String[]> roots, ScanCallback callback)
            throws Exception {
        List<Video> videos = new ArrayList<>();
        Set<String> seenVideos = new HashSet<>();
        ArrayDeque<String[]> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        for (String[] root : roots) {
            if ("direct".equals(root[2])) {
                collectDirect(root[0], root[1], videos, seenVideos);
                if (callback != null) callback.onProgress(1, videos.size(), root[1]);
            } else if (visited.add(root[0])) {
                queue.add(new String[]{root[0], root[1]});
            }
        }
        int foldersDone = 0;
        while (!queue.isEmpty()) {
            String[] cur = queue.poll();
            String parentId = cur[0];
            String parentPath = cur[1];
            List<Entry> entries = listFolder(parentId);
            foldersDone++;
            for (Entry e : entries) {
                String path = parentPath.isEmpty() ? e.name : parentPath + "/" + e.name;
                if (e.folder) {
                    if (visited.add(e.fileId)) queue.add(new String[]{e.fileId, path});
                } else if (isImportableVideo(e) && seenVideos.add(e.fileId)) {
                    videos.add(toVideo(e, path));
                }
            }
            if (callback != null) callback.onProgress(foldersDone, videos.size(), parentPath);
        }
        return videos;
    }

    public static class ScanResult {
        public final List<Video> videos = new ArrayList<>();
        public int listedFolders = 0;
        public int skippedFolders = 0;
    }

    /**
     * 增量扫描：根目录永远列，子文件夹指纹（名称/updatedAt/size）
     * 与快照一致且快照在可信期内就跳过深入、复用快照条目；
     * 其余重新列目录，删除/改名据此反映。分页重叠已在 listFolder
     * 按 fileId 去重，这里再按 fileId 全局去重。
     * 任何一层列目录失败都抛异常：调用方必须丢弃 newStore、
     * 保留旧列表，绝不能把失败当成「已删除」。
     */
    public ScanResult scanVideosIncremental(List<String[]> roots,
            ScanCache.Store oldStore, ScanCache.Store newStore,
            boolean forceFull, ScanCallback callback) throws Exception {
        ScanResult result = new ScanResult();
        Set<String> seenVideos = new HashSet<>();
        Set<String> visited = new HashSet<>();
        // 队列项：{folderId, path, mode, entryName, entryUpdatedAt, entrySize}
        ArrayDeque<String[]> queue = new ArrayDeque<>();
        for (String[] root : roots) {
            if (visited.add(root[0] + "|" + root[2])) {
                queue.add(new String[]{root[0], root[1], root[2],
                        null, null, "0"});
            }
        }
        int foldersDone = 0;
        while (!queue.isEmpty()) {
            String[] cur = queue.poll();
            String folderId = cur[0];
            String path = cur[1];
            String mode = cur[2];
            String entryName = cur[3];
            String entryUpdatedAt = cur[4];
            long entrySize = 0;
            try {
                entrySize = Long.parseLong(cur[5]);
            } catch (Exception ignored) {
            }
            ScanCache.Snap snap = oldStore.get(folderId);
            if (!forceFull && entryName != null
                    && ScanCache.fingerprintMatches(snap, entryName,
                            entryUpdatedAt, entrySize, mode, 0)) {
                // 指纹未变：复用直属视频（路径按当前祖先重算，
                // 祖先改名也能跟上），子文件夹按快照清单继续核对
                result.skippedFolders++;
                newStore.put(snap);
                for (int i = 0; i < snap.items.length(); i++) {
                    Video v = Video.fromJson(snap.items.getJSONObject(i));
                    if (!v.fileId.isEmpty() && seenVideos.add(v.fileId)) {
                        v.path = path.isEmpty() ? v.name
                                : path + "/" + v.name;
                        result.videos.add(v);
                    }
                }
                if (!"direct".equals(mode)) {
                    for (Entry sub : snap.subs) {
                        if (visited.add(sub.fileId + "|" + mode)) {
                            queue.add(new String[]{sub.fileId,
                                    path.isEmpty() ? sub.name
                                            : path + "/" + sub.name,
                                    mode, sub.name,
                                    sub.updatedAt == null ? ""
                                            : sub.updatedAt,
                                    String.valueOf(sub.size)});
                        }
                    }
                }
                foldersDone++;
                if (callback != null) {
                    callback.onProgress(foldersDone,
                            result.videos.size(), path);
                }
                continue;
            }
            List<Entry> entries = listFolder(folderId);
            result.listedFolders++;
            foldersDone++;
            ScanCache.Snap fresh = new ScanCache.Snap();
            fresh.folderId = folderId;
            fresh.name = entryName == null ? path : entryName;
            fresh.updatedAt = entryUpdatedAt == null ? "" : entryUpdatedAt;
            fresh.size = entrySize;
            fresh.mode = mode;
            fresh.depth = 0;
            fresh.childCount = entries.size();
            fresh.childHash = ScanCache.childHash(entries);
            fresh.listedAt = System.currentTimeMillis();
            for (Entry e : entries) {
                String childPath = path.isEmpty() ? e.name
                        : path + "/" + e.name;
                if (e.folder) {
                    fresh.subs.add(e);
                    if (!"direct".equals(mode)
                            && visited.add(e.fileId + "|" + mode)) {
                        queue.add(new String[]{e.fileId, childPath, mode,
                                e.name,
                                e.updatedAt == null ? "" : e.updatedAt,
                                String.valueOf(e.size)});
                    }
                } else if (isImportableVideo(e)) {
                    Video v = toVideo(e, childPath);
                    fresh.items.put(v.toJson());
                    if (seenVideos.add(e.fileId)) result.videos.add(v);
                }
            }
            newStore.put(fresh);
            if (callback != null) {
                callback.onProgress(foldersDone, result.videos.size(), path);
            }
        }
        return result;
    }

    private void collectDirect(String folderId, String folderPath,
                               List<Video> videos, Set<String> seenVideos) throws Exception {
        for (Entry e : listFolder(folderId)) {
            if (isImportableVideo(e) && seenVideos.add(e.fileId)) {
                String path = folderPath.isEmpty() ? e.name : folderPath + "/" + e.name;
                videos.add(toVideo(e, path));
            }
        }
    }

    private static Video toVideo(Entry e, String path) {
        Video v = new Video();
        v.fileId = e.fileId;
        v.name = e.name;
        v.path = path;
        v.size = e.size;
        v.updatedAt = e.updatedAt;
        return v;
    }

    public static boolean isVideo(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".mp4") || n.endsWith(".m4v") || n.endsWith(".mov")
                || n.endsWith(".mkv") || n.endsWith(".webm");
    }

    /** 小于 10MB 的视频不导入（多为短片段/预览文件）。 */
    public static final long MIN_VIDEO_BYTES = 10L * 1024 * 1024;

    public static boolean isImportableVideo(Entry e) {
        return !e.folder && isVideo(e.name) && e.size >= MIN_VIDEO_BYTES;
    }

    public static boolean isImportableSize(long size) {
        return size >= MIN_VIDEO_BYTES;
    }

    private static boolean isUsableUrl(String value) {
        return value != null && (value.startsWith("http://")
                || value.startsWith("https://"));
    }

    public String downloadUrl(String fileId) throws Exception {
        return downloadUrls(fileId).get(0);
    }

    /** 返回候选直链：cdnUrl 优先，其次 url，去重。 */
    public List<String> downloadUrls(String fileId) throws Exception {
        JSONObject body = new JSONObject();
        body.put("fileId", fileId);
        JSONObject resp = signedPost(ensureHost() + "/file/getDownloadUrl", body, true);
        checkSuccess(resp, "获取播放直链失败");
        JSONObject data = resp.optJSONObject("data");
        if (data == null) throw new IllegalStateException("获取播放直链失败：响应无 data");
        List<String> urls = new ArrayList<>();
        String cdnUrl = data.optString("cdnUrl");
        String url = data.optString("url");
        // JSON 里的 null 会被 optString 变成字符串 "null"，不是真直链，
        // 播放靠多候选重试能绕过，单取第一条的地方会直接炸，必须过滤
        if (isUsableUrl(cdnUrl)) urls.add(cdnUrl);
        if (isUsableUrl(url) && !urls.contains(url)) urls.add(url);
        if (urls.isEmpty()) throw new IllegalStateException("获取播放直链失败：URL 为空");
        return urls;
    }

    /**
     * 探测直链是否真的能拉到数据：发一个 1KB 的 Range 请求。
     * 返回形如 "HTTP 206 type=video/mp4 range=bytes 0-1023/12345" 的诊断串，
     * 成功时以 "OK" 开头。不包含完整 URL（直链等同临时凭证）。
     */
    public static String probeUrl(String target) {
        String current = target;
        try {
            for (int hop = 0; hop < 6; hop++) {
                HttpURLConnection conn =
                        (HttpURLConnection) new URL(current).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
                conn.setRequestProperty("Referer", "https://yun.139.com/");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setRequestProperty("Range", "bytes=0-1023");
                int status = conn.getResponseCode();
                if (status >= 300 && status < 400) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (location == null) return "HTTP " + status + " 无 Location";
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                String type = conn.getHeaderField("Content-Type");
                String range = conn.getHeaderField("Content-Range");
                String length = conn.getHeaderField("Content-Length");
                int read = 0;
                if (status < 400) {
                    try (InputStream in = conn.getInputStream()) {
                        byte[] buf = new byte[1024];
                        int n;
                        while ((n = in.read(buf)) != -1 && read < 4096) read += n;
                    } catch (Exception ignored) {
                    }
                }
                conn.disconnect();
                String host;
                try {
                    host = new URL(current).getHost();
                } catch (Exception e) {
                    host = "?";
                }
                return (status == 200 || status == 206 ? "OK " : "")
                        + "HTTP " + status + " host=" + host
                        + " type=" + type + " range=" + range
                        + " len=" + length + " read=" + read;
            }
            return "跳转次数过多";
        } catch (Exception e) {
            return "探测失败：" + e.getClass().getSimpleName() + " " + e.getMessage();
        }
    }

    /** 网络抖动（尤其 DNS 解析失败）自动重试 3 次。 */
    private JSONObject signedPost(String url, JSONObject body,
            boolean personal) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return signedPostOnce(url, body, personal);
            } catch (java.io.IOException e) {
                last = e;
                if (attempt < 2) Thread.sleep(800L * (attempt + 1));
            }
        }
        throw last;
    }

    private JSONObject signedPostOnce(String url, JSONObject body, boolean personal) throws Exception {
        String payload = body.toString();
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
        String nonce = randomString(16);
        String sign = calcSign(payload, ts, nonce);

        HttpURLConnection conn = open(url);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        conn.setRequestProperty("Authorization", "Basic " + authorization);
        conn.setRequestProperty("mcloud-sign", ts + "," + nonce + "," + sign);
        conn.setRequestProperty("mcloud-channel", "1000101");
        conn.setRequestProperty("mcloud-client", "10701");
        conn.setRequestProperty("mcloud-version", "7.14.0");
        conn.setRequestProperty("Origin", "https://yun.139.com");
        conn.setRequestProperty("Referer", "https://yun.139.com/w/");
        conn.setRequestProperty("x-deviceinfo",
                "||9|7.14.0|chrome|120.0.0.0|||windows 10||zh-CN|||");
        conn.setRequestProperty("x-huawei-channelsrc", "10000034");
        conn.setRequestProperty("x-inner-ntwk", "2");
        conn.setRequestProperty("x-m4c-caller", "PC");
        conn.setRequestProperty("x-m4c-src", "10002");
        conn.setRequestProperty("inner-hcy-router-https", "1");
        if (personal) {
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("caller", "web");
            conn.setRequestProperty("cms-device", "default");
            conn.setRequestProperty("mcloud-route", "001");
            conn.setRequestProperty("x-yun-api-version", "v1");
            conn.setRequestProperty("x-yun-app-channel", "10000034");
            conn.setRequestProperty("x-yun-channel-source", "10000034");
            conn.setRequestProperty("x-yun-client-info",
                    "||13|7.14.0|chrome|120.0.0.0|||windows 10||zh-CN|||dW5kZWZpbmVk||");
            conn.setRequestProperty("x-yun-module-type", "100");
            conn.setRequestProperty("x-yun-svc-type", "1");
            conn.setRequestProperty("x-svctype", "1");
        } else {
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            conn.setRequestProperty("x-svctype", "1");
        }
        writeBody(conn, payload);
        int status = conn.getResponseCode();
        String text = readBody(conn);
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("请求失败 HTTP " + status + "：" + trim(text, 200));
        }
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            throw new IllegalStateException("响应不是 JSON：" + trim(text, 200));
        }
    }

    private static void checkSuccess(JSONObject resp, String what) {
        if (!resp.optBoolean("success", false)) {
            String code = resp.optString("code");
            String message = resp.optString("message");
            throw new IllegalStateException(what + "（code=" + code + "）" + message);
        }
    }

    static String calcSign(String body, String ts, String nonce) throws Exception {
        String encoded = encodeUriComponent(body);
        char[] chars = encoded.toCharArray();
        Arrays.sort(chars);
        String sorted = new String(chars);
        String b64 = Base64.encodeToString(sorted.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String hash1 = md5(b64);
        String hash2 = md5(ts + ":" + nonce);
        return md5(hash1 + hash2).toUpperCase(Locale.ROOT);
    }

    private static String encodeUriComponent(String s) throws Exception {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~'
                    || c == '!' || c == '\'' || c == '(' || c == ')' || c == '*') {
                out.append(c);
            } else if (c == ' ') {
                out.append("%20");
            } else {
                String enc = URLEncoder.encode(String.valueOf(c), "UTF-8");
                out.append(enc.replace("+", "%20"));
            }
        }
        return out.toString();
    }

    private static String md5(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }

    private static String randomString(int len) {
        String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        Random r = new Random();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) sb.append(chars.charAt(r.nextInt(chars.length())));
        return sb.toString();
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setDoOutput(true);
        return conn;
    }

    private static void writeBody(HttpURLConnection conn, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }
    }

    private static String readBody(HttpURLConnection conn) throws Exception {
        InputStream is;
        try {
            is = conn.getInputStream();
        } catch (Exception e) {
            is = conn.getErrorStream();
            if (is == null) throw e;
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    private static String xmlTag(String xml, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int i = xml.indexOf(open);
        int j = xml.indexOf(close);
        if (i < 0 || j < 0 || j <= i) return null;
        return xml.substring(i + open.length(), j)
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String trim(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
