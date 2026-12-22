package com.musejasp.yunplayer;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 播放本地缓存：按 fileId 存一份稀疏文件 + 已下载区间表。
 *
 * 播放走 LocalProxy 时，代理把拉到的数据同时写进缓存；之后拖回已看过
 * 的位置、或下次打开同一视频，代理直接从本地文件供数据，不再走网络。
 * 缓存总量不设上限（用户明确要求），只在缓存管理里手动清除单个或全部。
 */
public class VideoCache {
    /** 缓存不设上限。 */
    public static final long MAX_CACHE_BYTES = Long.MAX_VALUE;

    private static File cacheDir;
    private static final Map<String, Entry> entries = new ConcurrentHashMap<>();
    /** 清除缓存时递增，防止清除前还在跑的代理线程把旧数据记进新缓存。 */
    private static final Map<String, Integer> generations = new ConcurrentHashMap<>();

    public static class Entry {
        public final String fileId;
        public String name = "";
        public long total = -1;
        /** 已下载区间：start -> end（end 不含），已合并、无重叠。 */
        public final TreeMap<Long, Long> intervals = new TreeMap<>();
        long lastPersistMs = 0;
        public int generation = 0;

        Entry(String fileId) {
            this.fileId = fileId;
        }

        public synchronized long cachedBytes() {
            long sum = 0;
            for (Map.Entry<Long, Long> e : intervals.entrySet()) {
                sum += e.getValue() - e.getKey();
            }
            return sum;
        }

        /** 已缓存区间快照 [start,end) 列表，供进度条画白色缓存段。 */
        public synchronized List<long[]> intervalsSnapshot() {
            List<long[]> result = new ArrayList<>();
            for (Map.Entry<Long, Long> e : intervals.entrySet()) {
                result.add(new long[]{e.getKey(), e.getValue()});
            }
            return result;
        }

        /** 从 pos 开始连续已缓存到的位置；pos 处没缓存则返回 pos 本身。 */
        public synchronized long contiguousCachedFrom(long pos) {
            Map.Entry<Long, Long> floor = intervals.floorEntry(pos);
            if (floor != null && floor.getKey() <= pos && pos < floor.getValue()) {
                return floor.getValue();
            }
            return pos;
        }
    }

    public static synchronized void init(Context ctx) {
        init(new File(ctx.getFilesDir(), "video-cache"));
    }

    public static synchronized void init(File dir) {
        cacheDir = dir;
        //noinspection ResultOfMethodCallIgnored
        cacheDir.mkdirs();
    }

    private static File dataFile(String fileId) {
        return new File(cacheDir, hash(fileId) + ".bin");
    }

    private static File metaFile(String fileId) {
        return new File(cacheDir, hash(fileId) + ".meta");
    }

    private static String hash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", digest[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 取（或建）某个视频的缓存条目；totalHint>0 时校验文件是否已变化。 */
    public static Entry entry(String fileId, String name, long totalHint) {
        Entry entry = entries.computeIfAbsent(fileId, id -> {
            Entry e = new Entry(id);
            e.generation = generations.getOrDefault(id, 0);
            loadMeta(e);
            return e;
        });
        synchronized (entry) {
            if (name != null && !name.isEmpty()) entry.name = name;
            if (totalHint > 0) {
                if (entry.total > 0 && entry.total != totalHint
                        && !entry.intervals.isEmpty()) {
                    // 云盘上同 fileId 文件大小变了，旧缓存作废
                    entry.intervals.clear();
                    truncateData(fileId);
                }
                entry.total = totalHint;
            }
        }
        return entry;
    }

    private static void truncateData(String fileId) {
        try (RandomAccessFile raf = new RandomAccessFile(dataFile(fileId), "rw")) {
            raf.setLength(0);
        } catch (Exception ignored) {
        }
    }

    public static File dataFilePath(String fileId) {
        return dataFile(fileId);
    }

    public static RandomAccessFile openData(String fileId) throws Exception {
        return new RandomAccessFile(dataFile(fileId), "rw");
    }

