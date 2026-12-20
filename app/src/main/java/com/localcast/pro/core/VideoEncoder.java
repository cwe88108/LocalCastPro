package com.localcast.pro.core;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import com.localcast.pro.utils.CodecUtils;
import com.localcast.pro.utils.Logger;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 视频编码器（发送端）
 *
 * 关键特性：
 * 1. Surface输入模式（零拷贝）
 * 2. 强制硬件编码（HEVC > AVC）
 * 3. NAL单元格式转换为Annex B（起始码0x00000001）
 * 4. 配置数据（SPS/PPS/VPS）单独输出
 */
public class VideoEncoder {

    private static final String TAG = "VideoEncoder";
    private static final int TIMEOUT_US = 10000;

    private MediaCodec encoder;
    private Surface inputSurface;
    private HandlerThread encoderThread;
    private Handler encoderHandler;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean configured = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);

    private String mimeType;
    private String selectedCodecName;
    private int width;
    private int height;
    private int bitrate;
    private int fps;
    private boolean forceHardwareCodec = true;
    private boolean disableBFrames = true;
    private int iFrameIntervalSec = 1;
    private byte[] outputCopyBuf = new byte[64 * 1024];

    private OnEncodedDataListener dataListener;
    private OnErrorListener errorListener;

    public interface OnEncodedDataListener {
        void onEncodedData(byte[] data, int offset, int size, long pts,
                           boolean isKeyFrame, boolean isConfig);
    }

    public interface OnErrorListener {
        void onError(Exception e);
    }

    /**
     * 配置编码器
     */
    public boolean configure(String mimeType, int width, int height, int bitrate, int fps) {
        return configure(mimeType, width, height, bitrate, fps, true, true, 1);
    }

    /**
     * 配置编码器（支持高级编码设置）
     */
    public boolean configure(String mimeType, int width, int height, int bitrate, int fps,
                             boolean forceHardwareCodec, boolean disableBFrames, int iFrameIntervalSec) {
        return configure(mimeType, width, height, bitrate, fps,
                forceHardwareCodec, disableBFrames, iFrameIntervalSec, true);
    }

    /**
     * 配置编码器（可控制是否允许内部静默 HEVC->AVC 回退；推荐由调用方协同接收端执行降级）
     */
    public boolean configure(String mimeType, int width, int height, int bitrate, int fps,
                             boolean forceHardwareCodec, boolean disableBFrames, int iFrameIntervalSec,
                             boolean allowInternalHevcFallback) {
        this.mimeType = mimeType;
        this.selectedCodecName = null;
        this.width = width;
        this.height = height;
        this.bitrate = bitrate;
        this.fps = fps;
        this.forceHardwareCodec = forceHardwareCodec;
        this.disableBFrames = disableBFrames;
        this.iFrameIntervalSec = Math.max(1, Math.min(10, iFrameIntervalSec));

        if (tryConfigureWithFallback(mimeType, width, height, bitrate, fps)) {
            return true;
        }

        // 仅在调用方显式允许时执行内部降级，避免单边降级导致接收端解码格式失配黑屏
        if (allowInternalHevcFallback && CodecUtils.MIME_HEVC.equals(mimeType)) {
            Logger.w(TAG, "HEVC failed, fallback to AVC");
            this.mimeType = CodecUtils.MIME_AVC;
            return tryConfigureWithFallback(CodecUtils.MIME_AVC, width, height, bitrate, fps);
        }
        return false;
    }

    private static final class EncoderAttempt {
        final String label;
        final int avcProfile;
        final boolean setOperatingRate;
        final boolean setLatencyKey;
        final boolean setLowLatencyFlag;
        final boolean capMaxInputFps;

        EncoderAttempt(String label, int avcProfile, boolean setOperatingRate,
                       boolean setLatencyKey, boolean setLowLatencyFlag, boolean capMaxInputFps) {
            this.label = label;
            this.avcProfile = avcProfile;
            this.setOperatingRate = setOperatingRate;
            this.setLatencyKey = setLatencyKey;
            this.setLowLatencyFlag = setLowLatencyFlag;
            this.capMaxInputFps = capMaxInputFps;
        }
    }

    private boolean tryConfigureWithFallback(String mime, int w, int h, int br, int fps) {
        EncoderAttempt[] attempts = buildAttemptsForMime(mime);
        String preferredHw = forceHardwareCodec ? CodecUtils.findPreferredHardwareEncoderName(mime) : null;

        if (preferredHw != null) {
            for (EncoderAttempt attempt : attempts) {
                if (tryConfigure(mime, preferredHw, w, h, br, fps, attempt)) {
                    return true;
                }
                Logger.w(TAG, "Preferred encoder attempt failed (" + preferredHw + "): " + attempt.label);
            }
        }

        // 若首选硬件编码器（如 Codec2）不可用或全部失败，回退系统默认编码器兜底
        for (EncoderAttempt attempt : attempts) {
            if (tryConfigure(mime, null, w, h, br, fps, attempt)) {
                return true;
            }
            Logger.w(TAG, "Default encoder attempt failed: " + attempt.label);
        }
        return false;
    }

    private EncoderAttempt[] buildAttemptsForMime(String mime) {
        if (CodecUtils.MIME_HEVC.equals(mime)) {
            return new EncoderAttempt[] {
                    new EncoderAttempt("hevc-full-lowlat", 0, true, true, true, true),
                    new EncoderAttempt("hevc-qcom-safe-lowlat", 0, true, true, false, true),
                    new EncoderAttempt("hevc-standard-capped", 0, false, false, false, true),
                    new EncoderAttempt("hevc-standard", 0, false, false, false, false)
            };
        }
        int baseline = android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
        // 拆解厂商低延迟参数（部分高通 OMX 编码器仅拒绝 KEY_LOW_LATENCY/Short.MAX_VALUE 而返回 -22），
        // 确保降级时不连带丢失 Baseline 单 Slice 与输入帧率上限保护
        return new EncoderAttempt[] {
                new EncoderAttempt("baseline-full-lowlat", baseline, true, true, true, true),
                new EncoderAttempt("baseline-qcom-safe-lowlat", baseline, true, true, false, true),
                new EncoderAttempt("baseline-standard-capped", baseline, false, false, false, true),
                new EncoderAttempt("baseline-standard", baseline, false, false, false, false),
                new EncoderAttempt("auto-qcom-safe-lowlat", 0, true, true, false, true),
                new EncoderAttempt("auto-standard", 0, false, false, false, false)
        };
    }

    private boolean tryConfigure(String mime, String explicitCodecName,
                                 int w, int h, int br, int fps, EncoderAttempt attempt) {
        released.set(false);
        try {
            if (explicitCodecName != null) {
                encoder = MediaCodec.createByCodecName(explicitCodecName);
            } else {
                encoder = MediaCodec.createEncoderByType(mime);
                if (forceHardwareCodec && encoder != null
                        && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                        && !encoder.getCodecInfo().isHardwareAccelerated()) {
                    String hwName = CodecUtils.findHardwareEncoderName(mime);
                    if (hwName != null) {
                        encoder.release();
                        encoder = MediaCodec.createByCodecName(hwName);
                    }
                }
            }
            if (encoder == null) {
                return false;
            }
            selectedCodecName = encoder.getName();
            MediaFormat format = CodecUtils.createVideoEncoderFormat(
                    mime, w, h, br, fps, disableBFrames, iFrameIntervalSec,
                    attempt.setOperatingRate, attempt.avcProfile, 1,
                    attempt.setLatencyKey, attempt.setLowLatencyFlag, attempt.capMaxInputFps);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = encoder.createInputSurface();
            encoder.start();

            // 校验编码器实际输出分辨率
            try {
                MediaFormat actualFormat = encoder.getOutputFormat();
                if (actualFormat.containsKey(MediaFormat.KEY_WIDTH) && 
                    actualFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                    int actualWidth = actualFormat.getInteger(MediaFormat.KEY_WIDTH);
                    int actualHeight = actualFormat.getInteger(MediaFormat.KEY_HEIGHT);
                    if (actualWidth != width || actualHeight != height) {
                        Logger.w(TAG, "Encoder adjusted resolution: requested " + width + "x" + height + 
                                 " → actual " + actualWidth + "x" + actualHeight);
                    } else {
                        Logger.i(TAG, "Encoder output matches requested: " + width + "x" + height);
                    }
                }
            } catch (Exception e) {
                Logger.d(TAG, "Cannot query encoder output format yet (expected during init)");
            }

            configured.set(true);
            Logger.i(TAG, "Encoder configured [" + attempt.label + "] (" + selectedCodecName + "): "
                    + mime + " " + w + "x" + h + "@" + fps + "fps " + (br / 1000) + "kbps");
            return true;
        } catch (Exception e) {
            Logger.e(TAG, "Failed to configure encoder [" + attempt.label + "] ("
                    + (explicitCodecName != null ? explicitCodecName : "default") + "): " + mime, e);
            releaseEncoder();
            configured.set(false);
            return false;
        }
    }

    /**
     * 启动编码循环
     */
    public void start() {
        if (!configured.get()) {
            Logger.e(TAG, "Encoder not configured");
            return;
        }

        running.set(true);
        encoderThread = new HandlerThread("VideoEncoderThread",
                android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        encoderThread.start();
        encoderHandler = new Handler(encoderThread.getLooper());
        encoderHandler.post(this::encodeLoop);

        Logger.i(TAG, "Encoder started");
    }

    /**
     * 停止
     */
    public void stop() {
        running.set(false);
        Handler handler = encoderHandler;
        HandlerThread thread = encoderThread;
        encoderHandler = null;
        encoderThread = null;
        if (handler != null && thread != null && thread.isAlive()) {
            handler.post(this::releaseEncoder);
            thread.quitSafely();
        } else {
            if (thread != null) {
                thread.quitSafely();
            }
            releaseEncoder();
        }
    }

    /**
     * 释放
     */
    public void release() {
        stop();
        configured.set(false);
    }

    public Surface getInputSurface() { return inputSurface; }
    public boolean isRunning() { return running.get(); }
    public String getMimeType() { return mimeType; }
    public String getSelectedCodecName() { return selectedCodecName; }

    public void adjustBitrate(int newBitrate) {
        if (encoder != null && running.get()) {
            this.bitrate = newBitrate;
            android.os.Bundle params = new android.os.Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBitrate);
            encoder.setParameters(params);
        }
    }

    public void requestKeyFrame() {
        MediaCodec codec = this.encoder;
        if (codec != null && running.get()) {
            try {
                android.os.Bundle params = new android.os.Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(params);
            } catch (Exception e) {
                Logger.w(TAG, "requestKeyFrame failed: " + e.getMessage());
            }
        }
    }

    public void setOnEncodedDataListener(OnEncodedDataListener l) { this.dataListener = l; }
    public void setOnErrorListener(OnErrorListener l) { this.errorListener = l; }

    // ==================== 编码循环 ====================

    private void encodeLoop() {
        Logger.i(TAG, "Encode loop started");
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        int consecutiveErrors = 0;

        while (running.get()) {
            try {
                int outputIndex = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US);

                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Logger.i(TAG, "Output format: " + encoder.getOutputFormat());
                    consecutiveErrors = 0;
                    continue;
                }
                if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    consecutiveErrors = 0;
                    continue;
                }
                if (outputIndex < 0) continue;

                ByteBuffer outputBuffer = encoder.getOutputBuffer(outputIndex);
                if (outputBuffer == null) {
                    encoder.releaseOutputBuffer(outputIndex, false);
                    continue;
                }

                boolean isKeyFrame = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_SYNC_FRAME) != 0;
                boolean isConfig = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;

                int size = bufferInfo.size;
                if (size > 0) {
                    // 复用输出缓冲，消除高频大数组分配和双次拷贝
                    if (outputCopyBuf.length < size) {
                        outputCopyBuf = new byte[Math.max(size, outputCopyBuf.length * 2)];
                    }
                    outputBuffer.position(bufferInfo.offset);
                    outputBuffer.get(outputCopyBuf, 0, size);

                    if (hasAnnexBStartCode(outputCopyBuf, 0, size)) {
                        if (dataListener != null) {
                            dataListener.onEncodedData(outputCopyBuf, 0, size,
                                    bufferInfo.presentationTimeUs, isKeyFrame, isConfig);
                        }
                    } else {
                        byte[] annexBData = convertToAnnexB(outputCopyBuf, 0, size);
                        if (dataListener != null && annexBData.length > 0) {
                            dataListener.onEncodedData(annexBData, 0, annexBData.length,
                                    bufferInfo.presentationTimeUs, isKeyFrame, isConfig);
                        }
                    }
                }

                encoder.releaseOutputBuffer(outputIndex, false);
                consecutiveErrors = 0;

            } catch (Exception e) {
                consecutiveErrors++;
                if (running.get()) {
                    Logger.e(TAG, "Encode loop error (" + consecutiveErrors + ")", e);
                    if (consecutiveErrors >= 10) {
                        Logger.e(TAG, "Too many consecutive errors, stopping encoder");
                        if (errorListener != null) errorListener.onError(e);
                        break;
                    }
                }
            }
        }

        releaseEncoder();
        Logger.i(TAG, "Encode loop stopped");
    }

    /**
     * 将长度前缀NAL单元转换为Annex B格式（0x00000001起始码）
     *
     * MediaCodec输出格式：[4字节长度][NAL数据][4字节长度][NAL数据]...
     * Annex B格式：      [0x00000001][NAL数据][0x00000001][NAL数据]...
     */
    private byte[] convertToAnnexB(byte[] data, int offset, int length) {
        if (data == null || length < 4) return data;

        // 检查是否已经是Annex B格式
        if (hasAnnexBStartCode(data, offset)) {
            byte[] result = new byte[length];
            System.arraycopy(data, offset, result, 0, length);
            return result;
        }

        // 转换长度前缀为起始码
        ByteBuffer buf = ByteBuffer.wrap(data, offset, length);
        ByteBuffer output = ByteBuffer.allocate(length + 64); // 预留空间

        try {
            while (buf.remaining() >= 4) {
                int nalLength = buf.getInt();

                if (nalLength <= 0 || nalLength > buf.remaining()) {
                    // 无效长度，可能数据已经是Annex B或损坏
                    break;
                }

                // 写入起始码
                output.put((byte) 0);
                output.put((byte) 0);
                output.put((byte) 0);
                output.put((byte) 1);

                // 写入NAL单元
                byte[] nalUnit = new byte[nalLength];
                buf.get(nalUnit);
                output.put(nalUnit);
            }
        } catch (Exception e) {
            Logger.w(TAG, "NAL conversion partial: " + e.getMessage());
        }

        int outputLength = output.position();
        if (outputLength == 0) {
            // 转换失败，返回原始数据
            byte[] result = new byte[length];
            System.arraycopy(data, offset, result, 0, length);
            return result;
        }

        byte[] result = new byte[outputLength];
        output.flip();
        output.get(result);
        return result;
    }

    /**
     * 检查是否有Annex B起始码
     */
    private boolean hasAnnexBStartCode(byte[] data, int offset) {
        return hasAnnexBStartCode(data, offset, data != null ? data.length - offset : 0);
    }

    private boolean hasAnnexBStartCode(byte[] data, int offset, int length) {
        if (data == null || length < 3) return false;
        if (data[offset] == 0 && data[offset + 1] == 0 && data[offset + 2] == 1) {
            return true;
        }
        return length >= 4 && data[offset] == 0 && data[offset + 1] == 0
                && data[offset + 2] == 0 && data[offset + 3] == 1;
    }

    private void releaseEncoder() {
        if (!released.compareAndSet(false, true)) return;
        MediaCodec codec = this.encoder;
        this.encoder = null;
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception e) {
                Logger.d(TAG, "Ignoring encoder.stop() error during release: " + e.getMessage());
            }
            try {
                codec.release();
            } catch (Exception e) {
                Logger.e(TAG, "Error releasing encoder", e);
            }
        }
        Surface surface = this.inputSurface;
        this.inputSurface = null;
        if (surface != null) {
            try {
                surface.release();
            } catch (Exception e) {
                Logger.e(TAG, "Error releasing surface", e);
            }
        }
    }
}
