package com.musejasp.yunplayer;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地 HTTP 代理：把云盘 CDN 直链转成本地 127.0.0.1 地址再喂给
 * MediaPlayer / MediaMetadataRetriever。
 *
 * 原因：MediaPlayer.setDataSource(Context, Uri, headers) 只支持
 * content/file 类 Uri，给 http Uri 会报 ENOENT；不带 headers 的
 * setDataSource(String) 又没法加 Referer/UA，且 CDN 常有 302 跳转。
 * 代理负责带上 headers、跟随跳转、转发 Range（拖动进度/截帧靠它）。
 *
 * 播放时用 registerCached：拉到的数据同时写入 VideoCache 本地缓存，
 * 已缓存的区间直接从本地文件供数据，拖回去/重播不重复下载。
 */
public class LocalProxy {
    private static LocalProxy instance;
    private final Map<String, Target> targets = new ConcurrentHashMap<>();
    private final AtomicInteger counter = new AtomicInteger(0);
    private ServerSocket serverSocket;
    private int port;
    private static volatile String lastLog = "代理暂无请求";
    private static final Map<String, Integer> latestRequest =
            new ConcurrentHashMap<>();
    private static final AtomicInteger requestCounter = new AtomicInteger(0);

    private static class Target {
        String url;
        String fileId; // 非空表示走播放缓存
        long totalHint;
        int generation;
    }

    public static String getLastLog() {
        return lastLog;
    }

    private static void log(String message) {
        lastLog = message;
    }

    public static synchronized String register(String targetUrl) throws Exception {
        Target t = new Target();
        t.url = targetUrl;
        return registerTarget(t);
    }

    /** 播放专用：经代理的数据会写入本地缓存，命中缓存的区间不走网络。 */
    public static synchronized String registerCached(String targetUrl, String fileId,
                                                     String name, long total)
            throws Exception {
        VideoCache.Entry entry = VideoCache.entry(fileId, name, total);
        Target t = new Target();
        t.generation = entry.generation;
        t.url = targetUrl;
        t.fileId = fileId;
        t.totalHint = total;
        return registerTarget(t);
    }

    private static String registerTarget(Target t) throws Exception {
        if (instance == null) {
            instance = new LocalProxy();
            instance.start();
        }
        String token = "s" + instance.counter.incrementAndGet();
        instance.targets.put(token, t);
        return "http://127.0.0.1:" + instance.port + "/" + token;
    }

