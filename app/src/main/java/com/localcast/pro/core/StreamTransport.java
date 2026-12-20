package com.localcast.pro.core;

import com.localcast.pro.utils.Logger;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TCP流式传输层 - 参考Scrcpy的socket传输方式
 *
 * 帧格式（14字节头）：
 * ┌──────────┬──────────────┬──────────┬──────────────┬──────────┐
 * │ 帧类型   │   时间戳     │  标志    │  数据长度    │  数据    │
 * │ 1 byte   │   8 bytes    │  1 byte  │  4 bytes     │  N bytes │
 * └──────────┴──────────────┴──────────┴──────────────┴──────────┘
 *
 * 类型: VIDEO=1, AUDIO=2, HEARTBEAT=3, CONTROL=4
 * 标志: KEYFRAME=0x01, CONFIG=0x02, HEARTBEAT_ACK=0x04
 */
public class StreamTransport {

    private static final String TAG = "StreamTransport";
    public static final int FRAME_HEADER_SIZE = 14;

    // 帧类型
    public static final byte TYPE_VIDEO = 1;
    public static final byte TYPE_AUDIO = 2;
    public static final byte TYPE_HEARTBEAT = 3;
    public static final byte TYPE_CONTROL = 4;

    // 帧标志
    public static final byte FLAG_NONE = 0;
    public static final byte FLAG_KEYFRAME = 0x01;
    public static final byte FLAG_CONFIG = 0x02;
    public static final byte FLAG_HEARTBEAT_ACK = 0x04;

    // 控制指令类型
    public static final byte COMMAND_FULLSCREEN_ENTER = 1;
    public static final byte COMMAND_FULLSCREEN_EXIT = 2;
    public static final byte COMMAND_VIDEO_RECONFIGURE = 3;
    public static final byte COMMAND_REQUEST_KEYFRAME = 4;
    public static final byte COMMAND_CODEC_FALLBACK_AVC = 5;

    // COMMAND_VIDEO_RECONFIGURE 可选第 18 字节编解码格式标识（兼容旧版 17 字节载荷）
    public static final byte RECONFIGURE_CODEC_KEEP = 0;
    public static final byte RECONFIGURE_CODEC_AVC = 1;
    public static final byte RECONFIGURE_CODEC_HEVC = 2;

    private Socket socket;
    private DataInputStream inputStream;
    private OutputStream outputStream;
    private final Object writeLock = new Object();
    /** 合并帧头与载荷的单次 syscall 发送缓冲区（受 writeLock 保护，消除每帧 5 次小包发送） */
    private byte[] sendBuffer = new byte[64 * 1024];
    private final AtomicBoolean running = new AtomicBoolean(false);

    // 异步视频发送队列：防止 TCP 短时抖动阻塞编码线程；阈值设 30 帧避免正常 I 帧突发误丢帧破坏 H.264 参考链
    private static final int MAX_PENDING_VIDEO_FRAMES = 30;
    private final Object videoQueueLock = new Object();
    private final ArrayDeque<PendingVideoFrame> videoSendQueue = new ArrayDeque<>(MAX_PENDING_VIDEO_FRAMES + 1);
    private Thread videoSendThread;
    private boolean droppingUntilKeyFrame = false;

    // 接收线程
    private Thread readThread;

    // 回调
    private OnFrameReceivedListener frameListener;
    private OnErrorListener errorListener;

    private static final class PendingVideoFrame {
        final long timestamp;
        final byte flags;
        final byte[] data;
        final int length;

        PendingVideoFrame(long timestamp, byte flags, byte[] data, int offset, int length) {
            this.timestamp = timestamp;
            this.flags = flags;
            this.length = length;
            this.data = new byte[length];
            if (length > 0 && data != null) {
                System.arraycopy(data, offset, this.data, 0, length);
            }
        }
    }

