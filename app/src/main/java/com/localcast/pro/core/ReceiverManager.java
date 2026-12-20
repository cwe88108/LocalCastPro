package com.localcast.pro.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;

import com.localcast.pro.utils.CodecUtils;
import com.localcast.pro.utils.DisplayUtils;
import com.localcast.pro.utils.Logger;

import android.graphics.Point;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 接收端管理器
 *
 * 职责：
 * 1. 从StreamTransport接收帧
 * 2. 视频解码并渲染到Surface
 * 3. 音频解码并播放
 * 4. 性能统计
 */
public class ReceiverManager {

    private static final String TAG = "ReceiverManager";

    public static final int DISPLAY_MODE_FIT = 0;
    /** 等比放大裁剪，保持投屏端比例并铺满屏幕（4K 电视全屏推荐） */
    public static final int DISPLAY_MODE_COVER = 1;
    /** 独立缩放 X/Y，可能变形但绝对铺满 */
    public static final int DISPLAY_MODE_STRETCH = 2;
    public static final int DISPLAY_MODE_ORIGINAL = 3;

    private Context context;
    private ConnectionManager connectionManager;

    private VideoDecoder videoDecoder;
    private AudioDecoder audioDecoder;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean audioEnabled = new AtomicBoolean(true);
    private volatile boolean decodersStarted = false;

    private SurfaceHolder surfaceHolder;
    private Surface decoderSurface;

    // 视频实际尺寸（0=未知，由解码器 INFO_OUTPUT_FORMAT_CHANGED 得到）
    private int videoWidth = 0;
    private int videoHeight = 0;
    private int displayWidth = 0;
    private int displayHeight = 0;
    private int displayMode = DISPLAY_MODE_FIT;
    private int screenWidth;
    private int screenHeight;

    // 缓存的视频配置帧（SPS/PPS/VPS）。视频解码器尚未创建时，
    // 发送端先到达的 CSD 帧会被暂存，待解码器 start() 后立即重放，
    // 否则解码器永远拿不到码流权威分辨率/参数集（导致比例错乱）。
    private byte[] pendingVideoConfig = null;
    private int pendingVideoConfigLength = 0;
    private long pendingVideoConfigPts = 0;
    // 保留最近一份有效 CSD 配置副本，供硬件解码器异常重建自愈时直接重新注入
    private volatile byte[] lastVideoConfig = null;
    private volatile long lastKeyframeRequestMs = 0L;
    private volatile long lastDecoderRecoveryMs = 0L;
    private final AtomicBoolean recoveringVideoDecoder = new AtomicBoolean(false);

    private final AtomicLong frameCount = new AtomicLong(0);
    private final AtomicLong totalBytesReceived = new AtomicLong(0);
    private long lastStatsTime = 0;
    private int currentFps = 0;
    private int currentBitrate = 0;

    private OnReceiverStateListener stateListener;

    public interface OnReceiverStateListener {
        void onReceiverReady();
        void onReceiverStopped();
        void onVideoSizeChanged(int width, int height);
        void onDisplaySizeChanged(int displayWidth, int displayHeight);
        void onDisplayModeChanged(int displayMode);
        void onStatsUpdated(int fps, int bitrateKbps, long latencyMs);
        void onError(String error);
    }

    public ReceiverManager(Context context, ConnectionManager connectionManager) {
        this.context = context.getApplicationContext();
        this.connectionManager = connectionManager;
        Point physical = DisplayUtils.getPhysicalScreenSize(context);
        this.screenWidth = physical.x;
        this.screenHeight = physical.y;
        Logger.i(TAG, "Receiver physical screen: " + screenWidth + "x" + screenHeight);
    }

