package com.musejasp.yunplayer;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/**
 * 「随机来一部」弹窗：调用方给出候选池（已按未看/未读优先筛好，
 * 没有未看时传全库），这里负责抽选、避开上次抽中的、展示封面+名称，
 * 「换一个」重抽、「就看它」打开。封面由调用方通过 coverLoader 填
 * （视频海报/漫画封面/小说封面各自的加载逻辑，含异步回填的 tag 校验）。
 */
public class RandomPicker {
    public static class Candidate {
        public String id;
        public String name;
        public String subtitle;
        public Consumer<ImageView> coverLoader;
        public Runnable onOpen;

        public Candidate(String id, String name, String subtitle,
                         Consumer<ImageView> coverLoader, Runnable onOpen) {
            this.id = id;
            this.name = name;
            this.subtitle = subtitle;
            this.coverLoader = coverLoader;
            this.onOpen = onOpen;
        }
    }

    private static final Random RANDOM = new Random();

    /**
     * @param lastKey prefs 键名（每页一个，如 random_last_video），
     *                记住上次抽中的 id，下次抽选排除它（池里只剩它时除外）
     * @param poolNote 池子说明，如「未看优先 · 共 12 部未看」
     */
    public static void show(Context ctx, String title, String lastKey,
                            String poolNote, List<Candidate> pool) {
        if (pool == null || pool.isEmpty()) {
            Toast.makeText(ctx, "还没有可抽的内容，先刷新一下列表",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        SharedPreferences prefs = ctx.getSharedPreferences("yunplayer",
                Context.MODE_PRIVATE);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(Ui.dp(ctx, 20), Ui.dp(ctx, 12),
                Ui.dp(ctx, 20), Ui.dp(ctx, 4));
        ImageView cover = new ImageView(ctx);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackground(Ui.rounded(Ui.CARD_LIGHT, 14, ctx));
        box.addView(cover, new LinearLayout.LayoutParams(
                Ui.dp(ctx, 190), Ui.dp(ctx, 250)));
        TextView nameView = new TextView(ctx);
        nameView.setTextSize(18);
        nameView.setTextColor(Ui.TEXT);
        nameView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        nameView.setGravity(Gravity.CENTER);
        nameView.setMaxLines(3);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameView.setPadding(0, Ui.dp(ctx, 14), 0, 0);
        box.addView(nameView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView subView = new TextView(ctx);
        subView.setTextSize(13);
        subView.setTextColor(Ui.MUTED);
        subView.setGravity(Gravity.CENTER);
        subView.setPadding(0, Ui.dp(ctx, 6), 0, 0);
        box.addView(subView);
        TextView noteView = new TextView(ctx);
        noteView.setText(poolNote);
        noteView.setTextSize(12);
        noteView.setTextColor(Ui.ACCENT);
        noteView.setGravity(Gravity.CENTER);
        noteView.setPadding(0, Ui.dp(ctx, 4), 0, 0);
        box.addView(noteView);

        final Candidate[] current = new Candidate[1];
        Runnable draw = () -> {
            String last = prefs.getString(lastKey, null);
            List<Candidate> choices = new ArrayList<>();
            for (Candidate c : pool) {
                if (last == null || !last.equals(c.id)) choices.add(c);
            }
            if (choices.isEmpty()) choices.addAll(pool);
            Candidate picked = choices.get(RANDOM.nextInt(choices.size()));
            current[0] = picked;
            prefs.edit().putString(lastKey, picked.id).apply();
            nameView.setText(picked.name);
            subView.setText(picked.subtitle == null ? "" : picked.subtitle);
            cover.setImageBitmap(null);
            if (picked.coverLoader != null) {
                picked.coverLoader.accept(cover);
            }
        };
        draw.run();

        AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("就看它", (d, w) -> {
                    if (current[0] != null && current[0].onOpen != null) {
                        current[0].onOpen.run();
                    }
                })
                .setNeutralButton("换一个", null)
                .setNegativeButton("关闭", null)
                .create();
        dialog.show();
        // 中性按钮默认点完就关，改成重抽不关
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener(v -> draw.run());
    }
}
