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
import java.util.Locale;

/**
 * 视频精彩帧：播放时一键标记时间点，缩略图存本地 highlights/，
 * 索引（视频 fileId/名称/大小/时间点）存 prefs 的 highlights_index，
 * 两者都进备份（见 Backup 白名单）。缩略图文件名是 sha1 十六进制，
 * 与封面/字幕同一套防路径穿越规则。
 */
public class Highlights {
    public static class Item {
        public String id;       // sha1(fileId|posMs)，也是缩略图文件名 stem
        public String fileId;
        public String name;
        public long size = -1;
        public int posMs;
        public long createdAt;
    }

    public interface PickListener {
        void onPick(Item item);
    }

    private static final Object LOCK = new Object();

    public static File dir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "highlights");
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
                    Context.MODE_PRIVATE).getString("highlights_index", "");
            if (json == null || json.isEmpty()) return out;
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Item item = new Item();
                    item.id = o.optString("id");
                    item.fileId = o.optString("fileId");
                    item.name = o.optString("name");
                    item.size = o.optLong("size", -1);
                    item.posMs = o.optInt("posMs", 0);
                    item.createdAt = o.optLong("createdAt", 0);
                    if (!item.id.isEmpty() && !item.fileId.isEmpty()) {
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

    public static List<Item> listFor(Context ctx, String fileId) {
        List<Item> out = new ArrayList<>();
        for (Item item : list(ctx)) {
            if (item.fileId.equals(fileId)) out.add(item);
        }
        Collections.sort(out, (a, b) -> Integer.compare(a.posMs, b.posMs));
        return out;
    }

    /**
     * 保存一帧。同一视频同一时间点重复标记只更新缩略图，不产生重复条目。
     * 调用方负责回收传入的 bitmap；本方法同步写盘，请在后台线程调用。
     */
    public static Item add(Context ctx, String fileId, String name,
                           long size, int posMs, Bitmap bitmap)
            throws Exception {
        Item item = new Item();
        item.id = MangaActivity.sha1(fileId + "|" + posMs);
        item.fileId = fileId;
        item.name = name == null ? "" : name;
        item.size = size;
        item.posMs = Math.max(0, posMs);
        item.createdAt = System.currentTimeMillis();
        Bitmap scaled = Posters.scaleToWidth(bitmap, 480);
        File target = thumbFile(ctx, item.id);
        File tmp = new File(dir(ctx), item.id + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out);
        } finally {
            if (scaled != bitmap) scaled.recycle();
        }
        if (tmp.length() == 0) {
            tmp.delete();
            throw new IllegalStateException("精彩帧保存失败（缩略图为空）");
        }
        if (target.exists()) target.delete();
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new IllegalStateException("精彩帧保存失败");
        }
        synchronized (LOCK) {
            List<Item> items = list(ctx);
            items.removeIf(old -> old.id.equals(item.id));
            items.add(item);
            saveIndex(ctx, items);
        }
        return item;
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
                o.put("fileId", item.fileId);
                o.put("name", item.name);
                o.put("size", item.size);
                o.put("posMs", item.posMs);
                o.put("createdAt", item.createdAt);
                arr.put(o);
            }
            ctx.getSharedPreferences("yunplayer", Context.MODE_PRIVATE)
                    .edit().putString("highlights_index", arr.toString())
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

    public static String formatTime(int ms) {
        int totalSec = Math.max(0, ms) / 1000;
        int h = totalSec / 3600;
        int m = (totalSec % 3600) / 60;
        int s = totalSec % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%d:%02d", m, s);
    }

    /**
     * 精彩帧列表弹窗（播放页内与视频页总览共用）：点帧回调跳转，
     * 长按确认删除并就地刷新列表。showVideoName 时每行带视频名。
     */
    public static void showList(Context ctx, String title,
                                List<Item> initial, boolean showVideoName,
                                PickListener pick) {
        final List<Item> items = new ArrayList<>(initial);
        if (items.isEmpty()) {
            Toast.makeText(ctx, "还没有精彩帧，播放时点「标记帧」添加",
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
                        Ui.dp(ctx, 96), Ui.dp(ctx, 54)));
                LinearLayout texts = new LinearLayout(ctx);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(Ui.dp(ctx, 12), 0, 0, 0);
                TextView time = new TextView(ctx);
                time.setText("▶ " + formatTime(item.posMs));
                time.setTextSize(16);
                time.setTextColor(Ui.ACCENT);
                time.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                texts.addView(time);
                if (showVideoName) {
                    TextView name = new TextView(ctx);
                    name.setText(MainActivity.stripExtension(
                            item.name == null ? "" : item.name));
                    name.setTextSize(13);
                    name.setTextColor(Ui.TEXT);
                    name.setMaxLines(2);
                    name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    texts.addView(name);
                }
                TextView hint = new TextView(ctx);
                hint.setText("点按跳到这一帧 · 长按删除");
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
        list.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            if (pick != null) pick.onPick(items.get(position));
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            Item item = items.get(position);
            new AlertDialog.Builder(ctx)
                    .setTitle("删除这一帧？")
                    .setMessage(formatTime(item.posMs) + " · "
                            + MainActivity.stripExtension(
                                    item.name == null ? "" : item.name))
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