    public interface OnFrameReceivedListener {
        void onFrameReceived(byte type, long timestamp, byte flags, byte[] data, int length);
    }

    public interface OnErrorListener {
        void onError(String error);
    }

    /**
     * 从已建立的Socket创建StreamTransport
     */
    public void attach(Socket socket) throws IOException {
        this.socket = socket;
        this.inputStream = new DataInputStream(socket.getInputStream());
        this.outputStream = socket.getOutputStream();
        this.running.set(true);
        Logger.i(TAG, "StreamTransport attached to " + socket.getRemoteSocketAddress());
    }

    /**
     * 启动接收线程
     */
    public void startReading() {
        if (!running.get() || inputStream == null) {
            Logger.e(TAG, "Cannot start reading: not attached");
            return;
        }
        if (readThread != null && readThread.isAlive()) {
            return;
        }
        readThread = new Thread(this::readLoop, "StreamReadThread");
        readThread.setPriority(Thread.MAX_PRIORITY);
        readThread.start();
    }

    /**
     * 异步低延迟发送视频帧：永不阻塞 VideoEncoder 输出线程。
     * 若网络短暂拥塞导致队列超过上限，自动清理旧 P 帧并请求发送端补发关键帧，既杜绝延迟累积又避免花屏。
     */
    public boolean sendVideoFrameAsync(long timestamp, byte flags, byte[] data, int offset, int length,
                                       Runnable onCongestionRequestKeyFrame) {
        if (!running.get() || outputStream == null || data == null || length <= 0) return false;

        boolean isConfig = (flags & FLAG_CONFIG) != 0;
        boolean isKeyFrame = (flags & FLAG_KEYFRAME) != 0;
        boolean needKeyFrame = false;

        synchronized (videoQueueLock) {
            if (!running.get()) return false;
            ensureVideoSendThreadLocked();

            if (droppingUntilKeyFrame && !isConfig && !isKeyFrame) {
                return false;
            }

            if (isKeyFrame) {
                droppingUntilKeyFrame = false;
                // 丢弃队列中待发的旧普通帧，让关键帧立即抢占发送
                dropPendingNormalFramesLocked();
            } else if (!isConfig && videoSendQueue.size() >= MAX_PENDING_VIDEO_FRAMES) {
                dropPendingNormalFramesLocked();
                droppingUntilKeyFrame = true;
                needKeyFrame = true;
            }

            if (!needKeyFrame) {
                videoSendQueue.offerLast(new PendingVideoFrame(timestamp, flags, data, offset, length));
                videoQueueLock.notifyAll();
            }
        }

        if (needKeyFrame && onCongestionRequestKeyFrame != null) {
            onCongestionRequestKeyFrame.run();
        }
        return !needKeyFrame;
    }

    /**
     * 清空尚未发出的异步视频帧队列：在切换分辨率或编解码格式并下发控制帧前调用，
     * 防止旧格式/旧分辨率视频帧在控制帧之后到达接收端造成解码器错乱。
     */
    public void clearPendingVideoFrames() {
        synchronized (videoQueueLock) {
            videoSendQueue.clear();
            droppingUntilKeyFrame = false;
        }
    }

    private void dropPendingNormalFramesLocked() {
        Iterator<PendingVideoFrame> it = videoSendQueue.iterator();
        while (it.hasNext()) {
            PendingVideoFrame f = it.next();
            if ((f.flags & FLAG_CONFIG) == 0 && (f.flags & FLAG_KEYFRAME) == 0) {
                it.remove();
            }
        }
    }

    private void ensureVideoSendThreadLocked() {
        if (videoSendThread != null && videoSendThread.isAlive()) return;
        videoSendThread = new Thread(this::videoSendLoop, "VideoSendThread");
        videoSendThread.setPriority(Thread.MAX_PRIORITY);
        videoSendThread.start();
    }

