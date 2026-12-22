package com.musejasp.yunplayer;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * AI 字幕全套：手机本地 SenseVoice 识别（音频不出机）+ 百炼 qwen-flash
 * 只翻文本。打开/长按触发后后台预生成整片中文 .srt，复用现有字幕显示层。
 * 模型首次使用时下载到 App 私有目录（约 229MB，断点续传 + SHA-256 校验）。
 */
public class AutoSubtitle {
    private static final String MODEL_TAR_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
                    + "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2";
    private static final String VAD_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx";
    private static final long MODEL_BYTES = 239233841L;
    private static final String MODEL_SHA256 =
            "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51";
    private static final String TRANSLATE_URL =
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions";
    private static final String TRANSLATE_MODEL = "qwen-flash-2025-07-28";

    public static class Cue {
        public long startMs;
        public long endMs;
        public String original = "";
        public String chinese = "";
    }

    private static File modelDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "asr-model");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static boolean modelReady(Context ctx) {
        File dir = modelDir(ctx);
        File model = new File(dir, "model.int8.onnx");
        return model.exists() && model.length() == MODEL_BYTES
                && new File(dir, "tokens.txt").exists()
                && new File(dir, "silero_vad.onnx").length() > 100000;
    }

    /** 生成整片中文字幕，返回条数。apiKey 为空时只出原文。 */
    public static int generate(Context ctx, YunClient client, YunClient.Video video,
                               String apiKey, AudioExport.Progress progress)
            throws Exception {
        List<Cue> cues = loadCueCache(ctx, video.fileId);
        if (cues != null && !coverageComplete(ctx, video)) {
            // 边看边译留下的部分缓存：整集生成要补齐，不能当已完成。
            // 重新识别整片（本地免费），已译条目按时间+原文复用不重复收费。
            ensureModel(ctx, progress);
            List<Cue> fresh = recognize(ctx, client, video, progress);
            java.util.Map<String, String> translated = new java.util.HashMap<>();
            for (Cue old : cues) {
                if (!old.chinese.isEmpty()) {
                    translated.put(old.startMs / 500 + "|" + old.original,
                            old.chinese);
                }
            }
            for (Cue cue : fresh) {
                String zh = translated.get(cue.startMs / 500 + "|" + cue.original);
                if (zh != null) cue.chinese = zh;
            }
            cues = fresh;
            saveCueCache(ctx, video.fileId, cues);
            addCoverage(ctx, video.fileId, 0,
                    video.durationMs > 0 ? video.durationMs : maxCueEnd(cues));
        } else if (cues == null) {
            ensureModel(ctx, progress);
            cues = recognize(ctx, client, video, progress);
            saveCueCache(ctx, video.fileId, cues);
            addCoverage(ctx, video.fileId, 0,
                    video.durationMs > 0 ? video.durationMs : maxCueEnd(cues));
        } else {
            progress.onProgress(90, "已有识别结果（" + cues.size()
                    + " 条），跳过识别直接翻译");
        }
        if (cues.isEmpty()) throw new Exception("没有识别到对白（可能全片无声或音轨异常）");
        // 先把原文落盘：翻译再出问题，识别成果也不丢
        writeSrt(ctx, video.fileId, cues);
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            translate(cues, apiKey.trim(), progress);
            saveCueCache(ctx, video.fileId, cues);
            writeSrt(ctx, video.fileId, cues);
        }
        return cues.size();
    }

    // ---------- 模型下载 ----------
    static void ensureModel(Context ctx, AudioExport.Progress progress)
            throws Exception {
        if (modelReady(ctx)) return;
        File dir = modelDir(ctx);
        File model = new File(dir, "model.int8.onnx");
        if (!model.exists() || model.length() != MODEL_BYTES) {
            File tar = new File(dir, "model.tar.bz2.part");
            downloadWithResume(MODEL_TAR_URL, tar, progress, "下载识别模型");
            progress.onProgress(96, "解压识别模型…");
            extractModel(tar, dir);
            tar.delete();
            if (!model.exists() || model.length() != MODEL_BYTES) {
                throw new Exception("模型解压后大小不对，请重试");
            }
            progress.onProgress(98, "校验识别模型…");
            String sha = sha256(model);
            if (!MODEL_SHA256.equals(sha)) {
                model.delete();
                throw new Exception("模型校验失败（下载损坏），请重试");
            }
        }
        File vad = new File(dir, "silero_vad.onnx");
        if (vad.length() <= 100000) {
            File part = new File(dir, "silero_vad.onnx.part");
            downloadWithResume(VAD_URL, part, progress, "下载切句模型");
            if (vad.exists()) vad.delete();
            if (!part.renameTo(vad)) throw new Exception("切句模型保存失败");
        }
        if (!modelReady(ctx)) throw new Exception("模型准备失败，请重试");
    }

    /** 多源下载：国内镜像优先，GitHub 直连兜底，断点续传跨源保留。 */
    private static void downloadWithResume(String url, File target,
                                           AudioExport.Progress progress, String label)
            throws Exception {
        String[] sources = {
                "https://gh-proxy.com/" + url,
                "https://ghfast.top/" + url,
                url,
        };
        Exception last = null;
        for (String source : sources) {
            try {
                downloadFrom(source, target, progress, label);
                return;
            } catch (Exception e) {
                if ("已取消".equals(e.getMessage())) throw e;
                last = e;
            }
        }
        throw new Exception(label + "失败（所有下载源都连不上）："
                + (last == null ? "未知" : last.getMessage()));
    }

    private static void downloadFrom(String url, File target,
                                     AudioExport.Progress progress, String label)
            throws Exception {
        long have = target.exists() ? target.length() : 0;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        if (have > 0) conn.setRequestProperty("Range", "bytes=" + have + "-");
        int code = conn.getResponseCode();
        boolean append = have > 0 && code == 206;
        if (!append) have = 0;
        if (code != 200 && code != 206) {
            throw new Exception(label + "失败：HTTP " + code);
        }
        long total = conn.getContentLengthLong();
        if (total > 0) total += have;
        try (InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(target, append)) {
            byte[] buf = new byte[65536];
            int n;
            long done = have;
            int lastPercent = -1;
            while ((n = in.read(buf)) > 0) {
                if (progress.isCancelled()) throw new Exception("已取消");
                out.write(buf, 0, n);
                done += n;
                if (total > 0) {
                    int percent = (int) Math.min(95, done * 95 / total);
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        progress.onProgress(percent, label + " " + (done / 1048576)
                                + "MB / " + (total / 1048576) + "MB（仅首次）");
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void extractModel(File tar, File dir) throws Exception {
        try (TarArchiveInputStream in = new TarArchiveInputStream(
                new BZip2CompressorInputStream(new FileInputStream(tar)))) {
            TarArchiveEntry entry;
            while ((entry = in.getNextTarEntry()) != null) {
                String name = entry.getName();
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (!base.equals("model.int8.onnx") && !base.equals("tokens.txt")) {
                    continue;
                }
                File out = new File(dir, base);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                }
            }
        }
    }

    private static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }

    // ---------- 本地识别 ----------
    private static List<Cue> recognize(Context ctx, YunClient client,
                                       YunClient.Video video,
                                       AudioExport.Progress progress) throws Exception {
        File dir = modelDir(ctx);
        OfflineRecognizerConfig config = new OfflineRecognizerConfig();
        config.getModelConfig().getSenseVoice().setModel(
                new File(dir, "model.int8.onnx").getAbsolutePath());
        config.getModelConfig().getSenseVoice().setLanguage("");
        config.getModelConfig().getSenseVoice()
                .setUseInverseTextNormalization(true);
        config.getModelConfig().setTokens(
                new File(dir, "tokens.txt").getAbsolutePath());
        config.getModelConfig().setNumThreads(4);
        config.getModelConfig().setProvider("cpu");

        VadModelConfig vadConfig = new VadModelConfig();
        vadConfig.getSileroVadModelConfig().setModel(
                new File(dir, "silero_vad.onnx").getAbsolutePath());
        vadConfig.getSileroVadModelConfig().setThreshold(0.5f);
        vadConfig.getSileroVadModelConfig().setMinSilenceDuration(0.5f);
        vadConfig.getSileroVadModelConfig().setMinSpeechDuration(0.25f);
        vadConfig.getSileroVadModelConfig().setWindowSize(512);
        vadConfig.getSileroVadModelConfig().setMaxSpeechDuration(20f);
        vadConfig.setSampleRate(16000);
        vadConfig.setNumThreads(1);

        progress.onProgress(0, "加载识别模型…");
        OfflineRecognizer recognizer = new OfflineRecognizer(config);
        Vad vad = new Vad(vadConfig);
        List<Cue> cues = new ArrayList<>();
        try {
            decodeAndRecognize(client, video, recognizer, vad, cues, progress,
                    0, Long.MAX_VALUE, null);
        } finally {
            vad.release();
            recognizer.release();
        }
        return cues;
    }

    interface CancelCheck { boolean cancelled(); }

    private static void decodeAndRecognize(YunClient client, YunClient.Video video,
                                           OfflineRecognizer recognizer, Vad vad,
                                           List<Cue> cues,
                                           AudioExport.Progress progress,
                                           long rangeStartMs, long rangeEndMs,
                                           CancelCheck cancel)
            throws Exception {
        String url = client.downloadUrls(video.fileId).get(0);
        CacheDataSource source = new CacheDataSource(url, video.fileId, video.name,
                video.size, () -> {
                    try {
                        return client.downloadUrls(video.fileId).get(0);
                    } catch (Exception e) {
                        return null;
                    }
                }, 256 * 1024);
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            extractor.setDataSource(source);
            int audioTrack = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i;
                    inputFormat = format;
                    break;
                }
            }
            if (audioTrack < 0) throw new Exception("这个视频没有音轨");
            extractor.selectTrack(audioTrack);
            if (rangeStartMs > 0) {
                extractor.seekTo(rangeStartMs * 1000L,
                        MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            }
            vad.reset();
            long durationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? inputFormat.getLong(MediaFormat.KEY_DURATION)
                    : video.durationMs * 1000L;
            int inRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int inChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT);

            decoder = MediaCodec.createDecoderByType(
                    inputFormat.getString(MediaFormat.KEY_MIME));
            decoder.configure(inputFormat, null, null, 0);
            decoder.start();

            Resampler resampler = new Resampler(inRate, 16000);
            float[] vadBuffer = new float[512];
            int vadFilled = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int lastPercent = -1;
            long startedAt = System.currentTimeMillis();
            long baseMs = -1; // 第一帧喂给 VAD 的音频在片中的时间
            while (!outputDone) {
                if (progress.isCancelled()
                        || (cancel != null && cancel.cancelled())) {
                    throw new Exception("已取消");
                }
                if (!inputDone) {
                    int inIndex = decoder.dequeueInputBuffer(0);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIndex);
                        long sampleMs = extractor.getSampleTime() / 1000L;
                        int size = sampleMs > rangeEndMs + 2000 ? -1
                                : extractor.readSampleData(inBuf, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long sampleTime = extractor.getSampleTime();
                            decoder.queueInputBuffer(inIndex, 0, size, sampleTime, 0);
                            if (durationUs > 0) {
                                int percent = (int) Math.min(90,
                                        sampleTime * 90 / durationUs);
                                if (percent != lastPercent) {
                                    lastPercent = percent;
                                    long elapsedSec = (System.currentTimeMillis()
                                            - startedAt) / 1000;
                                    progress.onProgress(percent, "本地识别中 "
                                            + (percent * 100 / 90) + "%，已出 "
                                            + cues.size() + " 条，用时 "
                                            + elapsedSec + " 秒");
                                }
                            }
                            extractor.advance();
                        }
                    }
                }
                int outIndex = decoder.dequeueOutputBuffer(info, 10000);
                if (outIndex >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                    ByteBuffer outBuf = decoder.getOutputBuffer(outIndex);
                    long frameStartMs = info.presentationTimeUs / 1000L;
                    if (frameStartMs >= rangeEndMs && rangeEndMs != Long.MAX_VALUE) {
                        outputDone = true;
                        decoder.releaseOutputBuffer(outIndex, false);
                        break;
                    }
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        int frames = info.size / 2 / inChannels;
                        long frameDurMs = inRate > 0
                                ? frames * 1000L / inRate : 0;
                        if (frameStartMs + frameDurMs <= rangeStartMs) {
                            decoder.releaseOutputBuffer(outIndex, false);
                            continue;
                        }
                        int skipFrames = 0;
                        if (frameStartMs < rangeStartMs && inRate > 0) {
                            skipFrames = (int) Math.min(frames,
                                    (rangeStartMs - frameStartMs) * inRate / 1000);
                        }
                        if (baseMs < 0) {
                            baseMs = Math.max(frameStartMs, rangeStartMs);
                        }
                        float[] mono = new float[frames - skipFrames];
                        for (int i = 0; i < skipFrames; i++) {
                            for (int c = 0; c < inChannels; c++) outBuf.getShort();
                        }
                        for (int i = 0; i < mono.length; i++) {
                            int sum = 0;
                            for (int c = 0; c < inChannels; c++) {
                                sum += outBuf.getShort();
                            }
                            mono[i] = sum / (float) inChannels / 32768f;
                        }
                        float[] resampled = resampler.process(mono);
                        int pos = 0;
                        while (pos < resampled.length) {
                            int take = Math.min(512 - vadFilled,
                                    resampled.length - pos);
                            System.arraycopy(resampled, pos, vadBuffer, vadFilled, take);
                            vadFilled += take;
                            pos += take;
                            if (vadFilled == 512) {
                                vad.acceptWaveform(vadBuffer.clone());
                                vadFilled = 0;
                                drainVad(recognizer, vad, cues, Math.max(0, baseMs));
                            }
                        }
                    }
                    decoder.releaseOutputBuffer(outIndex, false);
                }
            }
            if (vadFilled > 0) {
                float[] tail = new float[512];
                System.arraycopy(vadBuffer, 0, tail, 0, vadFilled);
                vad.acceptWaveform(tail);
            }
            vad.flush();
            drainVad(recognizer, vad, cues, Math.max(0, baseMs));
        } finally {
            if (decoder != null) {
                try { decoder.stop(); } catch (Exception ignored) {}
                decoder.release();
            }
            extractor.release();
            source.close();
        }
    }

    private static void drainVad(OfflineRecognizer recognizer, Vad vad,
                                 List<Cue> cues, long baseMs) {
        while (!vad.empty()) {
            SpeechSegment segment = vad.front();
            vad.pop();
            float[] samples = segment.getSamples();
            if (samples.length < 1600) continue;
            com.k2fsa.sherpa.onnx.OfflineStream stream = recognizer.createStream();
            try {
                stream.acceptWaveform(samples, 16000);
                recognizer.decode(stream);
                String text = cleanText(recognizer.getResult(stream).getText());
                if (text.isEmpty()) continue;
                Cue cue = new Cue();
                cue.startMs = baseMs + segment.getStart() * 1000L / 16000L;
                cue.endMs = cue.startMs + samples.length * 1000L / 16000L;
                cue.original = text;
                cues.add(cue);
            } finally {
                stream.release();
            }
        }
    }

    private static String cleanText(String text) {
        if (text == null) return "";
        return text.replaceAll("<\\|[^|]*\\|>", "").trim();
    }

    /** 线性重采样到 16k，跨块保持相位。 */
    private static class Resampler {
        private final double step;
        private double pos = 0;
        private float prev = 0;
        private boolean havePrev = false;

        Resampler(int inRate, int outRate) {
            step = (double) inRate / outRate;
        }

        float[] process(float[] in) {
            if (step == 1.0) return in;
            List<Float> out = new ArrayList<>(in.length * 2);
            for (float sample : in) {
                if (!havePrev) {
                    prev = sample;
                    havePrev = true;
                    continue;
                }
                while (pos < 1.0) {
                    out.add((float) (prev + (sample - prev) * pos));
                    pos += step;
                }
                pos -= 1.0;
                prev = sample;
            }
            float[] result = new float[out.size()];
            for (int i = 0; i < out.size(); i++) result[i] = out.get(i);
            return result;
        }
    }

    // ---------- 百炼翻译（只传文本） ----------
    static void translate(List<Cue> cues, String apiKey,
                                  AudioExport.Progress progress) throws Exception {
        List<Cue> pending = new ArrayList<>();
        for (Cue cue : cues) {
            if (cue.chinese.isEmpty()) pending.add(cue);
        }
        int batchSize = 40;
        for (int from = 0; from < pending.size(); from += batchSize) {
            if (progress.isCancelled()) throw new Exception("已取消");
            int to = Math.min(pending.size(), from + batchSize);
            progress.onProgress(90 + (to * 9 / Math.max(1, pending.size())),
                    "百炼翻译中 " + to + "/" + pending.size() + " 条");
            translateBatch(pending.subList(from, to), apiKey);
        }
    }

    private static void translateBatch(List<Cue> batch, String apiKey) throws Exception {
        JSONArray input = new JSONArray();
        for (int i = 0; i < batch.size(); i++) {
            JSONObject item = new JSONObject();
            item.put("i", i + 1);
            item.put("text", batch.get(i).original);
            input.put(item);
        }
        JSONObject body = new JSONObject();
        body.put("model", TRANSLATE_MODEL);
        body.put("enable_thinking", false);
        body.put("temperature", 0.3);
        JSONArray messages = new JSONArray();
        JSONObject system = new JSONObject();
        system.put("role", "system");
        system.put("content", "你是字幕翻译。把输入 JSON 数组里每条 text 翻译成中文，"
                + "口语化，符合人物语气，结合上下文处理省略和指代。"
                + "只输出 JSON 数组，格式 [{\"i\":1,\"zh\":\"译文\"}]，"
                + "条数与输入一致，不要合并或拆分，不要输出其他内容。");
        messages.put(system);
        JSONObject user = new JSONObject();
        user.put("role", "user");
        user.put("content", input.toString());
        messages.put(user);
        body.put("messages", messages);

        Exception lastError = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                String response = postJson(TRANSLATE_URL, apiKey, body.toString());
                JSONObject json = new JSONObject(response);
                String content = json.getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content");
                JSONArray translated = new JSONArray(extractJsonArray(content));
                for (int i = 0; i < translated.length(); i++) {
                    JSONObject item = translated.getJSONObject(i);
                    int index = item.optInt("i", i + 1) - 1;
                    if (index >= 0 && index < batch.size()) {
                        batch.get(index).chinese = item.optString("zh", "").trim();
                    }
                }
                return;
            } catch (Exception e) {
                lastError = e;
                String msg = String.valueOf(e.getMessage());
                if (msg.contains("401") || msg.contains("403")) {
                    throw new Exception("百炼 API 密钥无效或无权限：" + msg);
                }
                if (msg.contains("data_inspection_failed")) {
                    // 批次里有句子被内容审核拦下：拆半重试，
                    // 单条仍被拦就跳过该条（只显示原文），其余照常翻译
                    if (batch.size() == 1) return;
                    int mid = batch.size() / 2;
                    translateBatch(batch.subList(0, mid), apiKey);
                    translateBatch(batch.subList(mid, batch.size()), apiKey);
                    return;
                }
                Thread.sleep(1000L << attempt);
            }
        }
        throw new Exception("百炼翻译失败：" + (lastError == null ? "未知"
                : lastError.getMessage()));
    }

    private static String extractJsonArray(String content) {
        int start = content.indexOf('[');
        int end = content.lastIndexOf(']');
        if (start >= 0 && end > start) return content.substring(start, end + 1);
        return content;
    }

    private static String postJson(String url, String apiKey, String json)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
            }
        }
        conn.disconnect();
        if (code < 200 || code >= 300) {
            String detail = sb.toString();
            if (detail.length() > 300) detail = detail.substring(0, 300);
            throw new Exception("HTTP " + code + " " + detail);
        }
        return sb.toString();
    }

    // ---------- 识别结果缓存（重跑不重复识别） ----------
    private static File cueCacheFile(Context ctx, String fileId) {
        File srt = Subtitles.subtitleFile(ctx, fileId);
        return new File(srt.getParentFile(),
                srt.getName().replace(".srt", ".cues.json"));
    }

    static List<Cue> loadCueCache(Context ctx, String fileId) {
        try {
            File file = cueCacheFile(ctx, fileId);
            if (!file.exists()) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
            }
            JSONArray array = new JSONArray(sb.toString());
            List<Cue> cues = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                Cue cue = new Cue();
                cue.startMs = o.getLong("s");
                cue.endMs = o.getLong("e");
                cue.original = o.getString("o");
                cue.chinese = o.optString("z", "");
                cues.add(cue);
            }
            return cues.isEmpty() ? null : cues;
        } catch (Exception e) {
            return null;
        }
    }

    private static void saveCueCache(Context ctx, String fileId, List<Cue> cues) {
        try {
            JSONArray array = new JSONArray();
            for (Cue cue : cues) {
                JSONObject o = new JSONObject();
                o.put("s", cue.startMs);
                o.put("e", cue.endMs);
                o.put("o", cue.original);
                o.put("z", cue.chinese);
                array.put(o);
            }
            File target = cueCacheFile(ctx, fileId);
            File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(array.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (target.exists()) target.delete();
            tmp.renameTo(target);
        } catch (Exception ignored) {
        }
    }

    /**
     * 旧版双语字幕转纯中文：识别缓存里已有译文时直接重写 .srt，
     * 不用重新识别/翻译。只在字幕文件与缓存生成时间接近时动手，
     * 避免覆盖用户后来手动导入的字幕；重写后 mtime 拉开距离，不会反复执行。
     */
    public static void refreshChineseOnly(Context ctx, String fileId) {
        try {
            File srt = Subtitles.subtitleFile(ctx, fileId);
            File cache = cueCacheFile(ctx, fileId);
            if (!srt.exists() || !cache.exists()) return;
            if (Math.abs(srt.lastModified() - cache.lastModified()) > 60_000) return;
            List<Cue> cues = loadCueCache(ctx, fileId);
            if (cues == null) return;
            boolean anyChinese = false;
            for (Cue cue : cues) {
                if (!cue.chinese.isEmpty()) { anyChinese = true; break; }
            }
            if (anyChinese) writeSrt(ctx, fileId, cues);
        } catch (Exception ignored) {
        }
    }

    // ---------- 写字幕 ----------
    private static void writeSrt(Context ctx, String fileId, List<Cue> cues)
            throws Exception {
        // 只显示中文；翻译还没跑完时先用原文占位，译完自动替换
        boolean anyChinese = false;
        for (Cue cue : cues) {
            if (!cue.chinese.isEmpty()) { anyChinese = true; break; }
        }
        StringBuilder sb = new StringBuilder();
        int index = 0;
        for (Cue cue : cues) {
            String text = anyChinese ? cue.chinese : cue.original;
            if (text.isEmpty()) continue; // 被审核跳过的句子不显示
            long end = Math.max(cue.endMs, cue.startMs + 800);
            sb.append(++index).append('\n');
            sb.append(formatTime(cue.startMs)).append(" --> ")
                    .append(formatTime(end)).append('\n');
            sb.append(text).append('\n');
            sb.append('\n');
        }
        File target = Subtitles.subtitleFile(ctx, fileId);
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (target.exists()) target.delete();
        if (!tmp.renameTo(target)) throw new Exception("字幕保存失败");
    }

    private static String formatTime(long ms) {
        long h = ms / 3600000;
        long m = ms % 3600000 / 60000;
        long s = ms % 60000 / 1000;
        long milli = ms % 1000;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli);
    }

    // ---------- 边看边译：分段识别会话（模型只加载一次） ----------
    static class Session {
        private final OfflineRecognizer recognizer;
        private final Vad vad;

        Session(Context ctx) {
            File dir = modelDir(ctx);
            OfflineRecognizerConfig config = new OfflineRecognizerConfig();
            config.getModelConfig().getSenseVoice().setModel(
                    new File(dir, "model.int8.onnx").getAbsolutePath());
            config.getModelConfig().getSenseVoice().setLanguage("");
            config.getModelConfig().getSenseVoice()
                    .setUseInverseTextNormalization(true);
            config.getModelConfig().setTokens(
                    new File(dir, "tokens.txt").getAbsolutePath());
            // 播放中抢 CPU 会卡画面，边看边译用 3 线程
            config.getModelConfig().setNumThreads(3);
            config.getModelConfig().setProvider("cpu");
            VadModelConfig vadConfig = new VadModelConfig();
            vadConfig.getSileroVadModelConfig().setModel(
                    new File(dir, "silero_vad.onnx").getAbsolutePath());
            vadConfig.getSileroVadModelConfig().setThreshold(0.5f);
            vadConfig.getSileroVadModelConfig().setMinSilenceDuration(0.5f);
            vadConfig.getSileroVadModelConfig().setMinSpeechDuration(0.25f);
            vadConfig.getSileroVadModelConfig().setWindowSize(512);
            vadConfig.getSileroVadModelConfig().setMaxSpeechDuration(20f);
            vadConfig.setSampleRate(16000);
            vadConfig.setNumThreads(1);
            recognizer = new OfflineRecognizer(config);
            vad = new Vad(vadConfig);
        }

        List<Cue> recognizeRange(YunClient client, YunClient.Video video,
                                 long startMs, long endMs, CancelCheck cancel)
                throws Exception {
            List<Cue> cues = new ArrayList<>();
            AudioExport.Progress noop = new AudioExport.Progress() {
                @Override public void onProgress(int p, String m) {}
                @Override public boolean isCancelled() {
                    return cancel != null && cancel.cancelled();
                }
            };
            decodeAndRecognize(client, video, recognizer, vad, cues, noop,
                    startMs, endMs, cancel);
            cues.removeIf(c -> c.startMs < startMs - 1000 || c.startMs >= endMs);
            cues.sort((a, b) -> Long.compare(a.startMs, b.startMs));
            return cues;
        }

        void close() {
            try { vad.release(); } catch (Exception ignored) {}
            try { recognizer.release(); } catch (Exception ignored) {}
        }
    }

    // ---------- 覆盖区间（哪些时间段已生成，落盘复用） ----------
    private static final Object MERGE_LOCK = new Object();

    private static File coverageFile(Context ctx, String fileId) {
        File srt = Subtitles.subtitleFile(ctx, fileId);
        return new File(srt.getParentFile(),
                srt.getName().replace(".srt", ".coverage.json"));
    }

    static boolean hasCueCache(Context ctx, String fileId) {
        return cueCacheFile(ctx, fileId).exists();
    }

    static boolean hasCoverage(Context ctx, String fileId) {
        return coverageFile(ctx, fileId).exists();
    }

    static long maxCueEnd(List<Cue> cues) {
        long max = 0;
        for (Cue c : cues) max = Math.max(max, c.endMs);
        return max;
    }

    /** 返回 [[startMs,endMs],...]，已合并排序。 */
    static List<long[]> loadCoverage(Context ctx, String fileId) {
        List<long[]> out = new ArrayList<>();
        try {
            File file = coverageFile(ctx, fileId);
            if (!file.exists()) {
                // 旧版整集生成的缓存没有覆盖文件：按已有条目推断
                List<Cue> cues = loadCueCache(ctx, fileId);
                if (cues != null && !cues.isEmpty()) {
                    out.add(new long[]{0, maxCueEnd(cues)});
                }
                return out;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
            }
            JSONArray array = new JSONArray(sb.toString());
            for (int i = 0; i < array.length(); i++) {
                JSONArray pair = array.getJSONArray(i);
                out.add(new long[]{pair.getLong(0), pair.getLong(1)});
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static void addCoverage(Context ctx, String fileId, long startMs, long endMs) {
        synchronized (MERGE_LOCK) {
            List<long[]> intervals = loadCoverage(ctx, fileId);
            intervals.add(new long[]{startMs, endMs});
            intervals.sort((a, b) -> Long.compare(a[0], b[0]));
            List<long[]> merged = new ArrayList<>();
            for (long[] iv : intervals) {
                if (!merged.isEmpty()
                        && iv[0] <= merged.get(merged.size() - 1)[1] + 2000) {
                    merged.get(merged.size() - 1)[1] = Math.max(
                            merged.get(merged.size() - 1)[1], iv[1]);
                } else {
                    merged.add(new long[]{iv[0], iv[1]});
                }
            }
            try {
                JSONArray array = new JSONArray();
                for (long[] iv : merged) {
                    JSONArray pair = new JSONArray();
                    pair.put(iv[0]);
                    pair.put(iv[1]);
                    array.put(pair);
                }
                File target = coverageFile(ctx, fileId);
                File tmp = new File(target.getParentFile(),
                        target.getName() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(array.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (target.exists()) target.delete();
                tmp.renameTo(target);
            } catch (Exception ignored) {
            }
        }
    }

    /** pos 所在覆盖区间的右端（生成前沿）；不在覆盖内返回 -1。 */
    static long frontierFrom(List<long[]> intervals, long posMs) {
        for (long[] iv : intervals) {
            if (posMs >= iv[0] - 2000 && posMs <= iv[1]) return iv[1];
        }
        return -1;
    }

    static boolean coverageComplete(Context ctx, YunClient.Video video) {
        List<long[]> intervals = loadCoverage(ctx, video.fileId);
        if (intervals.isEmpty() || intervals.get(0)[0] > 2000) return false;
        long end = intervals.get(0)[1];
        return video.durationMs <= 0 || end >= video.durationMs - 5000;
    }

    /** 合并一段新字幕进缓存并重写 .srt（播放器靠 mtime 热加载）。 */
    static void mergeChunk(Context ctx, String fileId, long rangeStartMs,
                           long rangeEndMs, List<Cue> newCues) throws Exception {
        synchronized (MERGE_LOCK) {
            List<Cue> all = loadCueCache(ctx, fileId);
            if (all == null) all = new ArrayList<>();
            all.removeIf(c -> c.startMs >= rangeStartMs && c.startMs < rangeEndMs);
            all.addAll(newCues);
            all.sort((a, b) -> Long.compare(a.startMs, b.startMs));
            saveCueCache(ctx, fileId, all);
            writeSrt(ctx, fileId, all);
        }
        addCoverage(ctx, fileId, rangeStartMs, rangeEndMs);
    }
}