    /** 记录一段刚下载完的数据 [start, end)，合并区间并节流落盘。 */
    public static void record(String fileId, int generation, long start, long end) {
        Entry entry = entries.get(fileId);
        if (entry == null || entry.generation != generation || end <= start) return;
        synchronized (entry) {
            long newStart = start;
            long newEnd = end;
            Map.Entry<Long, Long> floor = entry.intervals.floorEntry(start);
            if (floor != null && floor.getValue() >= start) {
                newStart = Math.min(newStart, floor.getKey());
                newEnd = Math.max(newEnd, floor.getValue());
            }
            // 吸收所有与 [newStart,newEnd) 相交/相邻的区间
            List<Long> absorbed = new ArrayList<>();
            for (Map.Entry<Long, Long> e : entry.intervals.entrySet()) {
                if (e.getKey() > newEnd) break;
                if (e.getValue() >= newStart) {
                    newStart = Math.min(newStart, e.getKey());
                    newEnd = Math.max(newEnd, e.getValue());
                    absorbed.add(e.getKey());
                }
            }
            for (Long key : absorbed) entry.intervals.remove(key);
            entry.intervals.put(newStart, newEnd);
            long now = System.currentTimeMillis();
            if (now - entry.lastPersistMs > 2000) {
                entry.lastPersistMs = now;
                persistLocked(entry);
            }
        }
    }

    public static void flush(String fileId, int generation) {
        Entry entry = entries.get(fileId);
        if (entry == null || entry.generation != generation) return;
        synchronized (entry) {
            entry.lastPersistMs = System.currentTimeMillis();
            persistLocked(entry);
        }
    }

    private static void loadMeta(Entry entry) {
        File meta = metaFile(entry.fileId);
        if (!meta.exists()) return;
        try (FileInputStream in = new FileInputStream(meta)) {
            Properties p = new Properties();
            p.load(in);
            entry.name = p.getProperty("name", "");
            entry.total = Long.parseLong(p.getProperty("total", "-1"));
            String raw = p.getProperty("intervals", "");
            if (!raw.isEmpty()) {
                for (String part : raw.split(",")) {
                    String[] se = part.split("-");
                    if (se.length == 2) {
                        entry.intervals.put(Long.parseLong(se[0]),
                                Long.parseLong(se[1]));
                    }
                }
            }
            if (!dataFile(entry.fileId).exists()) {
                entry.intervals.clear();
            }
        } catch (Exception ignored) {
            entry.intervals.clear();
        }
    }

    private static void persistLocked(Entry entry) {
        try {
            Properties p = new Properties();
            p.setProperty("fileId", entry.fileId);
            p.setProperty("name", entry.name == null ? "" : entry.name);
            p.setProperty("total", String.valueOf(entry.total));
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<Long, Long> e : entry.intervals.entrySet()) {
                if (sb.length() > 0) sb.append(',');
                sb.append(e.getKey()).append('-').append(e.getValue());
            }
            p.setProperty("intervals", sb.toString());
            File tmp = new File(cacheDir, hash(entry.fileId) + ".meta.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                p.store(out, "yunplayer video cache");
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(metaFile(entry.fileId));
        } catch (Exception ignored) {
        }
    }

    // ---------------- 缓存管理 ----------------

    /** 所有有缓存的视频（读 meta 文件，含未在内存中的），按最近使用倒序。 */
    public static List<Entry> listCached() {
        List<Entry> result = new ArrayList<>();
        if (cacheDir == null) return result;
        File[] metas = cacheDir.listFiles((d, name) -> name.endsWith(".meta"));
        if (metas == null) return result;
        // 先按 meta 修改时间倒序
        java.util.Arrays.sort(metas,
                (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File meta : metas) {
            try (FileInputStream in = new FileInputStream(meta)) {
                Properties p = new Properties();
                p.load(in);
                String fileId = p.getProperty("fileId");
                if (fileId == null) continue;
                Entry e = entry(fileId, null, -1);
                if (e.cachedBytes() > 0) result.add(e);
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    public static long totalCachedBytes() {
        long sum = 0;
        for (Entry e : listCached()) sum += e.cachedBytes();
        return sum;
    }

    /** 清除某个视频的缓存。正在播放的视频不要调这个（文件会被删）。 */
    public static void clear(String fileId) {
        generations.merge(fileId, 1, Integer::sum);
        Entry entry = entries.remove(fileId);
        if (entry != null) {
            synchronized (entry) {
                entry.intervals.clear();
            }
        }
        //noinspection ResultOfMethodCallIgnored
        dataFile(fileId).delete();
        //noinspection ResultOfMethodCallIgnored
        metaFile(fileId).delete();
    }

    public static void clearAll() {
        for (Entry e : listCached()) clear(e.fileId);
        entries.clear();
        if (cacheDir != null) {
            File[] files = cacheDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
    }

    /** 缓存不设上限，不再自动淘汰（保留方法兼容旧调用）。 */
    public static void evictIfNeeded(String keepFileId) {
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(java.util.Locale.ROOT, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(java.util.Locale.ROOT, "%.1f MB", mb);
        return String.format(java.util.Locale.ROOT, "%.2f GB", mb / 1024.0);
    }
}
