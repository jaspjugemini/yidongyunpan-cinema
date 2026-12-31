package com.musejasp.yunplayer;

import java.util.ArrayList;
import java.util.List;

/**
 * 小说阅读器章节拼接窗口的纯逻辑：把窗口内若干章拼成一段文本
 * （章标题分隔 + 正文），并提供字符偏移 <-> 章节/章内比例的换算。
 * 阅读器只渲染窗口内的章（上一章+当前章+下一章起步，滑动时
 * 增删），不把整本书塞进一个 TextView。无 Android 依赖，可单测。
 */
public class NovelWindow {
    public static class Block {
        public int chapter;    // 章节下标
        public int titleStart; // 标题在拼接文本中的偏移
        public int titleEnd;
        public int bodyStart;  // 正文偏移（显示文本内）
        public int bodyEnd;
        public int bodyLead;   // 显示时剥掉的章标题行长度，
                              // 朗读段偏移减 bodyLead 才是显示偏移
    }

    public static class Rendered {
        public String text;
        public List<Block> blocks = new ArrayList<>();
    }

    public static final String END_MARKER = "—— 全书完 ——";

    /**
     * 拼接窗口文本。titles/bodies 与 chapters 一一对应（窗口内顺序），
     * endMarker 为 true 时文末加「全书完」（窗口已含最后一章）。
     */
    public static Rendered render(List<Integer> chapters,
                                  List<String> titles,
                                  List<String> bodies,
                                  boolean endMarker) {
        return render(chapters, titles, bodies, null, endMarker);
    }

    public static Rendered render(List<Integer> chapters,
                                  List<String> titles,
                                  List<String> bodies,
                                  List<Integer> bodyLeads,
                                  boolean endMarker) {
        Rendered out = new Rendered();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chapters.size(); i++) {
            if (i > 0) sb.append("\n\n");
            Block block = new Block();
            block.chapter = chapters.get(i);
            block.titleStart = sb.length();
            sb.append(titles.get(i));
            block.titleEnd = sb.length();
            sb.append("\n\n");
            block.bodyStart = sb.length();
            sb.append(bodies.get(i));
            block.bodyEnd = sb.length();
            block.bodyLead = bodyLeads != null && i < bodyLeads.size()
                    ? bodyLeads.get(i) : 0;
            out.blocks.add(block);
        }
        if (endMarker) {
            sb.append("\n\n").append(END_MARKER);
        }
        out.text = sb.toString();
        return out;
    }

    /** 字符偏移落在哪个块（标题区归该章；块间空行归前一章）。 */
    public static int blockIndexAt(List<Block> blocks, int offset) {
        int idx = 0;
        for (int i = 0; i < blocks.size(); i++) {
            if (offset >= blocks.get(i).titleStart) idx = i;
            else break;
        }
        return idx;
    }

    public static Block blockForChapter(List<Block> blocks, int chapter) {
        for (Block block : blocks) {
            if (block.chapter == chapter) return block;
        }
        return null;
    }

    /** 章内比例（0..1）：标题区为 0，正文按字符位置。 */
    public static float fractionInBlock(Block block, int offset) {
        int len = Math.max(1, block.bodyEnd - block.bodyStart);
        float f = (float) (offset - block.bodyStart) / len;
        return Math.max(0f, Math.min(1f, f));
    }

    /**
     * 窗口增删决策：接近上/下边缘时拼入相邻章；窗口超过 5 章时
     * 卸掉远离当前章的一端。返回 {newStart, newEnd}，不变则与入参相同。
     * 第一章/最后一章到头不再扩展，快速反复滑动不重复拼接。
     */
    public static int[] planWindow(int winStart, int winEnd, int chapter,
                                   boolean nearTop, boolean nearBottom,
                                   int totalChapters) {
        int newStart = winStart;
        int newEnd = winEnd;
        if (nearTop && newStart > 0) newStart--;
        if (nearBottom && newEnd < totalChapters - 1) newEnd++;
        while (newEnd - newStart + 1 > 5 && !nearTop
                && chapter - newStart > 2) newStart++;
        while (newEnd - newStart + 1 > 5 && !nearBottom
                && newEnd - chapter > 2) newEnd--;
        return new int[]{newStart, newEnd};
    }

    public static int offsetForFraction(Block block, float fraction) {
        float f = Math.max(0f, Math.min(1f, fraction));
        return block.bodyStart
                + (int) ((block.bodyEnd - block.bodyStart) * f);
    }
}
