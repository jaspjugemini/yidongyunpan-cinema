package com.musejasp.yunplayer;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 增量扫描的文件夹快照缓存。
 *
 * 每个文件夹存一份快照：父目录列表里看到的该文件夹指纹
 * （名称/updatedAt/size，接口可得字段）、上次列目录的子项数与
 * 子项哈希、直属条目（视频/小说，调用方自己的 JSON）、子文件夹清单。
 * 刷新时父目录照常列（根目录永远列），子文件夹指纹没变就跳过深入，
 * 直接复用快照里的直属条目并按快照的子文件夹清单继续往下核对；
 * 指纹变了/缺失/快照超过 24 小时就重新列该文件夹，
 * 删除与改名由此反映到本地列表。
 *
 * 安全原则：新快照只在整轮扫描全部成功后才落盘（save），
 * 中途任何网络/接口失败都抛异常由调用方丢弃新快照、保留旧列表，
 * 绝不因核对失败把本地条目误删。
 */
public class ScanCache {
    /** 指纹可信期：超过就重新深入核对，防止服务端 updatedAt 不随子项变化时长期漏检。 */
    public static final long TRUST_MS = 24L * 60 * 60 * 1000;

    public static class Snap {
        public String folderId;
        public String name = "";
        public String updatedAt = "";
        public long size = 0;
        public String mode = "";
        public int depth = 0;
        public int childCount = 0;
        public String childHash = "";
        public long listedAt = 0;
        public JSONArray items = new JSONArray();
        public List<YunClient.Entry> subs = new ArrayList<>();
    }

    public static class Store {
        public final Map<String, Snap> snaps = new HashMap<>();

        public Snap get(String folderId) {
            return snaps.get(folderId);
        }

        public void put(Snap snap) {
            snaps.put(snap.folderId, snap);
        }
    }

    private static File file(Context ctx, String scope) {
        return new File(ctx.getFilesDir(), "scan-cache-" + scope + ".json");
    }

    public static Store load(Context ctx, String scope) {
        Store store = new Store();
        try {
            File f = file(ctx, scope);
            if (!f.exists()) return store;
            String text = new String(java.nio.file.Files.readAllBytes(
                    f.toPath()), StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(text);
            JSONArray names = root.names();
            if (names == null) return store;
            for (int i = 0; i < names.length(); i++) {
                String folderId = names.getString(i);
                JSONObject o = root.getJSONObject(folderId);
                Snap snap = new Snap();
                snap.folderId = folderId;
                snap.name = o.optString("name");
                snap.updatedAt = o.optString("updatedAt");
                snap.size = o.optLong("size");
                snap.mode = o.optString("mode");
                snap.depth = o.optInt("depth");
                snap.childCount = o.optInt("childCount");
                snap.childHash = o.optString("childHash");
                snap.listedAt = o.optLong("listedAt");
                JSONArray items = o.optJSONArray("items");
                snap.items = items == null ? new JSONArray() : items;
                JSONArray subs = o.optJSONArray("subs");
                if (subs != null) {
                    for (int j = 0; j < subs.length(); j++) {
                        JSONObject so = subs.getJSONObject(j);
                        YunClient.Entry e = new YunClient.Entry();
                        e.fileId = so.optString("fileId");
                        e.name = so.optString("name");
                        e.folder = true;
                        e.size = so.optLong("size");
                        e.updatedAt = so.optString("updatedAt");
                        if (!e.fileId.isEmpty()) snap.subs.add(e);
                    }
                }
                store.put(snap);
            }
        } catch (Exception ignored) {
            // 缓存坏了就当没有，下轮全量列目录重建，不影响本地列表
            return new Store();
        }
        return store;
    }

    /** 整轮扫描成功后才调用；原子写，写一半崩溃不毁旧缓存。 */
    public static void save(Context ctx, String scope, Store store) {
        try {
            JSONObject root = new JSONObject();
            for (Snap snap : store.snaps.values()) {
                JSONObject o = new JSONObject();
                o.put("name", snap.name);
                o.put("updatedAt", snap.updatedAt);
                o.put("size", snap.size);
                o.put("mode", snap.mode);
                o.put("depth", snap.depth);
                o.put("childCount", snap.childCount);
                o.put("childHash", snap.childHash);
                o.put("listedAt", snap.listedAt);
                o.put("items", snap.items);
                JSONArray subs = new JSONArray();
                for (YunClient.Entry e : snap.subs) {
                    JSONObject so = new JSONObject();
                    so.put("fileId", e.fileId);
                    so.put("name", e.name);
                    so.put("size", e.size);
                    so.put("updatedAt",
                            e.updatedAt == null ? "" : e.updatedAt);
                    subs.put(so);
                }
                o.put("subs", subs);
                root.put(snap.folderId, o);
            }
            File target = file(ctx, scope);
            File tmp = new File(ctx.getFilesDir(),
                    "scan-cache-" + scope + ".tmp");
            java.nio.file.Files.write(tmp.toPath(),
                    root.toString().getBytes(StandardCharsets.UTF_8));
            if (target.exists()) target.delete();
            tmp.renameTo(target);
        } catch (Exception ignored) {
            // 快照存不上只是下次多列几层目录，不影响列表正确性
        }
    }

    /**
     * 指纹是否可信地未变化：必须有 updatedAt 且与快照一致，
     * 名称/size 一致，模式/深度一致，快照在可信期内。
     * 任一不满足都重新列目录（宁可多查，不可漏检删除/改名）。
     */
    public static boolean fingerprintMatches(Snap snap, String name,
                                             String updatedAt, long size,
                                             String mode, int depth) {
        if (snap == null) return false;
        if (updatedAt == null || updatedAt.isEmpty()
                || "null".equals(updatedAt)) return false;
        if (!updatedAt.equals(snap.updatedAt)) return false;
        if (name == null || !name.equals(snap.name)) return false;
        if (size != snap.size) return false;
        if (!mode.equals(snap.mode) || depth != snap.depth) return false;
        return System.currentTimeMillis() - snap.listedAt < TRUST_MS;
    }

    /** 子项哈希：fileId|名称|size|updatedAt|是否文件夹，排序后 sha1。 */
    public static String childHash(List<YunClient.Entry> entries) {
        List<String> parts = new ArrayList<>();
        for (YunClient.Entry e : entries) {
            parts.add(e.fileId + "|" + e.name + "|" + e.size + "|"
                    + (e.updatedAt == null ? "" : e.updatedAt) + "|"
                    + (e.folder ? "d" : "f"));
        }
        Collections.sort(parts);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(String.join("\n", parts)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(parts.hashCode());
        }
    }
}
