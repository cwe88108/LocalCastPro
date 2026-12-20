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
     * 检测硬件编解码器是否存在（排除仅限 DRM 的 .secure 编解码器）
     */
    private static boolean hasHardwareCodec(String mimeType, boolean isEncoder) {
        MediaCodecList codecList = new MediaCodecList(MediaCodecList.ALL_CODECS);
        MediaCodecInfo[] codecInfos = codecList.getCodecInfos();

        for (MediaCodecInfo info : codecInfos) {
            if (!isHardwareAccelerated(info) || isSecureCodecName(info.getName())) continue;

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

    /** 排除 DRM 专用的安全编解码器，普通投屏 Surface 无法使用。 */
    public static boolean isSecureCodecName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.US);
        return lower.endsWith(".secure") || lower.contains(".secure.");
    }

    /** 判断是否为低功耗受限硬件编码器变体。 */
    private static boolean isLowPowerCodecName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.US);
        return lower.contains(".low_power") || lower.contains(".lowpower");
    }

    /** 判断是否为 Codec2 硬件编码器（在高通等平台上通常比旧 OMX 封装更稳定且更少触发多 Slice）。 */
    static boolean isCodec2HardwareName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.US);
        return lower.startsWith("c2.")
                && !lower.startsWith("c2.android.")
                && !isSecureCodecName(lower)
                && !isLowPowerCodecName(lower);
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
            if (!isHardwareAccelerated(info) || !info.isEncoder()
                    || isSecureCodecName(info.getName())) continue;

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
                if (!info.isEncoder() || !isHardwareAccelerated(info)
                        || isSecureCodecName(info.getName())) continue;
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
            int[] bestLimits = null;
            for (MediaCodecInfo info : codecList.getCodecInfos()) {
                if (info.isEncoder() || !isHardwareAccelerated(info)
                        || isSecureCodecName(info.getName())) continue;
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
                        int[] candidate = new int[]{maxW, maxH, mbRate};
                        if (bestLimits == null || candidate[2] > bestLimits[2]
                                || (candidate[2] == bestLimits[2]
                                && (long) candidate[0] * candidate[1] > (long) bestLimits[0] * bestLimits[1])) {
                            bestLimits = candidate;
                        }
                    }
                }
            }
            return bestLimits;
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 计算推荐码率（兼容旧 3 参签名，默认按 AVC 曲线计算）
     */
    public static int calculateRecommendedBitrate(int width, int height, int fps) {
        return calculateRecommendedBitrate(width, height, fps, MIME_AVC);
    }

    /**
     * 计算推荐码率（按 HEVC / AVC 区分曲线，兼顾文字锐度、无线带宽余量与单 Slice 稳定性）
     */
    public static int calculateRecommendedBitrate(int width, int height, int fps, String mimeType) {
        boolean isHevc = MIME_HEVC.equalsIgnoreCase(mimeType) || "hevc".equalsIgnoreCase(mimeType);
        int pixels = width * height;
        double baseBitrate;
        if (isHevc) {
            if (pixels <= 640 * 360) {
                baseBitrate = 900_000;     // 360p HEVC: 0.9Mbps
            } else if (pixels <= 1280 * 720) {
                baseBitrate = 2_400_000;   // 720p HEVC: 2.4Mbps
            } else if (pixels <= 1920 * 1080) {
                baseBitrate = 4_500_000;   // 1080p HEVC: 4.5Mbps (60fps≈6.75Mbps)
            } else if (pixels <= 2560 * 1600) {
                baseBitrate = 7_500_000;   // 1440p/2K HEVC: 7.5Mbps (60fps≈11.25Mbps)
            } else {
                baseBitrate = 10_500_000;  // 4K HEVC: 10.5Mbps (60fps≈15.75Mbps)
            }
        } else {
            if (pixels <= 640 * 360) {
                baseBitrate = 1_200_000;   // 360p AVC: 1.2Mbps
            } else if (pixels <= 1280 * 720) {
                baseBitrate = 3_200_000;   // 720p AVC: 3.2Mbps
            } else if (pixels <= 1920 * 1080) {
                // 1080p AVC 适度收敛码率，避免高通 OMX 编码器在瞬间高码率下拆分多 Slice 触发电视盒子驱动异常
                baseBitrate = 5_500_000;   // 1080p AVC: 5.5Mbps (60fps≈8.25Mbps)
            } else if (pixels <= 2560 * 1600) {
                baseBitrate = 9_500_000;   // 1440p/2K AVC: 9.5Mbps
            } else {
                baseBitrate = 14_000_000;  // 4K AVC: 14Mbps
            }
        }

        double fpsFactor = 1.0 + (fps - 30) / 60.0;
        if (fps <= 30) fpsFactor = 1.0;
        int bitrate = (int) (baseBitrate * fpsFactor);

        int maxBitrate = fps >= 120 ? 22_000_000 : (fps >= 60 ? 16_000_000 : 12_000_000);
        return Math.min(bitrate, maxBitrate);
    }

    /** 将 MIME 或协议编码键转为界面展示标签（H.265 / H.264）。 */
    public static String getCodecDisplayLabel(String codecOrMime) {
        if (codecOrMime != null
                && ("hevc".equalsIgnoreCase(codecOrMime) || MIME_HEVC.equalsIgnoreCase(codecOrMime))) {
            return "H.265";
        }
        return "H.264";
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

    /** 查找首选硬件编码器名称（优先 Codec2 硬件编码器，排除安全与低功耗变体），找不到时返回 null。 */
    public static String findPreferredHardwareEncoderName(String mimeType) {
        MediaCodecList codecList = new MediaCodecList(MediaCodecList.ALL_CODECS);
        String fallbackHw = null;
        for (MediaCodecInfo info : codecList.getCodecInfos()) {
            if (!info.isEncoder() || !isHardwareAccelerated(info)) continue;
            String name = info.getName();
            if (isSecureCodecName(name) || isLowPowerCodecName(name)) continue;
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mimeType)) {
                    if (isCodec2HardwareName(name)) {
                        return name;
                    }
                    if (fallbackHw == null) {
                        fallbackHw = name;
                    }
                    break;
                }
            }
        }
        return fallbackHw;
    }

    /** 查找首选硬件编码器名称，找不到时返回 null。 */
    public static String findHardwareEncoderName(String mimeType) {
        return findPreferredHardwareEncoderName(mimeType);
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
