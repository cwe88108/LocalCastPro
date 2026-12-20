package com.localcast.pro.core;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.view.Surface;

import com.localcast.pro.utils.CodecUtils;
import com.localcast.pro.utils.Logger;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 极低延迟视频解码器（接收端）
 *
 * 低延迟核心设计（参考 Scrcpy）：
 * 1. 零中间帧队列：网络读线程收到帧后直接提交给 MediaCodec 输入缓冲区，消除队列排队延迟
 * 2. 独立阻塞输出线程：dequeueOutputBuffer(10ms) 硬件解码完成微秒级唤醒立即上屏，零轮询等待、零 CPU 空转
 * 3. 输出追赶策略：若同时存在多帧已解码输出，跳过旧帧直接渲染最新一帧，杜绝延迟累积
 * 4. 硬件低延迟配置：启用 KEY_LOW_LATENCY(API 30+)、KEY_PRIORITY=0、最高运行频率
 */
public class VideoDecoder {

    private static final String TAG = "VideoDecoder";
    private static final int NORMAL_INPUT_TIMEOUT_US = 10000;
    private static final int PRIORITY_INPUT_TIMEOUT_US = 15000;
    private static final int OUTPUT_TIMEOUT_US = 10000;
    private static final int MIN_VALID_DIMENSION = 128;
    private static final int STALL_MIN_INPUT_FRAMES = 25;
    private static final long STALL_TIMEOUT_MS = 1000L;

    private volatile MediaCodec decoder;
    private Surface outputSurface;
    private Thread drainThread;

    private final Object inputLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean inputBlocked = new AtomicBoolean(false);
    private final AtomicBoolean configured = new AtomicBoolean(false);
    private final AtomicBoolean released = new AtomicBoolean(false);
    private final AtomicBoolean recoveryDispatched = new AtomicBoolean(false);
    private final AtomicInteger inputsSinceLastOutput = new AtomicInteger(0);
    private volatile long firstUnrenderedInputMs = 0L;
    private int softFlushAttempts = 0;
    private long lastLocalPtsUs = 0;
    private boolean awaitingKeyFrame = false;

    private String mimeType;
    private int videoWidth;
    private int videoHeight;
    private int configWidth;
    private int configHeight;

    private OnDecoderReadyListener readyListener;
    private OnErrorListener errorListener;
    private OnRecoveryListener recoveryListener;

    public interface OnDecoderReadyListener {
        void onDecoderReady(int width, int height);
    }

    public interface OnErrorListener {
        void onError(Exception e);
    }

    public interface OnRecoveryListener {
        void onDecoderRecoveryNeeded(boolean hardResetRequired, String reason);
    }

    public boolean configure(String mimeType, Surface surface, int width, int height) {
        return configure(mimeType, surface, width, height, null, 0);
    }

    public boolean configure(String mimeType, Surface surface, int width, int height,
                             byte[] csd, int csdLength) {
        this.mimeType = mimeType;
        this.outputSurface = surface;
        this.configWidth = width;
        this.configHeight = height;

        if (tryConfigure(mimeType, surface, width, height, csd, csdLength, true)) {
            return true;
        }
        // 部分老旧驱动不支持低延迟扩展参数，降级为基础配置重试
        Logger.w(TAG, "Low-latency decoder configure failed, retrying standard format");
        if (tryConfigure(mimeType, surface, width, height, csd, csdLength, false)) {
            return true;
        }
        // 不再在解码器内部无协商静默将 HEVC 降级为 AVC（避免把 HEVC CSD 喂给 AVC 解码器并导致收发失配黑屏）；
        // 由 ReceiverManager 统一协调反向控制帧通知发送端切回 AVC 后再重建解码器。
        return false;
    }

