package com.musejasp.yunplayer;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 漫画精彩画面：与视频精彩帧同一套逻辑。阅读时一键标记当前页，
 * 缩略图存本地 manga-highlights/，索引存 prefs 的
 * manga_highlights_index，两者都进备份（见 Backup 白名单）。
 * 合并漫画按整部（merged fileId）存，条目里记清章节 fileId/名称
 * 与页 fileId/页码，总览点一条可跨章节跳回对应页。
 * 缩略图文件名是 sha1 十六进制，防路径穿越（与精彩帧一致）。
 */
public class MangaHighlights {
    public static class Item {
        public String id;          // sha1(comicId|chapterId|pageFileId)
        public String comicId;     // 整部漫画 id（合并漫画为 merge:…）
        public String comicName;
        public String chapterId;   // 章节文件夹 fileId；单本漫画同 comicId
        public String chapterName; // 单本漫画为空
        public int chapterIndex;   // 标记时的章节下标（跳转提示，实际按 chapterId 找）
        public String pageFileId;  // 页图片 fileId（跳转锚点）
        public String pageName;
        public int pageIndex;      // 标记时页码（0 起，锚点找不到时兜底）
        public long createdAt;
    }

    public interface PickListener {
        void onPick(Item item);
    }

    private static final Object LOCK = new Object();

    public static String makeId(String comicId, String chapterId,
                                String pageFileId) {
        return sha1(comicId + "|" + chapterId + "|" + pageFileId);
    }

    static String sha1(String value) {
        try {
            java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(value.getBytes(
                    java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format(java.util.Locale.ROOT,
                        "%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(value.hashCode());
        }
    }

    /** 整部标记排序：章节下标 -> 章节名 -> 页码。 */
    static void sortForComic(List<Item> items) {
        Collections.sort(items, (a, b) -> {
            int c = Integer.compare(a.chapterIndex, b.chapterIndex);
            if (c != 0) return c;
            c = a.chapterName.compareTo(b.chapterName);
            if (c != 0) return c;
            return Integer.compare(a.pageIndex, b.pageIndex);
        });
    }

    public static File dir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "manga-highlights");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File thumbFile(Context ctx, String id) {
        return new File(dir(ctx), id + ".jpg");
    }

    public static List<Item> list(Context ctx) {
        synchronized (LOCK) {
            List<Item> out = new ArrayList<>();
            String json = ctx.getSharedPreferences("yunplayer",
                    Context.MODE_PRIVATE)
                    .getString("manga_highlights_index", "");
            if (json == null || json.isEmpty()) return out;
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Item item = new Item();
                    item.id = o.optString("id");
                    item.comicId = o.optString("comicId");
                    item.comicName = o.optString("comicName");
                    item.chapterId = o.optString("chapterId");
                    item.chapterName = o.optString("chapterName");
                    item.chapterIndex = o.optInt("chapterIndex", -1);
                    item.pageFileId = o.optString("pageFileId");
                    item.pageName = o.optString("pageName");
                    item.pageIndex = o.optInt("pageIndex", 0);
                    item.createdAt = o.optLong("createdAt", 0);
                    if (!item.id.isEmpty() && !item.comicId.isEmpty()
                            && !item.pageFileId.isEmpty()) {
                        out.add(item);
                    }
                }
            } catch (Exception ignored) {
                out.clear();
            }
            Collections.sort(out, (a, b) ->
                    Long.compare(b.createdAt, a.createdAt));
            return out;
        }
    }

    /** 某部漫画的全部标记，按章节、页码顺序排（总览里顺着看）。 */
    public static List<Item> listFor(Context ctx, String comicId) {
        List<Item> out = new ArrayList<>();
        for (Item item : list(ctx)) {
            if (item.comicId.equals(comicId)) out.add(item);
        }
        sortForComic(out);
        return out;
    }