    private void videoSendLoop() {
        while (running.get()) {
            PendingVideoFrame frame;
            synchronized (videoQueueLock) {
                while (running.get() && videoSendQueue.isEmpty()) {
                    try {
                        videoQueueLock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (!running.get()) break;
                frame = videoSendQueue.pollFirst();
            }
            if (frame != null) {
                sendFrame(TYPE_VIDEO, frame.timestamp, frame.flags, frame.data, 0, frame.length);
            }
        }
    }

    /**
     * 发送一个帧（线程安全）
     */
    public boolean sendFrame(byte type, long timestamp, byte flags, byte[] data, int length) {
        return sendFrame(type, timestamp, flags, data, 0, length);
    }

    /**
     * 发送一个帧（单次 syscall 合并 14 字节帧头与载荷，消除 Wi-Fi 小包碎片与延迟）
     */
    public boolean sendFrame(byte type, long timestamp, byte flags, byte[] data, int offset, int length) {
        if (!running.get() || outputStream == null) return false;
        int payloadLen = (length > 0 && data != null) ? length : 0;
        int totalLen = FRAME_HEADER_SIZE + payloadLen;

        synchronized (writeLock) {
            OutputStream out = this.outputStream;
            if (!running.get() || out == null) return false;
            try {
                if (sendBuffer.length < totalLen) {
                    sendBuffer = new byte[Math.max(totalLen, sendBuffer.length * 2)];
                }
                writeHeader(sendBuffer, type, timestamp, flags, payloadLen);
                if (payloadLen > 0) {
                    System.arraycopy(data, offset, sendBuffer, FRAME_HEADER_SIZE, payloadLen);
                }
                out.write(sendBuffer, 0, totalLen);
                out.flush();
                return true;
            } catch (IOException e) {
                if (running.get()) {
                    Logger.e(TAG, "Send frame error", e);
                    running.set(false);
                    if (errorListener != null) {
                        errorListener.onError("发送失败: " + e.getMessage());
                    }
                }
                return false;
            }
        }
    }

    /**
     * 安全发送心跳（失败不影响传输层状态）
     */
    public boolean sendHeartbeatSafe() {
        return sendHeartbeatSafe(System.nanoTime(), FLAG_NONE);
    }

    /**
     * 安全发送心跳或心跳回执（用于测量真实 RTT 延迟）
     */
    public boolean sendHeartbeatSafe(long timestampNanos, byte flags) {
        if (!running.get() || outputStream == null) return false;

        synchronized (writeLock) {
            OutputStream out = this.outputStream;
            if (!running.get() || out == null) return false;
            try {
                writeHeader(sendBuffer, TYPE_HEARTBEAT, timestampNanos, flags, 0);
                out.write(sendBuffer, 0, FRAME_HEADER_SIZE);
                out.flush();
                return true;
            } catch (IOException e) {
                // 心跳发送失败不关闭传输层，由读取线程检测连接断开
                Logger.w(TAG, "Heartbeat send failed: " + e.getMessage());
                return false;
            }
        }
    }

    private static void writeHeader(byte[] buf, byte type, long timestamp, byte flags, int length) {
        buf[0] = type;
        buf[1] = (byte) (timestamp >>> 56);
        buf[2] = (byte) (timestamp >>> 48);
        buf[3] = (byte) (timestamp >>> 40);
        buf[4] = (byte) (timestamp >>> 32);
        buf[5] = (byte) (timestamp >>> 24);
        buf[6] = (byte) (timestamp >>> 16);
        buf[7] = (byte) (timestamp >>> 8);
        buf[8] = (byte) timestamp;
        buf[9] = flags;
        buf[10] = (byte) (length >>> 24);
        buf[11] = (byte) (length >>> 16);
        buf[12] = (byte) (length >>> 8);
        buf[13] = (byte) length;
    }

    /**
     * 发送心跳
     */
    public boolean sendHeartbeat() {
        return sendFrame(TYPE_HEARTBEAT, System.nanoTime(), FLAG_NONE, null, 0);
    }

    /**
     * 接收循环：从TCP流中读取帧
     */
    private void readLoop() {
        Logger.i(TAG, "Read thread started");
        byte[] headerBuf = new byte[FRAME_HEADER_SIZE];
        byte[] readBuf = new byte[64 * 1024];
        final DataInputStream in = this.inputStream;

        while (running.get() && in != null) {
            try {
                // 读取帧头（14字节）
                readFully(in, headerBuf, 0, FRAME_HEADER_SIZE);

                ByteBuffer header = ByteBuffer.wrap(headerBuf);
                byte type = header.get();
                long timestamp = header.getLong();
                byte flags = header.get();
                int length = header.getInt();

                // 合理性检查
                if (length < 0 || length > 10 * 1024 * 1024) {
                    Logger.e(TAG, "Invalid frame length: " + length + ", closing");
                    if (running.getAndSet(false) && errorListener != null) {
                        errorListener.onError("无效帧长度: " + length);
                    }
                    break;
                }

                if (type == TYPE_HEARTBEAT) {
                    if (length != 0) {
                        Logger.e(TAG, "Invalid heartbeat length: " + length);
                        if (running.getAndSet(false) && errorListener != null) {
                            errorListener.onError("心跳帧格式异常");
                        }
                        break;
                    }
                    // 心跳不需要数据
                    if (frameListener != null) {
                        frameListener.onFrameReceived(type, timestamp, flags, null, 0);
                    }
                    continue;
                }

                // 复用读缓冲，避免高频大数组分配引发 GC 抖动
                if (readBuf.length < length) {
                    readBuf = new byte[Math.max(length, readBuf.length * 2)];
                }
                if (length > 0) {
                    readFully(in, readBuf, 0, length);
                }

                // 回调（下游消费方必须在回调返回前消费或复制数据）
                if (frameListener != null) {
                    frameListener.onFrameReceived(type, timestamp, flags, readBuf, length);
                }

            } catch (IOException e) {
                if (running.get()) {
                    Logger.e(TAG, "Read error", e);
                    running.set(false);
                    if (errorListener != null) {
                        errorListener.onError("接收失败: " + e.getMessage());
                    }
                }
                break;
            }
        }

        Logger.i(TAG, "Read thread stopped");
    }

    /**
     * 精确读取指定字节数（阻塞直到读完）
     */
    private void readFully(DataInputStream in, byte[] buffer, int offset, int length) throws IOException {
        if (in == null) {
            throw new IOException("Stream closed");
        }
        int remaining = length;
        while (remaining > 0) {
            int read = in.read(buffer, offset, remaining);
            if (read < 0) {
                throw new IOException("Stream closed");
            }
            offset += read;
            remaining -= read;
        }
    }

    /**
     * 关闭传输
     */
    public void close() {
        running.set(false);

        synchronized (videoQueueLock) {
            videoSendQueue.clear();
            droppingUntilKeyFrame = false;
            videoQueueLock.notifyAll();
        }
        if (videoSendThread != null) {
            videoSendThread.interrupt();
            videoSendThread = null;
        }
        if (readThread != null) {
            readThread.interrupt();
        }

        try {
            if (inputStream != null) inputStream.close();
        } catch (IOException ignored) {}

        try {
            if (outputStream != null) outputStream.close();
        } catch (IOException ignored) {}

        try {
            if (socket != null && !socket.isClosed()) socket.close();
        } catch (IOException ignored) {}

        inputStream = null;
        outputStream = null;
        socket = null;

        Logger.i(TAG, "StreamTransport closed");
    }

    public boolean isRunning() {
        return running.get();
    }

    public void setOnFrameReceivedListener(OnFrameReceivedListener listener) {
        this.frameListener = listener;
    }

    public void setOnErrorListener(OnErrorListener listener) {
        this.errorListener = listener;
    }
}
