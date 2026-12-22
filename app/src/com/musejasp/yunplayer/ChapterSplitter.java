package com.musejasp.yunplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 小说智能分章：识别各种章节标题写法，过滤正文里误报的短行，
 * 没有标题的书按字数在段落边界切分。纯逻辑，可单测。
 */
public class ChapterSplitter {
    public static class Chapter {
        public String title;
        public int start; // 在全文中的字符偏移
        public int end;
    }

    private static final Pattern[] HEADINGS = {
            // 第X章/节/回/话/篇/卷/部/集/幕/折/更/夜/天/日/次/场
            Pattern.compile("^第\\s*[0-9０-９一二三四五六七八九十百千零〇两]+\\s*"
                    + "[章节回话篇卷部集幕折更夜天日次场](\\s|[:：、.．\\-—]|$).*"),
            // 卷一 / 上卷 / 卷之三
            Pattern.compile("^[上下中]?卷\\s*([0-9０-９一二三四五六七八九十]+|之[0-9一二三四五六七八九十]+)?"
                    + "(\\s|[:：、.．\\-—]|$).*"),
            // Chapter 12 / CHAPTER XII / Part 3 / Episode 5
            Pattern.compile("(?i)^(chapter|part|episode|section)\\s+"
                    + "([0-9]+|[ivxlc]+)(\\s|[:：.\\-—]|$).*"),
            // 序章/楔子/引子/前言/尾声/后记/番外/终章/大结局/附录
            Pattern.compile("^(序章|序言|楔子|引子|前言|尾声|后记|番外|终章|"
                    + "大结局|附录|外传|间章|幕间)(\\s|[:：、.．\\-—]|$).*"),
            // 【标题】或 《标题》整行
            Pattern.compile("^[【《][^】》]{1,30}[】》]\\s*$"),
            // 12、标题 / 12. 标题 / （12）标题 / [12] 标题
            Pattern.compile("^([0-9]{1,4}\\s*[、.．:：)）]|\\([0-9]{1,4}\\)|"
                    + "（[0-9]{1,4}）|\\[[0-9]{1,4}\\])\\s*\\S.*"),
            // 一、标题 / 十二：标题
            Pattern.compile("^[一二三四五六七八九十百]+\\s*[、:：]\\s*\\S.*"),
    };

    private static final int MAX_HEADING_LEN = 42;
    private static final int MIN_CHAPTER_CHARS = 350;
    private static final int FALLBACK_CHARS = 7000;

    public static List<Chapter> split(String text) {
        List<Chapter> chapters = new ArrayList<>();
        if (text == null || text.isEmpty()) return chapters;
        List<int[]> candidates = new ArrayList<>(); // {offset, lineEnd}
        List<String> titles = new ArrayList<>();
        int pos = 0;
        int length = text.length();
        while (pos < length) {
            int lineEnd = text.indexOf('\n', pos);
            if (lineEnd < 0) lineEnd = length;
            String line = text.substring(pos, lineEnd).trim();
            if (!line.isEmpty() && line.length() <= MAX_HEADING_LEN
                    && isHeading(line)) {
                candidates.add(new int[]{pos, lineEnd});
                titles.add(cleanTitle(line));
            }
            pos = lineEnd + 1;
        }
        // 过滤误报：与上一章间隔太短的标题多半是正文/目录，合并掉；
        // 但保留第一个和紧跟卷标题的章
        List<int[]> kept = new ArrayList<>();
        List<String> keptTitles = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            int offset = candidates.get(i)[0];
            if (!kept.isEmpty()
                    && offset - kept.get(kept.size() - 1)[0]
                            < MIN_CHAPTER_CHARS) {
                continue;
            }
            kept.add(candidates.get(i));
            keptTitles.add(titles.get(i));
        }
        if (kept.size() < 2) {
            return fallbackSplit(text);
        }
        // 第一个标题之前的内容（简介/序）单独成章
        if (kept.get(0)[0] > 200) {
            Chapter preface = new Chapter();
            preface.title = "开篇";
            preface.start = 0;
            preface.end = kept.get(0)[0];
            chapters.add(preface);
        }
        for (int i = 0; i < kept.size(); i++) {
            Chapter chapter = new Chapter();
            chapter.title = keptTitles.get(i);
            chapter.start = kept.get(i)[0];
            chapter.end = i + 1 < kept.size() ? kept.get(i + 1)[0] : length;
            chapters.add(chapter);
        }
        return chapters;
    }

    static boolean isHeading(String line) {
        for (Pattern pattern : HEADINGS) {
            if (pattern.matcher(line).matches()) return true;
        }
        return false;
    }

    private static String cleanTitle(String line) {
        String title = line.replaceAll("\\s+", " ").trim();
        if (title.length() > 40) title = title.substring(0, 40);
        return title;
    }

    /** 没有可识别标题：按约 7000 字在段落边界切成「第 N 部分」。 */
    private static List<Chapter> fallbackSplit(String text) {
        List<Chapter> chapters = new ArrayList<>();
        int length = text.length();
        int start = 0;
        int index = 1;
        while (start < length) {
            int end = Math.min(length, start + FALLBACK_CHARS);
            if (end < length) {
                int paragraph = text.lastIndexOf("\n\n", end);
                if (paragraph <= start + FALLBACK_CHARS / 2) {
                    paragraph = text.lastIndexOf('\n', end);
                }
                if (paragraph > start) end = paragraph + 1;
            }
            Chapter chapter = new Chapter();
            chapter.title = length <= FALLBACK_CHARS
                    ? "全文" : "第 " + index + " 部分";
            chapter.start = start;
            chapter.end = end;
            chapters.add(chapter);
            start = end;
            index++;
        }
        return chapters;
    }
}
