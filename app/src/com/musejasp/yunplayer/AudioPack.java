package com.musejasp.yunplayer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 小说朗读音频包：zip 导入到 App 私有目录，按书绑定，
 * 多次导入累积合并，同名章节覆盖。纯文件逻辑，不依赖 Android，
 * 可在 JVM 上单测。
 *
 * 存储布局：&lt;base&gt;/&lt;bookKey&gt;/index.json + 音频文件（扁平）。
 * zip 约定：根目录或一层子文件夹内放 mp3/m4a/aac/wav/ogg，
 * 按文件名自然排序，标题取文件名去掉序号前缀与扩展名；
 * 可选 manifest.json（{"book":"书名","chapters":
 * [{"title":"序章","file":"001.mp3"}]}），有则按其顺序与标题。
 *
 * 大包套小包：导入时自动识别——包里是音频按小包导入；包里是若干
 * .zip 小包（根目录或子文件夹）则逐个解开合并导入同一本书；
 * 混合包（音频+内层 zip）两种都导入。递归上限 3 层防套娃炸弹，
 * 内层包损坏只跳过该包并汇总提示，其余继续。
 */
public class AudioPack {
    private static final String[] AUDIO_EXTS =
            {".mp3", ".m4a", ".aac", ".wav", ".ogg"};
    private static final long MAX_MANIFEST_BYTES = 2L * 1024 * 1024;
    /** 嵌套层数上限：外层=1，最多套到第 3 层。 */
    static final int MAX_DEPTH = 3;
    /** 全部层级条目总数上限，防条目炸弹。 */
    static final int MAX_ENTRIES = 100000;
    /** 解压时给系统留的空间余量。 */
    private static final long SPACE_RESERVE = 128L * 1024 * 1024;

    public static class Chapter {
        public String file;
        public String title;
        /** 文件名前导序号（001-… = 1），无序号为 0。 */
        public int seq;
        /** 本地可直接播的文件（导入包文件或网盘缓存），没有为 null。 */
        public File localFile;
        /** 网盘上同章的 fileId（自动抓取到时有），本地优先、网盘兜底。 */
        public String cloudFileId;
        public long cloudSize;
        /** localFile 是网盘缓存文件（而非用户导入）时为 true。 */
        public boolean cloudCached;
        public Chapter(String file, String title) {
            this.file = file;
            this.title = title;
            this.seq = parseSequence(file);
        }
    }