    /**
     * 设置SurfaceHolder
     */
    public void setSurfaceHolder(SurfaceHolder holder) {
        this.surfaceHolder = holder;
        this.decoderSurface = holder.getSurface();

        holder.addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                decoderSurface = holder.getSurface();
                Logger.i(TAG, "Surface created");
                // Surface就绪后启动解码器（处理TCP先于Surface创建的情况）
                if (running.get() && videoDecoder == null) {
                    startVideoDecoder();
                }
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                screenWidth = w;
                screenHeight = h;
                recalculateDisplaySize();
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                decoderSurface = null;
            }
        });
    }

    public void setSurface(Surface surface) {
        this.decoderSurface = surface;
    }

    /**
     * Surface 就绪后安全挂载视频解码器：若会话和读流已启动，仅补启视频解码器而不重置会话与已缓存的 CSD。
     */
    public synchronized void attachSurfaceAndStartVideo(Surface surface) {
        this.decoderSurface = surface;
        if (surface == null || !running.get()) return;
        if (connectionManager.getState() != ConnectionManager.ConnectionState.CONNECTED) return;

        if (!decodersStarted) {
            startDecoders();
        } else if (videoDecoder == null) {
            startVideoDecoder();
            Logger.i(TAG, "Surface attached to active session, video decoder started");
        } else {
            videoDecoder.updateOutputSurface(surface);
        }
    }

    /**
     * 更新 TextureView 实际可见区域尺寸（用于等比缩放/居中计算）。
     * 使用 DisplayMetrics 会与 TextureView 真实尺寸不一致，导致视频偏移。
     */
    public void setViewSize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        this.screenWidth = width;
        this.screenHeight = height;
        recalculateDisplaySize();
    }

    /**
     * 启动接收（初始化，等待TCP连接）
     */
    public void startReceiving() {
        if (running.get()) return;

        try {
            running.set(true);
            lastStatsTime = System.currentTimeMillis();

            Logger.i(TAG, "Receiver initialized, waiting for connection...");

            if (stateListener != null) {
                stateListener.onReceiverReady();
            }
        } catch (Exception e) {
            Logger.e(TAG, "Failed to start receiver", e);
            notifyError("启动接收失败: " + e.getMessage());
        }
    }

    /**
     * 启动解码器（TCP连接建立后调用）
     * 关键修复：始终启动读取循环和心跳，解码器在Surface就绪后启动
     */
    public synchronized void startDecoders() {
        if (!running.get()) {
            Logger.w(TAG, "Receiver not running");
            return;
        }

        // 允许重连：若解码器已启动则先重置
        if (decodersStarted) {
            Logger.i(TAG, "Resetting decoders for new connection");
            resetSession();
        }

        // 获取StreamTransport并注册帧接收回调
        StreamTransport transport = connectionManager.getStreamTransport();
        if (transport == null) {
            Logger.e(TAG, "StreamTransport is null");
            notifyError("传输层未就绪");
            return;
        }

        decodersStarted = true;

        // 用协商尺寸作为初始视频尺寸（解码器 INFO_OUTPUT_FORMAT_CHANGED 之前
        // UI 需要一个合理的尺寸做 transform，否则 videoWidth=0 导致无缩放变换 → 拉伸错乱）
        int negotiatedW = connectionManager.getNegotiatedWidth();
        int negotiatedH = connectionManager.getNegotiatedHeight();
        if (negotiatedW > 0 && negotiatedH > 0) {
            videoWidth = negotiatedW;
            videoHeight = negotiatedH;
            recalculateDisplaySize();
            final int w = videoWidth, h = videoHeight;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (stateListener != null) {
                    stateListener.onVideoSizeChanged(w, h);
                }
            });
        }

        transport.setOnFrameReceivedListener(this::handleFrameReceived);
        transport.setOnErrorListener(error -> {
            Logger.w(TAG, "Stream error: " + error);
            resetSession();
            connectionManager.onTransportFailure(error);
        });

        // 始终启动读取线程（即使Surface未就绪也要读帧更新心跳）
        transport.startReading();

        // The receiver must also send heartbeats. Without this, a sender cannot
        // distinguish a dead receiver from an idle but healthy one.
        connectionManager.startHeartbeat();

        // 启动音频解码器
        if (audioEnabled.get()) {
            Logger.i(TAG, "Attempting to start audio decoder...");
            startAudioDecoder();
        } else {
            Logger.w(TAG, "⚠️ Audio is disabled locally, skipping audio decoder");
        }

        // 尝试启动视频解码器（Surface可能已就绪或稍后就绪）
        if (decoderSurface != null) {
            startVideoDecoder();
            Logger.i(TAG, "Decoders started with surface, receiving frames...");
        } else {
            Logger.i(TAG, "Read loop and heartbeat started, waiting for surface...");
        }
    }

    /**
     * 重置解码会话但保持接收端就绪（等待下一次连接）
     */
    public synchronized void resetSession() {
        decodersStarted = false;
        pendingVideoConfig = null;
        pendingVideoConfigLength = 0;
        lastVideoConfig = null;
        recoveringVideoDecoder.set(false);

        final VideoDecoder vDec = videoDecoder;
        final AudioDecoder aDec = audioDecoder;
        videoDecoder = null;
        audioDecoder = null;
        if (vDec != null) {
            vDec.blockInput();
        }

        if (vDec != null || aDec != null) {
            new Thread(() -> {
                try {
                    if (vDec != null) vDec.release();
                } catch (Exception e) {
                    Logger.e(TAG, "VideoDecoder release error", e);
                }
                try {
                    if (aDec != null) aDec.release();
                } catch (Exception e) {
                    Logger.e(TAG, "AudioDecoder release error", e);
                }
            }, "ReceiverResetThread").start();
        }
        Logger.i(TAG, "Receiver session reset, waiting for reconnect");
    }

    /**
     * 停止接收（非阻塞，不卡UI线程）
     */
    public void stopReceiving() {
        if (!running.getAndSet(false)) return;
        decodersStarted = false;

        Logger.i(TAG, "Stopping receiver...");

        // 将解码器释放移到后台线程（decoder.stop()可能阻塞）
        final VideoDecoder vDec = videoDecoder;
        final AudioDecoder aDec = audioDecoder;
        videoDecoder = null;
        audioDecoder = null;
        if (vDec != null) {
            vDec.blockInput();
        }

        new Thread(() -> {
            try {
                if (vDec != null) vDec.release();
            } catch (Exception e) {
                Logger.e(TAG, "VideoDecoder release error", e);
            }
            try {
                if (aDec != null) aDec.release();
            } catch (Exception e) {
                Logger.e(TAG, "AudioDecoder release error", e);
            }
            Logger.i(TAG, "Receiver background cleanup completed");
        }, "ReceiverCleanupThread").start();

        Logger.i(TAG, "Receiver stopped. Frames: " + frameCount.get() +
                ", Bytes: " + totalBytesReceived.get());

        if (stateListener != null) stateListener.onReceiverStopped();
    }

    public void release() {
        stopReceiving();
    }

    public void setDisplayMode(int mode) {
        this.displayMode = mode;
        recalculateDisplaySize();
        
        // 通知UI更新显示模式
        new Handler(Looper.getMainLooper()).post(() -> {
            if (stateListener != null) {
                stateListener.onDisplayModeChanged(mode);
            }
        });
    }

    public int getDisplayMode() { return displayMode; }
    public int getDisplayWidth() { return displayWidth; }
    public int getDisplayHeight() { return displayHeight; }
    public int getVideoWidth() { return videoWidth; }
    public int getVideoHeight() { return videoHeight; }
    public boolean isRunning() { return running.get(); }

    public void setAudioEnabled(boolean enabled) { this.audioEnabled.set(enabled); }
    public int getCurrentFps() { return currentFps; }
    public int getCurrentBitrate() { return currentBitrate; }

    public void setOnReceiverStateListener(OnReceiverStateListener listener) {
        this.stateListener = listener;
    }

    // ==================== 帧接收处理 ====================

    /**
     * 处理接收到的帧（由StreamTransport回调）
     */
    private void handleFrameReceived(byte type, long timestamp, byte flags, byte[] data, int length) {
        if (!running.get()) return;

        // 更新心跳
        connectionManager.updateHeartbeat();

        switch (type) {
            case StreamTransport.TYPE_VIDEO:
                handleVideoFrame(timestamp, flags, data, length);
                break;
            case StreamTransport.TYPE_AUDIO:
                handleAudioFrame(timestamp, data, length);
                break;
            case StreamTransport.TYPE_HEARTBEAT:
                connectionManager.handleHeartbeatFrame(timestamp, flags);
                break;
            case StreamTransport.TYPE_CONTROL:
                handleControlFrame(data, length);
                break;
        }
    }

    private void handleVideoFrame(long timestamp, byte flags, byte[] data, int length) {
        boolean isKeyFrame = (flags & StreamTransport.FLAG_KEYFRAME) != 0;
        boolean isConfig = (flags & StreamTransport.FLAG_CONFIG) != 0;

        if (isConfig && data != null && length > 0) {
            byte[] copy = new byte[length];
            System.arraycopy(data, 0, copy, 0, length);
            lastVideoConfig = copy;
        }

        // 关键修复：解码器尚未创建或正在自愈重建时，CSD(SPS/PPS/VPS) 配置帧必须缓存，
        // 待解码器 start() 后立即重放。否则解码器永远拿不到码流权威分辨率，
        // 只能用协商值（可能与实际编码尺寸不一致）→ 比例错乱。
        VideoDecoder currentDecoder = this.videoDecoder;
        if (currentDecoder == null || !currentDecoder.isRunning()) {
            if (isConfig && data != null && length > 0) {
                pendingVideoConfig = new byte[length];
                System.arraycopy(data, 0, pendingVideoConfig, 0, length);
                pendingVideoConfigLength = length;
                pendingVideoConfigPts = timestamp;
                Logger.i(TAG, "Video decoder not ready, cached CSD config frame (" + 
                         length + " bytes, pts=" + timestamp + ")");
            } else {
                Logger.w(TAG, "Dropping video frame before decoder ready: isConfig=" + 
                         isConfig + ", length=" + length);
            }
            return;
        }

        // 喂数据给解码器（若已进入阻断/复位冷却窗口则直接跳过，避免并发触发驱动缺陷）
        if (currentDecoder.isInputBlocked()) {
            return;
        }
        currentDecoder.queueInput(data, length, timestamp, isKeyFrame, isConfig);

        // 更新统计（按 1 秒窗口刷新，不再等满 60 帧）
        frameCount.incrementAndGet();
        totalBytesReceived.addAndGet(length);
        updateStats();
    }

    private void handleAudioFrame(long timestamp, byte[] data, int length) {
        if (audioDecoder == null) {
            Logger.w(TAG, "⚠️ Received audio frame but decoder is NULL");
            return;
        }
        if (!audioDecoder.isRunning()) {
            Logger.w(TAG, "⚠️ Received audio frame but decoder is NOT RUNNING");
            return;
        }
        
        Logger.d(TAG, "📥 Received audio frame: length=" + length + ", pts=" + timestamp);
        audioDecoder.queueInput(data, 0, length, timestamp);
    }

    /**
     * 处理控制命令帧
     * command_type: 1=fullscreen_enter, 2=fullscreen_exit, 3=video_reconfigure
     */
    private void handleControlFrame(byte[] data, int length) {
        if (data == null || length < 1) {
            Logger.w(TAG, "Invalid control frame");
            return;
        }

        byte commandType = data[0];
        Logger.i(TAG, "Received control command: type=" + commandType);

        switch (commandType) {
            case StreamTransport.COMMAND_FULLSCREEN_ENTER: // fullscreen_enter: 保持投屏端比例铺满 4K/全屏
                setDisplayMode(DISPLAY_MODE_COVER);
                Logger.i(TAG, "Remote fullscreen -> cover mode");
                break;
            case StreamTransport.COMMAND_FULLSCREEN_EXIT: // fullscreen_exit
                setDisplayMode(DISPLAY_MODE_FIT);
                Logger.i(TAG, "Remote fullscreen exit -> fit mode");
                break;
            case StreamTransport.COMMAND_VIDEO_RECONFIGURE: // video_reconfigure: 发送端横竖屏切换、分辨率重置或编码降级同步
                if (length >= 17) {
                    java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(data, 1, 16);
                    int newW = bb.getInt();
                    int newH = bb.getInt();
                    int srcW = bb.getInt();
                    int srcH = bb.getInt();
                    byte codecFlag = length >= 18 ? data[17] : StreamTransport.RECONFIGURE_CODEC_KEEP;
                    handleRemoteVideoReconfigure(newW, newH, srcW, srcH, codecFlag);
                }
                break;
            default:
                Logger.w(TAG, "Unknown control command type: " + commandType);
                break;
        }
    }

    private synchronized void handleRemoteVideoReconfigure(int newW, int newH, int srcW, int srcH,
                                                           byte codecFlag) {
        if (newW <= 0 || newH <= 0) return;
        if (codecFlag == StreamTransport.RECONFIGURE_CODEC_AVC) {
            connectionManager.setNegotiatedCodec("avc");
        } else if (codecFlag == StreamTransport.RECONFIGURE_CODEC_HEVC) {
            connectionManager.setNegotiatedCodec("hevc");
        }
        Logger.i(TAG, "Remote video reconfigure -> " + connectionManager.getNegotiatedCodec()
                + " " + newW + "x" + newH + " (src=" + srcW + "x" + srcH + ")");
        if (srcW > 0 && srcH > 0) {
            connectionManager.setSenderDimensions(srcW, srcH);
        }
        connectionManager.setNegotiatedDimensions(newW, newH);

        VideoDecoder oldDecoder = this.videoDecoder;
        this.videoDecoder = null;
        pendingVideoConfig = null;
        pendingVideoConfigLength = 0;
        lastVideoConfig = null;
        recoveringVideoDecoder.set(false);
        if (oldDecoder != null) {
            try {
                oldDecoder.blockInput();
                oldDecoder.releaseSafely(80L);
            } catch (Exception e) {
                Logger.e(TAG, "Error releasing old decoder during reconfigure", e);
            }
        }

        videoWidth = newW;
        videoHeight = newH;
        recalculateDisplaySize();
        new Handler(Looper.getMainLooper()).post(() -> {
            if (stateListener != null) {
                stateListener.onVideoSizeChanged(newW, newH);
            }
        });

        if (decoderSurface != null && running.get()) {
            startVideoDecoder();
        }
    }

    // ==================== 解码器 ====================

    private void startVideoDecoder() {
        if (decoderSurface == null) {
            Logger.e(TAG, "No surface for video decoder");
            return;
        }

        String codecMime = connectionManager.getNegotiatedCodec() != null &&
                connectionManager.getNegotiatedCodec().equals("hevc")
                ? CodecUtils.MIME_HEVC : CodecUtils.MIME_AVC;

        // 获取协商的分辨率
        int width = connectionManager.getNegotiatedWidth();
        int height = connectionManager.getNegotiatedHeight();

        try {
            final VideoDecoder createdDecoder = new VideoDecoder();
            videoDecoder = createdDecoder;
            createdDecoder.setOnDecoderReadyListener((w, h) -> {
                videoWidth = w;
                videoHeight = h;
                recalculateDisplaySize();

                new Handler(Looper.getMainLooper()).post(() -> {
                    if (stateListener != null) {
                        stateListener.onVideoSizeChanged(w, h);
                    }
                });
            });
            createdDecoder.setOnRecoveryListener((hardResetRequired, reason) -> {
                if (hardResetRequired) {
                    scheduleVideoDecoderRecovery(createdDecoder, reason);
                } else {
                    requestRemoteKeyFrame();
                }
            });
            createdDecoder.setOnErrorListener(e -> {
                String msg = e != null ? e.getMessage() : "未知错误";
                Logger.e(TAG, "Video decoder error, attempting recovery: " + msg);
                scheduleVideoDecoderRecovery(createdDecoder, msg);
            });

            byte[] csdToUse = pendingVideoConfig != null ? pendingVideoConfig : lastVideoConfig;
            int csdLen = pendingVideoConfig != null ? pendingVideoConfigLength
                    : (csdToUse != null ? csdToUse.length : 0);
            if (!createdDecoder.configure(codecMime, decoderSurface, width, height, csdToUse, csdLen)) {
                if (CodecUtils.MIME_HEVC.equals(codecMime)) {
                    Logger.w(TAG, "HEVC decoder configure failed, requesting remote fallback to AVC");
                    videoDecoder = null;
                    pendingVideoConfig = null;
                    pendingVideoConfigLength = 0;
                    lastVideoConfig = null;
                    connectionManager.setNegotiatedCodec("avc");
                    sendFallbackToAvcCommand();
                    // 立即用 AVC 初始化本地解码器（不带旧 HEVC CSD），静待发送端下发 AVC 配置帧与关键帧
                    if (createdDecoder.configure(CodecUtils.MIME_AVC, decoderSurface, width, height, null, 0)) {
                        videoDecoder = createdDecoder;
                        createdDecoder.start();
                        Logger.i(TAG, "Fallback AVC decoder started, awaiting sender AVC stream");
                        return;
                    }
                }
                videoDecoder = null;
                notifyError("视频解码器配置失败: " + codecMime + " " + width + "x" + height);
                return;
            }

            createdDecoder.start();
            Logger.i(TAG, "Video decoder started: " + codecMime + " " + width + "x" + height +
                    (csdLen > 0 ? " (with csd-0)" : ""));

            // CSD 已在 configure() 阶段作为 csd-0 注入解码器，清理待配置暂存但保留 lastVideoConfig 备用
            if (pendingVideoConfig != null) {
                pendingVideoConfig = null;
                pendingVideoConfigLength = 0;
            }
        } catch (Exception e) {
            Logger.e(TAG, "Failed to start video decoder", e);
            notifyError("视频解码器启动失败: " + (e != null ? e.getMessage() : "未知错误"));
        }
    }

    /** 向发送端请求立即补发 CSD 与 IDR 关键帧，带节流避免高频风暴。 */
    private void requestRemoteKeyFrame() {
        long now = System.currentTimeMillis();
        if (now - lastKeyframeRequestMs < 400L) return;
        lastKeyframeRequestMs = now;
        StreamTransport transport = connectionManager.getStreamTransport();
        if (transport != null && transport.isRunning()) {
            byte[] cmd = new byte[] { StreamTransport.COMMAND_REQUEST_KEYFRAME };
            transport.sendFrame(StreamTransport.TYPE_CONTROL, System.nanoTime(),
                    StreamTransport.FLAG_NONE, cmd, 1);
            Logger.w(TAG, "Requested remote keyframe recovery");
        }
    }

    /** 接收端 HEVC 硬解异常时，通知发送端同步回退到 H.264(AVC) 防止单边降级黑屏。 */
    private void sendFallbackToAvcCommand() {
        StreamTransport transport = connectionManager.getStreamTransport();
        if (transport != null && transport.isRunning()) {
            byte[] cmd = new byte[] { StreamTransport.COMMAND_CODEC_FALLBACK_AVC };
            transport.sendFrame(StreamTransport.TYPE_CONTROL, System.nanoTime(),
                    StreamTransport.FLAG_NONE, cmd, 1);
            Logger.w(TAG, "Sent COMMAND_CODEC_FALLBACK_AVC to sender");
        }
    }

    /** 在独立线程重建卡死或异常分辨率的硬件视频解码器，防止死锁于 DrainThread 并自愈恢复画面。 */
    private void scheduleVideoDecoderRecovery(VideoDecoder failedDecoder, String reason) {
        if (!running.get() || !decodersStarted || failedDecoder == null) return;
        failedDecoder.blockInput();
        long now = System.currentTimeMillis();
        if (now - lastDecoderRecoveryMs < 1500L) return;
        if (!recoveringVideoDecoder.compareAndSet(false, true)) return;
        lastDecoderRecoveryMs = now;

        new Thread(() -> {
            try {
                recoverVideoDecoderInternal(failedDecoder, reason);
            } finally {
                recoveringVideoDecoder.set(false);
            }
        }, "VideoDecoderRecoverThread").start();
    }

    private synchronized void recoverVideoDecoderInternal(VideoDecoder failedDecoder, String reason) {
        if (!running.get() || !decodersStarted || this.videoDecoder != failedDecoder) {
            return;
        }
        Logger.w(TAG, "Recovering video decoder (" + reason + ")");
        this.videoDecoder = null;
        try {
            // 先阻断输入并冷却 150ms，避开 Amlogic 驱动 AML_STATE_FLUSHING-RESCHG 复位窗口的 fb_token 竞态
            failedDecoder.releaseSafely(150L);
        } catch (Exception e) {
            Logger.e(TAG, "Error releasing failed decoder during recovery", e);
        }

        int negotiatedW = connectionManager.getNegotiatedWidth();
        int negotiatedH = connectionManager.getNegotiatedHeight();
        if (negotiatedW > 0 && negotiatedH > 0) {
            videoWidth = negotiatedW;
            videoHeight = negotiatedH;
            recalculateDisplaySize();
        }
        if (decoderSurface != null && decoderSurface.isValid() && running.get()) {
            startVideoDecoder();
        }
        requestRemoteKeyFrame();
    }

    private void startAudioDecoder() {
        try {
            Logger.i(TAG, "Creating audio decoder...");
            audioDecoder = new AudioDecoder();
            audioDecoder.setOnErrorListener(e -> Logger.e(TAG, "❌ Audio decoder error", e));

            if (!audioDecoder.start()) {
                Logger.e(TAG, "❌ Audio decoder start FAILED");
                audioEnabled.set(false);
                audioDecoder = null;
            } else {
                Logger.i(TAG, "✅ Audio decoder started successfully");
            }
        } catch (Exception e) {
            Logger.e(TAG, "❌ Failed to create audio decoder", e);
            audioEnabled.set(false);
            audioDecoder = null;
        }
    }

    // ==================== 显示尺寸 ====================

    public void recalculateDisplaySize() {
        if (videoWidth <= 0 || videoHeight <= 0) return;
        if (screenWidth <= 0 || screenHeight <= 0) return;

        switch (displayMode) {
            case DISPLAY_MODE_COVER:
            case DISPLAY_MODE_STRETCH:
                displayWidth = screenWidth;
                displayHeight = screenHeight;
                break;
            case DISPLAY_MODE_ORIGINAL:
                displayWidth = videoWidth;
                displayHeight = videoHeight;
                break;
            case DISPLAY_MODE_FIT:
            default:
                float videoRatio = (float) videoWidth / videoHeight;
                float screenRatio = (float) screenWidth / screenHeight;
                if (videoRatio > screenRatio) {
                    displayWidth = screenWidth;
                    displayHeight = (int) (screenWidth / videoRatio);
                } else {
                    displayHeight = screenHeight;
                    displayWidth = (int) (screenHeight * videoRatio);
                }
                break;
        }

        new Handler(Looper.getMainLooper()).post(() -> {
            if (stateListener != null) {
                stateListener.onDisplaySizeChanged(displayWidth, displayHeight);
            }
        });
    }

    // ==================== 统计 ====================

    private void updateStats() {
        long now = System.currentTimeMillis();
        long elapsed = now - lastStatsTime;

        if (elapsed >= 1000) {
            long frames = frameCount.get();
            long bytes = totalBytesReceived.get();

            int negotiatedFps = connectionManager.getNegotiatedFps();
            currentFps = Math.min((int) (frames * 1000.0 / elapsed),
                    negotiatedFps > 0 ? negotiatedFps : 30);
            // bytes * 8 / elapsed(ms) 单位本身就是 kbps
            currentBitrate = (int) (bytes * 8.0 / elapsed);

            frameCount.set(0);
            totalBytesReceived.set(0);
            lastStatsTime = now;

            if (stateListener != null) {
                stateListener.onStatsUpdated(currentFps, currentBitrate,
                        connectionManager.getEstimatedLatencyMs());
            }
        }
    }

    // ==================== 辅助方法 ====================

    private void notifyError(String error) {
        Logger.e(TAG, error);
        new Handler(Looper.getMainLooper()).post(() -> {
            if (stateListener != null) stateListener.onError(error);
        });
    }
}
