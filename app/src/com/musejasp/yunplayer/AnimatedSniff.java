package com.musejasp.yunplayer;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 按文件内容判断图片是不是动图（缓存文件没有扩展名，不能靠后缀）：
 * GIF 直接认文件头；WebP 看有没有 ANIM 块；PNG 看 IDAT 之前有没有
 * acTL 块（APNG）。纯 Java，不依赖安卓 API，低版本也能安全调用。
 */
final class AnimatedSniff {
    private AnimatedSniff() {
    }

    static boolean isAnimated(File file) {
        if (file == null || !file.exists() || file.length() < 16) {
            return false;
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] head = new byte[16];
            int n = readFully(in, head);
            if (n < 16) return false;
            // GIF87a / GIF89a
            if (head[0] == 'G' && head[1] == 'I' && head[2] == 'F'
                    && head[3] == '8') {
                return true;
            }
            // RIFF....WEBP：ANIM 块在文件前部（VP8X 之后）
            if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F'
                    && head[3] == 'F' && head[8] == 'W' && head[9] == 'E'
                    && head[10] == 'B' && head[11] == 'P') {
                return scanFor(in, head, "ANIM", null, 256 * 1024);
            }
            // PNG 签名：acTL 必须出现在第一个 IDAT 之前才算 APNG
            if ((head[0] & 0xFF) == 0x89 && head[1] == 'P'
                    && head[2] == 'N' && head[3] == 'G') {
                return scanFor(in, head, "acTL", "IDAT", 4 * 1024 * 1024);
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private static int readFully(InputStream in, byte[] buf)
            throws IOException {
        int total = 0;
        while (total < buf.length) {
            int read = in.read(buf, total, buf.length - total);
            if (read < 0) break;
            total += read;
        }
        return total;
    }

    /** 从已读的 head 之后继续扫，找 target；stopAt 先出现则放弃。 */
    private static boolean scanFor(InputStream in, byte[] head,
                                   String target, String stopAt,
                                   int maxBytes) throws IOException {
        byte[] tail = head;
        int scanned = head.length;
        byte[] chunk = new byte[8192];
        while (scanned < maxBytes) {
            int read = in.read(chunk);
            if (read < 0) break;
            scanned += read;
            byte[] window = new byte[tail.length + read];
            System.arraycopy(tail, 0, window, 0, tail.length);
            System.arraycopy(chunk, 0, window, tail.length, read);
            int targetAt = indexOf(window, target);
            int stopAtPos = stopAt == null ? -1 : indexOf(window, stopAt);
            if (targetAt >= 0 && (stopAtPos < 0 || targetAt < stopAtPos)) {
                return true;
            }
            if (stopAtPos >= 0) return false;
            int keep = Math.min(3, window.length);
            tail = new byte[keep];
            System.arraycopy(window, window.length - keep, tail, 0, keep);
        }
        return false;
    }

    private static int indexOf(byte[] data, String ascii) {
        int len = ascii.length();
        outer:
        for (int i = 0; i + len <= data.length; i++) {
            for (int j = 0; j < len; j++) {
                if (data[i + j] != (byte) ascii.charAt(j)) continue outer;
            }
            return i;
        }
        return -1;
    }
}
