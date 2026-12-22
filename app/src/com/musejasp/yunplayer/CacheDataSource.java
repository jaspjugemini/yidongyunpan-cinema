package com.musejasp.yunplayer;

import android.media.MediaDataSource;

import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 给 MediaPlayer 的随机读取数据源：播放器要哪一段字节就给哪一段，
 * 已缓存的读本地文件，没缓存的按 Range 向云盘拉一窗（2MB）并写进缓存。
 *
 * 为什么不用本地 HTTP 代理播：MediaPlayer 走 HTTP 时是否可跳转取决于
 * 它对代理响应的判断，实测点进度条（含已缓存的白色段）根本跳不过去，
 * 播放位置只是继续往前走。MediaDataSource 是系统提供的随机读取接口，
 * 播放器内部按样本偏移直接 readAt，跳转不再依赖 HTTP 语义。
 */
public class CacheDataSource extends MediaDataSource {
    public interface UrlRefresher {
        /** 直链失效时重新获取一条，失败返回 null。 */
        String refreshUrl();
    }

    private static final long DEFAULT_FETCH_WINDOW = 2L * 1024 * 1024;
    private final long fetchWindow;

    private final String fileId;
    private final String name;
    private final long total;
    private final UrlRefresher refresher;
    private volatile String url;
    private volatile boolean closed = false;
    /** 最近一次读取/拉取状态，供跳转卡住时显示在画面上定位（不含直链）。 */
    private volatile String lastStatus = "尚未读取";

    public String getLastStatus() {
        return lastStatus;
    }

    /** 后台拿到直链后注入；此前已缓存区间可直接读，未缓存段拉取时会等。 */
    public void setUrl(String fresh) {
        if (fresh != null && !fresh.isEmpty()) url = fresh;
    }
    private final Map<Long, ReentrantLock> windowLocks = new ConcurrentHashMap<>();
    private final ThreadLocal<RandomAccessFile> rafLocal = new ThreadLocal<>();

    public CacheDataSource(String url, String fileId, String name, long total,
                           UrlRefresher refresher) {
        this(url, fileId, name, total, refresher, DEFAULT_FETCH_WINDOW);
    }

    public CacheDataSource(String url, String fileId, String name, long total,
                           UrlRefresher refresher, long fetchWindow) {
        this.fetchWindow = fetchWindow > 0 ? fetchWindow : DEFAULT_FETCH_WINDOW;
        this.url = url;
        this.fileId = fileId;
        this.name = name;
        this.total = total;
        this.refresher = refresher;
        VideoCache.entry(fileId, name, total);
    }

    @Override
    public long getSize() {
        return total;
    }

    @Override
    public int readAt(long position, byte[] buffer, int offset, int size) {
        if (closed || position >= total || size <= 0) return -1;
        int want = (int) Math.min(size, total - position);
        try {
            VideoCache.Entry entry = VideoCache.entry(fileId, name, total);
            long cachedEnd = entry.contiguousCachedFrom(position);
            if (cachedEnd <= position) {
                // readAt 返回 -1 会被播放器当成文件结束，跳转就彻底失败，
                // 所以网络抖动先在内部多重试几次，实在拉不到才返回 -1。
                Exception lastError = null;
                for (int attempt = 0; attempt < 3 && !closed; attempt++) {
                    try {
                        fetchWindow(position);
                        lastError = null;
                        break;
                    } catch (Exception e) {
                        lastError = e;
                        lastStatus = "拉取失败（第" + (attempt + 1) + "次）@"
                                + (position / 1024 / 1024) + "MB：" + e.getMessage();
                        if (attempt < 2) Thread.sleep(500L * (attempt + 1));
                    }
                }
                cachedEnd = entry.contiguousCachedFrom(position);
                if (cachedEnd <= position) {
                    if (lastError != null) {
                        lastStatus = "拉取不到数据 @" + (position / 1024 / 1024)
                                + "MB：" + lastError.getMessage();
                    }
                    return -1;
                }
            }
            lastStatus = "读取 @" + (position / 1024 / 1024) + "MB"
                    + "，本地连续缓存到 " + (cachedEnd / 1024 / 1024) + "MB";
            int canRead = (int) Math.min(want, cachedEnd - position);
            RandomAccessFile raf = raf();
            synchronized (raf) {
                raf.seek(position);
                int read = 0;
                while (read < canRead) {
                    int n = raf.read(buffer, offset + read, canRead - read);
                    if (n <= 0) break;
                    read += n;
                }
                return read > 0 ? read : -1;
            }
        } catch (Exception e) {
            return -1;
        }
    }