    /** 解析文件名前导序号：001-标题 / [001]标题 / 001.mp3 等，无则 0。 */
    public static int parseSequence(String name) {
        if (name == null) return 0;
        String s = baseName(name).trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(?:\\[(\\d{1,6})\\]|【(\\d{1,6})】"
                        + "|(\\d{1,6})(?=[-_、.．:：\\s]|$))")
                .matcher(s);
        if (!m.find()) return 0;
        String num = m.group(1) != null ? m.group(1)
                : m.group(2) != null ? m.group(2) : m.group(3);
        try {
            return Integer.parseInt(num);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public static class ImportResult {
        public int added;
        public int updated;
        public int total;
        public int skippedUnsafe;
        public int skippedEmpty;
        public int manifestMissing;
        public boolean usedManifest;
        /** manifest.json 里声明的书名（没有则 null），供导入到错书时提醒。 */
        public String manifestBook;
        /** 各层 manifest 声明的书名（去重），多内层包只提醒一次用。 */
        public List<String> manifestBooks = new ArrayList<>();
        /** 是否识别为大包（里面套了内层 zip 小包）。 */
        public boolean nested;
        /** 实际处理的内层 zip 个数。 */
        public int innerPacks;
        /** 因超过嵌套层数上限被跳过的内层 zip 个数。 */
        public int depthSkipped;
        /** 内层包失败汇总（包名+原因），其余包已继续导入。 */
        public List<String> failures = new ArrayList<>();
    }

    public interface Progress {
        void onProgress(long readBytes, int audioDone);
        /** 阶段提示，如「正在处理第 2/6 个内层包：xxx.zip」。 */
        default void onStage(String message) { }
    }

    // ---------- 路径 ----------
    public static String safeBookKey(String bookKey) {
        String k = bookKey == null ? "" : bookKey.replaceAll(
                "[^A-Za-z0-9_-]", "_");
        return k.isEmpty() ? "unknown" : k;
    }

    public static File bookDir(File base, String bookKey) {
        return new File(base, safeBookKey(bookKey));
    }

    public static File chapterFile(File base, String bookKey, String file) {
        return new File(bookDir(base, bookKey), file);
    }

    // ---------- 读取章节 ----------
    /** 读 index.json；索引损坏或缺失时扫描目录兜底，索引外的音频补在后面。 */
    public static List<Chapter> loadChapters(File base, String bookKey) {
        File dir = bookDir(base, bookKey);
        List<Chapter> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        File index = new File(dir, "index.json");
        if (index.isFile()) {
            try {
                String text = new String(readAll(index),
                        StandardCharsets.UTF_8);
                for (Chapter c : parseManifestChapters(text)) {
                    String name = sanitizeFileName(baseName(c.file));
                    if (name.isEmpty() || !isAudio(name)) continue;
                    if (!new File(dir, name).isFile()) continue;
                    if (seen.add(name)) {
                        Chapter ch = new Chapter(name,
                                c.title == null || c.title.trim().isEmpty()
                                        ? deriveTitle(name)
                                        : c.title.trim());
                        ch.localFile = new File(dir, name);
                        out.add(ch);
                    }
                }
            } catch (Exception ignored) {
                out.clear();
                seen.clear();
            }
        }
        List<String> rest = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && isAudio(f.getName())
                        && !seen.contains(f.getName())) {
                    rest.add(f.getName());
                }
            }
        }
        Collections.sort(rest, AudioPack::naturalCompare);
        for (String name : rest) {
            Chapter ch = new Chapter(name, deriveTitle(name));
            ch.localFile = new File(dir, name);
            out.add(ch);
        }
        // 全部带序号前缀时序号就是播放顺序：按文件名自然序排，
        // 顺带把旧版多包合并写错的 index 顺序自愈，不用重新导入。
        if (out.size() > 1 && allNumbered(out)) {
            Collections.sort(out,
                    (a, b) -> naturalCompare(a.file, b.file));
        }
        return out;
    }

    /** 文件名是否带序号前缀（001-标题 / 001.mp3 / [001]标题 等）。 */
    static boolean hasSequencePrefix(String name) {
        if (name == null || name.isEmpty()) return false;
        if (name.matches("^\\[\\d+\\].*") || name.matches("^【\\d+】.*")) {
            return true;
        }
        return name.matches("^\\d{1,6}([-_、.．:：\\s].*)?$");
    }

    private static boolean allNumbered(List<Chapter> chapters) {
        for (Chapter c : chapters) {
            if (!hasSequencePrefix(c.file)) return false;
        }
        return true;
    }

    public static long totalSize(File base, String bookKey) {
        long total = 0;
        File[] files = bookDir(base, bookKey).listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && isAudio(f.getName())) total += f.length();
            }
        }
        return total;
    }

    public static void deleteBook(File base, String bookKey) {
        deleteRecursively(bookDir(base, bookKey));
    }

    // ---------- 导入 ----------
    /**
     * 流式解压到暂存目录，全部成功后才合并进书目录：
     * 中途失败（损坏 zip 等）不破坏已有章节。
     */
    public static ImportResult importZip(File base, String bookKey,
            String bookTitle, InputStream rawIn, Progress progress)
            throws Exception {
        if (!base.exists() && !base.mkdirs()) {
            throw new Exception("无法创建音频包目录");
        }
        File staging = new File(base, ".staging-" + safeBookKey(bookKey)
                + "-" + System.nanoTime());
        if (!staging.mkdirs()) throw new Exception("无法创建导入临时目录");
        try {
            return doImport(base, bookKey, bookTitle, rawIn, progress,
                    staging);
        } finally {
            deleteRecursively(staging);
        }
    }

    private static ImportResult doImport(File base, String bookKey,
            String bookTitle, InputStream rawIn, Progress progress,
            File staging) throws Exception {
        ImportResult result = new ImportResult();
        // 先流式落盘再用 ZipFile 打开：ZipInputStream 对截断包会静默
        // 当成功（只导入前半截），ZipFile 校验中央目录，损坏整包拒绝，
        // 已有章节不受影响。不整包进内存，大包几百 MB 也没问题。
        File packFile = new File(staging, "pack.zip");
        CountingInputStream counting = new CountingInputStream(rawIn);
        try (OutputStream fos = new FileOutputStream(packFile)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = counting.read(buf)) > 0) {
                fos.write(buf, 0, n);
                if (progress != null) {
                    progress.onProgress(counting.count, 0);
                }
                if ((counting.count & 0xFFFFF) < 65536
                        && staging.getUsableSpace() < SPACE_RESERVE) {
                    throw new Exception("手机可用空间不足，导入已中止"
                            + "（已读取 " + (counting.count / 1048576)
                            + "MB），请先清理空间再导入");
                }
            }
        } catch (IOException e) {
            throw new Exception("读取压缩包失败：" + e.getMessage(), e);
        }
        if (packFile.length() == 0) {
            throw new Exception("压缩包是空文件");
        }
        Ctx ctx = new Ctx();
        ctx.result = result;
        ctx.progress = progress;
        ctx.staging = staging;
        ctx.readBytes = counting.count;
        // 空间预算：暂存区当前可用空间减余量，约束同时占用的解压量；
        // 累计解压量另设上限防压缩炸弹（正常嵌套约外层包的 2~3 倍）。
        ctx.maxLiveBytes = Math.max(0,
                staging.getUsableSpace() - SPACE_RESERVE);
        ctx.maxCumulativeBytes = Math.max(1024L * 1024 * 1024,
                packFile.length() * 4 + 512L * 1024 * 1024);
        processZip(ctx, packFile, 1, "外层包");
        packFile.delete();
        if (ctx.entriesSeen == 0) {
            throw new Exception("这不是有效的 zip 压缩包（没有读到任何文件）");
        }
        if (ctx.stagedSource.isEmpty()) {
            StringBuilder sb = new StringBuilder(
                    "压缩包里没有可用的音频文件"
                    + "（支持 mp3/m4a/aac/wav/ogg，"
                    + "或内含小 zip 包的大包");
            if (result.skippedUnsafe > 0) {
                sb.append("；有 ").append(result.skippedUnsafe)
                        .append(" 个路径不安全的文件被跳过");
            }
            if (result.skippedEmpty > 0) {
                sb.append("；有 ").append(result.skippedEmpty)
                        .append(" 个空音频被跳过");
            }
            if (result.depthSkipped > 0) {
                sb.append("；有 ").append(result.depthSkipped)
                        .append(" 个内层包嵌套超过 ").append(MAX_DEPTH)
                        .append(" 层被跳过");
            }
            for (String f : result.failures) {
                sb.append("\n").append(f);
            }
            throw new Exception(sb.append("）").toString());
        }
        // 合并：暂存全部就绪后才动书目录，失败不破坏已有章节
        File dir = bookDir(base, bookKey);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new Exception("无法创建这本书的音频目录");
        }
        List<Chapter> oldChapters = loadChapters(base, bookKey);
        Map<String, String> oldTitles = new HashMap<>();
        for (Chapter c : oldChapters) {
            oldTitles.put(c.file, c.title);
        }
        for (String stored : ctx.stagedSource.keySet()) {
            File from = new File(staging, stored);
            File to = new File(dir, stored);
            boolean existed = to.isFile();
            moveReplace(from, to);
            if (existed) result.updated++;
            else result.added++;
        }
        // 重建章节顺序
        Set<String> allFiles = new HashSet<>();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && isAudio(f.getName())) {
                    allFiles.add(f.getName());
                }
            }
        }
        // 全部带序号时按文件名自然序（与导入先后/内层包顺序无关，
        // 多包合并不会乱序）；未编号时保持旧顺序、本次新章节按
        // 各 manifest 顺序追加在后。manifest 标题照常生效。
        Map<String, String> titles = new HashMap<>(oldTitles);
        List<String> manifestOrder = new ArrayList<>();
        Set<String> seenManifest = new HashSet<>();
        for (Chapter mc : ctx.manifestChapters) {
            String match = matchManifestFile(mc.file, allFiles);
            if (match == null) {
                result.manifestMissing++;
                continue;
            }
            if (mc.title != null && !mc.title.trim().isEmpty()) {
                titles.put(match, mc.title.trim());
            }
            if (seenManifest.add(match)) manifestOrder.add(match);
        }
        List<String> order = new ArrayList<>();
        boolean numbered = !allFiles.isEmpty();
        for (String f : allFiles) {
            if (!hasSequencePrefix(f)) numbered = false;
        }
        if (numbered) {
            order.addAll(allFiles);
            Collections.sort(order, AudioPack::naturalCompare);
        } else {
            Set<String> placed = new HashSet<>();
            for (Chapter c : oldChapters) {
                if (allFiles.contains(c.file) && placed.add(c.file)) {
                    order.add(c.file);
                }
            }
            for (String f : manifestOrder) {
                if (placed.add(f)) order.add(f);
            }
            List<String> rest = new ArrayList<>();
            for (String f : allFiles) {
                if (!placed.contains(f)) rest.add(f);
            }
            Collections.sort(rest, AudioPack::naturalCompare);
            order.addAll(rest);
        }
        List<Chapter> chapters = new ArrayList<>();
        for (String f : order) {
            String title = titles.get(f);
            chapters.add(new Chapter(f,
                    title == null || title.isEmpty()
                            ? deriveTitle(f) : title));
        }
        writeIndex(dir, bookTitle, chapters);
        result.total = chapters.size();
        return result;
    }

    /** 一次导入的共享状态：暂存、预算、manifest 汇总、失败汇总。 */
    private static class Ctx {
        ImportResult result;
        Progress progress;
        File staging;
        long readBytes;
        /** 暂存文件名 -> 来源标识（包id|包内路径），判同名覆盖/改名用。 */
        Map<String, String> stagedSource = new LinkedHashMap<>();
        /** 各层 manifest 的章节声明，合并时统一解析标题与顺序。 */
        List<Chapter> manifestChapters = new ArrayList<>();
        int entriesSeen;
        int packSeq;
        int audioExtracted;
        long liveBytes;
        long cumulativeBytes;
        long maxLiveBytes;
        long maxCumulativeBytes;
    }

    private static class BudgetException extends Exception {
        BudgetException(String msg) { super(msg); }
    }

    /**
     * 处理一个 zip（外层 depth=1）：音频解到暂存区，内层 .zip
     * 落临时文件后递归。外层损坏抛错整包拒绝；内层损坏记入
     * failures 后继续处理其余包。返回本包（含内层）新增暂存音频数。
     */
    private static int processZip(Ctx ctx, File zipFile, int depth,
            String label) throws Exception {
        ImportResult result = ctx.result;
        int packId = ++ctx.packSeq;
        int extractedBefore = ctx.audioExtracted;
        ZipFile zip;
        try {
            zip = new ZipFile(zipFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            if (depth == 1) {
                throw new Exception("这不是有效的 zip 压缩包，"
                        + "文件可能已损坏：" + e.getMessage(), e);
            }
            result.failures.add("内层包「" + label + "」打不开，"
                    + "可能已损坏，已跳过：" + e.getMessage());
            return 0;
        }
        try {
            List<ZipEntry> audioEntries = new ArrayList<>();
            List<ZipEntry> innerEntries = new ArrayList<>();
            List<ZipEntry> manifestEntries = new ArrayList<>();
            java.util.Enumeration<? extends ZipEntry> entries =
                    zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                ctx.entriesSeen++;
                if (ctx.entriesSeen > MAX_ENTRIES) {
                    throw new BudgetException("压缩包内文件过多（超过 "
                            + MAX_ENTRIES + " 个），疑似异常包，"
                            + "导入已中止");
                }
                String name = entryName(entry);
                if (entry.isDirectory() || name.endsWith("/")) continue;
                if (isUnsafe(name)) {
                    result.skippedUnsafe++;
                    continue;
                }
                if (isHidden(name)) continue;
                String entryBase = baseName(name);
                if (entryBase.equalsIgnoreCase("manifest.json")
                        && name.split("/").length <= 2) {
                    manifestEntries.add(entry);
                } else if (isAudio(entryBase)) {
                    audioEntries.add(entry);
                } else if (entryBase.toLowerCase(Locale.ROOT)
                        .endsWith(".zip")) {
                    innerEntries.add(entry);
                }
            }
            if (!innerEntries.isEmpty()) result.nested = true;
            // manifest：外层解析失败整包拒绝（原有行为）；
            // 内层解析失败只记一笔，音频仍按文件名导入。
            for (ZipEntry entry : manifestEntries) {
                String text;
                try (InputStream in = zip.getInputStream(entry)) {
                    text = readEntryText(in, new byte[65536]);
                } catch (IOException e) {
                    if (depth == 1) {
                        throw new Exception("读取 manifest.json 失败："
                                + e.getMessage(), e);
                    }
                    result.failures.add("内层包「" + label
                            + "」的 manifest.json 读取失败，"
                            + "已按文件名导入：" + e.getMessage());
                    continue;
                }
                try {
                    ctx.manifestChapters.addAll(
                            parseManifestChapters(text));
                    result.usedManifest = true;
                    String book = parseManifestBook(text);
                    if (book != null) {
                        if (result.manifestBook == null) {
                            result.manifestBook = book;
                        }
                        if (!result.manifestBooks.contains(book)) {
                            result.manifestBooks.add(book);
                        }
                    }
                } catch (Exception e) {
                    if (depth == 1) {
                        throw new Exception("manifest.json 解析失败："
                                + e.getMessage(), e);
                    }
                    result.failures.add("内层包「" + label
                            + "」的 manifest.json 解析失败，"
                            + "已按文件名导入：" + e.getMessage());
                }
            }
            // 音频条目
            for (ZipEntry entry : audioEntries) {
                String name = entryName(entry);
                String[] segments = name.split("/");
                String sourceId = packId + "|" + name;
                String stored = uniqueStoredName(
                        segments[segments.length - 1], segments,
                        ctx.stagedSource, sourceId, packId);
                boolean replacing = ctx.stagedSource.containsKey(stored);
                File out = new File(ctx.staging, stored);
                File part = new File(ctx.staging, ".extract.part");
                long oldLen = replacing && out.isFile() ? out.length() : 0;
                long written;
                try {
                    written = extractEntry(ctx, zip, entry, part);
                } catch (BudgetException e) {
                    part.delete();
                    throw e;
                } catch (IOException e) {
                    part.delete();
                    if (depth == 1) {
                        throw new Exception("解压失败，压缩包可能已损坏："
                                + e.getMessage(), e);
                    }
                    result.failures.add("内层包「" + label + "」中「"
                            + baseName(name) + "」解压失败，"
                            + "可能已损坏，已跳过：" + e.getMessage());
                    continue;
                }
                if (written == 0) {
                    part.delete();
                    result.skippedEmpty++;
                    continue;
                }
                moveReplace(part, out);
                ctx.audioExtracted++;
                ctx.liveBytes += written - oldLen;
                ctx.stagedSource.put(stored, sourceId);
                if (ctx.progress != null) {
                    ctx.progress.onProgress(ctx.readBytes,
                            ctx.stagedSource.size());
                }
            }
            // 内层 zip 小包：逐个落临时文件递归，处理完即删
            int innerIndex = 0;
            for (ZipEntry entry : innerEntries) {
                innerIndex++;
                String name = entryName(entry);
                String innerLabel = baseName(name);
                if (depth >= MAX_DEPTH) {
                    result.depthSkipped++;
                    result.failures.add("内层包「" + innerLabel
                            + "」嵌套超过 " + MAX_DEPTH + " 层，已跳过");
                    continue;
                }
                result.innerPacks++;
                if (ctx.progress != null) {
                    ctx.progress.onStage("识别为大包，正在处理第 "
                            + innerIndex + "/" + innerEntries.size()
                            + " 个内层包：" + innerLabel);
                }
                File tmp = new File(ctx.staging,
                        ".inner-" + packId + "-" + innerIndex + ".zip");
                long tmpLen;
                try {
                    tmpLen = extractEntry(ctx, zip, entry, tmp);
                } catch (BudgetException e) {
                    tmp.delete();
                    throw e;
                } catch (IOException e) {
                    tmp.delete();
                    result.failures.add("内层包「" + innerLabel
                            + "」解压失败，可能已损坏，已跳过："
                            + e.getMessage());
                    continue;
                }
                ctx.liveBytes += tmpLen;
                int failuresBefore = result.failures.size();
                int got = processZip(ctx, tmp, depth + 1, innerLabel);
                ctx.liveBytes -= tmpLen;
                tmp.delete();
                if (got == 0
                        && result.failures.size() == failuresBefore) {
                    result.failures.add("内层包「" + innerLabel
                            + "」里没有可用的音频文件，已跳过");
                }
            }
        } finally {
            try { zip.close(); } catch (IOException ignored) { }
        }
        return ctx.audioExtracted - extractedBefore;
    }

    /**
     * 流式解压一个条目到文件并计入空间预算：同时占用量不得超过
     * 可用空间预算，累计解压量不得超过防炸弹上限。返回写入字节数。
     */
    private static long extractEntry(Ctx ctx, ZipFile zip,
            ZipEntry entry, File out) throws IOException,
            BudgetException {
        long written = 0;
        byte[] buf = new byte[65536];
        try (InputStream in = zip.getInputStream(entry);
             OutputStream fos = new FileOutputStream(out)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                written += n;
                ctx.cumulativeBytes += n;
                if (ctx.liveBytes + written > ctx.maxLiveBytes) {
                    throw new BudgetException("手机可用空间不足"
                            + "（解压需要约 "
                            + ((ctx.liveBytes + written) / 1048576)
                            + "MB 暂存空间），请先清理空间再导入");
                }
                if (ctx.cumulativeBytes > ctx.maxCumulativeBytes) {
                    throw new BudgetException("解压总量异常大（已超过 "
                            + (ctx.maxCumulativeBytes / 1048576)
                            + "MB），疑似压缩炸弹，导入已中止");
                }
                fos.write(buf, 0, n);
            }
        }
        return written;
    }

    private static String entryName(ZipEntry entry) {
        String name = entry.getName() == null ? ""
                : entry.getName().replace('\\', '/');
        while (name.startsWith("./")) name = name.substring(2);
        return name;
    }

    private static boolean isUnsafe(String name) {
        if (name.startsWith("/") || name.matches("^[A-Za-z]:.*")) {
            return true;
        }
        for (String seg : name.split("/")) {
            if (seg.equals("..")) return true;
        }
        return false;
    }

    private static boolean isHidden(String name) {
        for (String seg : name.split("/")) {
            if (seg.equals("__MACOSX")
                    || (seg.startsWith(".") && seg.length() > 1)) {
                return true;
            }
        }
        return false;
    }

    private static String matchManifestFile(String manifestFile,
            Set<String> allFiles) {
        if (manifestFile == null) return null;
        String normalized = manifestFile.replace('\\', '/');
        String base = sanitizeFileName(baseName(normalized));
        if (allFiles.contains(base)) return base;
        for (String f : allFiles) {
            if (f.equalsIgnoreCase(base)) return f;
        }
        return null;
    }

    private static void writeIndex(File dir, String bookTitle,
            List<Chapter> chapters) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"book\":").append(jsonString(
                bookTitle == null ? "" : bookTitle));
        sb.append(",\"chapters\":[");
        for (int i = 0; i < chapters.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"title\":")
                    .append(jsonString(chapters.get(i).title))
                    .append(",\"file\":")
                    .append(jsonString(chapters.get(i).file))
                    .append('}');
        }
        sb.append("]}");
        File tmp = new File(dir, "index.json.tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        File index = new File(dir, "index.json");
        moveReplace(tmp, index);
    }

    private static void moveReplace(File from, File to) throws IOException {
        if (to.exists() && !to.delete()) {
            throw new IOException("无法覆盖已有文件：" + to.getName());
        }
        if (from.renameTo(to)) return;
        try (InputStream in = new FileInputStream(from);
             OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        from.delete();
    }

    private static String readEntryText(InputStream zip, byte[] buf)
            throws IOException {
        java.io.ByteArrayOutputStream out =
                new java.io.ByteArrayOutputStream();
        int n;
        while ((n = zip.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > MAX_MANIFEST_BYTES) {
                throw new IOException("manifest.json 太大");
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static class CountingInputStream extends FilterInputStream {
        long count = 0;
        CountingInputStream(InputStream in) { super(in); }
        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }
        @Override public int read(byte[] b, int off, int len)
                throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
    }

    // ---------- 文件名 / 标题 ----------
    public static boolean isAudio(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.ROOT);
        for (String ext : AUDIO_EXTS) {
            if (n.endsWith(ext)) return true;
        }
        return false;
    }

    public static String baseName(String path) {
        if (path == null) return "";
        String p = path.replace('\\', '/');
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }

    public static String sanitizeFileName(String name) {
        if (name == null) return "";
        String s = baseName(name).replaceAll("[\\x00-\\x1F\\x7F]", "")
                .replaceAll("[/\\\\:*?\"<>|]", "_").trim();
        while (s.startsWith(".")) s = s.substring(1);
        return s.trim();
    }

    /**
     * 暂存文件名：同包内不同子文件夹同名带父文件夹名区分；
     * 不同包（大包里的多个小包/重复导入）同名视为同一章覆盖，
     * 不改名，否则序号排序和去重都会乱。
     */
    private static String uniqueStoredName(String base, String[] segments,
            Map<String, String> stagedSource, String sourceId,
            int packId) {
        String stored = sanitizeFileName(base);
        if (stored.isEmpty()) stored = "chapter.mp3";
        if (!takenBySamePack(stagedSource.get(stored), sourceId, packId)) {
            return stored;
        }
        // 同包不同子文件夹同名：带上父文件夹名区分
        if (segments.length >= 2) {
            String parent = sanitizeFileName(
                    segments[segments.length - 2]);
            if (!parent.isEmpty()) {
                String candidate = parent + "-" + stored;
                if (!takenBySamePack(stagedSource.get(candidate),
                        sourceId, packId)) {
                    return candidate;
                }
            }
        }
        int dot = stored.lastIndexOf('.');
        String stem = dot > 0 ? stored.substring(0, dot) : stored;
        String ext = dot > 0 ? stored.substring(dot) : "";
        for (int i = 2; ; i++) {
            String candidate = stem + "-" + i + ext;
            if (!takenBySamePack(stagedSource.get(candidate),
                    sourceId, packId)) {
                return candidate;
            }
        }
    }

    /** 暂存名是否已被本包的另一个条目占用（来源标识格式 包id|路径）。 */
    private static boolean takenBySamePack(String existing,
            String sourceId, int packId) {
        if (existing == null || existing.equals(sourceId)) return false;
        return existing.startsWith(packId + "|");
    }

    /** 标题 = 文件名去扩展名、去序号前缀（001- / 001_ / 001. / [001] 等）。 */
    public static String deriveTitle(String fileName) {
        String stem = baseName(fileName);
        int dot = stem.lastIndexOf('.');
        if (dot > 0) stem = stem.substring(0, dot);
        String t = stem.trim();
        t = t.replaceFirst("^\\[\\d+\\]\\s*", "");
        t = t.replaceFirst("^【\\d+】\\s*", "");
        String stripped = t.replaceFirst(
                "^0*\\d{1,5}\\s*[-_、.．:：]\\s*", "");
        if (stripped.isEmpty()) stripped = t;
        if (stripped.equals(t)) {
            String bySpace = t.replaceFirst("^0*\\d{1,5}\\s+", "");
            if (!bySpace.isEmpty()) stripped = bySpace;
        }
        return stripped.trim().isEmpty() ? stem.trim() : stripped.trim();
    }

    public static int naturalCompare(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            char ca = a.charAt(i);
            char cb = b.charAt(j);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int startA = i;
                int startB = j;
                while (i < a.length() && Character.isDigit(a.charAt(i))) i++;
                while (j < b.length() && Character.isDigit(b.charAt(j))) j++;
                String numA = stripZeros(a.substring(startA, i));
                String numB = stripZeros(b.substring(startB, j));
                if (numA.length() != numB.length()) {
                    return numA.length() - numB.length();
                }
                int cmp = numA.compareTo(numB);
                if (cmp != 0) return cmp;
            } else {
                int cmp = Character.compare(
                        Character.toLowerCase(ca), Character.toLowerCase(cb));
                if (cmp != 0) return cmp;
                i++;
                j++;
            }
        }
        return (a.length() - i) - (b.length() - j);
    }

    private static String stripZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') i++;
        return s.substring(i);
    }

    // ---------- manifest / index JSON ----------
    public static List<Chapter> parseManifestChapters(String json)
            throws Exception {
        Object root = new JsonParser(json).parse();
        if (!(root instanceof Map)) {
            throw new Exception("根节点不是对象");
        }
        Object chapters = ((Map<?, ?>) root).get("chapters");
        if (!(chapters instanceof List)) {
            throw new Exception("缺少 chapters 数组");
        }
        List<Chapter> out = new ArrayList<>();
        for (Object item : (List<?>) chapters) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) item;
            Object file = m.get("file");
            Object title = m.get("title");
            if (file == null) continue;
            out.add(new Chapter(String.valueOf(file),
                    title == null ? "" : String.valueOf(title)));
        }
        return out;
    }

    /** manifest.json 的 book 字段；缺失/类型不对返回 null，不抛错。 */
    public static String parseManifestBook(String json) {
        try {
            Object root = new JsonParser(json).parse();
            if (root instanceof Map) {
                Object book = ((Map<?, ?>) root).get("book");
                if (book != null) {
                    String s = String.valueOf(book).trim();
                    return s.isEmpty() ? null : s;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US,
                                "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }

    /** 极小 JSON 解析器，只为 manifest/index，避免依赖 org.json 以便单测。 */
    static class JsonParser {
        private final String s;
        private int pos;
        JsonParser(String s) { this.s = s == null ? "" : s; }

        Object parse() throws Exception {
            Object v = value();
            skipWs();
            if (pos != s.length()) throw error("多余内容");
            return v;
        }

        private Exception error(String msg) {
            return new Exception(msg + "（位置 " + pos + "）");
        }

        private void skipWs() {
            while (pos < s.length()
                    && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        private Object value() throws Exception {
            skipWs();
            if (pos >= s.length()) throw error("意外结束");
            char c = s.charAt(pos);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (s.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", pos)) { pos += 4; return null; }
            return number();
        }

        private Map<String, Object> object() throws Exception {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != '"') {
                    throw error("对象键必须是字符串");
                }
                String key = string();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw error("缺少冒号");
                }
                pos++;
                map.put(key, value());
                skipWs();
                if (pos >= s.length()) throw error("对象未结束");
                char c = s.charAt(pos++);
                if (c == '}') return map;
                if (c != ',') throw error("对象分隔符错误");
            }
        }

        private List<Object> array() throws Exception {
            List<Object> list = new ArrayList<>();
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(value());
                skipWs();
                if (pos >= s.length()) throw error("数组未结束");
                char c = s.charAt(pos++);
                if (c == ']') return list;
                if (c != ',') throw error("数组分隔符错误");
            }
        }

        private String string() throws Exception {
            StringBuilder sb = new StringBuilder();
            pos++;
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) break;
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) {
                                throw error("unicode 转义不完整");
                            }
                            sb.append((char) Integer.parseInt(
                                    s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: throw error("未知转义 \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw error("字符串未结束");
        }

        private Double number() throws Exception {
            int start = pos;
            while (pos < s.length()
                    && "-+0123456789.eE".indexOf(s.charAt(pos)) >= 0) {
                pos++;
            }
            if (start == pos) throw error("无法识别的值");
            try {
                return Double.parseDouble(s.substring(start, pos));
            } catch (NumberFormatException e) {
                throw error("数字不合法");
            }
        }
    }

    // ---------- 工具 ----------
    private static byte[] readAll(File file) throws IOException {
        try (InputStream in = new FileInputStream(file);
             java.io.ByteArrayOutputStream out =
                     new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursively(k);
        f.delete();
    }
}
