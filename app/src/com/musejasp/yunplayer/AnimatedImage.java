package com.musejasp.yunplayer;

import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;

import java.io.File;

/**
 * 动图（动态 WebP / APNG / GIF）解码与启停，只在 API 28+ 调用。
 * 本类引用了 API 28 才有的类，调用方必须先判断 Build.VERSION，
 * 低版本不加载本类、回退静态第一帧（BitmapFactory 路径不变）。
 */
final class AnimatedImage {
    private AnimatedImage() {
    }

    /**
     * 解码动图，宽度限到 maxWidth（与静态页 decodeSampled 同口径，
     * 防大图逐帧爆内存）。不是动图或解码失败返回 null。
     */
    static Drawable decode(File file, int maxWidth) {
        int[] dims = new int[2];
        try {
            ImageDecoder.Source source = ImageDecoder.createSource(file);
            Drawable drawable = ImageDecoder.decodeDrawable(source,
                    (decoder, info, src) -> {
                        int w = info.getSize().getWidth();
                        int h = info.getSize().getHeight();
                        dims[0] = w;
                        dims[1] = h;
                        decoder.setAllocator(
                                ImageDecoder.ALLOCATOR_SOFTWARE);
                        if (w > maxWidth || h > 8192) {
                            float scale = Math.min(
                                    (float) maxWidth / Math.max(1, w),
                                    8192f / Math.max(1, h));
                            decoder.setTargetSize(
                                    Math.max(1, (int) (w * scale)),
                                    Math.max(1, (int) (h * scale)));
                        }
                    });
            return asAnimated(drawable);
        } catch (Exception e) {
            // 个别机型/格式不支持带缩放解码：尺寸不大时原尺寸重试，
            // 太大就放弃动图，静态第一帧照常显示，不冒内存风险
            if (dims[0] > 2160 || dims[1] > 8192) return null;
            try {
                Drawable drawable = ImageDecoder.decodeDrawable(
                        ImageDecoder.createSource(file));
                return asAnimated(drawable);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private static Drawable asAnimated(Drawable drawable) {
        if (drawable instanceof AnimatedImageDrawable) {
            AnimatedImageDrawable animated =
                    (AnimatedImageDrawable) drawable;
            // 漫画动图默认循环播放，不受文件里播放次数限制
            animated.setRepeatCount(
                    AnimatedImageDrawable.REPEAT_INFINITE);
            return animated;
        }
        return null;
    }

    static void start(Drawable drawable) {
        if (drawable instanceof AnimatedImageDrawable) {
            ((AnimatedImageDrawable) drawable).start();
        }
    }

    static void stop(Drawable drawable) {
        if (drawable instanceof AnimatedImageDrawable) {
            ((AnimatedImageDrawable) drawable).stop();
        }
    }
}
