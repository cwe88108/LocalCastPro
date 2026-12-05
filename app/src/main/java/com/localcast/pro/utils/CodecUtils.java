package com.localcast.pro.utils;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Size;

import java.util.Locale;

/**
 * 编解码工具类
 * 检测硬件编解码器支持情况，获取最佳编码参数
 */
public class CodecUtils {

    // 编解码器MIME类型
    public static final String MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;
    public static final String MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    public static final String MIME_AAC = MediaFormat.MIMETYPE_AUDIO_AAC;

    /**
     * 检测是否支持HEVC硬件编码
     */
    public static boolean isHevcEncoderSupported() {
        return hasHardwareCodec(MIME_HEVC, true);
    }

    /**
     * 检测是否支持HEVC硬件解码
     */
    public static boolean isHevcDecoderSupported() {
        return hasHardwareCodec(MIME_HEVC, false);
    }

    /**
     * 检测是否支持AVC硬件编码
     */
    public static boolean isAvcEncoderSupported() {
        return hasHardwareCodec(MIME_AVC, true);
    }

    /**
     * 检测是否支持AVC硬件解码
     */
    public static boolean isAvcDecoderSupported() {
        return hasHardwareCodec(MIME_AVC, false);
    }

    /**
     * 获取最佳视频编码格式
     * 优先HEVC，降级AVC
     */
    public static String getBestVideoEncoder() {
        if (isHevcEncoderSupported()) {
            return MIME_HEVC;
        }
        return MIME_AVC;
    }

    /**
     * 获取最佳视频解码格式
     */
    public static String getBestVideoDecoder() {
        if (isHevcDecoderSupported()) {
            return MIME_HEVC;
        }
        return MIME_AVC;
    }

    /**
     * 检测硬件编解码器是否存在
     */
    private static boolean hasHardwareCodec(String mimeType, boolean isEncoder) {
        MediaCodecList codecList = new MediaCodecList(MediaCodecList.ALL_CODECS);
        MediaCodecInfo[] codecInfos = codecList.getCodecInfos();

        for (MediaCodecInfo info : codecInfos) {
            if (!isHardwareAccelerated(info)) continue;

            // 检查是否支持指定的MIME类型
            String[] supportedTypes = info.getSupportedTypes();
            for (String type : supportedTypes) {
                if (type.equalsIgnoreCase(mimeType)) {
                    if (isEncoder && info.isEncoder()) return true;
                    if (!isEncoder && !info.isEncoder()) return true;
                }
            }
        }
        return false;
    }