    private boolean tryConfigure(String mime, Surface surface, int width, int height,
                                 byte[] csd, int csdLength, boolean lowLatency) {
        released.set(false);
        inputBlocked.set(false);
        recoveryDispatched.set(false);
        inputsSinceLastOutput.set(0);
        firstUnrenderedInputMs = 0L;
        softFlushAttempts = 0;
        awaitingKeyFrame = false;
        try {
            decoder = MediaCodec.createDecoderByType(mime);
            if (decoder == null) {
                Logger.e(TAG, "createDecoderByType returned null for: " + mime);
                return false;
            }

            int safeW = width > 0 ? width : 1920;
            int safeH = height > 0 ? height : 1080;
            MediaFormat format = MediaFormat.createVideoFormat(mime, safeW, safeH);
            format.setInteger(MediaFormat.KEY_WIDTH, safeW);
            format.setInteger(MediaFormat.KEY_HEIGHT, safeH);

            if (lowLatency) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0);
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                }
            }

            if (csd != null && csdLength > 0) {
                ByteBuffer csdBuffer = ByteBuffer.allocate(csdLength);
                csdBuffer.put(csd, 0, csdLength);
                csdBuffer.flip();
                format.setByteBuffer("csd-0", csdBuffer);
                Logger.i(TAG, "Configuring decoder with csd-0 (" + csdLength + " bytes)");
            }

            decoder.configure(format, surface, null, 0);
            decoder.start();

            configured.set(true);
            Logger.i(TAG, "Decoder configured: " + mime + " hint=" + safeW + "x" + safeH
                    + (lowLatency ? " [low-latency]" : " [standard]")
                    + (csd != null && csdLength > 0 ? " (with csd-0)" : ""));
            return true;
        } catch (Exception e) {
            Logger.e(TAG, "Failed to configure decoder: " + mime + " lowLatency=" + lowLatency, e);
            releaseDecoderInternal();
            configured.set(false);
            return false;
        }
    }

    public void start() {
        if (!configured.get()) {
            Logger.e(TAG, "Decoder not configured");
            return;
        }

        running.set(true);
        drainThread = new Thread(this::drainLoop, "VideoDrainThread");
        drainThread.setPriority(Thread.MAX_PRIORITY);
        drainThread.start();

        tryQueryInitialOutputFormat();
        Logger.i(TAG, "Decoder started (zero-queue low-latency mode)");
    }

    /**
     * 向 MediaCodec 提交编码帧（保留 10ms 阻塞预算避免因硬件输入队列短暂切换丢帧破坏 H.264 参考链；
     * 若极端阻塞超时，则等待下一关键帧同步恢复，防止 frame_num 断层导致解码器画面卡死）。
     */
    public void queueInput(byte[] data, int size, long pts, boolean isKeyFrame, boolean isConfig) {
        if (!running.get() || inputBlocked.get() || data == null || size <= 0) return;

        synchronized (inputLock) {
            MediaCodec codec = this.decoder;
            if (!running.get() || inputBlocked.get() || codec == null) return;

            if (awaitingKeyFrame) {
                if (!isConfig && !isKeyFrame) {
                    return;
                }
                if (isKeyFrame) {
                    awaitingKeyFrame = false;
                }
            }

            try {
                int timeoutUs = (isKeyFrame || isConfig)
                        ? PRIORITY_INPUT_TIMEOUT_US : NORMAL_INPUT_TIMEOUT_US;
                int inputIndex = codec.dequeueInputBuffer(timeoutUs);
                if (inputIndex < 0) {
                    if (!isConfig) {
                        // 无论 P 帧还是关键帧超时被跳过，都必须等待下一个关键帧并请求发送端补发，防止参考链断裂
                        awaitingKeyFrame = true;
                        Logger.w(TAG, "Decoder input timeout (key=" + isKeyFrame + "), requesting keyframe");
                        if (recoveryListener != null) {
                            recoveryListener.onDecoderRecoveryNeeded(false, "Decoder input buffer timeout");
                        }
                    }
                    return;
                }

                ByteBuffer inputBuffer = codec.getInputBuffer(inputIndex);
                if (inputBuffer == null) {
                    codec.queueInputBuffer(inputIndex, 0, 0, 0, 0);
                    return;
                }

                inputBuffer.clear();
                if (size > inputBuffer.remaining()) {
                    Logger.w(TAG, "Video frame too large for input buffer: "
                            + size + " > " + inputBuffer.remaining());
                    codec.queueInputBuffer(inputIndex, 0, 0, 0, 0);
                    return;
                }
                inputBuffer.put(data, 0, size);

                // 必须使用接收端本地单调时钟作为 PTS：MediaCodec 渲染到 SurfaceView 时会透传 PTS 给
                // SurfaceFlinger BufferQueue；若直接传入发送端设备的 uptime 微秒值，会导致跨设备时间差触发
                // "Timestamp seems implausible relative to expectedPresent" 告警并干扰 VSync 调度。
                long nowLocalUs = System.nanoTime() / 1000L;
                long localPtsUs = Math.max(lastLocalPtsUs + 1L, nowLocalUs);
                lastLocalPtsUs = localPtsUs;
                int flags = 0;
                if (isConfig) flags |= MediaCodec.BUFFER_FLAG_CODEC_CONFIG;
                if (isKeyFrame) flags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
                codec.queueInputBuffer(inputIndex, 0, size, localPtsUs, flags);
                if (!isConfig) {
                    if (inputsSinceLastOutput.getAndIncrement() == 0 && firstUnrenderedInputMs == 0L) {
                        firstUnrenderedInputMs = SystemClock.uptimeMillis();
                    }
                }
            } catch (Exception e) {
                if (running.get()) {
                    Logger.e(TAG, "Feed decoder error: " + e.getMessage(), e);
                }
            }
        }
    }

    /** 立即阻断后续输入提交，防止恢复/重建窗口内并发喂帧撞上驱动内部复位。 */
    public void blockInput() {
        inputBlocked.set(true);
    }

    public boolean isInputBlocked() {
        return inputBlocked.get();
    }

    public void stop() {
        releaseSafely(0L);
    }

    public void release() {
        releaseSafely(0L);
        configured.set(false);
    }

    /**
     * 安全释放解码器：先阻断输入并停止渲染循环，可选等待短暂冷却时间让芯片驱动完成内部状态复位
     * （如 Amlogic AML_STATE_FLUSHING-RESCHG / fb_token_clean），再执行 stop()/release()。
     */
    public void releaseSafely(long cooldownBeforeStopMs) {
        inputBlocked.set(true);
        running.set(false);
        Thread t = drainThread;
        drainThread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(350);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (cooldownBeforeStopMs > 0L) {
            try {
                Thread.sleep(cooldownBeforeStopMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (inputLock) {
            releaseDecoderInternal();
        }
        configured.set(false);
    }

    public String getMimeType() { return mimeType; }

    public int getVideoWidth() { return videoWidth; }
    public int getVideoHeight() { return videoHeight; }
    public boolean isRunning() { return running.get(); }

    public void updateOutputSurface(Surface surface) {
        if (surface == null || !surface.isValid()) return;
        synchronized (inputLock) {
            this.outputSurface = surface;
            MediaCodec codec = this.decoder;
            if (running.get() && codec != null) {
                try {
                    codec.setOutputSurface(surface);
                    Logger.i(TAG, "Decoder output surface updated cleanly");
                } catch (Exception e) {
                    Logger.w(TAG, "setOutputSurface failed: " + e.getMessage());
                }
            }
        }
    }

    public void setOnDecoderReadyListener(OnDecoderReadyListener l) { this.readyListener = l; }
    public void setOnErrorListener(OnErrorListener l) { this.errorListener = l; }
    public void setOnRecoveryListener(OnRecoveryListener l) { this.recoveryListener = l; }

    /**
     * 判断硬件解码器上报的输出分辨率是否明显异常（如 Amlogic 微码错乱误报 16x448）。
     */
    static boolean isAnomalousOutputSize(int w, int h, int refW, int refH) {
        if (w <= 0 || h <= 0) return false;
        if (w < MIN_VALID_DIMENSION || h < MIN_VALID_DIMENSION) {
            return true;
        }
        if (refW >= 240 && refH >= 240) {
            long newArea = (long) w * h;
            long refArea = (long) refW * refH;
            if (newArea * 6L < refArea && (w * 3 < refW || h * 3 < refH)) {
                return true;
            }
        }
        return false;
    }

    private void tryQueryInitialOutputFormat() {
        try {
            MediaCodec codec = this.decoder;
            if (codec != null) {
                updateOutputSizeFromFormat(codec.getOutputFormat());
            }
        } catch (Exception e) {
            Logger.d(TAG, "tryQueryInitialOutputFormat not ready yet (expected)");
        }
    }

    private boolean updateOutputSizeFromFormat(MediaFormat format) {
        if (format == null) return true;
        int w = 0;
        int h = 0;
        if (format.containsKey("crop-right") && format.containsKey("crop-left")
                && format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
            w = format.getInteger("crop-right") - format.getInteger("crop-left") + 1;
            h = format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1;
        }
        if ((w <= 0 || h <= 0)
                && format.containsKey(MediaFormat.KEY_WIDTH)
                && format.containsKey(MediaFormat.KEY_HEIGHT)) {
            w = format.getInteger(MediaFormat.KEY_WIDTH);
            h = format.getInteger(MediaFormat.KEY_HEIGHT);
        }
        int refW = videoWidth > 0 ? videoWidth : configWidth;
        int refH = videoHeight > 0 ? videoHeight : configHeight;
        if (isAnomalousOutputSize(w, h, refW, refH)) {
            Logger.e(TAG, "Anomalous decoder output format: " + w + "x" + h
                    + " (expected ~" + refW + "x" + refH + "), triggering decoder recovery");
            triggerHardRecovery("Anomalous decoder output size: " + w + "x" + h);
            return false;
        }
        if (w > 0 && h > 0 && (w != videoWidth || h != videoHeight)) {
            Logger.i(TAG, "Video resolution changed: " + videoWidth + "x" + videoHeight
                    + " -> " + w + "x" + h);
            videoWidth = w;
            videoHeight = h;
            if (readyListener != null) {
                readyListener.onDecoderReady(videoWidth, videoHeight);
            }
        }
        return true;
    }

    private void triggerHardRecovery(String reason) {
        // 第一时间阻断 StreamReadThread 继续向故障驱动喂帧，避免并发撞上内核 reset 窗口
        inputBlocked.set(true);
        if (running.get() && recoveryDispatched.compareAndSet(false, true) && recoveryListener != null) {
            recoveryListener.onDecoderRecoveryNeeded(true, reason);
        }
    }

    /**
     * 在 DrainThread 内部串行执行软 flush 自愈（零多线程 MediaCodec 竞态，不销毁驱动 fb_token），
     * 成功后通知上层请求发送端立即补发 CSD + IDR 关键帧。
     */
    private boolean trySoftFlushInDrainLoop(MediaCodec codec) {
        inputBlocked.set(true);
        synchronized (inputLock) {
            if (!running.get() || this.decoder != codec) {
                return false;
            }
            try {
                codec.flush();
                inputsSinceLastOutput.set(0);
                firstUnrenderedInputMs = 0L;
                awaitingKeyFrame = true;
                softFlushAttempts++;
                inputBlocked.set(false);
                Logger.w(TAG, "Soft flush recovery executed (attempt #" + softFlushAttempts
                        + "), requesting remote CSD + IDR");
                return true;
            } catch (Exception e) {
                Logger.e(TAG, "Soft flush recovery failed, escalating to hard reset", e);
                return false;
            }
        }
    }

    private void drainLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (Exception ignored) {}

        Logger.i(TAG, "Drain loop started");
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

        while (running.get()) {
            MediaCodec codec = this.decoder;
            if (codec == null) break;
            try {
                int outputIndex = codec.dequeueOutputBuffer(bufferInfo, OUTPUT_TIMEOUT_US);
                if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    long startWait = firstUnrenderedInputMs;
                    if (inputsSinceLastOutput.get() >= STALL_MIN_INPUT_FRAMES
                            && startWait > 0L
                            && SystemClock.uptimeMillis() - startWait >= STALL_TIMEOUT_MS) {
                        Logger.e(TAG, "Decoder stalled: " + inputsSinceLastOutput.get()
                                + " inputs with 0 output for >" + STALL_TIMEOUT_MS + "ms");
                        if (softFlushAttempts < 1 && trySoftFlushInDrainLoop(codec)) {
                            if (recoveryListener != null) {
                                recoveryListener.onDecoderRecoveryNeeded(false, "Decoder stalled soft flush");
                            }
                            continue;
                        }
                        triggerHardRecovery("Decoder output stalled");
                        break;
                    }
                    continue;
                }
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!updateOutputSizeFromFormat(codec.getOutputFormat())) {
                        break;
                    }
                    continue;
                }
                if (outputIndex < 0) continue;

                // 若解码器内部已积压多帧，跳过旧帧只渲染最新一帧
                int latestIndex = outputIndex;
                boolean formatAborted = false;
                while (running.get()) {
                    int nextIndex = codec.dequeueOutputBuffer(bufferInfo, 0);
                    if (nextIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!updateOutputSizeFromFormat(codec.getOutputFormat())) {
                            formatAborted = true;
                            break;
                        }
                        continue;
                    }
                    if (nextIndex < 0) break;
                    codec.releaseOutputBuffer(latestIndex, false);
                    latestIndex = nextIndex;
                }
                if (formatAborted) {
                    codec.releaseOutputBuffer(latestIndex, false);
                    break;
                }

                // 立即渲染最新帧到 Surface（零拷贝）
                codec.releaseOutputBuffer(latestIndex, true);
                inputsSinceLastOutput.set(0);
                firstUnrenderedInputMs = 0L;
                softFlushAttempts = 0;
            } catch (Exception e) {
                if (running.get()) {
                    String errorMsg = "Drain loop error: " + (e.getMessage() != null ? e.getMessage() : "unknown");
                    Logger.e(TAG, errorMsg, e);
                    if (errorListener != null) {
                        errorListener.onError(new Exception(errorMsg, e));
                    }
                }
                break;
            }
        }
        Logger.i(TAG, "Drain loop stopped");
    }

    private void releaseDecoderInternal() {
        if (!released.compareAndSet(false, true)) return;
        MediaCodec codec = this.decoder;
        this.decoder = null;
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception e) {
                Logger.e(TAG, "Error stopping decoder", e);
            }
            try {
                codec.release();
            } catch (Exception e) {
                Logger.e(TAG, "Error releasing decoder", e);
            }
        }
    }
}
