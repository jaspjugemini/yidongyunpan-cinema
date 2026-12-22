package com.musejasp.yunplayer;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;

/**
 * 把缓存好的视频音轨转成压缩版：解码 -> 单声道 -> 重采样 16kHz
 * -> 24kbps AAC。1 小时约 11MB，语音识别足够，方便发到聊天。
 */
public class AudioTranscoder {
    public interface Saver {
        String save(File tmp, String displayName) throws Exception;
    }

    public static String transcode(Context context, YunClient.Video video,
                                   AudioExport.Progress progress, Saver saver)
            throws Exception {
        if (progress != null) progress.onProgress(0, "压缩音轨中…");
        MediaExtractor extractor = new MediaExtractor();
        File tmp = new File(context.getCacheDir(),
                "audio-compressed-" + System.currentTimeMillis() + ".m4a");
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(
                    VideoCache.dataFilePath(video.fileId).getAbsolutePath());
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
            long durationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? inputFormat.getLong(MediaFormat.KEY_DURATION) : 0;

            decoder = MediaCodec.createDecoderByType(
                    inputFormat.getString(MediaFormat.KEY_MIME));
            decoder.configure(inputFormat, null, null, 0);
            decoder.start();

            final int outRate = 16000;
            MediaFormat encodeFormat = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, outRate, 1);
            encodeFormat.setInteger(MediaFormat.KEY_BIT_RATE, 24000);
            encodeFormat.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            encodeFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);
            encoder = MediaCodec.createEncoderByType(
                    MediaFormat.MIMETYPE_AUDIO_AAC);
            encoder.configure(encodeFormat, null, null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(tmp.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int muxTrack = -1;
            boolean muxStarted = false;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;
            boolean encoderInputDone = false;
            int inRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int inChannels = inputFormat.getInteger(
                    MediaFormat.KEY_CHANNEL_COUNT);
            long inSampleIndex = 0;
            long outSampleCount = 0;
            long queuedSamples = 0;
            short prevSample = 0;
            boolean havePrev = false;
            ByteArrayOutputStream pcmQueue = new ByteArrayOutputStream(65536);
            byte[] stage = new byte[16384];
            int stageLen = 0;
            int lastPercent = -1;

            long lastProgressMark = -1;
            while (!encoderDone) {
                if (progress != null && progress.isCancelled()) {
                    throw new Exception("已取消");
                }
                if (!inputDone) {
                    int inIndex = decoder.dequeueInputBuffer(0);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIndex);
                        int size = extractor.readSampleData(inBuf, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long sampleTime = extractor.getSampleTime();
                            decoder.queueInputBuffer(inIndex, 0, size,
                                    sampleTime, 0);
                            if (progress != null && durationUs > 0) {
                                int percent = (int) Math.min(99,
                                        sampleTime * 100 / durationUs);
                                if (percent != lastPercent) {
                                    lastPercent = percent;
                                    progress.onProgress(percent,
                                            "压缩音轨 " + percent + "%");
                                }
                            }
                            extractor.advance();
                        }
                    }
                }
                if (!decoderDone) {
                    int outIndex = decoder.dequeueOutputBuffer(info, 0);
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat outFormat = decoder.getOutputFormat();
                        inRate = outFormat.getInteger(
                                MediaFormat.KEY_SAMPLE_RATE);
                        inChannels = outFormat.getInteger(
                                MediaFormat.KEY_CHANNEL_COUNT);
                    } else if (outIndex >= 0) {
                        ByteBuffer outBuf = decoder.getOutputBuffer(outIndex);
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        int frames = info.size / (2 * inChannels);
                        for (int f = 0; f < frames; f++) {
                            int sum = 0;
                            for (int c = 0; c < inChannels; c++) {
                                sum += outBuf.getShort();
                            }
                            short mono = (short) (sum / inChannels);
                            if (!havePrev) {
                                prevSample = mono;
                                havePrev = true;
                            }
                            double nextOutPos = (double) outSampleCount
                                    * inRate / outRate;
                            while (nextOutPos <= inSampleIndex) {
                                double frac = nextOutPos
                                        - Math.floor(nextOutPos);
                                short value = (short) (prevSample
                                        + (mono - prevSample) * frac);
                                stage[stageLen++] = (byte) (value & 0xFF);
                                stage[stageLen++] = (byte) (value >> 8);
                                if (stageLen >= stage.length - 2) {
                                    pcmQueue.write(stage, 0, stageLen);
                                    stageLen = 0;
                                }
                                outSampleCount++;
                                nextOutPos = (double) outSampleCount
                                        * inRate / outRate;
                            }
                            prevSample = mono;
                            inSampleIndex++;
                        }
                        if (stageLen > 0) {
                            pcmQueue.write(stage, 0, stageLen);
                            stageLen = 0;
                        }
                        decoder.releaseOutputBuffer(outIndex, false);
                        if ((info.flags
                                & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderDone = true;
                        }
                    }
                }
                if (!encoderInputDone
                        && (pcmQueue.size() >= 4096
                                || (decoderDone && pcmQueue.size() > 0))) {
                    int encIndex = encoder.dequeueInputBuffer(0);
                    if (encIndex >= 0) {
                        ByteBuffer encBuf = encoder.getInputBuffer(encIndex);
                        byte[] pcm = pcmQueue.toByteArray();
                        int write = Math.min(pcm.length, encBuf.capacity());
                        write -= write % 2;
                        encBuf.clear();
                        encBuf.put(pcm, 0, write);
                        long ptsUs = queuedSamples * 1_000_000L / outRate;
                        encoder.queueInputBuffer(encIndex, 0, write, ptsUs, 0);
                        queuedSamples += write / 2;
                        pcmQueue.reset();
                        if (write < pcm.length) {
                            pcmQueue.write(pcm, write, pcm.length - write);
                        }
                    }
                } else if (!encoderInputDone && decoderDone
                        && pcmQueue.size() == 0) {
                    int encIndex = encoder.dequeueInputBuffer(0);
                    if (encIndex >= 0) {
                        encoder.queueInputBuffer(encIndex, 0, 0,
                                queuedSamples * 1_000_000L / outRate,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        encoderInputDone = true;
                    }
                }
                int encOut = encoder.dequeueOutputBuffer(info, 0);
                if (encOut == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    muxTrack = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxStarted = true;
                } else if (encOut >= 0) {
                    ByteBuffer encBuf = encoder.getOutputBuffer(encOut);
                    if (muxStarted && info.size > 0
                            && (info.flags
                                    & MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                                    == 0) {
                        encBuf.position(info.offset);
                        encBuf.limit(info.offset + info.size);
                        muxer.writeSampleData(muxTrack, encBuf, info);
                    }
                    encoder.releaseOutputBuffer(encOut, false);
                    if ((info.flags
                            & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderDone = true;
                    }
                }
                long mark = inSampleIndex + queuedSamples;
                if (mark == lastProgressMark) {
                    Thread.sleep(2);
                }
                lastProgressMark = mark;
            }
            if (muxStarted) muxer.stop();
            String displayName = MainActivity.stripExtension(video.name)
                    .replaceAll("[\\\\/:*?\"<>|]", "_") + "-压缩.m4a";
            return saver.save(tmp, displayName);
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Exception ignored) {
                }
                decoder.release();
            }
            if (encoder != null) {
                try {
                    encoder.stop();
                } catch (Exception ignored) {
                }
                encoder.release();
            }
            if (muxer != null) muxer.release();
            extractor.release();
            tmp.delete();
        }
    }
}