    /**
     * isHardwareAccelerated() 仅 API 29+ 可用；Android 7–9 电视（含大量 TCL 机型）需降级判断。
     */
    private static boolean isHardwareAccelerated(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated();
        }
        String name = info.getName().toLowerCase(Locale.US);
        return !name.startsWith("omx.google.")
                && !name.startsWith("c2.android.")
                && !name.contains(".sw.")
                && !name.contains("software");
    }

    /**
     * 获取编码器支持的最大分辨率
     */
    public static Size getMaxSupportedResolution(String mimeType) {
        MediaCodecList codecList = new MediaCodecList(MediaCodecList.ALL_CODECS);
        MediaCodecInfo[] codecInfos = codecList.getCodecInfos();

        int maxWidth = 0;
        int maxHeight = 0;

        for (MediaCodecInfo info : codecInfos) {
            if (!isHardwareAccelerated(info) || !info.isEncoder()) continue;

            String[] supportedTypes = info.getSupportedTypes();
            for (String type : supportedTypes) {
                if (type.equalsIgnoreCase(mimeType)) {
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                    MediaCodecInfo.VideoCapabilities videoCaps = caps.getVideoCapabilities();
                    if (videoCaps != null) {
                        int w = videoCaps.getSupportedWidths().getUpper();
                        int h = videoCaps.getSupportedHeights().getUpper();
                        if (w * h > maxWidth * maxHeight) {
                            maxWidth = w;
                            maxHeight = h;
                        }
                    }
                }
            }
        }

        return new Size(maxWidth, maxHeight);
    }

    /** Return the highest supported frame rate from the product's selectable set. */
    public static int getBestSupportedFrameRate(String mimeType, int width, int height, int requestedFps) {
        int[] candidates = requestedFps >= 120 ? new int[]{120, 60, 30}
                : requestedFps >= 60 ? new int[]{60, 30} : new int[]{30};
        MediaCodecList codecList = new MediaCodecList(MediaCodecList.ALL_CODECS);
        for (int fps : candidates) {
            for (MediaCodecInfo info : codecList.getCodecInfos()) {
                if (!info.isEncoder() || !isHardwareAccelerated(info)) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase(mimeType)) continue;
                    try {
                        MediaCodecInfo.VideoCapabilities caps =
                                info.getCapabilitiesForType(type).getVideoCapabilities();
                        if (caps != null && caps.areSizeAndRateSupported(width, height, fps)) {
                            return fps;
                        }
                    } catch (Exception ignored) {
                        // Try the next codec; vendor capability reporting is not uniform.
                    }
                }
            }
        }
        return 0;
    }

    /**
     * 获取音频AAC编码器支持的采样率
     */
    public static int[] getAacSupportedSampleRates() {
        return new int[]{44100, 48000};
    }

    /**
     * 查询首个匹配 MIME 的硬件解码器分辨率与宏块率上限，失败时返回 null。
     * 返回数组：[maxWidth, maxHeight, maxMacroblocksPerSecond]
     */
    public static int[] getHardwareDecoderLimits(String mimeType) {
        try {
            MediaCodecList codecList = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo info : codecList.getCodecInfos()) {
                if (info.isEncoder() || !isHardwareAccelerated(info)) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase(mimeType)) continue;
                    MediaCodecInfo.VideoCapabilities caps =
                            info.getCapabilitiesForType(type).getVideoCapabilities();
                    if (caps != null) {
                        int maxW = caps.getSupportedWidths().getUpper();
                        int maxH = caps.getSupportedHeights().getUpper();
                        int mbRate = 0;
                        try {
                            // 用参考尺寸反推最大帧率与像素吞吐
                            int refW = Math.min(maxW, 1920);
                            int refH = Math.min(maxH, 1080);
                            double maxFpsAtRef = caps.getSupportedFrameRatesFor(refW, refH).getUpper();
                            long mbsAtRef = ((refW + 15L) / 16L) * ((refH + 15L) / 16L);
                            mbRate = (int) Math.min(Integer.MAX_VALUE, Math.round(mbsAtRef * maxFpsAtRef));
                        } catch (Exception ignored) {}
                        return new int[]{maxW, maxH, mbRate};
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 计算推荐码率（基于分辨率与帧率，兼顾投屏文字锐度与无线带宽余量）
     */
    public static int calculateRecommendedBitrate(int width, int height, int fps) {
        int pixels = width * height;
        double baseBitrate;
        if (pixels <= 640 * 360) {
            baseBitrate = 1_200_000;   // 360p: 1.2Mbps
        } else if (pixels <= 1280 * 720) {
            baseBitrate = 3_500_000;   // 720p: 3.5Mbps
        } else if (pixels <= 1920 * 1080) {
            baseBitrate = 7_500_000;   // 1080p: 7.5Mbps (Baseline 单 Slice 高画质)
        } else if (pixels <= 2560 * 1600) {
            baseBitrate = 11_000_000;  // 1440p/2K: 11Mbps
        } else {
            baseBitrate = 15_000_000;  // 4K: 15Mbps
        }

        double fpsFactor = 1.0 + (fps - 30) / 60.0;
        if (fps <= 30) fpsFactor = 1.0;
        int bitrate = (int) (baseBitrate * fpsFactor);

        int maxBitrate = fps >= 120 ? 28_000_000 : (fps >= 60 ? 20_000_000 : 14_000_000);
        return Math.min(bitrate, maxBitrate);
    }

    /**
     * 创建视频编码MediaFormat配置
     * 低延迟优化参数
     */
    public static MediaFormat createVideoEncoderFormat(String mimeType, int width,
                                                       int height, int bitrate, int fps) {
        return createVideoEncoderFormat(mimeType, width, height, bitrate, fps, true, 1);
    }

    /**
     * 创建视频编码MediaFormat配置（支持自定义B帧禁用与I帧间隔）
     */
    public static MediaFormat createVideoEncoderFormat(String mimeType, int width,
                                                       int height, int bitrate, int fps,
                                                       boolean disableBFrames, int iFrameIntervalSec) {
        return createVideoEncoderFormat(mimeType, width, height, bitrate, fps,
                disableBFrames, iFrameIntervalSec, true);
    }

    /**
     * 创建视频编码MediaFormat配置（可选低延迟 Profile + KEY_LOW_LATENCY 配置）
     */
    public static MediaFormat createVideoEncoderFormat(String mimeType, int width,
                                                       int height, int bitrate, int fps,
                                                       boolean disableBFrames, int iFrameIntervalSec,
                                                       boolean lowLatency) {
        return createVideoEncoderFormat(mimeType, width, height, bitrate, fps,
                disableBFrames, iFrameIntervalSec, lowLatency,
                lowLatency ? MediaCodecInfo.CodecProfileLevel.AVCProfileMain : 0, 1);
    }

    /**
     * 创建视频编码MediaFormat配置（向后兼容旧的布尔 Profile 签名）
     */
    public static MediaFormat createVideoEncoderFormat(String mimeType, int width,
                                                       int height, int bitrate, int fps,
                                                       boolean disableBFrames, int iFrameIntervalSec,
                                                       boolean lowLatency, boolean forceBaselineProfile) {
        return createVideoEncoderFormat(mimeType, width, height, bitrate, fps,
                disableBFrames, iFrameIntervalSec, lowLatency,
                forceBaselineProfile ? MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline : 0, 1);
    }

    /**
     * 创建视频编码MediaFormat配置（精细控制 AVC Profile、编码队列帧延迟、最大输入帧率与实时频点）
     */
    public static MediaFormat createVideoEncoderFormat(String mimeType, int width,
                                                       int height, int bitrate, int fps,
                                                       boolean disableBFrames, int iFrameIntervalSec,
                                                       boolean lowLatency, int avcProfile, int encoderLatencyFrames) {
        return createVideoEncoderFormat(mimeType, width, height, bitrate, fps,
                disableBFrames, iFrameIntervalSec, lowLatency, avcProfile,
                encoderLatencyFrames, lowLatency, lowLatency, true);
    }

    /**
     * 创建视频编码MediaFormat配置（支持独立控制厂商低延迟开关与 Surface 最大帧率节流）
     */
    public static MediaFormat createVideoEncoderFormat(String mimeType, int width,
                                                       int height, int bitrate, int fps,
                                                       boolean disableBFrames, int iFrameIntervalSec,
                                                       boolean setOperatingRate, int avcProfile, int encoderLatencyFrames,
                                                       boolean setLatencyKey, boolean setLowLatencyFlag,
                                                       boolean capMaxInputFps) {
        MediaFormat format = MediaFormat.createVideoFormat(mimeType, width, height);

        // 使用Surface输入模式（零拷贝）
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);

        // 码率设置
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);

        // 帧率
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);

        // Surface 输入源帧率上限：避免 120Hz 高刷屏在协商 60fps 时冲破接收盒子硬件解码宏块率上限
        if (capMaxInputFps && fps > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, (float) fps);
        }

        // I帧间隔（限制在 1~10 秒，兼顾低延迟与兼容）
        int safeIFrameInterval = Math.max(1, Math.min(10, iFrameIntervalSec));
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, safeIFrameInterval);

        // B帧控制（默认禁用以消除解码延迟）
        if (disableBFrames && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        }

        // 码率控制模式：可变码率（VBR，广泛支持）
        format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);

        // 编码优先级：实时编码
        format.setInteger(MediaFormat.KEY_PRIORITY, 0); // 0=实时

        if (avcProfile > 0 && MIME_AVC.equals(mimeType) && disableBFrames) {
            format.setInteger(MediaFormat.KEY_PROFILE, avcProfile);
            format.setInteger(MediaFormat.KEY_LEVEL, selectAvcLevel(width, height, fps));
        }
        if (setOperatingRate) {
            int targetOpRate = setLowLatencyFlag ? Short.MAX_VALUE : Math.max(60, fps * 2);
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, targetOpRate);
        }
        if (setLatencyKey && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            format.setInteger(MediaFormat.KEY_LATENCY, Math.max(0, encoderLatencyFrames));
        }
        if (setLowLatencyFlag && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }

        return format;
    }

    /** 根据分辨率与帧率返回满足宏块率要求的最低 AVC Level，防止编码器因 Level 过低拒绝配置。 */
    public static int selectAvcLevel(int width, int height, int fps) {
        long mbWidth = (Math.max(16, width) + 15L) / 16L;
        long mbHeight = (Math.max(16, height) + 15L) / 16L;
        long frameMbs = mbWidth * mbHeight;
        long mbRate = frameMbs * Math.max(1, fps);
        if (frameMbs <= 3600 && mbRate <= 108_000) {
            return MediaCodecInfo.CodecProfileLevel.AVCLevel31;
        }
        if (frameMbs <= 8192 && mbRate <= 245_760) {
            return MediaCodecInfo.CodecProfileLevel.AVCLevel41;
        }
        if (frameMbs <= 8704 && mbRate <= 522_240) {
            return MediaCodecInfo.CodecProfileLevel.AVCLevel42;
        }
        if (frameMbs <= 36864 && mbRate <= 983_040) {
            return MediaCodecInfo.CodecProfileLevel.AVCLevel51;
        }
        return MediaCodecInfo.CodecProfileLevel.AVCLevel52;
    }

    /** 查找首选硬件编码器名称，找不到时返回 null。 */
    public static String findHardwareEncoderName(String mimeType) {
        MediaCodecList codecList = new MediaCodecList(MediaCodecList.ALL_CODECS);
        for (MediaCodecInfo info : codecList.getCodecInfos()) {
            if (!info.isEncoder() || !isHardwareAccelerated(info)) continue;
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mimeType)) {
                    return info.getName();
                }
            }
        }
        return null;
    }

    /**
     * 将尺寸对齐到偶数（编码器要求）
     */
    public static int alignToEven(int size) {
        return (size % 2 == 0) ? size : size - 1;
    }

    /**
     * 创建音频AAC编码MediaFormat
     */
    public static MediaFormat createAudioEncoderFormat(int sampleRate, int bitrate) {
        MediaFormat format = MediaFormat.createAudioFormat(MIME_AAC, sampleRate, 1); // 单声道

        format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2048);

        return format;
    }
}
