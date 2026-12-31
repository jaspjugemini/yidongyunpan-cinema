package com.musejasp.yunplayer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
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
import java.util.function.BooleanSupplier;

/**
* 网盘小说音频自动抓取：按固定位置契约在云盘里找一本书的音频文件夹，
* 不用用户选文件夹、不用导入 zip。
*
* 位置契约（依次尝试）：
* splarrow/小说音频/&lt;书名&gt;
* 小说音频/&lt;书名&gt;
* 书名文件夹精确名找不到时，在两个「小说音频」目录下做唯一模糊匹配
* （去标点空格后互为包含，且只有一个候选才用，避免认错书）。
* 文件夹里 mp3/m4a 等音频按文件名前导序号排序，001 = 第一章。
*
* 找到的清单落盘为 manifest（base/&lt;bookKey&gt;/manifest.json），
* 章节缓存文件放 base/&lt;bookKey&gt;/cache/，与本地导入音频包
* （audio-packs/）分开存：本地导入优先播，网盘章流式起播+后台缓存，
* 删除本地导入不会误删网盘清单与缓存，空结果/查找失败绝不覆盖旧清单。
*
* 纯 Java（云盘列表走 Lister 接口注入），可在 JVM 上单测。
*/
public class CloudAudio {
/** 云盘条目（与 YunClient.Entry 解耦，便于单测）。 */
public static class Entry {
public String id;
public String name;
public boolean folder;
public long size;
public String updatedAt;

public Entry(String id, String name, boolean folder, long size,
String updatedAt) {
this.id = id;
this.name = name;
this.folder = folder;
this.size = size;
this.updatedAt = updatedAt;
}
}

public interface Lister {
List<Entry> list(String parentId) throws Exception;
}

public static class Remote {
public String fileId;
public String file;
public String title;
public long size;
public int seq;
}

public static class Result {
/** 命中的云盘路径，如 splarrow/小说音频/<书名>。 */
public String path = "";
public String folderId = "";
public List<Remote> chapters = new ArrayList<>();
/** 实际找过的位置与结果，找不到/失败时给用户看。 */
public List<String> tried = new ArrayList<>();
}

public static class CancelledException extends Exception {
CancelledException() { super("已取消");}
}

// ---------- 定位 ----------
public static Result resolve(Lister lister, String bookTitle)
throws Exception {
String title = bookTitle == null? "": bookTitle.trim();
Result result = new Result();
if (title.isEmpty()) {
result.tried.add("书名为空，没法按书名找音频文件夹");
return result;
}
Map<String, List<Entry>> listingCache = new HashMap<>();
List<String> errors = new ArrayList<>();
String[][] exactPaths = {
{"splarrow", "小说音频", title},
{"小说音频", title},
};
for (String[] path: exactPaths) {
try {
Entry folder = walk(lister, listingCache, path);
if (folder == null) {
result.tried.add(join(path) + "（没有这个文件夹）");
continue;
}
List<Remote> chapters = listAudio(
lister, listingCache, folder.id);
if (!chapters.isEmpty()) {
result.path = join(path);
result.folderId = folder.id;
result.chapters = chapters;
return result;
}
result.tried.add(join(path)
+ "（文件夹在，里面还没有音频文件）");
} catch (Exception e) {
errors.add(join(path) + "：" + msg(e));
result.tried.add(join(path) + "（读取失败：" + msg(e) + "）");
}
}
// 模糊兜底：书名文件夹可能带后缀/简称，只认唯一候选
String[][] parents = {
{"splarrow", "小说音频"},
{"小说音频"},
};
for (String[] parent: parents) {
try {
Entry parentFolder = walk(lister, listingCache, parent);
if (parentFolder == null) continue;
List<Entry> matches = new ArrayList<>();
for (Entry e: listCached(lister, listingCache,
parentFolder.id)) {
if (e.folder && titleMatches(title, e.name)) {
matches.add(e);
}
}
if (matches.size()!= 1) {
if (matches.size() > 1) {
result.tried.add(join(parent) + " 下有 "
+ matches.size()
+ " 个名字相近的文件夹，不敢乱认");
}
continue;
}
Entry folder = matches.get(0);
if (folder.name.trim().equals(title)) continue; // 精确已试过
List<Remote> chapters = listAudio(
lister, listingCache, folder.id);
if (!chapters.isEmpty()) {
result.path = join(parent) + "/" + folder.name;
result.folderId = folder.id;
result.chapters = chapters;
return result;
}
result.tried.add(join(parent) + "/" + folder.name
+ "（名字相近，里面还没有音频文件）");
} catch (Exception e) {
errors.add(join(parent) + "：" + msg(e));
}
}
if (!errors.isEmpty() && result.tried.stream()
.noneMatch(t -> t.contains("没有这个文件夹")
|| t.contains("还没有音频"))) {
// 全是读取错误（网络/授权），与「确实没有」区分开抛给上层
throw new Exception("读取网盘目录失败："
+ String.join("；", errors));
}
return result;
}

/** 在用户选定的「小说音频」根文件夹下按书名找子文件夹（精确+唯一模糊）。 */
public static Result resolveIn(Lister lister, String rootId,
String rootPath, String bookTitle) throws Exception {
Result result = new Result();
String title = bookTitle == null ? "" : bookTitle.trim();
Map<String, List<Entry>> cache = new HashMap<>();
List<Entry> children = listCached(lister, cache, rootId);
Entry exact = null;
List<Entry> fuzzy = new ArrayList<>();
for (Entry e : children) {
if (!e.folder || e.name == null) continue;
if (e.name.trim().equalsIgnoreCase(title)) exact = e;
else if (titleMatches(title, e.name)) fuzzy.add(e);
}
Entry folder = exact;
if (folder == null && fuzzy.size() == 1) folder = fuzzy.get(0);
if (folder == null) {
result.tried.add(rootPath + "/" + title + "（"
+ (fuzzy.size() > 1
? "有 " + fuzzy.size() + " 个名字相近的文件夹，不敢乱认"
: "没有这个文件夹") + "）");
return result;
}
List<Remote> chapters = listAudio(lister, cache, folder.id);
if (chapters.isEmpty()) {
result.tried.add(rootPath + "/" + folder.name
+ "（文件夹在，里面还没有音频文件）");
return result;
}
result.path = rootPath + "/" + folder.name;
result.folderId = folder.id;
result.chapters = chapters;
return result;
}

/** 手动对应：直接把指定文件夹当这本书的音频文件夹。 */
public static Result resolveFolder(Lister lister, String folderId,
String path) throws Exception {
Result result = new Result();
result.chapters = listAudio(lister, new HashMap<>(), folderId);
if (result.chapters.isEmpty()) {
result.tried.add(path + "（里面还没有音频文件）");
return result;
}
result.path = path;
result.folderId = folderId;
return result;
}

/** 清掉一本书的网盘音频缓存（保留清单，之后可重新流式/缓存）。 */
public static long clearCache(File base, String bookKey) {
long freed = 0;
File[] files = new File(bookDir(base, bookKey), "cache").listFiles();
if (files != null) {
for (File f : files) {
if (f.isFile()) {
long len = f.length();
if (f.delete()) freed += len;
}
}
}
return freed;
}

private static Entry walk(Lister lister,
Map<String, List<Entry>> cache, String[] path)
throws Exception {
String parentId = "/";
Entry current = null;
for (String segment: path) {
current = null;
for (Entry e: listCached(lister, cache, parentId)) {
if (e.folder && e.name!= null
&& e.name.trim().equalsIgnoreCase(segment)) {
current = e;
break;
}
}
if (current == null) return null;
parentId = current.id;
}
return current;
}

private static List<Entry> listCached(Lister lister,
Map<String, List<Entry>> cache, String parentId)
throws Exception {
List<Entry> hit = cache.get(parentId);
if (hit!= null) return hit;
List<Entry> entries = lister.list(parentId);
if (entries == null) entries = new ArrayList<>();
cache.put(parentId, entries);
return entries;
}

private static List<Remote> listAudio(Lister lister,
Map<String, List<Entry>> cache, String folderId)
throws Exception {
List<Remote> out = new ArrayList<>();
Set<String> seenIds = new HashSet<>();
for (Entry e: listCached(lister, cache, folderId)) {
if (e.folder || e.name == null ||!AudioPack.isAudio(e.name)) {
continue;
}
// 大小为 0 多半是还没传完的占位，不当一章
if (e.size == 0) continue;
if (e.id!= null &&!e.id.isEmpty() &&!seenIds.add(e.id)) {
continue;
}
Remote r = new Remote();
r.fileId = e.id;
r.file = e.name;
r.title = AudioPack.deriveTitle(e.name);
r.size = e.size;
r.seq = AudioPack.parseSequence(e.name);
out.add(r);
}
// 同序号重复上传（同章传了两份）：留更新的那份，
// updatedAt 字符串可比大小时比它，否则留大的
Map<Integer, Remote> bySeq = new LinkedHashMap<>();
List<Remote> unnumbered = new ArrayList<>();
for (Remote r: out) {
if (r.seq <= 0) {
unnumbered.add(r);
continue;
}
Remote old = bySeq.get(r.seq);
if (old == null || r.size > old.size) bySeq.put(r.seq, r);
}
List<Remote> deduped = new ArrayList<>(bySeq.values());
deduped.addAll(unnumbered);
sortRemotes(deduped);
return deduped;
}

static void sortRemotes(List<Remote> chapters) {
Collections.sort(chapters, (a, b) -> {
int sa = a.seq > 0? a.seq: Integer.MAX_VALUE;
int sb = b.seq > 0? b.seq: Integer.MAX_VALUE;
if (sa!= sb) return Integer.compare(sa, sb);
return AudioPack.naturalCompare(a.file, b.file);
});
}

static boolean titleMatches(String bookTitle, String folderName) {
String a = normalize(bookTitle);
String b = normalize(folderName);
if (a.isEmpty() || b.isEmpty()) return false;
if (a.equals(b)) return true;
// 互为包含且短的一方至少 4 字，避免短名误认
String shorter = a.length() <= b.length()? a: b;
return shorter.length() >= 4
&& (a.contains(b) || b.contains(a));
}

static String normalize(String s) {
if (s == null) return "";
return s.replaceAll("[\\s《》\\[\\]（）()\\-_—·:：,，.。!！?？]",
"").toLowerCase(Locale.ROOT);
}

private static String join(String[] path) {
return String.join("/", path);
}

private static String msg(Exception e) {
String m = e.getMessage();
return m == null || m.isEmpty()
? e.getClass().getSimpleName(): m;
}

// ---------- 清单落盘 ----------
public static File bookDir(File base, String bookKey) {
return new File(base, AudioPack.safeBookKey(bookKey));
}

public static File cacheFile(File base, String bookKey, String file) {
return new File(new File(bookDir(base, bookKey), "cache"),
AudioPack.sanitizeFileName(file));
}

public static boolean isCached(File file, long size) {
return file!= null && file.isFile() && file.length() > 0
&& (size <= 0 || file.length() == size);
}

/** 只在找到章节时写；空结果绝不覆盖旧清单。 */
public static void saveManifest(File base, String bookKey,
Result result) throws IOException {
if (result == null || result.chapters.isEmpty()) return;
File dir = bookDir(base, bookKey);
if (!dir.exists() &&!dir.mkdirs()) {
throw new IOException("无法创建网盘音频清单目录");
}
StringBuilder sb = new StringBuilder();
sb.append("{\"path\":").append(AudioPack.jsonString(result.path));
sb.append(",\"folderId\":")
.append(AudioPack.jsonString(result.folderId));
sb.append(",\"updatedAt\":").append(System.currentTimeMillis());
sb.append(",\"chapters\":[");
for (int i = 0; i < result.chapters.size(); i++) {
Remote r = result.chapters.get(i);
if (i > 0) sb.append(',');
sb.append("{\"fileId\":")
.append(AudioPack.jsonString(
r.fileId == null? "": r.fileId));
sb.append(",\"file\":").append(AudioPack.jsonString(r.file));
sb.append(",\"title\":")
.append(AudioPack.jsonString(r.title));
sb.append(",\"size\":").append(r.size);
sb.append(",\"seq\":").append(r.seq);
sb.append('}');
}
sb.append("]}");
File tmp = new File(dir, "manifest.json.tmp");
try (OutputStream out = new FileOutputStream(tmp)) {
out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
}
File target = new File(dir, "manifest.json");
if (target.exists() &&!target.delete()) {
throw new IOException("无法覆盖网盘音频清单");
}
if (!tmp.renameTo(target)) {
throw new IOException("保存网盘音频清单失败");
}
}

/** 读清单；没有/损坏返回 null（上层当作还没找到，不报错）。 */
public static Result loadManifest(File base, String bookKey) {
File file = new File(bookDir(base, bookKey), "manifest.json");
if (!file.isFile()) return null;
try {
String text;
try (InputStream in = new FileInputStream(file)) {
java.io.ByteArrayOutputStream out =
new java.io.ByteArrayOutputStream();
byte[] buf = new byte[32768];
int n;
while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
text = new String(out.toByteArray(),
StandardCharsets.UTF_8);
}
Object root = new AudioPack.JsonParser(text).parse();
if (!(root instanceof Map)) return null;
Map<?,?> map = (Map<?,?>) root;
Result result = new Result();
result.path = str(map.get("path"));
result.folderId = str(map.get("folderId"));
Object chapters = map.get("chapters");
if (!(chapters instanceof List)) return null;
for (Object item: (List<?>) chapters) {
if (!(item instanceof Map)) continue;
Map<?,?> m = (Map<?,?>) item;
Remote r = new Remote();
r.fileId = str(m.get("fileId"));
r.file = str(m.get("file"));
r.title = str(m.get("title"));
r.size = num(m.get("size"));
r.seq = (int) num(m.get("seq"));
if (r.seq <= 0) r.seq = AudioPack.parseSequence(r.file);
if (r.title.isEmpty()) {
r.title = AudioPack.deriveTitle(r.file);
}
if (!r.file.isEmpty() &&!r.fileId.isEmpty()
&& AudioPack.isAudio(r.file)) {
result.chapters.add(r);
}
}
if (result.chapters.isEmpty()) return null;
sortRemotes(result.chapters);
return result;
} catch (Exception e) {
return null;
}
}

private static String str(Object o) {
return o == null? "": String.valueOf(o);
}

private static long num(Object o) {
if (o instanceof Number) return ((Number) o).longValue();
try {
return Long.parseLong(String.valueOf(o));
} catch (Exception e) {
return 0;
}
}

// ---------- 与本地导入合并 ----------
/**
* 统一章节列表：本地导入与网盘章按序号（无序号按文件名/标题）
* 去重合并，本地文件优先播，网盘信息挂在同一章上作兜底；
* 只有网盘的章带 cloudFileId，已缓存的 localFile 指向缓存文件。
*/
public static List<AudioPack.Chapter> merge(
List<AudioPack.Chapter> local, Result cloud,
File cloudBase, String bookKey) {
List<AudioPack.Chapter> out = new ArrayList<>();
if (local!= null) out.addAll(local);
if (cloud!= null) {
for (Remote r: cloud.chapters) {
AudioPack.Chapter match = null;
for (AudioPack.Chapter c: out) {
if (r.seq > 0 && c.seq == r.seq) {
match = c;
break;
}
}
if (match == null) {
for (AudioPack.Chapter c: out) {
if (c.file.equalsIgnoreCase(r.file)
|| normalize(c.title)
.equals(normalize(r.title))) {
match = c;
break;
}
}
}
File cached = cacheFile(cloudBase, bookKey, r.file);
boolean cachedOk = isCached(cached, r.size);
if (match!= null) {
match.cloudFileId = r.fileId;
match.cloudSize = r.size;
if (match.localFile == null && cachedOk) {
match.localFile = cached;
match.cloudCached = true;
}
} else {
AudioPack.Chapter c =
new AudioPack.Chapter(r.file, r.title);
c.seq = r.seq;
c.cloudFileId = r.fileId;
c.cloudSize = r.size;
if (cachedOk) {
c.localFile = cached;
c.cloudCached = true;
}
out.add(c);
}
}
}
boolean anySeq = false;
for (AudioPack.Chapter c: out) {
if (c.seq > 0) anySeq = true;
}
if (anySeq) {
// 稳定排序：有序号按序号，无序号保持原相对顺序排在后面
Collections.sort(out, (a, b) -> {
int sa = a.seq > 0? a.seq: Integer.MAX_VALUE;
int sb = b.seq > 0? b.seq: Integer.MAX_VALUE;
if (sa!= sb) return Integer.compare(sa, sb);
if (a.seq > 0) {
return AudioPack.naturalCompare(a.file, b.file);
}
return 0;
});
}
return out;
}

public static int cachedCount(List<AudioPack.Chapter> chapters) {
int n = 0;
for (AudioPack.Chapter c: chapters) {
if (c.cloudCached) n++;
}
return n;
}

public static long cacheSize(File base, String bookKey) {
long total = 0;
File[] files = new File(bookDir(base, bookKey), "cache")
.listFiles();
if (files!= null) {
for (File f: files) {
if (f.isFile() && AudioPack.isAudio(f.getName())) {
total += f.length();
}
}
}
return total;
}

// ---------- 章节下载缓存 ----------
/**
* 把一章下载到缓存文件：.part 断点续传（Range），候选直链逐条试，
* 限速避免抢流式播放带宽，大小校验通过才改名为正式缓存。
* 取消时保留.part，下次接着下。错误信息只带主机名不带完整直链。
*/
public static void download(List<String> urls, long size, File dest,
long maxBytesPerSec, BooleanSupplier shouldContinue)
throws Exception {
if (isCached(dest, size)) return;
File dir = dest.getParentFile();
if (dir!= null &&!dir.exists() &&!dir.mkdirs()) {
throw new IOException("无法创建网盘音频缓存目录");
}
File part = new File(dir, dest.getName() + ".part");
if (size > 0 && part.isFile() && part.length() > size) {
part.delete();
}
if (size > 0 && part.isFile() && part.length() == size) {
moveReplace(part, dest);
return;
}
Exception last = null;
for (int i = 0; i < urls.size(); i++) {
try {
downloadFrom(urls.get(i), size, part, maxBytesPerSec,
shouldContinue);
if (size > 0 && part.length()!= size) {
throw new IOException("下载不完整：拿到 "
+ part.length() + " / " + size + " 字节");
}
if (part.length() == 0) {
throw new IOException("下载到空文件");
}
moveReplace(part, dest);
return;
} catch (CancelledException e) {
throw e;
} catch (Exception e) {
last = new Exception("直链 " + (i + 1) + "/"
+ urls.size() + "（" + hostOf(urls.get(i))
+ "）：" + msg(e), e);
}
}
throw last == null? new Exception("没有可用的下载直链"): last;
}

private static void downloadFrom(String url, long size, File part,
long maxBytesPerSec, BooleanSupplier shouldContinue)
throws Exception {
long have = part.isFile()? part.length(): 0;
HttpURLConnection conn =
(HttpURLConnection) new URL(url).openConnection();
conn.setConnectTimeout(15000);
conn.setReadTimeout(60000);
conn.setRequestProperty("User-Agent",
"Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
+ "AppleWebKit/537.36 Chrome/120 Safari/537.36");
conn.setRequestProperty("Referer", "https://yun.139.com/");
conn.setRequestProperty("Accept-Encoding", "identity");
if (have > 0) {
conn.setRequestProperty("Range", "bytes=" + have + "-");
}
int code = conn.getResponseCode();
boolean append = false;
if (have > 0 && code == 206) {
append = true;
} else if (code >= 200 && code < 300) {
// 服务端不理 Range 回整文件：从头写，不能拼在半截后面
have = 0;
} else if (code == 416 && size > 0 && have == size) {
return;
} else {
conn.disconnect();
throw new IOException("HTTP " + code);
}
long windowStart = System.currentTimeMillis();
long windowBytes = 0;
try (InputStream in = conn.getInputStream();
RandomAccessFile raf = new RandomAccessFile(part, "rw")) {
raf.setLength(have);
raf.seek(have);
byte[] buf = new byte[65536];
int n;
while ((n = in.read(buf)) > 0) {
if (shouldContinue!= null
&&!shouldContinue.getAsBoolean()) {
throw new CancelledException();
}
raf.write(buf, 0, n);
if (maxBytesPerSec > 0) {
windowBytes += n;
long elapsed = System.currentTimeMillis()
- windowStart;
long allowed = maxBytesPerSec * elapsed / 1000;
if (windowBytes > allowed + maxBytesPerSec) {
long sleepMs = (windowBytes - allowed) * 1000
/ maxBytesPerSec;
if (sleepMs > 0) {
Thread.sleep(Math.min(sleepMs, 2000));
}
}
if (elapsed > 5000) {
windowStart = System.currentTimeMillis();
windowBytes = 0;
}
}
}
} finally {
conn.disconnect();
}
if (append && size > 0 && part.length() > size) {
// Range 回的数据比预期多：文件已不可信，删掉重下
part.delete();
throw new IOException("续传数据超出文件大小，已丢弃重下");
}
}

private static void moveReplace(File from, File to) throws IOException {
if (to.exists() &&!to.delete()) {
throw new IOException("无法覆盖缓存文件：" + to.getName());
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

static String hostOf(String url) {
try {
String host = new URL(url).getHost();
return host == null? "?": host;
} catch (Exception e) {
return "?";
}
}
}