    public static boolean isMarked(Context ctx, String comicId,
                                   String chapterId, String pageFileId) {
        String id = makeId(comicId, chapterId, pageFileId);
        for (Item item : list(ctx)) {
            if (item.id.equals(id)) return true;
        }
        return false;
    }

    /**
     * 保存一页标记。同一页重复标记只更新缩略图，不产生重复条目。
     * bitmap 可为 null（图还没下载到时先存索引，缩略图占位）。
     * 调用方负责回收传入的 bitmap；同步写盘，请在后台线程调用。
     */
    public static Item add(Context ctx, Item item, Bitmap bitmap)
            throws Exception {
      synchronized (LOCK) {
        item.id = makeId(item.comicId, item.chapterId, item.pageFileId);
        if (item.createdAt <= 0) {
            item.createdAt = System.currentTimeMillis();
        }
        if (bitmap != null) {
            Bitmap scaled = Posters.scaleToWidth(bitmap, 360);
            File target = thumbFile(ctx, item.id);
            // 临时文件名带纳秒：连点/补图并发写同一标记不互相踩
            File tmp = new File(dir(ctx), item.id + "."
                    + System.nanoTime() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out);
            } finally {
                if (scaled != bitmap) scaled.recycle();
            }
            if (tmp.length() == 0) {
                tmp.delete();
                throw new IllegalStateException("精彩画面保存失败（缩略图为空）");
            }
            if (target.exists()) target.delete();
            if (!tmp.renameTo(target)) {
                tmp.delete();
                throw new IllegalStateException("精彩画面保存失败");
            }
        }
        List<Item> items = list(ctx);
        items.removeIf(old -> old.id.equals(item.id));
        items.add(item);
        saveIndex(ctx, items);
        return item;
      }
    }

    /**
     * 页表补齐后按 fileId 修正标记的真实页码：流式加载中标记
     * 存的是子集下标，总览「第 X 页」与排序会错位。
     * 请在后台线程调用。
     */
    public static void correctPageIndexes(Context ctx, String comicId,
            String chapterId, List<String> orderedPageFileIds) {
        synchronized (LOCK) {
            List<Item> items = list(ctx);
            boolean changed = false;
            for (Item item : items) {
                if (!item.comicId.equals(comicId)
                        || !item.chapterId.equals(chapterId)) {
                    continue;
                }
                int idx = orderedPageFileIds.indexOf(item.pageFileId);
                if (idx >= 0 && idx != item.pageIndex) {
                    item.pageIndex = idx;
                    changed = true;
                }
            }
            if (changed) saveIndex(ctx, items);
        }
    }

    public static void delete(Context ctx, Item item) {
        thumbFile(ctx, item.id).delete();
        synchronized (LOCK) {
            List<Item> items = list(ctx);
            items.removeIf(old -> old.id.equals(item.id));
            saveIndex(ctx, items);
        }
    }

    private static void saveIndex(Context ctx, List<Item> items) {
        try {
            JSONArray arr = new JSONArray();
            for (Item item : items) {
                JSONObject o = new JSONObject();
                o.put("id", item.id);
                o.put("comicId", item.comicId);
                o.put("comicName", item.comicName);
                o.put("chapterId", item.chapterId);
                o.put("chapterName", item.chapterName);
                o.put("chapterIndex", item.chapterIndex);
                o.put("pageFileId", item.pageFileId);
                o.put("pageName", item.pageName);
                o.put("pageIndex", item.pageIndex);
                o.put("createdAt", item.createdAt);
                arr.put(o);
            }
            ctx.getSharedPreferences("yunplayer", Context.MODE_PRIVATE)
                    .edit().putString("manga_highlights_index",
                            arr.toString())
                    .commit();
        } catch (Exception ignored) {
        }
    }

    public static Bitmap loadThumb(Context ctx, Item item) {
        File f = thumbFile(ctx, item.id);
        if (!f.exists() || f.length() == 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 2;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), options);
    }

    /** 列表行副标题：章节 · 第 X 页（单本漫画只写页码）。 */
    public static String positionLabel(Item item) {
        String page = "第 " + (item.pageIndex + 1) + " 页";
        if (item.chapterName == null || item.chapterName.isEmpty()) {
            return page;
        }
        return item.chapterName + " · " + page;
    }

    /**
     * 精彩画面列表弹窗（阅读器内与书架总览共用）：点一条回调跳转，
     * 长按确认删除并就地刷新。showComicName 时每行带漫画名。
     * 缩略图只读本地已存的，不为列表触发下载。
     */
    public static void showList(Context ctx, String title,
                                List<Item> initial, boolean showComicName,
                                PickListener pick) {
        showList(ctx, title, initial, showComicName, pick, null);
    }

    public static void showList(Context ctx, String title,
                                List<Item> initial, boolean showComicName,
                                PickListener pick, Runnable onDismiss) {
        final List<Item> items = new ArrayList<>(initial);
        if (items.isEmpty()) {
            Toast.makeText(ctx, "还没有精彩画面，看漫画时点「✦ 标记」添加",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        ListView list = new ListView(ctx);
        list.setDivider(new android.graphics.drawable.ColorDrawable(
                android.graphics.Color.parseColor("#3A4656")));
        list.setDividerHeight(Math.max(1, Ui.dp(ctx, 1) / 2));
        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Object getItem(int p) { return items.get(p); }
            @Override public long getItemId(int p) { return p; }
            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                Item item = items.get(position);
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(Ui.dp(ctx, 14), Ui.dp(ctx, 10),
                        Ui.dp(ctx, 14), Ui.dp(ctx, 10));
                ImageView thumb = new ImageView(ctx);
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setBackground(Ui.rounded(Ui.CARD_LIGHT, 8, ctx));
                Bitmap bitmap = loadThumb(ctx, item);
                if (bitmap != null) thumb.setImageBitmap(bitmap);
                row.addView(thumb, new LinearLayout.LayoutParams(
                        Ui.dp(ctx, 60), Ui.dp(ctx, 80)));
                LinearLayout texts = new LinearLayout(ctx);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(Ui.dp(ctx, 12), 0, 0, 0);
                TextView pos = new TextView(ctx);
                pos.setText("✦ " + positionLabel(item));
                pos.setTextSize(15);
                pos.setTextColor(Ui.ACCENT);
                pos.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                pos.setMaxLines(2);
                pos.setEllipsize(android.text.TextUtils.TruncateAt.END);
                texts.addView(pos);
                if (showComicName) {
                    TextView name = new TextView(ctx);
                    name.setText(item.comicName == null ? ""
                            : item.comicName);
                    name.setTextSize(13);
                    name.setTextColor(Ui.TEXT);
                    name.setMaxLines(2);
                    name.setEllipsize(
                            android.text.TextUtils.TruncateAt.END);
                    texts.addView(name);
                }
                TextView hint = new TextView(ctx);
                hint.setText("点按跳到这一页 · 长按删除");
                hint.setTextSize(11);
                hint.setTextColor(Ui.MUTED);
                texts.addView(hint);
                row.addView(texts, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                return row;
            }
        };
        list.setAdapter(adapter);
        AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle(title)
                .setView(list)
                .setNegativeButton("关闭", null)
                .create();
        if (onDismiss != null) {
            dialog.setOnDismissListener(d -> onDismiss.run());
        }
        list.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            if (pick != null) pick.onPick(items.get(position));
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            Item item = items.get(position);
            new AlertDialog.Builder(ctx)
                    .setTitle("删除这一页标记？")
                    .setMessage(positionLabel(item) + " · "
                            + (item.comicName == null ? ""
                                    : item.comicName))
                    .setPositiveButton("删除", (d, w) -> {
                        delete(ctx, item);
                        items.remove(position);
                        adapter.notifyDataSetChanged();
                        if (items.isEmpty()) dialog.dismiss();
                        Toast.makeText(ctx, "已删除", Toast.LENGTH_SHORT)
                                .show();
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return true;
        });
        dialog.show();
    }
}