    private void start() throws Exception {
        serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        Thread acceptThread = new Thread(() -> {
            while (!serverSocket.isClosed()) {
                try {
                    Socket socket = serverSocket.accept();
                    Thread t = new Thread(() -> handle(socket));
                    t.setDaemon(true);
                    t.start();
                } catch (Exception e) {
                    if (serverSocket.isClosed()) break;
                }
            }
        });
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String requestLine = reader.readLine();
            if (requestLine == null) {
                socket.close();
                return;
            }
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String path = parts.length > 1 ? parts[1] : "/";
            String range = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Range")) {
                    range = line.substring(colon + 1).trim();
                }
            }
            String token = path.startsWith("/") ? path.substring(1) : path;
            int q = token.indexOf('?');
            if (q >= 0) token = token.substring(0, q);
            Target target = targets.get(token);
            log("代理收到请求 " + method + " range=" + range
                    + (target != null && target.fileId != null ? " (缓存)" : ""));
            OutputStream out = socket.getOutputStream();
            if (target == null) {
                writeSimple(out, 404, "Not Found");
                socket.close();
                return;
            }
            if (target.fileId != null) {
                serveCached(target, method, range, out);
            } else {
                proxy(target.url, method, range, out);
            }
            out.flush();
            socket.close();
        } catch (Exception ignored) {
            try {
                socket.close();
            } catch (Exception ignored2) {
            }
        }
    }

    // ---------------- 带缓存的播放 ----------------

    private void serveCached(Target target, String method, String rangeHeader,
                             OutputStream out) throws Exception {
        int myRequestId = requestCounter.incrementAndGet();
        latestRequest.put(target.fileId, myRequestId);
        VideoCache.Entry entry = VideoCache.entry(target.fileId, null, target.totalHint);
        long total = entry.total;
        if (total <= 0) {
            total = probeTotal(target.url);
            if (total > 0) {
                VideoCache.entry(target.fileId, null, total);
            } else {
                // 拿不到总长度就退回普通转发（无缓存），保证能播
                proxy(target.url, method, rangeHeader, out);
                return;
            }
        }

        long start = 0;
        long end = total - 1;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring(6).split(",")[0].trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String a = spec.substring(0, dash).trim();
                String b = spec.substring(dash + 1).trim();
                try {
                    if (a.isEmpty() && !b.isEmpty()) {
                        long suffix = Long.parseLong(b);
                        start = Math.max(0, total - suffix);
                    } else if (!a.isEmpty()) {
                        start = Long.parseLong(a);
                        if (!b.isEmpty()) end = Long.parseLong(b);
                    }
                    partial = true;
                } catch (NumberFormatException ignored) {
                    start = 0;
                    end = total - 1;
                    partial = false;
                }
            }
        }
        if (start >= total) {
            String head = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                    + "Content-Range: bytes */" + total + "\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            return;
        }
        end = Math.min(end, total - 1);

        boolean headersSent = false;
        RandomAccessFile raf = VideoCache.openData(target.fileId);
        try {
            if ("HEAD".equals(method)) {
                writeCachedHeaders(out, partial, start, end, total);
                return;
            }
            long pos = start;
            int stalls = 0;
            while (pos <= end) {
                long cachedEnd = entry.contiguousCachedFrom(pos);
                if (cachedEnd > pos) {
                    // 命中缓存：直接读本地文件，不走网络
                    if (!headersSent) {
                        writeCachedHeaders(out, partial, start, end, total);
                        headersSent = true;
                    }
                    long segEnd = Math.min(cachedEnd, end + 1);
                    raf.seek(pos);
                    byte[] buffer = new byte[65536];
                    while (pos < segEnd) {
                        int want = (int) Math.min(buffer.length, segEnd - pos);
                        int n = raf.read(buffer, 0, want);
                        if (n <= 0) break;
                        out.write(buffer, 0, n);
                        pos += n;
                    }
                    out.flush();
                    continue;
                }

                // 未缓存：向云盘分块拉取，边供播放边写缓存
                long chunkEnd = Math.min(end, pos + 4L * 1024 * 1024 - 1);
                Upstream up = openUpstream(target.url, pos, chunkEnd);
                if (up == null || up.status >= 400) {
                    if (!headersSent) {
                        writeSimple(out, up == null ? 502 : up.status,
                                reason(up == null ? 502 : up.status));
                    }
                    log("缓存代理上游失败 status=" + (up == null ? -1 : up.status)
                            + " pos=" + pos);
                    return;
                }
                if (!headersSent) {
                    writeCachedHeaders(out, partial, start, end, total);
                    headersSent = true;
                }
                long before = pos;
                pos = streamUpstream(up, raf, target, pos, end, out, myRequestId);
                if (pos < 0) {
                    // 已被更新的请求（跳转）取代，旧连接让路
                    log("旧供数连接已取消，让给新位置");
                    return;
                }
                if (pos <= before) {
                    if (++stalls >= 3) {
                        log("缓存代理拉取无进展 pos=" + pos);
                        return;
                    }
                } else {
                    stalls = 0;
                }
            }
        } finally {
            try {
                raf.close();
            } catch (Exception ignored) {
            }
            VideoCache.flush(target.fileId, target.generation);
        }
    }

    private void writeCachedHeaders(OutputStream out, boolean partial,
                                    long start, long end, long total) throws Exception {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK")
                .append("\r\n");
        head.append("Content-Type: video/mp4\r\n");
        head.append("Accept-Ranges: bytes\r\n");
        if (partial) {
            head.append("Content-Range: bytes ").append(start).append('-')
                    .append(end).append('/').append(total).append("\r\n");
        }
        head.append("Content-Length: ").append(end - start + 1).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static class Upstream {
        HttpURLConnection conn;
        InputStream in;
        int status;
        /** 流的起始字节位置：206 时为请求位置，200（忽略 Range）时为 0。 */
        long streamStart;
    }

    private Upstream openUpstream(String url, long start, long end) {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            try {
                HttpURLConnection conn =
                        (HttpURLConnection) new URL(current).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
                conn.setRequestProperty("Referer", "https://yun.139.com/");
                conn.setRequestProperty("Accept-Encoding", "identity");
                conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
                int status = conn.getResponseCode();
                if (status >= 300 && status < 400) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (location == null || location.isEmpty()) return null;
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                Upstream up = new Upstream();
                up.conn = conn;
                up.status = status;
                if (status < 400) {
                    up.in = conn.getInputStream();
                    up.streamStart = status == 206 ? start : 0;
                    String contentRange = conn.getHeaderField("Content-Range");
                    if (status == 206 && contentRange != null) {
                        // bytes <a>-<b>/<total>
                        try {
                            String a = contentRange.substring(
                                    contentRange.indexOf(' ') + 1,
                                    contentRange.indexOf('-'));
                            up.streamStart = Long.parseLong(a.trim());
                        } catch (Exception ignored) {
                        }
                    }
                }
                log("缓存代理上游 HTTP " + status + " range=" + start + "-" + end);
                return up;
            } catch (Exception e) {
                log("缓存代理连接失败：" + e.getClass().getSimpleName()
                        + " " + e.getMessage());
                return null;
            }
        }
        return null;
    }

    /**
     * 把上游流同时写进缓存和播放器 socket，返回已供到播放器的位置（下一个字节）。
     * 播放器中途断开（拖动跳转）时抛异常由上层收尾，已下载部分仍留在缓存里。
     */
    private long streamUpstream(Upstream up, RandomAccessFile raf, Target target,
                                long pos, long end, OutputStream out,
                                int myRequestId) throws Exception {
        long streamPos = up.streamStart;
        byte[] buffer = new byte[65536];
        try {
            int n;
            while ((n = up.in.read(buffer)) != -1) {
                Integer latest = latestRequest.get(target.fileId);
                if (latest != null && latest != myRequestId) {
                    return -1;
                }
                long chunkStart = streamPos;
                long chunkEnd = streamPos + n;
                // 写缓存（整段都存，哪怕在播放位置之前，如服务器忽略 Range 时）
                raf.seek(chunkStart);
                raf.write(buffer, 0, n);
                VideoCache.record(target.fileId, target.generation, chunkStart, chunkEnd);
                // 供播放器（只供 [pos, end] 内的部分）
                long outStart = Math.max(chunkStart, pos);
                long outEnd = Math.min(chunkEnd, end + 1);
                if (outEnd > outStart) {
                    out.write(buffer, (int) (outStart - chunkStart),
                            (int) (outEnd - outStart));
                    out.flush();
                    pos = outEnd;
                    if (pos > end) break;
                }
                streamPos = chunkEnd;
                if (streamPos > end && pos > end) break;
            }
            out.flush();
        } finally {
            try {
                up.in.close();
            } catch (Exception ignored) {
            }
            up.conn.disconnect();
        }
        return pos;
    }

    /** 用 1 字节 Range 探测文件总长度，失败返回 -1。 */
    private long probeTotal(String url) {
        Upstream up = openUpstream(url, 0, 0);
        if (up == null) return -1;
        try {
            String contentRange = up.conn.getHeaderField("Content-Range");
            if (contentRange != null && contentRange.contains("/")) {
                return Long.parseLong(
                        contentRange.substring(contentRange.indexOf('/') + 1).trim());
            }
            if (up.status == 200) return up.conn.getContentLengthLong();
            return -1;
        } catch (Exception e) {
            return -1;
        } finally {
            try {
                if (up.in != null) up.in.close();
            } catch (Exception ignored) {
            }
            up.conn.disconnect();
        }
    }

    // ---------------- 普通转发（截封面等） ----------------

    private void proxy(String target, String method, String range, OutputStream out)
            throws Exception {
        String current = target;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestMethod("HEAD".equals(method) ? "HEAD" : "GET");
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
            conn.setRequestProperty("Referer", "https://yun.139.com/");
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (range != null) conn.setRequestProperty("Range", range);
            int status = conn.getResponseCode();
            log("代理上游 HTTP " + status + " range=" + range);
            if (status >= 300 && status < 400) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    writeSimple(out, 502, "Bad Gateway");
                    return;
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(status).append(' ')
                    .append(reason(status)).append("\r\n");
            copyHeader(conn, head, "Content-Type", "video/mp4");
            copyHeader(conn, head, "Content-Length", null);
            copyHeader(conn, head, "Content-Range", null);
            head.append("Accept-Ranges: bytes\r\n");
            head.append("Connection: close\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (!"HEAD".equals(method) && status < 400) {
                try (InputStream in = conn.getInputStream()) {
                    byte[] buffer = new byte[65536];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        out.write(buffer, 0, n);
                    }
                } catch (Exception e) {
                    log("代理转发中断：" + e.getClass().getSimpleName()
                            + " " + e.getMessage());
                }
            }
            conn.disconnect();
            return;
        }
        writeSimple(out, 502, "Too Many Redirects");
    }

    private static void copyHeader(HttpURLConnection conn, StringBuilder head,
                                   String name, String fallback) {
        String value = conn.getHeaderField(name);
        if (value == null) value = fallback;
        if (value != null) {
            head.append(name).append(": ").append(value).append("\r\n");
        }
    }

    private static void writeSimple(OutputStream out, int status, String text)
            throws Exception {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + text + "\r\n"
                + "Content-Type: text/plain\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 416: return "Range Not Satisfiable";
            case 500: return "Internal Server Error";
            default: return "Status";
        }
    }
}