    private RandomAccessFile raf() throws Exception {
        RandomAccessFile raf = rafLocal.get();
        if (raf == null) {
            raf = VideoCache.openData(fileId);
            rafLocal.set(raf);
        }
        return raf;
    }

    /** 拉取 [position, position+2MB) 一窗数据进缓存；同窗并发只拉一次。 */
    private void fetchWindow(long position) throws Exception {
        long windowStart = position - (position % fetchWindow);
        ReentrantLock lock = windowLocks.computeIfAbsent(
                windowStart, k -> new ReentrantLock());
        if (!lock.tryLock()) {
            // 别的线程正在拉同一窗：等它把我要的位置下下来就直接用，
            // 不必等整窗下完；等太久/它失败了再自己拉
            VideoCache.Entry entry = VideoCache.entry(fileId, name, total);
            for (int i = 0; i < 200 && !closed; i++) {
                if (entry.contiguousCachedFrom(position) > position) return;
                if (!lock.isLocked()) break;
                Thread.sleep(50);
            }
            if (entry.contiguousCachedFrom(position) > position) return;
            lock.lock();
        }
        try {
            VideoCache.Entry entry = VideoCache.entry(fileId, name, total);
            if (entry.contiguousCachedFrom(position) > position) return;
            long fetchStart = position;
            long fetchEnd = Math.min(total - 1, windowStart + fetchWindow - 1);
            if (fetchEnd < fetchStart) fetchEnd = Math.min(total - 1,
                    fetchStart + fetchWindow - 1);
            if (url == null && refresher != null) {
                String fresh = refresher.refreshUrl();
                if (fresh != null && !fresh.isEmpty()) url = fresh;
            }
            Exception lastError = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    // 第一次若服务器忽略 Range 返回整文件，先刷新直链重试；
                    // 刷新后还是整文件，才接受从头流式拉取兜底。
                    downloadRange(fetchStart, fetchEnd, attempt > 0);
                    return;
                } catch (Exception e) {
                    lastError = e;
                    // 直链可能过期，刷新一次再试
                    if (refresher != null && attempt == 0) {
                        String fresh = refresher.refreshUrl();
                        if (fresh != null && !fresh.isEmpty()) {
                            url = fresh;
                            continue;
                        }
                    }
                    throw e;
                }
            }
            if (lastError != null) throw lastError;
        } finally {
            lock.unlock();
        }
    }

    private void downloadRange(long start, long end,
                               boolean allowFullStream) throws Exception {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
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
            if (status >= 400) {
                conn.disconnect();
                throw new IllegalStateException("云盘返回 HTTP " + status);
            }
            lastStatus = "拉取 " + (start / 1024 / 1024) + "–"
                    + (end / 1024 / 1024) + "MB，HTTP " + status;
            if (status == 200 && start > 0 && !allowFullStream) {
                // 服务器忽略了 Range、要从头返回整文件：直接接受的话，
                // 跳到后面要先把前面全部下完，表现就是跳转卡死。
                // 先抛错走刷新直链重试，刷新后仍如此才流式兜底。
                conn.disconnect();
                throw new IllegalStateException("服务器忽略Range返回整文件");
            }
            long streamPos = status == 206 ? start : 0;
            String contentRange = conn.getHeaderField("Content-Range");
            if (status == 206 && contentRange != null) {
                try {
                    streamPos = Long.parseLong(contentRange.substring(
                            contentRange.indexOf(' ') + 1,
                            contentRange.indexOf('-')).trim());
                } catch (Exception ignored) {
                }
            }
            VideoCache.Entry entry = VideoCache.entry(fileId, name, total);
            int generation = entry.generation;
            RandomAccessFile raf = VideoCache.openData(fileId);
            try (InputStream in = conn.getInputStream()) {
                byte[] buffer = new byte[65536];
                int n;
                while (!closed && (n = in.read(buffer)) != -1) {
                    raf.seek(streamPos);
                    raf.write(buffer, 0, n);
                    VideoCache.record(fileId, generation, streamPos, streamPos + n);
                    streamPos += n;
                    if (streamPos > end) break;
                }
            } finally {
                try {
                    raf.close();
                } catch (Exception ignored) {
                }
                conn.disconnect();
                VideoCache.flush(fileId, generation);
            }
            if (entry.contiguousCachedFrom(start) <= start) {
                throw new IllegalStateException("下载未拿到数据 status=" + status);
            }
            return;
        }
        throw new IllegalStateException("跳转次数过多");
    }

    @Override
    public void close() {
        closed = true;
    }
}
